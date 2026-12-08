package com.mrndtvndv.term.display

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import com.mrndtvndv.term.TermApplication
import java.io.FileNotFoundException

/**
 * The skiff sessions for the display of Viewarchy ([DisplayWindows]), at content://<package>.windows:
 * - windows: one row per session (id, title, kind "terminal", state, left, since, front), observed for changes;
 * - window?id=&cols=&rows=[&lead=1]: the session opened for a tile, a socket with [WindowFrames] both ways; with lead,
 *   the tile takes the session's lead (it has just come to the display).
 * Only Viewarchy may use it, by the UID Android stamps on the call; any other caller gets a [SecurityException].
 */
class WindowsProvider : ContentProvider() {
    override fun onCreate() = true

    private fun windows(): DisplayWindows {
        val packages = context?.packageManager?.getPackagesForUid(Binder.getCallingUid())
        if (packages.isNullOrEmpty() || VIEWARCHY !in packages) {
            throw SecurityException("Only Viewarchy may show the sessions of Termarchy")
        }
        return (requireNotNull(context).applicationContext as TermApplication).container.displayWindows
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
                       sortOrder: String?): Cursor {
        val windows = windows().windows
        return MatrixCursor(COLUMNS).apply {
            windows.forEach {
                addRow(arrayOf<Any>(it.id, it.title, "terminal", it.state, it.left, it.since, if (it.front) 1 else 0))
            }
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val windows = windows()
        if (uri.lastPathSegment != WINDOW_PATH) throw FileNotFoundException(uri.toString())
        val id = uri.getQueryParameter("id")
        val columns = uri.getQueryParameter("cols")?.toIntOrNull()
        val rows = uri.getQueryParameter("rows")?.toIntOrNull()
        if (id == null || columns == null || rows == null) throw FileNotFoundException(uri.toString())
        val lead = uri.getQueryParameter("lead") == "1"
        return windows.open(id, columns, rows, lead) ?: throw FileNotFoundException("Not connected to the server of $id")
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    companion object {
        private const val VIEWARCHY = "org.ferrao.viewarchy"
        private const val WINDOW_PATH = "window"
        private val COLUMNS = arrayOf("id", "title", "kind", "state", "left", "since", "front")

        /** Tells the observers (Viewarchy) that the sessions changed. */
        fun notifyChanged(context: Context) =
            context.contentResolver.notifyChange(Uri.parse("content://${context.packageName}.windows/windows"), null)
    }
}
