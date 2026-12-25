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

    /** Nombre del sitio, para los avisos. */
    val label: String get() = "OneDrive"

    /**
     * El servicio no da huellas: [stat] tiene que leer el archivo entero. Al abrir se
     * descarga directamente, y [download] garantiza que no ha cambiado mientras tanto.
     */
    val slowHash: Boolean get() = false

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
    /** Servidores de red, por su identificador. null si la cuenta es de [remote]. */
    private val others: (account: String) -> Remote? = { null },
    /**
     * Carpeta a la vista de otras apps para prestar un documento, o null. Office solo guarda en el sitio
     * si puede llegar al archivo por su ruta. La copia de trabajo sigue siendo la privada.
     */
    private val lent: (id: String) -> File? = { null },
    private val onChange: () -> Unit = {},
) {
    private val lock = Any()
    private val lentLock = Any()
    private fun remoteOf(item: WorkItem) = others(item.account) ?: remote

    /** Nombre del dispositivo apto para un archivo de OneDrive. */
    private val device = device.replace(Regex("[\"*:<>?/\\\\|\\p{Cntrl}]"), " ")
        .replace(Regex("\\s+"), " ").trim(' ', '.').take(40).trim(' ', '.').ifEmpty { "móvil" }

    /** Prepara la copia de trabajo de un archivo. Si tiene cambios sin subir, la conserva. */
    fun open(path: String, remote: Remote = this.remote): WorkItem = synchronized(lock) {
        val account = remote.account()
        if (account.isEmpty()) throw IOException("${remote.label} no está conectado")
        val known = store.find(account, path)
        if (known != null && store.content(known.id).isFile && isDirty(known)) return known

        if (remote.slowHash) return openSlow(path, remote, account, known)
        val state = remote.stat(path) ?: throw IOException("El archivo ya no está en OneDrive")
        if (state.hash.isEmpty()) throw IOException("OneDrive no da la huella de este archivo")
        if (known != null && store.content(known.id).isFile && unchanged(known, state)) return known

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
        if (Office.isModern(path)) incoming.copyTo(store.base(id), overwrite = true)
        WorkStore.replace(incoming, store.content(id))
        if (known != null) store.get(known.id)?.let { store.save(it.copy(retired = true)) }
        save(WorkItem(id, account, path, state.hash, state.size, sha))
    }

    private fun openSlow(path: String, remote: Remote, account: String, known: WorkItem?): WorkItem {
        val id = store.newId()
        val incoming = store.incoming(id)
        try {
            remote.download(path, incoming)
            val sha = sha256(incoming)
            if (known != null && known.baseHash == sha && store.content(known.id).isFile) {
                store.delete(id)
                return known
            }
            if (Office.isModern(path)) incoming.copyTo(store.base(id), overwrite = true)
            val size = incoming.length()
            WorkStore.replace(incoming, store.content(id))
            if (known != null) store.get(known.id)?.let { store.save(it.copy(retired = true)) }
            return save(WorkItem(id, account, path, sha, size, sha))
        } catch (e: IOException) {
            store.delete(id)
            throw e
        }
    }

    private fun lentFile(item: WorkItem): File? = lent(item.id)?.listFiles()
        ?.filter { it.isFile && it.name[0] !in ".~" && Paths.extension(it.name) == Paths.extension(item.name) }
        ?.maxByOrNull { it.lastModified() }

    private fun mark(file: File) = "${file.lastModified()} ${file.length()}"

    /** Presta el documento con su nombre. Si el editor lo tiene a medio guardar, devuelve el que ya hay. */
    fun lend(item: WorkItem): File? = synchronized(lentLock) {
        val folder = lent(item.id) ?: return null
        val there = lentFile(item)
        if (there != null && (!collect(item) || there.name == item.name && sha256(there) == sha256(store.content(item.id)))) return there
        folder.mkdirs()
        val temp = File(folder, ".nuevo")
        store.content(item.id).copyTo(temp, overwrite = true)
        val file = File(folder, item.name)
        if (!temp.renameTo(file)) throw IOException("No se ha podido preparar el documento")
        if (there != null && there != file) there.delete()
        store.returnedMark(item.id).writeText(mark(file))
        file
    }

    /**
     * Recoge lo que el editor haya guardado en la copia prestada. Devuelve false si hay algo
     * que todavía no se puede recoger: entonces el archivo cuenta como pendiente.
     */
    private fun collect(item: WorkItem): Boolean = synchronized(lentLock) {
        val there = lentFile(item) ?: return true
        val note = store.returnedMark(item.id)
        val seen = mark(there)
        if (note.isFile && note.readText() == seen) return true
        val age = System.currentTimeMillis() - there.lastModified()
        if (age in 0 until settleMs) return false
        val temp = store.returned(item.id)
        there.inputStream().use { input ->
            FileOutputStream(temp).use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
        // Un documento con contraseña nunca parece entero: pasado un minuto se recoge igual, para no perderlo.
        if (mark(there) != seen || !Office.isWhole(temp) && age in 0 until WAIT_WHOLE) {
            temp.delete()
            return false
        }
        if (sha256(temp) == sha256(store.content(item.id))) temp.delete() else WorkStore.replace(temp, store.content(item.id))
        note.writeText(seen)
        true
    }

    /** Retira las copias prestadas que ya están recogidas y no se tocan desde [olderThan]. */
    fun takeBack(olderThan: Long) {
        for (item in store.list()) synchronized(lentLock) {
            val there = lentFile(item)
            if (there != null && item.state == SyncState.SYNCED && maxOf(item.updated, there.lastModified()) < olderThan && collect(item)) {
                lent(item.id)?.deleteRecursively()
                store.returnedMark(item.id).delete()
            }
        }
    }

    /** ¿Hay algo que la persona podría perder si se borrase la copia? */
    fun isDirty(item: WorkItem): Boolean {
        if (!collect(item)) return true
        val file = store.content(item.id)
        return file.isFile && sha256(file) != item.syncedSha
    }

    /** Contenido ya examinado: evita leer entero cada archivo en cada revisión. */
    private val clean = HashMap<String, Triple<Long, Long, String>>()

    private fun looksDirty(item: WorkItem): Boolean {
        if (!collect(item)) return true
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
                save(item.copy(state = SyncState.PENDING, error = "", edited = true))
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
            val remote = remoteOf(item)
            val sha = takeSnapshot(item) ?: return false
            if (sha == item.syncedSha) {
                if (item.state != SyncState.SYNCED && item.state != SyncState.CONFLICT) {
                    save(item.copy(state = SyncState.SYNCED, error = "", allowEmpty = false))
                }
                return true
            }
            val account = remote.account()
            if (account.isEmpty()) throw IOException("${remote.label} no está conectado")
            if (account != item.account) throw IOException("Este archivo es de otra cuenta de ${remote.label}")
            if (snapshot.length() == 0L && item.baseSize > 0 && !item.allowEmpty) {
                throw IOException("El editor ha dejado el archivo vacío. Ábrelo para revisarlo o confirma la subida.")
            }

            item = save(item.copy(state = SyncState.UPLOADING, error = ""))
            val sent = RemoteState(remote.hash(snapshot), snapshot.length())
            val current = remote.stat(item.remotePath)
            when {
                // Subida anterior que terminó, pero no llegó a anotarse.
                current != null && arrived(item, current, sent, snapshot) -> finish(item, current, sha, snapshot)
                current != null && unchanged(item, current) -> {
                    remote.upload(snapshot, item.remotePath)
                    finish(item, verify(item, item.remotePath, sent, snapshot), sha, snapshot)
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
        lent(id)?.deleteRecursively()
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
        val remote = remoteOf(item)
        // Un intento anterior pudo subir la versión de conflicto y cortarse después.
        val previous = item.conflictPath.takeIf { it.isNotEmpty() }?.let(remote::stat)
        var result = previous
        if (previous == null || !arrived(item, previous, sent, snapshot, item.conflictPath)) {
            if (item.conflictPath.isEmpty() || previous != null) {
                item = save(item.copy(conflictPath = freeConflictPath(item.remotePath, remote)))
            }
            remote.upload(snapshot, item.conflictPath)
            result = verify(item, item.conflictPath, sent, snapshot)
        }
        val there = result!!
        keepBase(item, snapshot)
        // A partir de aquí la copia de trabajo pertenece al archivo nuevo.
        save(
            item.copy(
                remotePath = item.conflictPath,
                conflictPath = "",
                conflictOf = start.remotePath,
                retired = false,
                baseHash = there.hash,
                baseSize = there.size,
                syncedSha = sha,
                state = SyncState.CONFLICT,
                error = "",
                allowEmpty = false,
            ),
        )
    }

    private fun freeConflictPath(path: String, remote: Remote): String {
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

    /** [there] es lo que ha quedado en OneDrive, que en Office puede no ser idéntico a lo enviado. */
    private fun finish(item: WorkItem, there: RemoteState, sha: String, snapshot: File) {
        keepBase(item, snapshot)
        save(
            item.copy(
                baseHash = there.hash,
                baseSize = there.size,
                syncedSha = sha,
                state = SyncState.SYNCED,
                error = "",
                conflictPath = "",
                allowEmpty = false,
            ),
        )
    }

    private fun verify(item: WorkItem, path: String, sent: RemoteState, snapshot: File): RemoteState {
        val there = remoteOf(item).stat(path)
        if (there == null || !arrived(item, there, sent, snapshot, path)) {
            throw IOException("Lo que hay en ${remoteOf(item).label} no coincide con lo enviado")
        }
        return there
    }

    /** ¿Lo que hay en OneDrive es lo que se envió? */
    private fun arrived(
        item: WorkItem, there: RemoteState, sent: RemoteState, snapshot: File, path: String = item.remotePath,
    ) = there == sent || Office.isModern(path) && sameDocument(item, path, there, snapshot)

    /** ¿Sigue el original como estaba la última vez? */
    private fun unchanged(item: WorkItem, state: RemoteState): Boolean =
        item.baseHash == state.hash && item.baseSize == state.size ||
            Office.isModern(item.remotePath) && sameDocument(item, item.remotePath, state, store.base(item.id))

    /** Descarga el documento de OneDrive y compara lo que ha escrito la persona. */
    private fun sameDocument(item: WorkItem, path: String, there: RemoteState, local: File): Boolean {
        if (!local.isFile || there.size == 0L) return false
        val remote = remoteOf(item)
        val copy = store.incoming(item.id)
        copy.delete()
        try {
            remote.download(path, copy)
            // Tiene que ser justo la versión consultada, no otra que haya llegado entre medias.
            return remote.hash(copy) == there.hash && Office.sameContent(copy, local)
        } finally {
            copy.delete()
        }
    }

    private fun keepBase(item: WorkItem, snapshot: File) {
        if (!Office.isModern(item.remotePath)) return
        val temp = store.incoming(item.id)
        snapshot.copyTo(temp, overwrite = true)
        WorkStore.replace(temp, store.base(item.id))
    }

    /** Falla si dentro de [path] hay algo que aún no está en OneDrive. */
    fun requireClean(path: String, remote: Remote = this.remote): Unit = alter(path, null, remote) {}

    /**
     * Ejecuta [change] sobre un archivo o carpeta remotos, sin que coincida con una subida.
     * No deja hacerlo si dentro hay cambios sin subir. Si [to] no es null, las copias de
     * trabajo siguen al archivo a su nuevo sitio.
     */
    fun <T> alter(path: String, to: String? = null, remote: Remote = this.remote, change: () -> T): T = synchronized(lock) {
        val account = remote.account()
        val affected = store.list().filter { it.account == account && Paths.inside(it.remotePath, path) }
        affected.firstOrNull { isDirty(it) }?.let {
            throw IOException("«${it.name}» tiene cambios sin subir. Espera a que se suba.")
        }
        val result = change()
        if (to != null) {
            for (item in affected) {
                if (!item.retired) store.get(item.id)?.let { save(it.copy(remotePath = Paths.moved(it.remotePath, path, to))) }
            }
        }
        result
    }

    /** Copia estable del contenido, o null si el editor aún está escribiendo. */
    private fun takeSnapshot(item: WorkItem): String? {
        if (!collect(item)) return null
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
        private const val WAIT_WHOLE = 60_000L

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
