package org.fpvlatency.cam

import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.fpvlatency.cam.ui.FILL
import org.fpvlatency.cam.ui.Fonts
import org.fpvlatency.cam.ui.FrameView
import org.fpvlatency.cam.ui.Ink
import org.fpvlatency.cam.ui.ReportImage
import org.fpvlatency.cam.ui.TraceChart
import org.fpvlatency.cam.ui.WRAP
import org.fpvlatency.cam.ui.animated
import org.fpvlatency.cam.ui.button
import org.fpvlatency.cam.ui.card
import org.fpvlatency.cam.ui.column
import org.fpvlatency.cam.ui.dp
import org.fpvlatency.cam.ui.glow
import org.fpvlatency.cam.ui.label
import org.fpvlatency.cam.ui.padded
import org.fpvlatency.cam.ui.primary
import org.fpvlatency.cam.ui.rounded
import org.fpvlatency.cam.ui.row
import org.fpvlatency.cam.ui.show
import org.fpvlatency.cam.ui.sized
import org.fpvlatency.cam.video.Analysis
import org.fpvlatency.cam.video.Clip
import org.fpvlatency.cam.video.VideoFrames
import org.fpvlatency.core.Direction
import org.fpvlatency.core.Edit
import org.fpvlatency.core.Measurement
import org.fpvlatency.core.Method
import org.fpvlatency.core.Reading
import org.fpvlatency.core.Report
import org.fpvlatency.core.ReportInfo
import org.fpvlatency.core.Timing
import org.fpvlatency.core.fmt
import org.fpvlatency.core.rollingShutterMs
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** One clip: mark source and display, measure, review, share. */
class AnalyzeActivity : Activity() {
    private lateinit var clip: Clip
    private val main = Handler(Looper.getMainLooper())

    /** Owns [video]; frames for the screen are decoded here. */
    private val frames = Executors.newSingleThreadExecutor()
    private var video: VideoFrames? = null
    private val wanted = AtomicInteger(-1)
    private var times = LongArray(0)
    private var worker: Thread? = null
    private var regionsChanged = false
    private var position = 0
    private var selected: Int? = null
    private var measurement: Measurement? = null

