package es.doc.docfilesplus

/** Markdown a HTML para la vista previa. El HTML que traiga la nota se enseña como texto: nunca se ejecuta. */
object Markdown {
    fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private val item = Regex("""^(\s*)([-*+]|\d{1,9}[.)])\s+(.*)$""")
    private val heading = Regex("""^ {0,3}(#{1,6})\s+(.*?)\s*#*\s*$""")
    private val rule = Regex("""^ {0,3}([-*_])(\s*\1){2,}\s*$""")
    private val fence = Regex("""^\s*(```+|~~~+)(.*)$""")
    private val divider = Regex("""^\s*\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)*\|?\s*$""")

    fun html(text: String): String {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF").split('\n')
        val out = StringBuilder()
        var start = 0
        // La cabecera YAML se deja a la vista, aparte.
        if (lines.firstOrNull()?.trim() == "---") {
            val end = (1 until lines.size).firstOrNull { lines[it].trim() == "---" }
            if (end != null) {
                out.append("<pre class=\"yaml\">").append(escape(lines.subList(1, end).joinToString("\n"))).append("</pre>")
                start = end + 1
            }
        }
        blocks(lines.drop(start), out, 0)
        return out.toString()
    }

    private fun blocks(lines: List<String>, out: StringBuilder, depth: Int) {
        var i = 0
        val paragraph = ArrayList<String>()
        fun flush() {
            if (paragraph.isEmpty()) return
            // Un salto de línea se respeta, como en Obsidian.
            out.append("<p>").append(paragraph.joinToString("<br>") { inline(it.trim()) }).append("</p>")
            paragraph.clear()
        }
        while (i < lines.size) {
            val line = lines[i]
            val open = fence.find(line)
            val title = heading.find(line)
            when {
                open != null -> {
                    flush()
                    val mark = open.groupValues[1]
                    val end = (i + 1 until lines.size).firstOrNull { lines[it].trim().let { t -> t.startsWith(mark) && t.all { c -> c == mark[0] } } } ?: lines.size
                    out.append("<pre>").append(escape(lines.subList(i + 1, end).joinToString("\n"))).append("</pre>")
                    i = end
                }
                line.isBlank() -> flush()
                title != null -> {
                    flush()
                    val level = title.groupValues[1].length
                    out.append("<h$level>").append(inline(title.groupValues[2])).append("</h$level>")
                }
                rule.matches(line) -> { flush(); out.append("<hr>") }
                '|' in line && i + 1 < lines.size && '-' in lines[i + 1] && divider.matches(lines[i + 1]) -> {
                    flush()
                    val end = (i + 2 until lines.size).firstOrNull { lines[it].isBlank() || '|' !in lines[it] } ?: lines.size
                    table(lines.subList(i, end), out)
                    i = end - 1
                }
                line.trimStart().startsWith(">") && depth < 8 -> {
                    flush()
                    val end = (i until lines.size).firstOrNull { !lines[it].trimStart().startsWith(">") } ?: lines.size
                    out.append("<blockquote>")
                    blocks(lines.subList(i, end).map { it.trimStart().drop(1).removePrefix(" ") }, out, depth + 1)
                    out.append("</blockquote>")
                    i = end - 1
                }
                item.matches(line) -> { flush(); i = list(lines, i, out) - 1 }
                else -> paragraph += line
            }
            i++
        }
        flush()
    }

    private fun indent(text: String) = text.takeWhile { it == ' ' || it == '\t' }.fold(0) { n, c -> n + if (c == '\t') 4 else 1 }

    /** Escribe la lista que empieza en [from] y devuelve dónde acaba. */
    private fun list(lines: List<String>, from: Int, out: StringBuilder): Int {
        val open = ArrayDeque<Pair<Int, String>>()
        var i = from
        while (i < lines.size) {
            val found = item.find(lines[i])
            if (found == null) {
                // Una línea sangrada sigue siendo del mismo punto; una en blanco, solo si detrás continúa la lista.
                if (lines[i].isBlank()) {
                    val next = lines.getOrNull(i + 1) ?: break
                    if (!item.matches(next) && indent(next) == 0) break
                } else if (indent(lines[i]) > 0) {
                    out.append("<br>").append(inline(lines[i].trim()))
                } else {
                    break
                }
                i++
                continue
            }
            val depth = indent(found.groupValues[1])
            val tag = if (found.groupValues[2][0].isDigit()) "ol" else "ul"
            while (open.isNotEmpty() && open.last().first > depth) out.append("</li></${open.removeLast().second}>")
            if (open.isEmpty() || open.last().first < depth) {
                val first = found.groupValues[2].dropLast(1).toIntOrNull()
                out.append(if (tag == "ol" && first != null && first != 1) "<ol start=\"$first\">" else "<$tag>")
                open.addLast(depth to tag)
            } else {
                out.append("</li>")
            }
            val text = found.groupValues[3]
            val task = Regex("""^\[([ xX])\]\s+(.*)$""").find(text)
            if (task == null) out.append("<li>").append(inline(text))
            else out.append("<li class=\"task\">").append(if (task.groupValues[1] == " ") "☐ " else "☑ ").append(inline(task.groupValues[2]))
            i++
        }
        while (open.isNotEmpty()) out.append("</li></${open.removeLast().second}>")
        return i
    }

