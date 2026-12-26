package org.fpvlatency.cam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import org.fpvlatency.cam.ui.Framing
import org.fpvlatency.cam.video.Analysis
import org.fpvlatency.cam.video.VideoFrames
import org.fpvlatency.core.Method
import org.fpvlatency.core.Timing
import org.fpvlatency.core.fmt
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Tries to start the fast modes and notes what each way did. A way that takes the camera down is just one more result:
 * the lab waits until the camera service is back and goes on. Where none of the usual ways runs the fastest mode, it goes
 * through many more that tell what breaks it.
 *
 * [run] blocks; call it from a thread of its own. [screen] has to deliver the preview surface in the given size.
 */
class CameraLab(private val context: Context, private val screen: (Size) -> Surface?, private val report: (Step) -> Unit) {
    class Step(val number: Int, val of: Int, val mode: CaptureMode, val way: String, val result: String?, val ok: Boolean)

    private class Trouble(message: String) : Exception(message)
    private class Outcome(val fps: Double, val recorded: Double?)

    @Volatile var stopped = false

    private val manager = context.getSystemService(CameraManager::class.java)!!
    private val learned = context.getSharedPreferences("camera-learned", Context.MODE_PRIVATE)
    private val thread = HandlerThread("lab").apply { start() }
    private val handler = Handler(thread.looper)
    private val scratch = File(context.cacheDir, "lab.mp4")
    private var number = 0
    private var total = 0
    private var decodeTested = false

    /** The last way failed, so the service may be about to restart. */
    private var shaken = false

    /** The modes that ran, with preview and recording at full speed. */
    fun run(): List<CaptureMode> {
        val good = ArrayList<CaptureMode>()
        try {
            log("== lab, ${Build.MODEL}, heat ${heat()}")
            if (!awaitService()) {
                log("the camera service does not answer")
                return good
            }
            val modes = CaptureModes.find(context)
            val main = modes.filter { it.cameraId == modes.firstOrNull()?.cameraId }
            fun at(fps: Int) = main.firstOrNull { it.fps == fps }

            // Slower modes first: they tell whether fast sessions work at all, and cannot be lost to a crash later.
            val warmUp = listOfNotNull(main.firstOrNull { !it.highSpeed }, at(120), at(240))
            val fastest = main.firstOrNull()?.takeIf { it.fps > 240 }
            val other = modes.filter { it.cameraId != main.firstOrNull()?.cameraId && it.highSpeed }.distinctBy { it.cameraId }.take(2)
            val deep = fastest?.let { Recipe.experiments(manager, it) }.orEmpty()
            total = (warmUp + listOfNotNull(fastest) + other).sumOf { Recipe.forMode(manager, it).size }
            for (m in warmUp) if (search(m)) good += m
            if (fastest != null && search(fastest)) good += fastest
            else if (fastest != null) {
                total += deep.size
                val worked = deep.filter { r -> tryWay(fastest, r) && r.usable }
                // The plainest way that works is the one to keep.
                worked.minByOrNull { it.store().length }?.let {
                    keep(fastest, it)
                    good += fastest
                }
            }
            for (m in other) if (search(m)) good += m
            log("== lab over, good: ${good.joinToString { it.key }}")
        } catch (e: Exception) {
            log("lab broke off: $e")
        } finally {
            scratch.delete()
            thread.quitSafely()
        }
        return good
    }

    /** Tries the usual ways for [mode] until one works. */
    private fun search(mode: CaptureMode): Boolean {
        val ways = Recipe.forMode(manager, mode)
        ways.forEachIndexed { i, r ->
            if (tryWay(mode, r)) {
                keep(mode, r)
                total -= ways.size - 1 - i
                return true
            }
        }
        return false
    }

    private fun keep(mode: CaptureMode, r: Recipe) {
        log("keeping \"${r.name}\" for ${mode.key}")
        learned.edit().putString("way " + mode.key, r.store()).putString("way", r.store()).apply()
    }

    private fun tryWay(mode: CaptureMode, r: Recipe): Boolean {
        if (stopped) return false
        number++
        report(Step(number, total, mode, r.name, null, false))
        if (!awaitService()) {
            log("$number ${mode.key} \"${r.name}\": not run, the camera service does not come back")
            report(Step(number, total, mode, r.name, "not run", false))
            return false
        }
        val notes = ArrayList<String>()
        val result = try {
            val o = attempt(mode, r, notes)
            val slow = o.recorded != null && o.recorded < mode.fps * 0.95
            log("$number ${mode.key} \"${r.name}\": ${if (slow) "SLOW" else "OK"}, ${notes.joinToString()}")
            report(Step(number, total, mode, r.name, "${fmt(o.recorded ?: o.fps, 0)} fps", !slow))
            !slow
        } catch (e: Exception) {
            val why = if (e is Trouble) e.message!! else "$e"
            log("$number ${mode.key} \"${r.name}\": FAILED, $why${if (notes.isEmpty()) "" else " after ${notes.joinToString()}"}")
            report(Step(number, total, mode, r.name, why, false))
            // A driver that fell over needs a moment even when its service answers again.
            shaken = true
            nap(1500)
            false
        }
        nap(700)
        return result
    }

