package es.doc.docfilesplus

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.Properties
import java.util.UUID

class Cancelled : IOException("Cancelado")

/** Cuenta lo que se lleva hecho y permite detenerlo. */
class Watch {
    @Volatile var cancelled = false
        private set
    @Volatile var bytes = 0L
        private set

    /** Después de copiar se quitará el original: lo que no quede igual no se puede dar por copiado. */
    @Volatile var moving = false

    /** Lo que hay que hacer para cortar una operación que no pasa por aquí. */
    @Volatile var onCancel: () -> Unit = {}

    /** Lo que lleva hecho una operación que cuenta por su lado. */
    @Volatile var outside: () -> Long = { 0 }

    fun cancel() {
        cancelled = true
        onCancel()
    }

    /** Pide parar. Lo que va por la red no se corta a medias: se para al acabar el archivo en curso. */
    @Volatile var paused = false

    /** Está parado de verdad. */
    @Volatile var waiting = false
        private set

    fun check() {
        while (paused && !cancelled) {
            waiting = true
            Thread.sleep(100)
        }
        waiting = false
        if (cancelled) throw Cancelled()
    }
    fun step(count: Long) {
        check()
        bytes += count
    }
}

/** Un sitio con carpetas. Las rutas de estas funciones van sin el nombre del sitio delante. */
interface Disk {
    val id: String
    val label: String

    fun list(path: String): List<RemoteItem>
    fun makeFolder(path: String)

    /** Copia y mueve dentro del mismo sitio. El destino no debe existir. */
    fun duplicate(path: String, isDir: Boolean, to: String, watch: Watch)
    fun move(path: String, isDir: Boolean, to: String)

    /** Envía a la papelera del sitio. */
    fun remove(path: String, isDir: Boolean)

    /** Trae un archivo o lo lleva, y comprueba que ha llegado bien. El destino no debe existir. */
    fun fetch(path: String, to: File, watch: Watch)
    fun store(from: File, to: String, watch: Watch)

    /** El archivo en sí, si está en el dispositivo. */
    fun file(path: String): File? = null

    /** Nombres en minúsculas. Falla si no se puede leer: nunca se supone que está vacía. */
    fun names(folder: String): Set<String> = list(folder).map { it.name.lowercase() }.toSet()
}

/** Apunta lo que está a medio escribir. Si Android cierra la app entonces, se quita al volver a abrirla. */
object Parts {
    @Volatile private var folder: File? = null

    fun open(notes: File) {
        val old = notes.listFiles().orEmpty()
        folder = notes.apply { mkdirs() }
        if (old.isEmpty()) return
        kotlin.concurrent.thread(name = "restos") {
            for (note in old) runCatching {
                val part = File(note.readText())
                // Solo se borra lo que lleva el nombre provisional: nunca un archivo de la persona.
                if (part.name.startsWith(LocalDisk.PART)) part.deleteRecursively()
                if (!part.exists()) note.delete()
            }
        }
    }

    fun make(parent: File?): File {
        val part = File(parent, LocalDisk.PART + UUID.randomUUID())
        folder?.let { runCatching { File(it, part.name).writeText(part.path) } }
        return part
    }

    fun drop(part: File) {
        part.deleteRecursively()
        folder?.let { File(it, part.name).delete() }
    }
}

/** Almacenamiento del dispositivo o una tarjeta. */
class LocalDisk(override val id: String, override val label: String, val root: File) : Disk {
    val trash = LocalTrash(root)

    override fun file(path: String): File {
        val file = if (path.isEmpty()) root else File(root, path)
        if (path.split('/').any { it == ".." }) throw IOException("Ruta no válida")
        return file
    }

    override fun list(path: String): List<RemoteItem> {
        val folder = file(path)
        val files = folder.listFiles()
            ?: throw IOException(if (folder.isDirectory) "Android no deja leer esta carpeta" else "La carpeta ya no existe")
        return files.filter { !(path.isEmpty() && it.name == LocalTrash.FOLDER) && !it.name.startsWith(PART) }.map {
            val isDir = it.isDirectory
            RemoteItem(
                it.name, "$id:" + Paths.join(path, it.name), isDir,
                if (isDir) -1 else it.length(), Instant.ofEpochMilli(it.lastModified()).toString(),
            )
        }
    }