    private fun cells(line: String): List<String> {
        val cells = ArrayList<String>()
        val now = StringBuilder()
        var code = false
        val text = line.trim().removePrefix("|")
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' && text.getOrNull(i + 1) == '|' -> { now.append('|'); i++ }
                c == '|' && !code -> { cells += now.toString().trim(); now.clear() }
                else -> { if (c == '`') code = !code; now.append(c) }
            }
            i++
        }
        if (now.isNotBlank()) cells += now.toString().trim()
        return cells
    }

    private fun table(lines: List<String>, out: StringBuilder) {
        val sides = cells(lines[1]).map { if (it.startsWith(":") && it.endsWith(":")) "center" else if (it.endsWith(":")) "right" else "left" }
        out.append("<div class=\"wide\"><table>")
        lines.forEachIndexed { n, line ->
            if (n == 1) return@forEachIndexed
            val tag = if (n == 0) "th" else "td"
            out.append("<tr>")
            cells(line).forEachIndexed { c, cell ->
                out.append("<$tag style=\"text-align:${sides.getOrElse(c) { "left" }}\">")
                    .append(cell.split(Regex("(?i)<br\\s*/?>")).joinToString("<br>") { inline(it) }).append("</$tag>")
            }
            out.append("</tr>")
        }
        out.append("</table></div>")
    }

    private val code = Regex("(`+)(.+?)\\1(?!`)")
    private val marks = listOf(
        Regex("""\*\*\*(?=\S)(.+?)(?<=\S)\*\*\*""") to "<b><i>$1</i></b>",
        Regex("""\*\*(?=\S)(.+?)(?<=\S)\*\*""") to "<b>$1</b>",
        Regex("""(?<![\w_])__(?=\S)(.+?)(?<=\S)__(?![\w_])""") to "<b>$1</b>",
        Regex("""\*(?=[^\s*])(.+?)(?<=[^\s*])\*""") to "<i>$1</i>",
        Regex("""(?<![\w_])_(?=[^\s_])(.+?)(?<=[^\s_])_(?![\w_])""") to "<i>$1</i>",
        Regex("""~~(?=\S)(.+?)(?<=\S)~~""") to "<s>$1</s>",
        Regex("""==(?=\S)(.+?)(?<=\S)==""") to "<mark>$1</mark>",
        Regex("""!\[\[([^\]]+)\]\]""") to "<span class=\"link\">🖼 $1</span>",
        Regex("""\[\[(?:[^\]|]+\|)?([^\]|]+)\]\]""") to "<span class=\"link\">$1</span>",
        Regex("""!\[([^\]]*)\]\([^)]*\)""") to "<span class=\"link\">🖼 $1</span>",
        Regex("""\[([^\]]+)\]\([^)]*\)""") to "<span class=\"link\">$1</span>",
        Regex("""(?<![\w&/])#([\p{L}\d_/·-]*[\p{L}·-][\p{L}\d_/·-]*)""") to "<span class=\"tag\">#$1</span>",
    )

    fun inline(text: String): String {
        val out = StringBuilder()
        var at = 0
        // Dentro del código no se interpreta nada.
        for (found in code.findAll(text)) {
            out.append(plain(text.substring(at, found.range.first)))
            out.append("<code>").append(escape(found.groupValues[2].trim())).append("</code>")
            at = found.range.last + 1
        }
        return out.append(plain(text.substring(at))).toString()
    }

    private fun plain(text: String): String {
        // Un signo con barra delante es solo ese signo: se guarda aparte mientras se buscan los demás.
        val kept = ArrayList<Char>()
        val safe = Regex("""\\([\\`*_{}\[\]()#+\-.!~=|>])""").replace(text) { kept += it.groupValues[1][0]; "\uE000" + ('\uE100' + (kept.size - 1)) }
        val made = marks.fold(escape(safe)) { now, (regex, with) -> regex.replace(now, with) }
        return Regex("\uE000(.)").replace(made) { escape(kept[it.groupValues[1][0] - '\uE100'].toString()) }
    }
}
