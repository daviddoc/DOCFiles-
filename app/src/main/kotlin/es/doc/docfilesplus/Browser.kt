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

    class Selection(val origin: String) {
        val items = LinkedHashMap<String, RemoteItem>()
    }

    /** Algo copiado o cortado, a la espera de que se pegue. */
    class Clip(val item: RemoteItem, val move: Boolean)

    /** Algo que se está copiando o moviendo. Los bytes cuentan también la relectura que comprueba lo subido. */
    enum class Kind { COPY, MOVE, ZIP, UNZIP }

    /** Un trabajo de los que enseñan su avance. [clip] es lo que se copia o se mueve. */
    class Moving(val kind: Kind, val name: String, val to: String, val clip: Clip? = null) {
        @Volatile var total = -1L
        @Volatile var done = 0L
        /** Lo que llevaba el grupo al empezar este elemento; -1 si aún no le toca. */
        @Volatile var from = -1L
        val percent get() = if (total <= 0) 0 else (done * 100 / total).toInt().coerceIn(0, 100)
    }

    class Snack(val text: String, val undo: (() -> Unit)?)
    /** Un comprimido que pide contraseña. */
    class Locked(val item: RemoteItem, val again: Boolean, val enter: Boolean = false)
    class Clash(val names: List<String>, val total: Int, val keepBoth: () -> Unit, val skip: () -> Unit, val cancel: () -> Unit)

    private val main = Handler(Looper.getMainLooper())
    private val listers = Executors.newFixedThreadPool(3)
    private val worker = Executors.newSingleThreadExecutor()

    /** Las copias van aparte: mientras una avanza se puede seguir abriendo y ordenando archivos. */
    private val mover = Executors.newSingleThreadExecutor { task ->
        Thread({ Rclone.useGroup(Rclone.COPIES); task.run() }, "copias")
    }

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

    private class Job(var text: String, val watch: Watch?, val copies: Boolean)

    private val jobs = ArrayList<Job>()
    val busy get() = jobs.lastOrNull()?.text

    /** Sin las copias, que tienen su propio icono. */
    val busyHere get() = jobs.lastOrNull { !it.copies }?.text

    /** Hay algo en marcha que se puede cancelar. */
    val canCancel get() = jobs.any { it.watch != null && !it.watch.cancelled }
    fun cancel() {
        jobs.mapNotNull { it.watch }.forEach { watch -> thread { watch.cancel() } }
        jobs.forEach { if (it.watch != null) it.text = "Cancelando…" }
        changed()
    }

    /** Las copias, paradas o a punto de parar. */
    var paused = false
        private set
    val waiting get() = counting?.waiting == true

    fun pauseMoving(on: Boolean) {
        paused = on
        jobs.filter { it.copies }.forEach { it.watch?.paused = on }
        changed()
    }

    // ---------- deshacer ----------

    private class Undo(val text: String, val run: () -> Unit)
    private val undos = ArrayDeque<Undo>()

    /** Lo último que se puede deshacer, aunque el aviso ya no se vea. Siempre en orden: lo más nuevo primero. */
    val lastUndo get() = undos.lastOrNull()?.text
    fun undoLast() { undos.removeLastOrNull()?.run?.invoke() }

    /** Enseña el aviso con «Deshacer» y lo guarda para después. */
    private fun undoable(text: String, run: () -> Unit): Snack {
        val undo = Undo(text, run)
        undos.addLast(undo)
        if (undos.size > MAX_UNDO) undos.removeFirst()
        return Snack(text) { if (undos.remove(undo)) run() }
    }

    /** Corta las copias, sin tocar lo que se esté abriendo o comprimiendo. */
    fun cancelMoving() {
        jobs.filter { it.copies }.forEach { job ->
            job.text = "Cancelando…"
            job.watch?.let { watch -> thread { watch.cancel() } }
        }
        changed()
    }

    /** La pantalla los muestra una vez y los borra. */
    val clips = ArrayList<Clip>()
    val moving = ArrayList<Moving>()

    /** Bytes por segundo de las copias en marcha. */
    var speed = 0L
        private set
    private var finished = 0L

    /** Lo que queda por copiar, o null si no hay nada en marcha. */
    val left: Long? get() = moving.sumOf { maxOf(it.total, 0) - it.done }.takeIf { moving.isNotEmpty() }
    val percent: Int? get() {
        if (moving.isEmpty()) return null
        val total = finished + moving.sumOf { maxOf(it.total, 0) }
        return if (total <= 0) 0 else ((finished + moving.sumOf { it.done }) * 100 / total).toInt().coerceIn(0, 100)
    }

    var snack: Snack? = null
    var clash: Clash? = null
    var locked: Locked? = null
    var alert: Pair<String, String>? = null

    var onChange: (() -> Unit)? = null
    private fun changed() { onChange?.invoke() }

    /** Solo ha avanzado la copia: no hace falta volver a pintar la pantalla. */
    var onProgress: (() -> Unit)? = null

    /** Al arrancar se va siempre a la carpeta de inicio: si no está abierta, vuelve a ella la primera pestaña. */
    fun start(again: Boolean = false) {
        if (started && !again) return
        if (!started && Prefs.underway.isNotEmpty()) {
            alert = "Una copia se quedó a medias" to "La app se cerró mientras copiaba o movía:\n\n${Prefs.underway}\n\n" +
                "Los originales solo se quitan cuando la copia está entera y comprobada. Si era una carpeta, mira en el destino: puede estar incompleta."
            Prefs.underway = ""
        }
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
        val query = filter?.let(::Query)
        return lists[path]?.second.orEmpty()
            .filter { it.path !in leaving && (Prefs.showHidden || !it.name.startsWith(".")) && (query == null || query.matches(it)) }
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
        if (selection?.origin != to) selection = null
        closeFilter()
        if (!Disks.isArchive(to)) Prefs.visited(to)
        keepTabs()
        reload(force = false)
        changed()
    }

    fun up() {
        val archive = Disks.archives[Paths.place(path)]
        if (!Paths.isRoot(path)) go(Paths.parent(path)) else if (archive != null) go(Paths.parent(archive.origin.path))
    }

    /** Tecla Atrás. Devuelve false si no queda nada que deshacer y la app puede cerrarse. */
    fun back(): Boolean {
        when {
            filter != null -> closeFilter()
            selection != null -> selection = null
            tab.back.isNotEmpty() -> go(tab.back.removeLast(), remember = false)
            else -> return false
        }
        changed()
        return true
    }

    // ---------- pestañas ----------

    fun show(index: Int) {
        if (index !in tabs.indices) return
        current = index
        if (selection?.origin != path) selection = null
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

    private fun keepTabs() = Prefs.setTabs(tabs.map { Disks.outside(it.path) })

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
        val query = Query(filter ?: return)
        if (query.isEmpty) {
            snack = Snack("Escribe un nombre o elige un dato para buscar", null)
            return changed()
        }
        stopSearch()
        val id = searchId
        val origin = path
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
                    val hits = items.filter { query.matches(it, Paths.parent(it.path).removePrefix(origin)) }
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

    /** Tirar de la lista: vuelve a leer la carpeta o a buscar. */
    fun refresh() { if (found != null) search() else reload() }

    // ---------- selección ----------

    fun toggle(item: RemoteItem) {
        val now = selection?.takeIf { it.origin == path } ?: Selection(path)
        if (now.items.remove(item.path) == null) now.items[item.path] = item
        selection = now.takeIf { it.items.isNotEmpty() }
        changed()
    }

    fun select(items: List<RemoteItem>) {
        selection = Selection(path).takeIf { items.isNotEmpty() }?.also { s ->
            items.forEach { s.items[it.path] = it }
        }
        changed()
    }

    /** Elige un grupo entero, o lo quita si ya lo estaba. */
    fun toggleAll(items: List<RemoteItem>) {
        val now = selection?.takeIf { it.origin == path } ?: Selection(path)
        if (items.all { it.path in now.items }) items.forEach { now.items.remove(it.path) } else items.forEach { now.items[it.path] = it }
        selection = now.takeIf { it.items.isNotEmpty() }
        changed()
    }

    fun clearSelection() {
        selection = null
        changed()
    }

    // ---------- copiar y pegar ----------

    /** Lo seleccionado pasa al icono de la cabecera. Devuelve lo que se acaba de añadir. */
    fun clip(move: Boolean): List<Clip> {
        val added = selection?.items?.values.orEmpty().map { Clip(it, move) }
        val paths = added.map { it.item.path }.toSet()
        clips.removeAll { it.item.path in paths }
        clips += added
        selection = null
        changed()
        return added
    }

    fun dropClips(which: List<Clip>) {
        clips.removeAll(which.toSet())
        changed()
    }

    /** Carpetas del historial que no están ya en una pestaña. */
    fun recent(): List<String> {
        val open = tabs.map { it.path }.toSet() + path
        return Prefs.history.filter { it !in open }.take(Prefs.stripHistory)
    }

    // ---------- operaciones ----------

    private fun <T> work(label: String, block: () -> T, done: (T) -> Unit) = watched(label, null, { block() }, done)

    /** Con [context], la operación puede ser larga: se puede cancelar y sigue aunque se salga de la app. */
    private fun <T> watched(
        label: String, context: Context?, block: (Watch) -> T, done: (T) -> Unit,
    ) = watched(label, context, worker, block, done)

    private fun <T> watched(
        label: String, context: Context?, on: java.util.concurrent.Executor, block: (Watch) -> T, done: (T) -> Unit,
    ) {
        val watch = Watch()
        if (on === mover) watch.paused = paused
        val job = Job(label, watch.takeIf { context != null }, on === mover)
        jobs += job
        if (context != null) {
            BusyService.start(context)
            if (on === worker) follow(job)
        }
        changed()
        on.execute {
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

    /** Pega [which] en [to]. Nunca sobrescribe. Lo que no se llegue a copiar vuelve al icono. */
    fun paste(context: Context, to: String, which: List<Clip> = clips.toList()) {
        if (Disks.isArchive(to)) {
            snack = Snack("Dentro de un comprimido no se puede pegar", null)
            return changed()
        }
        val inside = which.filter { it.item.isDir && Paths.inside(to, it.item.path) }
        if (inside.isNotEmpty()) {
            alert = "Destino no válido" to "«${inside[0].item.name}» no se puede pegar dentro de sí misma."
            return changed()
        }
        val list = which.filter { !(it.move && Paths.parent(it.item.path) == to) }
        if (list.isEmpty()) {
            if (which.isNotEmpty()) snack = Snack("Ya está en esta carpeta", null)
            return changed()
        }
        finishDeletion(context)
        clips.removeAll(list.toSet())
        listers.execute {
            val names = runCatching { Disks.names(to) }
            main.post {
                val taken = names.getOrElse {
                    clips.addAll(0, list)
                    alert = "No se ha podido leer el destino" to Session.explain(it)
                    return@post changed()
                }
                val same = list.filter { it.item.name.lowercase() in taken && Paths.parent(it.item.path) != to }.toSet()
                if (same.isEmpty()) transfer(context, list, to) else {
                    clash = Clash(same.map { it.item.name }, list.size, { transfer(context, list, to) }, { transfer(context, list - same, to) }, {
                        clips.addAll(0, list)
                        changed()
                    })
                    changed()
                }
            }
        }
    }

    /** Veces que pasa cada byte: SMB y FTP se releen para comprobarlos, y de un sitio remoto a otro se baja y se sube. */
    private fun passes(from: String, to: String): Int {
        if (Paths.place(from) == Paths.place(to)) return 1
        val save = if (Disks.isNet(to) && !Disks.hasTrash(to)) 2 else 1
        return if (Disks.isRemote(from) && Disks.isRemote(to)) 1 + save else save
    }

    private fun weigh(item: RemoteItem, watch: Watch): Long {
        watch.check()
        return if (item.isDir) Disks.list(item.path).sumOf { weigh(it, watch) } else maxOf(item.size, 0)
    }

    private fun transfer(context: Context, list: List<Clip>, to: String) {
        if (list.isEmpty()) return
        val app = context.applicationContext
        val clipOf = list.associateBy { Moving(if (it.move) Kind.MOVE else Kind.COPY, it.item.name, to, it) }
        val rows = clipOf.keys.toList()
        enqueue(rows)
        val verb = if (list.all { it.move }) "Moviendo" else "Copiando"
        watched("$verb ${count(list.size)}", context, mover, { watch ->
            // Primero el tamaño de todo, para que el porcentaje sea de verdad.
            for ((row, clip) in clipOf) {
                val item = clip.item
                val instant = clip.move && Paths.place(item.path) == Paths.place(to)
                row.total = if (instant) 0 else runCatching { weigh(item, watch) * passes(item.path, to) }.getOrDefault(0)
            }
            val taken = runCatching { Disks.names(to).toMutableSet() }
            val done = ArrayList<Pair<Clip, Done>>()
            val problems = ArrayList<String>()
            val back = ArrayList<Clip>()
            for ((row, clip) in clipOf) {
                val item = clip.item
                row.from = counted(watch)
                counting = watch
                if (watch.cancelled) back += clip else runCatching {
                    watch.check()
                    val names = taken.getOrThrow()
                    val target = Paths.join(to, Paths.free(item.name, item.isDir) { it.lowercase() in names })
                    if (clip.move) moveOne(app, item.path, item.isDir, target, watch) else copyOne(app, item.path, item.isDir, target, watch)
                    names += Paths.name(target).lowercase()
                    done += clip to Done(item, target)
                }.onFailure {
                    back += clip
                    if (it !is Cancelled) problems += "${item.name}: ${Session.explain(it)}"
                }
                main.post {
                    finished += maxOf(row.total, 0)
                    moving.remove(row)
                    noteMoving()
                    if (Paths.parent(item.path) == path || to == path) reload()
                    changed()
                }
            }
            counting = null
            Triple(done, problems, back)
        }) { (done, problems, back) ->
            // Si la operación entera ha fallado antes de empezar, no debe quedar nada en la lista.
            moving.removeAll(rows.toSet())
            noteMoving()
            clips.addAll(0, back)
            done.forEach { (clip, d) -> if (clip.move) followed(d.from.path, d.to) }
            refresh(list.map { Paths.parent(it.item.path) } + to)
            if (done.isNotEmpty()) {
                val word = if (done.all { it.first.move }) "Movido" else if (done.none { it.first.move }) "Copiado" else "Pegado"
                val text = "$word en ${Disks.label(to)}: ${count(done.size)}"
                val back = {
                    val (moved, copied) = done.partition { it.first.move }
                    if (moved.isNotEmpty()) undo(app, moved.map { it.second }, true)
                    if (copied.isNotEmpty()) undo(app, copied.map { it.second }, false)
                }
                // Sin papelera, deshacer una copia la borra para siempre: solo se ofrece en el momento.
                snack = if (Disks.hasTrash(to) || done.all { it.first.move }) undoable(text, back) else Snack(text, back)
            }
            if (back.isNotEmpty() && problems.isEmpty() && done.isEmpty()) snack = Snack("Cancelado. Lo que falta sigue en el icono de pegar", null)
            report(problems)
        }
    }

    /** Pone los trabajos en la cola que se ve en el icono de la cabecera. */
    private fun enqueue(rows: List<Moving>) {
        val first = moving.isEmpty()
        moving += rows
        if (first) {
            paused = false
            finished = 0
            speed = 0
            measure()
        }
        noteMoving()
    }

    /** Un trabajo que no es copiar ni mover, en la misma cola y con el mismo avance. */
    private fun <T> tracked(context: Context, label: String, row: Moving, block: (Watch) -> T, done: (T) -> Unit) {
        enqueue(listOf(row))
        watched(label, context, mover, { watch ->
            try {
                watch.check()
                row.from = counted(watch)
                counting = watch
                block(watch)
            } finally {
                counting = null
                main.post {
                    finished += maxOf(row.total, 0)
                    moving.remove(row)
                }
            }
        }, done)
    }

    /** Queda escrito lo que falta, por si Android cierra la app antes de acabar. */
    private fun noteMoving() {
        Prefs.underway = moving.filter { it.clip != null }.joinToString("\n") { "«${it.name}» en ${Disks.show(it.to)}" }
    }

    @Volatile private var counting: Watch? = null

    /** Lo que se escribe en el dispositivo lo cuenta la propia copia; lo que va por la red, el motor. */
    private fun counted(watch: Watch) = watch.bytes + watch.outside() + runCatching { Rclone.transferred(Rclone.COPIES) }.getOrDefault(0)

    /** Actualiza el avance y la velocidad mientras haya copias. */
    private fun measure() = thread(name = "avance") {
        var last = -1L
        var at = 0L
        var smooth = 0.0
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        while (running.get()) {
            Thread.sleep(500)
            val watch = counting
            val now = watch?.let(::counted) ?: -1
            val time = System.nanoTime()
            // Cada tanda empieza su propia cuenta: un salto atrás no es velocidad.
            if (now >= 0 && last in 0..now && at > 0) {
                val rate = (now - last) * 1e9 / (time - at)
                smooth = if (smooth == 0.0) rate else smooth * 0.7 + rate * 0.3
            }
            last = now
            at = time
            main.post {
                moving.lastOrNull { it.from >= 0 }?.let { row ->
                    if (now >= 0 && row.total > 0) row.done = minOf(maxOf(now - row.from, row.done), row.total)
                }
                speed = smooth.toLong()
                if (moving.isEmpty()) running.set(false) else onProgress?.invoke()
            }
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
            snack = undoable("Ahora se llama «$name»") { undo(app, listOf(Done(item, target)), true) }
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
            snack = undoable("Nombres cambiados: ${changes.size}") {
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
            val text = "Creado «${Paths.name(made.target)}»"
            snack = if (undo == null) Snack(text, null) else undoable(text, undo)
            if (!made.isDir) ready(place + made.target)
        }
    }

    /** Crea un archivo con lo que escriba [write], por ejemplo lo que hay en el portapapeles. */
    fun createFrom(context: Context, name: String, write: (File) -> Unit) {
        val app = context.applicationContext
        val folder = path
        finishDeletion(app)
        work("Creando…", {
            val temp = File(app.cacheDir, "temporal-${UUID.randomUUID()}").apply { mkdirs() }
            try {
                val taken = Disks.names(folder)
                val file = File(temp, Paths.free(name, false) { it.lowercase() in taken })
                write(file)
                val target = Paths.join(folder, file.name)
                Transfer.store(file, Disks.of(folder), Paths.raw(target), Watch())
                target
            } finally {
                temp.deleteRecursively()
            }
        }) { made(app, folder, it, false, "Creado") }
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
        val row = Moving(Kind.ZIP, "$name.${kind.extension}", folder)
        tracked(context, "Comprimiendo ${count(items.size)}", row, { watch ->
            val temp = File(app.cacheDir, "temporal-${UUID.randomUUID()}")
            // En el dispositivo se crea ya en su carpeta, para no escribirlo dos veces.
            val here = Disks.of(folder).file(Paths.raw(folder))
            val made = if (here != null) Parts.make(here) else File(temp, "hecho.${kind.extension}")
            try {
                row.total = items.sumOf { weigh(it, watch) * if (Disks.isRemote(it.path)) 2 else 1 }
                val sources = items.mapIndexed { i, item ->
                    Disks.of(item.path).file(Paths.raw(item.path)) ?: File(temp, "$i/${item.name}").also { file ->
                        clean(app, item.path)
                        file.parentFile!!.mkdirs()
                        Transfer.copy(Disks.of(item.path), Paths.raw(item.path), item.isDir, LocalDisk("temporal", "", file.parentFile!!), item.name, watch)
                    }
                }
                temp.mkdirs()
                Archives.create(kind, sources, made, password, watch)
                val taken = Disks.names(folder)
                val target = Paths.join(folder, Paths.free("$name.${kind.extension}", false) { it.lowercase() in taken })
                if (here == null) {
                    row.total = counted(watch) - row.from + made.length() * passes("${Disks.LOCAL}:", target)
                    Transfer.store(made, Disks.of(folder), Paths.raw(target), watch)
                } else if (!made.renameTo(File(here, Paths.name(target)))) {
                    throw EngineException("No se ha podido crear «${Paths.name(target)}»")
                }
                target
            } finally {
                Parts.drop(made)
                temp.deleteRecursively()
            }
        }) { target -> made(app, folder, target, false, "Creado") }
    }

    /** Entra en un comprimido como si fuera una carpeta. */
    fun enter(context: Context, item: RemoteItem, password: String? = null) {
        Disks.archives.values.firstOrNull { it.origin == item }?.let { return go("${it.id}:") }
        val app = context.applicationContext
        selection = null
        watched("Abriendo «${item.name}»", context, { watch ->
            val id = Disks.ARCHIVE + UUID.randomUUID().toString().take(8)
            val work = File(app.cacheDir, "temporal-$id")
            try {
                val disk = Disks.of(item.path)
                val archive = disk.file(Paths.raw(item.path)) ?: File(work, item.name).also {
                    work.mkdirs()
                    clean(app, item.path)
                    disk.fetch(Paths.raw(item.path), it, watch)
                }
                val rar = Archives.isRar(archive)
                val entries = if (rar) Engine.listRar(archive, password) else Archives.list(archive, password, watch)
                ArchiveDisk(id, item, archive, password, work, entries) { into, w ->
                    if ((if (rar) Engine.rarSize(archive, password) else Archives.size(archive, password)) > app.cacheDir.usableSpace - SPARE) throw Archives.SpaceException()
                    if (rar) Engine.extractRar(archive, into, password, w) else Archives.extract(archive, into, password, w)
                }
            } catch (e: BadPassword) {
                work.deleteRecursively()
                null
            } catch (e: Throwable) {
                work.deleteRecursively()
                throw e
            }
        }) { made ->
            if (made == null) {
                locked = Locked(item, password != null, enter = true)
            } else {
                forgetArchives(app)
                Disks.archives[made.id] = made
                go("${made.id}:")
            }
        }
    }

    /** Suelta los comprimidos a los que ya no lleva nada, con lo que se hubiera sacado de ellos. */
    private fun forgetArchives(context: Context) {
        val used = tabs.flatMap { it.back + it.path } + clips.map { it.item.path } + moving.mapNotNull { it.clip?.item?.path }
        val kept = HashSet<String>()
        fun keep(path: String) {
            val archive = Disks.archives[Paths.place(path)] ?: return
            if (kept.add(archive.id)) keep(archive.origin.path)
        }
        used.forEach(::keep)
        for (id in Disks.archives.keys.filter { it !in kept }) {
            Disks.archives.remove(id)
            lists.keys.filter { Paths.place(it) == id }.forEach(lists::remove)
            thread { File(context.cacheDir, "temporal-$id").deleteRecursively() }
        }
    }

    /** Saca lo seleccionado a la carpeta donde está el comprimido. */
    fun takeOut(context: Context) {
        val items = selection?.items?.values?.toList() ?: return
        selection = null
        paste(context, Disks.outside(path), items.map { Clip(it, false) })
    }

    fun takeOutAll(context: Context) {
        val archive = Disks.archives[Paths.place(path)] ?: return
        if (!Disks.isArchive(archive.origin.path)) return extract(context, archive.origin, archive.password)
        val all = runCatching { archive.list("") }.getOrDefault(emptyList())
        paste(context, Disks.outside(path), all.map { Clip(it, false) })
    }

    /** Extrae en la carpeta donde está. Si dentro hay más de un elemento, los pone en una carpeta. */
    fun extract(context: Context, item: RemoteItem, password: String? = null) {
        val app = context.applicationContext
        val folder = Paths.parent(item.path)
        finishDeletion(context)
        selection = null
        val row = Moving(Kind.UNZIP, item.name, folder)
        tracked(context, "Extrayendo «${item.name}»", row, block@{ watch ->
            val disk = Disks.of(folder)
            val temp = File(app.cacheDir, "temporal-${UUID.randomUUID()}").apply { mkdirs() }
            // En el dispositivo se extrae en la misma carpeta, para no copiarlo dos veces.
            val out = disk.file(Paths.raw(folder))?.let { Parts.make(it) } ?: File(temp, "salida")
            try {
                val archive = disk.file(Paths.raw(item.path)) ?: File(temp, item.name).also {
                    clean(app, item.path)
                    row.total = maxOf(item.size, 0)
                    disk.fetch(Paths.raw(item.path), it, watch)
                }
                val rar = Paths.extension(item.name) == "rar"
                val inflated = if (rar) Engine.rarSize(archive, password) else Archives.size(archive, password)
                row.total = if (inflated <= 0) 0 else counted(watch) - row.from + inflated * (1 + if (disk.file(Paths.raw(folder)) != null) 0 else passes("${Disks.LOCAL}:", folder))
                try {
                    if (rar) Engine.extractRar(archive, out, password, watch)
                    else Archives.extract(archive, out, password, watch)
                } catch (e: BadPassword) {
                    return@block null
                }
                val inside = out.listFiles().orEmpty()
                if (inside.isEmpty()) throw EngineException("No hay nada que extraer")
                val single = inside.singleOrNull()
                val whole = single ?: out
                val name = single?.name ?: Archives.baseName(item.name)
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
                Parts.drop(out)
                temp.deleteRecursively()
            }
        }) { result ->
            if (result == null) locked = Locked(item, password != null) else made(app, folder, result.first, result.second, "Extraído en")
        }
    }

    private fun made(context: Context, folder: String, target: String, isDir: Boolean, verb: String) {
        refresh(listOf(folder))
        val item = RemoteItem(Paths.name(target), target, isDir, 0, "")
        val back = { undo(context, listOf(Done(item, target)), false) }
        snack = if (Disks.hasTrash(target)) undoable("$verb «${item.name}»", back) else Snack("$verb «${item.name}»", back)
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
            gone.forEach { item -> Prefs.removed(item.path); clips.removeAll { Paths.inside(it.item.path, item.path) } }
            refresh(items.map { Paths.parent(it.path) })
            report(problems)
        }
    }

    /** Descarga la copia de trabajo de un archivo que no está en el dispositivo y la entrega lista para abrirse. */
    fun open(context: Context, target: String, ready: (WorkItem) -> Unit) {
        val app = context.applicationContext
        watched("Abriendo «${Paths.name(target)}»", context, { Work.open(app, target) }, ready)
    }

    /** Saca un archivo de un comprimido para abrirlo con otra app. */
    fun lend(context: Context, item: RemoteItem, ready: (File) -> Unit) {
        val file = File(context.applicationContext.cacheDir, "${WorkProvider.SHARE}/${UUID.randomUUID()}/0/${item.name}")
        watched("Abriendo «${item.name}»", context, { watch ->
            file.parentFile!!.mkdirs()
            Disks.of(item.path).fetch(Paths.raw(item.path), file, watch)
            file
        }, ready)
    }

    /** Prepara los archivos seleccionados para el menú Compartir. */
    fun share(context: Context, ready: (List<Pair<String, android.net.Uri>>) -> Unit) {
        val items = selection?.items?.values?.toList() ?: return
        val app = context.applicationContext
        val folder = File(app.cacheDir, "${WorkProvider.SHARE}/${UUID.randomUUID()}")
        fun result(files: Map<String, File>) = items.map { item ->
            item.name to (files[item.path]?.let(WorkProvider::share) ?: WorkProvider.disk(item.path))
        }
        if (items.none { Disks.isAway(it.path) }) return ready(result(emptyMap()))
        watched("Preparando ${count(items.size)}", context, { watch ->
            result(items.filter { Disks.isAway(it.path) }.mapIndexed { i, item ->
                val file = File(folder, "$i/${item.name}")
                file.parentFile!!.mkdirs()
                // Si hay cambios sin subir, se comparte lo que la persona acaba de escribir.
                val local = if (Disks.isRemote(item.path)) Work.unsent(app, item.path) else null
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
            fun sent() = runCatching { Rclone.transferred(Rclone.GROUP) }.getOrDefault(0)
            val before = sent()
            while (running.get()) {
                Thread.sleep(600)
                val bytes = (job.watch?.bytes ?: 0) + sent() - before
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
        for (i in clips.indices) {
            val c = clips[i]
            if (Paths.inside(c.item.path, from)) {
                val next = Paths.moved(c.item.path, from, to)
                clips[i] = Clip(c.item.copy(path = next, name = Paths.name(next)), c.move)
            }
        }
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
        clips.removeAll { Paths.place(it.item.path) == id }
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
    private const val MAX_UNDO = 50
    private const val SPARE = 100_000_000L
}
