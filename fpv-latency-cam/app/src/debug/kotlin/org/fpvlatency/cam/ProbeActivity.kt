package org.fpvlatency.cam

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import org.fpvlatency.cam.camera.CaptureMode
import org.fpvlatency.cam.camera.ClipRecorder
import org.fpvlatency.cam.camera.Recorder
import org.fpvlatency.cam.ui.Framing
import org.fpvlatency.cam.video.Analysis
import org.fpvlatency.cam.video.VideoFrames
import org.fpvlatency.core.Method
import org.fpvlatency.core.Timing
import java.io.File

/**
 * One camera attempt with settings from the command line, for finding out what a driver takes:
 *
 *     adb shell am start -W -n org.fpvlatency.cam/.ProbeActivity --es size 1280x720 --ei fps 480 --ef zoom 1.1
 *
 * `--ez analyze true` reads the last recording instead. The answer is in the log under "FpvProbe", the recording in cache/probe.mp4. Debug builds only.
 */
class ProbeActivity : Activity(), SurfaceHolder.Callback {
    private val thread = HandlerThread("probe").apply { start() }
    private val handler = Handler(thread.looper)
    private lateinit var view: SurfaceView
    private lateinit var size: Size
    private var started = false
    private var over = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var recorder: Recorder? = null
    private var reader: ImageReader? = null
    private val birth = SystemClock.elapsedRealtime()
    private var results = 0
    private var failures = 0
    private var latest: TotalCaptureResult? = null

