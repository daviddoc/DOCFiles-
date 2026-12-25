package es.doc.docfilesplus

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File
import java.io.IOException
import java.util.UUID

/** OneDrive como un sitio más. Solo da por copiado lo que ha comprobado. */
object CloudDisk : Disk {
    override val id = "onedrive"
    override val label = "OneDrive"

    override fun list(path: String) = OneDrive.list(path).map { it.copy(path = "$id:${it.path}") }
    override fun makeFolder(path: String) = OneDrive.makeFolder(path)
    override fun duplicate(path: String, isDir: Boolean, to: String, watch: Watch) {
        watch.check()
        OneDrive.duplicate(path, isDir, to)
    }
    override fun move(path: String, isDir: Boolean, to: String) = OneDrive.move(path, isDir, to)
    override fun remove(path: String, isDir: Boolean) = OneDrive.remove(path, isDir)

    override fun fetch(path: String, to: File, watch: Watch) {
        if (to.exists()) throw IOException("Ya existe «${to.name}»")
        val state = OneDrive.stat(path) ?: throw IOException("«${Paths.name(path)}» ya no está en OneDrive")
        to.parentFile?.mkdirs()
        val part = File(to.parentFile, "${LocalDisk.PART}${UUID.randomUUID()}")
        try {
            cancellable(watch) { OneDrive.download(path, part) }
            if (part.length() != state.size || OneDrive.hash(part) != state.hash) {
                throw IOException("«${to.name}» no ha llegado bien. Inténtalo de nuevo.")
            }
            if (!part.renameTo(to)) throw IOException("No se ha podido crear «${to.name}»")
            watch.step(state.size)
        } finally {
            part.delete()
        }
    }

    override fun store(from: File, to: String, watch: Watch) {
        val modified = from.lastModified()
        val sent = RemoteState(OneDrive.hash(from), from.length())
        cancellable(watch) { OneDrive.upload(from, to) }
        val there = OneDrive.stat(to)
        val same = there == sent || there != null && there.size > 0 && when {
            // OneDrive retoca estos formatos: en los nuevos se compara el contenido; en los demás no se puede.
            Office.isModern(to) -> sameDocument(from, to)
            Office.isReadOnly(to) -> true
            else -> false
        }
        if (!same || from.lastModified() != modified || from.length() != sent.size) {
            throw IOException("«${Paths.name(to)}» no ha llegado bien a OneDrive. El original sigue en su sitio.")
        }
        watch.step(sent.size)
    }

    private fun sameDocument(from: File, to: String): Boolean {
        val back = File.createTempFile("comprobar", null)
        try {
            OneDrive.download(to, back)
            return Office.sameContent(from, back)
        } finally {
            back.delete()
        }
    }

    private fun cancellable(watch: Watch, block: () -> Unit) {
        watch.check()
        watch.onCancel = { OneDrive.stopTransfers() }
        try {
            block()
        } catch (e: IOException) {
            watch.check()
            throw e
        } finally {
            watch.onCancel = {}
        }
        watch.check()
    }
}

/** Los sitios que hay ahora mismo: OneDrive, el dispositivo y sus tarjetas. */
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

    fun find(path: String): Disk? = Paths.place(path).let { id -> if (id == CLOUD) CloudDisk else local.firstOrNull { it.id == id } }
    fun of(path: String): Disk = find(path) ?: throw IOException("Ese almacenamiento no está conectado")

    fun isCloud(path: String) = Paths.place(path) == CLOUD
    fun list(path: String) = of(path).list(Paths.raw(path))
    fun names(path: String) = of(path).names(Paths.raw(path))

    /** Nombre corto de una carpeta y ruta que se enseña. */
    fun label(path: String) = Paths.name(path).ifEmpty { find(path)?.label ?: Paths.place(path) }
    fun show(path: String) = listOf(find(path)?.label ?: Paths.place(path), Paths.raw(path)).filter { it.isNotEmpty() }.joinToString("/")

    fun hasAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
}
