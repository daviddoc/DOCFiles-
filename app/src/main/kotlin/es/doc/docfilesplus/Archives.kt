package es.doc.docfilesplus

import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.tukaani.xz.LZMA2Options
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

class BadPassword : IOException("La contraseña no es correcta")

/** Comprimir y extraer ZIP y 7Z. Los RAR los extrae el motor. */
object Archives {
    enum class Kind(val extension: String) { ZIP("zip"), SEVEN("7z") }

    fun canExtract(name: String) = Paths.extension(name) in setOf("zip", "7z", "rar")

    class Entry(val name: String, val isDir: Boolean, val size: Long, val modified: Long)

    fun isRar(file: File) = Paths.extension(file.name) == "rar"
    fun is7z(file: File) = !isRar(file) && (Paths.extension(file.name) == "7z" || startsAs7z(file))

    /** Lo que hay en un ZIP o un 7Z, sin extraerlo. Lanza [BadPassword] si falta la contraseña o es otra. */
    fun list(archive: File, password: String?): List<Entry> {
        if (is7z(archive)) return try {
            val builder = SevenZFile.builder().setMaxMemoryLimitKb(192 * 1024).also { it.setFile(archive) }
            if (password != null) builder.setPassword(password)
            builder.get().use { seven ->
                val entries = seven.entries.filter { !it.isAntiItem && !it.name.isNullOrEmpty() }
                // Leer un poco del primero es la forma de saber si la contraseña vale.
                generateSequence { seven.nextEntry }.firstOrNull { !it.isDirectory && it.hasStream() }?.let { seven.read(ByteArray(16)) }
                entries.map { Entry(it.name, it.isDirectory, it.size, if (it.hasLastModifiedDate) it.lastModifiedTime.toMillis() else 0) }
            }
        } catch (e: PasswordRequiredException) {
            throw BadPassword()
        } catch (e: Exception) {
            if (password != null) throw BadPassword()
            throw IOException("El archivo está dañado o no se admite", e)
        }
        return open(archive, password) { zip ->
            val headers = zip.fileHeaders
            headers.firstOrNull { it.isEncrypted && !it.isDirectory }?.let { locked ->
                if (password == null) throw BadPassword()
                zip.getInputStream(locked).use { it.read() }
            }
            headers.filter { !isLink(it.externalFileAttributes) }.map { Entry(it.fileName, it.isDirectory, it.uncompressedSize, it.lastModifiedTimeEpoch) }
        }
    }

    /** Saca de un ZIP solo un archivo. */
    fun extractOne(archive: File, name: String, target: File, password: String?, watch: Watch) = open(archive, password) { zip ->
        val header = zip.getFileHeader(name) ?: throw IOException("«$name» no está en el comprimido")
        if (header.isEncrypted && password == null) throw BadPassword()
        zip.getInputStream(header).use { write(it, target, watch) }
        if (target.length() != header.uncompressedSize) throw IOException("«$name» no ha salido entero")
    }

    private fun <T> open(archive: File, password: String?, block: (net.lingala.zip4j.ZipFile) -> T): T =
        (if (password == null) net.lingala.zip4j.ZipFile(archive) else net.lingala.zip4j.ZipFile(archive, password.toCharArray())).use {
            try {
                block(it)
            } catch (e: ZipException) {
                if (e.type == ZipException.Type.WRONG_PASSWORD) throw BadPassword()
                throw IOException("El archivo está dañado o no se admite", e)
            }
        }

    /** Crea [target], que no debe existir. Si falla, no deja nada. */
    fun create(kind: Kind, sources: List<File>, target: File, password: String?, watch: Watch) {
        val files = sources.flatMap { source ->
            val base = source.parentFile!!
            source.walkTopDown()
                .onEnter { !Files.isSymbolicLink(it.toPath()) }
                .onFail { file, _ -> throw IOException("Android no deja leer «${file.name}»") }
                .filter { !Files.isSymbolicLink(it.toPath()) }
                .map { it to it.relativeTo(base).invariantSeparatorsPath }.toList()
        }
        var complete = false
        try {
            if (kind == Kind.ZIP) zip(files, target, password, watch) else seven(files, target, password, watch)
            complete = true
        } finally {
            if (!complete) target.delete()
        }
    }

    private fun zip(files: List<Pair<File, String>>, target: File, password: String?, watch: Watch) {
        FileOutputStream(target).use { file ->
            val out = if (password == null) ZipOutputStream(file) else ZipOutputStream(file, password.toCharArray())
            out.use {
                for ((source, name) in files) {
                    watch.check()
                    val p = ZipParameters().apply {
                        fileNameInZip = if (source.isDirectory) "$name/" else name
                        lastModifiedFileTime = source.lastModified()
                        if (source.isDirectory) {
                            compressionMethod = CompressionMethod.STORE
                        } else if (password != null) {
                            isEncryptFiles = true
                            encryptionMethod = EncryptionMethod.AES
                            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                        }
                    }
                    it.putNextEntry(p)
                    if (!source.isDirectory) source.inputStream().use { input -> pump(input, watch) { b, n -> it.write(b, 0, n) } }
                    it.closeEntry()
                }
            }
        }
    }

