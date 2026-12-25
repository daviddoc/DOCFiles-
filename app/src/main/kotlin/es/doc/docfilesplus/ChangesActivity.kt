package es.doc.docfilesplus

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** Estado de cada copia de trabajo y lo que se puede hacer con ella. */
class ChangesActivity : Activity() {
    private lateinit var adapter: ArrayAdapter<WorkItem>
    private var exporting: String? = null
    private val refresh = { load() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        exporting = savedInstanceState?.getString("exporting")
        actionBar?.setDisplayHomeAsUpEnabled(true)
        adapter = object : ArrayAdapter<WorkItem>(this, android.R.layout.simple_list_item_2, android.R.id.text1) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                val item = getItem(position) ?: return view
                view.findViewById<TextView>(android.R.id.text1).text = item.name
                view.findViewById<TextView>(android.R.id.text2).text =
                    "${label(item)} · ${DateUtils.getRelativeTimeSpanString(item.updated)}"
                return view
            }
        }
        val empty = TextView(this).apply {
            text = "No hay archivos editados"
            gravity = Gravity.CENTER
        }
        val list = ListView(this).apply {
            adapter = this@ChangesActivity.adapter
            emptyView = empty
            setOnItemClickListener { _, _, position, _ ->
                this@ChangesActivity.adapter.getItem(position)?.let(::showItem)
            }
        }
        setContentView(
            android.widget.FrameLayout(this).apply {
                addView(list)
                addView(empty)
            },
        )
    }

    override fun onStart() {
        super.onStart()
        Work.listeners.add(refresh)
        load()
        val app = applicationContext
        thread { runCatching { Work.syncer(app).scan() } }
    }

    override fun onStop() {
        Work.listeners.remove(refresh)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("exporting", exporting)
        super.onSaveInstanceState(outState)
    }

    override fun onNavigateUp(): Boolean {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
        return true
    }

    private fun load() {
        adapter.clear()
        adapter.addAll(Work.store(this).visible())
    }

    private fun label(item: WorkItem) = when (item.state) {
        SyncState.SYNCED -> "Subido"
        SyncState.PENDING -> "Pendiente"
        SyncState.UPLOADING -> "Subiendo"
        SyncState.CONFLICT -> "Conflicto: hay dos versiones"
        SyncState.ERROR -> "Sin subir"
    }

    private fun showItem(item: WorkItem) {
        val done = item.state == SyncState.SYNCED || item.state == SyncState.CONFLICT
        val details = buildString {
            append(label(item)).append("\n\n").append(Disks.show(item.full()))
            if (item.error.isNotEmpty()) append("\n\n").append(item.error)
            if (item.conflictOf.isNotEmpty()) {
                append("\n\nEl original cambió mientras lo editabas y sigue en ").append(Disks.show(item.full(item.conflictOf)))
            }
        }
        val actions = buildList<Pair<String, () -> Unit>> {
            add("Abrir con…" to { startEditor(item) })
            if (!done) add("Reintentar ahora" to { retry(item) })
            add("Guardar copia…" to { export(item) })
            add("Quitar del móvil" to { remove(item, done) })
        }
        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setMessage(details)
            .setPositiveButton("Acciones") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle(item.name)
                    .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
                    .show()
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun startEditor(item: WorkItem) {
        Work.openEditor(this, item, choose = true)
    }

    private fun retry(item: WorkItem) {
        val empty = Work.store(this).content(item.id).length() == 0L && item.baseSize > 0
        if (!empty) return retryNow()
        AlertDialog.Builder(this)
            .setTitle("El archivo está vacío")
            .setMessage("Si lo subes, el archivo de ${item.placeLabel} también quedará vacío.")
            .setPositiveButton("Subir vacío") { _, _ ->
                val app = applicationContext
                thread {
                    Work.syncer(app).confirmEmpty(item.id)
                    runOnUiThread { retryNow() }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun retryNow() {
        WatchService.start(this)
        Toast.makeText(this, "Subiendo…", Toast.LENGTH_SHORT).show()
    }

    private fun remove(item: WorkItem, done: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(if (done) "¿Quitar del móvil?" else "¿Perder los cambios?")
            .setMessage(
                if (done) {
                    "Se borra la copia de este móvil. El archivo sigue en ${item.placeLabel}. Cierra antes el editor si lo tienes abierto."
                } else {
                    "Los cambios de «${item.name}» no están en ${item.placeLabel}. Si lo quitas, no se podrán recuperar."
                },
            )
            .setPositiveButton(if (done) "Quitar" else "Perder los cambios") { _, _ ->
                val app = applicationContext
                thread {
                    val removed = Work.syncer(app).forget(item.id, force = !done)
                    Work.schedule(app)
                    if (!removed) {
                        runOnUiThread {
                            Toast.makeText(app, "Tiene cambios sin subir: no se ha quitado", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun export(item: WorkItem) {
        exporting = item.id
        @Suppress("DEPRECATION")
        startActivityForResult(
            Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(Work.mimeType(item.name))
                .putExtra(Intent.EXTRA_TITLE, item.name),
            1,
        )
    }

    @Deprecated("Sustituir cuando se adopte la interfaz definitiva")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val target = data?.data
        val id = exporting
        exporting = null
        if (resultCode != RESULT_OK || target == null || id == null) return
        val app = applicationContext
        thread {
            val text = runCatching {
                val out = app.contentResolver.openOutputStream(target, "w") ?: error("No se puede escribir ahí")
                out.use { Work.store(app).content(id).inputStream().use { input -> input.copyTo(it) } }
                "Copia guardada"
            }.getOrElse { "No se ha guardado la copia: ${it.message}" }
            runOnUiThread { Toast.makeText(app, text, Toast.LENGTH_LONG).show() }
        }
    }
}
