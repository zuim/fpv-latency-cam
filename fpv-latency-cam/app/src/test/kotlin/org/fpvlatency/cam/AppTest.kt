package org.fpvlatency.cam

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import org.fpvlatency.cam.camera.CameraLab
import org.fpvlatency.cam.camera.CaptureMode
import org.fpvlatency.cam.camera.Recipe
import org.fpvlatency.cam.ui.FrameView
import org.fpvlatency.cam.ui.ReportImage
import org.fpvlatency.cam.ui.TraceChart
import org.fpvlatency.cam.video.Analysis
import org.fpvlatency.cam.video.Clip
import org.fpvlatency.core.Direction
import org.fpvlatency.core.Edit
import org.fpvlatency.core.Flash
import org.fpvlatency.core.Measurement
import org.fpvlatency.core.NoReading
import org.fpvlatency.core.Region
import org.fpvlatency.core.ReportInfo
import org.fpvlatency.core.Timing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import kotlin.random.Random

/** Storage, sharing and screens. The rendered screens land in app/build/screens for a look. */
@RunWith(RobolectricTestRunner::class)
class AppTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val times = LongArray(2400) { it * 1_000_000L / 240 }

    private fun sample(): Analysis {
        val random = Random(3)
        val source = FloatArray(times.size) { 8f + random.nextFloat() }
        val display = FloatArray(times.size) { 14f + random.nextFloat() * 2 }
        val flashes = ArrayList<Flash>()
        for (k in 0 until 18) {
            val on = 90 + k * 127
            val delay = 6 + random.nextInt(5)
            for (f in on until on + 62) source[f] += 160f
            for (f in on + delay until on + delay + 62) display[f] += minOf(1f, (f - on - delay + 1) / 3f) * 90
            flashes += Flash(true, on, if (k == 7) null else on + delay, if (k == 7) NoReading.NO_RESPONSE else null, if (k == 7) null else on + delay + 5)
            flashes += Flash(false, on + 62, on + 62 + delay, null, on + 66 + delay)
        }
        return Analysis(flashes, source, display)
    }

    private fun clip(): Clip = Clip(Clip.newFile(context).apply { writeText("video") }).apply {
        title = "Air unit, race mode"
        source = Region(0.1, 0.3, 0.3, 0.65)
        display = Region(0.58, 0.28, 0.88, 0.74)
        setup = listOf("Camera" to "Phone, 240 fps · 1920×1080", "Exposure" to "1/240 s, ISO 400, manual")
        skewMs = 3.5
        analysis = sample()
        edits = mapOf(217 to Edit(excluded = true), 344 to Edit(display = 352), 471 to Edit(excluded = false))
    }

    @Test
    fun `a clip comes back as it was saved`() {
        val a = clip().apply { summary = "33.3 ms"; captureFps = 960.0; askedFps = 240; direction = Direction.BOTH; save() }
        val b = Clip.all(context).single()
        assertEquals(a.title, b.title)
        assertEquals(a.source, b.source)
        assertEquals(a.display, b.display)
        assertEquals(a.captureFps, b.captureFps)
        assertEquals(a.direction, b.direction)
        assertEquals(a.edits, b.edits)
        assertEquals(a.setup, b.setup)
        assertEquals(a.skewMs, b.skewMs)
        assertEquals(a.askedFps, b.askedFps)
        assertEquals(a.summary, b.summary)
        assertEquals(a.analysis!!.flashes, b.analysis!!.flashes)
        assertEquals(a.analysis!!.source[91], b.analysis!!.source[91], 0.06f)
        // Files from 0.5.1 and before say "excluded": false for every edited flash; that is not the user's wish to count it.
        File(b.file.path + ".json").run { writeText(readText().replace("\"counted\":true", "\"old\":true")) }
        assertEquals(mapOf(217 to Edit(excluded = true), 344 to Edit(display = 352), 471 to Edit()), Clip.all(context).single().edits)
        File(b.file.path + ".json").writeText("{broken")
        assertNull(Clip.all(context).single().analysis)
        b.delete()
        assertTrue(Clip.all(context).isEmpty())
    }

    @Test
    fun `only clips and reports can be shared`() {
        val provider = Robolectric.setupContentProvider(ShareProvider::class.java, "${context.packageName}.share")
        val clip = clip()
        val uri = ShareProvider.uri(context, clip.file)
        assertEquals("video/mp4", provider.getType(uri))
        provider.openFile(uri, "r").close()
        provider.query(uri, null, null, null, null).use {
            it.moveToFirst()
            assertEquals(clip.file.name, it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals(5, it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }
        assertThrows(SecurityException::class.java) { provider.openFile(uri, "w") }
        File(context.filesDir, "secret.txt").writeText("x")
        for (path in listOf("clip/..%2F..%2Fsecret.txt", "clip/..", "other/a", "clip", "report/%2Fetc%2Fhosts")) {
            assertThrows(path, FileNotFoundException::class.java) {
                provider.openFile(Uri.parse("content://${context.packageName}.share/$path"), "r")
            }
        }
    }

    @Test
    fun `the result picture`() {
        val c = clip()
        val m = Measurement(Timing(times), c.analysis!!.flashes, c.edits, c.direction)
        val image = ReportImage.draw(m, c.analysis!!, ReportInfo(c.title, c.setup + ("Resolution" to "240 fps, 4.2 ms per frame")))
        assertEquals(1080, image.width)
        write(image, "report")
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-420dpi")
    fun `start and result screens`() {
        val c = clip().apply { summary = "33.3 ms"; save() }
        write(Robolectric.buildActivity(MainActivity::class.java).setup().get(), "main")

        val intent = Intent(context, AnalyzeActivity::class.java).putExtra(AnalyzeActivity.CLIP, c.file.name)
        val screen = Robolectric.buildActivity(AnalyzeActivity::class.java, intent).setup().get()
        // There is no video decoder here, so the frame clock and a picture are put in by hand.
        set(screen, "times", times)
        find<FrameView>(screen)!!.bitmap = picture()
        AnalyzeActivity::class.java.getDeclaredMethod("refresh").apply { isAccessible = true }.invoke(screen)
        write(screen, "result")
        val chart = find<TraceChart>(screen)!!
        chart.onPick(Measurement(Timing(times), c.analysis!!.flashes, c.edits, c.direction).readings[3])
        write(screen, "flash")
    }

    @Test
    @Config(qualifiers = "w920dp-h411dp-land-420dpi")
    fun `camera screen`() {
        val screen = Robolectric.buildActivity(CameraActivity::class.java).setup().get()
        set(screen, "opened", true)
        val limits = org.fpvlatency.cam.camera.Limits(20_000L..4_166_666L, 50..6400, -12..12, 0.166f, 10f, 1f..8f)
        screen.onReady(limits, org.fpvlatency.core.ManualSupport.CONFIRMED, org.fpvlatency.cam.camera.Controls(manual = true, exposureNs = 4_166_666, iso = 400))
        screen.onLive(org.fpvlatency.cam.camera.Live(239.8, 4_166_000, 400, 2.1f, 3_000_000, 90.0, 0.0))
        write(screen, "camera")
    }

    @Test
    fun `boxes are dragged, also after a closer look`() {
        val preview = View(RuntimeEnvironment.getApplication())
        val hud = org.fpvlatency.cam.ui.HudView(RuntimeEnvironment.getApplication(), preview)
        val parent = android.widget.FrameLayout(RuntimeEnvironment.getApplication()).apply { addView(preview); addView(hud) }
        parent.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
        parent.layout(0, 0, 1600, 900)
        var calls = 0
        hud.onRegions = { calls++ }
        var now = 1000L
        fun touch(action: Int, vararg at: Pair<Float, Float>) {
            now += 20
            val ids = Array(at.size) { i -> android.view.MotionEvent.PointerProperties().apply { id = i } }
            val points = Array(at.size) { i -> android.view.MotionEvent.PointerCoords().apply { x = at[i].first; y = at[i].second } }
            hud.onTouchEvent(android.view.MotionEvent.obtain(1000, now, action, at.size, ids, points, 0, 0, 1f, 1f, 0, 0, 0, 0))
        }
        fun drag(x: Float, y: Float, dx: Float, dy: Float) {
            now += 1000
            touch(0, x to y)
            touch(2, x + dx to y + dy)
            touch(1, x + dx to y + dy)
        }
        hud.display = Region(0.50, 0.50, 0.54, 0.58)
        drag(832f, 486f, 160f, -90f) // a small box by its middle
        same(Region(0.60, 0.40, 0.64, 0.48), hud.display)
        assertEquals(1, calls)

        // Two fingers move apart: four times as large, around the middle of the box.
        now += 1000
        touch(0, 892f to 396f)
        touch(5 or (1 shl 8), 892f to 396f, 1092f to 396f)
        for (i in 1..30) touch(2, 892f - 10 * i to 396f, 1092f + 10 * i to 396f)
        touch(6 or (1 shl 8), 592f to 396f, 1392f to 396f)
        touch(1, 592f to 396f)
        val zoom = preview.scaleX
        assertTrue("zoom $zoom", zoom > 3f)
        same(Region(0.60, 0.40, 0.64, 0.48), hud.display)
        val x = preview.translationX + 0.62f * 1600 * zoom
        val y = preview.translationY + 0.44f * 900 * zoom
        assertEquals(992f, x, 40f)
        drag(x, y, 16f * zoom, 0f) // the finger now moves it more finely
        same(Region(0.61, 0.40, 0.65, 0.48), hud.display)
        assertEquals(2, calls)

        hud.recording = true
        assertEquals(1f, preview.scaleX, 0f)
        drag(1008f, 396f, 100f, 0f)
        same(Region(0.61, 0.40, 0.65, 0.48), hud.display)
        assertEquals(2, calls)
        hud.recording = false
    }

    private fun same(a: Region, b: Region) {
        for ((x, y) in listOf(a.left to b.left, a.top to b.top, a.right to b.right, a.bottom to b.bottom)) assertEquals(x, y, 0.002)
    }

    @Test
    fun `a way to start the camera comes back as it was stored`() {
        val all = Recipe(
            "sensor 2, everything", split = true, announce = false, honest = true, single = true, named = true, operation = 1, calm = true,
            system = true, hevc = true, sensor = "2",
        )
        assertEquals(all, Recipe.restore(all.store()))
        assertEquals(Recipe("plain"), Recipe.restore(Recipe("plain").store()))
        assertNull(Recipe.restore("plain")) // as version 0.2 stored it
        assertNull(Recipe.restore(null))
    }

    @Test
    @Config(qualifiers = "w920dp-h411dp-land-420dpi")
    fun `lab screen`() {
        val screen = Robolectric.buildActivity(LabActivity::class.java).setup().get()
        val mode = CaptureMode("0", "Back 0 (23 mm)", android.util.Size(1280, 720), 480, true, true)
        val note = LabActivity::class.java.getDeclaredMethod("note", CameraLab.Step::class.java).apply { isAccessible = true }
        note.invoke(screen, CameraLab.Step(1, 30, mode, "plain", "camera error 4 at 812 ms", false))
        note.invoke(screen, CameraLab.Step(2, 30, mode, "sensor 2, plain", "480 fps", true))
        note.invoke(screen, CameraLab.Step(3, 30, mode, "sensor 2, system recorder", null, false))
        write(screen, "lab")
    }

    private fun picture() = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888).apply {
        val c = Canvas(this)
        c.drawColor(0xFF20242A.toInt())
        c.drawCircle(256f, 340f, 90f, Paint().apply { color = Color.WHITE })
        c.drawOval(760f, 210f, 1110f, 525f, Paint().apply { color = 0xFF7C8794.toInt() })
    }

    private fun set(target: Any, name: String, value: Any) =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)

    private fun views(v: View): Sequence<View> = sequence {
        yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(views(v.getChildAt(i)))
    }

    private inline fun <reified T : View> find(a: Activity): T? = views(a.window.decorView).filterIsInstance<T>().firstOrNull()

    private fun write(a: Activity, name: String) {
        shadowOf(Looper.getMainLooper()).idle()
        val root = a.window.decorView
        val b = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(b))
        write(b, name)
    }

    private fun write(b: Bitmap, name: String) {
        val file = File("build/screens/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(file.length() > 1000)
    }
}