    private fun say(line: String) = Log.i("FpvProbe", "${SystemClock.elapsedRealtime() - birth} ms: $line")
    private fun text(name: String, otherwise: String) = intent.getStringExtra(name) ?: otherwise
    private fun flag(name: String, otherwise: Boolean) = intent.getBooleanExtra(name, otherwise)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        size = Size.parseSize(text("size", "1280x720"))
        view = SurfaceView(this)
        val shown = Size.parseSize(text("previewSize", "$size"))
        view.holder.setFixedSize(shown.width, shown.height)
        view.holder.addCallback(this)
        setContentView(FrameLayout(this).apply { addView(view, FrameLayout.LayoutParams(1280, 720)) })
        say("begin ${intent.extras?.keySet()?.joinToString { "$it=${@Suppress("DEPRECATION") intent.extras!!.get(it)}" }}")
    }

    override fun surfaceCreated(h: SurfaceHolder) = Unit
    override fun surfaceDestroyed(h: SurfaceHolder) = Unit
    override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, height: Int) {
        if (started) return
        started = true
        if (flag("analyze", false)) return analyze().let { }
        handler.post { runCatching { begin() }.onFailure { end("FAILED $it") } }
    }

    /** Reads the last recording the way the app does, without the camera. */
    private fun analyze() = handler.post {
        val file = File(cacheDir, text("file", "probe.mp4"))
        val alone = SystemClock.elapsedRealtime()
        runCatching { VideoFrames(file).use { v -> v.read(0, v.timesUs.size - 1) { _, _, _, _, _ -> } } }
        say("decoding alone ${SystemClock.elapsedRealtime() - alone} ms")
        val start = SystemClock.elapsedRealtime()
        runCatching { Analysis.run(file, Framing.SOURCE, Framing.DISPLAY, Method.AUTO) {  } }
            .onSuccess { end("OK ${it.source.size} frames read in ${SystemClock.elapsedRealtime() - start} ms, brightness ${it.source.average()} and ${it.display.average()}, unread ${it.source.count(Float::isNaN)}, flashes ${it.flashes.joinToString(" ") { f -> "${f.source}+${f.display?.minus(f.source)}" }}, sum ${it.source.contentHashCode()} ${it.display.contentHashCode()}") }
            .onFailure { end("FAILED after ${SystemClock.elapsedRealtime() - start} ms: ${it.stackTraceToString().take(900)}") }
    }

    @SuppressLint("MissingPermission")
    private fun begin() {
        val manager = getSystemService(CameraManager::class.java)!!
        val id = text("cam", "0")
        val c = manager.getCameraCharacteristics(id)
        val fps = intent.getIntExtra("fps", 480)
        val mode = CaptureMode(id, "probe", size, fps, flag("hs", true), true)
        val preview: Surface? = when (text("preview", "screen")) {
            "screen" -> view.holder.surface
            "offscreen" -> ImageReader.newInstance(size.width, size.height, ImageFormat.PRIVATE, 12, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).also {
                reader = it
                it.setOnImageAvailableListener({ r -> runCatching { r.acquireLatestImage()?.close() } }, handler)
            }.surface
            else -> null
        }
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                runCatching { connect(camera, c, mode, preview) }.onFailure { end("FAILED $it") }
            }
            override fun onDisconnected(camera: CameraDevice) = end("FAILED disconnected")
            override fun onError(camera: CameraDevice, code: Int) = end("FAILED error $code after $results results")
        }, handler)
        handler.postDelayed({ end("FAILED took too long, $results results") }, 15_000)
    }

    private fun request(c: CameraCharacteristics, mode: CaptureMode, preview: Surface?, encoder: Surface?): CaptureRequest {
        val b = device!!.createCaptureRequest(intent.getIntExtra("template", CameraDevice.TEMPLATE_RECORD))
        listOfNotNull(preview, encoder).forEach(b::addTarget)
        b[CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE] = Range(intent.getIntExtra("minFps", mode.fps), mode.fps)
        b[CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE] = 0
        val zoom = intent.getFloatExtra("zoom", 1f)
        if (zoom != 1f) b[CaptureRequest.CONTROL_ZOOM_RATIO] = zoom
        val active = c[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]!!
        /** Keeps the given parts of the width and height, around the middle. */
        fun part(name: String): Rect? = intent.getStringExtra(name)?.split('x')?.map { it.toFloat() }?.let { (w, h) ->
            val pw = (active.width() * w).toInt()
            val ph = (active.height() * h).toInt()
            val x = (active.width() - pw) / 2
            val y = (active.height() - ph) / 2
            Rect(x, y, x + pw, y + ph)
        }
        part("crop")?.let { b[CaptureRequest.SCALER_CROP_REGION] = it }
        part("ae")?.let { b[CaptureRequest.CONTROL_AE_REGIONS] = arrayOf(MeteringRectangle(it, 1000)) }
        intent.getStringExtra("exposure")?.let {
            b[CaptureRequest.CONTROL_AE_MODE] = 0
            b[CaptureRequest.SENSOR_EXPOSURE_TIME] = it.toLong()
            b[CaptureRequest.SENSOR_SENSITIVITY] = intent.getIntExtra("iso", 800)
            b[CaptureRequest.SENSOR_FRAME_DURATION] = mode.frameNs
        }
        // name=i:1;name=b:1;name=f:1.5;name=l:5;name=s:text
        for (part in text("keys", "").split(';').filter { it.isNotBlank() }) {
            val (name, value) = part.split('=', limit = 2)
            val v = value.substring(2)
            runCatching {
                when (value[0]) {
                    'i' -> b.set(CaptureRequest.Key(name, Int::class.javaObjectType), v.toInt())
                    'b' -> b.set(CaptureRequest.Key(name, Byte::class.javaObjectType), v.toByte())
                    'f' -> b.set(CaptureRequest.Key(name, Float::class.javaObjectType), v.toFloat())
                    'l' -> b.set(CaptureRequest.Key(name, Long::class.javaObjectType), v.toLong())
                    else -> b.set(CaptureRequest.Key(name, ByteArray::class.java), "$v\u0000".toByteArray())
                }
            }.onFailure { say("$name refused: $it") }
        }
        return b.build()
    }

    private fun connect(camera: CameraDevice, c: CameraCharacteristics, mode: CaptureMode, preview: Surface?) {
        val rec = if (flag("encoder", true)) ClipRecorder(mode, flag("hevc", false), handler) { end("FAILED encoder: $it") } else null
        recorder = rec
        val r = request(c, mode, preview, rec?.surface)
        val config = SessionConfiguration(
            intent.getIntExtra("type", if (mode.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR),
            listOfNotNull(preview, rec?.surface).map { OutputConfiguration(it) }, { handler.post(it) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    say("configured")
                    runCatching {
                        if (s is CameraConstrainedHighSpeedCaptureSession) {
                            val list = s.createHighSpeedRequestList(r)
                            say("android's batch ${list.size}")
                            s.setRepeatingBurst(if (flag("single", true)) list.take(1) else list, callback, handler)
                        } else s.setRepeatingRequest(r, callback, handler)
                    }.onFailure { return end("FAILED $it") }
                    handler.postDelayed({ record(rec) }, 2500)
                }
                override fun onConfigureFailed(s: CameraCaptureSession) = end("FAILED session refused")
            },
        )
        if (flag("announce", true)) config.sessionParameters = r
        camera.createCaptureSession(config)
    }

    private val callback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult) {
            if (results++ == 0) say("first result")
            latest = r
        }
        override fun onCaptureFailed(s: CameraCaptureSession, q: CaptureRequest, f: CaptureFailure) {
            if (failures++ == 0) say("first failed capture, reason ${f.reason}")
        }
    }

    private fun record(rec: Recorder?) {
        if (over) return
        val r = latest
        say("$results results, $failures failed, ${r?.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME)} ns, ISO ${r?.get(TotalCaptureResult.SENSOR_SENSITIVITY)}, skew ${r?.get(TotalCaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)}")
        if (r == null) return end("FAILED no results")
        if (rec == null) return end("OK without recording")
        val file = File(cacheDir, "probe.mp4")
        runCatching { rec.start(file, 0) }.onFailure { return end("FAILED $it") }
        handler.postDelayed({
            if (over) return@postDelayed
            val ok = rec.stop()
            if (!ok) return@postDelayed end("FAILED nothing recorded")
            val note = runCatching {
                VideoFrames(file).use { v -> Timing(v.timesUs).let { "${v.timesUs.size} frames at ${it.fileFps} fps, ${it.droppedFrames} dropped, ${file.length() / 1000} kB" } }
            }.getOrElse { "unreadable: $it" }
            end("OK recorded $note")
        }, intent.getLongExtra("ms", 2000))
    }

    private fun end(how: String) {
        if (over) return
        over = true
        say("RESULT $how")
        handler.post {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { recorder?.release() }
            runCatching { reader?.close() }
            thread.quitSafely()
            runOnUiThread { finish() }
        }
    }

    override fun onStop() {
        if (thread.isAlive) handler.post { end("FAILED stopped") }
        super.onStop()
    }
}
