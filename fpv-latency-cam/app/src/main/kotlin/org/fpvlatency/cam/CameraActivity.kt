package org.fpvlatency.cam

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.fpvlatency.cam.camera.CameraEngine
import org.fpvlatency.cam.camera.CameraLog
import org.fpvlatency.cam.camera.CaptureMode
import org.fpvlatency.cam.camera.CaptureModes
import org.fpvlatency.cam.camera.Controls
import org.fpvlatency.cam.camera.Focus
import org.fpvlatency.cam.camera.Limits
import org.fpvlatency.cam.camera.Live
import org.fpvlatency.cam.camera.Recipe
import org.fpvlatency.cam.ui.FILL
import org.fpvlatency.cam.ui.Fonts
import org.fpvlatency.cam.ui.Framing
import org.fpvlatency.cam.ui.HudView
import org.fpvlatency.cam.ui.Ink
import org.fpvlatency.cam.ui.ShutterView
import org.fpvlatency.cam.ui.WRAP
import org.fpvlatency.cam.ui.button
import org.fpvlatency.cam.ui.column
import org.fpvlatency.cam.ui.dp
import org.fpvlatency.cam.ui.card
import org.fpvlatency.cam.ui.chosen
import org.fpvlatency.cam.ui.label
import org.fpvlatency.cam.ui.padded
import org.fpvlatency.cam.ui.rounded
import org.fpvlatency.cam.ui.row
import org.fpvlatency.cam.ui.show
import org.fpvlatency.cam.ui.sized
import org.fpvlatency.cam.video.Clip
import org.fpvlatency.core.ManualSupport
import org.fpvlatency.core.Region
import org.fpvlatency.core.fmt
import java.io.File
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/** The manual high-speed camera. */
class CameraActivity : Activity(), CameraEngine.Listener, SurfaceHolder.Callback {
    private enum class Knob(val label: String) { SHUTTER("Shutter"), ISO("ISO"), EV("Brightness"), FOCUS("Focus"), ZOOM("Zoom") }

    private lateinit var engine: CameraEngine
    private lateinit var surface: SurfaceView
    private lateinit var modeButton: TextView
    private lateinit var supportButton: TextView
    private lateinit var meterButton: TextView
    private lateinit var readout: TextView
    private lateinit var hint: TextView
    private lateinit var status: TextView
    private lateinit var record: ShutterView
    private lateinit var hud: HudView
    private lateinit var knobs: LinearLayout
    private lateinit var slider: SeekBar
    private lateinit var value: TextView
    private lateinit var auto: TextView

