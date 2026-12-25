package es.doc.docfilesplus

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.provider.Settings
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Pantalla principal: la carpeta, su barra lateral y la tira de acción rápida. */
class MainActivity : Activity() {
    private lateinit var root: FrameLayout
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var menuButton: android.widget.ImageButton
    private lateinit var upButton: View
    private lateinit var cancelButton: View
    private lateinit var topTabs: HorizontalScrollView
    private lateinit var bottomTabs: HorizontalScrollView
    private lateinit var progress: ProgressBar
    private lateinit var list: ListView
    private lateinit var notice: LinearLayout
    private lateinit var snackBar: LinearLayout
    private lateinit var strip: HorizontalScrollView
    private lateinit var bar: LinearLayout
    private lateinit var filterBar: LinearLayout
    private lateinit var filterText: EditText
    private var sidebar: View? = null
    private var sidebarHistory = false

    private val adapter = Rows()
    private var shownTab: Browser.Tab? = null
    private var shownPath = ""
    private var unsent = mapOf<String, SyncState>()
    private var drawn = HashMap<View, Any>()
    private var isResumedNow = false
    private var askedNotifications = false
    private var waitingOpen: Pair<String, Boolean>? = null
    private var shownQuestion: Session.Question? = null

    /** Lo que pide un acceso de la pantalla de inicio, hasta que la app está lista. */
    private var shortcut: Pair<String, Boolean>? = null

