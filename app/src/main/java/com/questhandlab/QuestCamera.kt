package com.questhandlab

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Oeffnet die Passthrough-Kamera der Quest 3 (Horizon OS v74+) ueber Camera2 und regelt
 * bei Dunkelheit ISO / Belichtungszeit hoch.
 *
 * Belichtungsregelung:
 *  - Normal laeuft die Kamera-Automatik (AE).
 *  - Ist das Bild laenger dunkel, wechselt die App auf MANUELL und regelt ISO und
 *    Belichtungszeit selbst nach (erst Belichtungszeit bis 1/30 s, dann ISO bis Maximum,
 *    dann Belichtungszeit bis max. 50 ms).
 *  - Ignoriert die Kamera die manuellen Werte, faellt die App auf AE + maximale
 *    Belichtungskorrektur zurueck (Software-Aufhellung bleibt immer aktiv).
 */
class QuestCamera(
    private val context: Context,
    private val onImage: (Image) -> Unit,
    private val onFailure: (String) -> Unit,
) {
    companion object {
        private const val TAG = "QuestCamera"

        // Meta-Vendor-Tags zur Erkennung der Passthrough-Kameras
        private val SOURCE_KEY = CameraCharacteristics.Key("com.meta.extra_metadata.camera_source", Int::class.java)
        private val POSITION_KEY = CameraCharacteristics.Key("com.meta.extra_metadata.position", Int::class.java)

        private const val BASE_EXP_NS = 33_333_333L        // 1/30 s
        private const val HARD_MAX_EXP_NS = 50_000_000L    // 50 ms (= 20 fps)
        private const val DARK_ENTER = 55f                 // mittlere Luma (0..255), darunter = "zu dunkel"
        private const val MANUAL_TARGET = 105f             // Ziel-Helligkeit der manuellen Regelung
        private const val BRIGHT_EXIT = 105f
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var camThread: HandlerThread? = null
    private var procThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var builder: CaptureRequest.Builder? = null

    @Volatile private var running = false

    @Volatile var cameraLabel = "-"
        private set

    @Volatile var size = Size(0, 0)
        private set

    private var isoRange: Range<Int>? = null
    private var expRange: Range<Long>? = null
    private var aeCompRange: Range<Int>? = null

    // --- Belichtungsregelung ---
    @Volatile var autoBoost = true
    @Volatile private var manual = false
    @Volatile private var manualUnsupported = false
    private var darkCount = 0
    private var brightCount = 0
    private var feedCounter = 0
    private var curIso = 400
    private var curExpNs = 16_666_666L
    private var aeComp = 0
    private var framesSinceChange = 0
    private var mismatchStreak = 0

    @Volatile private var lastResultIso: Int? = null
    @Volatile private var lastResultExpNs: Long? = null

    // ------------------------------------------------------------------ Start / Stop

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        manual = false
        manualUnsupported = false
        aeComp = 0
        darkCount = 0
        brightCount = 0
        mismatchStreak = 0

        val ct = HandlerThread("cam").also { it.start() }
        val pt = HandlerThread("proc").also { it.start() }
        camThread = ct
        procThread = pt
        camHandler = Handler(ct.looper)
        val procHandler = Handler(pt.looper)

        try {
            val id = pickCamera()
            val c = manager.getCameraCharacteristics(id)
            isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            aeCompRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            size = pickSize(c)

            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also { r ->
                r.setOnImageAvailableListener({ rd ->
                    val img = try {
                        rd.acquireLatestImage()
                    } catch (e: Exception) {
                        null
                    }
                    if (img != null) {
                        try {
                            onImage(img)
                        } catch (e: Exception) {
                            Log.e(TAG, "Bildverarbeitung fehlgeschlagen", e)
                        } finally {
                            img.close()
                        }
                    }
                }, procHandler)
            }
            manager.openCamera(id, stateCallback, camHandler)
        } catch (e: Exception) {
            Log.e(TAG, "Start fehlgeschlagen", e)
            onFailure("Kamera: ${e.message}")
        }
    }

    fun stop() {
        if (!running) return
        running = false
        // Erst die Verarbeitung anhalten, dann den ImageReader schliessen
        reader?.setOnImageAvailableListener(null, null)
        procThread?.quitSafely()
        try {
            procThread?.join(2000)
        } catch (_: InterruptedException) {
        }
        try {
            session?.stopRepeating()
        } catch (_: Exception) {
        }
        session?.close()
        session = null
        device?.close()
        device = null
        reader?.close()
        reader = null
        builder = null
        camThread?.quitSafely()
        camThread = null
        procThread = null
        camHandler = null
    }

    // ------------------------------------------------------------------ Kameraauswahl

    private fun pickCamera(): String {
        var anyPassthrough: String? = null
        for (id in manager.cameraIdList) {
            val ch = manager.getCameraCharacteristics(id)
            val src = try { ch.get(SOURCE_KEY) } catch (e: Exception) { null }
            val pos = try { ch.get(POSITION_KEY) } catch (e: Exception) { null }
            if (src == 0 && pos == 0) {
                cameraLabel = "$id (Passthrough links)"
                return id
            }
            if (src == 0 && anyPassthrough == null) anyPassthrough = id
        }
        anyPassthrough?.let {
            cameraLabel = "$it (Passthrough)"
            return it
        }
        // Kein Quest: Rueckkamera nehmen, damit man die App auch am Handy testen kann
        for (id in manager.cameraIdList) {
            val ch = manager.getCameraCharacteristics(id)
            if (ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                cameraLabel = "$id (Rueckkamera, kein Quest)"
                return id
            }
        }
        val first = manager.cameraIdList.firstOrNull()
            ?: throw IllegalStateException("Keine Kamera gefunden")
        cameraLabel = "$first (Standard)"
        return first
    }

    private fun pickSize(c: CameraCharacteristics): Size {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("Keine Stream-Konfiguration")
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
        if (sizes.isEmpty()) throw IllegalStateException("Keine YUV-Aufloesung verfuegbar")
        sizes.firstOrNull { it.width == 1280 && it.height == 960 }?.let { return it }
        val target = 1280 * 960
        return sizes.minByOrNull { abs(it.width * it.height - target) }!!
    }

    // ------------------------------------------------------------------ Camera2-Callbacks

    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (!running) {
                camera.close()
                return
            }
            device = camera
            createSession(camera)
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            device = null
            onFailure("Kamera getrennt")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            device = null
            onFailure("Kamerafehler (Code $error). Berechtigung erteilt und Passthrough aktiv?")
        }
    }

    private fun createSession(cam: CameraDevice) {
        val r = reader ?: return
        val surface = r.surface
        val executor = Executor { cmd -> camHandler?.post(cmd) }
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (!running) {
                    s.close()
                    return
                }
                session = s
                try {
                    val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    b.addTarget(surface)
                    builder = b
                    applyRequest()
                } catch (e: Exception) {
                    onFailure("Capture-Request: ${e.message}")
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                onFailure("Kamera-Session konnte nicht konfiguriert werden")
            }
        }
        try {
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(surface)),
                executor,
                callback,
            )
            cam.createCaptureSession(cfg)
        } catch (e: Exception) {
            onFailure("Session: ${e.message}")
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            lastResultIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            lastResultExpNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            framesSinceChange++
            if (manual && !manualUnsupported && framesSinceChange >= 4) checkManualHonored()
        }
    }

    /** Schreibt den aktuellen Belichtungszustand in den laufenden Request. Nur auf dem Kamera-Thread aufrufen. */
    private fun applyRequest() {
        val b = builder ?: return
        val s = session ?: return
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        if (manual) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, curIso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, curExpNs)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(BASE_EXP_NS, curExpNs))
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, aeComp)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, null)
        }
        framesSinceChange = 0
        try {
            s.setRepeatingRequest(b.build(), captureCallback, camHandler)
        } catch (e: Exception) {
            Log.e(TAG, "setRepeatingRequest", e)
        }
    }

    // ------------------------------------------------------------------ Belichtungsregelung

    fun setAutoBoost(enabled: Boolean) {
        autoBoost = enabled
        camHandler?.post { if (!enabled && (manual || aeComp != 0)) revertToAuto() }
    }

    /** Wird vom Verarbeitungs-Thread mit der mittleren Helligkeit des Rohbildes (0..255) gefuettert. */
    fun feedBrightness(mean: Float) {
        camHandler?.post { onBrightness(mean) }
    }

    private fun onBrightness(mean: Float) {
        if (!running || session == null) return
        if (!autoBoost) {
            if (manual || aeComp != 0) revertToAuto()
            return
        }
        if (++feedCounter % 5 != 0) return

        val iR = isoRange
        val eR = expRange
        if (manualUnsupported || iR == null || eR == null) {
            fallbackCompensation(mean)
            return
        }

        if (!manual) {
            darkCount = if (mean < DARK_ENTER) darkCount + 1 else 0
            if (darkCount >= 6) {
                curIso = (lastResultIso ?: (iR.lower * 4)).coerceIn(iR.lower, iR.upper)
                curExpNs = (lastResultExpNs ?: 16_666_666L).coerceIn(eR.lower, eR.upper)
                manual = true
                darkCount = 0
                brightCount = 0
                mismatchStreak = 0
                applyRequest()
            }
            return
        }

        // --- manueller Regelkreis ---
        val ratio = (MANUAL_TARGET / max(mean, 1f)).toDouble()
        if (abs(ratio - 1.0) > 0.12) {
            val step = ratio.pow(0.6).coerceIn(0.5, 2.0)
            val maxExp = min(HARD_MAX_EXP_NS, eR.upper)
            val lMin = iR.lower.toDouble() * eR.lower
            val lMax = iR.upper.toDouble() * maxExp
            val l = (curIso.toDouble() * curExpNs * step).coerceIn(lMin, lMax)
            splitExposure(l, iR, eR, maxExp)
            applyRequest()
        }

        // Zurueck zur Automatik, wenn es wieder hell ist
        if (mean > BRIGHT_EXIT && curExpNs < 20_000_000L && curIso < iR.lower * 2) brightCount++ else brightCount = 0
        if (brightCount >= 10) revertToAuto()
    }

    /** Zerlegt Gesamtlicht L (ISO * ns) in ISO und Belichtungszeit. */
    private fun splitExposure(l: Double, iR: Range<Int>, eR: Range<Long>, maxExp: Long) {
        val base = BASE_EXP_NS.toDouble()
        val iso: Double
        val exp: Double
        if (l <= iR.lower * base) {
            iso = iR.lower.toDouble()
            exp = l / iso
        } else if (l <= iR.upper * base) {
            exp = base
            iso = l / base
        } else {
            iso = iR.upper.toDouble()
            exp = l / iso
        }
        curIso = iso.toInt().coerceIn(iR.lower, iR.upper)
        curExpNs = exp.toLong().coerceIn(eR.lower, maxExp)
    }

    private fun revertToAuto() {
        manual = false
        aeComp = 0
        darkCount = 0
        brightCount = 0
        applyRequest()
    }

    /** Prueft, ob die Kamera die manuellen Werte uebernimmt. Sonst Rueckfall auf AE + Kompensation. */
    private fun checkManualHonored() {
        val iso = lastResultIso ?: return
        val exp = lastResultExpNs ?: return
        val isoOff = abs(iso - curIso) > 0.35 * curIso
        val expOff = abs(exp - curExpNs) > 0.35 * curExpNs
        mismatchStreak = if (isoOff && expOff) mismatchStreak + 1 else 0
        if (mismatchStreak >= 20) {
            Log.w(TAG, "Kamera ignoriert manuelle Belichtung -> AE-Kompensation")
            manualUnsupported = true
            manual = false
            aeComp = 0
            darkCount = 0
            brightCount = 0
            applyRequest()
        }
    }

    private fun fallbackCompensation(mean: Float) {
        val r = aeCompRange ?: return
        if (mean < DARK_ENTER) {
            darkCount++
            brightCount = 0
        } else if (mean > 110f) {
            brightCount++
            darkCount = 0
        } else {
            darkCount = 0
            brightCount = 0
        }
        if (darkCount >= 6 && aeComp != r.upper) {
            aeComp = r.upper
            applyRequest()
        }
        if (brightCount >= 10 && aeComp != 0) {
            aeComp = 0
            applyRequest()
        }
    }

    fun describe(): String {
        val mode = when {
            manual -> "MANUELL (ISO/Belichtung hochgeregelt)"
            manualUnsupported -> "AE + Kompensation $aeComp (Kamera ignoriert manuelle Werte)"
            aeComp != 0 -> "AE + Kompensation $aeComp"
            else -> "AE (automatisch)"
        }
        val iso = lastResultIso?.toString() ?: "?"
        val exp = lastResultExpNs?.let { String.format("%.1f ms", it / 1e6) } ?: "?"
        return "Kamera $cameraLabel ${size.width}x${size.height}\nBelichtung: $mode | ISO $iso | $exp"
    }
}
