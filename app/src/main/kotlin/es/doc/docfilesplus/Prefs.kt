package es.doc.docfilesplus

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Ajustes y listas de la persona. Se guardan al momento y se pueden exportar. */
object Prefs {
    enum class Sort { NAME, SIZE, DATE, TYPE }
    enum class TabsPlace { BOTTOM, TOP, SIDEBAR }

    private var store: SharedPreferences? = null

    var startFolder = "onedrive:"
        private set
    var tabs = listOf("onedrive:")
        private set
    var favorites = listOf<String>()
        private set
    var history = listOf<String>()
        private set

    /** Carpeta y nombres fijados en ella, en orden. */
    var pins = mapOf<String, List<String>>()
        private set
    var editors = mapOf<String, String>()
        private set
    var sort = Sort.NAME
        private set
    var ascending = true
        private set
    var foldersFirst = true
    var showHidden = false
    var showConnections = true
    var stripHistory = 5
    var textSize = 15
    var tabsPlace = TabsPlace.BOTTOM

    /** Cambia con cada modificación, para saber si hay que volver a pintar. */
    var version = 0
        private set

    @Synchronized
    fun load(context: Context) {
        if (store != null) return
        Servers.load(context)
        store = context.applicationContext.getSharedPreferences("ajustes", Context.MODE_PRIVATE)
        Parts.open(java.io.File(context.applicationContext.filesDir, "a-medias"))
        val saved = store?.getString("json", null)
        if (saved != null) runCatching { read(JSONObject(saved)) } else favorites = listOf("movil:", "movil:Download")
    }

    /** Copias en marcha, para avisar si se cortan. */
    var underway: String
        get() = store?.getString("copias", null).orEmpty()
        set(value) { store?.edit()?.putString("copias", value)?.apply() }

    @Synchronized
    fun save() {
        version++
        store?.edit()?.putString("json", write().toString())?.apply()
    }

    fun setStart(path: String) { startFolder = path; save() }
    fun setTabs(paths: List<String>) { if (paths != tabs) { tabs = paths; save() } }
    fun setSort(by: Sort) { ascending = if (sort == by) !ascending else true; sort = by; save() }
    fun setEditor(ext: String, app: String?) { editors = if (app == null) editors - ext else editors + (ext to app); save() }
    fun forgetEditors() { editors = emptyMap(); save() }

    fun visited(path: String) {
        history = (listOf(path) + (history - path)).take(HISTORY)
        save()
    }

    fun clearHistory() { history = emptyList(); save() }
    fun toggleFavorite(path: String) { favorites = if (path in favorites) favorites - path else favorites + path; save() }

    fun moveFavorite(path: String, to: Int) {
        val from = favorites.indexOf(path)
        if (from < 0 || to !in favorites.indices) return
        favorites = favorites.toMutableList().apply { add(to, removeAt(from)) }
        save()
    }

    fun setPinned(folder: String, names: List<String>, pinned: Boolean) {
        val rest = pins[folder].orEmpty() - names.toSet()
        val next = if (pinned) rest + names else rest
        pins = if (next.isEmpty()) pins - folder else pins + (folder to next)
        save()
    }

    /** Favoritos, fijados y pestañas siguen a lo que se mueve o cambia de nombre. */
    fun moved(from: String, to: String) {
        fun f(path: String) = Paths.moved(path, from, to)
        startFolder = f(startFolder)
        favorites = favorites.map(::f)
        history = history.map(::f).distinct()
        val names = pins.mapKeys { f(it.key) }.toMutableMap()
        val folder = Paths.parent(from)
        names[folder]?.let { list ->
            if (Paths.name(from) in list) {
                names[folder] = if (Paths.parent(to) == folder) {
                    list.map { if (it == Paths.name(from)) Paths.name(to) else it }
                } else {
                    list - Paths.name(from)
                }
            }
        }
        pins = names.filterValues { it.isNotEmpty() }
        save()
    }

    fun removed(path: String) {
        favorites = favorites.filterNot { Paths.inside(it, path) }
        history = history.filterNot { Paths.inside(it, path) }
        pins = pins.filterKeys { !Paths.inside(it, path) }
        setPinned(Paths.parent(path), listOf(Paths.name(path)), false)
    }

    private const val HISTORY = 30

    /** Las rutas llevan delante el sitio: onedrive:, movil:… */
    fun write(): JSONObject = JSONObject()
        .put("app", "DOCFiles+").put("formato", 1)
        .put("inicio", startFolder)
        .put("pestanas", paths(tabs)).put("favoritos", paths(favorites)).put("historial", paths(history))
        .put("fijados", JSONObject().also { o -> pins.forEach { (k, v) -> o.put(k, JSONArray(v)) } })
        .put("editores", JSONObject(editors))
        .put("orden", sort.name).put("ascendente", ascending)
        .put("carpetasPrimero", foldersFirst).put("ocultos", showHidden).put("conexiones", showConnections)
        .put("historialEnTira", stripHistory).put("letra", textSize).put("lugarPestanas", tabsPlace.name)

    private fun paths(list: List<String>) = JSONArray(list)

    /** Lee primero todo y solo entonces lo aplica: un archivo dañado no deja los ajustes a medias. */
    fun import(text: String) {
        val o = JSONObject(text)
        require(o.optString("app") == "DOCFiles+") { "El archivo no es de DOCFiles+" }
        read(o)
        save()
    }

    /** Los ajustes pueden venir de otro dispositivo, que tiene otras conexiones. */
    private fun known(path: String) = Paths.place(path).let { !Servers.isServer(it) || Servers.find(it) != null }

    private fun read(o: JSONObject) {
        fun path(s: String) = s.also { require(Paths.place(it).isNotEmpty()) { "Ruta no válida: $it" } }
        fun list(a: JSONArray?) = (0 until (a?.length() ?: 0)).map { a!!.getString(it) }
        val newTabs = list(o.optJSONArray("pestanas")).map(::path).filter(::known).ifEmpty { listOf("onedrive:") }
        val newFavorites = list(o.optJSONArray("favoritos")).map(::path).filter(::known)
        val newHistory = list(o.optJSONArray("historial")).map(::path).filter(::known)
        val pinned = o.optJSONObject("fijados") ?: JSONObject()
        val newPins = pinned.keys().asSequence().filter(::known).associate { path(it) to list(pinned.getJSONArray(it)) }
        val apps = o.optJSONObject("editores") ?: JSONObject()
        val newEditors = apps.keys().asSequence().associateWith { apps.getString(it) }
        val newSort = Sort.valueOf(o.optString("orden", Sort.NAME.name))
        val newStart = path(o.optString("inicio", "onedrive:")).takeIf(::known) ?: "onedrive:"
        val newPlace = TabsPlace.valueOf(o.optString("lugarPestanas", TabsPlace.BOTTOM.name))

        startFolder = newStart
        tabs = newTabs
        favorites = newFavorites
        history = newHistory
        pins = newPins
        editors = newEditors
        sort = newSort
        tabsPlace = newPlace
        ascending = o.optBoolean("ascendente", true)
        foldersFirst = o.optBoolean("carpetasPrimero", true)
        showHidden = o.optBoolean("ocultos", false)
        showConnections = o.optBoolean("conexiones", true)
        stripHistory = o.optInt("historialEnTira", 5).coerceIn(0, 20)
        textSize = o.optInt("letra", 15).coerceIn(11, 24)
    }
}
