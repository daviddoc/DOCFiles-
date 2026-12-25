package es.doc.docfilesplus

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID

enum class SyncState { SYNCED, PENDING, UPLOADING, CONFLICT, ERROR }

/** Una copia de trabajo y lo que se sabe de su original. */
data class WorkItem(
    val id: String,
    /** Biblioteca de OneDrive de la que procede. */
    val account: String,
    val remotePath: String,
    /** Huella y tamaño del original la última vez que ambos coincidieron. */
    val baseHash: String,
    val baseSize: Long,
    /** SHA-256 de la copia de trabajo en ese mismo momento. */
    val syncedSha: String,
    val state: SyncState = SyncState.SYNCED,
    val error: String = "",
    /** Versión de conflicto que se está creando; se anota antes de subirla. */
    val conflictPath: String = "",
    /** Original del que se separó este archivo por un conflicto. */
    val conflictOf: String = "",
    /** La persona ha confirmado que quiere subir el archivo vacío. */
    val allowEmpty: Boolean = false,
    /**
     * Hay una copia más nueva del mismo original. Esta se conserva por si un editor la
     * tiene abierta: si guarda, se detectará como conflicto y no pisará la versión nueva.
     */
    val retired: Boolean = false,
    /** Alguna vez se ha modificado aquí. Lo que solo se ha leído no se enseña en Cambios. */
    val edited: Boolean = false,
    val updated: Long = 0,
) {
    val name: String get() = remotePath.substringAfterLast('/')
}

/**
 * Guarda cada elemento en una carpeta propia. Los datos se escriben en un archivo
 * temporal, se fuerzan a disco y se renombran: un corte nunca deja uno a medias.
 */
class WorkStore(private val root: File) {
    init {
        root.mkdirs()
    }

    private fun folder(id: String): File {
        require(id.matches(Regex("[0-9a-f-]{36}"))) { "Identificador no válido" }
        return File(root, id)
    }

    /** El nombre interno es fijo; el editor recibe el nombre real aparte. */
    fun content(id: String) = File(folder(id), "contenido")
    fun snapshot(id: String) = File(folder(id), "envio")
    /** Documentos de Office: contenido que había en OneDrive la última vez que coincidieron. */
    fun base(id: String) = File(folder(id), "original")
    fun incoming(id: String) = File(folder(id), "recibido")

    /** Lo que llega de la copia prestada a Office, y la fecha y el tamaño de lo último que se recogió de ella. */
    fun returned(id: String) = File(folder(id), "devuelto")
    fun returnedMark(id: String) = File(folder(id), "prestado")

    fun newId(): String = UUID.randomUUID().toString().also { folder(it).mkdirs() }

    @Synchronized
    fun list(): List<WorkItem> =
        root.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { runCatching { get(it.name) }.getOrNull() }
            .sortedByDescending { it.updated }

    /** Lo que interesa a la persona: lo editado, sin las copias antiguas que no tienen cambios. */
    fun visible(): List<WorkItem> = list().filter { it.state != SyncState.SYNCED || it.edited && !it.retired }

    @Synchronized
    fun get(id: String): WorkItem? {
        val file = File(folder(id), META)
        if (!file.isFile) return null
        val p = Properties().apply { file.inputStream().use(::load) }
        fun text(key: String) = p.getProperty(key, "")
        return WorkItem(
            id = id,
            account = text("account"),
            remotePath = text("remotePath"),
            baseHash = text("baseHash"),
            baseSize = text("baseSize").toLong(),
            syncedSha = text("syncedSha"),
            state = SyncState.valueOf(text("state")),
            error = text("error"),
            conflictPath = text("conflictPath"),
            conflictOf = text("conflictOf"),
            allowEmpty = text("allowEmpty") == "true",
            retired = text("retired") == "true",
            edited = text("edited") == "true",
            updated = text("updated").toLong(),
        )
    }

    @Synchronized
    fun save(item: WorkItem): WorkItem {
        val stamped = item.copy(updated = System.currentTimeMillis())
        val p = Properties()
        p["account"] = stamped.account
        p["remotePath"] = stamped.remotePath
        p["baseHash"] = stamped.baseHash
        p["baseSize"] = stamped.baseSize.toString()
        p["syncedSha"] = stamped.syncedSha
        p["state"] = stamped.state.name
        p["error"] = stamped.error
        p["conflictPath"] = stamped.conflictPath
        p["conflictOf"] = stamped.conflictOf
        p["allowEmpty"] = stamped.allowEmpty.toString()
        p["retired"] = stamped.retired.toString()
        p["edited"] = stamped.edited.toString()
        p["updated"] = stamped.updated.toString()
        val target = File(folder(item.id).apply { mkdirs() }, META)
        val temp = File(target.path + ".tmp")
        FileOutputStream(temp).use {
            p.store(it, null)
            it.fd.sync()
        }
        replace(temp, target)
        return stamped
    }

    @Synchronized
    fun find(account: String, remotePath: String): WorkItem? =
        list().firstOrNull { !it.retired && it.account == account && it.remotePath == remotePath }

    @Synchronized
    fun delete(id: String) {
        // Primero los datos: si se corta aquí, los restos no parecen un elemento válido.
        File(folder(id), META).delete()
        folder(id).deleteRecursively()
    }

    /** Copias sin terminar de abrir. Solo al arrancar, antes de cualquier otra operación. */
    @Synchronized
    fun removeUnfinished() {
        root.listFiles().orEmpty().filter { it.isDirectory && !File(it, META).isFile }.forEach { it.deleteRecursively() }
    }

    companion object {
        private const val META = "datos.properties"

        fun replace(from: File, to: File) {
            try {
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                throw IOException("No se ha podido guardar en el móvil. ¿Queda espacio?", e)
            }
        }
    }
}
