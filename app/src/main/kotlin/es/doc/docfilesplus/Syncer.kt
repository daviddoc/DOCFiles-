package es.doc.docfilesplus

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RemoteState(val hash: String, val size: Long)

/** Lo que el sincronizador necesita del servicio remoto. */
interface Remote {
    /** Identifica la cuenta conectada; vacío si no hay ninguna. */
    fun account(): String

    /** null solo si es seguro que el archivo no existe. Si no se sabe, lanza un error. */
    fun stat(path: String): RemoteState?
    fun download(path: String, target: File)

    /** Escribe siempre, aunque la fecha y el tamaño coincidan. */
    fun upload(source: File, path: String)

    /** Huella local calculada igual que la del servicio. */
    fun hash(file: File): String
}

/**
 * Sube las copias de trabajo modificadas. Reglas:
 * - nunca escribe sobre un original que haya cambiado;
 * - nunca da por subido algo que no se ha comprobado en el destino;
 * - nunca borra una copia de trabajo con cambios.
 */
class Syncer(
    private val store: WorkStore,
    private val remote: Remote,
    private val settleMs: Long = 2000,
    device: String = "móvil",
    private val onChange: () -> Unit = {},
) {
    private val lock = Any()

    /** Nombre del dispositivo apto para un archivo de OneDrive. */
    private val device = device.replace(Regex("[\"*:<>?/\\\\|\\p{Cntrl}]"), " ")
        .replace(Regex("\\s+"), " ").trim(' ', '.').take(40).trim(' ', '.').ifEmpty { "móvil" }

    /** Prepara la copia de trabajo de un archivo. Si tiene cambios sin subir, la conserva. */
    fun open(path: String): WorkItem = synchronized(lock) {
        val account = remote.account()
        if (account.isEmpty()) throw IOException("OneDrive no está conectado")
        val known = store.find(account, path)
        if (known != null && store.content(known.id).isFile && isDirty(known)) return known

        val state = remote.stat(path) ?: throw IOException("El archivo ya no está en OneDrive")
        if (state.hash.isEmpty()) throw IOException("OneDrive no da la huella de este archivo")
        if (known != null && matches(known, state) && store.content(known.id).isFile) return known

        // Cada versión descargada tiene su propia copia. Nunca se cambia el contenido de una
        // que un editor pueda tener abierta.
        val id = store.newId()
        val incoming = store.incoming(id)
        remote.download(path, incoming)
        if (incoming.length() != state.size || remote.hash(incoming) != state.hash) {
            store.delete(id)
            throw IOException("El archivo ha cambiado durante la descarga. Vuelve a abrirlo.")
        }
        val sha = sha256(incoming)
        WorkStore.replace(incoming, store.content(id))
        if (known != null) store.get(known.id)?.let { store.save(it.copy(retired = true)) }
        save(WorkItem(id, account, path, state.hash, state.size, sha))
    }

    /** ¿Hay algo que la persona podría perder si se borrase la copia? */
    fun isDirty(item: WorkItem): Boolean {
        val file = store.content(item.id)
        return file.isFile && sha256(file) != item.syncedSha
    }

    /** Contenido ya examinado: evita leer entero cada archivo en cada revisión. */
    private val clean = HashMap<String, Triple<Long, Long, String>>()

    private fun looksDirty(item: WorkItem): Boolean {
        val file = store.content(item.id)
        val seen = Triple(file.lastModified(), file.length(), item.syncedSha)
        if (clean[item.id] == seen) return false
        val dirty = isDirty(item)
        // Un archivo recién tocado podría cambiar de nuevo sin que varíe su fecha.
        if (!dirty && System.currentTimeMillis() - seen.first > 5000) clean[item.id] = seen else clean.remove(item.id)
        return dirty
    }

    /** Anota los cambios antes de intentar subirlos. Devuelve cuántos quedan por subir. */
    fun scan(): Int = synchronized(lock) {
        var pending = 0
        for (item in store.list()) {
            if (!looksDirty(item)) {
                // La persona deshizo el cambio: ya no hay nada que subir.
                val waiting = item.state != SyncState.SYNCED && item.state != SyncState.CONFLICT
                if (waiting && store.content(item.id).isFile) {
                    save(item.copy(state = SyncState.SYNCED, error = "", allowEmpty = false))
                }
                continue
            }
            pending++
            if (item.state == SyncState.SYNCED || item.state == SyncState.CONFLICT) {
                save(item.copy(state = SyncState.PENDING, error = ""))
            }
        }
        pending
    }

    /** Sube todo lo pendiente. Devuelve cuántos siguen sin subir. */
    fun syncAll(): Int {
        scan()
        return store.list().count { it.state != SyncState.SYNCED && it.state != SyncState.CONFLICT && !sync(it.id) }
    }

    /** Devuelve true si la copia de trabajo está en OneDrive tal como está ahora. */
    fun sync(id: String): Boolean = synchronized(lock) {
        var item = store.get(id) ?: return true
        val snapshot = store.snapshot(id)
        try {
            val sha = takeSnapshot(item) ?: return false
            if (sha == item.syncedSha) {
                if (item.state != SyncState.SYNCED && item.state != SyncState.CONFLICT) {
                    save(item.copy(state = SyncState.SYNCED, error = "", allowEmpty = false))
                }
                return true
            }
            val account = remote.account()
            if (account.isEmpty()) throw IOException("OneDrive no está conectado")
            if (account != item.account) throw IOException("Este archivo es de otra cuenta de OneDrive")
            if (snapshot.length() == 0L && item.baseSize > 0 && !item.allowEmpty) {
                throw IOException("El editor ha dejado el archivo vacío. Ábrelo para revisarlo o confirma la subida.")
            }

            item = save(item.copy(state = SyncState.UPLOADING, error = ""))
            val sent = RemoteState(remote.hash(snapshot), snapshot.length())
            val current = remote.stat(item.remotePath)
            when {
                // Subida anterior que terminó, pero no llegó a anotarse.
                current == sent -> finish(item, sent, sha)
                current != null && matches(item, current) -> {
                    remote.upload(snapshot, item.remotePath)
                    verify(item.remotePath, sent)
                    finish(item, sent, sha)
                }
                else -> uploadConflict(item, snapshot, sent, sha)
            }
            // Si se guardó otra vez durante la subida, queda pendiente.
            val latest = store.get(id) ?: return true
            if (!isDirty(latest)) return true
            save(latest.copy(state = SyncState.PENDING))
            return false
        } catch (e: Exception) {
            val latest = store.get(id)
            if (latest != null) {
                save(latest.copy(state = SyncState.ERROR, error = e.message ?: e.javaClass.simpleName))
            }
            return false
        } finally {
            snapshot.delete()
        }
    }

    fun confirmEmpty(id: String) = synchronized(lock) {
        store.get(id)?.let { save(it.copy(allowEmpty = true)) }
        Unit
    }

    /** Quita la copia de este móvil. Con cambios sin subir, exige [force]. */
    fun forget(id: String, force: Boolean = false): Boolean = synchronized(lock) {
        val item = store.get(id) ?: return true
        if (!force && isDirty(item)) return false
        store.delete(id)
        clean.remove(id)
        onChange()
        true
    }

    /** Retira copias ya subidas y sin uso desde [olderThan]. */
    fun cleanUp(olderThan: Long) {
        for (item in store.list()) {
            val used = maxOf(item.updated, store.content(item.id).lastModified())
            if (used < olderThan) forget(item.id)
        }
    }

    private fun uploadConflict(start: WorkItem, snapshot: File, sent: RemoteState, sha: String) {
        var item = start
        // Un intento anterior pudo subir la versión de conflicto y cortarse después.
        val previous = item.conflictPath.takeIf { it.isNotEmpty() }?.let(remote::stat)
        if (previous != sent) {
            if (item.conflictPath.isEmpty() || previous != null) {
                item = save(item.copy(conflictPath = freeConflictPath(item.remotePath)))
            }
            remote.upload(snapshot, item.conflictPath)
            verify(item.conflictPath, sent)
        }
        // A partir de aquí la copia de trabajo pertenece al archivo nuevo.
        save(
            item.copy(
                remotePath = item.conflictPath,
                conflictPath = "",
                conflictOf = start.remotePath,
                retired = false,
                baseHash = sent.hash,
                baseSize = sent.size,
                syncedSha = sha,
                state = SyncState.CONFLICT,
                error = "",
                allowEmpty = false,
            ),
        )
    }

    private fun freeConflictPath(path: String): String {
        val folder = path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        val name = path.substringAfterLast('/')
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val stamp = SimpleDateFormat("dd-MM HH.mm.ss", Locale.ROOT).format(Date())
        for (n in 1..50) {
            val suffix = if (n == 1) "" else " $n"
            val candidate = "$folder${name.substring(0, dot)} (conflicto $stamp$suffix, $device)${name.substring(dot)}"
            if (remote.stat(candidate) == null) return candidate
        }
        throw IOException("No se ha encontrado un nombre libre para la versión de conflicto")
    }

    private fun finish(item: WorkItem, sent: RemoteState, sha: String) {
        save(
            item.copy(
                baseHash = sent.hash,
                baseSize = sent.size,
                syncedSha = sha,
                state = SyncState.SYNCED,
                error = "",
                conflictPath = "",
                allowEmpty = false,
            ),
        )
    }

    private fun verify(path: String, sent: RemoteState) {
        if (remote.stat(path) != sent) throw IOException("Lo que hay en OneDrive no coincide con lo enviado")
    }

    private fun matches(item: WorkItem, state: RemoteState) =
        item.baseHash == state.hash && item.baseSize == state.size

    /** Copia estable del contenido, o null si el editor aún está escribiendo. */
    private fun takeSnapshot(item: WorkItem): String? {
        val content = store.content(item.id)
        if (!content.isFile) throw IOException("Falta la copia de trabajo en el móvil")
        val modified = content.lastModified()
        val size = content.length()
        val age = System.currentTimeMillis() - modified
        if (age in 0 until settleMs) return null

        val snapshot = store.snapshot(item.id)
        content.inputStream().use { input ->
            FileOutputStream(snapshot).use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
        val sha = sha256(snapshot)
        val stable = content.lastModified() == modified && content.length() == size && sha256(content) == sha
        return if (stable) sha else null
    }

    private fun save(item: WorkItem): WorkItem = store.save(item).also { onChange() }

    companion object {
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
