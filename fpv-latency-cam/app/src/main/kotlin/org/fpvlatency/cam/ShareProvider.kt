package org.fpvlatency.cam

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.fpvlatency.cam.video.Clip
import java.io.File
import java.io.FileNotFoundException

/** Lets the app a user shares to read that one file. Not exported: access is granted per share, read only. */
class ShareProvider : ContentProvider() {
    override fun onCreate() = true

    private fun file(uri: Uri): File {
        val (kind, name) = uri.pathSegments.takeIf { it.size == 2 } ?: throw FileNotFoundException("$uri")
        val folder = when (kind) {
            "clip" -> Clip.folder(context!!)
            "report" -> reports(context!!)
            else -> throw FileNotFoundException("$uri")
        }
        // The name has to be a file of that folder, not a path out of it.
        return folder.listFiles().orEmpty().firstOrNull { it.name == name && it.isFile } ?: throw FileNotFoundException("$uri")
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read only")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = typeOf(uri.lastPathSegment.orEmpty())

    override fun query(uri: Uri, projection: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor {
        val f = file(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> f.name
                    OpenableColumns.SIZE -> f.length()
                    else -> null
                }
            })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0

    companion object {
        fun reports(context: Context) = File(context.cacheDir, "reports").apply { mkdirs() }

        fun typeOf(name: String) = when (name.substringAfterLast('.')) {
            "png" -> "image/png"
            "csv" -> "text/csv"
            "txt" -> "text/plain"
            "mp4" -> "video/mp4"
            else -> "application/octet-stream"
        }

        fun uri(context: Context, file: File): Uri = Uri.Builder().scheme("content").authority("${context.packageName}.share")
            .appendPath(if (file.parentFile == reports(context)) "report" else "clip").appendPath(file.name).build()
    }
}