    private lateinit var title: EditText
    private lateinit var picture: FrameView
    private lateinit var scrub: SeekBar
    private lateinit var frameLabel: TextView
    private lateinit var rate: TextView
    private lateinit var measure: TextView
    private lateinit var guide: TextView
    private lateinit var results: LinearLayout
    private lateinit var hero: TextView
    private lateinit var fullLine: TextView
    private lateinit var statsLine: TextView
    private lateinit var warnings: TextView
    private lateinit var direction: TextView
    private lateinit var screen: TextView
    private lateinit var share: TextView
    private lateinit var tiles: LinearLayout
    private lateinit var sides: LinearLayout
    private var shownMs: Double? = null
    private var replaying = false
    private lateinit var chart: TraceChart
    private lateinit var editor: LinearLayout
    private lateinit var list: LinearLayout

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val name = intent.getStringExtra(CLIP)
        val file = Clip.folder(this).listFiles().orEmpty().firstOrNull { it.name == name }
        if (file == null) return finish()
        clip = Clip.open(file)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        build()
        clip.source?.let { picture.source = it }
        clip.display?.let { picture.display = it }
        frames.execute {
            try {
                val v = VideoFrames(file)
                video = v
                main.post {
                    times = v.timesUs
                    scrub.max = times.size - 1
                    refresh()
                    seek(measurement?.readings?.firstOrNull()?.source ?: 0)
                }
            } catch (e: Exception) {
                main.post { fail("This video cannot be read: ${e.message}") }
            }
        }
    }

    override fun onPause() {
        stopReplay()
        if (::title.isInitialized) {
            clip.title = title.text.toString().trim()
            if (clip.file.exists()) save()
        }
        super.onPause()
    }

    override fun onDestroy() {
        worker?.interrupt()
        frames.execute { video?.close() }
        frames.shutdown()
        super.onDestroy()
    }

    private fun save() {
        runCatching { clip.save() }.onFailure { toast("Could not save: ${it.message}") }
    }

    // --- Frames

    private fun seek(frame: Int) {
        if (times.isEmpty()) return
        position = frame.coerceIn(times.indices)
        scrub.progress = position
        chart.playhead = position
        frameLabel.text = "Frame $position of ${times.size - 1}"
        // Only the latest wish is decoded while a finger drags.
        if (wanted.getAndSet(position) == -1) frames.execute {
            var shown = -1
            while (true) {
                val next = wanted.get()
                if (next == shown) {
                    if (wanted.compareAndSet(next, -1)) break
                    continue
                }
                val b: Bitmap? = runCatching { video?.bitmap(next) }.getOrNull()
                if (b != null) main.post {
                    picture.bitmap = b
                    picture.stamp = stamp(next)
                }
                shown = next
            }
        }
    }

    /** The time of a frame, and how long after the nearest change of the source it is. */
    private fun stamp(frame: Int): String {
        if (frame !in times.indices) return ""
        val t = Timing(times, clip.captureFps)
        val time = "${fmt(t.msBetween(0, frame) / 1000, 3)} s"
        val changes = clip.analysis?.takeIf { it.source.size == times.size }?.flashes.orEmpty().map { clip.edits[it.source]?.source ?: it.source }
        // A few frames ahead of a change count down to it.
        val near = changes.firstOrNull { it in frame + 1..frame + 10 } ?: changes.lastOrNull { it <= frame } ?: return time
        val ms = t.msBetween(near, frame)
        return "$time   source ${if (ms < 0) "−" else "+"}${fmt(abs(ms))} ms"
    }

    // --- Measuring

    private fun measure() {
        worker?.let {
            it.interrupt()
            return
        }
        val source = picture.source
        val display = picture.display
        if (source.left < display.right && display.left < source.right && source.top < display.bottom && display.top < source.bottom) {
            return toast("The two regions overlap. Put one on the source and one on the display.")
        }
        val method = clip.method
        stopReplay()
        guide.text = "Reading every frame…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val t = object : Thread("analysis") {
            override fun run() {
                val result = runCatching {
                    Analysis.run(clip.file, source, display, method) { p -> main.post { if (worker === this) measure.text = "Cancel · $p %" } }
                }
                main.post { finished(this, result, source, display) }
            }
        }
        worker = t
        measure.text = "Cancel"
        t.start()
    }

    private fun finished(t: Thread, result: Result<Analysis>, source: org.fpvlatency.core.Region, display: org.fpvlatency.core.Region) {
        if (worker !== t || isDestroyed) return
        worker = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        result.onSuccess {
            clip.analysis = it
            clip.source = source
            clip.display = display
            clip.edits = emptyMap()
            regionsChanged = false
            selected = null
            refresh()
            chart.showAll()
            measurement?.readings?.firstOrNull()?.let { r -> seek(r.source) }
            if (clip.file.exists()) save()
            if (it.swapped) offerSwap()
        }.onFailure {
            refresh()
            if (it !is java.util.concurrent.CancellationException) fail("The analysis failed: ${it.message}")
        }
    }

    private fun offerSwap() {
        AlertDialog.Builder(this).setTitle("Are the boxes swapped?")
            .setMessage("The blue box seems to be on the goggles and the orange one on the flashing source, so the time is measured to the next flash.")
            .setPositiveButton("Swap and measure") { _, _ ->
                val source = picture.source
                picture.source = picture.display
                picture.display = source
                measure()
            }
            .setNegativeButton("Keep", null).show()
    }

    private fun refresh() {
        val timing = Timing(times, clip.captureFps)
        rate.text = "${fmt(timing.fps, 0)} fps"
        picture.stamp = stamp(position)
        val a = clip.analysis?.takeIf { it.source.size == times.size }
        val m = a?.let { Measurement(timing, it.flashes, clip.edits, clip.direction, it.rolling) }
        measurement = m
        val current = m != null && !regionsChanged
        measure.text = if (m == null) "Measure" else "Measure again"
        measure.primary(!current)
        share.primary(current)
        guide.text = when {
            m == null -> "Drag the blue box onto the flashing source and the orange box onto the display. Pinch or double-tap to zoom. Keep each box inside its screen."
            regionsChanged -> "The settings changed. Measure again to update the results."
            else -> ""
        }
        guide.show(guide.text.isNotEmpty())
        results.show(m != null)
        if (m == null) return
        results.alpha = if (regionsChanged) 0.4f else 1f

        val s = m.stats
        race(s?.median)
        fullLine.text = m.full?.let { "Full change after ${fmt(it.median)} ms" }.orEmpty()
        fullLine.show(m.full != null)
        tiles.removeAllViews()
        if (s != null) for ((name, value) in listOf("Mean" to fmt(s.mean), "Fastest" to fmt(s.min), "Slowest" to fmt(s.max), "Spread" to "±${fmt(s.stdDev)}", "Flashes" to "${s.n}")) {
            tiles.addView(column(label(name, 12f, Ink.MUTED), label(value, 22f, face = Fonts.bold), gap = 2).padded(10, 8).apply { background = card(radius = 12) }.sized(0, WRAP, 1f))
        }
        tiles.show(s != null)
        sides.removeAllViews()
        for (d in m.sides) sides.addView(
            column(
                label(d.direction.label, 12f, Ink.MUTED), label("${fmt(d.stats.median)} ms", 22f, face = Fonts.bold),
                label(listOfNotNull(d.full?.let { "full ${fmt(it.median)} ms" }, "${d.stats.n} flashes").joinToString(" · "), 12f, Ink.MUTED), gap = 2,
            ).padded(10, 8).apply { background = card(radius = 12) }.sized(0, WRAP, 1f),
        )
        sides.show(m.sides.isNotEmpty())
        statsLine.text = if (s == null) {
            if (a.flashes.isEmpty()) "No flashing was found in the source box. Check that it covers the flashing light and that the light goes fully on and off."
            else "The display box shows no clear response to the flashes."
        } else {
            listOfNotNull(
                m.full?.let { "The big number counts to the first change the display shows, the full change to when it has settled on the new color." },
                "${flown(s.median)} Single readings come in steps of one frame, ${fmt(timing.frameMs)} ms.",
            ).joinToString("\n")
        }
        clip.summary = s?.let { "${fmt(it.median)} ms" }
        val notes = listOfNotNull(rateNote(timing)) + m.warnings + listOfNotNull(skewNote(timing))
        warnings.text = notes.joinToString("\n") { "⚠ $it" }
        warnings.show(notes.isNotEmpty())
        direction.text = "${clip.direction.label} ▾"
        screen.text = "${if (clip.method == Method.AUTO) if (a.rolling) "Auto: black bar" else "Auto: steady" else clip.method.label} ▾"
        if (chartFor !== a || chartFps != clip.captureFps) {
            chartFor = a
            chartFps = clip.captureFps
            chart.set(a.source, a.display, timing)
        }
        if (m.readings.none { it.key == selected }) selected = null
        chart.set(m.readings, selected)
        renderEditor(m.readings.firstOrNull { it.key == selected })
        renderList(m.readings)
    }

    private var chartFor: Analysis? = null
    private var chartFps: Double? = null

    private fun rateNote(t: Timing): String? {
        val asked = clip.askedFps ?: return null
        if (t.fileFps >= asked * 0.97) return null
        return "The phone recorded ${fmt(t.fileFps)} fps instead of $asked. The times are right, but the steps are coarser. A smaller picture size may help."
    }

    private fun skewNote(t: Timing): String? {
        val skew = clip.skewMs ?: return null
        val turn = video?.rotation ?: 0
        val ms = rollingShutterMs((clip.source ?: return null).toStored(turn), (clip.display ?: return null).toStored(turn), skew)
        if (abs(ms) < t.frameMs / 4) return null
        return "The display is ${if (ms > 0) "lower" else "higher"} in the picture than the source, so readings are about ${fmt(abs(ms))} ms too ${if (ms > 0) "short" else "long"} (rolling shutter)."
    }

    /** Runs the big number up to its value when it is new. */
    private fun race(ms: Double?) {
        if (ms == null) hero.text = "No readings"
        if (ms == null || ms == shownMs || !animated()) {
            ms?.let { hero.text = "${fmt(it)} ms" }
            shownMs = ms
            return
        }
        shownMs = ms
        ValueAnimator.ofFloat(0f, ms.toFloat()).apply {
            duration = 700
            interpolator = DecelerateInterpolator(2f)
            addUpdateListener { if (shownMs == ms) hero.text = "${fmt((it.animatedValue as Float).toDouble())} ms" }
            start()
        }
    }

    // --- Review

    /** Plays the frames around a flash slowly, over and over. */
    private fun replay(r: Reading) {
        if (replaying) return stopReplay()
        replaying = true
        val from = maxOf(r.source - 6, 0)
        val to = minOf((r.display ?: (r.source + 20)) + 8, times.size - 1)
        var next = from
        fun step() {
            if (!replaying) return
            seek(next)
            next = if (next >= to) from else next + 1
            // A short rest before it starts over.
            main.postDelayed(::step, if (next == from) 700 else 90)
        }
        step()
        refresh()
    }

    private fun stopReplay() {
        replaying = false
    }

    private fun pick(r: Reading) {
        stopReplay()
        selected = r.key
        chart.zoomTo(r)
        seek(r.display ?: r.source)
        refresh()
    }

    private fun edit(r: Reading, change: (Edit) -> Edit) {
        val e = change(clip.edits[r.key] ?: Edit())
        clip.edits = if (e.isEmpty) clip.edits - r.key else clip.edits + (r.key to e)
        refresh()
        save()
    }

    private fun renderEditor(r: Reading?) {
        editor.removeAllViews()
        if (r == null) {
            editor.addView(label("Tap a flash in the graph or the list to check it frame by frame.", 14f, Ink.MUTED))
            return
        }
        val i = measurement!!.readings.indexOfFirst { it.key == r.key }
        editor.addView(row(
            label("Flash ${i + 1}: ${r.ms?.let { "${fmt(it)} ms" } ?: "no reading"}", 22f, face = Fonts.race).sized(0, WRAP, 1f),
            button(if (replaying) "Stop" else "Replay", compact = true) {
                replay(r)
                refresh()
            },
        ))
        fun mover(name: String, color: Int, at: Int?, set: (Int) -> Unit) = row(
            View(this).apply { background = rounded(color, dp(4).toFloat()) }.sized(dp(12), dp(12)),
            label(name, 14f).sized(0, WRAP, 1f),
            button("−1", compact = true) { at?.let { stopReplay(); set(it - 1); seek(it - 1) } },
            button(at?.toString() ?: "none", compact = true) { at?.let(::seek) },
            button("+1", compact = true) { at?.let { stopReplay(); set(it + 1); seek(it + 1) } },
            button("Set here", compact = true) { set(position) },
        )
        val last = times.size - 1
        editor.addView(mover("Source", Ink.SOURCE, r.source) { f ->
            if (f in 0..(r.display ?: last)) edit(r) { it.copy(source = f) } else toast("The source has to change before the display.")
        })
        editor.addView(mover("Display", Ink.DISPLAY, r.display) { f ->
            if (f in r.source..last) edit(r) { it.copy(display = f) } else toast("The display has to change after the source.")
        })
        editor.addView(row(
            button(if (r.excluded) "Count again" else "Leave out", compact = true) {
                edit(r) { it.copy(excluded = (!r.excluded).takeIf { left -> left != r.unsure }) }
            },
            button("Undo edits", compact = true) { edit(r) { Edit() } }.apply { show(r.key in clip.edits) },
        ))
        if (r.unsure) editor.addView(label(
            "⚠ The camera dropped frames just as this flash changed. The reading can be off by up to " +
                "${fmt(r.doubt * measurement!!.timing.frameMs)} ms" + if (r.excluded) ", so it is left out." else ".",
            14f, Ink.MUTED,
        ))
    }

    private fun renderList(readings: List<Reading>) {
        list.removeAllViews()
        readings.forEachIndexed { i, r ->
            val notes = listOfNotNull(
                "light → dark".takeIf { !r.rising && clip.direction == Direction.BOTH },
                "edited".takeIf { r.edited }, (if (r.unsure) "⚠ changed in a gap" else "spans a gap").takeIf { r.unsure || r.spansDrop }, "left out".takeIf { r.excluded },
            ).joinToString(" · ")
            val dim = if (r.counts) Ink.TEXT else Ink.MUTED
            list.addView(row(
                label("${i + 1}", 14f, Ink.MUTED).sized(dp(32), WRAP),
                label(r.ms?.let { "${fmt(it)} ms" } ?: "no reading", 19f, dim, Fonts.bold).sized(dp(104), WRAP),
                label(listOfNotNull(r.frames?.let { "$it frames" }, r.fullMs?.let { "full ${fmt(it)} ms" }).joinToString("\n"), 14f, Ink.MUTED).sized(dp(96), WRAP),
                label(notes, 13f, Ink.MUTED).sized(0, WRAP, 1f),
                gap = 0,
            ).padded(12, 12).apply {
                background = if (r.key == selected) card(Ink.RAISED, 12) else null
                setOnClickListener { pick(r) }
            })
        }
    }

    // --- Choices

    private fun pickDirection() {
        AlertDialog.Builder(this).setTitle("Which changes to measure")
            .setSingleChoiceItems(Direction.entries.map { it.label }.toTypedArray(), clip.direction.ordinal) { d, i ->
                clip.direction = Direction.entries[i]
                d.dismiss()
                refresh()
            }.show()
    }

    private fun pickMethod() {
        AlertDialog.Builder(this).setTitle("What the display looks like")
            .setSingleChoiceItems(Method.entries.map { it.label }.toTypedArray(), clip.method.ordinal) { d, i ->
                d.dismiss()
                if (clip.method != Method.entries[i]) {
                    clip.method = Method.entries[i]
                    regionsChanged = true
                    refresh()
                }
            }.show()
    }

    private fun pickRate() {
        val played = Timing(times).fileFps
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(clip.captureFps?.let { fmt(it, 2) }.orEmpty())
            hint = fmt(played, 2)
        }
        AlertDialog.Builder(this).setTitle("Frames per second when shot")
            .setMessage(
                "The file plays at ${fmt(played)} fps. For a slow-motion file, enter the rate the camera really shot at. " +
                    "Leave it empty to use the file's own times.\n\nMany phones compute part of the frames in 960 and 1920 fps modes. " +
                    "Such clips look finer than they measure.",
            )
            .setView(column(field.sized(FILL, WRAP)).padded(20, 0))
            .setPositiveButton("OK") { _, _ ->
                clip.captureFps = field.text.toString().toDoubleOrNull()?.takeIf { it in 1.0..100_000.0 }
                refresh()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun confirmDelete() {
        AlertDialog.Builder(this).setMessage("Delete this clip and its results?")
            .setPositiveButton("Delete") { _, _ ->
                worker?.interrupt()
                clip.delete()
                finish()
            }.setNegativeButton("Keep", null).show()
    }

    // --- Sharing

    private fun share() {
        val m = measurement
        if (m?.stats == null || regionsChanged) return toast("Measure first, then share.")
        val names = arrayOf("Result picture", "Picture and table (CSV)", "Table only (CSV)", "Picture, table and video")
        AlertDialog.Builder(this).setTitle("Share").setItems(names) { _, i ->
            runCatching { send(m, picture = i != 2, table = i != 0, video = i == 3) }.onFailure { toast("Could not share: ${it.message}") }
        }.show()
    }

    private fun send(m: Measurement, picture: Boolean, table: Boolean, video: Boolean) {
        val name = title.text.toString().trim().ifEmpty { "FPV latency" }
        val info = ReportInfo(name, clip.setup + ("Detector" to if (m.rolling) "for screens with a black bar" else "v1 by Joshua Bardwell, display from 5 % of its change") + ("Resolution" to "${fmt(m.timing.fps, 0)} fps, ${fmt(m.timing.frameMs)} ms per frame"))
        val folder = ShareProvider.reports(this)
        val old = System.currentTimeMillis() - 24 * 3600 * 1000L
        folder.listFiles().orEmpty().filter { it.lastModified() < old }.forEach { it.delete() }
        val stem = name.replace(Regex("[^\\p{L}\\p{N}._-]+"), "_").trim('_', '.').take(60).ifEmpty { "latency" }
        val files = ArrayList<File>()
        if (picture) files += File(folder, "$stem.png").apply {
            outputStream().use { ReportImage.draw(m, clip.analysis!!, info).compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        if (table) files += File(folder, "$stem.csv").apply { writeText(Report.csv(m, info)) }
        if (video) files += clip.file
        startActivity(chooser(this, files, name, Report.text(m, info)))
    }

    private fun fail(message: String) {
        if (!isFinishing) AlertDialog.Builder(this).setMessage(message).setPositiveButton("OK", null).show()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    // --- Views

    private fun build() {
        title = EditText(this).apply {
            setText(clip.title)
            hint = "Name, for example the video link and goggles"
            textSize = 22f
            typeface = Fonts.race
            setTextColor(Ink.TEXT)
            setHintTextColor(Ink.MUTED)
            isSingleLine = true
        }
        picture = FrameView(this).apply {
            onRegions = {
                regionsChanged = true
                clip.source = source
                clip.display = display
                refresh()
            }
        }
        scrub = SeekBar(this).apply {
            contentDescription = "Position in the video"
            minimumHeight = dp(40)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, byUser: Boolean) {
                    if (byUser) seek(p)
                }
                override fun onStartTrackingTouch(s: SeekBar) = Unit
                override fun onStopTrackingTouch(s: SeekBar) = Unit
            })
        }
        frameLabel = label("Opening…", 14f, Ink.MUTED).apply { gravity = Gravity.CENTER }
        rate = button("", compact = true) { if (times.isNotEmpty()) pickRate() }
        val steps = row(
            button("◀", compact = true) { seek(position - 1) }.apply { contentDescription = "Previous frame" },
            frameLabel.sized(0, WRAP, 1f),
            button("▶", compact = true) { seek(position + 1) }.apply { contentDescription = "Next frame" },
            rate,
        )
        guide = label("", 14f, Ink.MUTED)
        measure = button("Measure") { if (times.isNotEmpty()) measure() }

        hero = label("", 76f, face = Fonts.race).apply { glow() }
        tiles = row(gap = 6)
        sides = row(gap = 6)
        share = button("Share result") { share() }
        screen = button("", compact = true) { pickMethod() }
        fullLine = label("", 24f, face = Fonts.race)
        statsLine = label("", 14f, Ink.MUTED)
        warnings = label("", 14f, Ink.WARNING)
        direction = button("", compact = true) { pickDirection() }
        chart = TraceChart(this).apply {
            onPick = ::pick
            contentDescription = "Brightness of source and display over time"
        }
        fun key(color: Int, name: String) =
            row(View(this).apply { background = rounded(color, dp(2).toFloat()) }.sized(dp(16), dp(3)), label(name, 14f, Ink.MUTED), gap = 6)
        val legend = row(key(Ink.SOURCE, "Source"), key(Ink.DISPLAY, "Display"), gap = 14)
        editor = column(gap = 8).padded(12, 12).apply { background = card() }
        list = column()
        results = column(
            hero, fullLine, tiles.sized(FILL, WRAP), sides.sized(FILL, WRAP), statsLine, warnings, share.sized(FILL, WRAP),
            row(direction.sized(0, WRAP, 1f), screen.sized(0, WRAP, 1f)).sized(FILL, WRAP),
            legend.sized(FILL, WRAP), chart.sized(FILL, dp(200)),
            label("Brightness, each from its own darkest to its brightest. Pinch to zoom, double-tap for all.", 12f, Ink.MUTED),
            editor.sized(FILL, WRAP), list.sized(FILL, WRAP), gap = 10,
        )
        val zooms = row(
            label("Zoom to", 14f, Ink.MUTED),
            button("Source", compact = true) { picture.zoomTo(picture.source) }.sized(0, WRAP, 1f),
            button("Display", compact = true) { picture.zoomTo(picture.display) }.sized(0, WRAP, 1f),
            button("All", compact = true) { picture.zoomTo(null) }.sized(0, WRAP, 1f),
        )
        val below = column(zooms.sized(FILL, WRAP), guide, measure.sized(FILL, WRAP), results.sized(FILL, WRAP), gap = 12).padded(16, 8)
        // The picture stays in view while flashes are checked further down.
        val page = column(
            column(row(title.sized(0, WRAP, 1f), button("Delete", compact = true) { confirmDelete() }).sized(FILL, WRAP)).padded(16, 6),
            picture.sized(FILL, WRAP),
            column(scrub.sized(FILL, WRAP), steps.sized(FILL, WRAP)).padded(16, 2),
            ScrollView(this).apply { addView(below) }.sized(FILL, 0, 1f),
        )
        page.isFocusableInTouchMode = true
        show(page)
        refresh()
    }

    companion object {
        const val CLIP = "clip"

        /** How far a quad gets before its pilot sees it. */
        fun flown(ms: Double) = "At 100 km/h you fly ${fmt(ms / 1000 * 100 / 3.6, 2)} m before you see it."

        /** A share sheet for [files], which the chosen app may read. */
        fun chooser(activity: Activity, files: List<File>, title: String, text: String): Intent {
            val uris = ArrayList<Uri>(files.map { ShareProvider.uri(activity, it) })
            val types = files.map { ShareProvider.typeOf(it.name) }.distinct()
            val send = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE)
            send.type = types.singleOrNull() ?: "*/*"
            if (uris.size == 1) send.putExtra(Intent.EXTRA_STREAM, uris[0]) else send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            send.putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TEXT, text)
            send.clipData = ClipData(title, types.toTypedArray(), ClipData.Item(uris[0])).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            return Intent.createChooser(send, title)
        }
    }
}