    override fun makeFolder(path: String) {
        val folder = file(path)
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("No se ha podido crear la carpeta «${folder.name}»")
    }

    override fun duplicate(path: String, isDir: Boolean, to: String, watch: Watch) = copyTree(file(path), file(to), watch)

    override fun move(path: String, isDir: Boolean, to: String) {
        val from = file(path)
        val target = file(to)
        if (target.exists() && !path.equals(to, true)) throw IOException("Ya existe «${target.name}»")
        if (path.equals(to, true) && path != to) {
            // Android no distingue mayúsculas: se pasa por otro nombre.
            val step = File(from.parentFile, "$PART${UUID.randomUUID()}")
            rename(from, step)
            rename(step, target)
        } else {
            rename(from, target)
        }
    }

    private fun rename(from: File, to: File) {
        to.parentFile?.mkdirs()
        if (!from.renameTo(to)) throw IOException("Android no ha dejado mover «${from.name}»")
    }

    override fun remove(path: String, isDir: Boolean) = trash.put(file(path), path)
    override fun fetch(path: String, to: File, watch: Watch) = copyFile(file(path), to, watch)
    override fun store(from: File, to: String, watch: Watch) = copyFile(from, file(to), watch)

    companion object {
        /** Copias a medio hacer. No se enseñan. */
        const val PART = ".docfiles-parte-"

        /** Escribe con otro nombre y solo lo cambia cuando está entero en el disco. */
        fun copyFile(from: File, to: File, watch: Watch) {
            if (to.exists()) throw IOException("Ya existe «${to.name}»")
            to.parentFile?.mkdirs()
            val part = Parts.make(to.parentFile)
            try {
                val size = from.length()
                var written = 0L
                from.inputStream().use { input ->
                    FileOutputStream(part).use { out ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            watch.step(read.toLong())
                            out.write(buffer, 0, read)
                            written += read
                        }
                        out.fd.sync()
                    }
                }
                if (written != size || part.length() != size || from.length() != size) {
                    throw IOException("«${from.name}» ha cambiado mientras se copiaba")
                }
                part.setLastModified(from.lastModified())
                if (!part.renameTo(to)) throw IOException("No se ha podido crear «${to.name}»")
            } finally {
                Parts.drop(part)
            }
        }

        /** Copia una carpeta entera. Si algo falla, quita lo que había creado. */
        fun copyTree(from: File, to: File, watch: Watch) {
            if (!from.isDirectory) return copyFile(from, to, watch)
            if (to.exists()) throw IOException("Ya existe «${to.name}»")
            try {
                copyInside(from, to, watch)
            } catch (e: Throwable) {
                to.deleteRecursively()
                throw e
            }
        }

        private fun copyInside(from: File, to: File, watch: Watch) {
            watch.check()
            if (!to.mkdirs()) throw IOException("No se ha podido crear la carpeta «${to.name}»")
            val files = from.listFiles() ?: throw IOException("Android no deja leer «${from.name}»")
            for (f in files) {
                if (Files.isSymbolicLink(f.toPath())) continue
                if (f.isDirectory) copyInside(f, File(to, f.name), watch) else copyFile(f, File(to, f.name), watch)
            }
        }
    }
}

/** Papelera de un almacenamiento. Está en el mismo disco, así que enviar algo a ella es inmediato. */
class LocalTrash(private val root: File) {
    class Entry(val id: String, val name: String, val origin: String, val deleted: Long, val isDir: Boolean, val size: Long)

    private val folder = File(root, FOLDER)

    fun put(file: File, path: String) {
        if (!file.exists()) throw IOException("«${file.name}» ya no existe")
        val place = File(folder, UUID.randomUUID().toString())
        if (!place.mkdirs()) throw IOException("No se ha podido usar la papelera")
        // Así la galería no enseña las fotos borradas.
        File(folder, ".nomedia").createNewFile()
        val p = Properties()
        p["origen"] = path
        p["fecha"] = System.currentTimeMillis().toString()
        FileOutputStream(File(place, INFO)).use {
            p.store(it, null)
            it.fd.sync()
        }
        if (!file.renameTo(File(place, CONTENT))) {
            place.deleteRecursively()
            throw IOException("Android no ha dejado borrar «${file.name}»")
        }
    }

