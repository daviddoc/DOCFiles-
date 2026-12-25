package es.doc.docfilesplus

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.FileNotFoundException

/** Entrega al editor la copia de trabajo y detecta cuándo termina de escribir. */
class WorkProvider : ContentProvider() {
    private val handler by lazy { Handler(HandlerThread("work-close").apply { start() }.looper) }

    override fun onCreate() = true

    private fun item(uri: Uri): WorkItem {
        val id = uri.pathSegments.firstOrNull() ?: throw FileNotFoundException("Dirección no válida")
        val item = runCatching { Work.store(context!!).get(id) }.getOrNull()
        return item ?: throw FileNotFoundException("Esta copia ya no existe. Ábrela de nuevo desde DOCFiles+.")
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val item = item(uri)
        val file = Work.store(context!!).content(item.id)
        // Sin MODE_CREATE: si la copia no está, es un error y no un archivo vacío.
        val flags = ParcelFileDescriptor.parseMode(mode) and ParcelFileDescriptor.MODE_CREATE.inv()
        if (mode == "r") return ParcelFileDescriptor.open(file, flags)
        val app = context!!.applicationContext
        return ParcelFileDescriptor.open(file, flags, handler) { WatchService.changed(app) }
    }

    override fun getType(uri: Uri): String? = runCatching { Work.mimeType(item(uri).name) }.getOrNull()

    override fun query(
        uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?,
    ): Cursor? {
        val item = runCatching { item(uri) }.getOrNull() ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns, 1).apply {
            addRow(
                columns.map {
                    when (it) {
                        OpenableColumns.DISPLAY_NAME -> item.name
                        OpenableColumns.SIZE -> Work.store(context!!).content(item.id).length()
                        else -> null
                    }
                },
            )
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0

    companion object {
        const val AUTHORITY = "es.doc.docfilesplus.work"
    }
}
