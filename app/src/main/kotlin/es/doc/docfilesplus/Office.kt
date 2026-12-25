package es.doc.docfilesplus

import java.io.File
import java.util.zip.ZipFile

/**
 * OneDrive de empresa añade datos propios a los documentos de Office al recibirlos:
 * propiedades, etiquetas y las referencias a ellas. Su huella cambia, pero no lo escrito.
 */
object Office {
    private val modern = setOf("docx", "dotx", "docm", "xlsx", "xlsm", "xltx", "pptx", "pptm", "potx", "ppsx")

    /** Formatos que el servidor puede cambiar y que no hay forma segura de comparar. */
    private val opaque = setOf("doc", "dot", "xls", "xlsb", "ppt", "pps", "html", "htm", "aspx", "one")

    fun isModern(path: String) = Paths.extension(path) in modern
    private val old = setOf("doc", "dot", "xls", "xlsb", "ppt", "pps")

    /** Lo que abren Word, Excel y PowerPoint. */
    fun isOffice(path: String) = isModern(path) || Paths.extension(path) in old
    fun isReadOnly(path: String) = Paths.extension(path) in opaque

    /** Partes del documento con lo que ha escrito la persona, con su tamaño y su suma. */
    private fun parts(file: File): Map<String, Pair<Long, Long>>? = runCatching {
        ZipFile(file).use { zip ->
            zip.entries().asSequence()
                .filter { !it.isDirectory && isContent(it.name) }
                .associate { entry ->
                    // Se lee entera: la suma que declara el ZIP podría no corresponder a los datos.
                    val crc = java.util.zip.CRC32()
                    var size = 0L
                    zip.getInputStream(entry).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            crc.update(buffer, 0, read)
                            size += read
                        }
                    }
                    entry.name to (size to crc.value)
                }
        }
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun isContent(name: String): Boolean {
        val n = name.removePrefix("/")
        return (n.startsWith("word/") || n.startsWith("xl/") || n.startsWith("ppt/")) && "/_rels/" !in "/$n"
    }

    /** ¿Tienen los dos el mismo contenido? Ante la duda, no. */
    /** ¿Está el documento entero? Mientras se guarda puede verse a medias. */
    fun isWhole(file: File) = !parts(file).isNullOrEmpty()

    fun sameContent(a: File, b: File): Boolean {
        val left = parts(a) ?: return false
        return left == parts(b)
    }
}
