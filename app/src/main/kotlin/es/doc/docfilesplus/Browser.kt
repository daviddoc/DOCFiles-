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
    /** Un comprimido que pide contraseña. */
    class Locked(val item: RemoteItem, val again: Boolean)
    class Clash(val names: List<String>, val total: Int, val keepBoth: () -> Unit, val skip: () -> Unit)

    private val main = Handler(Looper.getMainLooper())
    private val listers = Executors.newFixedThreadPool(3)
    private val worker = Executors.newSingleThreadExecutor()

    val tabs = mutableListOf(Tab("onedrive:"))
    private var started = false
    var current = 0
        private set
    val tab get() = tabs[current]
    val path get() = tab.path

    private val lists = HashMap<String, Pair<Long, List<RemoteItem>>>()
    private val loading = HashSet<String>()
    private val errors = HashMap<String, String>()

    /** Borrados que aún se pueden deshacer: no se ven, pero siguen en su sitio. */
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

    private class Job(var text: String, val watch: Watch?)

    private val jobs = ArrayList<Job>()
    val busy get() = jobs.lastOrNull()?.text

    /** Hay algo en marcha que se puede cancelar. */
    val canCancel get() = jobs.any { it.watch != null && !it.watch.cancelled }
    fun cancel() {
        jobs.mapNotNull { it.watch }.forEach { watch -> thread { watch.cancel() } }
        jobs.forEach { if (it.watch != null) it.text = "Cancelando…" }
        changed()
    }

    /** La pantalla los muestra una vez y los borra. */
    var snack: Snack? = null
    var clash: Clash? = null
    var locked: Locked? = null
    var alert: Pair<String, String>? = null

    var onChange: (() -> Unit)? = null
    private fun changed() { onChange?.invoke() }

    /** Al arrancar se va siempre a la carpeta de inicio: si no está abierta, vuelve a ella la primera pestaña. */
    fun start(again: Boolean = false) {
        if (started && !again) return
        started = true
        tabs.clear()
        Prefs.tabs.distinct().forEach { tabs += Tab(it) }
        current = tabs.indexOfFirst { it.path == Prefs.startFolder }
        if (current < 0) {
            tabs[0] = Tab(Prefs.startFolder)
            current = 0
        }
        keepTabs()
        reload()
    }

    fun forgetLists() {
        lists.keys.filter(Disks::isCloud).forEach(lists::remove)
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
        // Leer el dispositivo es inmediato, así que se hace siempre.
        val fresh = !force && age != null && age < FRESH_MS && Disks.isRemote(folder)
        if (fresh || Disks.isCloud(folder) && !Session.connected || Disks.isNet(folder) && !Session.started || !loading.add(folder)) return
        errors.remove(folder)
        changed()
        listers.execute {
            val result = runCatching { Disks.list(folder) }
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

    fun up() { if (!Paths.isRoot(path)) go(Paths.parent(path)) }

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
                val result = runCatching { Disks.list(folder) }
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

    private fun <T> work(label: String, block: () -> T, done: (T) -> Unit) = watched(label, null, { block() }, done)

    /** Con [context], la operación puede ser larga: se puede cancelar y sigue aunque se salga de la app. */
    private fun <T> watched(label: String, context: Context?, block: (Watch) -> T, done: (T) -> Unit) {
        val watch = Watch()
        val job = Job(label, watch.takeIf { context != null })
        jobs += job
        if (context != null) {
            BusyService.start(context)
            follow(job)
        }
        changed()
        worker.execute {
            val result = runCatching { block(watch) }
            main.post {
                jobs.remove(job)
                if (jobs.none { it.watch != null }) BusyService.stop()
                result.onSuccess(done).onFailure {
                    if (it is Cancelled) snack = Snack("Cancelado", null) else alert = "No se ha podido hacer" to Session.explain(it)
                }
                changed()
            }
        }
    }

    private class Done(val from: RemoteItem, val to: String)

    // Estas funciones se llaman desde el hilo de trabajo.

    /** Fuera del dispositivo, no deja tocar lo que tiene cambios sin subir, y hace que las copias de trabajo sigan al archivo. */
    private fun guard(context: Context, path: String, to: String?, change: () -> Unit) {
        if (Disks.isRemote(path)) {
            Work.alter(context, path, to?.takeIf { Paths.place(it) == Paths.place(path) }, change)
        } else {
            change()
        }
    }

    private fun clean(context: Context, path: String) {
        if (Disks.isRemote(path)) Work.requireClean(context, path)
    }

    private fun copyOne(context: Context, path: String, isDir: Boolean, to: String, watch: Watch, copied: (String) -> Unit = {}) {
        clean(context, path)
        val from = Disks.of(path)
        val target = if (Paths.place(path) == Paths.place(to)) from else Disks.of(to)
        Transfer.copy(from, Paths.raw(path), isDir, target, Paths.raw(to), watch, copied)
    }

    private fun moveOne(context: Context, path: String, isDir: Boolean, to: String, watch: Watch) {
        val from = Disks.of(path)
        if (Paths.place(path) == Paths.place(to)) {
            guard(context, path, to) { from.move(Paths.raw(path), isDir, Paths.raw(to)) }
        } else {
            // Entre sitios distintos se copia, se comprueba y solo entonces va el original a su papelera.
            val copied = ArrayList<String>()
            watch.moving = true
            copyOne(context, path, isDir, to, watch) { copied += it }
            // En SMB y FTP no hay papelera: se borra solo lo copiado, por si ha llegado algo entretanto.
            if (from is NetDisk) guard(context, path, null) { from.drive.removeCopied(Paths.raw(path), isDir, copied) }
            else removeOne(context, path, isDir)
        }
    }

    private fun removeOne(context: Context, path: String, isDir: Boolean) =
        guard(context, path, null) { Disks.of(path).remove(Paths.raw(path), isDir) }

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
        work("Comprobando el destino…", { Disks.names(to) }) { taken ->
            val same = items.filter { it.name.lowercase() in taken && Paths.parent(it.path) != to }
            fun run(skip: Boolean) = transfer(context, if (skip) items - same.toSet() else items, to, move)
            if (same.isEmpty()) run(false) else clash = Clash(same.map { it.name }, items.size, { run(false) }, { run(true) })
        }
    }

    private fun transfer(context: Context, items: List<RemoteItem>, to: String, move: Boolean) {
        if (items.isEmpty()) return
        val app = context.applicationContext
        selection = null
        watched("${if (move) "Moviendo" else "Copiando"} ${count(items.size)}", context, { watch ->
            val taken = Disks.names(to).toMutableSet()
            val done = ArrayList<Done>()
            val problems = ArrayList<String>()
            for (item in items) {
                if (watch.cancelled) break
                if (move && Paths.parent(item.path) == to) continue
                runCatching {
                    val target = Paths.join(to, Paths.free(item.name, item.isDir) { it.lowercase() in taken })
                    if (move) moveOne(app, item.path, item.isDir, target, watch) else copyOne(app, item.path, item.isDir, target, watch)
                    taken += Paths.name(target).lowercase()
                    done += Done(item, target)
                }.onFailure { if (it !is Cancelled) problems += "${item.name}: ${Session.explain(it)}" }
            }
            Triple(done, problems, watch.cancelled)
        }) { (done, problems, cancelled) ->
            if (move) done.forEach { followed(it.from.path, it.to) }
            refresh(items.map { Paths.parent(it.path) } + to)
            val verb = if (move) "Movido" else "Copiado"
            if (done.isNotEmpty()) {
                snack = Snack("${if (cancelled) "Cancelado. " else ""}$verb a ${Disks.label(to)}: ${count(done.size)}") { undo(app, done, move) }
            } else if (cancelled) {
                snack = Snack("Cancelado", null)
            }
            report(problems)
        }
    }

    private fun undo(context: Context, done: List<Done>, move: Boolean) = watched("Deshaciendo", context, { watch ->
        val undone = ArrayList<Done>()
        val problems = ArrayList<String>()
        for (d in done.asReversed()) {
            runCatching {
                if (move) {
                    if (d.from.name.lowercase() in Disks.names(Paths.parent(d.from.path)) && !d.from.path.equals(d.to, true)) {
                        throw EngineException("Ya hay otro con ese nombre en su sitio")
                    }
                    moveOne(context, d.to, d.from.isDir, d.from.path, watch)
                } else {
                    removeOne(context, d.to, d.from.isDir)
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
    }

    fun rename(context: Context, item: RemoteItem, name: String) {
        if (name == item.name) return
        val app = context.applicationContext
        val folder = Paths.parent(item.path)
        val target = Paths.join(folder, name)
        finishDeletion(context)
        selection = null
        work("Cambiando el nombre…", {
            if (!name.equals(item.name, true) && name.lowercase() in Disks.names(folder)) {
                throw EngineException("Ya hay algo que se llama «$name»")
            }
            moveOne(app, item.path, item.isDir, target, Watch())
        }) {
            followed(item.path, target)
            refresh(listOf(folder))
            snack = Snack("Ahora se llama «$name»") { undo(app, listOf(Done(item, target)), true) }
        }
    }

    /** Lee las carpetas de lo que se va a renombrar, para saber qué nombres están ocupados. */
    fun prepareRename(items: List<RemoteItem>, ready: (Map<String, Set<String>>) -> Unit) = work("Leyendo la carpeta…", {
        val mine = items.map { it.path.lowercase() }.toSet()
        items.map { Paths.parent(it.path) }.toSet().associateWith { folder ->
            Disks.names(folder).filter { Paths.join(folder, it).lowercase() !in mine }.toSet()
        }
    }, ready)

    /** Cambia muchos nombres de una vez. Si uno falla, devuelve los demás a como estaban. */
    fun renameMany(context: Context, lines: List<Rename.Line>) {
        val app = context.applicationContext
        val changes = lines.filter { it.name != it.item.name }
        if (changes.isEmpty()) return
        val steps = Rename.steps(changes) { "${LocalDisk.PART}${UUID.randomUUID().toString().take(8)}" }
        finishDeletion(context)
        selection = null
        watched("Cambiando ${changes.size} nombres", context, { runSteps(app, steps, it) }) {
            changes.forEach { followed(it.item.path, Paths.join(Paths.parent(it.item.path), it.name)) }
            refresh(changes.map { Paths.parent(it.item.path) })
            snack = Snack("Nombres cambiados: ${changes.size}") {
                watched("Deshaciendo", app, { runSteps(app, steps.asReversed().map { (i, from, to) -> Triple(i, to, from) }, it) }) {
                    changes.forEach { followed(Paths.join(Paths.parent(it.item.path), it.name), it.item.path) }
                    refresh(changes.map { Paths.parent(it.item.path) })
                    snack = Snack("Deshecho", null)
                }
            }
        }
    }

    private fun runSteps(context: Context, steps: List<Triple<RemoteItem, String, String>>, watch: Watch) {
        val done = ArrayList<Triple<RemoteItem, String, String>>()
        try {
            for (step in steps) {
                watch.check()
                moveOne(context, step.second, step.first.isDir, step.third, watch)
                done += step
            }
        } catch (e: Exception) {
            val stuck = done.asReversed().filter { (item, from, to) ->
                runCatching { moveOne(context, to, item.isDir, from, Watch()) }.isFailure
            }
            if (stuck.isEmpty()) {
                if (e is Cancelled) throw e
                throw EngineException("${Session.explain(e)}\n\nNo se ha cambiado ningún nombre.")
            }
            throw EngineException("${Session.explain(e)}\n\nNo se han podido devolver a su nombre:\n" +
                stuck.joinToString("\n") { "${Paths.name(it.third)} (era ${it.first.name})" })
        }
    }

    /** Crea «archivo.ext», «carpeta/» o una ruta entera. [ready] recibe la ruta del archivo creado. */
    fun create(context: Context, text: String, ready: (String) -> Unit) {
        val app = context.applicationContext
        val folder = path
        val temp = File(app.cacheDir, "temporal-${UUID.randomUUID()}")
        finishDeletion(app)
        work("Creando…", { Create.run(Disks.of(folder), Paths.raw(folder), text, temp) }) { made ->
            val place = "${Paths.place(folder)}:"
            val first = place + made.first
            refresh(listOf(folder, Paths.parent(place + made.target), Paths.parent(first)))
            // Sin papelera no se ofrece deshacer: borraría para siempre lo que ya se hubiera escrito dentro.
            val undo = if (!Disks.hasTrash(first)) null else {
                val whole = first != place + made.target || made.isDir
                { undo(app, listOf(Done(RemoteItem(Paths.name(first), first, whole, 0, ""), first)), false) }
            }
            snack = Snack("Creado «${Paths.name(made.target)}»", undo)
            if (!made.isDir) ready(place + made.target)
        }
    }

    // ---------- comprimidos ----------

    /** Comprime lo seleccionado en la carpeta actual. */
    fun compress(context: Context, name: String, kind: Archives.Kind, password: String?) {
        val items = selection?.items?.values?.toList() ?: return
        if (items.map { it.name.lowercase() }.toSet().size < items.size) {
            alert = "No se puede comprimir" to "Hay dos elementos con el mismo nombre en carpetas distintas."
            return changed()
        }
        val app = context.applicationContext
        val folder = path
        finishDeletion(context)
        selection = null
        watched("Comprimiendo ${count(items.size)}", context, { watch ->
            val temp = File(app.cacheDir, "temporal-${UUID.randomUUID()}")
            try {
                val sources = items.mapIndexed { i, item ->
                    Disks.of(item.path).file(Paths.raw(item.path)) ?: File(temp, "$i/${item.name}").also { file ->
                        clean(app, item.path)
                        file.parentFile!!.mkdirs()
                        Transfer.copy(Disks.of(item.path), Paths.raw(item.path), item.isDir, LocalDisk("temporal", "", file.parentFile!!), item.name, watch)
                    }
                }
                val made = File(temp.apply { mkdirs() }, "hecho.${kind.extension}")
                Archives.create(kind, sources, made, password, watch)
                val taken = Disks.names(folder)
                val target = Paths.join(folder, Paths.free("$name.${kind.extension}", false) { it.lowercase() in taken })
                Transfer.store(made, Disks.of(folder), Paths.raw(target), watch)
                target
            } finally {
                temp.deleteRecursively()
            }
        }) { target -> made(app, folder, target, false, "Creado") }
    }

    /** Extrae en la carpeta donde está. Si dentro hay más de un elemento, los pone en una carpeta. */
    fun extract(context: Context, item: RemoteItem, password: String? = null) {
        val app = context.applicationContext
        val folder = Paths.parent(item.path)
        finishDeletion(context)
        selection = null
        watched("Extrayendo «${item.name}»", context, { watch ->
            val disk = Disks.of(folder)
            val temp = File(app.cacheDir, "temporal-${UUID.randomUUID()}").apply { mkdirs() }
            // En el dispositivo se extrae en la misma carpeta, para no copiarlo dos veces.
            val out = disk.file(Paths.raw(folder))?.let { File(it, "${LocalDisk.PART}${UUID.randomUUID()}") } ?: File(temp, "salida")
            try {
                val archive = disk.file(Paths.raw(item.path)) ?: File(temp, item.name).also {
                    clean(app, item.path)
                    disk.fetch(Paths.raw(item.path), it, watch)
                }
                try {
                    if (Paths.extension(item.name) == "rar") Engine.extractRar(archive, out, password, watch)
                    else Archives.extract(archive, out, password, watch)
                } catch (e: BadPassword) {
                    return@watched null
                }
                val inside = out.listFiles().orEmpty()
                if (inside.isEmpty()) throw EngineException("No hay nada que extraer")
                val single = inside.singleOrNull()
                val whole = single ?: out
                val name = single?.name ?: item.name.substringBeforeLast('.')
                val taken = Disks.names(folder)
                val target = Paths.join(folder, Paths.free(name, whole.isDirectory) { it.lowercase() in taken })
                val place = disk.file(Paths.raw(target))
                if (place == null) {
                    Transfer.store(whole, disk, Paths.raw(target), watch)
                } else if (!whole.renameTo(place)) {
                    throw EngineException("No se ha podido crear «${place.name}»")
                }
                target to (place?.isDirectory ?: whole.isDirectory)
            } finally {
                out.deleteRecursively()
                temp.deleteRecursively()
            }
        }) { result ->
            if (result == null) locked = Locked(item, password != null) else made(app, folder, result.first, result.second, "Extraído en")
        }
    }

    private fun made(context: Context, folder: String, target: String, isDir: Boolean, verb: String) {
        refresh(listOf(folder))
        val item = RemoteItem(Paths.name(target), target, isDir, 0, "")
        snack = Snack("$verb «${item.name}»") { undo(context, listOf(Done(item, target)), false) }
    }

    /** Quita de la vista y espera unos segundos antes de borrar de verdad. */
    fun delete(context: Context) {
        val items = selection?.items?.values?.toList() ?: return
        val app = context.applicationContext
        finishDeletion(app)
        selection = null
        // En SMB y FTP no hay papelera: la pantalla ya ha preguntado.
        if (items.any { !Disks.hasTrash(it.path) }) return deleteNow(app, items)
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
                runCatching { removeOne(context, item.path, item.isDir) }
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

    /** Descarga la copia de trabajo de un archivo que no está en el dispositivo y la entrega lista para abrirse. */
    fun open(context: Context, target: String, ready: (WorkItem) -> Unit) {
        val app = context.applicationContext
        watched("Abriendo «${Paths.name(target)}»", context, { Work.open(app, target) }, ready)
    }

    /** Prepara los archivos seleccionados para el menú Compartir. */
    fun share(context: Context, ready: (List<Pair<String, android.net.Uri>>) -> Unit) {
        val items = selection?.items?.values?.toList() ?: return
        val app = context.applicationContext
        val folder = File(app.cacheDir, "${WorkProvider.SHARE}/${UUID.randomUUID()}")
        fun result(files: Map<String, File>) = items.map { item ->
            item.name to (files[item.path]?.let(WorkProvider::share) ?: WorkProvider.disk(item.path))
        }
        if (items.none { Disks.isRemote(it.path) }) return ready(result(emptyMap()))
        watched("Preparando ${count(items.size)}", context, { watch ->
            result(items.filter { Disks.isRemote(it.path) }.mapIndexed { i, item ->
                val file = File(folder, "$i/${item.name}")
                file.parentFile!!.mkdirs()
                // Si hay cambios sin subir, se comparte lo que la persona acaba de escribir.
                val local = Work.unsent(app, item.path)
                if (local != null) Work.store(app).content(local.id).copyTo(file) else Disks.of(item.path).fetch(Paths.raw(item.path), file, watch)
                item.path to file
            }.toMap())
        }, ready)
    }

    /** Enseña cuánto lleva una descarga larga. */
    private fun follow(job: Job) {
        val label = job.text
        thread(name = "progreso") {
            val running = java.util.concurrent.atomic.AtomicBoolean(true)
            while (running.get()) {
                Thread.sleep(600)
                val moving = runCatching { Rclone.transferred() }.getOrDefault(0)
                val bytes = (job.watch?.bytes ?: 0) + moving + if (label.startsWith("Extray")) Engine.rarProgress() else 0
                main.post {
                    val text = if (job.watch?.cancelled == true) "Cancelando…" else if (bytes > 1_000_000) "$label: ${bytes / 1_000_000} MB" else label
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

    /** Tras quitar una conexión, sus pestañas vuelven a la carpeta de inicio. */
    fun forgetPlace(id: String) {
        Prefs.removed("$id:")
        if (Paths.place(Prefs.startFolder) == id) Prefs.setStart("${Disks.CLOUD}:")
        lists.keys.filter { Paths.place(it) == id }.forEach(lists::remove)
        if (selection?.origin?.let(Paths::place) == id) selection = null
        for (t in tabs) {
            t.back.removeAll { Paths.place(it) == id }
            if (Paths.place(t.path) == id) t.path = Prefs.startFolder
        }
        keepTabs()
        reload()
        changed()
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

    private const val FRESH_MS = 15_000L
    private const val UNDO_MS = 6_000L
    private const val MAX_RESULTS = 500
}
