package dev.jdtech.jellyfin.player.local.engine

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicInteger

/** Test APK only: exact same-UID, seekable, read-only synthetic fixture. */
class MpvContentFixtureProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (uri != URI || mode != "r") throw FileNotFoundException("Synthetic read-only fixture")
        val descriptor = ParcelFileDescriptor.open(fixture(), ParcelFileDescriptor.MODE_READ_ONLY)
        opens.incrementAndGet()
        return descriptor
    }

    private fun fixture() = File(requireNotNull(context).cacheDir, FILE_NAME)

    override fun getType(uri: Uri): String? = if (uri == URI) "video/mp4" else null

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        if (uri != URI) return null
        val columns = projection?.toList() ?: listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns.toTypedArray()).apply {
            addRow(columns.map { column ->
                when (column) {
                    OpenableColumns.DISPLAY_NAME -> FILE_NAME
                    OpenableColumns.SIZE -> fixture().length()
                    else -> null
                }
            })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    companion object {
        const val FILE_NAME = "mpv-content-ci-fixture.mp4"
        val URI: Uri = Uri.parse("content://dev.jdtech.jellyfin.player.local.test.mpvcontent/fixture.mp4")
        val opens = AtomicInteger()
    }
}
