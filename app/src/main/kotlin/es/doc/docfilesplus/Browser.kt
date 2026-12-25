package es.doc.docfilesplus

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Pestañas, listas, selección y operaciones. Todo su estado se toca solo en el hilo principal. */
object Browser {
    class Tab(var path: String) {
        val back = ArrayDeque<String>()

        /** Posición de la lista en cada carpeta visitada. */
        val scroll = HashMap<String, Pair<Int, Int>>()
    }

    /** Lo seleccionado viaja con la persona hasta que lo pega o lo suelta. */
    class Selection(val origin: String) {
        val items = LinkedHashMap<String, RemoteItem>()
        var move = false
    }

    class Snack(val text: String, val undo: (() -> Unit)?)
    class Clash(val names: List<String>, val total: Int, val keepBoth: () -> Unit, val skip: () -> Unit)

    private val main = Handler(Looper.getMainLooper())
    private val listers = Executors.newFixedThreadPool(3)
    private val worker = Executors.newSingleThreadExecutor()

    val tabs = mutableListOf(Tab(""))
    var current = 0
        private set
    val tab get() = tabs[current]
    val path get() = tab.path

    private val lists = HashMap<String, Pair<Long, List<RemoteItem>>>()
    private val loading = HashSet<String>()
    private val errors = HashMap<String, String>()

    /** Borrados que aún se pueden deshacer: no se ven, pero siguen en OneDrive. */
    private val leaving = HashSet<String>()
    private var deletion: Runnable? = null

    var selection: Selection? = null
        private set
    var filter: String? = null
        private set
    var found: List<RemoteItem>? = null
        private set
    var searching = false
        private set
    @Volatile private var searchId = 0

    private class Job(var text: String)

    private val jobs = ArrayList<Job>()
    val busy get() = jobs.lastOrNull()?.text

    /** La pantalla los muestra una vez y los borra. */
    var snack: Snack? = null
    var clash: Clash? = null
    var alert: Pair<String, String>? = null

    var onChange: (() -> Unit)? = null
    private fun changed() { onChange?.invoke() }

    /** Al arrancar se va siempre a la carpeta de inicio; las demás pestañas se conservan. */
    fun start() {
        tabs.clear()
        Prefs.tabs.forEach { tabs += Tab(it) }
        current = tabs.indexOfFirst { it.path == Prefs.startFolder }
        if (current < 0) {
            tabs.add(0, Tab(Prefs.startFolder))
            current = 0
        }
        reload()
    }

    fun forgetLists() {
        lists.clear()
        errors.clear()
        selection = null
        closeFilter()
    }

    // ---------- carpetas ----------

    val isLoading get() = path in loading
    val error get() = errors[path]
    val isKnown get() = path in lists

    fun reload(folder: String = path, force: Boolean = true) {
        val age = lists[folder]?.let { System.currentTimeMillis() - it.first }
        if (!Session.connected || !force && age != null && age < FRESH_MS || !loading.add(folder)) return
        errors.remove(folder)
        changed()
        listers.execute {
            val result = runCatching { OneDrive.list(folder) }
            main.post {
                loading.remove(folder)
                result.onSuccess { lists[folder] = System.currentTimeMillis() to it }
                    .onFailure { errors[folder] = Session.explain(it) }
                changed()
            }
        }
    }

    /** Lo que se ve: fijados primero y el resto, filtrado y en su orden. */
    fun visible(): List<RemoteItem> {
        found?.let { list -> return list.filter { it.path !in leaving } }
        val pins = Prefs.pins[path].orEmpty()
        val matches = filter?.let(Paths::matcher)
        return lists[path]?.second.orEmpty()
            .filter { it.path !in leaving && (Prefs.showHidden || !it.name.startsWith(".")) && (matches == null || matches(it.name)) }
            .sortedWith(order(pins))
    }

    fun isPinned(item: RemoteItem) = found == null && item.name in Prefs.pins[Paths.parent(item.path)].orEmpty()

