package org.fpvlatency.cam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.view.PixelCopy
import android.view.SurfaceView
import org.fpvlatency.core.ManualSupport
import org.fpvlatency.core.ProbeShot
import org.fpvlatency.core.Region
import org.fpvlatency.core.judgeManual
import org.fpvlatency.core.longestShutter
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

enum class Focus { AUTO, LOCKED, MANUAL }

/** What the user asks of the camera. */
data class Controls(
    /** False: automatic exposure, steered with [ev] and frozen with [aeLock]. */
    val manual: Boolean = false,
    val exposureNs: Long = 4_000_000,
    val iso: Int = 400,
    val ev: Int = 0,
    val aeLock: Boolean = false,
    val focus: Focus = Focus.AUTO,
    val diopters: Float = 0f,
    val zoom: Float = 1f,
)

/** What the camera says it did, averaged over the last frames. */
data class Live(
    val fps: Double, val exposureNs: Long?, val iso: Int?, val diopters: Float?,
    val skewNs: Long?, val brightness: Double?, val clipped: Double?,
)

/** What the open camera can be asked for. */
class Limits(
    val exposures: LongRange, val isos: IntRange, val evRange: IntRange, val evStep: Float,
    val maxDiopters: Float, val zoom: ClosedFloatingPointRange<Float>,
)

/**
 * One camera session with two outputs, the preview and the recorder, that keeps running unchanged from
 * opening to closing. Opening it meters the scene, then tests whether the camera really obeys manual
 * exposure in this mode (see [judgeManual]) and falls back to locked automatic exposure when it does not.
 *
 * Camera work happens on its own thread; [Listener] is called on the main thread.
 */
class CameraEngine(private val context: Context, private val view: SurfaceView, private val listener: Listener) {
    interface Listener {
        fun onReady(limits: Limits, support: ManualSupport?, controls: Controls)
        fun onStatus(text: String?)
        fun onLive(live: Live)
        fun onRecorded(file: File, ok: Boolean, frames: Int)

        /** The recording under way broke the camera and is lost; the camera starts again in another way. */
        fun onRestarting()

        /** No way of starting [mode] worked. */
        fun onModeFailed(mode: CaptureMode)
        fun onError(message: String)
    }

    /** What the session was busy with; a failure is put down to that. */
    private enum class Stage { STARTING, FOCUSING, PROBING, RUNNING }

    private val manager = context.getSystemService(CameraManager::class.java)!!
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    // Everything below belongs to the camera thread.
    private var generation = 0
    private var mode: CaptureMode? = null
    private var info: CameraCharacteristics? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var results: Results? = null
    private var recorder: Recorder? = null
    private var file: File? = null
    private var limits: Limits? = null
    private var support: ManualSupport? = null
    private var controls = Controls()
    private var regions: Array<MeteringRectangle>? = null
    private var latest: TotalCaptureResult? = null
    private var brightness: Double? = null
    private var clipped: Double? = null
    private var windowFrames = 0
    private var windowStart = 0L
    private var submitPending = false
    private var ready = false
    private var lastResult = 0L

    private var stage = Stage.STARTING
    private var recipe = Recipe("plain")

    /** The ways to start this mode still to be tried. Made once: after a crash the camera cannot be asked. */
    private var plan: List<Recipe> = emptyList()

    /** What was learned about each mode, by its key; kept, so that no start has to fail twice. */
    private val learned = context.getSharedPreferences("camera-learned", Context.MODE_PRIVATE)
    private val noManual = learned.getStringSet("noManual", null).orEmpty().toHashSet()
    private val noFocusLock = learned.getStringSet("noFocusLock", null).orEmpty().toHashSet()

    /** Ways that ran until recording began, as mode and name. */
    private val noRecording = learned.getStringSet("noRecording", null).orEmpty().toHashSet()
    private var recordingSince = 0L

    private fun learn(set: String, values: Set<String>) = learned.edit().putStringSet(set, values.toSet()).apply()

