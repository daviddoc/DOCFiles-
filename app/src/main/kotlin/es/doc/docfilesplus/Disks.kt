package es.doc.docfilesplus

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File
import java.io.IOException

/** Una nube como un sitio más. Solo da por copiado lo que ha comprobado. */
open class CloudStore(override val id: String, override val label: String, private val drive: HashedDrive) : Disk {

    override fun list(path: String) = drive.list(path).map { it.copy(path = "$id:${it.path}") }
    override fun makeFolder(path: String) = drive.makeFolder(path)
    override fun duplicate(path: String, isDir: Boolean, to: String, watch: Watch) {
        watch.check()
        drive.duplicate(path, isDir, to)
    }
    override fun move(path: String, isDir: Boolean, to: String) = drive.move(path, isDir, to)
    override fun remove(path: String, isDir: Boolean) = drive.remove(path, isDir)

    override fun fetch(path: String, to: File, watch: Watch) {
        if (to.exists()) throw IOException("Ya existe «${to.name}»")
        if (drive.isConverted(path)) return convert(path, to, watch)
        val state = drive.stat(path) ?: throw IOException("«${Paths.name(path)}» ya no está en $label")
        to.parentFile?.mkdirs()
        val part = Parts.make(to.parentFile)
        try {
            Rclone.cancellable(watch) { drive.download(path, part) }
            if (part.length() != state.size || drive.hash(part) != state.hash) {
                throw IOException("«${to.name}» no ha llegado bien. Inténtalo de nuevo.")
            }
            if (!part.renameTo(to)) throw IOException("No se ha podido crear «${to.name}»")
        } finally {
            Parts.drop(part)
        }
    }

    /** Un documento de Google se copia convertido a Word, Excel o PowerPoint. El original no se puede quitar. */
    private fun convert(path: String, to: File, watch: Watch) {
        if (watch.moving) throw IOException("«${Paths.name(path)}» es un documento de Google. Fuera de su nube se puede copiar, pero no mover.")
        to.parentFile?.mkdirs()
        Rclone.cancellable(watch) { drive.download(path, to) }
        if (to.length() == 0L) {
            to.delete()
            throw IOException("Google no ha entregado «${Paths.name(path)}»")
        }
    }

    override fun store(from: File, to: String, watch: Watch) {
        val modified = from.lastModified()
        val sent = RemoteState(drive.hash(from), from.length())
        Rclone.cancellable(watch) { drive.upload(from, to) }
        val there = drive.stat(to)
        val same = there == sent || there != null && there.size > 0 && when {
            id != Disks.CLOUD -> false
            // OneDrive retoca estos formatos: en los nuevos se compara el contenido; en los demás no se puede.
            Office.isModern(to) -> sameDocument(from, to)
            Office.isReadOnly(to) -> true
            else -> false
        }
        if (!same || from.lastModified() != modified || from.length() != sent.size) {
            throw IOException("«${Paths.name(to)}» no ha llegado bien a $label. El original sigue en su sitio.")
        }
    }

    private fun sameDocument(from: File, to: String): Boolean {
        val back = File.createTempFile("comprobar", null)
        try {
            drive.download(to, back)
            return Office.sameContent(from, back)
        } finally {
            back.delete()
        }
    }
}

object CloudDisk : CloudStore("onedrive", "OneDrive", OneDrive)

/** Los sitios que hay ahora mismo: OneDrive, el dispositivo, sus tarjetas y los servidores. */
object Disks {
    const val CLOUD = "onedrive"
    const val LOCAL = "movil"

    @Volatile var local = listOf<LocalDisk>()
        private set

    fun refresh(context: Context) {
        val volumes = context.getSystemService(StorageManager::class.java).storageVolumes
        val name = if (context.resources.configuration.smallestScreenWidthDp >= 600) "Tableta" else "Móvil"
        val found = volumes.mapNotNull { volume ->
            if (volume.state != Environment.MEDIA_MOUNTED) return@mapNotNull null
            @Suppress("DEPRECATION")
            val root = when {
                volume.isPrimary -> Environment.getExternalStorageDirectory()
                Build.VERSION.SDK_INT >= 30 -> volume.directory
                else -> volume.uuid?.let { File("/storage/$it") }
            } ?: return@mapNotNull null
            if (volume.isPrimary) LocalDisk(LOCAL, name, root)
            else LocalDisk("sd-${volume.uuid?.lowercase() ?: return@mapNotNull null}", volume.getDescription(context), root)
        }
        if (found.map { it.id to it.root } != local.map { it.id to it.root }) local = found.sortedBy { it.id != LOCAL }
    }

    /** Los comprimidos en los que se ha entrado. Duran lo que la app. */
    val archives = java.util.concurrent.ConcurrentHashMap<String, ArchiveDisk>()
    const val ARCHIVE = "zip-"
    fun isArchive(path: String) = path.startsWith(ARCHIVE)

    /** Hay que traerlo antes de usarlo: no es un archivo del dispositivo. */
    fun isAway(path: String) = isRemote(path) || isArchive(path)

    /** La carpeta donde está el comprimido, aunque esté dentro de otro. */
    fun outside(path: String): String = archives[Paths.place(path)]?.let { outside(Paths.parent(it.origin.path)) } ?: path

    fun find(path: String): Disk? = Paths.place(path).let { id -> if (isArchive(id)) archives[id] else if (id == CLOUD) CloudDisk else local.firstOrNull { it.id == id } ?: Servers.find(id)?.let(Servers::disk) }
    fun of(path: String): Disk = find(path) ?: throw IOException("Ese almacenamiento no está conectado")

    fun isCloud(path: String) = Paths.place(path) == CLOUD
    fun isNet(path: String) = Servers.isServer(Paths.place(path))

    /** SMB y FTP borran para siempre. Las nubes tienen su papelera. */
    fun hasTrash(path: String) = !isNet(path) || Servers.find(Paths.place(path))?.type?.cloud == true

    /** No está en el dispositivo: para editarlo hace falta una copia de trabajo. */
    fun isRemote(path: String) = isCloud(path) || isNet(path)
    fun list(path: String) = of(path).list(Paths.raw(path))
    fun names(path: String) = of(path).names(Paths.raw(path))

    /** Nombre corto de una carpeta y ruta que se enseña. */
    fun label(path: String) = Paths.name(path).ifEmpty { find(path)?.label ?: Paths.place(path) }
    fun show(path: String): String = listOf(archives[Paths.place(path)]?.let { show(it.origin.path) } ?: find(path)?.label ?: Paths.place(path), Paths.raw(path)).filter { it.isNotEmpty() }.joinToString("/")

    fun hasAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
}
