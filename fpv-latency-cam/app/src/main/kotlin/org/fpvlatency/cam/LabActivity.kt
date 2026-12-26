package org.fpvlatency.cam

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.fpvlatency.cam.camera.CameraLab
import org.fpvlatency.cam.camera.CameraLog
import org.fpvlatency.cam.camera.CaptureMode
import org.fpvlatency.cam.ui.FILL
import org.fpvlatency.cam.ui.Fonts
import org.fpvlatency.cam.ui.Ink
import org.fpvlatency.cam.ui.WRAP
import org.fpvlatency.cam.ui.button
import org.fpvlatency.cam.ui.column
import org.fpvlatency.cam.ui.dp
import org.fpvlatency.cam.ui.glow
import org.fpvlatency.cam.ui.label
import org.fpvlatency.cam.ui.padded
import org.fpvlatency.cam.ui.primary
import org.fpvlatency.cam.ui.show
import org.fpvlatency.cam.ui.sized
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Runs the camera lab and shows its results as they come. */
class LabActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var surface: SurfaceView
    private lateinit var title: TextView
    private lateinit var now: TextView
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var action: TextView
    private lateinit var share: TextView
    private var lab: CameraLab? = null

    /** Set while the lab waits for the preview to take on a size. */
    @Volatile private var wanted: Pair<Size, CountDownLatch>? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        surface = SurfaceView(this)
        surface.holder.addCallback(this)
        title = label("Camera lab", 26f, face = Fonts.race).apply { glow() }
        now = label(
            "Tries how this phone runs its fast modes. It takes a minute, or up to ten where the fastest mode is hard to start. The camera " +
                "may stop and restart many times; that is the point. Close other camera apps and aim the phone at something well lit.",
            15f, Ink.MUTED,
        )
        list = column(gap = 6)
        scroll = ScrollView(this).apply { addView(list) }
        action = button("Start") { if (lab == null) begin() else lab?.stopped = true }.primary()
        share = button("Share report") {
            runCatching { CameraLog.share(this) }.onFailure { Toast.makeText(this, "The report could not be made: ${it.message}", Toast.LENGTH_LONG).show() }
        }.apply { show(false) }
        val side = column(title, now, scroll.sized(FILL, 0, 1f), share.sized(FILL, WRAP), action.sized(FILL, WRAP), gap = 10).padded(16, 12)
        val stage = FrameLayout(this).apply { addView(surface, FrameLayout.LayoutParams(dp(320), dp(180), Gravity.CENTER)) }
        show(LinearLayout(this).apply {
            addView(stage, LinearLayout.LayoutParams(dp(336), FILL))
            addView(side, LinearLayout.LayoutParams(0, FILL, 1f))
        })
    }

    private fun begin() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
        list.removeAllViews()
        share.show(false)
        action.text = "Stop"
        action.primary(false)
        val l = CameraLab(applicationContext, ::previewIn) { step -> runOnUiThread { note(step) } }
        lab = l
        thread(name = "lab") {
            val good = l.run()
            runOnUiThread { finished(good, l.stopped) }
        }
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, granted: IntArray) {
        if (granted.firstOrNull() == PackageManager.PERMISSION_GRANTED) begin()
    }

    private fun note(step: CameraLab.Step) {
        if (step.result == null) {
            now.text = "${step.number} of about ${step.of}: ${step.mode.short}, ${step.way}"
            return
        }
        val line = "${if (step.ok) "✓" else "✗"} ${step.mode.short} · ${step.way}\n${step.result}"
        list.addView(label(line, 14f, if (step.ok) Ink.TEXT else Ink.MUTED))
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun finished(good: List<CaptureMode>, stopped: Boolean) {
        lab = null
        if (isDestroyed) return
        val prefs = getSharedPreferences("camera", Context.MODE_PRIVATE)
        val best = good.maxByOrNull { it.fps * 10_000L + it.size.height }
        if (best != null) {
            val failed = prefs.getStringSet("failed", null).orEmpty() - good.map { it.key }.toSet()
            prefs.edit().putStringSet("failed", failed).putString("mode", best.key).apply()
        }
        now.text = when {
            stopped -> "Stopped. The report holds what was tried so far."
            best != null -> "Done. The camera now uses ${best.title}. Please share the report."
            else -> "Done. No fast mode ran. Please share the report."
        }
        share.show(true)
        share.primary()
        action.text = "Run again"
        action.primary(false)
    }

    /** The preview surface in [size]; waits on the lab's thread until the screen has made it. */
    private fun previewIn(size: Size): Surface? {
        val done = CountDownLatch(1)
        wanted = size to done
        runOnUiThread {
            val f = surface.holder.surfaceFrame
            if (f.width() == size.width && f.height() == size.height && surface.holder.surface.isValid) done.countDown()
            else surface.holder.setFixedSize(size.width, size.height)
        }
        val ok = done.await(4, TimeUnit.SECONDS)
        wanted = null
        return surface.holder.surface.takeIf { ok && it.isValid }
    }

    override fun surfaceCreated(h: SurfaceHolder) = Unit
    override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, height: Int) {
        wanted?.let { (size, done) -> if (size.width == w && size.height == height) done.countDown() }
    }
    override fun surfaceDestroyed(h: SurfaceHolder) = Unit

    override fun onStop() {
        lab?.stopped = true
        super.onStop()
    }

    companion object {
        fun open(activity: Activity) = activity.startActivity(Intent(activity, LabActivity::class.java))
    }
}
