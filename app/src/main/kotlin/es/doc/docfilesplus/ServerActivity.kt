package es.doc.docfilesplus

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.IOException
import kotlin.concurrent.thread

/** Añadir o cambiar una conexión. */
class ServerActivity : Activity() {
    private var old: Server? = null
    private lateinit var type: RadioGroup
    private lateinit var host: EditText
    private lateinit var user: EditText
    private lateinit var password: EditText
    private lateinit var label: EditText
    private lateinit var port: EditText
    private lateinit var folder: EditText
    private lateinit var domain: EditText
    private lateinit var more: LinearLayout
    private lateinit var connect: TextView
    private lateinit var progress: ProgressBar
    private lateinit var foundList: LinearLayout
    private lateinit var scan: TextView
    private val found = ArrayList<Discover.Found>()
    private var busy = false
    private fun dp(value: Int) = Ui.dp(this, value)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        Servers.load(this)
        old = intent.getStringExtra(EXTRA_ID)?.let(Servers::find)
        title = if (old == null) "Añadir conexión" else "Editar conexión"
        val chosen = old?.type ?: Server.Type.valueOf(intent.getStringExtra(EXTRA_TYPE) ?: Server.Type.SMB.name)
        if (chosen.cloud) return buildCloud(chosen)

        fun field(hint: String, value: String?, kind: Int = InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) = EditText(this).apply {
            this.hint = hint
            setText(value.orEmpty())
            isSingleLine = true
            textSize = 16f
            minHeight = dp(50)
            inputType = InputType.TYPE_CLASS_TEXT or kind
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        type = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            Server.Type.network.forEachIndexed { i, t ->
                addView(RadioButton(context).apply { id = i + 1; text = t.title; textSize = 16f; setPadding(0, 0, dp(28), 0) })
            }
            check((old?.type ?: Server.Type.SMB).ordinal + 1)
            setOnCheckedChangeListener { _, _ -> showType() }
        }
        host = field("Servidor: nombre o dirección", old?.host, InputType.TYPE_TEXT_VARIATION_URI)
        user = field("Usuario (vacío: invitado)", old?.user)
        password = field(
            if (old == null) "Contraseña" else "Contraseña (vacía: la de ahora)", "", InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        // Android pone letra de ancho fijo a las contraseñas.
        password.typeface = host.typeface
        label = field("Nombre en DOCFiles+ (opcional)", old?.label, InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        port = field("Puerto", old?.port?.toString()).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        folder = field("Carpeta del servidor (opcional)", old?.folder)
        domain = field("Dominio (opcional)", old?.domain)
        more = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            listOf(port, folder, domain).forEach(::addView)
            visibility = if (old == null) View.GONE else View.VISIBLE
        }
        connect = Ui.chip(this, "Conectar", 0, Ui.ACCENT) { start() }.apply { gravity = Gravity.CENTER }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true; visibility = View.INVISIBLE }
        foundList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scan = Ui.chip(this, "Buscar equipos en la red", R.drawable.ic_filter) { search() }

