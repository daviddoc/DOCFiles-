package es.doc.docfilesplus

/** Rutas y nombres. Sin Android, para poder probarlo. La carpeta raíz es la ruta vacía. */
object Paths {
    fun name(path: String) = path.substringAfterLast('/')
    fun parent(path: String) = path.substringBeforeLast('/', "")
    fun join(folder: String, name: String) = if (folder.isEmpty()) name else "$folder/$name"
    fun extension(path: String) = name(path).let { n ->
        val dot = n.lastIndexOf('.')
        if (dot > 0) n.substring(dot + 1).lowercase() else ""
    }

    /** ¿Es [path] la carpeta [folder] o algo que hay dentro? OneDrive no distingue mayúsculas. */
    fun inside(path: String, folder: String) =
        folder.isEmpty() || path.equals(folder, true) || path.startsWith("$folder/", true)

    /** [path] después de que [from] pase a llamarse [to]. */
    fun moved(path: String, from: String, to: String) = if (inside(path, from)) to + path.substring(from.length) else path

    /** Motivo por el que un nombre no vale, o null si vale. */
    fun problem(name: String): String? = when {
        name.isBlank() -> "Escribe un nombre"
        name != name.trim() -> "El nombre no puede empezar ni acabar con un espacio"
        name == "." || name == ".." || name.endsWith(".") -> "El nombre no puede acabar en punto"
        name.any { it in "\"*:<>?/\\|" || it < ' ' } -> "No se pueden usar estos signos: \" * : < > ? / \\ |"
        name.length > 200 -> "El nombre es demasiado largo"
        else -> null
    }

    /** «nota.md» pasa a «nota (2).md», o al primer número que quede libre. */
    fun free(name: String, isDir: Boolean, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val dot = if (isDir) -1 else name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        return (2..999).asSequence().map { "$base ($it)$ext" }.first { !taken(it) }
    }

    fun normal(text: String): String =
        java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD).replace(marks, "")

    private val marks = Regex("\\p{Mn}+")

    /** Filtro: sin tildes ni mayúsculas; varias palabras en cualquier orden; admite * y ?. */
    fun matcher(query: String): (String) -> Boolean {
        val words = normal(query).trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { word ->
            if (word.any { it == '*' || it == '?' }) {
                val pattern = word.map {
                    when (it) {
                        '*' -> ".*"
                        '?' -> "."
                        else -> Regex.escape(it.toString())
                    }
                }.joinToString("")
                Regex(pattern) to true
            } else {
                Regex(Regex.escape(word)) to false
            }
        }
        return { name ->
            val n = normal(name)
            words.all { (regex, whole) -> if (whole) regex.matches(n) else regex.containsMatchIn(n) }
        }
    }

    /** Orden natural: «Nota 2» va antes que «Nota 10». */
    val natural = Comparator<String> { a, b ->
        val x = chunks.findAll(normal(a)).map { it.value }.toList()
        val y = chunks.findAll(normal(b)).map { it.value }.toList()
        for (i in 0 until minOf(x.size, y.size)) {
            val c = if (x[i][0].isDigit() && y[i][0].isDigit()) {
                val p = x[i].trimStart('0')
                val q = y[i].trimStart('0')
                if (p.length != q.length) p.length - q.length else p.compareTo(q)
            } else {
                x[i].compareTo(y[i])
            }
            if (c != 0) return@Comparator c
        }
        if (x.size != y.size) x.size - y.size else a.compareTo(b)
    }
    private val chunks = Regex("[0-9]+|[^0-9]+")
}
