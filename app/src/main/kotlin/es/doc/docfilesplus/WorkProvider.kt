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
import java.io.File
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

    /** Archivo del propio dispositivo: /disco/sitio/ruta. El editor escribe directamente en él. */
    private fun onDisk(uri: Uri): File? {
        val parts = uri.pathSegments
        if (parts.firstOrNull() == "storage") {
            val file = File("/" + parts.joinToString("/"))
            Disks.refresh(context!!)
            val roots = Disks.local.map { it.root } + listOfNotNull(Work.lentFolder(context!!))
            if (".." in parts || roots.none { file.path.startsWith(it.path + "/") } || !file.isFile) throw FileNotFoundException("El archivo ya no está ahí")
            return file
        }
        // Direcciones que dio la 1.1 y que algún editor puede recordar.
        if (parts.firstOrNull() != DISK || parts.size < 3) return null
        Disks.refresh(context!!)
        val file = Disks.find("${parts[1]}:")?.file(parts.drop(2).joinToString("/"))
        if (file == null || !file.isFile) throw FileNotFoundException("El archivo ya no está ahí")
        return file
    }

    /** Copias para el menú Compartir: /compartir/lote/número/nombre. */
    private fun shared(uri: Uri): File? {
        val parts = uri.pathSegments
        if (parts.firstOrNull() != SHARE) return null
        val root = File(context!!.cacheDir, SHARE).canonicalFile
        val file = File(root, parts.drop(1).joinToString("/")).canonicalFile
        if (!file.path.startsWith(root.path + "/") || !file.isFile) throw FileNotFoundException("La copia ya no existe")
        return file
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        OpenLog.add(this, "abre en modo «$mode»", uri)
        onDisk(uri)?.let { file ->
            val flags = ParcelFileDescriptor.parseMode(mode) and ParcelFileDescriptor.MODE_CREATE.inv()
            val app = context!!.applicationContext
            val lent = Work.lentFolder(app)?.let { file.path.startsWith(it.path + "/") } == true
            if (mode == "r" || !lent) return ParcelFileDescriptor.open(file, flags)
            return ParcelFileDescriptor.open(file, flags, handler) { WatchService.changed(app) }
        }
        shared(uri)?.let { file ->
            if (mode != "r") throw SecurityException("Solo lectura")
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val item = item(uri)
        if (mode != "r" && !Work.canEdit(item.full())) throw SecurityException("Este tipo de archivo es de solo lectura")
        val file = Work.store(context!!).content(item.id)
        // Sin MODE_CREATE: si la copia no está, es un error y no un archivo vacío.
        val flags = ParcelFileDescriptor.parseMode(mode) and ParcelFileDescriptor.MODE_CREATE.inv()
        if (mode == "r") return ParcelFileDescriptor.open(file, flags)
        val app = context!!.applicationContext
        return ParcelFileDescriptor.open(file, flags, handler) { WatchService.changed(app) }
    }

    override fun getType(uri: Uri): String? = runCatching { Work.mimeType((onDisk(uri) ?: shared(uri))?.name ?: item(uri).name) }.getOrNull()

    override fun query(
        uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?,
    ): Cursor? {
        OpenLog.add(this, "pregunta por ${projection?.joinToString() ?: "todo"}", uri)
        val disk = runCatching { onDisk(uri) }.getOrNull()
        val (name, file) = runCatching {
            (disk ?: shared(uri))?.let { it.name to it } ?: item(uri).let { it.name to Work.store(context!!).content(it.id) }
        }.getOrNull() ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, DATA)
        return MatrixCursor(columns, 1).apply {
            addRow(
                columns.map {
                    when (it) {
                        OpenableColumns.DISPLAY_NAME -> name
                        OpenableColumns.SIZE -> file.length()
                        // Algunos editores la usan para guardar en el sitio. A los de Microsoft se les da file:// (ver Work).
                        DATA -> disk?.path
                        "last_modified" -> file.lastModified()
                        "date_modified" -> file.lastModified() / 1000
                        "mime_type" -> Work.mimeType(name)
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
        const val SHARE = "compartir"
        const val DISK = "disco"
        private const val DATA = "_data"

        private fun uri(parts: List<String>): Uri =
            Uri.Builder().scheme("content").authority(AUTHORITY).apply { parts.forEach(::appendPath) }.build()

        /** La dirección lleva la ruta real, que es lo que buscan Office y otros editores. */
        fun disk(file: File) = uri(file.path.trim('/').split('/'))
        fun disk(path: String) = disk(Disks.of(path).file(Paths.raw(path))!!)
        fun share(file: File) = uri(listOf(SHARE) + file.path.substringAfter("/$SHARE/").split('/'))
        const val AUTHORITY = "es.doc.docfilesplus.work"
    }
}

/** Lo que piden las apps de Microsoft al abrir un archivo, por si hay que averiguar por qué no dejan editarlo. */
object OpenLog {
    private val lines = ArrayDeque<String>()

    fun add(provider: ContentProvider, what: String, uri: Uri) {
        val who = provider.callingPackage ?: return
        if (!who.startsWith("com.microsoft")) return
        val granted = provider.context!!.checkCallingUriPermission(uri, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0
        note("${who.substringAfterLast('.')} $what (.${Paths.extension(uri.lastPathSegment.orEmpty())}, puede escribir: ${if (granted) "sí" else "no"})")
    }

    fun note(text: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())
        synchronized(lines) {
            lines += "$time $text"
            while (lines.size > 40) lines.removeFirst()
        }
    }

    fun text() = synchronized(lines) { lines.joinToString("\n") }
}