    // The screen that runs the lab asks for the permission first.
    private fun attempt(mode: CaptureMode, r: Recipe, notes: MutableList<String>): Outcome {
        val o = record(mode, r, notes)
        // Only now that the camera is closed: phones run out of video hardware when both work at once.
        if (o.recorded != null && !decodeTested && mode.fps >= 240) testDecoding(mode)
        return o
    }

    @SuppressLint("MissingPermission")
    private fun record(mode: CaptureMode, r: Recipe, notes: MutableList<String>): Outcome {
        val trouble = AtomicReference<String?>()
        val start = SystemClock.elapsedRealtime()
        fun clock() = "${SystemClock.elapsedRealtime() - start} ms"
        fun healthy() = trouble.get()?.let { throw Trouble(it) }

        /** Waits for [ms], or until [done]; an error of the camera ends it at once. */
        fun pause(ms: Long, done: () -> Boolean = { false }): Boolean {
            val end = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < end) {
                healthy()
                if (stopped) throw Trouble("stopped")
                if (done()) return true
                Thread.sleep(20)
            }
            healthy()
            return done()
        }

        val c = manager.getCameraCharacteristics(r.camera(mode))
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var recorder: Recorder? = null
        var reader: ImageReader? = null
        scratch.delete()
        try {
            val surface = if (r.offscreen) {
                if (Build.VERSION.SDK_INT < 29) throw Trouble("needs Android 10")
                ImageReader.newInstance(mode.size.width, mode.size.height, ImageFormat.PRIVATE, 12, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).also {
                    reader = it
                    it.setOnImageAvailableListener({ from -> runCatching { from.acquireLatestImage()?.close() } }, handler)
                }.surface
            } else screen(mode.size) ?: throw Trouble("no preview surface")

            val opened = AtomicReference<CameraDevice?>()
            manager.openCamera(r.camera(mode), object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) = opened.set(camera)
                override fun onDisconnected(camera: CameraDevice) {
                    trouble.compareAndSet(null, "camera disconnected at ${clock()}")
                    camera.close()
                }
                override fun onError(camera: CameraDevice, code: Int) {
                    trouble.compareAndSet(null, "camera error $code at ${clock()}")
                    camera.close()
                }
            }, handler)
            if (!pause(6000) { opened.get() != null }) throw Trouble("does not open")
            device = opened.get()!!

            recorder = onHandler {
                if (r.system) SystemRecorder(context, mode) else ClipRecorder(mode, r.hevc, handler) { trouble.compareAndSet(null, "encoder: $it") }
            }
            val rec = recorder!!
            fun request() = r.request(device!!, c, mode, surface, rec.surface, rec.recording) { if (it !in notes) notes += it }

            val configured = AtomicReference<CameraCaptureSession?>()
            val config = SessionConfiguration(
                if (mode.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR,
                listOfNotNull(surface.takeIf { r.preview }, rec.surface.takeIf { r.encoder }).map { OutputConfiguration(it) }, { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) = configured.set(s)
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        trouble.compareAndSet(null, "session refused at ${clock()}")
                    }
                },
            )
            if (r.announce) config.sessionParameters = request().build()
            device!!.createCaptureSession(config)
            if (!pause(6000) { configured.get() != null }) throw Trouble("session never configured")
            session = configured.get()!!
            notes += "configured at ${clock()}"

            val times = ArrayList<Long>()
            val latest = AtomicReference<TotalCaptureResult?>()
            val results = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, result: TotalCaptureResult) {
                    latest.set(result)
                    result[TotalCaptureResult.SENSOR_TIMESTAMP]?.let { synchronized(times) { times += it } }
                }
            }
            fun submit(b: CaptureRequest.Builder) {
                val s = session!!
                if (s is CameraConstrainedHighSpeedCaptureSession) {
                    val list = r.batch(s, b.build())
                    if (notes.none { it.startsWith("batch") }) notes += "batch of ${list.size}"
                    s.setRepeatingBurst(list, results, handler)
                } else s.setRepeatingRequest(b.build(), results, handler)
            }
            submit(request())
            if (!pause(5000) { latest.get() != null }) throw Trouble("no picture arrives")
            notes += "first picture at ${clock()}"
            pause(1500)
            val fps = synchronized(times) {
                val t = times.distinct().sorted()
                if (t.size < 2) 0.0 else (t.size - 1) * 1e9 / (t.last() - t.first())
            }
            val metered = latest.get()!!
            notes += "reports ${fmt(fps)} fps, ${metered[TotalCaptureResult.SENSOR_EXPOSURE_TIME]} ns, ISO ${metered[TotalCaptureResult.SENSOR_SENSITIVITY]}, " +
                "skew ${metered[TotalCaptureResult.SENSOR_ROLLING_SHUTTER_SKEW]}"

            var recorded: Double? = null
            if (r.encoder) {
                onHandler { rec.start(scratch, 0) }
                if (r.changes) submit(request())
                pause(2200)
                val ok = onHandler { rec.stop() }
                healthy()
                if (r.changes) submit(request())
                if (!ok) throw Trouble("nothing recorded")
                VideoFrames(scratch).use { v ->
                    val t = Timing(v.timesUs)
                    recorded = t.fileFps
                    notes += "recorded ${v.timesUs.size} frames at ${fmt(t.fileFps)} fps, ${t.droppedFrames} dropped, ${scratch.length() / 1000} kB"
                }
            }

            // Last, as it may be what a driver does not survive.
            if (CameraMetadata.CONTROL_AE_MODE_OFF in (c[CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES] ?: IntArray(0))) {
                for (ns in listOf(mode.longestNs, mode.longestNs / 6)) {
                    val b = request()
                    b[CaptureRequest.CONTROL_AE_MODE] = CameraMetadata.CONTROL_AE_MODE_OFF
                    b[CaptureRequest.SENSOR_EXPOSURE_TIME] = ns
                    b[CaptureRequest.SENSOR_SENSITIVITY] = 800
                    b[CaptureRequest.SENSOR_FRAME_DURATION] = mode.frameNs
                    submit(b)
                    val since = synchronized(times) { times.size }
                    pause(700)
                    val got = latest.get()!!
                    notes += "asked $ns ns ISO 800, got ${got[TotalCaptureResult.SENSOR_EXPOSURE_TIME]} ns ISO ${got[TotalCaptureResult.SENSOR_SENSITIVITY]}" +
                        if (synchronized(times) { times.size } == since) " and no more pictures" else ""
                }
            }
            return Outcome(fps, recorded)
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { recorder?.let { onHandler { it.release() } } }
            runCatching { reader?.close() }
        }
    }

    /** Whether the phone reads its own recordings, and how fast. */
    private fun testDecoding(mode: CaptureMode) {
        decodeTested = true
        val line = runCatching {
            val start = SystemClock.elapsedRealtime()
            val a = Analysis.run(scratch, Framing.SOURCE, Framing.DISPLAY, Method.AUTO) {}
            val ms = SystemClock.elapsedRealtime() - start
            "${a.source.size} frames read in $ms ms, brightness ${fmt(a.source.average())} and ${fmt(a.display.average())}"
        }.getOrElse { "FAILED, $it" }
        log("analysis of a ${mode.key} recording: $line")
    }

    /** Waits for the camera service, after a failure until it has answered steadily: it may come and go while it restarts. */
    private fun awaitService(): Boolean {
        val start = SystemClock.elapsedRealtime()
        var steadySince = 0L
        var away = false
        while (SystemClock.elapsedRealtime() - start < 25_000 && !stopped) {
            val there = runCatching {
                manager.cameraIdList.isNotEmpty() && manager.getCameraCharacteristics(manager.cameraIdList[0]).availableCaptureRequestKeys.isNotEmpty()
            }.getOrDefault(false)
            val now = SystemClock.elapsedRealtime()
            if (!there) {
                away = true
                steadySince = 0
            } else {
                if (steadySince == 0L) steadySince = now
                if (now - steadySince >= if (shaken) 2000 else 0) {
                    if (away) log("the camera service was away for ${steadySince - start} ms")
                    shaken = false
                    return true
                }
            }
            Thread.sleep(200)
        }
        return false
    }

    /** Recorders belong to the handler's thread. */
    private fun <T> onHandler(block: () -> T): T {
        val result = AtomicReference<Result<T>?>()
        val done = CountDownLatch(1)
        handler.post {
            result.set(runCatching(block))
            done.countDown()
        }
        if (!done.await(8, TimeUnit.SECONDS)) throw Trouble("the recorder hangs")
        return result.get()!!.getOrThrow()
    }

    private fun nap(ms: Long) {
        val end = SystemClock.elapsedRealtime() + ms
        while (!stopped && SystemClock.elapsedRealtime() < end) Thread.sleep(50)
    }

    private fun heat() = if (Build.VERSION.SDK_INT >= 29) context.getSystemService(PowerManager::class.java)!!.currentThermalStatus else -1

    private fun log(line: String) = CameraLog.add(context, line)
}