    private val mono by lazy { resources.getFont(R.font.dejavu_sans_mono) }
    private val dates = DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withZone(ZoneId.systemDefault())
    private val times = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault())
    private val workChanged = {
        val before = unsent.size
        readWork()
        // Al terminar una subida, el tamaño y la fecha de la lista ya no son los de antes.
        if (unsent.size < before) Browser.reload()
        render()
    }

    private fun dp(value: Int) = Ui.dp(this, value)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.load(this)
        build()
        if (savedInstanceState == null) readShortcut(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readShortcut(intent)
        render()
    }

    private fun readShortcut(intent: Intent) {
        val path = intent.getStringExtra(EXTRA_PATH) ?: return
        shortcut = path to intent.getBooleanExtra(EXTRA_FOLDER, false)
    }

    override fun onStart() {
        super.onStart()
        Session.onChange = ::render
        Browser.onChange = ::render
        Work.listeners.add(workChanged)
        readWork()
        Disks.refresh(this)
        Browser.start()
        Session.start(this)
        Browser.reload(force = false)
        render()
    }

    override fun onStop() {
        Browser.finishDeletion(this)
        Session.onChange = null
        Browser.onChange = null
        Work.listeners.remove(workChanged)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        isResumedNow = true
        render()
    }

    override fun onPause() {
        isResumedNow = false
        super.onPause()
    }

    private fun readWork() {
        unsent = Work.store(this).list()
            .filter { it.state != SyncState.SYNCED && it.state != SyncState.CONFLICT }
            .associate { it.full() to it.state }
    }

    // ---------- construcción ----------

    private fun build() {
        fun row(height: Int) = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(height)
            setBackgroundColor(Ui.SURFACE)
        }
        val square = LinearLayout.LayoutParams(dp(52), dp(52))

        title = Ui.text(this, "", 17f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
        subtitle = Ui.text(this, "", 13f, Ui.DIM).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        menuButton = Ui.button(this, R.drawable.ic_menu, "Barra lateral") {
            if (inSelection()) Browser.clearSelection() else openSidebar()
        }
        upButton = Ui.button(this, R.drawable.ic_up, "Subir una carpeta") { Browser.up() }
        cancelButton = Ui.chip(this, "Cancelar", 0) { Browser.cancel() }
        val top = row(56).apply {
            addView(menuButton, square)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(4), dp(4), dp(4))
                addView(title)
                addView(subtitle)
                setOnClickListener { if (inSelection()) selectionMenu(it) }
            }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            addView(cancelButton, LinearLayout.LayoutParams(Ui.WRAP, dp(40)))
            addView(upButton, LinearLayout.LayoutParams(dp(52), dp(52)))
        }
        fun scroller() = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            setBackgroundColor(Ui.SURFACE)
        }
        topTabs = scroller()
        bottomTabs = scroller()
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Ui.ACCENT)
        }
        list = ListView(this).apply {
            divider = null
            adapter = this@MainActivity.adapter
            isFastScrollEnabled = true
        }
        notice = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
        }
        val pages = SwipeLayout(this) { right ->
            when {
                !right -> Browser.show(Browser.current + 1)
                Browser.current > 0 -> Browser.show(Browser.current - 1)
                else -> openSidebar()
            }
        }.apply {
            addView(list)
            addView(notice)
        }
        snackBar = row(52).apply {
            setBackgroundColor(Color.parseColor("#3F3F46"))
            setPadding(dp(16), 0, dp(6), 0)
            visibility = View.GONE
        }
        strip = scroller().apply { isFillViewport = false }
        bar = row(56)
        filterText = EditText(this).apply {
            hint = "Filtrar esta carpeta"
            textSize = 16f
            isSingleLine = true
            background = null
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.DIM)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable) = Browser.setFilter(s.toString())
            })
            setOnEditorActionListener { _, _, event ->
                // Un teclado físico avisa al pulsar y al soltar: se atiende solo una vez.
                if (event == null || event.action == android.view.KeyEvent.ACTION_DOWN) search()
                true
            }
        }
        filterBar = row(56).apply {
            addView(Ui.button(context, R.drawable.ic_close, "Cerrar el filtro") { Browser.closeFilter() }, square)
            addView(filterText, LinearLayout.LayoutParams(0, Ui.MATCH, 1f))
            addView(Ui.button(context, R.drawable.ic_enter, "Buscar en las subcarpetas") { search() }, square)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BACKGROUND)
            for (v in listOf(top, topTabs)) addView(v, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
            addView(progress, LinearLayout.LayoutParams(Ui.MATCH, dp(3)))
            addView(pages, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
            for (v in listOf(snackBar, strip, bottomTabs, bar, filterBar)) addView(v, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
        }
        root = FrameLayout(this).apply { addView(column) }
        setContentView(root)
    }

    private fun search() {
        hideKeyboard()
        Browser.search()
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(filterText.windowToken, 0)
    }

    // ---------- pintar ----------

    /** La selección se ve y se cambia donde se hizo; en otro sitio, solo se lleva para pegarla. */
    private fun inSelection() = Browser.selection?.origin == Browser.path

    /** ¿Se puede leer esta carpeta? OneDrive necesita la sesión, y el dispositivo, el permiso. */
    private fun isReady(path: String) =
        if (Disks.isCloud(path)) Session.connected else if (Disks.isNet(path)) Session.started && Disks.find(path) != null else Disks.find(path) != null && Disks.hasAccess(this)

    private fun render() {
        if (isDestroyed) return
        // Mientras se inicia sesión en una nube, la pantalla explica qué hacer.
        val connected = isReady(Browser.path) && !Session.connecting
        val s = Browser.selection.takeIf { inSelection() }
        val items = if (connected) Browser.visible() else emptyList()

        renderTop(connected, s, items)
        subtitle.visibility = if (subtitle.text.isEmpty()) View.GONE else View.VISIBLE
        renderTabs(connected)
        renderList(connected, items)
        renderStrip(connected)
        renderBar(connected, s)
        renderSnack()
        cancelButton.visibility = if (Browser.canCancel) View.VISIBLE else View.GONE
        if (sidebar != null) fillSidebar()
        val busy = Session.busy != null || Session.connecting || Browser.busy != null || Browser.isLoading || Browser.searching
        progress.visibility = if (busy) View.VISIBLE else View.INVISIBLE

        Session.authUrl?.takeIf { isResumedNow }?.let {
            Session.authUrlOpened()
            openBrowser(it)
        }
        Session.question?.let(::showQuestion)
        Session.message?.let { (heading, text) ->
            Session.message = null
            show(heading, text)
        }
        Browser.alert?.let { (heading, text) ->
            Browser.alert = null
            show(heading, text)
        }
        Browser.clash?.let {
            Browser.clash = null
            showClash(it)
        }
        Browser.locked?.let {
            Browser.locked = null
            askPassword(it)
        }
        shortcut?.takeIf { isResumedNow && isReady(it.first) }?.let { (path, isDir) ->
            shortcut = null
            if (isDir) Browser.go(path) else openFile(path)
        }
    }

    private fun renderTop(connected: Boolean, s: Browser.Selection?, items: List<RemoteItem>) {
        menuButton.setImageResource(if (s != null) R.drawable.ic_close else R.drawable.ic_menu)
        menuButton.contentDescription = if (s != null) "Quitar la selección" else "Barra lateral"
        upButton.visibility = if (!Paths.isRoot(Browser.path)) View.VISIBLE else View.INVISIBLE
        if (s != null) {
            val chosen = s.items.values
            title.text = if (chosen.size == 1) "1 seleccionado  ▾" else "${chosen.size} seleccionados  ▾"
            val files = chosen.filter { !it.isDir }
            subtitle.text = if (files.isEmpty()) "Toca para elegir por tipo" else size(files.sumOf { it.size })
            return
        }
        title.text = Disks.label(Browser.path)
        val folders = items.count { it.isDir }
        subtitle.text = Browser.busy ?: when {
            !connected -> ""
            Browser.searching -> "${items.size} encontrados, buscando…"
            Browser.found != null -> "${items.size} encontrados"
            Browser.isKnown -> plural(folders, "carpeta") + ", " + plural(items.size - folders, "archivo")
            else -> ""
        }
    }

    private fun plural(n: Int, word: String) = "$n $word" + if (n == 1) "" else "s"

    private fun renderTabs(connected: Boolean) {
        val place = Prefs.tabsPlace
        val hide = Browser.filter != null
        topTabs.visibility = if (place == Prefs.TabsPlace.TOP) View.VISIBLE else View.GONE
        bottomTabs.visibility = if (!hide && place == Prefs.TabsPlace.BOTTOM) View.VISIBLE else View.GONE
        val host = if (place == Prefs.TabsPlace.TOP) topTabs else bottomTabs
        if (host.visibility != View.VISIBLE || !redraw(host, Browser.tabs.map { it.path } to Browser.current)) return
        val row = LinearLayout(this)
        var active: View? = null
        Browser.tabs.forEachIndexed { i, tab ->
            val on = i == Browser.current
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = Ui.ripple(0)
                val mark = View(context).apply { setBackgroundColor(if (on) Ui.ACCENT else Color.TRANSPARENT) }
                val name = Ui.text(context, Disks.label(tab.path), 15f, if (on) Ui.TEXT else Ui.DIM).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    maxWidth = dp(190)
                    minWidth = dp(96)
                    setPadding(dp(14), 0, dp(14), 0)
                }
                val markSize = LinearLayout.LayoutParams(Ui.MATCH, dp(3))
                if (host === bottomTabs) addView(mark, markSize)
                addView(name, LinearLayout.LayoutParams(Ui.MATCH, dp(43)))
                if (host === topTabs) addView(mark, markSize)
                setOnClickListener { Browser.show(i) }
                setOnLongClickListener { tabMenu(it, i); true }
            }
            if (on) active = cell
            row.addView(cell, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP, 1f))
        }
        host.removeAllViews()
        host.addView(row, ViewGroup.LayoutParams(Ui.WRAP, Ui.WRAP))
        active?.let { view -> host.post { host.smoothScrollTo(view.left - (host.width - view.width) / 2, 0) } }
    }

    private fun renderList(connected: Boolean, items: List<RemoteItem>) {
        val tab = Browser.tab
        val moved = tab !== shownTab || tab.path != shownPath
        if (moved) {
            val first = list.getChildAt(0)
            if (first != null) shownTab?.scroll?.put(shownPath, list.firstVisiblePosition to first.top)
        }
        adapter.show(items)
        if (moved && Browser.isKnown) {
            shownTab = tab
            shownPath = tab.path
            val (first, top) = tab.scroll[tab.path] ?: (0 to 0)
            list.setSelectionFromTop(first, top)
        }

        val message: Pair<String, Pair<String, () -> Unit>?>? = when {
            Session.connecting ->
                "Inicia sesión en el navegador y vuelve aquí.\n\nSi te piden la aprobación de un administrador, vuelve y pulsa Cancelar." to
                    ("Cancelar" to { Session.cancelConnect() })
            Disks.find(Browser.path) == null -> "Ese almacenamiento no está conectado" to ("Ir a la carpeta de inicio" to { Browser.go(Prefs.startFolder) })
            !Disks.isRemote(Browser.path) && !connected ->
                "Para ver los archivos de este dispositivo, Android pide que se lo permitas a DOCFiles+." to ("Dar permiso" to ::askAccess)
            !connected && Session.busy != null -> null
            Disks.isRemote(Browser.path) && !Session.started -> "El motor no ha arrancado" to ("Reintentar" to { Session.start(this) })
            !connected -> "Conecta tu OneDrive para empezar" to ("Conectar" to { Session.connect(this) })
            items.isNotEmpty() -> null
            Browser.error != null -> "No se ha podido leer la carpeta.\n\n${Browser.error}" to ("Reintentar" to { Browser.reload() })
            Browser.searching || !Browser.isKnown -> null
            Browser.found != null -> "No se ha encontrado nada, tampoco en las subcarpetas" to null
            !Browser.filter.isNullOrBlank() -> "Nada coincide en esta carpeta" to ("Buscar en las subcarpetas" to ::search)
            else -> "Carpeta vacía" to null
        }
        notice.visibility = if (message == null) View.GONE else View.VISIBLE
        if (message == null || !redraw(notice, message.first to message.second?.first)) return
        notice.removeAllViews()
        notice.addView(Ui.text(this, message.first, 16f, Ui.DIM).apply { gravity = Gravity.CENTER })
        message.second?.let { (label, action) ->
            notice.addView(Ui.chip(this, label, 0, Ui.ACCENT, action).apply {
                layoutParams = LinearLayout.LayoutParams(Ui.WRAP, dp(48)).apply { topMargin = dp(20) }
            })
        }
    }

    private fun renderStrip(connected: Boolean) {
        val s = Browser.selection
        strip.visibility = if (connected && s != null) View.VISIBLE else View.GONE
        if (s == null || !connected) return
        val here = inSelection()
        val targets = if (here) Browser.destinations() else emptyList()
        if (!redraw(strip, listOf(here, s.move, s.items.size, targets))) return
        val row = LinearLayout(this).apply { setPadding(dp(10), dp(8), dp(2), dp(8)) }
        val group = LinearLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#52525B"))
            }
            layoutParams = LinearLayout.LayoutParams(Ui.WRAP, dp(46)).apply { marginEnd = dp(8) }
        }
        for ((label, move) in listOf("Copiar a" to false, "Mover a" to true)) {
            group.addView(Ui.text(this, label, 15f, if (s.move == move) Ui.BACKGROUND else Ui.DIM).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), 0, dp(12), 0)
                background = Ui.ripple(if (s.move == move) Ui.TEXT else 0, dp(10).toFloat())
                setOnClickListener { Browser.setMove(move) }
            }, LinearLayout.LayoutParams(Ui.WRAP, Ui.MATCH))
        }
        if (!here) {
            row.addView(Ui.chip(this, "Pegar ${s.items.size} aquí", 0, Ui.ACCENT) { Browser.paste(this, Browser.path) })
            row.addView(group)
            row.addView(Ui.chip(this, "Soltar", R.drawable.ic_close) { Browser.clearSelection() })
        } else {
            val one = s.items.values.singleOrNull()
            if (one != null && !one.isDir && Archives.canExtract(one.name)) {
                row.addView(Ui.chip(this, "Extraer aquí", 0, Ui.ACCENT) { Browser.extract(this, one) })
            }
            row.addView(group)
            for ((kind, path) in targets) {
                val icon = when (kind) {
                    "tab" -> R.drawable.ic_tab
                    "history" -> R.drawable.ic_history
                    else -> R.drawable.ic_star
                }
                row.addView(Ui.chip(this, clearLabel(path, targets.map { it.second }), icon) { askDestination(path) })
            }
        }
        strip.removeAllViews()
        strip.addView(row)
        strip.scrollTo(0, 0)
    }

    /** Si dos carpetas se llaman igual, se añade la de arriba para distinguirlas. */
    private fun clearLabel(path: String, others: List<String>): String {
        val name = Disks.label(path)
        val repeated = others.any { it != path && Disks.label(it).equals(name, true) }
        return if (repeated) "$name (${Disks.label(Paths.parent(path))})" else name
    }

    private fun askDestination(path: String) {
        val s = Browser.selection ?: return
        AlertDialog.Builder(this)
            .setTitle(Disks.label(path))
            .setMessage("${Disks.show(path)}\n\n${Browser.count(s.items.size)}")
            .setPositiveButton(if (s.move) "Mover" else "Copiar") { _, _ -> Browser.paste(this, path) }
            .setNeutralButton("Buscar") { _, _ ->
                // Si ya es una pestaña, se va a ella; si no, se abre en esta y Atrás devuelve aquí.
                val index = Browser.tabs.indexOfFirst { it.path == path }
                if (index >= 0) Browser.show(index) else Browser.go(path)
                Browser.openFilter()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun renderBar(connected: Boolean, s: Browser.Selection?) {
        val filter = Browser.filter
        filterBar.visibility = if (connected && filter != null) View.VISIBLE else View.GONE
        bar.visibility = if (connected && filter == null || connected && s != null) View.VISIBLE else View.GONE
        if (filter == null) {
            if (filterText.isFocused) {
                hideKeyboard()
                filterText.clearFocus()
            }
            if (filterText.text.isNotEmpty()) filterText.setText("")
        } else if (redraw(filterBar, Browser.tab to Browser.path) || !filterText.isFocused && filter.isEmpty()) {
            filterText.requestFocus()
            filterText.post {
                getSystemService(InputMethodManager::class.java).showSoftInput(filterText, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        if (filter == null) drawn.remove(filterBar)
        val one = s?.items?.values?.singleOrNull()
        val allPinned = s != null && s.items.values.all(Browser::isPinned)
        val anyFolder = s != null && s.items.values.any { it.isDir }
        if (!redraw(bar, listOf(s != null, one != null, allPinned, anyFolder, Browser.found == null))) return
        bar.removeAllViews()
        fun add(icon: Int, label: String, enabled: Boolean = true, action: (View) -> Unit) {
            bar.addView(Ui.button(this, icon, label, action).apply {
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.35f
            }, LinearLayout.LayoutParams(0, dp(52), 1f))
        }
        if (s == null) {
            add(R.drawable.ic_plus, "Crear") { askNew() }
            add(R.drawable.ic_filter, "Filtrar y buscar") { Browser.openFilter() }
            add(R.drawable.ic_sort, "Ordenar") { sortMenu(it) }
            add(R.drawable.ic_all, "Seleccionar todo") { Browser.select(Browser.visible()) }
            add(R.drawable.ic_more, "Más opciones") { folderMenu(it) }
        } else {
            add(R.drawable.ic_rename, "Cambiar el nombre") {
                val items = selected()
                if (items.size == 1) askRename(items[0]) else renameMany(items)
            }
            add(R.drawable.ic_share, "Compartir", !anyFolder) { share() }
            add(R.drawable.ic_pin, if (allPinned) "Dejar de fijar" else "Fijar arriba", Browser.found == null) {
                Prefs.setPinned(Browser.path, selected().map { it.name }, !selected().all(Browser::isPinned))
                Browser.clearSelection()
            }
            add(R.drawable.ic_more, "Más opciones") { itemMenu(it) }
            add(R.drawable.ic_delete, "Borrar") { askDelete() }
        }
    }

    private fun renderSnack() {
        val snack = Browser.snack ?: return
        Browser.snack = null
        snackBar.removeAllViews()
        snackBar.addView(Ui.text(this, snack.text, 15f).apply { maxLines = 2 }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        snack.undo?.let { undo ->
            snackBar.addView(Ui.chip(this, "Deshacer", 0) {
                snackBar.visibility = View.GONE
                undo()
            })
        }
        snackBar.visibility = View.VISIBLE
        snackBar.removeCallbacks(hideSnack)
        snackBar.postDelayed(hideSnack, if (snack.undo != null) 6000 else 3000)
    }

    private val hideSnack = Runnable { snackBar.visibility = View.GONE }

    /** Evita rehacer una parte de la pantalla si lo que enseña no ha cambiado. */
    private fun redraw(view: View, key: Any): Boolean = drawn.put(view, key) != key

    // ---------- lista ----------

    private inner class Rows : BaseAdapter() {
        private var items = emptyList<RemoteItem>()
        private var selected = emptySet<String>()

        fun show(next: List<RemoteItem>) {
            items = next
            selected = Browser.selection?.items?.keys?.toSet().orEmpty()
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: create()
            val row = view.tag as Row
            val item = items[position]
            val on = item.path in selected
            val pinned = Browser.isPinned(item)
            row.item = item
            row.kind.show(item, on)
            row.name.text = item.name
            row.name.textSize = Prefs.textSize.toFloat()
            val state = unsent[item.path]
            val note = when {
                state == SyncState.UPLOADING -> "Subiendo"
                state != null -> "Sin subir"
                Browser.found != null -> Disks.show(Paths.parent(item.path))
                item.link.isNotEmpty() -> "Documento de Google"
                pinned -> "Fijado"
                else -> ""
            }
            row.note.text = note
            row.note.setTextColor(if (state != null) Ui.WARN else Ui.DIM)
            row.note.visibility = if (note.isEmpty()) View.GONE else View.VISIBLE
            row.size.text = if (item.isDir) "" else size(item.size)
            row.size.visibility = if (item.isDir) View.GONE else View.VISIBLE
            row.date.text = moment(item, dates)
            view.setBackgroundColor(if (on) Ui.SELECTED else if (position % 2 == 1) Ui.ODD else Ui.BACKGROUND)
            // Una línea separa lo fijado del resto.
            row.line.visibility = if (pinned && !(items.getOrNull(position + 1)?.let(Browser::isPinned) ?: true)) View.VISIBLE else View.GONE
            return view
        }

        private fun create(): View {
            val row = Row()
            val context = this@MainActivity
            row.kind = KindView(context).apply {
                background = Ui.ripple(0)
                setOnClickListener { Browser.toggle(row.item) }
            }
            row.name = Ui.text(context, "", 15f).apply { typeface = mono }
            row.note = Ui.text(context, "", 12.5f, Ui.DIM)
            row.size = Ui.text(context, "", 13f, Ui.DIM).apply { typeface = mono; gravity = Gravity.END }
            row.date = Ui.text(context, "", 12f, Color.parseColor("#7C7C86")).apply { gravity = Gravity.END }
            row.line = View(context).apply { setBackgroundColor(Color.parseColor("#52525B")) }
            val names = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(row.name)
                addView(row.note)
            }
            val facts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
                addView(row.size)
                addView(row.date)
            }
            val body = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(58)
                setPadding(dp(2), dp(7), dp(12), dp(7))
                background = Ui.ripple(0)
                addView(names, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
                addView(facts, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { marginStart = dp(10) })
                setOnClickListener { activate(row.item) }
                setOnLongClickListener { Browser.toggle(row.item); true }
            }
            val content = LinearLayout(context).apply {
                addView(row.kind, LinearLayout.LayoutParams(dp(58), Ui.MATCH))
                addView(body, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            }
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(content, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
                addView(row.line, LinearLayout.LayoutParams(Ui.MATCH, dp(2)))
                tag = row
            }
        }
    }

    private class Row {
        lateinit var item: RemoteItem
        lateinit var kind: KindView
        lateinit var name: TextView
        lateinit var note: TextView
        lateinit var size: TextView
        lateinit var date: TextView
        lateinit var line: View
    }

    private fun size(bytes: Long) = if (bytes < 0) "" else Formatter.formatShortFileSize(this, bytes)
    private fun moment(item: RemoteItem, format: DateTimeFormatter) =
        runCatching { format.format(Instant.parse(item.modified)) }.getOrDefault("")

    private fun activate(item: RemoteItem) {
        if (item.isDir) return Browser.go(item.path)
        if (item.link.isNotEmpty()) {
            // Un documento de Google no es un archivo: lo abre su app o, si no está, el navegador.
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.link)))
            } catch (e: ActivityNotFoundException) {
                show("No hay con qué abrirlo", "Es un documento de Google. Instala su app o un navegador.")
            }
            return
        }
        if (Archives.canExtract(item.name)) {
            AlertDialog.Builder(this).setTitle(item.name)
                .setItems(arrayOf("Extraer aquí", "Abrir con otra app")) { _, which ->
                    if (which == 0) Browser.extract(this, item) else openFile(item.path)
                }.show()
            return
        }
        if (item.size < BIG_FILE || !Disks.isRemote(item.path)) return openFile(item.path)
        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setMessage("Ocupa ${size(item.size)}. Para abrirlo hay que descargarlo entero.")
            .setPositiveButton("Descargar y abrir") { _, _ -> openFile(item.path) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun openFile(path: String, choose: Boolean = false) {
        if (!Disks.isRemote(path)) {
            try {
                Work.openLocal(this, path, choose)
            } catch (e: ActivityNotFoundException) {
                show("No hay con qué abrirlo", "Instala una app que abra este tipo de archivo.")
            }
            return
        }
        // Sin este permiso la app sube igual, pero no puede avisar en la barra de Android.
        if (Work.canEdit(path) && Build.VERSION.SDK_INT >= 33 && !askedNotifications &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askedNotifications = true
            waitingOpen = path to choose
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            return
        }
        Browser.open(this, path) { work ->
            // Si la persona ha salido mientras se preparaba, no se abre nada por sorpresa.
            if (!isResumedNow) return@open
            try {
                Work.openEditor(this, work, choose)
            } catch (e: ActivityNotFoundException) {
                show("No hay con qué abrirlo", "Instala una app que abra este tipo de archivo.")
            }
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        if (code == 2) return Browser.reload()
        val next = waitingOpen ?: return
        waitingOpen = null
        // El resultado llega antes que onResume, y para abrir otra app hay que estar en pantalla.
        root.post { openFile(next.first, next.second) }
    }

    // ---------- menús ----------

    private fun selected() = Browser.selection?.items?.values?.toList().orEmpty()

    private fun menu(anchor: View, vararg options: Pair<String, () -> Unit>?) {
        val shown = options.filterNotNull()
        PopupMenu(this, anchor, Gravity.END).apply {
            shown.forEachIndexed { i, option -> menu.add(0, i, i, option.first) }
            setOnMenuItemClickListener { shown[it.itemId].second(); true }
            show()
        }
    }

    private fun sortMenu(anchor: View) {
        fun option(sort: Prefs.Sort, label: String, up: String, down: String) =
            (if (Prefs.sort == sort) "✓ $label (${if (Prefs.ascending) up else down})" else label) to {
                Prefs.setSort(sort)
                render()
            }
        menu(
            anchor,
            option(Prefs.Sort.NAME, "Nombre", "A a Z", "Z a A"),
            option(Prefs.Sort.DATE, "Fecha", "antiguos primero", "recientes primero"),
            option(Prefs.Sort.SIZE, "Tamaño", "menor primero", "mayor primero"),
            option(Prefs.Sort.TYPE, "Tipo", "A a Z", "Z a A"),
            (if (Prefs.foldersFirst) "✓ Carpetas primero" else "Carpetas primero") to {
                Prefs.foldersFirst = !Prefs.foldersFirst
                Prefs.save()
                render()
            },
        )
    }

    private fun folderMenu(anchor: View) {
        val path = Browser.path
        menu(
            anchor,
            "Actualizar" to { Browser.reload() },
            "Pestaña nueva" to { Browser.addTab() },
            (if (path in Prefs.favorites) "Quitar de favoritos" else "Añadir a favoritos") to {
                Prefs.toggleFavorite(path)
                render()
            },
            if (path == Prefs.startFolder) null else "Abrir la app siempre aquí" to {
                Prefs.setStart(path)
                Browser.snack = Browser.Snack("La app se abrirá en «${Disks.label(path)}»", null)
                render()
            },
            "Ajustes" to { startActivity(Intent(this, SettingsActivity::class.java)) },
        )
    }

    private fun itemMenu(anchor: View) {
        val items = selected()
        val one = items.singleOrNull()
        val folders = items.filter { it.isDir }
        menu(
            anchor,
            if (one == null || one.isDir) null else "Abrir con…" to { openFile(one.path, choose = true) },
            if (Browser.found != null) null else "Comprimir…" to { askCompress(items) },
            if (one == null || !one.isDir) null else "Abrir en otra pestaña" to {
                Browser.clearSelection()
                Browser.addTab(one.path)
            },
            if (folders.isEmpty() || folders.size != items.size) null else "Añadir a favoritos" to {
                folders.filter { it.path !in Prefs.favorites }.forEach { Prefs.toggleFavorite(it.path) }
                Browser.clearSelection()
            },
            if (one == null) null else "Añadir a la pantalla de inicio" to { addShortcut(one) },
            "Copiar ruta" to {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("Ruta", items.joinToString("\n") { Disks.find(it.path)?.file(Paths.raw(it.path))?.path ?: Disks.show(it.path) }))
                Browser.snack = Browser.Snack("Ruta copiada", null)
                render()
            },
            "Propiedades" to { properties(items) },
        )
    }

    private fun selectionMenu(anchor: View) {
        val items = Browser.visible()
        val chosen = Browser.selection?.items?.keys.orEmpty()
        val at = items.indices.filter { items[it].path in chosen }
        val kinds = selected().filter { !it.isDir }.map { Paths.extension(it.name) }.toSet()
        menu(
            anchor,
            "Todo" to { Browser.select(items) },
            "Ninguno" to { Browser.clearSelection() },
            "Invertir" to { Browser.select(items.filter { it.path !in chosen }) },
            if (at.size < 2) null else "Entre el primero y el último" to { Browser.select(items.subList(at.first(), at.last() + 1)) },
            "Solo archivos" to { Browser.select(items.filter { !it.isDir }) },
            "Solo carpetas" to { Browser.select(items.filter { it.isDir }) },
            if (kinds.isEmpty()) null else "Misma extensión" to {
                Browser.select(items.filter { !it.isDir && Paths.extension(it.name) in kinds })
            },
        )
    }

    /** En SMB y FTP no hay papelera, así que se pregunta antes. */
    private fun askDelete() {
        val items = selected()
        if (items.all { Disks.hasTrash(it.path) }) return Browser.delete(this)
        val place = Disks.find(items[0].path)?.label
        AlertDialog.Builder(this)
            .setTitle("¿Borrar para siempre?")
            .setMessage(items.take(6).joinToString("\n") { "«${it.name}»" } + (if (items.size > 6) "\ny ${items.size - 6} más" else "") +
                "\n\n$place no tiene papelera: no se podrá recuperar.")
            .setPositiveButton("Borrar") { _, _ -> Browser.delete(this) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun askCompress(items: List<RemoteItem>) {
        val name = EditText(this).apply {
            setText(items.singleOrNull()?.let { if (it.isDir) it.name else it.name.substringBeforeLast('.') } ?: Disks.label(Browser.path))
            isSingleLine = true
            typeface = mono
            hint = "Nombre"
        }
        val kind = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            Archives.Kind.entries.forEachIndexed { i, k -> addView(RadioButton(context).apply { id = i + 1; text = k.name.let { if (it == "SEVEN") "7Z" else it }; setPadding(0, 0, dp(24), 0) }) }
            check(1)
        }
        val password = passwordField("Contraseña (opcional)")
        val dialog = AlertDialog.Builder(this).setTitle("Comprimir ${Browser.count(items.size)}")
            .setView(form(name, kind, password))
            .setPositiveButton("Comprimir", null).setNegativeButton("Cancelar", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val typed = name.text.toString().trim()
                val problem = Paths.problem(typed)
                if (problem != null) {
                    name.error = problem
                } else {
                    dialog.dismiss()
                    Browser.compress(this, typed, Archives.Kind.entries[kind.checkedRadioButtonId - 1], password.text.toString().ifEmpty { null })
                }
            }
        }
        dialog.show()
    }

    private fun askPassword(locked: Browser.Locked) {
        val field = passwordField("Contraseña")
        AlertDialog.Builder(this)
            .setTitle(locked.item.name)
            .setMessage(if (locked.again) "La contraseña no es correcta. Prueba otra vez." else "Está protegido con contraseña.")
            .setView(form(field))
            .setPositiveButton("Extraer") { _, _ -> Browser.extract(this, locked.item, field.text.toString().ifEmpty { null }) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun passwordField(label: String) = EditText(this).apply {
        hint = label
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }

    private fun form(vararg fields: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), 0)
        fields.forEach { addView(it, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { bottomMargin = dp(10) }) }
    }

    private fun renameMany(items: List<RemoteItem>) {
        val shown = Browser.visible().map { it.path }
        // En el orden en que se ven, que es el que se espera al numerar.
        val ordered = items.sortedBy { shown.indexOf(it.path) }
        Browser.prepareRename(ordered) { taken ->
            if (!isResumedNow) return@prepareRename
            RenameActivity.items = ordered
            RenameActivity.taken = taken
            startActivity(Intent(this, RenameActivity::class.java))
        }
    }

    private fun askAccess() {
        if (Build.VERSION.SDK_INT < 30) {
            return requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE), 2)
        }
        val mine = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
        try {
            startActivity(mine)
        } catch (e: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun tabMenu(anchor: View, index: Int) = menu(
        anchor,
        "Duplicar" to { Browser.show(index); Browser.addTab() },
        if (Browser.tabs.size == 1) null else "Cerrar" to { Browser.closeTab(index) },
    )

    /** Como en DOCFiles: la extensión decide el archivo, la barra final hace una carpeta y se admiten rutas. */
    private fun askNew() {
        val says = Ui.text(this, Create.describe(""), 14f, Ui.DIM).apply { setPadding(dp(4), dp(8), dp(4), 0); minLines = 2 }
        askName("Crear aquí", "", 0, "Crear", Create::problem, says, { says.text = Create.describe(it) }) { text ->
            Browser.create(this, text) { openFile(it) }
        }
    }

    private fun askRename(item: RemoteItem) {
        val dot = if (item.isDir) -1 else item.name.lastIndexOf('.')
        askName("Cambiar el nombre", item.name, if (dot > 0) dot else item.name.length, "Cambiar") {
            Browser.rename(this, item, it)
        }
    }

    /** Pide un nombre y no se cierra hasta que vale. [marked] son las letras que salen elegidas. */
    private fun askName(
        heading: String, start: String, marked: Int, action: String, check: (String) -> String? = Paths::problem,
        below: View? = null, typing: (String) -> Unit = {}, done: (String) -> Unit,
    ) {
        val field = EditText(this).apply {
            setText(start)
            isSingleLine = true
            typeface = mono
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSelection(0, marked)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable) = typing(s.toString())
            })
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field)
            below?.let(::addView)
        }
        val dialog = AlertDialog.Builder(this).setTitle(heading).setView(box)
            .setPositiveButton(action, null).setNegativeButton("Cancelar", null).create()
        fun accept() {
            val name = field.text.toString().trim()
            val problem = check(name)
            if (problem != null) {
                field.error = problem
                return
            }
            dialog.dismiss()
            done(name)
        }
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { accept() } }
        field.setOnEditorActionListener { _, _, event ->
            if (event == null || event.action == android.view.KeyEvent.ACTION_DOWN) accept()
            true
        }
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        field.requestFocus()
    }

    private fun showClash(clash: Browser.Clash) {
        val names = clash.names.take(6).joinToString("\n") { "«$it»" }
        val more = if (clash.names.size > 6) "\ny ${clash.names.size - 6} más" else ""
        AlertDialog.Builder(this)
            .setTitle("Ya hay algo con ese nombre")
            .setMessage(names + more)
            .setPositiveButton("Conservar los dos") { _, _ -> clash.keepBoth() }
            .setNegativeButton("Cancelar", null)
            .apply { if (clash.names.size < clash.total) setNeutralButton("Omitir esos") { _, _ -> clash.skip() } }
            .show()
    }

    private fun share() = Browser.share(this) { files ->
        if (!isResumedNow) return@share
        val uris = ArrayList(files.map { it.second })
        val types = files.map { Work.mimeType(it.first) }.toSet()
        val send = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = types.singleOrNull() ?: "*/*"
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData = ClipData.newRawUri(files[0].first, uris[0]).also { clip ->
                uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        Browser.clearSelection()
        startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun addShortcut(item: RemoteItem) {
        val manager = getSystemService(ShortcutManager::class.java)
        if (!manager.isRequestPinShortcutSupported) {
            return show("No se puede añadir", "Tu pantalla de inicio no admite accesos de otras apps.")
        }
        val open = Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW)
            .putExtra(EXTRA_PATH, item.path).putExtra(EXTRA_FOLDER, item.isDir)
        val info = ShortcutInfo.Builder(this, item.path)
            .setShortLabel(item.name).setLongLabel(item.name)
            .setIcon(Icon.createWithResource(this, applicationInfo.icon))
            .setIntent(open).build()
        manager.requestPinShortcut(info, null)
        Browser.clearSelection()
    }

    private fun properties(items: List<RemoteItem>) {
        val one = items.singleOrNull()
        val text = if (one != null) {
            listOf(
                "Dónde está: ${Disks.show(Paths.parent(one.path))}",
                if (one.isDir) "Es una carpeta" else "Tamaño: ${size(one.size)} (${one.size} bytes)",
                "Modificado: ${moment(one, times)}",
            ).joinToString("\n\n")
        } else {
            val files = items.filter { !it.isDir }
            "${items.size - files.size} carpetas y ${files.size} archivos\n\nLos archivos ocupan ${size(files.sumOf { it.size })}"
        }
        show(one?.name ?: Browser.count(items.size), text)
    }

    // ---------- barra lateral ----------

    private fun openSidebar() {
        if (sidebar != null) return
        hideKeyboard()
        val width = minOf(dp(320), root.width * 84 / 100)
        val panel = ScrollView(this).apply {
            setBackgroundColor(Ui.SURFACE)
            isFillViewport = true
            isClickable = true
            translationX = -width.toFloat()
        }
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(0xAA000000.toInt())
            isClickable = true
            setOnClickListener { closeSidebar() }
            addView(panel, FrameLayout.LayoutParams(width, Ui.MATCH))
            tag = panel
        }
        sidebar = scrim
        root.addView(scrim)
        fillSidebar()
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(140).start()
        panel.animate().translationX(0f).setDuration(160).start()
    }

    private fun closeSidebar() {
        sidebar?.let(root::removeView)
        sidebar?.let(drawn::remove)
        sidebar = null
    }

    private fun addServer() {
        AlertDialog.Builder(this).setTitle("Añadir conexión")
            .setItems(arrayOf("Equipo de la red (SMB o FTP)", "Google Drive", "kDrive")) { _, which ->
                editServer(null, listOf(Server.Type.SMB, Server.Type.GDRIVE, Server.Type.KDRIVE)[which])
            }.show()
    }

    private fun editServer(id: String?, type: Server.Type = Server.Type.SMB) {
        closeSidebar()
        startActivity(Intent(this, ServerActivity::class.java).putExtra(ServerActivity.EXTRA_ID, id).putExtra(ServerActivity.EXTRA_TYPE, type.name))
    }

    private fun removeServer(server: Server) {
        val app = applicationContext
        AlertDialog.Builder(this)
            .setTitle("¿Quitar «${server.label}»?")
            .setMessage("Se borran de este dispositivo la conexión y su contraseña o su sesión. Tus archivos no cambian.")
            .setPositiveButton("Quitar") { _, _ ->
                Session.run("Quitando la conexión…", { Servers.delete(app, server.id) }) { Browser.forgetPlace(server.id) }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun fillSidebar() {
        val panel = sidebar?.tag as? ScrollView ?: return
        val waiting = unsent.size
        val key = listOf(Prefs.version, Browser.tabs.map { it.path }, Browser.current, sidebarHistory, waiting, unsent.values.toList(), Session.connected, Browser.path, Disks.local.map { it.id }, Disks.hasAccess(this), Servers.list)
        if (!redraw(sidebar!!, key)) return
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(16))
        }
        fun heading(text: String) = column.addView(Ui.text(this, text, 14f, Ui.DIM).apply { setPadding(dp(16), dp(10), dp(16), dp(4)) })
        fun go(path: String) {
            closeSidebar()
            Browser.go(path)
        }

        heading("Pestañas")
        Browser.tabs.forEachIndexed { i, tab ->
            val row = Ui.row(this, R.drawable.ic_tab, Disks.label(tab.path), on = i == Browser.current) {
                closeSidebar()
                Browser.show(i)
            }
            row.setPadding(dp(16), 0, dp(4), 0)
            if (Browser.tabs.size > 1) {
                row.addView(Ui.button(this, R.drawable.ic_close, "Cerrar la pestaña") { Browser.closeTab(i) }, LinearLayout.LayoutParams(dp(46), dp(46)))
            }
            column.addView(row)
        }
        column.addView(Ui.row(this, R.drawable.ic_plus, "Pestaña nueva") {
            closeSidebar()
            Browser.addTab()
        })
        column.addView(Ui.line(this))

        val switch = LinearLayout(this)
        for ((label, history) in listOf("Favoritos" to false, "Historial" to true)) {
            val on = sidebarHistory == history
            switch.addView(Ui.text(this, label, 15f, if (on) Ui.TEXT else Ui.DIM).apply {
                gravity = Gravity.CENTER
                background = Ui.ripple(if (on) Ui.CHIP else 0, dp(10).toFloat())
                setOnClickListener { sidebarHistory = history; fillSidebar() }
            }, LinearLayout.LayoutParams(0, dp(44), 1f))
        }
        column.addView(switch, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { setMargins(dp(12), dp(2), dp(12), dp(6)) })
        val places = if (sidebarHistory) Prefs.history else Prefs.favorites
        for (path in places) {
            val row = Ui.row(
                this, if (sidebarHistory) R.drawable.ic_history else R.drawable.ic_star,
                clearLabel(path, places),
            ) { go(path) }
            row.setOnLongClickListener {
                if (sidebarHistory) {
                    menu(it, "Añadir a favoritos" to { if (path !in Prefs.favorites) Prefs.toggleFavorite(path); render() },
                        "Borrar el historial" to { Prefs.clearHistory(); render() })
                } else {
                    menu(it, "Subir" to { Prefs.moveFavorite(path, -1); render() }, "Bajar" to { Prefs.moveFavorite(path, 1); render() },
                        "Quitar de favoritos" to { Prefs.toggleFavorite(path); render() })
                }
                true
            }
            column.addView(row)
        }
        if (places.isEmpty()) {
            column.addView(Ui.text(this, if (sidebarHistory) "Aquí saldrán las carpetas que visites" else "Añade carpetas con ⋮, «Añadir a favoritos»", 14f, Ui.DIM)
                .apply { setPadding(dp(16), dp(8), dp(16), dp(8)) })
        }
        column.addView(Ui.line(this))

        if (Prefs.showConnections) {
            heading("Conexiones")
            for (disk in Disks.local) {
                val free = if (Disks.hasAccess(this)) "${size(disk.root.usableSpace)} libres" else ""
                column.addView(Ui.row(this, R.drawable.ic_device, disk.label, free) { go("${disk.id}:") })
            }
            column.addView(Ui.row(this, R.drawable.ic_cloud, "OneDrive", if (Session.connected) "" else "Sin conectar") { go("${Disks.CLOUD}:") })
            for (server in Servers.list) {
                val row = Ui.row(this, if (server.type.cloud) R.drawable.ic_cloud else R.drawable.ic_server, server.label, server.type.title.takeIf { it != server.label }.orEmpty()) { go("${server.id}:") }
                row.setOnLongClickListener {
                    menu(it, "Editar" to { editServer(server.id) }, "Quitar" to { removeServer(server) })
                    true
                }
                column.addView(row)
            }
            column.addView(Ui.row(this, R.drawable.ic_plus, "Añadir conexión") { addServer() })
            column.addView(Ui.line(this))
        }
        column.addView(Ui.row(this, R.drawable.ic_apps, "Aplicaciones") {
            closeSidebar()
            startActivity(Intent(this, AppsActivity::class.java))
        })
        column.addView(Ui.row(this, R.drawable.ic_delete, "Papelera") {
            closeSidebar()
            startActivity(Intent(this, TrashActivity::class.java))
        })
        column.addView(Ui.line(this))

        val state = when {
            waiting == 0 -> "Todo subido"
            unsent.values.any { it == SyncState.UPLOADING } -> "Subiendo…"
            waiting == 1 -> "1 archivo sin subir"
            else -> "$waiting archivos sin subir"
        }
        column.addView(Ui.row(this, R.drawable.ic_upload, state) {
            closeSidebar()
            startActivity(Intent(this, ChangesActivity::class.java))
        })
        column.addView(Ui.row(this, R.drawable.ic_settings, "Ajustes") {
            closeSidebar()
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        val at = panel.scrollY
        panel.removeAllViews()
        panel.addView(column)
        panel.post { panel.scrollTo(0, at) }
    }

    // ---------- avisos ----------

    private fun openBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            Session.cancelConnect()
            show("Falta un navegador", "Instala o activa un navegador para iniciar sesión.")
        }
    }

    private fun showQuestion(question: Session.Question) {
        if (shownQuestion === question) return
        shownQuestion = question
        if (question.options.isEmpty()) {
            val field = EditText(this).apply { isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
            AlertDialog.Builder(this).setTitle("Falta un dato").setMessage(question.title).setView(form(field))
                .setPositiveButton("Continuar") { _, _ -> question.answer(field.text.toString()) }
                .setNegativeButton("Cancelar") { _, _ -> question.cancel() }
                .setOnCancelListener { question.cancel() }
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(question.title)
            .setItems(question.options.map { it.label }.toTypedArray()) { _, which ->
                question.answer(question.options[which].value)
            }
            .setOnCancelListener { question.cancel() }
            .show()
    }

    private fun show(heading: String, text: String) {
        AlertDialog.Builder(this).setTitle(heading).setMessage(text).setPositiveButton("Aceptar", null).show()
    }

    @Deprecated("Se cambiará cuando la app deje de admitir Android 12")
    override fun onBackPressed() {
        when {
            sidebar != null -> closeSidebar()
            Browser.back() -> Unit
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_FOLDER = "folder"
        private const val BIG_FILE = 50_000_000L
    }
}
