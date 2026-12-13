package com.questhandlab

import android.graphics.Bitmap
import android.media.Image
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Wandelt ein YUV_420_888-Kamerabild in zwei Bitmaps um:
 *  - raw:  unveraenderte Farbansicht (nur herunterskaliert)
 *  - proc: aufgehelltes, entrauschtes Graubild fuer das Tracking
 *
 * Verarbeitung des "proc"-Bildes:
 *  1. Zeitliche Mittelung (Rauschunterdrueckung), bei Bewegung wird sie ausgesetzt
 *  2. Automatische Software-Verstaerkung (Gain) + Gamma, abhaengig von der mittleren Helligkeit
 *  3. Leichte raeumliche Glaettung, wenn stark verstaerkt wird
 */
class FrameProcessor {

    class Result(
        val raw: Bitmap,
        val proc: Bitmap,
        val meanRaw: Float,
        val gain: Float,
        val width: Int,
        val height: Int,
    )

    companion object {
        private const val TARGET_MEAN = 118f   // Ziel-Helligkeit des verarbeiteten Bildes
        private const val MAX_GAIN = 24f
        private const val GAMMA = 0.7f
        private const val WORK_WIDTH = 640     // Arbeitsbreite (Ganzzahl-Teiler der Kamerabreite)
        private val OPAQUE = 0xFF shl 24
    }

    private var w = 0
    private var h = 0

    private var yArr = ByteArray(0)
    private var uArr = ByteArray(0)
    private var vArr = ByteArray(0)

    private var rawPix = IntArray(0)
    private var procPix = IntArray(0)
    private var luma = IntArray(0)
    private var acc = IntArray(0)
    private var tmp = IntArray(0)
    private var accValid = false

    private var rawPool: Array<Bitmap> = emptyArray()
    private var procPool: Array<Bitmap> = emptyArray()
    private var poolIdx = 0

    private var gain = 1f
    private val lut = IntArray(256)

    val workWidth: Int get() = w
    val workHeight: Int get() = h

    private fun allocate(nw: Int, nh: Int) {
        w = nw
        h = nh
        val n = nw * nh
        rawPix = IntArray(n)
        procPix = IntArray(n)
        luma = IntArray(n)
        acc = IntArray(n)
        tmp = IntArray(n)
        accValid = false
        rawPool = Array(3) { Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888) }
        procPool = Array(3) { Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888) }
        poolIdx = 0
    }

    private fun ByteBuffer.copyInto(dst: ByteArray): ByteArray {
        val n = remaining()
        val out = if (dst.size >= n) dst else ByteArray(n)
        duplicate().get(out, 0, n)
        return out
    }

    fun process(image: Image): Result {
        val sc = max(1, image.width / WORK_WIDTH)
        val nw = image.width / sc
        val nh = image.height / sc
        if (nw != w || nh != h) allocate(nw, nh)

        val planes = image.planes
        yArr = planes[0].buffer.copyInto(yArr)
        uArr = planes[1].buffer.copyInto(uArr)
        vArr = planes[2].buffer.copyInto(vArr)
        val yRow = planes[0].rowStride
        val yPix = planes[0].pixelStride
        val uvRow = planes[1].rowStride
        val uvPix = planes[1].pixelStride
        val uLast = uArr.size - 1
        val vLast = vArr.size - 1

        // --- 1. YUV -> RGB (Roh) und Luma ---
        var sum = 0L
        var i = 0
        for (oy in 0 until h) {
            val iy = oy * sc
            val yBase = iy * yRow
            val uvBase = (iy shr 1) * uvRow
            for (ox in 0 until w) {
                val ix = ox * sc
                val yv = yArr[yBase + ix * yPix].toInt() and 0xFF
                val uvIdx = uvBase + (ix shr 1) * uvPix
                val u = (uArr[min(uvIdx, uLast)].toInt() and 0xFF) - 128
                val v = (vArr[min(uvIdx, vLast)].toInt() and 0xFF) - 128
                var r = yv + ((359 * v) shr 8)
                var g = yv - ((88 * u + 183 * v) shr 8)
                var b = yv + ((454 * u) shr 8)
                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255
                rawPix[i] = OPAQUE or (r shl 16) or (g shl 8) or b
                luma[i] = yv
                sum += yv
                i++
            }
        }
        val n = w * h
        val mean = sum.toFloat() / n

        // --- 2. Zeitliche Mittelung (Entrauschen), bewegungsadaptiv ---
        val alpha16 = when {
            mean < 40f -> 5     // sehr dunkel: stark mitteln
            mean < 80f -> 8
            else -> 16          // hell: keine Mittelung
        }
        if (!accValid) {
            for (k in 0 until n) acc[k] = luma[k] shl 4
            accValid = true
        } else {
            for (k in 0 until n) {
                val cur = luma[k] shl 4
                val d = cur - acc[k]
                acc[k] = if (abs(d) > 640) cur else acc[k] + ((d * alpha16) shr 4)
            }
        }

        // --- 3. Software-Gain + Gamma ---
        val gainTarget = (TARGET_MEAN / max(mean, 1f)).coerceIn(1f, MAX_GAIN)
        gain += (gainTarget - gain) * 0.25f
        for (v in 0..255) {
            val x = min(1f, (v / 255f) * gain)
            lut[v] = (x.pow(GAMMA) * 255f + 0.5f).toInt().coerceIn(0, 255)
        }
        for (k in 0 until n) luma[k] = lut[(acc[k] shr 4).coerceIn(0, 255)]

        // --- 4. Leichte Glaettung bei starker Verstaerkung ---
        if (gain > 2.5f) blur3()

        for (k in 0 until n) {
            val v = luma[k]
            procPix[k] = OPAQUE or (v shl 16) or (v shl 8) or v
        }

        val rawBmp = rawPool[poolIdx]
        val procBmp = procPool[poolIdx]
        poolIdx = (poolIdx + 1) % rawPool.size
        rawBmp.setPixels(rawPix, 0, w, 0, 0, w, h)
        procBmp.setPixels(procPix, 0, w, 0, 0, w, h)

        return Result(rawBmp, procBmp, mean, gain, w, h)
    }

    /** Separierbarer [1 2 1]-Filter auf luma. */
    private fun blur3() {
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val l = luma[row + max(x - 1, 0)]
                val c = luma[row + x]
                val r = luma[row + min(x + 1, w - 1)]
                tmp[row + x] = (l + 2 * c + r) shr 2
            }
        }
        for (y in 0 until h) {
            val up = max(y - 1, 0) * w
            val mid = y * w
            val dn = min(y + 1, h - 1) * w
            for (x in 0 until w) {
                luma[mid + x] = (tmp[up + x] + 2 * tmp[mid + x] + tmp[dn + x]) shr 2
            }
        }
    }
}