    private fun order(pins: List<String>): Comparator<RemoteItem> {
        val names = Comparator<RemoteItem> { a, b -> Paths.natural.compare(a.name, b.name) }
        val by: Comparator<RemoteItem> = when (Prefs.sort) {
            Prefs.Sort.NAME -> names
            Prefs.Sort.SIZE -> compareBy { it.size }
            Prefs.Sort.DATE -> compareBy { it.modified }
            Prefs.Sort.TYPE -> compareBy { Paths.extension(it.name) }
        }
        val chosen = (if (Prefs.ascending) by else by.reversed()).then(names)
        return Comparator { a, b ->
            val p = pins.indexOf(a.name)
            val q = pins.indexOf(b.name)
            when {
                p >= 0 && q >= 0 -> p - q
                p >= 0 -> -1
                q >= 0 -> 1
                Prefs.foldersFirst && a.isDir != b.isDir -> if (a.isDir) -1 else 1
                // Con las carpetas delante, van siempre de la A a la Z, salvo si se ordena por nombre al revés.
                Prefs.foldersFirst && a.isDir && Prefs.sort != Prefs.Sort.NAME -> names.compare(a, b)
                else -> chosen.compare(a, b)
            }
        }
    }

    fun go(to: String, remember: Boolean = true) {
        if (to != path && remember) tab.back.addLast(path)
        tab.path = to
        closeFilter()
        Prefs.visited(to)
        keepTabs()
        reload(force = false)
        changed()
    }

    fun up() { if (path.isNotEmpty()) go(Paths.parent(path)) }

    /** Tecla Atrás. Devuelve false si no queda nada que deshacer y la app puede cerrarse. */
    fun back(): Boolean {
        when {
            filter != null -> closeFilter()
            selection != null && selection!!.origin == path -> selection = null
            tab.back.isNotEmpty() -> go(tab.back.removeLast(), remember = false)
            selection != null -> selection = null
            else -> return false
        }
        changed()
        return true
    }

    // ---------- pestañas ----------

    fun show(index: Int) {
        if (index !in tabs.indices) return
        current = index
        closeFilter()
        reload(force = false)
        changed()
    }

    fun addTab(at: String = path) {
        tabs.add(current + 1, Tab(at))
        keepTabs()
        show(current + 1)
    }

    fun closeTab(index: Int) {
        if (tabs.size == 1 || index !in tabs.indices) return
        tabs.removeAt(index)
        if (index < current || current == tabs.size) current--
        keepTabs()
        show(current)
    }

    private fun keepTabs() = Prefs.setTabs(tabs.map { it.path })

    // ---------- filtro y búsqueda ----------

    fun openFilter() {
        filter = ""
        changed()
    }

    fun setFilter(text: String) {
        if (filter == null || filter == text) return
        filter = text
        stopSearch()
        changed()
    }

    fun closeFilter() {
        filter = null
        stopSearch()
        changed()
    }

    private fun stopSearch() {
        searchId++
        searching = false
        found = null
    }

    /** Busca también en las subcarpetas. Los resultados van saliendo según se encuentran. */
    fun search() {
        val text = filter?.takeIf { it.isNotBlank() } ?: return
        stopSearch()
        val id = searchId
        val matches = Paths.matcher(text)
        val hidden = Prefs.showHidden
        val results = ArrayList<RemoteItem>()
        val pending = AtomicInteger(1)
        var failed = 0
        found = emptyList()
        searching = true
        changed()

        fun visit(folder: String) {
            listers.execute {
                if (id != searchId) return@execute
                val result = runCatching { OneDrive.list(folder) }
                val items = result.getOrDefault(emptyList()).filter { hidden || !it.name.startsWith(".") }
                val folders = items.filter { it.isDir }
                pending.addAndGet(folders.size)
                folders.forEach { visit(it.path) }
                val last = pending.decrementAndGet() == 0
                main.post {
                    if (id != searchId) return@post
                    if (result.isFailure) failed++
                    val hits = items.filter { matches(it.name) }
                    if (hits.isNotEmpty()) {
                        results += hits
                        found = results.sortedWith(order(emptyList()))
                    }
                    if (last || results.size >= MAX_RESULTS) {
                        searchId++
                        searching = false
                        if (results.size >= MAX_RESULTS) snack = Snack("Se muestran los primeros $MAX_RESULTS resultados", null)
                        if (failed > 0) snack = Snack("No se han podido leer $failed carpetas: puede faltar algo", null)
                    }
                    if (hits.isNotEmpty() || !searching) changed()
                }
            }
        }
        visit(path)
    }

