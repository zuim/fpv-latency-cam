package org.fpvlatency.cam.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Range
import android.view.Surface

/**
 * One way to start a camera session. Camera drivers differ in what they survive in fast modes, and a wrong guess
 * takes the whole camera down, so there are several to try.
 */
data class Recipe(
    val name: String,
    /** The recorder joins only when recording starts, as in Android's own tests. */
    val split: Boolean = false,
    /** The frame rate is announced while the session is set up. */
    val announce: Boolean = true,
    /** Every setting that keeps frames honest, from the first request. Not for high-speed sessions. */
    val honest: Boolean = false,
    /** One request at a time instead of Android's batch, for drivers that batch by themselves. */
    val single: Boolean = false,
    /** Names Xiaomi's camera app as the caller. Its drivers look the caller up and treat others differently. */
    val named: Boolean = false,
    /** Xiaomi's session purpose; its service sets one for other apps that leads into the multi-lens zoom. */
    val operation: Int? = null,
    /** Turns off picture processing that Xiaomi's service may add to other apps' videos. */
    val calm: Boolean = false,
    /** Android's own recorder instead of the app's encoder. */
    val system: Boolean = false,
    val hevc: Boolean = false,
    /** Another camera than the mode's: usually its main sensor alone, which phones hide behind a joined camera. */
    val sensor: String? = null,
    /** What the session is made of. Without both, or with [offscreen], it is only good for finding out what breaks. */
    val preview: Boolean = true,
    val encoder: Boolean = true,
    /** The preview goes to a buffer that is read at once, not to the screen. */
    val offscreen: Boolean = false,
    /**
     * Tells Xiaomi's driver that this is slow motion. Without it, exposure metering is set up for a taller picture than the
     * 720 lines the sensor sends at 480 fps, the driver refuses its own first request ("ROI 0, 0, 1280, 768") and dies.
     */
    val slowMotion: Boolean = false,
) {
    /** Whether requests differ between preview and recording. The private flags do on phones that have them. */
    val changes get() = split || Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)

    val usable get() = preview && encoder && !offscreen

    fun camera(mode: CaptureMode) = sensor ?: mode.cameraId

    /** A request with everything this way needs; exposure, focus and zoom are up to the caller. */
    fun request(
        device: CameraDevice, c: CameraCharacteristics, mode: CaptureMode, screen: Surface, recorder: Surface?, recording: Boolean, log: (String) -> Unit,
    ): CaptureRequest.Builder {
        val b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        if (preview) b.addTarget(screen)
        val both = encoder && (!split || recording)
        if (both) b.addTarget(recorder!!)
        b[CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE] = if (both) Range(mode.fps, mode.fps) else previewRange(c, mode)
        // Set when the session is made, and some phones have it on by default.
        b[CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE] = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF

        /** Sets a maker's private value where the camera lists it. Its number type is not told, so both are tried. */
        fun private(name: String, value: Int) {
            // Android 9 has no way to name a private key.
            if (Build.VERSION.SDK_INT < 29 || c.availableCaptureRequestKeys.none { it.name == name }) return
            runCatching { b.set(CaptureRequest.Key(name, Int::class.javaObjectType), value) }
                .recoverCatching { b.set(CaptureRequest.Key(name, Byte::class.javaObjectType), value.toByte()) }
                .onFailure { log("$name refused: $it") }
        }
        if (HFR_PREVIEW in c.requestKeys()) {
            // The flags Xiaomi's camera app switches between preview and recording.
            private(HFR_PREVIEW, if (recording) 0 else 1)
            private(RECORD_CONTROL, if (recording) 1 else 0)
        }
        if (named && Build.VERSION.SDK_INT >= 29 && CLIENT_NAME in c.requestKeys()) {
            runCatching { b.set(CaptureRequest.Key(CLIENT_NAME, ByteArray::class.java), "com.android.camera\u0000".toByteArray()) }
                .onFailure { log("$CLIENT_NAME refused: $it") }
        }
        operation?.let { private(OPERATION, it) }
        if (slowMotion) private(APP_MODULE, SLOW_MOTION)
        if (calm) for (key in PROCESSING) private(key, 0)
        return b
    }

    /** A preview alone may run slower where the phone lists such a range; the sensor keeps its speed. */
    private fun previewRange(c: CameraCharacteristics, mode: CaptureMode): Range<Int> {
        val fixed = Range(mode.fps, mode.fps)
        if (!mode.highSpeed) return fixed
        val map = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: return fixed
        return map.getHighSpeedVideoFpsRangesFor(mode.size).firstOrNull { it.upper == mode.fps && it.lower == 30 } ?: fixed
    }

    /** [r] as this session takes it. The first request of Android's batch is the one with both outputs. */
    fun batch(s: CameraConstrainedHighSpeedCaptureSession, r: CaptureRequest): List<CaptureRequest> =
        s.createHighSpeedRequestList(r).let { if (single) it.take(1) else it }

    /** For the settings; everything that makes this way differ, by name. */
    fun store() = listOfNotNull(
        "name=$name", "split".takeIf { split }, "silent".takeIf { !announce }, "honest".takeIf { honest }, "single".takeIf { single },
        "named".takeIf { named }, operation?.let { "operation=$it" }, "calm".takeIf { calm }, "system".takeIf { system }, "hevc".takeIf { hevc },
        sensor?.let { "sensor=$it" }, "slow".takeIf { slowMotion },
    ).joinToString("|")

    companion object {
        private const val HFR_PREVIEW = "xiaomi.hfrPreview.isHFRPreview"
        private const val RECORD_CONTROL = "xiaomi.video.recordControl"
        private const val CLIENT_NAME = "com.xiaomi.sessionparams.clientName"
        private const val APP_MODULE = "xiaomi.app.module"

        /** What Xiaomi's camera app sends there from its slow motion screen. */
        private const val SLOW_MOTION = 172
        private const val OPERATION = "com.xiaomi.sessionparams.operation"
        private val PROCESSING = listOf(
            "com.xiaomi.sessionparams.EnableVideoHDR", "com.xiaomi.sessionparams.enableLofic", "com.xiaomi.sessionparams.enableVideoSuperEis",
            "com.xiaomi.sessionparams.miviEisEnable", "org.codeaurora.qcamera3.sessionParameters.enableMFNR",
            "org.codeaurora.qcamera3.sessionParameters.HDRVideoMode", "org.codeaurora.qcamera3.sessionParameters.EnableAutoHDR",
        )

        private fun CameraCharacteristics.requestKeys() = availableCaptureRequestKeys.map { it.name }

        fun restore(text: String?): Recipe? {
            val parts = text?.split('|') ?: return null
            fun value(key: String) = parts.firstOrNull { it.startsWith("$key=") }?.substringAfter('=')
            return Recipe(
                value("name") ?: return null, "split" in parts, "silent" !in parts, "honest" in parts, "single" in parts, "named" in parts,
                value("operation")?.toIntOrNull(), "calm" in parts, "system" in parts, "hevc" in parts, value("sensor"), slowMotion = "slow" in parts,
            )
        }

        /** Whether there is a way for modes above 240 fps that is known to work, so that they need no trying out first. */
        fun knowsFastModes(manager: CameraManager, mode: CaptureMode) =
            mode.highSpeed && runCatching { APP_MODULE in manager.getCameraCharacteristics(mode.cameraId).requestKeys() }.getOrDefault(false)

        /** The ways worth trying for [mode], likeliest and gentlest first. */
        fun forMode(manager: CameraManager, mode: CaptureMode): List<Recipe> {
            if (!mode.highSpeed) return listOf(
                Recipe("full", honest = true), Recipe("plain"), Recipe("split", split = true, announce = false),
                Recipe("system recorder", split = true, system = true),
            )
            val c = manager.getCameraCharacteristics(mode.cameraId)
            // Where the driver wants single requests, Android's batch is the odd one out, and the other way round.
            val single = CaptureModes.batchLimit(c, mode) == 1
            val named = CLIENT_NAME in c.requestKeys()
            val sensor = runCatching { CaptureModes.sensorOf(manager, mode) }.getOrNull()
            // The main sensor alone goes first where a camera joins several: it cannot change lenses during a shot, and on a
            // Poco F8 Ultra the driver dies whenever a high-speed session of the joined camera is closed.
            val plain = listOfNotNull(sensor?.let { Recipe("sensor $it", single = single, sensor = it) }, Recipe("plain", single = single))
            val slow = if (APP_MODULE !in c.requestKeys()) emptyList() else listOfNotNull(
                sensor?.let { Recipe("sensor $it, slow motion", single = single, sensor = it, slowMotion = true) },
                Recipe("slow motion", single = single, slowMotion = true),
            )
            return (if (mode.fps > 240) slow + plain else plain + slow) + listOfNotNull(
                Recipe("as Xiaomi camera", single = single, named = true).takeIf { named },
                Recipe("system recorder", split = true, single = single, system = true),
                sensor?.let { Recipe("sensor $it, system recorder", split = true, single = single, system = true, named = named, sensor = it) },
                Recipe("other batch", single = !single),
                Recipe("split", split = true, announce = false),
            )
        }

        /** Every way that could tell something about [mode], each differing from "plain" in one or two things. */
        fun experiments(manager: CameraManager, mode: CaptureMode): List<Recipe> {
            val c = manager.getCameraCharacteristics(mode.cameraId)
            val single = CaptureModes.batchLimit(c, mode) == 1
            val named = CLIENT_NAME in c.requestKeys()
            val sensor = runCatching { CaptureModes.sensorOf(manager, mode) }.getOrNull()
            val out = ArrayList<Recipe>()
            for (id in listOf(sensor, null).distinct()) {
                fun add(name: String, r: Recipe) = out.add(r.copy(name = if (id == null) name else "sensor $id, $name", sensor = id))
                val plain = Recipe("", single = single)
                add("only preview", plain.copy(encoder = false))
                add("only preview, offscreen", plain.copy(encoder = false, offscreen = true))
                add("only recorder", plain.copy(preview = false))
                add("plain", plain)
                add("other batch", plain.copy(single = !single))
                add("split", plain.copy(split = true))
                add("not announced", plain.copy(announce = false))
                add("offscreen preview", plain.copy(offscreen = true))
                add("system recorder", plain.copy(split = true, system = true))
                add("system recorder, other batch", plain.copy(split = true, system = true, single = !single))
                add("H.265", plain.copy(hevc = true))
                if (APP_MODULE in c.requestKeys()) add("slow motion, system recorder", plain.copy(split = true, system = true, slowMotion = true))
                if (named) {
                    add("no processing", plain.copy(calm = true))
                    add("as Xiaomi camera", plain.copy(named = true))
                    add("as Xiaomi camera, no processing, high-speed purpose", plain.copy(named = true, calm = true, operation = 1))
                    add("as Xiaomi camera, normal purpose, system recorder", plain.copy(named = true, operation = 0, split = true, system = true))
                }
            }
            return out
        }
    }
}
