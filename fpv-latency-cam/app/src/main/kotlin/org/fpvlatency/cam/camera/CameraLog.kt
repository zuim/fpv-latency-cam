package org.fpvlatency.cam.camera

import android.app.Activity
import android.content.Context
import org.fpvlatency.cam.AnalyzeActivity
import org.fpvlatency.cam.BuildConfig
import org.fpvlatency.cam.ShareProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What the camera was asked and how it answered, kept on the phone until the user shares it. */
object CameraLog {
    private const val LIMIT = 200_000L

    @Synchronized
    fun add(context: Context, line: String) {
        runCatching {
            val file = File(context.filesDir, "camera-log.txt")
            if (file.length() > LIMIT) file.writeText(file.readText().takeLast((LIMIT / 2).toInt()))
            file.appendText("${SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())} $line\n")
        }
    }

    /** Opens the share sheet with the phone's camera data and the log. */
    fun share(activity: Activity) {
        val log = File(activity.filesDir, "camera-log.txt")
        val report = File(ShareProvider.reports(activity), "camera-report.txt")
        report.writeText(
            "FPV Latency Cam ${BuildConfig.VERSION_NAME}\n" +
                runCatching { CaptureModes.describe(activity) }.getOrElse { "The cameras could not be read: $it" } +
                "\n== Log\n" + if (log.exists()) log.readText() else "empty\n",
        )
        activity.startActivity(AnalyzeActivity.chooser(activity, listOf(report), "Camera report", ""))
    }
}
