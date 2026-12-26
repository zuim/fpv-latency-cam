package org.fpvlatency.cam

import android.app.Application
import org.fpvlatency.cam.camera.CameraLog
import org.fpvlatency.cam.ui.Fonts

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Fonts.load(this)
        forgetOldFailures()
        // A crash goes into the camera report too, or nobody would learn of it.
        val usual = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            CameraLog.add(this, "app crashed: ${e.stackTraceToString().take(3000)}")
            usual?.uncaughtException(thread, e)
        }
    }

    /** A new way to start the camera may run what failed before, so what was learned without it is dropped once. */
    private fun forgetOldFailures() {
        val learned = getSharedPreferences("camera-learned", MODE_PRIVATE)
        if (learned.getInt("ways", 0) == WAYS) return
        learned.edit().clear().putInt("ways", WAYS).apply()
        getSharedPreferences("camera", MODE_PRIVATE).edit().clear().apply()
    }

    private companion object {
        /** Counts up whenever a way is added to Recipe. */
        const val WAYS = 1
    }
}
