package com.questhandlab

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.Image
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/**
 * Quest Hand Lab
 *  - oben links:  Kamerabild ROH (+ Overlay vom Tracking auf dem Rohbild)
 *  - oben rechts: VERARBEITETES Bild (aufgehellt/entrauscht) (+ Overlay vom Tracking auf diesem Bild)
 *  - unten: Status, Schalter
 */
class MainActivity : Activity() {

    private val permissions = arrayOf(Manifest.permission.CAMERA, "horizonos.permission.HEADSET_CAMERA")

    private lateinit var paneRaw: PaneView
    private lateinit var paneProc: PaneView
    private lateinit var status: TextView
    private lateinit var swBoost: Switch
    private lateinit var swCompare: Switch
    private lateinit var swOverlay: Switch

    private val ui = Handler(Looper.getMainLooper())

    private var camera: QuestCamera? = null
    private val processor = FrameProcessor()
    private var trackerProc: HandTracker? = null
    private var trackerRaw: HandTracker? = null

    @Volatile private var trackerFailed = false
    @Volatile private var compareRaw = true
    @Volatile private var errorText: String? = null

    // Statistik (vom Verarbeitungs-Thread geschrieben, vom UI-Thread gelesen)
    @Volatile private var fps = 0f
    @Volatile private var procMs = 0f
    @Volatile private var meanRaw = 0f
    @Volatile private var gain = 1f
    @Volatile private var rateRaw = 0f
    @Volatile private var rateProc = 0f
    private var lastFrameT = 0L

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun makeSwitch(text: String, checked: Boolean): Switch {
        return Switch(this).apply {
            this.text = text
            isChecked = checked
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(8), dp(4), dp(24), dp(4))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        // Obere Reihe: links roh, rechts verarbeitet
        val panes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        paneRaw = PaneView(this, "ROH (live)", Color.rgb(255, 170, 40))
        paneProc = PaneView(this, "VERARBEITET + Hand-Overlay", Color.rgb(60, 220, 255))
        val lpPane = { m: Int ->
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(m, m, m, m)
            }
        }
        panes.addView(paneRaw, lpPane(dp(3)))
        panes.addView(paneProc, lpPane(dp(3)))
        root.addView(panes, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Untere Reihe: Schalter + Status
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(8))
        }
        val switches = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        swBoost = makeSwitch("Auto-ISO/Belichtung bei Dunkelheit", true)
        swCompare = makeSwitch("Tracking auch auf Rohbild (Vergleich)", true)
        swOverlay = makeSwitch("Hand-Overlay", true)
        switches.addView(swBoost)
        switches.addView(swCompare)
        switches.addView(swOverlay)
        bottom.addView(switches)

        status = TextView(this).apply {
            setTextColor(Color.rgb(200, 255, 200))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            text = "Starte ..."
        }
        bottom.addView(status)
        root.addView(bottom, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        setContentView(root)

        swBoost.setOnCheckedChangeListener { _, on -> camera?.setAutoBoost(on) }
        swCompare.setOnCheckedChangeListener { _, on -> compareRaw = on }
        swOverlay.setOnCheckedChangeListener { _, on ->
            paneRaw.showOverlay = on
            paneProc.showOverlay = on
        }
    }

    // ------------------------------------------------------------------ Lebenszyklus / Rechte

    private fun hasPermission() =
        permissions.any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun onResume() {
        super.onResume()
        if (hasPermission()) startPipeline() else requestPermissions(permissions, 1)
    }

    override fun onPause() {
        stopPipeline()
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, perms, results)
        if (hasPermission()) {
            startPipeline()
        } else {
            errorText = "Kamera-Berechtigung fehlt. In den Quest-Einstellungen fuer die App erlauben."
        }
    }

    private fun startPipeline() {
        if (camera != null) return
        errorText = null
        trackerFailed = false
        compareRaw = swCompare.isChecked
        val cam = QuestCamera(this, { image -> handleImage(image) }, { msg -> errorText = msg })
        cam.autoBoost = swBoost.isChecked
        camera = cam
        cam.start()
        ui.removeCallbacks(statusTick)
        ui.post(statusTick)
    }

    private fun stopPipeline() {
        ui.removeCallbacks(statusTick)
        camera?.stop()           // wartet, bis der Verarbeitungs-Thread beendet ist
        camera = null
        trackerProc?.close()
        trackerRaw?.close()
        trackerProc = null
        trackerRaw = null
    }

    // ------------------------------------------------------------------ Bildverarbeitung (Proc-Thread)

    private fun createTracker(): HandTracker? {
        if (trackerFailed) return null
        return try {
            HandTracker(this)
        } catch (t: Throwable) {
            trackerFailed = true
            errorText = "Hand-Modell/MediaPipe: ${t.message}"
            null
        }
    }

    private fun handleImage(image: Image) {
        val t0 = SystemClock.elapsedRealtime()

        val frame = processor.process(image)
        camera?.feedBrightness(frame.meanRaw)

        val tp = trackerProc ?: createTracker()?.also { trackerProc = it }
        val procHands = tp?.detect(frame.proc) ?: emptyList()

        val rawHands = if (compareRaw) {
            val tr = trackerRaw ?: createTracker()?.also { trackerRaw = it }
            tr?.detect(frame.raw) ?: emptyList()
        } else {
            procHands
        }

        paneRaw.setFrame(frame.raw, rawHands)
        paneProc.setFrame(frame.proc, procHands)

        val now = SystemClock.elapsedRealtime()
        procMs = procMs * 0.9f + (now - t0) * 0.1f
        if (lastFrameT != 0L) {
            val inst = 1000f / max1(now - lastFrameT)
            fps = if (fps == 0f) inst else fps * 0.9f + inst * 0.1f
        }
        lastFrameT = now
        meanRaw = frame.meanRaw
        gain = frame.gain
        rateProc = rateProc * 0.96f + (if (procHands.isNotEmpty()) 0.04f else 0f)
        rateRaw = rateRaw * 0.96f + (if (rawHands.isNotEmpty()) 0.04f else 0f)
    }

    private fun max1(v: Long): Float = if (v < 1) 1f else v.toFloat()

    // ------------------------------------------------------------------ Statusanzeige

    private val statusTick = object : Runnable {
        override fun run() {
            val sb = StringBuilder()
            camera?.let { sb.append(it.describe()).append('\n') }
            sb.append(
                String.format(
                    "Helligkeit roh: %.0f/255 | Software-Gain: x%.1f | Arbeitsbild %dx%d\n",
                    meanRaw, gain, processor.workWidth, processor.workHeight,
                ),
            )
            sb.append(String.format("FPS: %.0f | Verarbeitung + Tracking: %.0f ms\n", fps, procMs))
            val rawTxt = if (compareRaw) String.format("%.0f%%", rateRaw * 100f) else "--"
            sb.append(String.format("Erkennungsrate (gleitend): roh %s | verarbeitet %.0f%%", rawTxt, rateProc * 100f))
            errorText?.let { sb.append("\nFEHLER: ").append(it) }
            status.text = sb.toString()
            ui.postDelayed(this, 250)
        }
    }
}
