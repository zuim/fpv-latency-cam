package org.fpvlatency.cam

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.fpvlatency.cam.camera.CameraLog
import org.fpvlatency.cam.ui.FILL
import org.fpvlatency.cam.ui.Fonts
import org.fpvlatency.cam.ui.Ink
import org.fpvlatency.cam.ui.ScopeView
import org.fpvlatency.cam.ui.WRAP
import org.fpvlatency.cam.ui.button
import org.fpvlatency.cam.ui.card
import org.fpvlatency.cam.ui.column
import org.fpvlatency.cam.ui.dp
import org.fpvlatency.cam.ui.glow
import org.fpvlatency.cam.ui.label
import org.fpvlatency.cam.ui.padded
import org.fpvlatency.cam.ui.primary
import org.fpvlatency.cam.ui.row
import org.fpvlatency.cam.ui.show
import org.fpvlatency.cam.ui.sized
import org.fpvlatency.cam.video.Clip
import kotlin.concurrent.thread

/** Start: record, import, flash, and everything measured so far. */
class MainActivity : Activity() {
    private lateinit var clips: LinearLayout
    private lateinit var importing: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        clips = column(gap = 8)
        importing = label("Copying the video…", 14f, Ink.MUTED).apply { visibility = View.GONE }
        val page = column(
            label("FPV Latency Cam", 44f, face = Fonts.race).apply { glow() },
            ScopeView(this).sized(FILL, dp(132)),
            label("Film a flashing light and your goggles in one shot. The app counts the frames between the two.", 16f, Ink.MUTED),
            button("Record") { startActivity(Intent(this, CameraActivity::class.java)) }.primary().sized(FILL, WRAP),
            row(
                button("Import video") { pickVideo() }.sized(0, WRAP, 1f),
                button("Flasher") { startActivity(Intent(this, FlasherActivity::class.java)) }.sized(0, WRAP, 1f),
            ),
            importing, clips.sized(FILL, WRAP),
            row(
                button("Camera lab", compact = true) { LabActivity.open(this) }.apply { setTextColor(Ink.MUTED) }.sized(0, WRAP, 1f),
                button("Share camera report", compact = true) { shareReport() }.apply { setTextColor(Ink.MUTED) }.sized(0, WRAP, 1f),
            ),
            gap = 16,
        ).padded(20, 24)
        show(ScrollView(this).apply { addView(page) })
        if (state == null) sent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        sent(intent)
    }

    override fun onResume() {
        super.onResume()
        list()
    }

    private fun list() {
        clips.removeAllViews()
        for (clip in Clip.all(this)) clips.addView(row(
            column(
                label(clip.title.ifEmpty { "Untitled" }, 16f).apply { isSingleLine = true },
                label(clip.file.name.removeSuffix(".mp4").replace('_', ' '), 13f, Ink.MUTED),
            ).sized(0, WRAP, 1f),
            clip.summary?.let { label(it, 30f, face = Fonts.race).apply { glow() } } ?: label("not measured", 14f, Ink.MUTED),
        ).padded(18, 14).apply {
            background = card()
            setOnClickListener { open(clip) }
        })
    }

    private fun open(clip: Clip) = startActivity(Intent(this, AnalyzeActivity::class.java).putExtra(AnalyzeActivity.CLIP, clip.file.name))

    @Suppress("DEPRECATION")
    private fun pickVideo() = startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("video/*"), 1,
    )

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request == 1 && result == RESULT_OK) data?.data?.let(::import)
    }

    /** A video shared to this app, or opened with it. */
    @Suppress("DEPRECATION")
    private fun sent(intent: Intent) {
        when (intent.action) {
            Intent.ACTION_SEND -> intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }?.let(::import)
    }

    private fun import(uri: Uri) {
        importing.visibility = View.VISIBLE
        val app = applicationContext
        thread {
            val result = runCatching { Clip.import(app, uri) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                importing.visibility = View.GONE
                result.onSuccess(::open).onFailure {
                    AlertDialog.Builder(this).setMessage("The video could not be imported: ${it.message}").setPositiveButton("OK", null).show()
                }
            }
        }
    }

    /** What this phone's cameras offer and did, to see why a mode is missing or fails. */
    private fun shareReport() {
        runCatching { CameraLog.share(this) }
            .onFailure { Toast.makeText(this, "The report could not be made: ${it.message}", Toast.LENGTH_LONG).show() }
    }
}
