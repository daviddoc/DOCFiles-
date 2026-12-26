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
import java.time.LocalDate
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
    private lateinit var crumbs: HorizontalScrollView
    private lateinit var clipButton: ClipView
    private var panel: Panel? = null
    private var dragging = false
    private lateinit var bar: LinearLayout
    private lateinit var filterBar: LinearLayout
    private lateinit var updateBar: LinearLayout
    private lateinit var facts: HorizontalScrollView
    private lateinit var pages: SwipeLayout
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
        Browser.onProgress = ::renderClips
        Update.onChange = ::renderUpdate
        Update.check(this)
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
        Browser.onProgress = null
        Update.onChange = null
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
        crumbs = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(18))
            // Al aparecer el icono de pegar queda menos sitio: la carpeta actual debe seguir a la vista.
            addOnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ ->
                if (right - left != oldRight - oldLeft) v.post { crumbs.fullScroll(View.FOCUS_RIGHT) }
            }
        }
        clipButton = ClipView(this).apply {
            background = Ui.ripple(0, dp(24).toFloat())
            setOnClickListener { togglePanel(Panel.Kind.CLIPS) }
            setOnLongClickListener {
                if (Browser.clips.isNotEmpty() && isReady(Browser.path)) Browser.paste(this@MainActivity, Browser.path) else togglePanel(Panel.Kind.CLIPS)
                true
            }
        }
        val top = row(56).apply {
            addView(menuButton, square)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(4), dp(4), dp(4))
                addView(crumbs, LinearLayout.LayoutParams(Ui.MATCH, dp(32)))
                // El mismo alto que la ruta: si no, al seleccionar la lista daba un salto.
                addView(title.apply { gravity = Gravity.CENTER_VERTICAL }, LinearLayout.LayoutParams(Ui.MATCH, dp(32)))
                addView(subtitle)
                setOnClickListener { if (inSelection()) selectionMenu(it) }
            }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            addView(cancelButton, LinearLayout.LayoutParams(Ui.WRAP, dp(40)))
            addView(clipButton, LinearLayout.LayoutParams(dp(52), dp(52)))
            addView(upButton, LinearLayout.LayoutParams(dp(46), dp(52)))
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
            // Al girar la pantalla caben más o menos columnas.
            addOnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ -> if (right - left != oldRight - oldLeft) v.post { render() } }
        }
        notice = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
        }
        snackBar = row(52).apply {
            setBackgroundColor(Color.parseColor("#3F3F46"))
            setPadding(dp(16), 0, dp(6), 0)
            visibility = View.GONE
            setOnClickListener { visibility = View.GONE }
        }
        pages = SwipeLayout(this, { !list.canScrollVertically(-1) }, {
            if (isReady(Browser.path)) Browser.refresh()
            render()
        }) { right ->
            when {
                !right -> Browser.show(Browser.current + 1)
                Browser.current > 0 -> Browser.show(Browser.current - 1)
                else -> openSidebar()
            }
        }.apply {
            addView(list)
            addView(notice)
            // Flota sobre la lista: si ocupara sitio, al irse la recolocaría y cortaría una pulsación larga.
            addView(snackBar, FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM))
            addWheel()
        }
        bar = row(56)
        filterText = EditText(this).apply {
            hint = "Nombre, :hoy, >10mb…"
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
        updateBar = row(48).apply { visibility = View.GONE; setBackgroundColor(Ui.SELECTED); setPadding(dp(16), dp(2), 0, dp(2)) }
        facts = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Ui.SURFACE)
            setPadding(0, dp(6), 0, 0)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BACKGROUND)
            for (v in listOf(top, topTabs)) addView(v, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
            addView(progress, LinearLayout.LayoutParams(Ui.MATCH, dp(3)))
            addView(updateBar, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
            addView(pages, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
            for (v in listOf(bottomTabs, bar, facts, filterBar)) addView(v, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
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
        if (Disks.isCloud(path)) Session.connected else if (Disks.isNet(path)) Session.started && Disks.find(path) != null else if (Disks.isArchive(path)) Disks.find(path) != null else Disks.find(path) != null && Disks.hasAccess(this)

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
        renderClips()
        renderBar(connected, s)
        renderSnack()
        renderUpdate()
        // Las copias se cancelan desde su propio panel.
        cancelButton.visibility = if (Browser.canCancel && Browser.moving.isEmpty()) View.VISIBLE else View.GONE
        if (sidebar != null) fillSidebar()
        val busy = Session.busy != null || Session.connecting || Browser.busyHere != null || Browser.isLoading || Browser.searching
        progress.visibility = if (busy) View.VISIBLE else View.INVISIBLE
        if (!Browser.isLoading && !Browser.searching) pages.done()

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
        upButton.visibility = if (!Paths.isRoot(Browser.path) || Disks.isArchive(Browser.path)) View.VISIBLE else View.INVISIBLE
        title.visibility = if (s != null) View.VISIBLE else View.GONE
        crumbs.visibility = if (s != null) View.GONE else View.VISIBLE
        if (s != null) {
            val chosen = s.items.values
            title.text = if (chosen.size == 1) "1 seleccionado  ▾" else "${chosen.size} seleccionados  ▾"
            val files = chosen.filter { !it.isDir }
            subtitle.text = if (files.isEmpty()) "Toca para elegir por tipo" else size(files.sumOf { it.size })
            return
        }
        renderCrumbs()
        val folders = items.count { it.isDir }
        subtitle.text = Browser.busyHere ?: when {
            !connected -> ""
            Browser.searching -> "${items.size} encontrados, buscando…"
            Browser.found != null -> "${items.size} encontrados"
            Browser.isKnown -> plural(folders, "carpeta") + ", " + plural(items.size - folders, "archivo")
            else -> ""
        }
    }

    /** La ruta entera: cada carpeta se toca para ir a ella y la fila se desliza. */
    private fun renderCrumbs() {
        val path = Browser.path
        if (!redraw(crumbs, path to Disks.label("${Paths.place(path)}:"))) return
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        // Un comprimido cuelga de la carpeta donde está.
        val steps = generateSequence(path) {
            if (!Paths.isRoot(it)) Paths.parent(it) else Disks.archives[Paths.place(it)]?.let { archive -> Paths.parent(archive.origin.path) }
        }.toList().asReversed()
        steps.forEachIndexed { i, step ->
            val here = i == steps.lastIndex
            if (i > 0) row.addView(Ui.text(this, "›", 16f, Ui.DIM))
            row.addView(Ui.text(this, Disks.label(step), 16f, if (here) Ui.TEXT else Ui.DIM).apply {
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 1
                setPadding(dp(if (i == 0) 2 else 7), 0, dp(7), 0)
                background = Ui.ripple(0, dp(8).toFloat())
                setOnClickListener { if (!here) Browser.go(step) else Browser.reload() }
                setOnLongClickListener {
                    menu(
                        it,
                        "Abrir en otra pestaña" to { Browser.addTab(step) },
                        if (step in Prefs.favorites || Disks.isArchive(step)) null else "Añadir a favoritos" to { Prefs.toggleFavorite(step); render() },
                        "Copiar ruta" to { copyPath(listOf(step)) },
                    )
                    true
                }
            }, LinearLayout.LayoutParams(Ui.WRAP, Ui.MATCH))
        }
        crumbs.removeAllViews()
        crumbs.addView(row, ViewGroup.LayoutParams(Ui.WRAP, Ui.MATCH))
        crumbs.post { crumbs.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun copyPath(paths: List<String>) {
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Ruta", paths.joinToString("\n") { Disks.find(it)?.file(Paths.raw(it))?.path ?: Disks.show(it) }))
        Browser.snack = Browser.Snack("Ruta copiada", null)
        render()
    }

    // ---------- copiar y pegar ----------

    private fun renderClips() {
        clipButton.show(Browser.clips.size, Browser.percent)
        clipButton.visibility = if (Browser.clips.isEmpty() && Browser.moving.isEmpty()) View.GONE else View.VISIBLE
        val open = panel ?: return
        if (open.kind == Panel.Kind.CLIPS && Browser.clips.isEmpty() && Browser.moving.isEmpty()) return closePanel()
        fillPanel(open)
    }

    private fun togglePanel(kind: Panel.Kind, added: List<Browser.Clip> = emptyList()) {
        if (panel != null) return closePanel()
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, dp(8)) }
        val scroll = object : ScrollView(this) {
            override fun onMeasure(width: Int, height: Int) =
                super.onMeasure(width, View.MeasureSpec.makeMeasureSpec(root.height * 78 / 100, View.MeasureSpec.AT_MOST))
        }.apply {
            background = android.graphics.drawable.GradientDrawable().apply { setColor(Ui.CHIP); cornerRadius = dp(14).toFloat() }
            clipToOutline = true
            elevation = dp(12).toFloat()
            isClickable = true
            addView(body)
        }
        val top = kind == Panel.Kind.CLIPS
        val shade = FrameLayout(this).apply {
            setBackgroundColor(0x88000000.toInt())
            setOnClickListener { closePanel() }
            addView(scroll, FrameLayout.LayoutParams(minOf(dp(400), root.width - dp(20)), Ui.WRAP, (if (top) Gravity.TOP else Gravity.BOTTOM) or Gravity.END).apply {
                setMargins(dp(10), dp(62), dp(10), dp(66))
            })
        }
        root.addView(shade)
        panel = Panel(kind, shade, body, added).also(::fillPanel)
        shade.alpha = 0f
        shade.animate().alpha(1f).setDuration(110).start()
    }

    /** Orden y vista, todo a un toque. */
    private fun fillOrder(body: LinearLayout) {
        val here = Browser.path
        val view = Prefs.viewOf(here)
        if (!redraw(body, listOf(Prefs.version, here))) return
        body.removeAllViews()
        fun heading(text: String) = body.addView(Ui.text(this, text, 14f, Ui.DIM).apply { setPadding(dp(16), dp(10), dp(16), dp(6)) })
        fun pair(vararg options: View) = body.addView(LinearLayout(this).apply {
            setPadding(dp(12), 0, dp(4), dp(8))
            options.forEach { addView(it, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) }) }
        })
        fun option(label: String, icon: Int, on: Boolean, action: () -> Unit) =
            Ui.chip(this, label, icon, if (on) Ui.ACCENT else Ui.SURFACE, action).apply {
                isSelected = on
                ellipsize = TextUtils.TruncateAt.END
                if (on) compoundDrawablesRelative[0]?.setTint(Color.WHITE)
            }
        fun order(label: String, by: Prefs.Sort, up: Boolean) = option(label, 0, Prefs.sort == by && Prefs.ascending == up) {
            Prefs.setSort(by, up)
            closePanel()
            render()
        }
        heading("Ordenar por")
        pair(order("Nombre A-Z", Prefs.Sort.NAME, true), order("Nombre Z-A", Prefs.Sort.NAME, false))
        pair(order("Fecha: recientes", Prefs.Sort.DATE, false), order("Fecha: antiguos", Prefs.Sort.DATE, true))
        pair(order("Tamaño: mayor", Prefs.Sort.SIZE, false), order("Tamaño: menor", Prefs.Sort.SIZE, true))
        pair(order("Tipo A-Z", Prefs.Sort.TYPE, true), order("Tipo Z-A", Prefs.Sort.TYPE, false))
        body.addView(Ui.line(this))
        val grouped = Prefs.groupDays && Prefs.sort == Prefs.Sort.DATE
        pair(
            option("Agrupar por día", if (grouped) R.drawable.ic_check else 0, grouped) {
                Prefs.groupDays = !grouped
                // Agrupar solo tiene sentido por fecha: si no lo estaba, se ordena así.
                if (!grouped && Prefs.sort != Prefs.Sort.DATE) Prefs.setSort(Prefs.Sort.DATE, false) else Prefs.save()
                closePanel()
                render()
            },
            option("Carpetas primero", if (Prefs.foldersFirst) R.drawable.ic_check else 0, Prefs.foldersFirst) {
                Prefs.foldersFirst = !Prefs.foldersFirst
                Prefs.save()
                closePanel()
                render()
            },
        )
        body.addView(Ui.line(this))
        heading("Vista de esta carpeta")
        fun look(which: Prefs.View, icon: Int) = option(which.label, icon, view == which) {
            Prefs.setView(here, which)
            closePanel()
            render()
        }
        pair(look(Prefs.View.DETAILS, R.drawable.ic_view_details), look(Prefs.View.LIST, R.drawable.ic_view_list))
        pair(look(Prefs.View.ICONS, R.drawable.ic_apps), look(Prefs.View.BIG, R.drawable.ic_view_big))
        if (Prefs.ownViews) pair(option("Usar «${view.label}» en todas las carpetas", 0, false) {
            Prefs.setViewEverywhere(view)
            closePanel()
            render()
        })
    }

    private fun closePanel() {
        panel?.let { root.removeView(it.shade); drawn.remove(it.body) }
        panel = null
    }

    private fun fillPanel(open: Panel) {
        val body = open.body
        fun heading(text: String) = Ui.text(this, text, 14f, Ui.DIM).apply { setPadding(dp(16), dp(10), dp(16), dp(4)) }.also(body::addView)
        /** Nombre arriba y, debajo, dónde está. */
        fun entry(icon: Int, name: String, below: String, action: (() -> Unit)?, end: View?): Pair<TextView, LinearLayout> {
            val note = Ui.text(this, below, 13f, Ui.DIM).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.MIDDLE }
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(Ui.text(context, name, 15.5f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
                addView(note)
            }
            body.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPadding(dp(16), dp(5), dp(4), dp(5))
                if (action != null) {
                    background = Ui.ripple(0)
                    setOnClickListener { action() }
                }
                addView(android.widget.ImageView(context).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Ui.DIM) },
                    LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(14) })
                addView(texts, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
                end?.let { addView(it, LinearLayout.LayoutParams(dp(48), dp(48))) }
            })
            return note to texts
        }

        if (open.kind == Panel.Kind.ORDER) return fillOrder(body)

        if (open.kind == Panel.Kind.PLACES) {
            if (!redraw(body, "lugares")) return
            fun places(label: String, icon: Int, paths: List<String>) {
                if (paths.isEmpty()) return
                heading(label)
                for (path in paths) {
                    entry(icon, Disks.label(path), Disks.show(path), {
                        closePanel()
                        Browser.paste(this, path, open.added)
                    }, Ui.button(this, R.drawable.ic_enter, "Ir a ${Disks.label(path)} sin pegar") {
                        closePanel()
                        val index = Browser.tabs.indexOfFirst { it.path == path }
                        if (index >= 0) Browser.show(index) else Browser.go(path)
                    })
                }
            }
            heading(if (open.added.all { it.move }) "Toca una carpeta para mover ahí ${Browser.count(open.added.size)}" else "Toca una carpeta para copiar ahí ${Browser.count(open.added.size)}")
            places("Pestañas", R.drawable.ic_tab, Browser.tabs.map { it.path }.distinct().filter { it != Browser.path && !Disks.isArchive(it) })
            places("Historial", R.drawable.ic_history, Browser.recent())
            return
        }

        val moving = Browser.moving.toList()
        val clips = Browser.clips.toList()
        if (redraw(body, listOf(moving, clips, Browser.paused))) {
            body.removeAllViews()
            open.live.clear()
            if (moving.isNotEmpty()) {
                open.total = heading("")
                for (row in moving.take(MAX_ROWS)) {
                    val icon = when (row.kind) {
                        Browser.Kind.COPY -> R.drawable.ic_copy
                        Browser.Kind.MOVE -> R.drawable.ic_cut
                        Browser.Kind.ZIP -> R.drawable.ic_zip
                        Browser.Kind.UNZIP -> R.drawable.ic_unzip
                    }
                    val (note, texts) = entry(icon, row.name, "", null, null)
                    val line = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100
                        progressTintList = ColorStateList.valueOf(Ui.ACCENT)
                    }
                    texts.addView(line, LinearLayout.LayoutParams(Ui.MATCH, dp(6)).apply { marginEnd = dp(12); topMargin = dp(3) })
                    open.live[row] = note to line
                }
                if (moving.size > MAX_ROWS) heading("y ${moving.size - MAX_ROWS} más")
                body.addView(LinearLayout(this).apply {
                    setPadding(dp(14), dp(6), dp(6), dp(6))
                    val paused = Browser.paused
                    addView(Ui.chip(context, if (paused) "Seguir" else "Pausar", if (paused) R.drawable.ic_play else R.drawable.ic_pause, Ui.SURFACE) { Browser.pauseMoving(!paused) })
                    addView(Ui.chip(context, "Cancelar", R.drawable.ic_close, Ui.SURFACE) { Browser.cancelMoving() })
                })
            }
            if (clips.isNotEmpty()) {
                if (moving.isNotEmpty()) body.addView(Ui.line(this))
                heading("Toca uno para pegarlo en «${Disks.label(Browser.path)}»")
                for (clip in clips.take(MAX_ROWS)) {
                    entry(if (clip.move) R.drawable.ic_cut else R.drawable.ic_copy, clip.item.name, Disks.show(Paths.parent(clip.item.path)), {
                        if (isReady(Browser.path)) Browser.paste(this, Browser.path, listOf(clip))
                    }, Ui.button(this, R.drawable.ic_close, "Quitar ${clip.item.name}") { Browser.dropClips(listOf(clip)) })
                }
                if (clips.size > MAX_ROWS) heading("y ${clips.size - MAX_ROWS} más")
                body.addView(LinearLayout(this).apply {
                    setPadding(dp(14), dp(8), dp(6), dp(4))
                    addView(Ui.chip(context, "Pegar todo aquí", 0, Ui.ACCENT) {
                        if (isReady(Browser.path)) Browser.paste(this@MainActivity, Browser.path)
                    })
                    addView(Ui.chip(context, "Vaciar", R.drawable.ic_delete, Ui.SURFACE) { Browser.dropClips(clips) })
                })
            }
        }
        // El avance se escribe encima, sin rehacer las filas.
        if (moving.isNotEmpty()) {
            val rest = Browser.left ?: 0
            val speed = Browser.speed
            open.total?.write(if (Browser.paused) "${Browser.percent} %   ·   " + (if (Browser.waiting) "En pausa" else "Se parará al acabar el archivo en curso") else listOfNotNull(
                "${Browser.percent} %",
                if (speed > 0) "${speed(speed)}" else null,
                if (speed > 0 && rest > 0) "quedan ${duration(rest / speed)}" else null,
            ).joinToString("   ·   "))
            for ((row, views) in open.live) {
                views.second.progress = row.percent
                views.first.write(when {
                    row.total < 0 -> "Calculando el tamaño…"
                    row.from < 0 -> "En espera, ${size(row.total)}"
                    row.total == 0L -> "En marcha"
                    else -> "${size(row.done)} de ${size(row.total)}   ·   ${row.percent} %" + if (Browser.paused) "" else "   ·   ${speed(speed)}"
                })
            }
        }
    }

    private fun speed(bytes: Long) = String.format(java.util.Locale.getDefault(), "%.1f MB/s", bytes / 1e6)
    private fun duration(seconds: Long) = when {
        seconds < 60 -> "${maxOf(seconds, 1)} s"
        seconds < 3600 -> "${seconds / 60} min"
        else -> "${seconds / 3600} h ${seconds % 3600 / 60} min"
    }

    /** Copiar o cortar. Con pulsación larga, elige además dónde pegarlo. */
    private fun clipSelection(move: Boolean, choose: Boolean) {
        val added = Browser.clip(move)
        if (added.isEmpty()) return
        if (choose) togglePanel(Panel.Kind.PLACES, added)
        else {
            Browser.snack = Browser.Snack("${if (move) "Cortado" else "Copiado"}: ${Browser.count(added.size)}. Mantén pulsado el icono de arriba para pegar", null)
            render()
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

    /** Si dos carpetas se llaman igual, se añade la de arriba para distinguirlas. */
    private fun clearLabel(path: String, others: List<String>): String {
        val name = Disks.label(path)
        val repeated = others.any { it != path && Disks.label(it).equals(name, true) }
        return if (repeated) "$name (${Disks.label(Paths.parent(path))})" else name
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
        renderFacts(filter.takeIf { connected })
        val one = s?.items?.values?.singleOrNull()
        val allPinned = s != null && s.items.values.all(Browser::isPinned)
        val anyFolder = s != null && s.items.values.any { it.isDir }
        val inside = Disks.isArchive(Browser.path)
        val seen = one != null && PreviewActivity.can(one)
        if (!redraw(bar, listOf(s != null, one != null, allPinned, anyFolder, Browser.found == null, inside, seen))) return
        bar.removeAllViews()
        fun add(icon: Int, label: String, enabled: Boolean = true, action: (View) -> Unit) {
            bar.addView(Ui.button(this, icon, label, action).apply {
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.35f
            }, LinearLayout.LayoutParams(0, dp(52), 1f))
        }
        if (s == null) {
            if (inside) add(R.drawable.ic_unzip, "Extraer todo") { Browser.takeOutAll(this) }
            else add(R.drawable.ic_plus, "Crear") { askNew() }
            add(R.drawable.ic_filter, "Filtrar y buscar") { Browser.openFilter() }
            add(R.drawable.ic_sort, "Ordenar") { togglePanel(Panel.Kind.ORDER) }
            add(R.drawable.ic_all, "Seleccionar todo") { Browser.select(Browser.visible()) }
            add(R.drawable.ic_more, "Más opciones") { folderMenu(it) }
        } else if (inside) {
            add(R.drawable.ic_unzip, "Extraer") { Browser.takeOut(this) }
            add(R.drawable.ic_copy, "Copiar") { clipSelection(false, false) }
            bar.getChildAt(bar.childCount - 1).setOnLongClickListener { clipSelection(false, true); true }
            add(R.drawable.ic_eye, "Vista previa", seen) { preview(selected().first()) }
            add(R.drawable.ic_share, "Compartir", !anyFolder) { share() }
            add(R.drawable.ic_more, "Más opciones") { itemMenu(it) }
        } else {
            add(R.drawable.ic_eye, "Vista previa", seen) { preview(selected().first()) }
            for (move in listOf(false, true)) {
                add(if (move) R.drawable.ic_cut else R.drawable.ic_copy, if (move) "Cortar" else "Copiar") { clipSelection(move, false) }
                bar.getChildAt(bar.childCount - 1).setOnLongClickListener { clipSelection(move, true); true }
            }
            // Entre los resultados de una búsqueda no hay una carpeta clara donde dejarlo.
            add(R.drawable.ic_zip, "Comprimir", Browser.found == null) { askCompress(selected()) }
            bar.getChildAt(bar.childCount - 1).setOnLongClickListener {
                if (Browser.found == null) Browser.compress(this, zipName(selected()), Archives.Kind.ZIP, null)
                true
            }
            add(R.drawable.ic_rename, "Cambiar el nombre") {
                val items = selected()
                if (items.size == 1) askRename(items[0]) else renameMany(items)
            }
            add(R.drawable.ic_share, "Compartir", !anyFolder) { share() }
            add(R.drawable.ic_more, "Más opciones") { itemMenu(it) }
            add(R.drawable.ic_delete, "Borrar") { askDelete() }
        }
    }

    /** Los datos por los que se puede filtrar, a un toque: escribir «:» o «>» en el móvil es lento. */
    private fun renderFacts(filter: String?) {
        facts.visibility = if (filter == null) View.GONE else View.VISIBLE
        if (filter == null) return
        val offered = Query.hints(filter)
        val key = offered.map { it.text to Query.has(filter, it) }
        val before = drawn[facts]
        if (!redraw(facts, key)) return
        facts.removeAllViews()
        facts.addView(LinearLayout(this).apply {
            setPadding(dp(8), 0, 0, 0)
            for (fact in offered) addView(Ui.chip(context, fact.text, 0, if (Query.has(filter, fact)) Ui.ACCENT else Ui.CHIP) {
                val next = Query.toggle(filterText.text.toString(), fact)
                filterText.setText(next)
                filterText.setSelection(filterText.text.length)
            }.apply {
                textSize = 14f
                tooltipText = fact.about
                contentDescription = "${fact.text}: ${fact.about}"
                layoutParams = LinearLayout.LayoutParams(Ui.WRAP, dp(38)).apply { marginEnd = dp(6) }
            })
        })
        // Al escribir se ofrecen otros, y los primeros son los que más encajan.
        if ((before as? List<*>)?.size != offered.size) facts.scrollTo(0, 0)
    }

    /** Una franja sobre la lista cuando hay una compilación nueva. */
    private fun renderUpdate() {
        if (isDestroyed) return
        val state = Update.state
        val next = Update.found
        updateBar.visibility = if (next == null) View.GONE else View.VISIBLE
        if (next == null) return
        // Android cierra la app para actualizarla: no se abre el instalador con algo a medio copiar.
        val busy = Browser.busy != null
        val ready = state == Update.State.READY
        val text = when {
            Update.note.isNotEmpty() -> Update.note
            ready && busy -> "Compilación ${next.build} descargada. Se instalará al acabar lo que está en marcha"
            ready -> "Compilación ${next.build} descargada"
            else -> "Compilación ${next.build} disponible"
        }
        val action = if (state == Update.State.FOUND) "Descargar" else if (ready && !busy) "Instalar" else null
        if (redraw(updateBar, listOf(state, action, next.build))) {
            updateBar.removeAllViews()
            updateBar.addView(Ui.text(this, text, 14.5f).apply { maxLines = 3 }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { marginEnd = dp(8) })
            if (action != null) updateBar.addView(Ui.chip(this, action, 0, Ui.ACCENT) {
                if (Update.state == Update.State.READY) installUpdate() else Update.download(this)
            }, LinearLayout.LayoutParams(Ui.WRAP, dp(38)))
            val stop = state == Update.State.LOADING
            updateBar.addView(Ui.button(this, R.drawable.ic_close, if (stop) "Cancelar la descarga" else "Ocultar hasta la siguiente compilación") { Update.hide(this) }, LinearLayout.LayoutParams(dp(48), dp(44)))
        }
        (updateBar.getChildAt(0) as TextView).write(text)
        if (Update.opens && ready && !busy && isResumedNow) installUpdate()
    }

    private fun installUpdate() {
        val waiting = unsent.size
        if (waiting == 0) return Update.install(this)
        Update.waitForAnswer()
        AlertDialog.Builder(this)
            .setTitle("Hay cambios sin subir")
            .setMessage("${if (waiting == 1) "Un archivo tiene" else "$waiting archivos tienen"} cambios que aún no se han subido. Al actualizar no se pierden, pero no se subirán hasta que vuelvas a abrir la app.")
            .setPositiveButton("Actualizar ya") { _, _ -> Update.install(this) }
            .setNegativeButton("Esperar", null)
            .show()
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
    private fun TextView.write(next: String) { if (text.toString() != next) text = next }
    private fun redraw(view: View, key: Any): Boolean = drawn.put(view, key) != key

    // ---------- lista ----------

    /** Una fila de la lista: el título de un grupo, o los elementos que caben a lo ancho. */
    private class Line(val title: String?, val items: List<RemoteItem>, val dark: Boolean, val last: Boolean)

    private inner class Rows : BaseAdapter() {
        private var lines = emptyList<Line>()
        private var selected = emptySet<String>()
        private var mode = Prefs.View.DETAILS
        private var columns = 1
        private var shown: List<Any>? = null

        fun show(next: List<RemoteItem>) {
            val marked = Browser.selection?.items?.keys?.toSet().orEmpty()
            val width = list.width
            // Repintar sin necesidad cortaría una pulsación larga.
            val now = listOf(next, marked, unsent, Prefs.version, Browser.found != null, width, LocalDate.now(), Browser.path)
            if (now == shown) return
            shown = now
            selected = marked
            // Los resultados de una búsqueda necesitan sitio para decir en qué carpeta están.
            mode = if (Browser.found != null) Prefs.View.DETAILS else Prefs.viewOf(Browser.path)
            columns = if (mode.cell == 0) 1 else maxOf(2, width / dp(mode.cell))
            lines = build(next)
            notifyDataSetChanged()
        }

        private fun build(items: List<RemoteItem>): List<Line> {
            val made = ArrayList<Line>()
            fun add(some: List<RemoteItem>, mark: Boolean = false) {
                val chunks = some.chunked(columns)
                chunks.forEachIndexed { i, chunk -> made += Line(null, chunk, i % 2 == 1, mark && i == chunks.lastIndex) }
            }
            val (pinned, rest) = items.partition(Browser::isPinned)
            if (Prefs.groupDays && Prefs.sort == Prefs.Sort.DATE) {
                val groups = (if (pinned.isEmpty()) emptyList() else listOf("Fijado" to pinned)) + Days.split(rest, Prefs.foldersFirst)
                for ((title, group) in groups) {
                    made += Line(title, group, false, false)
                    add(group)
                }
            } else {
                // Una línea separa lo fijado del resto.
                add(pinned, mark = rest.isNotEmpty())
                add(rest)
            }
            return made
        }

        override fun getCount() = lines.size
        override fun getItem(position: Int) = lines[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 1 + Prefs.View.entries.size
        override fun getItemViewType(position: Int) = if (lines[position].title != null) 0 else 1 + mode.ordinal

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val line = lines[position]
            if (line.title != null) {
                val row = convertView as? LinearLayout ?: header()
                val all = line.items.all { it.path in selected }
                val some = !all && line.items.any { it.path in selected }
                (row.getChildAt(1) as TextView).text = line.title
                (row.getChildAt(2) as TextView).text = "${line.items.size}"
                row.getChildAt(0).apply {
                    contentDescription = "${if (all) "Quitar de la selección" else "Seleccionar"}: ${line.title}"
                    (this as android.widget.ImageButton).setImageResource(if (all) R.drawable.ic_all else if (some) R.drawable.ic_box_part else R.drawable.ic_box)
                    imageTintList = ColorStateList.valueOf(if (all || some) Ui.ACCENT else Ui.DIM)
                    setOnClickListener { Browser.toggleAll(line.items) }
                }
                return row
            }
            if (mode == Prefs.View.DETAILS) {
                val view = convertView ?: details()
                fillDetails(view, line)
                return view
            }
            val usable = (convertView as? LinearLayout)?.takeIf { it.tag == columns }
            val view = usable ?: LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                tag = columns
                addView(LinearLayout(context).apply {
                    if (mode != Prefs.View.LIST) setPadding(dp(4), dp(2), dp(4), dp(2))
                    repeat(columns) { addView(cell(), LinearLayout.LayoutParams(0, Ui.WRAP, 1f)) }
                })
                addView(divider(), LinearLayout.LayoutParams(Ui.MATCH, dp(2)))
            }
            view.getChildAt(1).visibility = if (line.last) View.VISIBLE else View.GONE
            val cells = view.getChildAt(0) as LinearLayout
            for (i in 0 until columns) {
                val cell = cells.getChildAt(i)
                val item = line.items.getOrNull(i)
                cell.visibility = if (item == null) View.INVISIBLE else View.VISIBLE
                if (item != null) fillCell(cell, item)
            }
            return view
        }

        private fun header() = LinearLayout(this@MainActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            // A la izquierda, como los iconos: a la derecha está la barra de desplazamiento rápido y robaba el toque.
            setPadding(0, dp(6), dp(4), 0)
            addView(Ui.button(context, R.drawable.ic_box, "Seleccionar") {}, LinearLayout.LayoutParams(dp(58), dp(46)))
            addView(Ui.text(context, "", 15f, Ui.ACCENT).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD })
            addView(Ui.text(context, "", 13f, Ui.DIM).apply { setPadding(dp(8), 0, 0, 0) }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        }

        private fun divider() = View(this@MainActivity).apply { setBackgroundColor(Color.parseColor("#52525B")) }

        private fun note(item: RemoteItem): String {
            val state = unsent[item.path]
            return when {
                state == SyncState.UPLOADING -> "Subiendo"
                state != null -> "Sin subir"
                Browser.found != null -> Disks.show(Paths.parent(item.path))
                item.link.isNotEmpty() -> "Documento de Google"
                Browser.isPinned(item) -> "Fijado"
                else -> ""
            }
        }

        private fun fillDetails(view: View, line: Line) {
            val row = view.tag as Row
            val item = line.items[0]
            val on = item.path in selected
            row.item = item
            row.kind.show(item, on)
            row.name.text = item.name
            row.name.textSize = Prefs.textSize.toFloat()
            row.note.text = note(item)
            row.note.setTextColor(if (unsent[item.path] != null) Ui.WARN else Ui.DIM)
            row.note.visibility = if (row.note.text.isEmpty()) View.GONE else View.VISIBLE
            row.size.text = if (item.isDir) "" else size(item.size)
            row.size.visibility = if (item.isDir) View.GONE else View.VISIBLE
            row.date.text = moment(item, dates)
            view.setBackgroundColor(if (on) Ui.SELECTED else if (line.dark) Ui.ODD else Ui.BACKGROUND)
            row.line.visibility = if (line.last) View.VISIBLE else View.GONE
        }

        private fun fillCell(view: View, item: RemoteItem) {
            val cell = view.tag as Cell
            val on = item.path in selected
            cell.item = item
            cell.name.text = item.name
            cell.name.textSize = Prefs.textSize - if (mode == Prefs.View.LIST) 0.5f else 2f
            cell.name.setTextColor(if (unsent[item.path] != null) Ui.WARN else Ui.TEXT)
            view.background = Ui.ripple(if (on) Ui.SELECTED else 0, dp(8).toFloat())
            view.contentDescription = item.name
            val mark = cell.mark
            if (mark == null) return cell.kind.show(item, on)
            cell.kind.show(item, false)
            cell.kind.contentDescription = null
            mark.contentDescription = "${if (on) "Quitar de la selección" else "Seleccionar"} ${item.name}"
            mark.setImageResource(if (on) R.drawable.ic_check else 0)
            ((mark.background as android.graphics.drawable.InsetDrawable).drawable as android.graphics.drawable.GradientDrawable).setColor(if (on) Ui.ACCENT else 0x66000000)
            val picture = cell.picture!!
            val image = Thumbs.get(this@MainActivity, item, dp(mode.cell), { cell.item == item }) {
                picture.setImageBitmap(it)
                picture.visibility = View.VISIBLE
                cell.kind.visibility = View.INVISIBLE
            }
            picture.setImageBitmap(image)
            picture.visibility = if (image == null) View.INVISIBLE else View.VISIBLE
            cell.kind.visibility = if (image == null) View.VISIBLE else View.INVISIBLE
        }

        /**
         * En la lista, como siempre: el icono elige y el nombre abre. En los iconos la imagen es casi todo lo que hay:
         * tocarla abre, y elige el círculo de la esquina. Con algo ya elegido, tocar elige.
         */
        private fun cell(): View {
            val cell = Cell()
            val context = this@MainActivity
            cell.name = Ui.text(context, "", 14f).apply { typeface = mono }
            val open = View.OnClickListener { if (inSelection() && cell.mark != null) Browser.toggle(cell.item) else activate(cell.item) }
            val choose = View.OnLongClickListener { Browser.toggle(cell.item); true }
            if (mode == Prefs.View.LIST) {
                cell.kind = KindView(context, 0.72f).apply {
                    background = Ui.ripple(0)
                    setOnClickListener { Browser.toggle(cell.item) }
                }
                cell.name.maxLines = 1
                cell.name.ellipsize = TextUtils.TruncateAt.MIDDLE
                cell.name.gravity = Gravity.CENTER_VERTICAL
                return LinearLayout(context).apply {
                    addView(cell.kind, LinearLayout.LayoutParams(dp(44), dp(46)))
                    addView(cell.name, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(4) })
                    setOnClickListener(open)
                    setOnLongClickListener(choose)
                    tag = cell
                }
            }
            val big = mode == Prefs.View.BIG
            cell.kind = KindView(context, if (big) 2.6f else 1.7f).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            val picture = android.widget.ImageView(context).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(6).toFloat(); setColor(Ui.SURFACE) }
                clipToOutline = true
            }
            cell.picture = picture
            val mark = android.widget.ImageButton(context).apply {
                val dot = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(Color.WHITE)
                    setStroke(dp(1), 0xB0FFFFFF.toInt())
                }
                background = android.graphics.drawable.InsetDrawable(dot, dp(8))
                setPadding(dp(11), dp(11), dp(11), dp(11))
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                setOnClickListener { Browser.toggle(cell.item) }
            }
            cell.mark = mark
            cell.name.maxLines = 2
            cell.name.ellipsize = TextUtils.TruncateAt.MIDDLE
            cell.name.gravity = Gravity.CENTER_HORIZONTAL
            cell.name.setPadding(dp(2), dp(4), dp(2), dp(2))
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(4), dp(4), dp(4))
                addView(FrameLayout(context).apply {
                    addView(cell.kind)
                    addView(picture)
                    addView(mark, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.START))
                }, LinearLayout.LayoutParams(Ui.MATCH, dp(if (big) 150 else 88)))
                // Siempre dos líneas de alto, para que las filas queden parejas.
                cell.name.minLines = 2
                addView(cell.name, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
                setOnClickListener(open)
                setOnLongClickListener(choose)
                tag = cell
            }
        }

        private fun details(): View {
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
            row.line = divider()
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

    private class Cell {
        lateinit var item: RemoteItem
        lateinit var kind: KindView
        lateinit var name: TextView
        var picture: android.widget.ImageView? = null
        var mark: android.widget.ImageButton? = null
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
        val zip = Archives.canExtract(item.name)
        // Lo de un comprimido no se puede cambiar, así que se enseña sin salir de la app.
        if (!zip && Disks.isArchive(item.path) && PreviewActivity.can(item)) return preview(item)
        val open = { if (zip) Browser.enter(this, item) else openFile(item.path) }
        if (item.size < BIG_FILE || !Disks.isRemote(item.path)) return open()
        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setMessage("Ocupa ${size(item.size)}. Para abrirlo hay que descargarlo entero.")
            .setPositiveButton("Descargar y abrir") { _, _ -> open() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun preview(item: RemoteItem) {
        PreviewActivity.items = Browser.visible().filter { it.path == item.path || PreviewActivity.can(it) }
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(this, PreviewActivity::class.java).putExtra(PreviewActivity.INDEX, PreviewActivity.items.indexOfFirst { it.path == item.path }), PREVIEW)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val path = data?.getStringExtra(PreviewActivity.OPEN) ?: return
        // Llega antes que onResume, y para abrir otra app hay que estar en pantalla.
        if (request == PREVIEW && result == RESULT_OK) root.post { openFile(path) }
    }

    private fun openFile(path: String, choose: Boolean = false) {
        if (Disks.isArchive(path)) {
            val item = PreviewActivity.items.firstOrNull { it.path == path } ?: RemoteItem(Paths.name(path), path, false, -1, "")
            return Browser.lend(this, item) { file ->
                if (!isResumedNow) return@lend
                try {
                    Work.openCopy(this, file, choose)
                } catch (e: ActivityNotFoundException) {
                    show("No hay con qué abrirlo", "Instala una app que abra este tipo de archivo.")
                }
            }
        }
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

    private fun folderMenu(anchor: View) {
        val path = Browser.path
        menu(
            anchor,
            "Actualizar" to { Browser.reload() },
            Browser.lastUndo?.let { "Deshacer: $it" to { Browser.undoLast() } },
            "Pestaña nueva" to { Browser.addTab() },
            if (Disks.isArchive(path)) null else (if (path in Prefs.favorites) "Quitar de favoritos" else "Añadir a favoritos") to {
                Prefs.toggleFavorite(path)
                render()
            },
            if (path == Prefs.startFolder || Disks.isArchive(path)) null else "Abrir la app siempre aquí" to {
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
        val inside = Disks.isArchive(Browser.path)
        menu(
            anchor,
            if (one == null || one.isDir) null else "Abrir con…" to { openFile(one.path, choose = true) },
            if (one == null || one.isDir || inside || !Archives.canExtract(one.name)) null else "Extraer aquí" to { Browser.extract(this, one) },
            if (Browser.found != null || inside) null else (if (items.all(Browser::isPinned)) "Dejar de fijar" else "Fijar arriba") to {
                Prefs.setPinned(Browser.path, items.map { it.name }, !items.all(Browser::isPinned))
                Browser.clearSelection()
            },
            if (one == null || !one.isDir) null else "Abrir en otra pestaña" to {
                Browser.clearSelection()
                Browser.addTab(one.path)
            },
            if (folders.isEmpty() || folders.size != items.size || inside) null else "Añadir a favoritos" to {
                folders.filter { it.path !in Prefs.favorites }.forEach { Prefs.toggleFavorite(it.path) }
                Browser.clearSelection()
            },
            if (one == null || inside) null else "Añadir a la pantalla de inicio" to { addShortcut(one) },
            "Copiar ruta" to { copyPath(items.map { it.path }) },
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

    private fun zipName(items: List<RemoteItem>) =
        items.singleOrNull()?.let { if (it.isDir) it.name else it.name.substringBeforeLast('.') } ?: Disks.label(Browser.path)

    private fun askCompress(items: List<RemoteItem>) {
        val name = EditText(this).apply {
            setText(zipName(items))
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
            .setPositiveButton(if (locked.enter) "Entrar" else "Extraer") { _, _ ->
                val typed = field.text.toString().ifEmpty { null }
                if (locked.enter) Browser.enter(this, locked.item, typed) else Browser.extract(this, locked.item, typed)
            }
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
        val copied = getSystemService(ClipboardManager::class.java).hasPrimaryClip()
        askName("Crear aquí", "", 0, "Crear", Create::problem, says, { says.text = Create.describe(it) }, if (copied) "Pegar lo copiado" to ::pasteContent else null) { text ->
            Browser.create(this, text) { openFile(it) }
        }
    }

    /** Crea un archivo con el texto o la imagen del portapapeles. Devuelve el motivo si no se puede. */
    private fun pasteContent(typed: String): String? {
        if (typed.isNotEmpty()) Paths.problem(typed)?.let { return it }
        val clip = getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return "El portapapeles está vacío"
        val name = typed.ifEmpty { "pegado " + DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss").format(java.time.LocalDateTime.now()) }
        fun full(ext: String) = if (Paths.extension(name).isEmpty() || typed.isEmpty()) "$name.$ext" else name
        val uri = clip.uri
        val type = uri?.let { contentResolver.getType(it) }.orEmpty()
        if (uri != null && type.startsWith("image/")) {
            // El permiso para leerla es de esta pantalla: se abre ya, y se copia después.
            val input = runCatching { contentResolver.openInputStream(uri) }.getOrNull() ?: return "La imagen copiada ya no está disponible"
            val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(type) ?: "png"
            Browser.createFrom(this, full(ext)) { file -> input.use { from -> file.outputStream().use(from::copyTo) } }
            return null
        }
        val text = clip.coerceToText(this)?.toString().orEmpty()
        if (text.isEmpty()) return "Lo copiado no es texto ni una imagen"
        Browser.createFrom(this, full("txt")) { it.writeText(text) }
        return null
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
        below: View? = null, typing: (String) -> Unit = {}, other: Pair<String, (String) -> String?>? = null, done: (String) -> Unit,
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
            .setPositiveButton(action, null).setNegativeButton("Cancelar", null).apply { if (other != null) setNeutralButton(other.first, null) }.create()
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
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { accept() }
            if (other != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val problem = other.second(field.text.toString().trim())
                if (problem == null) dialog.dismiss() else field.error = problem
            }
        }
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
            .setNegativeButton("Cancelar") { _, _ -> clash.cancel() }
            .setOnCancelListener { clash.cancel() }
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

    /**
     * Mantener pulsada la fila la levanta, y el asa de la derecha lo hace al momento. Las demás se
     * apartan mientras se mueve. Si se suelta sin haberla movido, [still].
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun makeDraggable(row: View, all: List<View>, scroll: ScrollView, still: () -> Unit, drop: (Int) -> Unit) {
        var startY = 0f
        var target = 0
        var lifted = false
        fun lift() {
            lifted = true
            dragging = true
            target = all.indexOf(row)
            scroll.requestDisallowInterceptTouchEvent(true)
            row.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            row.elevation = dp(8).toFloat()
            row.setBackgroundColor(Ui.CHIP)
        }
        row.setOnLongClickListener { if (!lifted) lift(); true }
        row.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    startY = e.rawY
                    if (e.x > view.width - dp(50)) lift()
                    lifted
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (lifted) {
                        val dy = e.rawY - startY
                        val mine = all.indexOf(row)
                        row.translationY = dy
                        val center = row.top + row.height / 2f + dy
                        target = all.indices.minByOrNull { kotlin.math.abs(all[it].top + all[it].height / 2f - center) } ?: mine
                        all.forEachIndexed { i, other ->
                            if (i != mine) {
                                val shift = if (i in (mine + 1)..target) -row.height else if (i in target until mine) row.height else 0
                                if (other.translationY != shift.toFloat() ) other.animate().translationY(shift.toFloat()).setDuration(90).start()
                            }
                        }
                    }
                    lifted
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    val was = lifted
                    if (was) {
                        val moved = kotlin.math.abs(e.rawY - startY) > dp(8)
                        lifted = false
                        dragging = false
                        view.isPressed = false
                        drawn.remove(sidebar)
                        val mine = all.indexOf(row)
                        if (e.actionMasked == android.view.MotionEvent.ACTION_UP && target != mine) drop(target)
                        else {
                            fillSidebar()
                            if (!moved && e.actionMasked == android.view.MotionEvent.ACTION_UP) still()
                        }
                    }
                    was
                }
                else -> lifted
            }
        }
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
        if (dragging) return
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
        val stars = ArrayList<View>()
        for (path in places) {
            val row = Ui.row(
                this, if (sidebarHistory) R.drawable.ic_history else R.drawable.ic_star,
                clearLabel(path, places),
            ) { go(path) }
            row.setOnLongClickListener {
                if (sidebarHistory) {
                    menu(it, "Añadir a favoritos" to { if (path !in Prefs.favorites) Prefs.toggleFavorite(path); render() },
                        "Borrar el historial" to { Prefs.clearHistory(); render() })
                }
                true
            }
            if (!sidebarHistory) {
                row.addView(android.widget.ImageView(this).apply { setImageResource(R.drawable.ic_drag); imageTintList = ColorStateList.valueOf(Ui.DIM) },
                    LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginStart = dp(8) })
                stars += row
                makeDraggable(row, stars, panel, { menu(row, "Quitar de favoritos" to { Prefs.toggleFavorite(path); render() }) }) { to ->
                    Prefs.moveFavorite(path, to)
                    render()
                }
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
            panel != null -> closePanel()
            sidebar != null -> closeSidebar()
            Browser.back() -> Unit
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_FOLDER = "folder"
        private const val BIG_FILE = 50_000_000L
        private const val PREVIEW = 7
        private const val MAX_ROWS = 60
    }

    /** Panel sobre la lista: lo copiado y su avance, o las carpetas donde pegar. */
    private class Panel(val kind: Kind, val shade: View, val body: LinearLayout, val added: List<Browser.Clip>) {
        enum class Kind { CLIPS, PLACES, ORDER }

        var total: TextView? = null
        val live = LinkedHashMap<Browser.Moving, Pair<TextView, ProgressBar>>()
    }
}
