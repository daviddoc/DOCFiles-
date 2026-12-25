package es.doc.docfilesplus

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import kotlin.concurrent.thread

/** Lo borrado de este dispositivo. Lo de OneDrive está en su propia papelera, en la web. */
class TrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        Disks.refresh(this)
        load()
    }

    override fun onNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun load() {
        val disks = Disks.local
        thread {
            val entries = disks.flatMap { disk -> runCatching { disk.trash.list() }.getOrDefault(emptyList()).map { disk to it } }
                .sortedByDescending { it.second.deleted }
            runOnUiThread { if (!isDestroyed) show(entries) }
        }
    }

    private fun show(entries: List<Pair<LocalDisk, LocalTrash.Entry>>) {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val pad = Ui.dp(this, 16)
        column.addView(Ui.text(this, "Lo borrado se guarda 30 días. Lo que borres de OneDrive está en la papelera de OneDrive, en su web.", 14f, Ui.DIM)
            .apply { setPadding(pad, pad, pad, pad) })
        if (entries.isEmpty()) {
            column.addView(Ui.text(this, "La papelera está vacía", 16f, Ui.DIM).apply {
                gravity = Gravity.CENTER
                setPadding(pad, pad * 3, pad, pad)
            })
        } else {
            val total = entries.sumOf { it.second.size }
            column.addView(Ui.chip(this, "Vaciar (${Formatter.formatShortFileSize(this, total)})", R.drawable.ic_delete) {
                confirm("¿Vaciar la papelera?", "Se borran ${Browser.count(entries.size)} para siempre.") {
                    entries.forEach { (disk, entry) -> disk.trash.erase(entry) }
                    null
                }
            }.apply {
                (layoutParams as LinearLayout.LayoutParams).apply {
                    marginStart = pad
                    bottomMargin = pad / 2
                }
            })
        }
        for ((disk, entry) in entries) {
            val note = "${Formatter.formatShortFileSize(this, entry.size)}\n${DateUtils.getRelativeTimeSpanString(entry.deleted)}"
            column.addView(Ui.row(this, if (entry.isDir) R.drawable.ic_folder else R.drawable.ic_delete, entry.name, note) {
                AlertDialog.Builder(this).setTitle(entry.name)
                    .setMessage("Estaba en ${disk.label}/${Paths.parent(entry.origin)}")
                    .setPositiveButton("Recuperar") { _, _ -> run { "Recuperado en ${disk.label}/${disk.trash.restore(entry)}" } }
                    .setNeutralButton("Borrar para siempre") { _, _ ->
                        confirm("¿Borrar para siempre?", "«${entry.name}» no se podrá recuperar.") {
                            disk.trash.erase(entry)
                            null
                        }
                    }
                    .setNegativeButton("Cerrar", null)
                    .show()
            })
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Ui.BACKGROUND)
            addView(column)
        })
    }

    private fun confirm(title: String, text: String, action: () -> String?) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text)
            .setPositiveButton("Borrar") { _, _ -> run(action) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun run(action: () -> String?) {
        val app = applicationContext
        thread {
            val text = runCatching(action).getOrElse { "No se ha podido: ${it.message}" }
            runOnUiThread {
                if (text != null) Toast.makeText(app, text, Toast.LENGTH_LONG).show()
                if (!isDestroyed) load()
            }
        }
    }
}
