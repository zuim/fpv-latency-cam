package org.fpvlatency.cam.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Size
import android.view.SurfaceHolder
import kotlin.math.abs

/** One way this phone can record: a camera, a size, a fixed frame rate and the kind of session it needs. */
data class CaptureMode(
    val cameraId: String,
    val lens: String,
    val size: Size,
    val fps: Int,
    /** Needs Android's constrained high-speed session, where manual exposure is up to the camera. */
    val highSpeed: Boolean,
    /** The camera promises manual exposure in normal sessions. */
    val manualSensor: Boolean,
) {
    val key get() = "$cameraId/${size.width}x${size.height}/$fps/${if (highSpeed) "hs" else "std"}"
    val short get() = "${size.height}p · $fps fps"
    val title get() = "$fps fps · ${size.width}×${size.height}"
    val detail get() = lens + when {
        !highSpeed && manualSensor -> " · manual exposure"
        highSpeed -> " · high speed"
        else -> " · auto exposure"
    }
    val frameNs get() = 1_000_000_000L / fps

    /**
     * The longest exposure that keeps the rate. High-speed sensors need a rest of the frame for themselves: a Poco F8 Ultra
     * takes 1/480 s when asked, but falls from 481 to 465 fps for it.
     */
    val longestNs get() = if (highSpeed) frameNs * 96 / 100 else frameNs
}

class Encoder(val name: String, val mime: String, val bitrate: Int)