    /** Clockwise turn that puts the sensor's picture upright on the screen; the recordings' rotation tag. */
    private var rotation = 0
    private var turn = 0

    /** Drops what was learned about [mode], or about all of them, so that everything is tried again. */
    fun forget(mode: CaptureMode?) = handler.post {
        if (mode == null) {
            noManual.clear()
            noFocusLock.clear()
            noRecording.clear()
            learned.edit().remove("way").remove("noManual").remove("noFocusLock").remove("noRecording").apply()
            learned.edit().apply { learned.all.keys.filter { it.startsWith("way ") }.forEach(::remove) }.apply()
        } else {
            learned.edit().remove("way " + mode.key).apply()
            if (noManual.remove(mode.key)) learn("noManual", noManual)
            if (noFocusLock.remove(mode.key)) learn("noFocusLock", noFocusLock)
            if (noRecording.removeAll { it.startsWith(mode.key + " ") }) learn("noRecording", noRecording)
        }
    }

    /** Starts [mode]. [screenTurn] is the screen's rotation from its natural position, in degrees. */
    fun open(mode: CaptureMode, screenTurn: Int) = handler.post {
        closeNow()
        turn = screenTurn
        status("Starting ${mode.title}…")
        whenThere(mode, SystemClock.elapsedRealtime() + SERVICE_WAIT) {
            // What worked for this mode, then what is made for it, then what worked last for any, then the rest.
            val own = Recipe.restore(learned.getString("way " + mode.key, null))
            val last = Recipe.restore(learned.getString("way", null))
            val all = Recipe.forMode(manager, mode)
            plan = (listOfNotNull(own, all.first().takeIf { it.slowMotion || it.sensor != null }) + all.filter { it.name == last?.name } + all).distinctBy { it.name }
                .filter { "${mode.key} ${it.name}" !in noRecording }
            log("plan for ${mode.key}: ${plan.joinToString { it.name }}")
            openNext(mode)
        }
    }

    /** Waits for the camera to be listed: after a crash its service takes seconds to come back. */
    private fun whenThere(mode: CaptureMode, deadline: Long, block: () -> Unit) {
        val there = runCatching {
            manager.cameraIdList.isNotEmpty() && manager.getCameraCharacteristics(mode.cameraId).availableCaptureRequestKeys.isNotEmpty()
        }.getOrDefault(false)
        when {
            there -> runCatching(block).onFailure { fatal("The camera could not be read: ${it.message}") }
            SystemClock.elapsedRealtime() > deadline ->
                fatal("The camera service does not answer. Close other camera apps, or restart the phone.")
            else -> again(500) { whenThere(mode, deadline, block) }
        }
    }

    private fun fatal(message: String) {
        closeNow()
        error(message)
    }

    private fun openNext(mode: CaptureMode) {
        val next = plan.firstOrNull()
        if (next == null) {
            closeNow()
            log("no way left for ${mode.key}")
            main.post { listener.onModeFailed(mode) }
            return
        }
        plan = plan.drop(1)
        recipe = next
        openNow(mode)
    }