    private val clock = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("camera", Context.MODE_PRIVATE) }
    private var modes: List<CaptureMode> = emptyList()
    private var mode: CaptureMode? = null
    private var opened = false
    private var resumed = false
    private var limits: Limits? = null
    private var support: ManualSupport? = null
    private var controls = Controls()
    private var live: Live? = null
    private var knob = Knob.SHUTTER
    private var recordingSince = 0L
    private var asked = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        build()
        engine = CameraEngine(this, surface, this)
        surface.holder.addCallback(this)
    }

    /** Asks for the modes, and again for a while when there are none: a camera service that crashed lists nothing. */
    private fun findModes(tries: Int) {
        if (isDestroyed || !resumed) return
        modes = runCatching { CaptureModes.find(this) }.getOrDefault(emptyList())
        if (modes.isEmpty()) {
            if (tries < 20) {
                onStatus("Waiting for the camera…")
                clock.postDelayed({ findModes(tries + 1) }, 750)
            } else {
                onStatus(null)
                CameraLog.add(this, "no modes found")
                onError("The camera service lists no camera that fits. If another camera app works, restart the phone and try again. You can still import a slow-motion video.")
            }
            return
        }
        onStatus(null)
        val saved = prefs.getString("mode", null)
        mode = modes.firstOrNull { it.key == saved && it.key !in failed() } ?: safest()
        applyMode()
    }

    /** The mode to start with. Above 240 fps only where a way to run it is known, until it has proved to run. */
    private fun safest(): CaptureMode? {
        val good = modes.filter { it.key !in failed() }
        val manager = getSystemService(CameraManager::class.java)!!
        return good.firstOrNull { it.fps <= 240 || Recipe.knowsFastModes(manager, it) } ?: good.firstOrNull() ?: modes.firstOrNull()
    }

    override fun onDestroy() {
        engine.shutdown()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // Again each time: the lab may have found out more.
        findModes(0)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openIfReady()
        else if (!asked) {
            asked = true
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    override fun onPause() {
        resumed = false
        closeCamera()
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, granted: IntArray) {
        if (granted.firstOrNull() == PackageManager.PERMISSION_GRANTED) return openIfReady()
        AlertDialog.Builder(this).setTitle("Camera access is off")
            .setMessage("Recording needs the camera. You can allow it in the app's settings, or import a slow-motion video instead.")
            .setPositiveButton("Open settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                asked = false
            }
            .setNegativeButton("Back") { _, _ -> finish() }.setCancelable(false).show()
    }

    // --- Camera

    private fun applyMode() {
        val m = mode ?: return
        modeButton.text = "${m.short} ▾"
        surface.holder.setFixedSize(m.size.width, m.size.height)
        openIfReady()
    }

    @Suppress("DEPRECATION")
    private fun openIfReady() {
        val m = mode ?: return
        val frame = surface.holder.surfaceFrame
        if (!resumed || opened || !surface.holder.surface.isValid || frame.width() != m.size.width || frame.height() != m.size.height) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        opened = true
        engine.open(m, windowManager.defaultDisplay.rotation * 90)
    }

    private fun closeCamera() {
        opened = false
        limits = null
        support = null
        live = null
        engine.close()
        readout.visibility = View.INVISIBLE
        render()
    }

    override fun surfaceCreated(h: SurfaceHolder) = Unit
    override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, height: Int) = openIfReady()
    override fun surfaceDestroyed(h: SurfaceHolder) = closeCamera()

    override fun onReady(limits: Limits, support: ManualSupport?, controls: Controls) {
        if (!opened) return
        this.limits = limits
        this.support = support
        this.controls = controls
        mode?.let { m -> remember(failed() - m.key) }
        render()
    }

    override fun onStatus(text: String?) {
        status.text = text.orEmpty()
        status.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    override fun onLive(live: Live) {
        if (!opened) return
        this.live = live
        readout.visibility = View.VISIBLE
        readout.text = listOfNotNull(
            // High-speed sessions may report once for a whole batch of frames; that is not the rate.
            "${live.fps.roundToInt()} fps".takeIf { mode?.highSpeed != true }, live.exposureNs?.let(::shutter), live.iso?.let { "ISO $it" }, live.diopters?.let(::distance),
        ).joinToString("   ")
        val fastest = modes.maxOfOrNull { it.fps } ?: 240
        if (recordingSince == 0L && limits != null) hint.text = when {
            (live.clipped ?: 0.0) > 0.15 -> "Much of the picture is blown out. ${if (controls.manual) "Lower the ISO." else "Lower the brightness."}"
            (live.brightness ?: 255.0) < 6 -> "The picture is almost black. ${if (controls.manual) "Raise the ISO." else "Raise the brightness."}"
            fastest < 120 -> "This phone offers other apps $fastest fps at most, so readings come in steps of ${fmt(1000.0 / fastest)} ms."
            else -> FRAMING
        }
    }

    override fun onRestarting() {
        recordingSince = 0
        limits = null
        readout.visibility = View.INVISIBLE
        render()
    }

    override fun onModeFailed(mode: CaptureMode) {
        if (mode != this.mode) return
        closeCamera()
        CameraLog.add(this, "gave up on ${mode.key}")
        remember(failed() + mode.key)
        val next = modes.drop(modes.indexOf(mode) + 1).firstOrNull { it.key !in failed() }
            ?: return onError("${mode.title} does not start on this phone, and there is no slower mode left to try. Restarting the phone may help.")
        toast("${mode.title} does not start on this phone. Trying ${next.title}.")
        use(next)
    }

    private fun failed(): Set<String> = prefs.getStringSet("failed", null).orEmpty()
    private fun remember(keys: Set<String>) = prefs.edit().putStringSet("failed", keys).apply()

    private fun use(m: CaptureMode) {
        closeCamera()
        mode = m
        prefs.edit().putString("mode", m.key).apply()
        applyMode()
    }

    private fun shareReport() {
        runCatching { CameraLog.share(this) }.onFailure { toast("The report could not be made: ${it.message}") }
    }

    override fun onError(message: String) {
        recordingSince = 0
        closeCamera()
        if (isFinishing) return
        val d = AlertDialog.Builder(this).setMessage(message).setNegativeButton("OK", null)
        d.setNeutralButton("Share report") { _, _ -> shareReport() }
        if (mode != null) d.setPositiveButton("Try again") { _, _ -> openIfReady() }
        d.show()
    }

    private fun toggleRecording() {
        if (recordingSince != 0L) return engine.stopRecording().let { }
        val m = mode ?: return
        if (limits == null) return
        val needed = (CaptureModes.encoder(m)?.bitrate ?: 0) / 8L * Clip.MAX_SECONDS * 3 / 2
        if (Clip.freeBytes(this) < needed) return toast("Not enough free storage: ${needed / 1_000_000} MB needed")
        recordingSince = SystemClock.elapsedRealtime()
        engine.startRecording(Clip.newFile(this))
        tick()
        render()
    }

    private fun tick() {
        if (recordingSince == 0L) return
        val s = (SystemClock.elapsedRealtime() - recordingSince) / 1000.0
        hint.text = "Recording ${fmt(s, 0)} s. ${if (s < 10) "Ten flashes or more make a solid average." else "Enough for a good result."}"
        if (s >= Clip.MAX_SECONDS) engine.stopRecording() else clock.postDelayed(::tick, 250)
    }

    override fun onRecorded(file: File, ok: Boolean, frames: Int) {
        recordingSince = 0
        render()
        if (!ok) return toast("Nothing was recorded. Try again, or pick another mode.")
        val m = mode ?: return
        val clip = Clip(file)
        clip.title = Build.MODEL + " recording"
        clip.askedFps = m.fps
        clip.source = hud.source
        clip.display = hud.display
        clip.skewMs = live?.skewNs?.let { it / 1e6 }
        clip.setup = listOfNotNull(
            "Camera" to "${Build.MODEL}, ${m.title}",
            live?.exposureNs?.let { ns ->
                "Exposure" to "${shutter(ns)}, ISO ${live?.iso ?: "?"}, " + when {
                    !controls.manual -> "auto, locked"
                    support == ManualSupport.CONFIRMED -> "manual"
                    else -> "manual, unconfirmed"
                }
            },
        )
        clip.save()
        if (resumed) startActivity(Intent(this, AnalyzeActivity::class.java).putExtra(AnalyzeActivity.CLIP, file.name))
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP) return super.onKeyDown(code, e)
        if (e.repeatCount == 0) toggleRecording()
        return true
    }

    // --- Controls

    private fun render() {
        val l = limits
        val ready = l != null
        val recording = recordingSince != 0L
        record.recording(recording)
        record.alpha = if (ready) 1f else 0.4f
        hud.recording = recording
        for (b in listOf(modeButton, supportButton, meterButton, slider, auto)) b.isEnabled = !recording && (ready || b === modeButton)
        val (text, color) = when {
            !ready -> "" to Ink.MUTED
            !controls.manual -> "Auto, locked" to Ink.WARNING
            support == ManualSupport.CONFIRMED -> "Manual ✓" to Ink.TEXT
            else -> "Manual ?" to Ink.WARNING
        }
        supportButton.text = text
        supportButton.setTextColor(color)
        supportButton.visibility = if (ready) View.VISIBLE else View.INVISIBLE
        meterButton.visibility = supportButton.visibility

        val shown = Knob.entries.filter {
            when (it) {
                Knob.SHUTTER, Knob.ISO -> controls.manual
                Knob.EV -> !controls.manual && l != null && l.evRange.first < l.evRange.last
                Knob.FOCUS -> l != null && l.maxDiopters > 0
                Knob.ZOOM -> l != null && l.zoom.endInclusive > 1
            }
        }
        if (ready && knob !in shown) knob = shown.firstOrNull() ?: Knob.SHUTTER
        for (i in 0 until knobs.childCount) (knobs.getChildAt(i) as TextView).let {
            val k = Knob.entries[i]
            it.visibility = if (ready && k in shown) View.VISIBLE else View.GONE
            it.chosen(k == knob)
        }
        val active = ready && shown.isNotEmpty()
        slider.visibility = if (active) View.VISIBLE else View.INVISIBLE
        value.visibility = slider.visibility
        auto.visibility = if (active && knob == Knob.FOCUS) View.VISIBLE else View.GONE
        if (l != null) {
            slider.progress = (position(l) * slider.max).roundToInt()
            value.text = describe()
        }
    }

    private fun log(v: Double, lo: Double, hi: Double) = if (hi <= lo) 0.0 else ln(v / lo) / ln(hi / lo)
    private fun unlog(p: Double, lo: Double, hi: Double) = lo * exp(p * ln(hi / lo))

    private fun position(l: Limits): Double = when (knob) {
        Knob.SHUTTER -> log(controls.exposureNs.toDouble(), l.exposures.first.toDouble(), l.exposures.last.toDouble())
        Knob.ISO -> log(controls.iso.toDouble(), l.isos.first.toDouble(), l.isos.last.toDouble())
        Knob.EV -> (controls.ev - l.evRange.first).toDouble() / (l.evRange.last - l.evRange.first)
        Knob.FOCUS -> ((if (controls.focus == Focus.MANUAL) controls.diopters else live?.diopters ?: 0f) / l.maxDiopters).toDouble()
        Knob.ZOOM -> log(controls.zoom.toDouble(), 1.0, l.zoom.endInclusive.toDouble())
    }.coerceIn(0.0, 1.0)

    private fun slide(p: Double) {
        val l = limits ?: return
        controls = when (knob) {
            Knob.SHUTTER -> controls.copy(exposureNs = unlog(p, l.exposures.first.toDouble(), l.exposures.last.toDouble()).toLong().coerceIn(l.exposures))
            Knob.ISO -> controls.copy(iso = unlog(p, l.isos.first.toDouble(), l.isos.last.toDouble()).roundToInt().coerceIn(l.isos))
            Knob.EV -> controls.copy(ev = (l.evRange.first + p * (l.evRange.last - l.evRange.first)).roundToInt())
            Knob.FOCUS -> controls.copy(focus = Focus.MANUAL, diopters = (p * l.maxDiopters).toFloat())
            Knob.ZOOM -> controls.copy(zoom = unlog(p, 1.0, l.zoom.endInclusive.toDouble()).toFloat())
        }
        engine.set(controls)
        value.text = describe()
    }

    private fun describe() = when (knob) {
        Knob.SHUTTER -> shutter(controls.exposureNs)
        Knob.ISO -> "ISO ${controls.iso}"
        Knob.EV -> "${if (controls.ev > 0) "+" else ""}${fmt(controls.ev * (limits?.evStep ?: 0f).toDouble())} EV"
        Knob.FOCUS -> if (controls.focus == Focus.MANUAL) distance(controls.diopters) else "Auto, held"
        Knob.ZOOM -> "${fmt(controls.zoom.toDouble())}×"
    }

    private fun shutter(ns: Long) = "1/${(1e9 / ns).roundToInt()} s"
    private fun distance(d: Float) = if (d < 0.05f) "far" else if (d >= 1) "${(100 / d).roundToInt()} cm" else "${fmt(1.0 / d)} m"

    private fun pickMode() {
        val bad = failed()
        val names = modes.map { "${it.title}\n${it.detail}${if (it.key in bad) " · did not start" else ""}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Recording mode")
            .setSingleChoiceItems(names, modes.indexOf(mode)) { d, i ->
                d.dismiss()
                if (modes[i] == mode && opened) return@setSingleChoiceItems
                if (modes[i].key in bad) engine.forget(modes[i])
                use(modes[i])
            }
            .setNeutralButton("Camera lab") { _, _ -> LabActivity.open(this) }.show()
    }

    private fun explainSupport() {
        val better = modes.filter { !it.highSpeed && it.manualSensor && it.fps >= 90 }.maxByOrNull { it.fps }
        val text = when {
            !controls.manual && support == ManualSupport.IGNORED ->
                "The camera ignores manual shutter and ISO in this mode, which Android allows in high-speed recording. " +
                    "Exposure is metered and then locked instead. The lock is what the measurement needs; set the level with Brightness, " +
                    "or press Meter to meter the orange frame again." +
                    (better?.let { "\n\nFor a manual shutter, pick ${it.title}." } ?: "")
            !controls.manual -> "Exposure is metered and then locked. Press Meter to meter the orange frame again."
            support == ManualSupport.CONFIRMED ->
                "The camera was asked for two shutter speeds, and both its report and the picture followed. " +
                    "The longest shutter is the best start: a short one can miss a flash between two frames."
            else -> "The camera reports the shutter and ISO you set, but the scene was too dark or too bright to see the difference. " +
                "Aim at something evenly lit and test again."
        }
        val d = AlertDialog.Builder(this).setTitle(support?.label ?: "Exposure").setMessage(text).setPositiveButton("OK", null)
        d.setNeutralButton("Test again") { _, _ ->
            closeCamera()
            engine.forget(mode)
            openIfReady()
        }
        d.setNegativeButton(if (controls.manual) "Use locked auto" else "Try manual") { _, _ ->
            val l = limits ?: return@setNegativeButton
            controls = if (controls.manual) controls.copy(manual = false, aeLock = true) else controls.copy(
                manual = true, aeLock = false,
                exposureNs = (live?.exposureNs ?: l.exposures.last).coerceIn(l.exposures), iso = (live?.iso ?: 400).coerceIn(l.isos),
            )
            engine.set(controls)
            render()
        }
        d.show()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    // --- Views

    /** Meters and focuses where the display belongs: that is the picture that has to be readable. */
    private fun meter(focusOnly: Boolean) {
        if (limits == null || recordingSince != 0L) return
        limits = null
        engine.meterAt(hud.display.centerX.toFloat(), hud.display.centerY.toFloat(), focusOnly)
        render()
    }

    private fun build() {
        surface = SurfaceView(this)
        surface.contentDescription = "Camera preview"
        status = label(size = 20f, face = Fonts.race).padded(18, 12).apply { background = card(0xE0151922.toInt()); visibility = View.GONE }
        value = label("", 20f, face = Fonts.race).apply { minWidth = dp(92); gravity = Gravity.CENTER }
        slider = SeekBar(this).apply {
            max = 1000
            contentDescription = "Value of the selected control"
            minimumHeight = dp(44)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, byUser: Boolean) {
                    if (byUser) slide(p / 1000.0)
                }
                override fun onStartTrackingTouch(s: SeekBar) = Unit
                override fun onStopTrackingTouch(s: SeekBar) = Unit
            })
        }
        auto = button("Autofocus", compact = true) {
            controls = controls.copy(focus = Focus.LOCKED)
            engine.set(controls)
            meter(focusOnly = true)
        }
        knobs = row(*Knob.entries.map { k -> button(k.label, compact = true) { knob = k; render() } }.toTypedArray())
        val bottom = column(knobs.sized(WRAP, WRAP), row(value, slider.sized(0, WRAP, 1f), auto), gap = 4).padded(12, 8).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0, 0xD00B0D13.toInt()))
        }

        val picture = object : FrameLayout(this) {
            override fun onMeasure(w: Int, h: Int) {
                val room = MeasureSpec.getSize(w)
                val tall = MeasureSpec.getSize(h)
                val width = minOf(room, tall * 16 / 9)
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(width * 9 / 16, MeasureSpec.EXACTLY))
            }
        }
        picture.addView(surface, FrameLayout.LayoutParams(FILL, FILL))
        hud = HudView(this, surface)
        Region.restore(prefs.getString("source", null))?.let { hud.source = it }
        Region.restore(prefs.getString("display", null))?.let { hud.display = it }
        hud.onRegions = { prefs.edit().putString("source", hud.source.store()).putString("display", hud.display.store()).apply() }
        readout = label("", 18f, face = Fonts.race).padded(12, 8).apply { background = rounded(0xB00B0D13.toInt(), dp(10).toFloat()) }
        picture.addView(hud, FrameLayout.LayoutParams(FILL, FILL))
        picture.addView(readout, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START).apply { setMargins(dp(10), dp(10), 0, 0) })
        picture.addView(status, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        picture.addView(bottom, FrameLayout.LayoutParams(FILL, WRAP, Gravity.BOTTOM))
        val stage = FrameLayout(this)
        stage.addView(picture, FrameLayout.LayoutParams(FILL, FILL, Gravity.CENTER))

        modeButton = button("", compact = true) { if (modes.isNotEmpty()) pickMode() }
        supportButton = button("", compact = true) { explainSupport() }
        meterButton = button("Meter", compact = true) { meter(focusOnly = false) }
        hint = label(FRAMING, 14f, Ink.MUTED)
        record = ShutterView(this, Clip.MAX_SECONDS).apply { setOnClickListener { toggleRecording() } }
        val side = column(
            modeButton.sized(FILL, WRAP), supportButton.sized(FILL, WRAP), meterButton.sized(FILL, WRAP),
            hint.sized(FILL, 0, 1f), record.sized(FILL, dp(96)), gap = 8,
        ).padded(12, 12)
        show(LinearLayout(this).apply {
            addView(stage, LinearLayout.LayoutParams(0, FILL, 1f))
            addView(side, LinearLayout.LayoutParams(dp(176), FILL))
        })
        render()
    }

    private companion object {
        const val FRAMING = "Drag the boxes onto source and display (pinch to zoom), then press Meter."
    }
}