    // ---------- selección ----------

    fun toggle(item: RemoteItem) {
        val now = selection?.takeIf { it.origin == path } ?: Selection(path).also { it.move = selection?.move ?: false }
        if (now.items.remove(item.path) == null) now.items[item.path] = item
        selection = now.takeIf { it.items.isNotEmpty() }
        changed()
    }

    fun select(items: List<RemoteItem>) {
        val move = selection?.move ?: false
        selection = Selection(path).takeIf { items.isNotEmpty() }?.also { s ->
            s.move = move
            items.forEach { s.items[it.path] = it }
        }
        changed()
    }

    fun clearSelection() {
        selection = null
        changed()
    }

    fun setMove(move: Boolean) {
        selection?.move = move
        changed()
    }

    /** Destinos de la tira: otras pestañas, historial reciente y favoritos, sin repetir. */
    fun destinations(): List<Pair<String, String>> {
        val seen = hashSetOf(path)
        val result = ArrayList<Pair<String, String>>()
        fun add(kind: String, paths: List<String>, limit: Int = Int.MAX_VALUE) =
            paths.asSequence().filter { seen.add(it) }.take(limit).forEach { result += kind to it }
        add("tab", tabs.map { it.path })
        add("history", Prefs.history, Prefs.stripHistory)
        add("favorite", Prefs.favorites)
        return result
    }

    // ---------- operaciones ----------

    private fun <T> work(label: String, block: () -> T, done: (T) -> Unit): Job {
        val job = Job(label)
        jobs += job
        changed()
        worker.execute {
            val result = runCatching(block)
            main.post {
                jobs.remove(job)
                result.onSuccess(done).onFailure { alert = "No se ha podido hacer" to Session.explain(it) }
                changed()
            }
        }
        return job
    }

    private class Done(val from: RemoteItem, val to: String)

    /** Copia o mueve lo seleccionado a [to]. Nunca sobrescribe. */
    fun paste(context: Context, to: String) {
        val s = selection ?: return
        val items = s.items.values.toList()
        val move = s.move
        if (items.any { it.isDir && Paths.inside(to, it.path) }) {
            alert = "Destino no válido" to "Una carpeta no se puede ${if (move) "mover" else "copiar"} dentro de sí misma."
            return changed()
        }
        if (move && items.all { Paths.parent(it.path) == to }) {
            snack = Snack("Ya está en esta carpeta", null)
            return changed()
        }
        finishDeletion(context)
        work("Comprobando el destino…", { OneDrive.names(to) }) { taken ->
            val same = items.filter { it.name.lowercase() in taken && Paths.parent(it.path) != to }
            fun run(skip: Boolean) = transfer(context, if (skip) items - same.toSet() else items, to, move)
            if (same.isEmpty()) run(false) else clash = Clash(same.map { it.name }, items.size, { run(false) }, { run(true) })
        }
    }

    private fun transfer(context: Context, items: List<RemoteItem>, to: String, move: Boolean) {
        if (items.isEmpty()) return
        val app = context.applicationContext
        selection = null
        work("${if (move) "Moviendo" else "Copiando"} ${count(items.size)}…", {
            val taken = OneDrive.names(to).toMutableSet()
            val done = ArrayList<Done>()
            val problems = ArrayList<String>()
            for (item in items) {
                if (move && Paths.parent(item.path) == to) continue
                runCatching {
                    val target = Paths.join(to, Paths.free(item.name, item.isDir) { it.lowercase() in taken })
                    Work.syncer(app).alter(item.path, if (move) target else null) {
                        if (move) OneDrive.move(item.path, item.isDir, target) else OneDrive.duplicate(item, target)
                    }
                    taken += Paths.name(target).lowercase()
                    done += Done(item, target)
                }.onFailure { problems += "${item.name}: ${Session.explain(it)}" }
            }
            done to problems
        }) { (done, problems) ->
            if (move) done.forEach { followed(it.from.path, it.to) }
            refresh(items.map { Paths.parent(it.path) } + to)
            if (done.isNotEmpty()) {
                val verb = if (move) "Movido" else "Copiado"
                snack = Snack("$verb a ${label(to)}: ${count(done.size)}") { undo(app, done, move) }
            }
            report(problems)
        }
    }