        val pad = dp(18)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BACKGROUND)
            addView(progress, LinearLayout.LayoutParams(Ui.MATCH, dp(3)))
            addView(ScrollView(context).apply {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(pad, dp(12), pad, pad)
                    if (old == null) {
                        addView(scan)
                        addView(foundList)
                        addView(Ui.line(context))
                    }
                    listOf(type, host, user, password, label).forEach(::addView)
                    if (old == null) {
                        addView(Ui.text(context, "Más opciones", 15f, Ui.DIM).apply {
                            minHeight = dp(46)
                            gravity = Gravity.CENTER_VERTICAL
                            background = Ui.ripple(0)
                            setOnClickListener { more.visibility = if (more.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
                        })
                    }
                    addView(more)
                    addView(connect, LinearLayout.LayoutParams(Ui.MATCH, dp(50)).apply { topMargin = dp(16) })
                })
            }, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        })
        showType()
        if (old == null) search()
    }

    /** Google Drive y kDrive: la sesión se inicia en el navegador, así que casi no hay nada que rellenar. */
    private fun buildCloud(kind: Server.Type) {
        if (old == null) title = "Añadir ${kind.title}"
        fun field(hint: String, value: String = "") = EditText(this).apply {
            this.hint = hint
            setText(value)
            isSingleLine = true
            textSize = 16f
            minHeight = dp(50)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val name = field("Nombre en DOCFiles+", old?.label ?: free(kind.title))
        val google = kind == Server.Type.GDRIVE
        val first = field(if (google) "ID de cliente" else "Número o dirección web del kDrive")
        val second = field("Secreto del cliente")
        fun server() = Server(
            old?.id ?: Servers.newId(), kind, name.text.toString().trim().replace(Regex("[:/\\\\]"), " ").ifEmpty { kind.title }, "", 0, "",
        )
        fun login() {
            val options = JSONObject()
            val value = first.text.toString().trim()
            if (google) {
                options.put("scope", "drive").put("show_all_gdocs", "true")
                if (value.isNotEmpty() != second.text.isNotBlank()) {
                    second.error = "Hacen falta el ID y el secreto"
                    return
                }
                if (value.isNotEmpty()) options.put("client_id", value).put("client_secret", second.text.toString().trim())
            } else if (value.isNotEmpty()) {
                options.put("drive_id", Servers.driveNumber(value) ?: run {
                    first.error = "Ahí no está el número: va detrás de «/drive/»"
                    return
                })
            }
            fun go() {
                Session.connect(this, server(), options)
                finish()
            }
            if (!google || value.isNotEmpty()) return go()
            AlertDialog.Builder(this).setTitle("Sin identificador propio")
                .setMessage("Google está rechazando a los usuarios nuevos que entran con el identificador compartido de Rclone. Es probable que veas «Acceso bloqueado».")
                .setPositiveButton("Probar igualmente") { _, _ -> go() }
                .setNegativeButton("Volver", null)
                .show()
        }
        val pad = dp(18)
        fun note(text: String) = Ui.text(this, text, 14f, Ui.DIM).apply { setPadding(0, dp(10), 0, dp(6)) }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Ui.BACKGROUND)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, dp(12), pad, pad)
                addView(name)
                if (old != null) {
                    addView(Ui.chip(context, "Guardar el nombre", 0) {
                        Servers.put(server())
                        finish()
                    }.apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(Ui.MATCH, dp(50)).apply { topMargin = dp(10) })
                    addView(Ui.line(context))
                }
                addView(Ui.chip(context, if (old == null) "Iniciar sesión" else "Volver a iniciar sesión", 0, Ui.ACCENT) { login() }
                    .apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(Ui.MATCH, dp(50)).apply { topMargin = dp(10) })
                addView(note("Se abrirá el navegador. Al terminar, vuelve a DOCFiles+."))
                addView(Ui.line(context))
                if (google) {
                    addView(note("Google pide que uses tu propio identificador. Es gratis y se hace una sola vez, con cualquier cuenta de Google. Sigue los pasos en orden:"))
                    for ((text, link) in listOf(
                        "1. Crear un proyecto (el nombre da igual)" to "projectcreate",
                        "2. Activar la API de Google Drive: pulsa «Habilitar»" to "apis/library/drive.googleapis.com",
                        "3. Pantalla de consentimiento: «Comenzar», público «Externo»" to "auth/overview",
                        "4. Público: pulsa «Publicar aplicación»" to "auth/audience",
                        "5. Crear el cliente: tipo «Aplicación de escritorio». Descarga el JSON" to "auth/clients/create",
                    )) {
                        addView(Ui.row(context, R.drawable.ic_enter, text) {
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://console.cloud.google.com/$link")))
                            } catch (e: ActivityNotFoundException) {
                                AlertDialog.Builder(context).setMessage("Hace falta un navegador.").setPositiveButton("Aceptar", null).show()
                            }
                        })
                    }
                    addView(Ui.chip(context, "6. Cargar el JSON descargado", R.drawable.ic_upload) {
                        jsonFields = first to second
                        @Suppress("DEPRECATION")
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 1)
                    })
                }
                addView(note(
                    if (google) "O pega aquí los dos datos. Al entrar, Google avisará de que no ha verificado la aplicación: es la tuya. Toca «Configuración avanzada» y continúa."
                    else "Solo si no se encuentra tu kDrive o tienes varios: abre la web de kDrive y copia aquí su dirección.",
                ))
                addView(first)
                if (google) addView(second)
            })
        })
    }

    private var jsonFields: Pair<EditText, EditText>? = null

    @Deprecated("Sustituir junto con el resto de la navegación")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val (id, secret) = jsonFields ?: return
        val uri = data?.data ?: return
        val client = runCatching {
            val text = contentResolver.openInputStream(uri)!!.use { it.readNBytesCompat(100_000) }
            JSONObject(text).let { it.optJSONObject("installed") ?: it.getJSONObject("web") }
        }.getOrNull()
        if (client == null || client.optString("client_secret").isEmpty()) {
            AlertDialog.Builder(this).setTitle("Ese archivo no vale")
                .setMessage("Tiene que ser el JSON que se descarga al crear el cliente. Se llama «client_secret_….json».")
                .setPositiveButton("Aceptar", null).show()
            return
        }
        id.setText(client.getString("client_id"))
        secret.setText(client.getString("client_secret"))
        android.widget.Toast.makeText(this, "Cargado. Ya puedes iniciar sesión", android.widget.Toast.LENGTH_LONG).show()
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): String {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val read = read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toString("UTF-8")
    }

    /** «Google Drive» o, si ya hay una, «Google Drive 2». */
    private fun free(name: String): String {
        val taken = Servers.list.map { it.label.lowercase() }
        return if (name.lowercase() !in taken) name else (2..99).map { "$name $it" }.first { it.lowercase() !in taken }
    }

    override fun onNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun chosenType() = Server.Type.network[type.checkedRadioButtonId - 1]
    private fun showType() {
        domain.visibility = if (chosenType() == Server.Type.SMB) View.VISIBLE else View.GONE
        port.hint = "Puerto (${chosenType().port})"
    }

    private fun search() {
        scan.isEnabled = false
        scan.text = "Buscando…"
        found.clear()
        foundList.removeAllViews()
        val app = applicationContext
        thread {
            val result = runCatching { Discover.run(app) { runOnUiThread { if (!isDestroyed) show(it) } } }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                scan.isEnabled = true
                scan.text = "Buscar de nuevo"
                val text = when {
                    result.getOrNull() != true -> "Conéctate a la Wi-Fi para buscar equipos, o escribe el servidor debajo."
                    found.isEmpty() -> "No se ha encontrado ningún equipo. Puedes escribir el servidor debajo."
                    else -> return@runOnUiThread
                }
                foundList.addView(Ui.text(this, text, 14f, Ui.DIM).apply { setPadding(0, dp(10), 0, dp(6)) })
            }
        }
    }

    private fun show(item: Discover.Found) {
        found += item
        foundList.addView(Ui.row(this, R.drawable.ic_server, item.name, "${item.type.title}\n${item.host}") {
            type.check(item.type.ordinal + 1)
            host.setText(item.host)
            port.setText("")
            if (item.name != item.host) label.setText(item.name)
            user.requestFocus()
        })
    }

    /** Lee los campos. Admite que se pegue una dirección entera, como smb://servidor/carpeta. */
    private fun read(): Server? {
        var address = host.text.toString().trim().replace('\\', '/')
        Server.Type.network.forEach { t ->
            if (address.startsWith("${t.name}://", true)) type.check(t.ordinal + 1)
        }
        address = address.substringAfter("://").trim('/')
        val path = address.substringAfter('/', "")
        var name = address.substringBefore('/')
        var number = port.text.toString().toIntOrNull()
        if (name.count { it == ':' } == 1) {
            number = name.substringAfter(':').toIntOrNull() ?: number
            name = name.substringBefore(':')
        }
        if (name.isEmpty() || name.any { it.isWhitespace() }) {
            host.error = "Escribe el nombre o la dirección del servidor"
            host.requestFocus()
            return null
        }
        if (number != null && number !in 1..65535) {
            more.visibility = View.VISIBLE
            port.error = "El puerto va de 1 a 65535"
            return null
        }
        val kind = chosenType()
        val shown = label.text.toString().trim().replace(Regex("[:/\\\\]"), " ").ifEmpty { name }
        return Server(
            old?.id ?: Servers.newId(), kind, shown, name, number ?: kind.port, user.text.toString().trim(),
            domain.text.toString().trim(), folder.text.toString().trim().replace('\\', '/').trim('/').ifEmpty { path },
        )
    }

    private fun start() {
        if (busy) return
        val server = read() ?: return
        val typed = password.text.toString()
        // Con la contraseña vacía al editar, vale la que ya está guardada.
        val secret = if (old != null && typed.isEmpty() && server.user == old!!.user) null else typed
        if (server.type == Server.Type.SMB) return save(server, secret)
        if (server.port == 990) return save(server.copy(security = Server.Security.IMPLICIT), secret)
        work({ Discover.offersTls(server.host, server.port) }) { tls ->
            if (tls) return@work save(server.copy(security = Server.Security.EXPLICIT), secret)
            if (server.user.isEmpty()) return@work save(server, secret)
            AlertDialog.Builder(this)
                .setTitle("Este servidor no cifra la conexión")
                .setMessage("Quien esté en la misma red podría ver tu contraseña y los archivos. Úsalo solo en una red de confianza.")
                .setPositiveButton("Conectar") { _, _ -> save(server, secret) }
                .setNegativeButton("Cancelar", null)
                .show()
        }
    }

    private fun save(server: Server, secret: String?) = work({
        server.probe()
        Engine.start(applicationContext)
        Servers.save(server, secret)
    }, { error ->
        val text = error.message.orEmpty()
        val certificate = !server.trust && server.security != Server.Security.NONE && ("x509" in text || "certificate" in text)
        if (certificate) askTrust(server, secret)
        certificate
    }) {
        Browser.reload()
        // Al entrar, se ve ya el contenido.
        if (old == null) Browser.go("${server.id}:")
        finish()
    }

    private fun askTrust(server: Server, secret: String?) {
        AlertDialog.Builder(this)
            .setTitle("Certificado no reconocido")
            .setMessage("La conexión irá cifrada, pero no se puede comprobar que «${server.host}» sea quien dice ser. Es lo normal en un servidor doméstico; en otro caso, no sigas.")
            .setPositiveButton("Confiar y conectar") { _, _ -> save(server.copy(trust = true), secret) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun <T> work(block: () -> T, handled: (Throwable) -> Boolean = { false }, done: (T) -> Unit) {
        busy = true
        progress.visibility = View.VISIBLE
        connect.alpha = 0.5f
        thread {
            val result = runCatching(block)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busy = false
                progress.visibility = View.INVISIBLE
                connect.alpha = 1f
                result.onSuccess(done).onFailure {
                    if (handled(it)) return@onFailure
                    val text = if (it is java.net.SocketTimeoutException || it is java.net.ConnectException || it is java.net.UnknownHostException) {
                        "No se llega al servidor. Revisa la dirección y que estés en su red."
                    } else {
                        Session.explain(it as? IOException ?: IOException(it.message ?: it.javaClass.simpleName))
                    }
                    AlertDialog.Builder(this).setTitle("No se ha podido conectar").setMessage(text).setPositiveButton("Aceptar", null).show()
                }
            }
        }
    }

    companion object {
        const val EXTRA_ID = "conexion"
        const val EXTRA_TYPE = "tipo"
    }
}