    private fun openNow(mode: CaptureMode) {
        closeNow()
        val gen = generation
        this.mode = mode
        stage = Stage.STARTING
        controls = Controls()
        regions = null
        support = null
        status("Starting ${mode.title}…")
        log("open ${mode.key}, way \"${recipe.name}\"")
        try {
            val c = manager.getCameraCharacteristics(recipe.camera(mode))
            info = c
            rotation = ((c[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90) - turn + 360) % 360
            limits = limits(c, mode)
            recorder = if (recipe.system) SystemRecorder(context, mode) else ClipRecorder(mode, recipe.hevc, handler) { message ->
                log("encoder: $message")
                if (stage == Stage.STARTING) return@ClipRecorder broke(message)
                file?.delete()
                file = null
                fatal(message)
            }
            connect(mode, gen)
        } catch (e: Exception) {
            broke("not opened: $e")
        }
    }

    private fun again(ms: Long, block: () -> Unit) {
        val gen = generation
        handler.postDelayed({ if (gen == generation) block() }, ms)
    }

    /** Closes the camera and waits for it, so that the preview surface may go away afterwards. */
    fun close() {
        val done = CountDownLatch(1)
        if (handler.post { closeNow(); done.countDown() }) done.await(2, TimeUnit.SECONDS)
    }

    fun shutdown() {
        close()
        thread.quitSafely()
    }

    fun set(change: Controls) = handler.post {
        if (!ready) return@post
        controls = change
        submitSoon()
    }

    /** Meters and focuses on a point of the preview (0..1) and holds both; with [focusOnly], a manual exposure stays as it is. */
    fun meterAt(x: Float, y: Float, focusOnly: Boolean = false) = handler.post {
        if (!ready || recorder?.recording == true) return@post
        regions = info?.let { region(it, x, y) }
        meter(generation, probe = false, focusOnly)
    }

    fun startRecording(file: File) = handler.post {
        val r = recorder ?: return@post
        if (!ready || r.recording) return@post
        try {
            r.start(file, rotation)
            this.file = file
            recordingSince = SystemClock.elapsedRealtime()
            log("recording")
            if (recipe.changes) guarded(generation) { submit() }
        } catch (e: Exception) {
            r.stop()
            file.delete()
            error("Could not start recording: ${e.message}")
        }
    }

    fun stopRecording() = handler.post { finishRecording() }

    private fun finishRecording() {
        val f = file ?: return
        file = null
        val ok = recorder?.stop() == true
        val frames = recorder?.frames ?: 0
        log("recorded $frames frames, ok=$ok")
        if (!ok) f.delete()
        if (recipe.changes && ready) guarded(generation) { submit() }
        main.post { listener.onRecorded(f, ok, frames) }
    }

    /** Ends a session that broke, and tries again without what probably broke it. */
    private fun broke(message: String) {
        val m = mode ?: return
        log("broke while $stage: $message")
        val s = stage
        val lost = file
        if (s == Stage.RUNNING && lost != null && SystemClock.elapsedRealtime() - recordingSince < 4000) {
            file = null
            closeNow()
            lost.delete()
            noRecording.add("${m.key} ${recipe.name}")
            learn("noRecording", noRecording)
            learned.edit().remove("way " + m.key).remove("way").apply()
            main.post { listener.onRestarting() }
            status("Recording failed. Trying another way…")
            return again(1500) { whenThere(m, SystemClock.elapsedRealtime() + SERVICE_WAIT) { openNext(m) } }
        }
        closeNow()
        val same = when (s) {
            Stage.PROBING -> noManual.add(m.key).also { learn("noManual", noManual) }
            Stage.FOCUSING -> noFocusLock.add(m.key).also { learn("noFocusLock", noFocusLock) }
            Stage.STARTING -> false.also { learned.edit().remove("way " + m.key).apply() }
            Stage.RUNNING -> return error(message)
        }
        status("Trying another way to start ${m.title}…")
        again(1500) {
            whenThere(m, SystemClock.elapsedRealtime() + SERVICE_WAIT) { if (same) openNow(m) else openNext(m) }
        }
    }

    private fun closeNow() {
        generation++
        ready = false
        finishRecording()
        runCatching { session?.close() }
        session = null
        device?.close()
        device = null
        recorder?.release()
        recorder = null
        latest = null
        lastResult = 0
        windowFrames = 0
        brightness = null
        clipped = null
    }

    @SuppressLint("MissingPermission") // CameraActivity asks before it opens anything.
    private fun connect(mode: CaptureMode, gen: Int) {
        manager.openCamera(recipe.camera(mode), object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (gen != generation) return camera.close()
                device = camera
                guarded(gen) { createSession(camera, mode, gen) }
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                if (gen != generation) return
                if (stage == Stage.STARTING) return broke("disconnected")
                log("disconnected")
                closeNow()
                error("Another app took the camera")
            }

            override fun onError(camera: CameraDevice, code: Int) {
                camera.close()
                if (gen != generation) return
                if (code == ERROR_CAMERA_DEVICE || code == ERROR_CAMERA_SERVICE) return broke("The camera failed (error $code)")
                log("open error $code")
                closeNow()
                error(if (code == ERROR_CAMERA_DISABLED) "This phone's settings block the camera." else "Another app is using the camera.")
            }
        }, handler)
    }

    private fun createSession(camera: CameraDevice, mode: CaptureMode, gen: Int) {
        val preview = view.holder.surface
        check(preview.isValid) { "the preview is gone" }
        val encoder = recorder!!.surface
        val state = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (gen != generation) return s.close()
                session = s
                results = Results(gen)
                log("configured")
                guarded(gen) { submit() }
                awaitFrames(gen, SystemClock.elapsedRealtime())
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (gen != generation) return
                broke("The session was refused")
            }
        }
        val config = SessionConfiguration(
            if (mode.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR,
            listOf(preview, encoder).map { OutputConfiguration(it) }, { handler.post(it) }, state,
        )
        if (recipe.announce) config.sessionParameters = request().build()
        camera.createCaptureSession(config)
        watchPreview(gen)
    }

    /** Goes on once pictures have been arriving for a while. */
    private fun awaitFrames(gen: Int, since: Long, first: Long = 0): Unit = later(gen, 100) {
        val now = SystemClock.elapsedRealtime()
        when {
            first == 0L && lastResult == 0L -> {
                check(now - since < 5000) { "no picture arrives" }
                awaitFrames(gen, since)
            }
            first == 0L -> {
                log("first result after ${now - since} ms")
                awaitFrames(gen, since, now)
            }
            now - first < 700 -> awaitFrames(gen, since, first)
            else -> {
                log("works with \"${recipe.name}\"")
                learned.edit().putString("way " + mode!!.key, recipe.store()).putString("way", recipe.store()).apply()
                stage = Stage.FOCUSING
                meter(gen, probe = true)
            }
        }
    }

    // --- Requests

    private fun request(): CaptureRequest.Builder {
        val mode = mode!!
        val c = info!!
        val k = controls
        val r = recorder!!
        val b = recipe.request(device!!, c, mode, view.holder.surface, r.surface, r.recording, ::log)
        if (recipe.honest) keepHonest(b, c)

        if (k.manual) {
            b[CaptureRequest.CONTROL_AE_MODE] = CameraMetadata.CONTROL_AE_MODE_OFF
            b[CaptureRequest.SENSOR_EXPOSURE_TIME] = k.exposureNs
            b[CaptureRequest.SENSOR_SENSITIVITY] = k.iso
            b[CaptureRequest.SENSOR_FRAME_DURATION] = mode.frameNs
        } else {
            // Only what differs from the camera's own video settings.
            if (k.ev != 0) b[CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION] = k.ev
            if (k.aeLock) b[CaptureRequest.CONTROL_AE_LOCK] = true
        }
        if (k.manual || k.aeLock) b[CaptureRequest.CONTROL_AWB_LOCK] = true

        if (k.focus == Focus.MANUAL) {
            b[CaptureRequest.CONTROL_AF_MODE] = CameraMetadata.CONTROL_AF_MODE_OFF
            b[CaptureRequest.LENS_FOCUS_DISTANCE] = k.diopters
        } else if (CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO in (c[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES] ?: IntArray(0))) {
            // Locked focus stays in this mode too: the trigger sent by focus() holds it.
            b[CaptureRequest.CONTROL_AF_MODE] = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        }
        regions?.let {
            if ((c[CameraCharacteristics.CONTROL_MAX_REGIONS_AE] ?: 0) > 0) b[CaptureRequest.CONTROL_AE_REGIONS] = it
            if ((c[CameraCharacteristics.CONTROL_MAX_REGIONS_AF] ?: 0) > 0) b[CaptureRequest.CONTROL_AF_REGIONS] = it
        }

        if (k.zoom <= 1.01f) return b
        if (Build.VERSION.SDK_INT >= 30 && c[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE] != null) {
            b[CaptureRequest.CONTROL_ZOOM_RATIO] = k.zoom
        } else c[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]?.let { a ->
            val w = (a.width() / k.zoom).roundToInt()
            val h = (a.height() / k.zoom).roundToInt()
            val x = (a.width() - w) / 2
            val y = (a.height() - h) / 2
            b[CaptureRequest.SCALER_CROP_REGION] = Rect(x, y, x + w, y + h)
        }
        return b
    }

    /** Turns off what mixes frames or moves the lens. High-speed sessions do without such steps by themselves. */
    private fun keepHonest(b: CaptureRequest.Builder, c: CameraCharacteristics) {
        if (CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF in (c[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION] ?: IntArray(0))) {
            b[CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE] = CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
        }
        if (CameraMetadata.NOISE_REDUCTION_MODE_OFF in (c[CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES] ?: IntArray(0))) {
            b[CaptureRequest.NOISE_REDUCTION_MODE] = CameraMetadata.NOISE_REDUCTION_MODE_OFF
        }
        if (CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF in (c[CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES] ?: IntArray(0))) {
            b[CaptureRequest.CONTROL_AE_ANTIBANDING_MODE] = CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF
        }
    }

    private fun submit() {
        val s = session ?: return
        val r = request().build()
        if (s is CameraConstrainedHighSpeedCaptureSession) {
            s.setRepeatingBurst(recipe.batch(s, r), results, handler)
        } else s.setRepeatingRequest(r, results, handler)
    }

    /** A dragged slider asks far more often than a session likes to be changed. */
    private fun submitSoon() {
        if (submitPending) return
        submitPending = true
        val gen = generation
        handler.postDelayed({
            submitPending = false
            guarded(gen) { submit() }
        }, 60)
    }

    private fun focusTrigger(trigger: Int) {
        val s = session ?: return
        val b = request()
        b[CaptureRequest.CONTROL_AF_TRIGGER] = trigger
        val r = b.build()
        if (s is CameraConstrainedHighSpeedCaptureSession) {
            s.captureBurst(recipe.batch(s, r), results, handler)
        } else s.capture(r, results, handler)
    }

    /**
     * What session number [gen] reports. Its number tells it apart from an older one; the session object handed in cannot,
     * as high-speed sessions report under an inner one that nobody else gets to see.
     */
    private inner class Results(private val gen: Int) : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            if (gen != generation) return
            latest = result
            lastResult = SystemClock.elapsedRealtime()
            val t = result[TotalCaptureResult.SENSOR_TIMESTAMP] ?: return
            if (windowFrames == 0) windowStart = t
            windowFrames++
            if (t - windowStart < 300_000_000L) return
            // A batch's results may repeat a timestamp in a slow HAL; the recorded clip's own clock is what counts.
            val live = Live(
                (windowFrames - 1) * 1e9 / (t - windowStart),
                result[TotalCaptureResult.SENSOR_EXPOSURE_TIME], result[TotalCaptureResult.SENSOR_SENSITIVITY],
                result[TotalCaptureResult.LENS_FOCUS_DISTANCE], result[TotalCaptureResult.SENSOR_ROLLING_SHUTTER_SKEW],
                brightness, clipped,
            )
            windowFrames = 0
            main.post { listener.onLive(live) }
        }

        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) = Unit
    }

    // --- Metering and the manual exposure test

    /** Lets automatic exposure and focus settle, then holds both, by hand where the camera obeys. */
    private fun meter(gen: Int, probe: Boolean, focusOnly: Boolean = false) {
        val before = controls
        ready = false
        val kept = if (focusOnly && before.manual) before.exposureNs to before.iso else null
        status(if (focusOnly) "Focusing…" else "Metering…")
        controls = before.copy(manual = false, aeLock = false, focus = if (before.focus == Focus.MANUAL) Focus.MANUAL else Focus.AUTO)
        submit()
        val lockFocus = before.focus != Focus.MANUAL && mode!!.key !in noFocusLock
        if (before.focus == Focus.LOCKED && lockFocus) focusTrigger(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
        later(gen, 1300) {
            val r = latest
            val metered = r?.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME) to r?.get(TotalCaptureResult.SENSOR_SENSITIVITY)
            log("metered ${metered.first} ns, ISO ${metered.second}, focus ${r?.get(TotalCaptureResult.LENS_FOCUS_DISTANCE)}")
            if (lockFocus) {
                focusTrigger(CameraMetadata.CONTROL_AF_TRIGGER_START)
                controls = controls.copy(focus = Focus.LOCKED)
            }
            later(gen, 500) {
                val (ns, iso) = metered
                val l = limits!!
                val target = if (ns != null && iso != null) longestShutter(ns, iso, l.exposures, l.isos) else null
                when {
                    kept != null -> settle(kept)
                    target == null -> settle(null)
                    !probe -> settle(target.takeIf { support != ManualSupport.IGNORED && support != null })
                    else -> probe(gen, target)
                }
            }
        }
    }

    private fun probe(gen: Int, target: Pair<Long, Int>) {
        if (mode!!.key in noManual) {
            support = ManualSupport.IGNORED
            return settle(null)
        }
        stage = Stage.PROBING
        status("Testing manual exposure…")
        val short = maxOf(target.first / 8, limits!!.exposures.first)
        shoot(gen, target.first, target.second) { long ->
            shoot(gen, short, target.second) { dark ->
                val verdict = judgeManual(long, dark)
                log("manual probe: $long, $dark -> $verdict")
                support = verdict
                settle(target.takeIf { verdict != ManualSupport.IGNORED })
            }
        }
    }

    private fun shoot(gen: Int, ns: Long, iso: Int, done: (ProbeShot) -> Unit) {
        controls = controls.copy(manual = true, exposureNs = ns, iso = iso)
        submit()
        awaitExposure(gen, ns, SystemClock.elapsedRealtime() + 2500) { reported ->
            // The preview shows a frame a little after its report.
            later(gen, 400) { measurePreview { done(ProbeShot(ns, reported, it)) } }
        }
    }

    /** Waits until the camera reports [ns], or until [deadline]; how many frames that takes differs a lot. */
    private fun awaitExposure(gen: Int, ns: Long, deadline: Long, done: (Long?) -> Unit): Unit = later(gen, 100) {
        val reported = latest?.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME)
        val there = reported != null && abs(reported - ns) <= ns / 10
        if (there || SystemClock.elapsedRealtime() > deadline) done(reported) else awaitExposure(gen, ns, deadline, done)
    }

    private fun settle(target: Pair<Long, Int>?) {
        controls = if (target != null) {
            controls.copy(manual = true, exposureNs = target.first, iso = target.second)
        } else controls.copy(manual = false, aeLock = false)
        submit()
        // Without manual exposure, automatic exposure needs a moment to come back before it is held.
        later(generation, if (target == null) 900 else 0) {
            if (target == null) {
                controls = controls.copy(aeLock = true)
                submit()
            }
            ready = true
            // Some drivers take a moment to fall over a request.
            later(generation, 3000) { stage = Stage.RUNNING }
            log("ready: support=$support $controls")
            val l = limits!!
            val s = support
            val k = controls
            main.post {
                listener.onStatus(null)
                listener.onReady(l, s, k)
            }
        }
    }

    /** Mean brightness of the preview, 0..255, read back from the screen surface. */
    private fun measurePreview(done: (Double?) -> Unit) {
        val gen = generation
        val small = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
        val requested = runCatching {
            PixelCopy.request(view, small, { code ->
                if (gen != generation) return@request
                if (code == PixelCopy.SUCCESS) {
                    val px = IntArray(64 * 36)
                    small.getPixels(px, 0, 64, 0, 0, 64, 36)
                    var sum = 0.0
                    var hot = 0
                    for (p in px) {
                        val r = p shr 16 and 255
                        val g = p shr 8 and 255
                        val b = p and 255
                        sum += 0.299 * r + 0.587 * g + 0.114 * b
                        if (maxOf(r, g, b) >= 252) hot++
                    }
                    brightness = sum / px.size
                    clipped = hot.toDouble() / px.size
                    done(brightness)
                } else done(null)
            }, handler)
        }.isSuccess
        if (!requested) done(null)
    }

    private fun watchPreview(gen: Int, before: Long = SystemClock.elapsedRealtime()): Unit = later(gen, 600) {
        val now = SystemClock.elapsedRealtime()
        // When this thread itself was held up, the results are waiting behind it.
        val heldUp = now - before > 1500
        if (heldUp && lastResult != 0L) lastResult = now
        if (stage != Stage.STARTING && now - lastResult > 3000) throw IllegalStateException("no more pictures arrive")
        if (ready) measurePreview {}
        watchPreview(gen, now)
    }

    // --- Helpers

    private fun limits(c: CameraCharacteristics, mode: CaptureMode): Limits {
        val e = c[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(100_000L, mode.frameNs)
        val i = c[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
        val ev = c[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE] ?: Range(0, 0)
        val zoom = if (Build.VERSION.SDK_INT >= 30) c[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE] else null
        val maxZoom = zoom?.upper ?: c[CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM] ?: 1f
        return Limits(
            minOf(e.lower, mode.longestNs)..minOf(e.upper, mode.longestNs), i.lower..i.upper, ev.lower..ev.upper,
            c[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: 0f,
            c[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f,
            1f..minOf(maxZoom, 8f).coerceAtLeast(1f),
        )
    }

    /** A tenth of the picture around a preview point, in sensor coordinates. */
    private fun region(c: CameraCharacteristics, x: Float, y: Float): Array<MeteringRectangle>? {
        val a = c[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE] ?: return null
        val p = Region(x.toDouble(), y.toDouble(), x.toDouble(), y.toDouble()).toStored(rotation)
        val zoom = if (Build.VERSION.SDK_INT >= 30) 1f else controls.zoom
        val w = a.width() / zoom
        val h = w * 9 / 16 // the 16:9 picture is cut from the middle of the sensor
        val left = (a.width() - w) / 2
        val top = (a.height() - h) / 2
        val size = (w / 10).toInt()
        val rx = (left + p.left * w - size / 2).toInt().coerceIn(0, a.width() - size)
        val ry = (top + p.top * h - size / 2).toInt().coerceIn(0, a.height() - size)
        return arrayOf(MeteringRectangle(rx, ry, size, size, MeteringRectangle.METERING_WEIGHT_MAX))
    }

    private fun later(gen: Int, ms: Long, block: () -> Unit) {
        handler.postDelayed({ guarded(gen, block) }, ms)
    }

    /** Runs [block] unless this session is over; a camera that fails meanwhile ends the session. */
    private fun guarded(gen: Int, block: () -> Unit) {
        if (gen != generation) return
        try {
            block()
        } catch (e: Exception) {
            broke("The camera stopped: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun log(line: String) = CameraLog.add(context, line)
    private fun status(text: String) = main.post { listener.onStatus(text) }
    private fun error(message: String) {
        log("error: $message")
        main.post {
            listener.onStatus(null)
            listener.onError(message)
        }
    }

    private companion object {
        /** How long the camera service gets to come back. */
        const val SERVICE_WAIT = 15_000L
    }
}
