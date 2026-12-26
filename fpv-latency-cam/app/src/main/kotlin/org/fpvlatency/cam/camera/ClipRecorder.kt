package org.fpvlatency.cam.camera

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.view.Surface
import java.io.File

/** Turns what the camera writes into [surface] into a video between [start] and [stop]. */
interface Recorder {
    val surface: Surface
    val recording: Boolean
    val frames: Int
    fun start(file: File, rotation: Int)

    /** Ends the recording; false when nothing usable was written. */
    fun stop(): Boolean
    fun release()
}

/**
 * Android's own recorder, the route phone makers test slow motion with. It takes pictures only while it records,
 * so the camera must not send it any before.
 */
class SystemRecorder(private val context: Context, private val mode: CaptureMode) : Recorder {
    override val surface: Surface = MediaCodec.createPersistentInputSurface()
    private var recorder: MediaRecorder? = null
    override val recording get() = recorder != null

    /** Not known here; the finished file has them. */
    override val frames get() = -1

    init {
        // Preparing once gives the surface its size and format, which the camera asks for.
        val scratch = File(context.cacheDir, "prepare.mp4")
        try {
            prepared(scratch, 0).release()
        } catch (e: Exception) {
            surface.release()
            throw e
        } finally {
            scratch.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun prepared(file: File, rotation: Int): MediaRecorder {
        val encoder = CaptureModes.encoder(mode) ?: error("No video encoder for ${mode.title}")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        try {
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(file.path)
            r.setVideoEncodingBitRate(encoder.bitrate)
            r.setVideoFrameRate(mode.fps)
            r.setCaptureRate(mode.fps.toDouble())
            r.setVideoSize(mode.size.width, mode.size.height)
            r.setVideoEncoder(if (encoder.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            r.setOrientationHint(rotation)
            r.setInputSurface(surface)
            r.prepare()
            return r
        } catch (e: Exception) {
            r.release()
            throw e
        }
    }

    override fun start(file: File, rotation: Int) {
        check(!recording)
        val r = prepared(file, rotation)
        try {
            r.start()
        } catch (e: Exception) {
            r.release()
            throw e
        }
        recorder = r
    }

    override fun stop(): Boolean {
        val r = recorder ?: return false
        recorder = null
        // It throws when it never got a picture.
        val ok = runCatching { r.stop() }.isSuccess
        r.release()
        return ok
    }

    override fun release() {
        stop()
        surface.release()
    }
}

/**
 * Encodes what the camera writes into [surface] and stores it between [start] and [stop].
 *
 * The encoder runs from the start and is suspended while nothing is recorded, so the camera session is the
 * same before and during a recording and its locked exposure cannot jump when recording begins. The sensor's
 * own timestamps go into the file.
 *
 * Runs on [handler]'s thread; call everything from there.
 */
class ClipRecorder(mode: CaptureMode, hevc: Boolean, private val handler: Handler, private val onError: (String) -> Unit) : Recorder {
    private val codec: MediaCodec
    override val surface: Surface
    private var format: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var waitingForKey = false
    private var firstUs = 0L
    private var lastUs = -1L
    override var frames = 0
        private set
    override val recording get() = muxer != null
    private var released = false

    init {
        val encoder = CaptureModes.encoder(mode, hevc) ?: error("No video encoder for ${mode.title}")
        fun format(extras: Boolean) = MediaFormat.createVideoFormat(encoder.mime, mode.size.width, mode.size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, encoder.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, mode.fps)
            // Four key frames a second keep stepping through the clip quick.
            setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 0.25f)
            if (extras) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_OPERATING_RATE, mode.fps)
                if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
        }
        codec = configured(encoder.name, format(true)) ?: configured(encoder.name, format(false))
            ?: error("The video encoder refused ${mode.title}")
        surface = codec.createInputSurface()
        codec.start()
        suspend(true)
    }

    private fun configured(name: String, format: MediaFormat): MediaCodec? {
        val codec = MediaCodec.createByCodecName(name)
        codec.setCallback(callback, handler)
        return try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec
        } catch (_: Exception) {
            codec.release()
            null
        }
    }

    private val callback get() = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            this@ClipRecorder.format = format
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (released) return
            try {
                write(codec, index, info)
            } catch (e: Exception) {
                fail("Could not write the recording: ${e.message}")
            }
            runCatching { codec.releaseOutputBuffer(index, false) }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (!released) fail("Video encoder failed: ${e.diagnosticInfo}")
        }
    }

    private fun write(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        val muxer = muxer ?: return
        if (info.size == 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        if (waitingForKey) {
            if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME == 0) return
            track = muxer.addTrack(format ?: return)
            muxer.start()
            waitingForKey = false
            firstUs = info.presentationTimeUs
        }
        val us = info.presentationTimeUs - firstUs
        if (us <= lastUs) return
        val data = codec.getOutputBuffer(index) ?: return
        data.position(info.offset).limit(info.offset + info.size)
        lastUs = us
        muxer.writeSampleData(track, data, MediaCodec.BufferInfo().apply { set(info.offset, info.size, us, info.flags) })
        frames++
    }

    override fun start(file: File, rotation: Int) {
        check(!recording)
        frames = 0
        lastUs = -1
        waitingForKey = true
        muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply { setOrientationHint(rotation) }
        suspend(false)
        parameter(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME)
    }

    override fun stop(): Boolean {
        val m = muxer ?: return false
        muxer = null
        suspend(true)
        val started = !waitingForKey
        val ok = started && runCatching { m.stop() }.isSuccess
        runCatching { m.release() }
        return ok && frames > 1
    }

    override fun release() {
        stop()
        released = true
        runCatching { codec.stop() }
        codec.release()
        surface.release()
    }

    private fun fail(message: String) {
        stop()
        onError(message)
    }

    private fun suspend(on: Boolean) = parameter(MediaCodec.PARAMETER_KEY_SUSPEND, if (on) 1 else 0)

    // An encoder without this parameter just keeps encoding, and frames outside a recording are dropped.
    private fun parameter(key: String, value: Int = 0) {
        runCatching { codec.setParameters(Bundle().apply { putInt(key, value) }) }
    }
}
