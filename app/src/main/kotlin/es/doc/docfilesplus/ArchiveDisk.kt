package es.doc.docfilesplus

import java.io.File
import java.io.IOException
import java.time.Instant

/**
 * Un comprimido como si fuera un sitio más, de solo lectura. De un ZIP se saca cada archivo por separado.
 * Los 7Z, los RAR y los TAR suelen ir comprimidos de una pieza: el primero que se pide los extrae enteros en [work].
 */
class ArchiveDisk(
    override val id: String,
    /** El comprimido tal como se ve en su carpeta. */
    val origin: RemoteItem,
    private val archive: File,
    val password: String?,
    private val work: File,
    private val entries: List<Archives.Entry>,
    private val extractAll: (into: File, watch: Watch) -> Unit,
) : Disk {
    override val label get() = origin.name

    private val isZip = !Archives.isRar(archive) && !Archives.is7z(archive) && !Archives.isTar(archive.name)
    private val folders = LinkedHashMap<String, LinkedHashMap<String, RemoteItem>>()
    private val real = HashMap<String, Archives.Entry>()
    private var whole: File? = null

    init {
        folders[""] = LinkedHashMap()
        for (entry in entries) {
            // Los nombres peligrosos no se enseñan: tampoco se podrían sacar.
            val path = runCatching { Archives.safeName(entry.name) }.getOrNull() ?: continue
            if (entry.isDir) folder(path) else {
                folder(if ('/' in path) path.substringBeforeLast('/') else "")
                put(path, false, entry)
                real[path] = entry
            }
        }
    }

    /** Muchos comprimidos no traen las carpetas, solo los archivos que hay en ellas. */
    private fun folder(path: String) {
        if (path in folders) return
        folders[path] = LinkedHashMap()
        folder(if ('/' in path) path.substringBeforeLast('/') else "")
        put(path, true, null)
    }

    private fun put(path: String, isDir: Boolean, entry: Archives.Entry?) {
        val name = path.substringAfterLast('/')
        val time = entry?.modified?.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).toString() }.orEmpty()
        folders.getValue(if ('/' in path) path.substringBeforeLast('/') else "")[name] = RemoteItem(name, "$id:$path", isDir, entry?.size ?: -1, time)
    }

    override fun list(path: String) = folders[path]?.values?.toList() ?: throw IOException("Esa carpeta no está en el comprimido")

    @Synchronized
    override fun fetch(path: String, to: File, watch: Watch) {
        val entry = real[path] ?: throw IOException("«${Paths.name(path)}» no está en el comprimido")
        if (!isZip) return LocalDisk.copyFile(Archives.inside(all(watch), path), to, watch)
        if (to.exists()) throw IOException("Ya existe «${to.name}»")
        to.parentFile?.mkdirs()
        val part = Parts.make(to.parentFile)
        try {
            Archives.extractOne(archive, entry.name, part, password, watch)
            if (entry.modified > 0) part.setLastModified(entry.modified)
            if (!part.renameTo(to)) throw IOException("No se ha podido crear «${to.name}»")
        } finally {
            Parts.drop(part)
        }
    }

    private fun all(watch: Watch): File = whole ?: File(work, "contenido").also { into ->
        into.deleteRecursively()
        try {
            extractAll(into, watch)
        } catch (e: Throwable) {
            into.deleteRecursively()
            throw e
        }
        whole = into
    }

    private fun closed(): Nothing = throw IOException("Dentro de un comprimido no se puede cambiar nada. Saca antes los archivos.")
    override fun makeFolder(path: String) = closed()
    override fun duplicate(path: String, isDir: Boolean, to: String, watch: Watch) = closed()
    override fun move(path: String, isDir: Boolean, to: String) = closed()
    override fun remove(path: String, isDir: Boolean) = closed()
    override fun store(from: File, to: String, watch: Watch) = closed()
}