    private fun undo(context: Context, done: List<Done>, move: Boolean): Unit = work("Deshaciendo…", {
        val undone = ArrayList<Done>()
        val problems = ArrayList<String>()
        for (d in done.asReversed()) {
            runCatching {
                if (move) {
                    if (d.from.name.lowercase() in OneDrive.names(Paths.parent(d.from.path)) &&
                        !d.from.path.equals(d.to, true)
                    ) {
                        throw EngineException("Ya hay otro con ese nombre en su sitio")
                    }
                    Work.syncer(context).alter(d.to, d.from.path) { OneDrive.move(d.to, d.from.isDir, d.from.path) }
                } else {
                    Work.syncer(context).alter(d.to) { OneDrive.remove(d.to, d.from.isDir) }
                }
                undone += d
            }.onFailure { problems += "${Paths.name(d.to)}: ${Session.explain(it)}" }
        }
        undone to problems
    }) { (undone, problems) ->
        undone.forEach { if (move) followed(it.to, it.from.path) else Prefs.removed(it.to) }
        refresh(done.flatMap { listOf(Paths.parent(it.from.path), Paths.parent(it.to)) })
        if (undone.isNotEmpty()) snack = Snack("Deshecho", null)
        report(problems)
    }.let { }

    fun rename(context: Context, item: RemoteItem, name: String) {
        if (name == item.name) return
        val app = context.applicationContext
        val folder = Paths.parent(item.path)
        val target = Paths.join(folder, name)
        finishDeletion(context)
        selection = null
        work("Cambiando el nombre…", {
            if (!name.equals(item.name, true) && name.lowercase() in OneDrive.names(folder)) {
                throw EngineException("Ya hay algo que se llama «$name»")
            }
            Work.syncer(app).alter(item.path, target) { OneDrive.move(item.path, item.isDir, target) }
        }) {
            followed(item.path, target)
            refresh(listOf(folder))
            snack = Snack("Ahora se llama «$name»") { undo(app, listOf(Done(item, target)), true) }
        }
    }

    /** Crea una carpeta o un archivo vacío. [ready] recibe la ruta del archivo creado. */
    fun create(context: Context, name: String, isDir: Boolean, ready: (String) -> Unit) {
        val folder = path
        val target = Paths.join(folder, name)
        val temp = File(context.cacheDir, "nuevo-${UUID.randomUUID()}")
        finishDeletion(context)
        work("Creando «$name»…", {
            if (name.lowercase() in OneDrive.names(folder)) throw EngineException("Ya hay algo que se llama «$name»")
            if (isDir) {
                OneDrive.makeFolder(target)
            } else {
                try {
                    check(temp.createNewFile()) { "No hay espacio en el móvil" }
                    OneDrive.upload(temp, target)
                } finally {
                    temp.delete()
                }
            }
        }) {
            refresh(listOf(folder))
            if (isDir) snack = Snack("Carpeta «$name» creada", null) else ready(target)
        }
    }

    /** Quita de la vista y espera unos segundos antes de borrar de verdad. */
    fun delete(context: Context) {
        val items = selection?.items?.values?.toList() ?: return
        val app = context.applicationContext
        finishDeletion(app)
        selection = null
        leaving += items.map { it.path }
        val task = Runnable { deleteNow(app, items) }
        deletion = task
        main.postDelayed(task, UNDO_MS)
        snack = Snack("A la papelera: ${count(items.size)}") {
            if (deletion === task) {
                main.removeCallbacks(task)
                deletion = null
                leaving -= items.map { it.path }.toSet()
                changed()
            }
        }
        changed()
    }