    fun list(): List<Entry> = folder.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { place ->
        val content = File(place, CONTENT)
        val info = File(place, INFO)
        if (!content.exists() || !info.isFile) return@mapNotNull null
        val p = Properties().apply { info.inputStream().use(::load) }
        val origin = p.getProperty("origen") ?: return@mapNotNull null
        Entry(place.name, Paths.name(origin), origin, p.getProperty("fecha")?.toLongOrNull() ?: 0, content.isDirectory, size(content))
    }.sortedByDescending { it.deleted }

    private fun size(file: File): Long = if (file.isDirectory) file.walk().filter { it.isFile }.sumOf { it.length() } else file.length()

    /** Devuelve a su sitio. Si está ocupado, le busca otro nombre. Devuelve la ruta final. */
    fun restore(entry: Entry): String {
        val parent = File(root, Paths.parent(entry.origin))
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("No se ha podido crear su carpeta")
        val name = Paths.free(entry.name, entry.isDir) { File(parent, it).exists() }
        val place = File(folder, entry.id)
        if (!File(place, CONTENT).renameTo(File(parent, name))) throw IOException("Android no ha dejado recuperarlo")
        place.deleteRecursively()
        return Paths.join(Paths.parent(entry.origin), name)
    }

    /** Lo último que se borró desde [path]. */
    fun latest(path: String): Entry? = list().firstOrNull { it.origin == path }
    fun erase(entry: Entry) { File(folder, entry.id).deleteRecursively() }

    fun cleanUp(olderThan: Long) = list().filter { it.deleted < olderThan }.forEach(::erase)

    companion object {
        const val FOLDER = ".DOCFiles-papelera"
        private const val CONTENT = "contenido"
        private const val INFO = "datos.properties"
    }
}

/** Copias entre sitios distintos. */
object Transfer {
    /** Carpeta de paso para copiar entre dos sitios que no están en el dispositivo. */
    @Volatile var temp: File? = null

    /** Copia un archivo o una carpeta. Si algo falla, quita lo que había creado en el destino. */
    fun copy(
        from: Disk, path: String, isDir: Boolean, to: Disk, target: String, watch: Watch,
        /** Recibe cada archivo de origen que ya está copiado y comprobado. */
        copied: (String) -> Unit = {},
    ) {
        if (from === to) return from.duplicate(path, isDir, target, watch)
        var created = false
        try {
            walk(from, path, isDir, to, target, watch, copied) { created = true }
        } catch (e: Throwable) {
            if (created) runCatching { to.remove(target, isDir) }
            throw e
        }
    }

    private fun walk(
        from: Disk, path: String, isDir: Boolean, to: Disk, target: String, watch: Watch, copied: (String) -> Unit, created: () -> Unit,
    ) {
        watch.check()
        if (isDir) {
            to.makeFolder(target)
            created()
            for (item in from.list(path)) {
                walk(from, Paths.raw(item.path), item.isDir, to, Paths.join(target, item.name), watch, copied) {}
            }
            return
        }
        val source = from.file(path)
        val destination = to.file(target)
        when {
            source != null -> to.store(source, target, watch)
            destination != null -> from.fetch(path, destination, watch)
            else -> {
                val step = File(temp ?: throw IOException("Falta la carpeta de paso"), "temporal-${UUID.randomUUID()}")
                try {
                    from.fetch(path, step, watch)
                    to.store(step, target, watch)
                } finally {
                    step.delete()
                }
            }
        }
        copied(path)
        created()
    }

    /** Lleva una carpeta o un archivo del dispositivo, que puede ser temporal, a cualquier sitio. */
    fun store(file: File, to: Disk, target: String, watch: Watch) =
        copy(LocalDisk("temporal", "", file.parentFile!!), file.name, file.isDirectory, to, target, watch)
}
