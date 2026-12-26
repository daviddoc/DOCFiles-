package es.doc.docfilesplus

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import java.io.File
import java.time.LocalDate
import kotlin.concurrent.thread

class SettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.load(this)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        draw()
    }

    override fun onNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun draw() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun row(title: String, note: String = "", action: () -> Unit) = column.addView(Ui.row(this, 0, title, note, action = action))
        fun switch(title: String, on: Boolean, set: (Boolean) -> Unit) = row(title, if (on) "Sí" else "No") {
            set(!on)
            Prefs.save()
            draw()
        }
        fun number(title: String, now: Int, options: List<Int>, set: (Int) -> Unit) = row(title, "$now") {
            choose(title, options.map { "$it" }, options.indexOf(now)) { set(options[it]) }
        }

        row("Carpeta al abrir la app", Disks.label(Prefs.startFolder)) {
            message("Carpeta al abrir la app", "Ve a la carpeta que quieras, pulsa ⋮ y elige «Abrir la app siempre aquí».")
        }
        row("Pestañas", place(Prefs.tabsPlace)) {
            val options = Prefs.TabsPlace.entries
            choose("Pestañas", options.map(::place), Prefs.tabsPlace.ordinal) { Prefs.tabsPlace = options[it] }
        }
        number("Carpetas del historial al copiar o cortar", Prefs.stripHistory, (0..10).toList()) { Prefs.stripHistory = it }
        switch("Conexiones en la barra lateral", Prefs.showConnections) { Prefs.showConnections = it }
        row("Vista de las carpetas", Prefs.view.label) {
            val options = Prefs.View.entries
            choose("Vista de las carpetas", options.map { it.label }, Prefs.view.ordinal) { Prefs.view = options[it] }
        }
        switch("Carpetas primero", Prefs.foldersFirst) { Prefs.foldersFirst = it }
        switch("Mostrar los ocultos", Prefs.showHidden) { Prefs.showHidden = it }
        number("Tamaño de letra de la lista", Prefs.textSize, (11..24).toList()) { Prefs.textSize = it }
        row("Olvidar con qué app se abre cada tipo", "${Prefs.editors.size}") {
            Prefs.forgetEditors()
            draw()
        }
        column.addView(Ui.line(this))

        row("Guardar los ajustes en un archivo") {
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json")
                    .putExtra(Intent.EXTRA_TITLE, "DOCFiles+ ajustes ${LocalDate.now()}.json"),
                SAVE,
            )
        }
        row("Traer los ajustes de un archivo") {
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                LOAD,
            )
        }
        column.addView(Ui.line(this))

        if (Session.connected) {
            row("Desconectar OneDrive") {
                AlertDialog.Builder(this)
                    .setTitle("¿Desconectar OneDrive?")
                    .setMessage("Se borra la sesión de este dispositivo. Tus archivos no cambian.")
                    .setPositiveButton("Desconectar") { _, _ ->
                        Session.disconnect(applicationContext)
                        finish()
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
        }
        row("Buscar actualizaciones", Update.version(this)) { searchUpdate() }
        row("Diagnóstico") { diagnostics() }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Ui.BACKGROUND)
            addView(column)
        })
    }

    private fun place(place: Prefs.TabsPlace) = when (place) {
        Prefs.TabsPlace.BOTTOM -> "Abajo"
        Prefs.TabsPlace.TOP -> "Arriba"
        Prefs.TabsPlace.SIDEBAR -> "Solo en la barra lateral"
    }

    private fun choose(title: String, options: List<String>, now: Int, set: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(options.toTypedArray(), now) { dialog, which ->
                set(which)
                Prefs.save()
                dialog.dismiss()
                draw()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun message(title: String, text: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("Aceptar", null).show()
    }

    @Deprecated("Sustituir junto con el resto de la navegación")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        val app = applicationContext
        thread {
            val result = runCatching {
                if (requestCode == SAVE) {
                    val out = app.contentResolver.openOutputStream(uri, "wt") ?: error("No se puede escribir ahí")
                    out.use { it.write(Prefs.write().toString(2).toByteArray()) }
                    null
                } else {
                    val input = app.contentResolver.openInputStream(uri) ?: error("No se puede leer")
                    // Unos ajustes ocupan pocos KB; así un archivo equivocado no agota la memoria.
                    val bytes = input.use { it.readNBytesCompat(1_000_000) }
                    String(bytes)
                }
            }
            runOnUiThread {
                val text = result.mapCatching { json ->
                    if (json == null) {
                        "Ajustes guardados"
                    } else {
                        Prefs.import(json)
                        Browser.start(again = true)
                        if (!isDestroyed) draw()
                        "Ajustes cambiados"
                    }
                }.getOrElse { "No se ha podido: ${it.message}" }
                Toast.makeText(app, text, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = read(buffer)
            if (read < 0) return out.toByteArray()
            out.write(buffer, 0, read)
            require(out.size() <= limit) { "El archivo es demasiado grande" }
        }
    }

    private fun searchUpdate() {
        android.widget.Toast.makeText(this, "Comprobando…", android.widget.Toast.LENGTH_SHORT).show()
        Update.search(applicationContext) { problem ->
            if (isDestroyed) return@search
            if (problem != null) return@search message("Actualizaciones", problem)
            // El avance se ve sobre la lista de archivos.
            if (Update.state != Update.State.FOUND) return@search finish()
            AlertDialog.Builder(this).setTitle("Compilación ${Update.found?.build} disponible")
                .setMessage("Tienes la ${Update.version(this)}.\n\nSe instala encima, sin perder conexiones, ajustes ni cambios sin subir.")
                .setPositiveButton("Descargar") { _, _ ->
                    Update.download(this)
                    finish()
                }
                .setNeutralButton("En el navegador") { _, _ -> Update.openInBrowser(this) }
                .setNegativeButton("Ahora no", null)
                .show()
        }
    }

    private fun diagnostics() {
        val app = applicationContext
        thread {
            val rclone = runCatching { Engine.call("core/version").optString("version") }.getOrDefault("no iniciado")
            val memory = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
            val text = """
                DOCFiles+ ${Update.version(app)}
                Rclone $rclone
                APK: ${File(app.applicationInfo.sourceDir).length() / 1_048_576} MB
                Memoria en uso: ${memory.totalPss / 1024} MB
                OneDrive: ${if (Session.connected) "conectado" else "no conectado"}
                Nombre en los conflictos: ${Work.deviceName(app)}
                ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}
            """.trimIndent() + OpenLog.text().let { if (it.isEmpty()) "" else "\n\nLo último que ha pedido Office:\n$it" }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                AlertDialog.Builder(this).setTitle("Diagnóstico").setMessage(text)
                    .setPositiveButton("Copiar") { _, _ ->
                        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Diagnóstico", text))
                    }
                    .setNegativeButton("Cerrar", null)
                    .show()
            }
        }
    }

    private companion object {
        const val SAVE = 1
        const val LOAD = 2
    }
}
