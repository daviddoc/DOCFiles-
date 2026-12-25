package es.doc.docfilesplus

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.Formatter
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Aplicaciones instaladas: abrir, desinstalar y guardar o compartir su APK. */
class AppsActivity : Activity() {
    private class App(val id: String, val name: String, val version: String, val size: Long, val updated: Long, val system: Boolean, val files: List<File>)
    private enum class Sort(val label: String) { NAME("Nombre"), SIZE("Tamaño"), UPDATED("Últimas actualizadas") }

    private var all = emptyList<App>()
    private var shown = emptyList<App>()
    private val chosen = LinkedHashSet<String>()
    private var system = false
    private var sort = Sort.NAME
    private var query = ""
    private val toRemove = ArrayDeque<String>()
    private lateinit var tabs: LinearLayout
    private lateinit var bar: LinearLayout
    private val adapter = Rows()
    private val icons = LruCache<String, Drawable>(150)
    private val loader = Executors.newFixedThreadPool(2)
    private fun dp(value: Int) = Ui.dp(this, value)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        tabs = LinearLayout(this).apply { setBackgroundColor(Ui.SURFACE) }
        bar = LinearLayout(this).apply { setBackgroundColor(Ui.SURFACE); gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(56) }
        val search = EditText(this).apply {
            hint = "Buscar una aplicación"
            isSingleLine = true
            textSize = 16f
            background = null
            setPadding(dp(16), 0, dp(16), 0)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable) {
                    query = s.toString()
                    draw()
                }
            })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BACKGROUND)
            isFocusableInTouchMode = true
            addView(tabs, LinearLayout.LayoutParams(Ui.MATCH, dp(48)))
            addView(ListView(context).apply {
                divider = null
                isFastScrollEnabled = true
                adapter = this@AppsActivity.adapter
            }, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
            addView(search, LinearLayout.LayoutParams(Ui.MATCH, dp(52)))
            addView(bar, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
        })
        draw()
        load()
    }

    override fun onDestroy() {
        loader.shutdown()
        super.onDestroy()
    }

    override fun onNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun load() {
        val manager = packageManager
        thread {
            @Suppress("DEPRECATION")
            val list = manager.getInstalledPackages(0).mapNotNull { info: PackageInfo ->
                val app = info.applicationInfo ?: return@mapNotNull null
                val files = (listOf(app.sourceDir) + app.splitSourceDirs.orEmpty()).filterNotNull().map(::File)
                App(
                    info.packageName, app.loadLabel(manager).toString(), info.versionName.orEmpty(), files.sumOf { it.length() },
                    info.lastUpdateTime, app.flags and ApplicationInfo.FLAG_SYSTEM != 0, files,
                )
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                all = list
                chosen.retainAll(list.map { it.id }.toSet())
                draw()
            }
        }
    }

    private fun draw() {
        val matches = Paths.matcher(query)
        val order: Comparator<App> = when (sort) {
            Sort.NAME -> Comparator { a, b -> Paths.natural.compare(a.name, b.name) }
            Sort.SIZE -> compareByDescending { it.size }
            Sort.UPDATED -> compareByDescending { it.updated }
        }
        shown = all.filter { (system || !it.system) && matches(it.name) }.sortedWith(order)
        title = if (chosen.isEmpty()) "Aplicaciones" else "${chosen.size} de ${shown.size}"
        tabs.removeAllViews()
        for ((label, value) in listOf("Descargadas" to false, "Todas" to true)) {
            tabs.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = Ui.ripple(0)
                addView(Ui.text(context, label, 15f, if (system == value) Ui.TEXT else Ui.DIM).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
                addView(View(context).apply { setBackgroundColor(if (system == value) Ui.ACCENT else Color.TRANSPARENT) }, LinearLayout.LayoutParams(Ui.MATCH, dp(3)))
                setOnClickListener { system = value; chosen.clear(); draw() }
            }, LinearLayout.LayoutParams(0, Ui.MATCH, 1f))
        }
        bar.removeAllViews()
        fun add(icon: Int, label: String, enabled: Boolean = true, action: () -> Unit) = bar.addView(
            Ui.button(this, icon, label) { action() }.apply { isEnabled = enabled; alpha = if (enabled) 1f else 0.35f },
            LinearLayout.LayoutParams(0, dp(52), 1f),
        )
        if (chosen.isEmpty()) {
            add(R.drawable.ic_sort, "Ordenar") {
                AlertDialog.Builder(this).setSingleChoiceItems(Sort.entries.map { it.label }.toTypedArray(), sort.ordinal) { dialog, which ->
                    sort = Sort.entries[which]
                    dialog.dismiss()
                    draw()
                }.show()
            }
            add(R.drawable.ic_all, "Seleccionar todo") { chosen += shown.map { it.id }; draw() }
        } else {
            add(R.drawable.ic_close, "Quitar la selección") { chosen.clear(); draw() }
            add(R.drawable.ic_download, "Guardar el APK en Descargas") { save() }
            add(R.drawable.ic_share, "Compartir el APK") { share() }
            add(R.drawable.ic_settings, "Información", chosen.size == 1) { info(chosen.first()) }
            add(R.drawable.ic_delete, "Desinstalar") { uninstall() }
        }
        adapter.notifyDataSetChanged()
    }

    private fun open(app: App) {
        val intent = packageManager.getLaunchIntentForPackage(app.id)
        if (intent == null) info(app.id) else startActivity(intent)
    }

    private fun info(id: String) = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$id")))

    /** Android pide confirmar cada una, así que van de una en una. */
    private fun uninstall() {
        toRemove.clear()
        toRemove += chosen
        nextRemoval()
    }

    @Suppress("DEPRECATION")
    private fun nextRemoval() {
        val id = toRemove.removeFirstOrNull()
        if (id == null) {
            load()
            return
        }
        startActivityForResult(Intent(Intent.ACTION_DELETE, Uri.parse("package:$id")).putExtra(Intent.EXTRA_RETURN_RESULT, true), 1)
    }

    @Deprecated("Sustituir junto con el resto de la navegación")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) = nextRemoval()

    /** Una app repartida en varios APK se guarda junta en un .apks, que es un ZIP. */
    private fun export(app: App, folder: File): File {
        val base = "${app.name} ${app.version}".map { if (it in "\"*:<>?/\\|" || it < ' ') '_' else it }.joinToString("").trim(' ', '.').take(120)
        val ext = if (app.files.size == 1) "apk" else "apks"
        folder.mkdirs()
        val target = File(folder, Paths.free("$base.$ext", false) { File(folder, it).exists() })
        if (app.files.size == 1) LocalDisk.copyFile(app.files[0], target, Watch()) else Archives.create(Archives.Kind.ZIP, app.files, target, null, Watch())
        return target
    }

    private fun work(label: String, block: (List<App>) -> List<File>, done: (List<File>) -> Unit) {
        val apps = all.filter { it.id in chosen }
        Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        thread {
            val result = runCatching { block(apps) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.onSuccess {
                    chosen.clear()
                    draw()
                    done(it)
                }.onFailure { AlertDialog.Builder(this).setTitle("No se ha podido").setMessage(it.message).setPositiveButton("Aceptar", null).show() }
            }
        }
    }

    private fun save() {
        if (!Disks.hasAccess(this)) {
            AlertDialog.Builder(this).setTitle("Falta el permiso")
                .setMessage("Entra antes en el almacenamiento del dispositivo, desde la barra lateral, y da el permiso.")
                .setPositiveButton("Aceptar", null).show()
            return
        }
        @Suppress("DEPRECATION")
        val folder = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        work("Guardando…", { apps -> apps.map { export(it, folder) } }) {
            Toast.makeText(this, "Guardado en Descargas: ${Browser.count(it.size)}", Toast.LENGTH_LONG).show()
        }
    }

    private fun share() {
        val folder = File(cacheDir, "${WorkProvider.SHARE}/${UUID.randomUUID()}")
        work("Preparando…", { apps -> apps.mapIndexed { i, app -> export(app, File(folder, "$i")) } }) { files ->
            val uris = ArrayList(files.map(WorkProvider::share))
            val send = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
                type = "application/octet-stream"
                if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                clipData = ClipData.newRawUri(files[0].name, uris[0]).also { clip -> uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) } }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }

    private fun toggle(app: App) {
        if (!chosen.remove(app.id)) chosen += app.id
        draw()
    }

    @Deprecated("Sustituir junto con el resto de la navegación")
    override fun onBackPressed() {
        if (chosen.isEmpty()) @Suppress("DEPRECATION") super.onBackPressed() else {
            chosen.clear()
            draw()
        }
    }

    private inner class Rows : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView as? LinearLayout ?: create()
            val app = shown[position]
            val icon = view.getChildAt(0) as ImageView
            val texts = view.getChildAt(1) as LinearLayout
            (texts.getChildAt(0) as TextView).text = app.name
            (texts.getChildAt(1) as TextView).text = "${Formatter.formatShortFileSize(this@AppsActivity, app.size)}   ${app.version}"
            icon.contentDescription = "Seleccionar ${app.name}"
            icon.setOnClickListener { toggle(app) }
            view.setOnClickListener { if (chosen.isEmpty()) open(app) else toggle(app) }
            view.setOnLongClickListener { toggle(app); true }
            view.setBackgroundColor(if (app.id in chosen) Ui.SELECTED else if (position % 2 == 1) Ui.ODD else Ui.BACKGROUND)
            icon.tag = app.id
            val known = icons.get(app.id)
            icon.setImageDrawable(known)
            if (known == null && !loader.isShutdown) {
                loader.execute {
                    val drawable = runCatching { packageManager.getApplicationIcon(app.id) }.getOrNull() ?: return@execute
                    runOnUiThread {
                        icons.put(app.id, drawable)
                        if (icon.tag == app.id) icon.setImageDrawable(drawable)
                    }
                }
            }
            return view
        }

        private fun create() = LinearLayout(this@AppsActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            addView(ImageView(context).apply { setPadding(dp(12), dp(10), dp(12), dp(10)) }, LinearLayout.LayoutParams(dp(68), dp(64)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, dp(14), 0)
                addView(Ui.text(context, "", 16f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                addView(Ui.text(context, "", 13f, Ui.DIM).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
            }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        }
    }
}
