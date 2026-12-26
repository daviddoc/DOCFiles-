package es.doc.docfilesplus

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

/**
 * Word, Excel y PowerPoint a HTML sencillo, para verlos sin otra app: el texto con su formato básico,
 * las tablas y las imágenes. No pretende calcar la página.
 */
class OfficeView private constructor(private val zip: ZipFile) {
    private val out = StringBuilder()
    private var pictures = 0L
    private var full = false

    companion object {
        private const val MAX_TEXT = 3_000_000
        private const val MAX_PICTURES = 12_000_000L
        private const val MAX_ROWS = 1000
        private const val MAX_COLUMNS = 60
        private const val CUT = "<p class=\"note\">El documento sigue, pero es demasiado largo para la vista previa. Ábrelo para verlo entero.</p>"

        fun html(file: File): String = try {
            ZipFile(file).use { zip ->
                OfficeView(zip).run {
                    when (Paths.extension(file.name).take(2)) {
                        "do" -> word()
                        "xl" -> excel()
                        else -> slides()
                    }
                    if (full) out.append(CUT)
                    out.toString()
                }
            }
        } catch (e: org.xml.sax.SAXException) {
            throw IOException("El documento está dañado", e)
        } catch (e: java.util.zip.ZipException) {
            throw IOException("El documento está dañado o tiene contraseña", e)
        }

        private val calendar = DateTimeFormatter.ofPattern("dd/MM/yyyy")
        private val moment = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
        private val clock = DateTimeFormatter.ofPattern("HH:mm")

        /** Excel guarda las fechas como días desde 1900. [format] es su formato, si no es de los de fábrica. */
        fun number(text: String, id: Int, format: String?): String {
            val value = text.toDoubleOrNull() ?: return text
            val plain = format.orEmpty().replace(Regex("\"[^\"]*\"|\\[[^\\]]*\\]|\\\\."), "").lowercase()
            val day = id in 14..17 || id == 22 || 'y' in plain || 'd' in plain
            val time = id in 18..22 || id in 45..47 || 'h' in plain || "ss" in plain
            if ((day || time) && value >= 0 && value < 2_958_466) {
                val at = LocalDateTime.of(1899, 12, 30, 0, 0).plusSeconds(Math.round(value * 86400))
                return (if (day && time) moment else if (day) calendar else clock).format(at)
            }
            val percent = id == 9 || id == 10 || '%' in plain
            val exact = (if (percent) BigDecimal(value).multiply(BigDecimal(100)) else BigDecimal(value))
            // Si el formato fija los decimales, se respetan; si no, los que tenga.
            val places = Regex("[0#]\\.(0+)").find(plain)?.groupValues?.get(1)?.length
                ?: when (id) { 2, 4, 10 -> 2; 1, 3, 9 -> 0; else -> null }
            val shown = if (places != null) exact.setScale(places, RoundingMode.HALF_UP)
            else exact.setScale(10, RoundingMode.HALF_UP).stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }
            return shown.toPlainString().replace('.', ',') + (if (percent) " %" else "") + if ('€' in format.orEmpty()) " €" else ""
        }
    }

    // ---------- piezas ----------

    private open inner class Reader : DefaultHandler() {
        private var hidden = 0
        open fun open(name: String, a: Attributes) = Unit
        open fun close(name: String) = Unit
        open fun text(text: String) = Unit

        override fun startElement(uri: String?, local: String?, name: String, a: Attributes) {
            // La misma imagen o cuadro de texto viene dos veces: la segunda es para programas antiguos.
            if (name == "mc:Fallback") hidden++
            if (hidden == 0) open(name, a)
        }
        override fun endElement(uri: String?, local: String?, name: String) {
            if (hidden == 0) close(name)
            if (name == "mc:Fallback") hidden--
        }
        override fun characters(ch: CharArray, start: Int, length: Int) { if (hidden == 0) text(String(ch, start, length)) }

        /** Un documento preparado a propósito podría pedir otros archivos: no se le da ninguno. */
        override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(StringReader(""))
    }

    private class Enough : RuntimeException()

    private fun read(path: String, reader: Reader) {
        val entry = zip.getEntry(path) ?: return
        try {
            zip.getInputStream(entry).use { SAXParserFactory.newInstance().newSAXParser().parse(it, reader) }
        } catch (e: Enough) {
            full = true
        }
    }

    private fun limit() { if (out.length > MAX_TEXT) throw Enough() }

    /** Los enlaces de una parte del documento con las demás. */
    private fun links(path: String): Map<String, String> {
        val found = HashMap<String, String>()
        val folder = path.substringBeforeLast('/', "")
        read("$folder/_rels/${path.substringAfterLast('/')}.rels", object : Reader() {
            override fun open(name: String, a: Attributes) {
                val target = a.getValue("Target") ?: return
                if (!name.endsWith("Relationship") || a.getValue("TargetMode") == "External") return
                val parts = ArrayList<String>()
                for (part in (if (target.startsWith("/")) target else "$folder/$target").split('/')) {
                    if (part == "..") parts.removeLastOrNull() else if (part.isNotEmpty() && part != ".") parts += part
                }
                found[a.getValue("Id") ?: return] = parts.joinToString("/")
            }
        })
        return found
    }

    private fun picture(path: String?) {
        val type = when (Paths.extension(path ?: return)) {
            "png" -> "png"
            "jpg", "jpeg" -> "jpeg"
            "gif" -> "gif"
            "webp" -> "webp"
            else -> return
        }
        val entry = zip.getEntry(path) ?: return
        val bytes = zip.getInputStream(entry).use { it.upTo(MAX_PICTURES - pictures) } ?: run {
            out.append("<p class=\"note\">[Imagen]</p>")
            return
        }
        pictures += bytes.size
        out.append("<img src=\"data:image/$type;base64,").append(Base64.getEncoder().encodeToString(bytes)).append("\">")
    }

    private fun InputStream.upTo(most: Long): ByteArray? {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val read = read(buffer)
            if (read < 0) return bytes.toByteArray()
            if (bytes.size() + read > most) return null
            bytes.write(buffer, 0, read)
        }
    }

    // ---------- Word ----------

    private fun word() {
        val levels = HashMap<String, Int>()
        // Un estilo como «Lista con viñetas» lleva la lista dentro.
        val listed = HashMap<String, Pair<String, Int>>()
        read("word/styles.xml", object : Reader() {
            private var id = ""
            private var level = 0
            override fun open(name: String, a: Attributes) {
                when (name) {
                    "w:style" -> { id = a.getValue("w:styleId").orEmpty(); level = 0 }
                    "w:ilvl" -> level = a.getValue("w:val")?.toIntOrNull() ?: 0
                    "w:numId" -> listed[id] = a.getValue("w:val").orEmpty() to level
                    "w:name" -> {
                        val style = a.getValue("w:val").orEmpty().lowercase()
                        if (style == "title") levels[id] = 1
                        Regex("heading (\\d)").matchEntire(style)?.let { levels[id] = it.groupValues[1].toInt() }
                    }
                    "w:basedOn" -> levels[a.getValue("w:val").orEmpty()]?.let { levels.putIfAbsent(id, it) }
                }
            }
        })
        // Cada lista remite a otra definición, que dice si lleva viñetas o números.
        val bullets = HashMap<String, MutableMap<Int, String>>()
        val lists = HashMap<String, String>()
        read("word/numbering.xml", object : Reader() {
            private var kind = ""
            private var number = ""
            private var level = 0
            override fun open(name: String, a: Attributes) {
                when (name) {
                    "w:abstractNum" -> kind = a.getValue("w:abstractNumId").orEmpty()
                    "w:lvl" -> level = a.getValue("w:ilvl")?.toIntOrNull() ?: 0
                    "w:numFmt" -> bullets.getOrPut(kind) { HashMap() }[level] = a.getValue("w:val").orEmpty()
                    "w:num" -> number = a.getValue("w:numId").orEmpty()
                    "w:abstractNumId" -> lists[number] = a.getValue("w:val").orEmpty()
                }
            }
        })
        val links = links("word/document.xml")
        read("word/document.xml", object : Reader() {
            private val counts = HashMap<String, Int>()
            private var level = 0
            private var list: String? = null
            private var depth = 0
            private var side = ""
            private var opened = false
            private var inText = false
            private var inRun = false
            private val style = LinkedHashSet<String>()

            /** La etiqueta del párrafo se escribe al llegar su contenido, cuando ya se sabe cómo es. */
            private fun start() {
                if (opened) return
                opened = true
                val tag = if (level in 1..6) "h$level" else "p"
                val shift = if (list != null) ";margin-left:${(depth + 1) * 1.4}em;text-indent:-1.2em" else ""
                out.append("<$tag style=\"text-align:${side.ifEmpty { "left" }}$shift\">")
                list?.let { id ->
                    val format = bullets[lists[id]]?.get(depth) ?: "bullet"
                    if (format == "bullet") out.append("•&nbsp; ") else if (format != "none") {
                        val now = (counts["$id/$depth"] ?: 0) + 1
                        counts["$id/$depth"] = now
                        counts.keys.removeAll { it.startsWith("$id/") && it.substringAfter('/').toInt() > depth }
                        val mark = when (format) {
                            "lowerLetter" -> "${'a' + (now - 1) % 26}"
                            "upperLetter" -> "${'A' + (now - 1) % 26}"
                            else -> "$now"
                        }
                        out.append(mark).append(if (format.endsWith("Letter")) ")&nbsp; " else ".&nbsp; ")
                    }
                }
            }

            private fun on(a: Attributes) = a.getValue("w:val").let { it == null || it != "0" && it != "false" && it != "none" }

            override fun open(name: String, a: Attributes) {
                when (name) {
                    "w:p" -> { limit(); level = 0; list = null; depth = 0; side = ""; opened = false }
                    "w:pStyle" -> {
                        level = levels[a.getValue("w:val")] ?: 0
                        listed[a.getValue("w:val")]?.let { (id, at) -> list = id; depth = at }
                    }
                    "w:ilvl" -> depth = a.getValue("w:val")?.toIntOrNull() ?: 0
                    "w:numId" -> list = a.getValue("w:val")?.takeIf { it != "0" }
                    "w:jc" -> if (!inRun) side = when (a.getValue("w:val")) { "center" -> "center"; "right", "end" -> "right"; "both" -> "justify"; else -> "" }
                    "w:r" -> { inRun = true; style.clear() }
                    "w:b" -> if (inRun && on(a)) style += "b"
                    "w:i" -> if (inRun && on(a)) style += "i"
                    "w:u" -> if (inRun && on(a)) style += "u"
                    "w:strike" -> if (inRun && on(a)) style += "s"
                    "w:highlight" -> if (inRun && on(a)) style += "mark"
                    "w:t" -> { start(); inText = true; style.forEach { out.append("<$it>") } }
                    "w:tab" -> if (inRun) { start(); out.append("&emsp;") }
                    "w:br", "w:cr" -> if (inRun) { start(); out.append("<br>") }
                    "a:blip" -> { start(); picture(links[a.getValue("r:embed")]) }
                    "w:tbl" -> out.append("<div class=\"wide\"><table>")
                    "w:tr" -> out.append("<tr>")
                    "w:tc" -> out.append("<td>")
                    "w:gridSpan" -> if (out.endsWith("<td>")) {
                        out.setLength(out.length - 1)
                        out.append(" colspan=\"${a.getValue("w:val")?.toIntOrNull()?.coerceIn(1, 100) ?: 1}\">")
                    }
                }
            }

            override fun close(name: String) {
                when (name) {
                    "w:p" -> { start(); out.append(if (level in 1..6) "</h$level>" else "</p>"); opened = false }
                    "w:r" -> inRun = false
                    "w:t" -> { style.toList().asReversed().forEach { out.append("</$it>") }; inText = false }
                    "w:tbl" -> out.append("</table></div>")
                    "w:tr" -> out.append("</tr>")
                    "w:tc" -> out.append("</td>")
                }
            }

            override fun text(text: String) { if (inText) out.append(Markdown.escape(text)) }
        })
    }

    // ---------- Excel ----------

    private fun excel() {
        val strings = ArrayList<String>()
        read("xl/sharedStrings.xml", object : Reader() {
            private val now = StringBuilder()
            private var inText = false
            private var phonetic = false
            override fun open(name: String, a: Attributes) {
                when (name) { "si" -> now.clear(); "t" -> inText = !phonetic; "rPh" -> phonetic = true }
            }
            override fun close(name: String) {
                when (name) { "si" -> strings += now.toString(); "t" -> inText = false; "rPh" -> phonetic = false }
            }
            override fun text(text: String) { if (inText) now.append(text) }
        })
        val formats = HashMap<Int, String>()
        val styles = ArrayList<Int>()
        read("xl/styles.xml", object : Reader() {
            private var inCells = false
            override fun open(name: String, a: Attributes) {
                when (name) {
                    "numFmt" -> formats[a.getValue("numFmtId")?.toIntOrNull() ?: return] = a.getValue("formatCode").orEmpty()
                    "cellXfs" -> inCells = true
                    "xf" -> if (inCells) styles += a.getValue("numFmtId")?.toIntOrNull() ?: 0
                }
            }
            override fun close(name: String) { if (name == "cellXfs") inCells = false }
        })
        val sheets = ArrayList<Pair<String, String>>()
        val links = links("xl/workbook.xml")
        read("xl/workbook.xml", object : Reader() {
            override fun open(name: String, a: Attributes) {
                if (name == "sheet" && a.getValue("state").let { it == null || it == "visible" }) {
                    sheets += a.getValue("name").orEmpty() to (links[a.getValue("r:id")] ?: return)
                }
            }
        })
        for ((title, path) in sheets) {
            out.append("<h2>").append(Markdown.escape(title)).append("</h2>")
            val before = out.length
            out.append("<div class=\"wide\"><table class=\"sheet\">")
            var rows = 0
            read(path, object : Reader() {
                private var column = 0
                private var kind = ""
                private var format = 0
                private var inValue = false
                private val value = StringBuilder()
                private var line = 0

                override fun open(name: String, a: Attributes) {
                    when (name) {
                        "row" -> {
                            if (++rows > MAX_ROWS) throw Enough()
                            limit()
                            val at = a.getValue("r")?.toIntOrNull() ?: (line + 1)
                            // Unas pocas filas vacías se dejan ver; un hueco enorme, no.
                            if (line > 0) repeat((at - line - 1).coerceIn(0, 3)) { out.append("<tr><td>&nbsp;</td></tr>") }
                            line = at
                            column = 0
                            out.append("<tr>")
                        }
                        "c" -> {
                            val at = a.getValue("r").orEmpty().takeWhile { it in 'A'..'Z' }.fold(0) { n, c -> n * 26 + (c - 'A' + 1) }
                            if (at > column) {
                                if (column < MAX_COLUMNS) repeat(minOf(at - 1, MAX_COLUMNS) - column) { out.append("<td></td>") }
                                column = at
                            } else {
                                column++
                            }
                            kind = a.getValue("t").orEmpty()
                            format = styles.getOrElse(a.getValue("s")?.toIntOrNull() ?: 0) { 0 }
                            value.clear()
                        }
                        "v", "t" -> inValue = true
                    }
                }

                override fun close(name: String) {
                    when (name) {
                        "v", "t" -> inValue = false
                        "c" -> if (column <= MAX_COLUMNS) {
                            val raw = value.toString()
                            val shown = when (kind) {
                                "s" -> raw.toIntOrNull()?.let(strings::getOrNull).orEmpty()
                                "b" -> if (raw == "1") "VERDADERO" else "FALSO"
                                "str", "inlineStr", "e" -> raw
                                else -> number(raw, format, formats[format])
                            }
                            val right = kind.isEmpty() || kind == "n"
                            out.append(if (right) "<td class=\"n\">" else "<td>").append(Markdown.escape(shown).replace("\n", "<br>")).append("</td>")
                        }
                        "row" -> out.append("</tr>")
                    }
                }

                override fun text(text: String) { if (inValue) value.append(text) }
            })
            out.append("</table></div>")
            if (rows == 0) {
                out.setLength(before)
                out.append("<p class=\"note\">Hoja vacía</p>")
            }
        }
    }

    // ---------- PowerPoint ----------

    private fun slides() {
        val links = links("ppt/presentation.xml")
        val order = ArrayList<String>()
        read("ppt/presentation.xml", object : Reader() {
            override fun open(name: String, a: Attributes) { if (name == "p:sldId") links[a.getValue("r:id")]?.let(order::add) }
        })
        order.forEachIndexed { n, path ->
            val near = links(path)
            out.append("<section><div class=\"number\">${n + 1}</div>")
            read(path, object : Reader() {
                private var title = false
                private var inText = false
                private var empty = true
                private val style = ArrayList<String>()
                private var level = 0
                private fun start() {
                    if (!empty) return
                    empty = false
                    out.append(if (title) "<h2>" else "<p style=\"margin-left:${level * 1.2}em\">")
                }
                override fun open(name: String, a: Attributes) {
                    when (name) {
                        "p:sp" -> title = false
                        "p:ph" -> title = a.getValue("type") in setOf("title", "ctrTitle")
                        "a:p" -> { limit(); empty = true; level = 0 }
                        "a:pPr" -> level = a.getValue("lvl")?.toIntOrNull() ?: 0
                        "a:r" -> style.clear()
                        "a:rPr" -> { if (a.getValue("b") == "1") style += "b"; if (a.getValue("i") == "1") style += "i" }
                        "a:t" -> { start(); inText = true; style.forEach { out.append("<$it>") } }
                        "a:br" -> if (!empty) out.append("<br>")
                        "a:blip" -> picture(near[a.getValue("r:embed")])
                        "a:tbl" -> out.append("<div class=\"wide\"><table>")
                        "a:tr" -> out.append("<tr>")
                        "a:tc" -> out.append("<td>")
                    }
                }
                override fun close(name: String) {
                    when (name) {
                        "a:t" -> { style.toList().asReversed().forEach { out.append("</$it>") }; inText = false }
                        "a:p" -> { if (!empty) out.append(if (title) "</h2>" else "</p>"); empty = true }
                        "a:tbl" -> out.append("</table></div>")
                        "a:tr" -> out.append("</tr>")
                        "a:tc" -> out.append("</td>")
                    }
                }
                override fun text(text: String) { if (inText) out.append(Markdown.escape(text)) }
            })
            out.append("</section>")
        }
    }
}