    private fun seven(files: List<Pair<File, String>>, target: File, password: String?, watch: Watch) {
        val out = if (password == null) SevenZOutputFile(target) else SevenZOutputFile(target, password.toCharArray())
        out.use {
            // Nivel moderado: el más alto pide más memoria de la que da un móvil.
            it.setContentMethods(listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, LZMA2Options(4))))
            for ((source, name) in files) {
                watch.check()
                it.putArchiveEntry(it.createArchiveEntry(source, name))
                if (!source.isDirectory) source.inputStream().use { input -> pump(input, watch) { b, n -> it.write(b, 0, n) } }
                it.closeArchiveEntry()
            }
        }
    }

    /** Extrae en [into], que debe estar vacía. Lanza [BadPassword] si falta la contraseña o es otra. */
    fun extract(archive: File, into: File, password: String?, watch: Watch) {
        into.mkdirs()
        if (Paths.extension(archive.name) == "7z" || startsAs7z(archive)) unseven(archive, into, password, watch)
        else unzip(archive, into, password, watch)
    }

    /** Lo que ocupará al extraerlo, o 0 si no se sabe. Solo sirve para el porcentaje. */
    fun size(archive: File, password: String?): Long = runCatching {
        if (Paths.extension(archive.name) == "7z" || startsAs7z(archive)) {
            val builder = SevenZFile.builder().setMaxMemoryLimitKb(192 * 1024).also { it.setFile(archive) }
            if (password != null) builder.setPassword(password)
            builder.get().use { seven -> seven.entries.sumOf { it.size } }
        } else {
            net.lingala.zip4j.ZipFile(archive).use { zip -> zip.fileHeaders.sumOf { it.uncompressedSize } }
        }
    }.getOrDefault(0)

    private fun startsAs7z(file: File) = file.inputStream().use { it.read() == '7'.code && it.read() == 'z'.code }

    private fun unzip(archive: File, into: File, password: String?, watch: Watch) {
        val zip = if (password == null) net.lingala.zip4j.ZipFile(archive) else net.lingala.zip4j.ZipFile(archive, password.toCharArray())
        zip.use {
            try {
                for (header in it.fileHeaders) {
                    watch.check()
                    val target = inside(into, header.fileName)
                    if (header.isDirectory) {
                        target.mkdirs()
                        continue
                    }
                    if (header.isEncrypted && password == null) throw BadPassword()
                    // Un enlace podría llevar fuera de la carpeta: no se crea.
                    if (isLink(header.externalFileAttributes)) continue
                    it.getInputStream(header).use { input -> write(input, target, watch) }
                    target.setLastModified(header.lastModifiedTimeEpoch)
                }
            } catch (e: ZipException) {
                if (e.type == ZipException.Type.WRONG_PASSWORD) throw BadPassword()
                throw IOException("El archivo está dañado o no se admite", e)
            }
        }
    }

    private fun isLink(attributes: ByteArray?) =
        attributes != null && attributes.size == 4 && (attributes[3].toInt() and 0xF0) == 0xA0

    private fun unseven(archive: File, into: File, password: String?, watch: Watch) {
        try {
            val builder = SevenZFile.builder().setMaxMemoryLimitKb(192 * 1024).also { it.setFile(archive) }
            if (password != null) builder.setPassword(password)
            builder.get().use { seven ->
                while (true) {
                    watch.check()
                    val entry = seven.nextEntry ?: break
                    val target = inside(into, entry.name ?: continue)
                    if (entry.isDirectory) {
                        target.mkdirs()
                        continue
                    }
                    if (entry.isAntiItem || entry.hasWindowsAttributes && isUnixLink(entry.windowsAttributes)) continue
                    write(object : InputStream() {
                        override fun read() = seven.read()
                        override fun read(b: ByteArray, off: Int, len: Int) = seven.read(b, off, len)
                    }, target, watch)
                    if (entry.hasLastModifiedDate) target.setLastModified(entry.lastModifiedTime.toMillis())
                }
            }
        } catch (e: PasswordRequiredException) {
            throw BadPassword()
        } catch (e: Cancelled) {
            throw e
        } catch (e: Exception) {
            if (password != null) throw BadPassword()
            if (e is SpaceException) throw e
            throw IOException("El archivo está dañado o no se admite", e)
        }
    }

    private fun isUnixLink(attributes: Int) = attributes and 0x8000 != 0 && attributes ushr 28 == 0xA

    class SpaceException : IOException("No queda espacio en el dispositivo")

    private fun write(input: InputStream, target: File, watch: Watch) {
        target.parentFile?.mkdirs()
        if (target.exists()) throw IOException("El archivo contiene dos veces «${target.name}»")
        var next = 0L
        FileOutputStream(target).use { out ->
            pump(input, watch) { b, n ->
                // Un archivo pequeño puede ocupar muchísimo al extraerlo: se deja siempre un margen libre.
                next -= n
                if (next < 0) {
                    if (target.usableSpace < MARGIN) throw SpaceException()
                    next = CHECK_EVERY
                }
                out.write(b, 0, n)
            }
        }
    }

    private fun pump(input: InputStream, watch: Watch, out: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return
            watch.step(read.toLong())
            out(buffer, read)
        }
    }

    /** Sitio de un elemento dentro de [into]. Nunca fuera de ella. */
    fun inside(into: File, name: String) = File(into, safeName(name))

    fun safeName(name: String): String {
        val parts = name.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || name.startsWith("/") || parts.any { it == ".." }) {
            throw IOException("El archivo contiene un nombre peligroso: $name")
        }
        return parts.joinToString("/") { part -> part.map { if (it in ":*?\"<>|" || it < ' ') '_' else it }.joinToString("") }
    }

    private const val MARGIN = 100_000_000L
    private const val CHECK_EVERY = 16_000_000L
}