object CaptureModes {
    /** Everything usable for measuring, best first. */
    fun find(context: Context): List<CaptureMode> {
        val manager = context.getSystemService(CameraManager::class.java)!!
        val modes = ArrayList<CaptureMode>()
        val listed = manager.cameraIdList.toList()
        for (id in listed + extraLenses(manager, listed)) {
            val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val map = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: continue
            val caps = c[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES] ?: IntArray(0)
            val manual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
            val lens = lens(id, c)

            if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO in caps) {
                for (size in map.highSpeedVideoSizes) for (r in map.getHighSpeedVideoFpsRangesFor(size)) {
                    if (r.lower == r.upper) modes += CaptureMode(id, lens, size, r.upper, true, manual)
                }
            }

            val rates = (c[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES] ?: emptyArray())
                .filter { it.lower == it.upper && it.upper >= 24 }.map { it.upper }.distinct()
            val previews = map.getOutputSizes(SurfaceHolder::class.java)?.toSet() ?: emptySet()
            for (size in map.getOutputSizes(MediaCodec::class.java) ?: emptyArray()) {
                if (size.width * 9 != size.height * 16 || size.height !in 720..2160 || size !in previews) continue
                val fastest = map.getOutputMinFrameDuration(MediaCodec::class.java, size)
                for (fps in rates) if (fastest <= 1_010_000_000L / fps) modes += CaptureMode(id, lens, size, fps, false, manual)
            }
        }
        val usable = modes.distinct().filter { encoder(it) != null }
        val back = usable.filter { !it.lens.startsWith("Front") }
        // Slow modes are only offered on phones that have nothing better.
        val fast = back.ifEmpty { usable }.let { all -> all.filter { it.fps >= 60 }.ifEmpty { all } }
        // Tiny pictures only where there are no larger ones.
        val large = fast.filter { it.size.height >= 720 }.ifEmpty { fast }
        return large.sortedWith(
            compareByDescending<CaptureMode> { it.fps }
                .thenBy { it.cameraId !in listed }
                .thenBy { abs(it.size.height - 1080) }
                .thenBy { it.highSpeed } // at equal speed the normal session is the one with real manual control
                .thenBy { it.cameraId.toIntOrNull() ?: 99 },
        )
    }

    /** Android's own table of high-speed modes, hidden from its documentation: width, height, min fps, max fps, batch. */
    private fun highSpeedTable(c: CameraCharacteristics): List<List<Int>> {
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        val key = CameraCharacteristics.Key("android.control.availableHighSpeedVideoConfigurations", IntArray::class.java)
        return runCatching { c[key] }.getOrNull()?.toList()?.chunked(5).orEmpty()
    }

    /** How many frames the driver takes in one batch for [mode], when it says so. */
    fun batchLimit(c: CameraCharacteristics, mode: CaptureMode): Int? = highSpeedTable(c)
        .firstOrNull { it.size == 5 && it[0] == mode.size.width && it[1] == mode.size.height && it[2] == mode.fps && it[3] == mode.fps }?.get(4)

    /** Cameras a phone answers for without listing them. Many makers keep single lenses to themselves this way. */
    private fun unlisted(manager: CameraManager, listed: List<String>) = (0..9).map { "$it" }.filter { it !in listed }.mapNotNull { id ->
        runCatching { id to manager.getCameraCharacteristics(id) }.getOrNull()
            ?.takeIf { (_, c) -> c[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_BACK && c.physicalCameraIds.isEmpty() }
    }

    private fun focal(c: CameraCharacteristics) = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.minOrNull()

    /** Unlisted lenses that see something other than the listed cameras do. */
    private fun extraLenses(manager: CameraManager, listed: List<String>): List<String> {
        val known = listed.mapNotNull { runCatching { focal(manager.getCameraCharacteristics(it)) }.getOrNull() }
        return unlisted(manager, listed).filter { (_, c) -> focal(c) !in known }.map { it.first }
    }

    /**
     * The unlisted camera that is just the main sensor of [mode]'s camera, when that one joins several lenses and
     * the sensor runs the mode by itself.
     */
    fun sensorOf(manager: CameraManager, mode: CaptureMode): String? {
        val c = manager.getCameraCharacteristics(mode.cameraId)
        if (c.physicalCameraIds.isEmpty()) return null
        return unlisted(manager, manager.cameraIdList.toList()).firstOrNull { (_, u) ->
            focal(u) == focal(c) && u[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]?.let { map ->
                mode.size in map.highSpeedVideoSizes && map.getHighSpeedVideoFpsRangesFor(mode.size).any { it.lower == mode.fps && it.upper == mode.fps }
            } == true
        }?.first
    }

    private fun lens(id: String, c: CameraCharacteristics): String {
        val side = when (c[CameraCharacteristics.LENS_FACING]) {
            CameraMetadata.LENS_FACING_FRONT -> "Front"
            CameraMetadata.LENS_FACING_EXTERNAL -> "External"
            else -> "Back"
        }
        val f = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.minOrNull()
        val sensor = c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]
        val mm = if (f != null && sensor != null) (f * 43.27 / Math.hypot(sensor.width.toDouble(), sensor.height.toDouble())).toInt() else null
        return "$side $id" + (mm?.let { " ($it mm)" } ?: "")
    }

    /**
     * An encoder that keeps up with [mode], in hardware if there is one. H.264 comes first because every phone
     * and editor reads it.
     */
    fun encoder(mode: CaptureMode, hevc: Boolean = false): Encoder? {
        val (w, h) = mode.size.width to mode.size.height
        val wanted = (w.toLong() * h * mode.fps / 5).coerceIn(20_000_000L, 160_000_000L).toInt()
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
        val mimes = listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC).let { if (hevc) it.reversed() else it }
        fun hardware(info: MediaCodecInfo) =
            if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else !info.name.startsWith("OMX.google.") && !info.name.startsWith("c2.android.")
        for (inHardware in listOf(true, false)) for (mime in mimes) {
            for (info in encoders) {
                if (hardware(info) != inHardware || mime !in info.supportedTypes) continue
                val video = info.getCapabilitiesForType(mime).videoCapabilities ?: continue
                if (runCatching { video.areSizeAndRateSupported(w, h, mode.fps.toDouble()) }.getOrDefault(false)) {
                    return Encoder(info.name, mime, video.bitrateRange.clamp(wanted))
                }
            }
        }
        return null
    }

    /** What the cameras of this phone say about themselves, for bug reports. */
    fun describe(context: Context): String = buildString {
        append("${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT}\n")
        val manager = context.getSystemService(CameraManager::class.java)!!
        val listed = manager.cameraIdList.toList()
        // Some phones answer for lenses they do not list.
        for (id in (listed + (0..9).map { "$it" }).distinct()) {
            val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            append("\n== ${lens(id, c)}${if (id in listed) "" else " (not listed)"}\n")
            val caps = c[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES] ?: IntArray(0)
            append("level ${c[CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL]}, capabilities ${caps.joinToString()}\n")
            append("exposure ${c[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]} ns, ISO ${c[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]}\n")
            append("focus: min ${c[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE]} dpt, modes ${c[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.joinToString()}\n")
            append("physical ids ${c.physicalCameraIds.joinToString()}\n")
            append("fps ranges ${c[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]?.joinToString()}\n")
            val map = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: continue
            for (size in runCatching { map.highSpeedVideoSizes }.getOrNull() ?: emptyArray()) {
                append("high speed $size: ${map.getHighSpeedVideoFpsRangesFor(size).joinToString()}\n")
            }
            append("high speed table: ${highSpeedTable(c).joinToString(" ") { it.joinToString("/") }}\n")
            for (size in map.getOutputSizes(MediaCodec::class.java) ?: emptyArray()) {
                val ns = map.getOutputMinFrameDuration(MediaCodec::class.java, size)
                if (size.height in 720..2160 && ns > 0) append("normal $size: up to ${1_000_000_000L / ns} fps\n")
            }
        }
        fun names(keys: (CameraCharacteristics) -> List<String>) =
            listed.flatMap { id -> runCatching { keys(manager.getCameraCharacteristics(id)) }.getOrDefault(emptyList()) }.distinct()
        append("\nSession keys: ${names { c -> c.availableSessionKeys.orEmpty().map { it.name } }.joinToString()}\n")
        append("\nPrivate request keys: ${names { c -> c.availableCaptureRequestKeys.map { it.name } }.filter { !it.startsWith("android.") }.joinToString()}\n")
        append("\n\n== Modes offered\n")
        find(context).forEach { append("${it.key}: ${it.detail}, ${encoder(it)?.name}\n") }
    }
}
