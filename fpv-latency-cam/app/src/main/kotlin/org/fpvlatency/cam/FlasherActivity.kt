package org.fpvlatency.cam

import android.app.Activity
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import org.fpvlatency.cam.ui.FILL
import org.fpvlatency.cam.ui.Ink
import org.fpvlatency.cam.ui.WRAP
import org.fpvlatency.cam.ui.button
import org.fpvlatency.cam.ui.card
import org.fpvlatency.cam.ui.column
import org.fpvlatency.cam.ui.dp
import org.fpvlatency.cam.ui.chosen
import org.fpvlatency.cam.ui.label
import org.fpvlatency.cam.ui.padded
import org.fpvlatency.cam.ui.row
import kotlin.random.Random

/**
 * Turns a second phone or tablet into the flashing source: the whole screen, or its torch.
 *
 * The phases vary by up to a tenth of a second. A steady beat could stay in step with the video link's own
 * frames and catch it at the same moment every time, which would hide part of the spread.
 */
class FlasherActivity : Activity() {
    private val clock = Handler(Looper.getMainLooper())
    private lateinit var screen: FrameLayout
    private lateinit var panel: View
    private var lit = false
    private enum class Light(val label: String) { COLOR("Color"), WHITE("White"), TORCH("Torch") }

    private var light = Light.COLOR
    private val manager by lazy { getSystemService(CameraManager::class.java)!! }
    private val torchId by lazy {
        runCatching {
            manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it)[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            screenBrightness = 1f
            // The fastest refresh rate gives the sharpest edge.
            preferredDisplayModeId = windowManager.defaultDisplay.supportedModes
                .filter { it.physicalWidth == windowManager.defaultDisplay.mode.physicalWidth }.maxByOrNull { it.refreshRate }?.modeId ?: 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        screen = FrameLayout(this)
        val choices = row()
        val offered = Light.entries.filter { it != Light.TORCH || torchId != null }
        fun choose(l: Light) {
            light(false)
            light = l
            offered.forEachIndexed { i, o -> (choices.getChildAt(i) as TextView).chosen(o == l) }
        }
        for (l in offered) choices.addView(button(l.label, compact = true) { choose(l) })
        panel = column(
            label("Point the FPV camera at this phone and film it together with the goggles. Tap to hide this.", 15f),
            label("Color stays readable when a black bar runs down the goggle screen.", 14f, Ink.MUTED),
            choices, gap = 12,
        ).padded(20, 20).apply { background = card() }
        screen.addView(panel, FrameLayout.LayoutParams(FILL, WRAP, Gravity.BOTTOM).apply { setMargins(dp(20), 0, dp(20), dp(48)) })
        screen.setOnClickListener { panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        choose(Light.COLOR)
        setContentView(screen)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    override fun onResume() {
        super.onResume()
        flip()
    }

    override fun onPause() {
        clock.removeCallbacksAndMessages(null)
        light(false)
        super.onPause()
    }

    private fun flip() {
        light(!lit)
        // Varied, as a steady beat could stay in step with the video link and hide part of the spread.
        // Above 167 ms: more than three flashes a second can trigger seizures.
        clock.postDelayed(::flip, 200L + Random.nextLong(100))
    }

    private fun light(on: Boolean) {
        lit = on
        // Blue and yellow differ in hue as well as in brightness, so either is told apart from a dark screen.
        screen.setBackgroundColor(
            when (light) {
                Light.COLOR -> if (on) Color.YELLOW else Color.BLUE
                Light.WHITE -> if (on) Color.WHITE else Color.BLACK
                Light.TORCH -> Color.BLACK
            },
        )
        // The torch is busy while another app has the camera; the next flash tries again.
        if (light == Light.TORCH) torchId?.let { runCatching { manager.setTorchMode(it, on) } }
    }
}
