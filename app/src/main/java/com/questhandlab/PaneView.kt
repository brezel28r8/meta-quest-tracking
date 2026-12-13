package com.questhandlab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.view.View
import kotlin.math.hypot
import kotlin.math.max

/**
 * Zeigt ein Kamerabild und zeichnet darueber ein transparentes, HOHLES Handmodell:
 * nur Umriss (Finger-Kapseln + Handflaeche) mit minimaler Toenung, das Kamerabild bleibt sichtbar.
 *
 * Technik: Eine Ebene (saveLayer) -> alle Form-Teile in dicker Linie zeichnen,
 * dann dieselben Teile mit schmalerer Linie per CLEAR wieder ausstanzen. Uebrig bleibt der Rand.
 */
class PaneView(
    context: Context,
    private val title: String,
    private val outlineColor: Int,
) : View(context) {

    companion object {
        // MediaPipe-Landmarks: 0 Handgelenk, 1-4 Daumen, 5-8 Zeigefinger, 9-12 Mittelfinger,
        // 13-16 Ringfinger, 17-20 kleiner Finger
        private val CHAINS = arrayOf(
            intArrayOf(1, 2, 3, 4),
            intArrayOf(5, 6, 7, 8),
            intArrayOf(9, 10, 11, 12),
            intArrayOf(13, 14, 15, 16),
            intArrayOf(17, 18, 19, 20),
        )
        private val PALM = intArrayOf(0, 1, 5, 9, 13, 17)
    }

    @Volatile private var bitmap: Bitmap? = null
    @Volatile private var hands: List<FloatArray> = emptyList()
    @Volatile var showOverlay = true

    private val density = resources.displayMetrics.density
    private val dst = RectF()
    private val palm = Path()
    private val px = FloatArray(21)
    private val py = FloatArray(21)

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(235, Color.red(outlineColor), Color.green(outlineColor), Color.blue(outlineColor))
    }
    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(30, Color.red(outlineColor), Color.green(outlineColor), Color.blue(outlineColor))
    }
    private val jointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(230, 255, 255, 255)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * density
        setShadowLayer(4f * density, 0f, 0f, Color.BLACK)
    }

    fun setFrame(bmp: Bitmap, handList: List<FloatArray>) {
        bitmap = bmp
        hands = handList
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val bmp = bitmap
        if (bmp == null) {
            canvas.drawText("$title - warte auf Kamera ...", 12f * density, 28f * density, textPaint)
            return
        }

        val scale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        val left = (width - dw) / 2f
        val top = (height - dh) / 2f
        dst.set(left, top, left + dw, top + dh)
        canvas.drawBitmap(bmp, null, dst, bmpPaint)

        val current = hands
        if (showOverlay) {
            for (hand in current) drawHand(canvas, hand, left, top, dw, dh)
        }
        canvas.drawText("$title  |  Haende: ${current.size}", 12f * density, 24f * density, textPaint)
    }

    private fun drawHand(c: Canvas, xy: FloatArray, ox: Float, oy: Float, w: Float, h: Float) {
        if (xy.size < 42) return
        for (i in 0 until 21) {
            px[i] = ox + xy[2 * i] * w
            py[i] = oy + xy[2 * i + 1] * h
        }
        val palmLen = max(hypot(px[9] - px[0], py[9] - py[0]), 24f * density)
        val baseW = palmLen * 0.34f            // Fingerbreite an der Basis
        val line = max(2f * density, palmLen * 0.03f)  // Wandstaerke des hohlen Modells

        // 1) Aussenform zeichnen, 2) Innenform ausstanzen -> nur der Rand bleibt
        val layer = c.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        drawShape(c, outerPaint, 0f, baseW)
        drawShape(c, clearPaint, 2f * line, baseW)
        c.restoreToCount(layer)

        // 3) Sehr schwache Toenung im Inneren (fast durchsichtig)
        drawShape(c, tintPaint, 2f * line, baseW)

        // 4) Gelenke als kleine hohle Kreise
        jointPaint.strokeWidth = max(1.5f * density, line * 0.7f)
        for (i in 0 until 21) {
            val isTip = i == 4 || i == 8 || i == 12 || i == 16 || i == 20
            val r = baseW * (if (isTip) 0.20f else 0.13f)
            c.drawCircle(px[i], py[i], max(r, 3f * density), jointPaint)
        }
    }

    /** Zeichnet Handflaeche und Finger; shrink verringert alle Breiten (fuer die Innenform). */
    private fun drawShape(c: Canvas, p: Paint, shrink: Float, baseW: Float) {
        palm.reset()
        palm.moveTo(px[PALM[0]], py[PALM[0]])
        for (k in 1 until PALM.size) palm.lineTo(px[PALM[k]], py[PALM[k]])
        palm.close()
        p.style = Paint.Style.FILL_AND_STROKE
        p.strokeWidth = max(1f, baseW * 0.8f - shrink)
        c.drawPath(palm, p)

        p.style = Paint.Style.STROKE
        for (chain in CHAINS) {
            for (k in 0 until chain.size - 1) {
                p.strokeWidth = max(1f, baseW * (1f - 0.14f * k) - shrink)
                c.drawLine(px[chain[k]], py[chain[k]], px[chain[k + 1]], py[chain[k + 1]], p)
            }
        }
    }
}
