package es.doc.docfilesplus

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.regex.Matcher

/** Renombrado masivo: calcula los nombres nuevos y dice qué no puede hacerse. */
object Rename {
    enum class Case { SAME, LOWER, UPPER, SENTENCE }

    data class Rule(
        val find: String = "",
        val replace: String = "",
        val regex: Boolean = false,
        /** Quita [removeCount] letras desde la posición [removeAt], que empieza en 1. Sin cantidad, hasta el final. */
        val removeAt: Int? = null,
        val removeCount: Int? = null,
        /** Texto que se mete en la posición [insertAt]. Admite las mismas marcas que [template]. */
        val insert: String = "",
        val insertAt: Int = 1,
        /** Las dos posiciones se cuentan desde el final del nombre. */
        val fromEnd: Boolean = false,
        /** Nombre sin la extensión. Admite {nombre}, {n}, {n:03}, {fecha}, {modificado} y {carpeta}. */
        val template: String = "{nombre}",
        val start: Int = 1,
        val case: Case = Case.SAME,
        val extensionLower: Boolean = false,
    )

    class Line(val item: RemoteItem, val name: String, val problem: String?)

    private val token = Regex("\\{(nombre|n|fecha|modificado|carpeta)(?::(0*[0-9]))?\\}")

    /** [others] son los nombres de la carpeta que no se van a cambiar, en minúsculas. */
    fun plan(items: List<RemoteItem>, rule: Rule, others: (folder: String) -> Set<String>, now: LocalDateTime = LocalDateTime.now()): List<Line> {
        val pattern = runCatching {
            if (rule.find.isEmpty()) null else Regex(if (rule.regex) rule.find else Regex.escape(rule.find), RegexOption.IGNORE_CASE)
        }
        val names = items.mapIndexed { i, item -> runCatching { name(item, rule, pattern.getOrThrow(), i, now) } }
        val used = HashMap<String, Int>()
        items.indices.forEach { i ->
            names[i].getOrNull()?.let { used.merge(Paths.join(Paths.parent(items[i].path), it).lowercase(), 1, Int::plus) }
        }
        return items.mapIndexed { i, item ->
            val name = names[i].getOrElse { return@mapIndexed Line(item, item.name, "La búsqueda no es una expresión válida") }
            val folder = Paths.parent(item.path)
            val problem = Paths.problem(name) ?: when {
                used[Paths.join(folder, name).lowercase()]!! > 1 -> "Se repite"
                name.lowercase() in others(folder) -> "Ya existe"
                else -> null
            }
            Line(item, name, problem)
        }
    }

    private fun name(item: RemoteItem, rule: Rule, find: Regex?, index: Int, now: LocalDateTime): String {
        val dot = if (item.isDir) -1 else item.name.lastIndexOf('.')
        val old = if (dot > 0) item.name.substring(0, dot) else item.name
        var ext = if (dot > 0) item.name.substring(dot) else ""
        if (rule.extensionLower) ext = ext.lowercase()
        val found = when {
            find == null -> old
            rule.regex -> find.replace(old, rule.replace)
            else -> find.replace(old, Matcher.quoteReplacement(rule.replace))
        }
        val day = DateTimeFormatter.ISO_LOCAL_DATE
        fun fill(text: String, name: String) = token.replace(text) { m ->
            when (m.groupValues[1]) {
                "nombre" -> name
                "n" -> (rule.start + index).toString().padStart(m.groupValues[2].toIntOrNull() ?: 1, '0')
                "fecha" -> day.format(now)
                "modificado" -> runCatching { day.format(Instant.parse(item.modified).atZone(ZoneId.systemDefault())) }.getOrDefault("")
                else -> Paths.name(Paths.parent(item.path))
            }
        }
        val cut = rule.removeAt?.let { remove(found, it, rule.removeCount, rule.fromEnd) } ?: found
        val placed = if (rule.insert.isEmpty()) cut else insert(cut, fill(rule.insert, cut), rule.insertAt, rule.fromEnd)
        val text = fill(rule.template, placed)
        return when (rule.case) {
            Case.SAME -> text
            Case.LOWER -> text.lowercase()
            Case.UPPER -> text.uppercase()
            Case.SENTENCE -> text.lowercase().replaceFirstChar { it.uppercase() }
        } + ext
    }

    // Se cuenta por letras completas, para no partir un emoji.

    private fun remove(text: String, at: Int, count: Int?, fromEnd: Boolean): String {
        val letters = text.codePoints().toArray()
        val skip = (at - 1).coerceIn(0, letters.size)
        val size = (count ?: letters.size).coerceIn(0, letters.size - skip)
        val from = if (fromEnd) letters.size - skip - size else skip
        return String(letters, 0, from) + String(letters, from + size, letters.size - from - size)
    }

    private fun insert(text: String, piece: String, at: Int, fromEnd: Boolean): String {
        val letters = text.codePoints().toArray()
        val skip = (at - 1).coerceIn(0, letters.size)
        val place = if (fromEnd) letters.size - skip else skip
        return String(letters, 0, place) + piece + String(letters, place, letters.size - place)
    }

    /**
     * Pasos para hacerlo sin pisar nada. Si un nombre nuevo lo tiene ahora otro de la lista
     * (a pasa a b y b pasa a c, o se intercambian), ese otro pasa antes por un nombre temporal.
     */
    fun steps(lines: List<Line>, temporary: () -> String): List<Triple<RemoteItem, String, String>> {
        val changes = lines.filter { it.name != it.item.name }
        val current = changes.associateBy { it.item.path.lowercase() }
        val first = ArrayList<Triple<RemoteItem, String, String>>()
        val then = ArrayList<Triple<RemoteItem, String, String>>()
        for (line in changes) {
            val folder = Paths.parent(line.item.path)
            val target = Paths.join(folder, line.name)
            // ¿Quiere alguien el nombre que este tiene ahora?
            val wanted = changes.any { it !== line && Paths.join(Paths.parent(it.item.path), it.name).equals(line.item.path, true) }
            if (wanted && current.containsKey(line.item.path.lowercase())) {
                val step = Paths.join(folder, temporary())
                first += Triple(line.item, line.item.path, step)
                then += Triple(line.item, step, target)
            } else {
                then += Triple(line.item, line.item.path, target)
            }
        }
        return first + then
    }
}