    /** Borra ya lo que estaba esperando. Se llama antes de otra operación y al salir de la app. */
    fun finishDeletion(context: Context) {
        val task = deletion ?: return
        main.removeCallbacks(task)
        task.run()
    }

    private fun deleteNow(context: Context, items: List<RemoteItem>) {
        deletion = null
        work("Borrando ${count(items.size)}…", {
            val gone = ArrayList<RemoteItem>()
            val problems = ArrayList<String>()
            for (item in items) {
                runCatching { Work.syncer(context).alter(item.path) { OneDrive.remove(item.path, item.isDir) } }
                    .onSuccess { gone += item }
                    .onFailure { problems += "${item.name}: ${Session.explain(it)}" }
            }
            gone to problems
        }) { (gone, problems) ->
            // Se quitan de las listas antes de dejar de ocultarlos, para que no reaparezcan un momento.
            val paths = gone.map { it.path }.toSet()
            for ((folder, entry) in lists.toMap()) lists[folder] = entry.first to entry.second.filter { it.path !in paths }
            leaving -= items.map { it.path }.toSet()
            gone.forEach { Prefs.removed(it.path) }
            refresh(items.map { Paths.parent(it.path) })
            report(problems)
        }
    }

    /** Descarga la copia de trabajo y la entrega lista para abrirse. */
    fun open(context: Context, target: String, ready: (WorkItem) -> Unit) {
        val app = context.applicationContext
        val name = Paths.name(target)
        follow(work("Abriendo «$name»…", { Work.syncer(app).open(target) }, ready))
    }

    /** Copia los archivos seleccionados para el menú Compartir. */
    fun share(context: Context, ready: (List<File>) -> Unit) {
        val items = selection?.items?.values?.toList() ?: return
        val app = context.applicationContext
        val folder = File(app.cacheDir, "${WorkProvider.SHARE}/${UUID.randomUUID()}")
        val job = work("Preparando ${count(items.size)}…", {
            val account = OneDrive.account()
            items.mapIndexed { i, item ->
                val file = File(folder, "$i/${item.name}")
                file.parentFile!!.mkdirs()
                // Si hay cambios sin subir, se comparte lo que la persona acaba de escribir.
                val local = Work.store(app).find(account, item.path)?.takeIf { Work.syncer(app).isDirty(it) }
                if (local != null) Work.store(app).content(local.id).copyTo(file) else OneDrive.download(item.path, file)
                file
            }
        }, ready)
        follow(job)
    }

    /** Enseña cuánto lleva una descarga larga. */
    private fun follow(job: Job) {
        val label = job.text
        thread(name = "progreso") {
            val running = java.util.concurrent.atomic.AtomicBoolean(true)
            while (running.get()) {
                Thread.sleep(600)
                val bytes = runCatching { OneDrive.transferred() }.getOrDefault(0)
                main.post {
                    val text = if (bytes > 1_000_000) "$label ${bytes / 1_000_000} MB" else label
                    if (job !in jobs) {
                        running.set(false)
                    } else if (job.text != text) {
                        job.text = text
                        changed()
                    }
                }
            }
        }
    }

    private fun followed(from: String, to: String) {
        Prefs.moved(from, to)
        for (t in tabs) {
            t.path = Paths.moved(t.path, from, to)
            for (i in t.back.indices) t.back[i] = Paths.moved(t.back[i], from, to)
        }
        keepTabs()
        lists.keys.filter { Paths.inside(it, from) }.forEach(lists::remove)
    }

    private fun refresh(folders: List<String>) {
        for (folder in folders.toSet()) {
            if (folder == path) reload(folder) else lists.remove(folder)
        }
        // Un resultado de búsqueda puede haberse quedado sin su archivo.
        if (found != null) search()
    }

    private fun report(problems: List<String>) {
        if (problems.isNotEmpty()) alert = "No se ha podido con todo" to problems.take(8).joinToString("\n\n")
    }

    fun count(n: Int) = if (n == 1) "1 elemento" else "$n elementos"
    fun label(path: String) = Paths.name(path).ifEmpty { "OneDrive" }

    private const val FRESH_MS = 15_000L
    private const val UNDO_MS = 6_000L
    private const val MAX_RESULTS = 500
}
