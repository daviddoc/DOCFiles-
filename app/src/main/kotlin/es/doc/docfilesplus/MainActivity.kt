package es.doc.docfilesplus

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Pantalla de pruebas de la fase 0. No es la interfaz definitiva. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var connect: Button
    private lateinit var test: Button
    private lateinit var changes: Button
    private val workChanged = { render() }
    private lateinit var list: ListView
    private lateinit var adapter: ArrayAdapter<RemoteItem>
    private var askedNotifications = false
    private var isResumedNow = false
    private var shownItems: List<RemoteItem>? = null
    private var shownQuestion: Session.Question? = null
    private val dates = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildLayout()
    }

    override fun onStart() {
        super.onStart()
        Session.onChange = ::render
        Work.listeners.add(workChanged)
        Session.start(this)
        render()
    }

    override fun onStop() {
        Session.onChange = null
        Work.listeners.remove(workChanged)
        super.onStop()
    }

    private fun buildLayout() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        status = TextView(this).apply {
            textSize = 16f
            setPadding(pad, pad, pad, pad / 2)
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
        }
        connect = Button(this).apply { setOnClickListener { onConnectClick() } }
        test = Button(this).apply {
            text = "Probar subida"
            setOnClickListener { confirmTest() }
        }
        val info = Button(this).apply {
            text = "Diagnóstico"
            setOnClickListener { diagnostics() }
        }
        changes = Button(this).apply {
            setOnClickListener { startActivity(Intent(this@MainActivity, ChangesActivity::class.java)) }
        }
        fun row(vararg row: Button) = LinearLayout(this).apply {
            setPadding(pad / 2, 0, pad / 2, 0)
            for (button in row) addView(button, LinearLayout.LayoutParams(0, wrap, 1f))
        }
        adapter = object : ArrayAdapter<RemoteItem>(
            this, android.R.layout.simple_list_item_2, android.R.id.text1,
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                val item = getItem(position) ?: return view
                view.findViewById<TextView>(android.R.id.text1).text =
                    if (item.isDir) "📁 ${item.name}" else item.name
                view.findViewById<TextView>(android.R.id.text2).text = describe(item)
                return view
            }
        }
        list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, position, _ ->
                this@MainActivity.adapter.getItem(position)?.let(::onItemClick)
            }
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(status, LinearLayout.LayoutParams(match, wrap))
                addView(progress, LinearLayout.LayoutParams(match, wrap))
                addView(row(connect, changes), LinearLayout.LayoutParams(match, wrap))
                addView(row(test, info), LinearLayout.LayoutParams(match, wrap))
                addView(list, LinearLayout.LayoutParams(match, 0, 1f))
            },
        )
    }

    private fun render() {
        val busy = Session.busy
        val waiting = busy != null || Session.connecting
        status.text = when {
            Session.connecting ->
                "Inicia sesión en el navegador y vuelve aquí.\n" +
                    "Si Microsoft pide la aprobación de un administrador, vuelve y pulsa Cancelar."
            busy != null -> busy
            !Session.started -> "El motor no está iniciado"
            !Session.connected -> "OneDrive no está conectado"
            else -> "OneDrive/${Session.path}"
        }
        progress.visibility = if (waiting) View.VISIBLE else View.INVISIBLE
        connect.text = when {
            Session.connecting -> "Cancelar"
            Session.connected -> "Desconectar"
            !Session.started -> "Reintentar"
            else -> "Conectar"
        }
        connect.isEnabled = busy == null
        test.isEnabled = Session.connected && !waiting
        list.isEnabled = !waiting
        val unsent = Work.store(this).visible().count {
            it.state != SyncState.SYNCED && it.state != SyncState.CONFLICT
        }
        changes.text = if (unsent == 0) "Cambios" else "Cambios ($unsent sin subir)"

        if (shownItems !== Session.items) {
            shownItems = Session.items
            adapter.clear()
            adapter.addAll(Session.items)
            list.setSelection(0)
        }
        Session.authUrl?.let {
            Session.authUrlOpened()
            openBrowser(it)
        }
        Session.question?.let(::showQuestion)
        Session.message?.let { (title, text) ->
            Session.message = null
            show(title, text)
        }
    }

    private fun describe(item: RemoteItem): String {
        val date = runCatching { dates.format(Instant.parse(item.modified)) }.getOrDefault("")
        return if (item.isDir) date else "${Formatter.formatFileSize(this, item.size)} · $date"
    }

    private fun onConnectClick() {
        when {
            Session.connecting -> Session.cancelConnect()
            !Session.started -> Session.start(this)
            Session.connected -> AlertDialog.Builder(this)
                .setTitle("¿Desconectar OneDrive?")
                .setMessage("Se borra la sesión de este móvil. Tus archivos no cambian.")
                .setPositiveButton("Desconectar") { _, _ -> Session.disconnect(this) }
                .setNegativeButton("Cancelar", null)
                .show()
            else -> Session.connect(this)
        }
    }

    private fun onItemClick(item: RemoteItem) {
        if (item.isDir) {
            Session.open(item.path)
            return
        }
        if (Work.canEdit(item.path)) {
            edit(item)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setMessage(
                "Por ahora solo se editan archivos de ${OneDrive.TEST_FOLDER}, y no los de Office ni HTML.\n\n" +
                    "Puedes descargarlo para comprobar la lectura. Se borrará del móvil al terminar.",
            )
            .setPositiveButton("Descargar") { _, _ -> Session.download(this, item) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun edit(item: RemoteItem) {
        // Sin este permiso, la app sube igual, pero no puede avisar en la barra de Android.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !askedNotifications
        ) {
            askedNotifications = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            return
        }
        Session.edit(this, item) { work ->
            // Si la persona ha salido mientras se preparaba, no se abre nada por sorpresa.
            if (!isResumedNow) return@edit
            WatchService.start(this)
            startActivity(Work.editIntent(work))
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            show("Sin avisos", "Verás el estado de las subidas solo en «Cambios». Toca otra vez el archivo para abrirlo.")
        } else {
            show("Avisos activados", "Toca otra vez el archivo para abrirlo.")
        }
    }

    override fun onResume() {
        super.onResume()
        isResumedNow = true
    }

    override fun onPause() {
        isResumedNow = false
        super.onPause()
    }

    private fun confirmTest() {
        AlertDialog.Builder(this)
            .setTitle("Prueba de subida")
            .setMessage(
                "Se creará en tu OneDrive la carpeta ${OneDrive.TEST_FOLDER} con un archivo de texto de unos " +
                    "110 KB. No se toca ningún otro archivo.",
            )
            .setPositiveButton("Empezar") { _, _ -> Session.roundTrip(this) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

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
        AlertDialog.Builder(this)
            .setTitle(question.title)
            .setItems(question.options.map { it.label }.toTypedArray()) { _, which ->
                question.answer(question.options[which].value)
            }
            .setOnCancelListener { question.cancel() }
            .show()
    }

    private fun diagnostics() = Session.run("Midiendo…", work = {
        val version = runCatching { Engine.call("core/version").optString("version") }.getOrDefault("no iniciado")
        val memory = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        val app = packageManager.getPackageInfo(packageName, 0).versionName
        val apk = java.io.File(applicationInfo.sourceDir).length()
        """
        DOCFiles+ $app
        Rclone $version
        APK: ${apk / 1_048_576} MB
        Memoria en uso: ${memory.totalPss / 1024} MB
        OneDrive: ${if (Session.connected) "conectado" else "no conectado"}
        Nombre en los conflictos: ${Work.deviceName(this)}
        ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}
        """.trimIndent()
    }) { text ->
        AlertDialog.Builder(this)
            .setTitle("Diagnóstico")
            .setMessage(text)
            .setPositiveButton("Copiar") { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("Diagnóstico", text))
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun show(title: String, text: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("Aceptar", null).show()
    }

    @Deprecated("La interfaz definitiva usará la navegación nueva de Android")
    override fun onBackPressed() {
        when {
            Session.busy != null -> Unit
            Session.path.isNotEmpty() -> Session.open(Session.path.substringBeforeLast('/', ""))
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }
}
