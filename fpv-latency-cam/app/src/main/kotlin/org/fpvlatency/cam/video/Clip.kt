package org.fpvlatency.cam.video

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import org.fpvlatency.core.Direction
import org.fpvlatency.core.Edit
import org.fpvlatency.core.Flash
import org.fpvlatency.core.Method
import org.fpvlatency.core.NoReading
import org.fpvlatency.core.Region
import org.fpvlatency.core.Timing
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A video and everything known about it, kept as `<video>.json` beside it. */
class Clip(val file: File) {
    var title = ""
    var source: Region? = null
    var display: Region? = null
    var captureFps: Double? = null
    var direction = Direction.RISING
    var method = Method.AUTO
    var edits: Map<Int, Edit> = emptyMap()
    var analysis: Analysis? = null

    /** Camera settings of a recording made here, as label and value. */
    var setup: List<Pair<String, String>> = emptyList()

    /** Time the sensor takes from its first to its last row, when the camera told. */
    var skewMs: Double? = null

    /** The rate the camera was asked for, for recordings made here. */
    var askedFps: Int? = null

    /** Last result, for the list of clips. */
    var summary: String? = null

    private val sidecar = File(file.path + ".json")

    fun save() {
        val o = JSONObject()
        o.put("version", 1).put("title", title).put("direction", direction.name).put("method", method.name)
        source?.let { o.put("source", region(it)) }
        display?.let { o.put("display", region(it)) }
        captureFps?.let { o.put("captureFps", it) }
        skewMs?.let { o.put("skewMs", it) }
        askedFps?.let { o.put("askedFps", it) }
        summary?.let { o.put("summary", it) }
        o.put("setup", JSONArray(setup.map { JSONArray(listOf(it.first, it.second)) }))
        o.put("edits", JSONArray(edits.map { (k, e) ->
            JSONObject().put("flash", k).put("source", e.source).put("display", e.display)
                .put("excluded", e.excluded == true).put("counted", e.excluded == false)
        }))
        analysis?.let { a ->
            o.put("flashes", JSONArray(a.flashes.map {
                JSONObject().put("rising", it.rising).put("source", it.source).put("display", it.display).put("why", it.why?.name)
                    .put("sourceHalf", it.sourceHalf).put("displayHalf", it.displayHalf)
            }))
            o.put("rolling", a.rolling)
            o.put("sourceTrace", trace(a.source)).put("displayTrace", trace(a.display))
        }
        // Written aside first, so a full disk cannot leave half a file.
        val part = File(sidecar.path + ".part")
        part.writeText(o.toString())
        part.renameTo(sidecar)
    }

    private fun load() {
        val o = JSONObject(sidecar.readText())
        title = o.optString("title")
        direction = runCatching { Direction.valueOf(o.getString("direction")) }.getOrDefault(Direction.RISING)
        method = runCatching { Method.valueOf(o.getString("method")) }.getOrDefault(Method.AUTO)
        source = o.optJSONArray("source")?.let(::region)
        display = o.optJSONArray("display")?.let(::region)
        captureFps = o.optDouble("captureFps").takeIf { it > 0 }
        skewMs = o.optDouble("skewMs").takeIf { it > 0 }
        askedFps = o.int("askedFps")
        summary = o.optString("summary").ifEmpty { null }
        setup = o.optJSONArray("setup").orEmpty().map { it as JSONArray; it.getString(0) to it.getString(1) }
        edits = o.optJSONArray("edits").orEmpty().associate {
            it as JSONObject
            // Up to 0.5.1 every edit had "excluded", so false there does not mean that the user wants it counted.
            val excluded = if (it.optBoolean("excluded")) true else if (it.optBoolean("counted")) false else null
            it.getInt("flash") to Edit(it.int("source"), it.int("display"), excluded)
        }
        o.optJSONArray("flashes")?.let { list ->
            analysis = Analysis(
                list.orEmpty().map {
                    it as JSONObject
                    val why = it.optString("why").ifEmpty { null }?.let(NoReading::valueOf)
                    Flash(it.getBoolean("rising"), it.getInt("source"), it.int("display"), why, it.double("sourceHalf"), it.double("displayHalf"))
                },
                floats(o.getJSONArray("sourceTrace")), floats(o.getJSONArray("displayTrace")), o.optBoolean("rolling"),
            )
        }
    }

    fun delete() {
        sidecar.delete()
        file.delete()
    }

    private fun region(r: Region) = JSONArray(listOf(r.left, r.top, r.right, r.bottom))
    private fun region(a: JSONArray) = Region.of(a.getDouble(0), a.getDouble(1), a.getDouble(2), a.getDouble(3))
    private fun trace(v: FloatArray) = JSONArray(v.map { Math.round(it * 10) })
    private fun floats(a: JSONArray) = FloatArray(a.length()) { a.getInt(it) / 10f }
    private fun JSONArray?.orEmpty(): List<Any> = if (this == null) emptyList() else List(length()) { get(it) }
    private fun JSONObject.double(key: String) = optDouble(key).takeIf { !it.isNaN() }
    private fun JSONObject.int(key: String) = if (has(key) && !isNull(key)) getInt(key) else null

    companion object {
        /** Recordings stop here; more flashes would not make the result better. */
        const val MAX_SECONDS = 30

        fun folder(context: Context): File =
            (context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(context.filesDir, "clips")).apply { mkdirs() }

        fun newFile(context: Context): File {
            val name = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            val folder = folder(context)
            return generateSequence(1) { it + 1 }.map { File(folder, if (it == 1) "$name.mp4" else "${name}_$it.mp4") }.first { !it.exists() }
        }

        fun freeBytes(context: Context) = StatFs(folder(context).path).availableBytes

        fun all(context: Context): List<Clip> =
            folder(context).listFiles { f -> f.name.endsWith(".mp4") }.orEmpty().sortedByDescending { it.name }.map(::open)

        /** A clip with whatever was saved about it; a damaged settings file counts as none. */
        fun open(file: File): Clip {
            val clip = Clip(file)
            if (clip.sidecar.exists()) runCatching { clip.load() }.onFailure { return Clip(file) }
            return clip
        }

        /** Copies a video from another app into the clips. Slow. */
        fun import(context: Context, uri: Uri): Clip {
            val file = newFile(context)
            val part = File(file.path + ".part")
            try {
                val input = context.contentResolver.openInputStream(uri) ?: error("The video could not be opened")
                input.use { i -> part.outputStream().use { i.copyTo(it, 1 shl 20) } }
                val clip = Clip(file)
                VideoFrames(part).use { v ->
                    // Slow-motion files play slowly but name the rate they were shot at.
                    val played = Timing(v.timesUs).fileFps
                    clip.captureFps = v.taggedCaptureFps?.takeIf { it > played * 1.2 }
                }
                clip.title = "Imported ${SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date())}"
                clip.setup = listOf("Video" to "imported")
                check(part.renameTo(file)) { "The video could not be stored" }
                clip.save()
                return clip
            } finally {
                part.delete()
            }
        }
    }
}
