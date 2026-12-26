package es.doc.docfilesplus

import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Actualizaciones. Cada compilación publicada sustituye a la anterior en la release «ultima» de GitHub, con
 * un .json que dice cuál es. Aquí se lee ese .json, se avisa y, solo si se pide, se descarga el APK, se
 * comprueba y se abre el instalador de Android. Todo su estado se toca solo en el hilo principal.
 */
object Update {
    class Found(val build: Long, val file: String, val size: Long, val sha256: String)

    enum class State { NONE, FOUND, LOADING, READY }

    var state = State.NONE
        private set
    var found: Found? = null
        private set

    /** Lo que se enseña al lado del aviso: el avance o por qué no se ha podido. */
    var note = ""
        private set

    /** Al terminar la descarga se abre el instalador una vez, cuando la pantalla esté delante. */
    var opens = false
        private set

    var onChange: (() -> Unit)? = null

    private const val EVERY_MS = 5 * 60 * 1000L
    private val main = Handler(Looper.getMainLooper())
    private var checked = 0L
    private var checking = false
    private var apk: File? = null
    private var download = 0L

    /** Cambia al empezar y al cancelar: lo que llegue de una descarga anterior ya no cuenta. */
    private var turn = 0

    private fun store(context: Context) = context.applicationContext.getSharedPreferences("actualizar", Context.MODE_PRIVATE)
    /** Donde espera el APK comprobado. */
    private fun ready(context: Context) = File(context.cacheDir, "${WorkProvider.SHARE}/actualizacion")
    private fun base(context: Context) = context.getString(R.string.update_base)
    private fun changed() { onChange?.invoke() }

    /** «1.2 · compilación 13 · 5615d2a» o «1.2 · compilación local». */
    fun version(context: Context): String = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    /** La compilación instalada, o 0 si es local: esas no se actualizan nunca. */
    private fun installed(context: Context): Long =
        if ("local" in version(context)) 0 else context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    /** Al abrir la app. Si no hay red o GitHub no contesta, no se dice nada. */
    fun check(context: Context) {
        val now = SystemClock.elapsedRealtime()
        if (checked == 0L) context.applicationContext.let { app ->
            // El APK de la última actualización, que ya no hace falta.
            val old = ready(app)
            if (state == State.NONE) thread { old.deleteRecursively() }
        }
        if (checking || state == State.LOADING || state == State.READY || checked != 0L && now - checked < EVERY_MS) return
        look(context) { next, _ -> if (next != null && next.build > store(context).getLong("oculta", 0)) offer(next) }
    }

    /** A mano. [answer] recibe lo que hay que decir, o null si hay una nueva. */
    fun search(context: Context, answer: (String?) -> Unit) {
        if (state == State.LOADING || state == State.READY) return answer(null)
        look(context) { next, problem ->
            if (next != null) offer(next)
            answer(if (next != null) null else problem ?: "Ya tienes la última compilación.")
        }
    }

    private fun look(context: Context, done: (Found?, String?) -> Unit) {
        val app = context.applicationContext
        val mine = installed(app)
        if (mine == 0L) return done(null, "Es una compilación local y no se actualiza.")
        checking = true
        checked = SystemClock.elapsedRealtime()
        thread(name = "actualizar") {
            val result = runCatching { read(app) }
            main.post {
                checking = false
                val next = result.getOrNull()?.takeIf { it.build > mine }
                done(next, if (result.isFailure) "No se ha podido comprobar. Mira si hay conexión." else null)
            }
        }
    }

    private fun offer(next: Found) {
        if (state == State.LOADING || state == State.READY) return
        found = next
        state = State.FOUND
        note = ""
        changed()
    }

    /** No vuelve a avisar de esta compilación. Si se estaba descargando, se corta. */
    fun hide(context: Context) {
        found?.let { store(context).edit().putLong("oculta", it.build).apply() }
        if (state == State.LOADING) {
            val id = download
            if (id != 0L) context.getSystemService(DownloadManager::class.java).remove(id)
        }
        reset(State.NONE, "")
        found = null
        changed()
    }

    private fun reset(next: State, why: String) {
        state = next
        note = why
        opens = false
        download = 0
        turn++
        apk?.parentFile?.deleteRecursively()
        apk = null
    }

    private fun read(context: Context): Found {
        val connection = URL(base(context) + "DOCFilesPlus-android.json").openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        connection.useCaches = false
        try {
            if (connection.responseCode != 200) throw IOException("GitHub ha respondido ${connection.responseCode}")
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (out.size() < 64 * 1024) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
            }
            val o = JSONObject(out.toString("UTF-8"))
            return Found(o.getLong("compilacion"), o.getString("archivo"), o.getLong("tamano"), o.getString("sha256").lowercase()).also {
                if (!Regex("[A-Za-z0-9._-]+\\.apk").matches(it.file) || it.size <= 0 || !Regex("[0-9a-f]{64}").matches(it.sha256)) throw IOException("El aviso de GitHub no se entiende")
            }
        } finally {
            connection.disconnect()
        }
    }

    fun openInBrowser(activity: Activity) = activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(base(activity) + "DOCFilesPlus.apk")))

    /** La primera vez Android pide permitir que la app instale otras: se abre esa pantalla y hay que volver a pulsar. */
    fun download(activity: Activity) {
        if (state != State.FOUND) return
        if (!activity.packageManager.canRequestPackageInstalls()) {
            note = "Permite que DOCFiles+ instale apps y vuelve a pulsar «Descargar»"
            changed()
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
            return
        }
        val app = activity.applicationContext
        val mine = ++turn
        state = State.LOADING
        note = "Conectando…"
        changed()
        thread(name = "actualizar") {
            val result = runCatching {
                // Entre el aviso y ahora puede haberse publicado otra, y entonces la huella no sería la misma.
                val now = read(app)
                main.post { if (turn == mine) { found = now; changed() } }
                now to fetch(app, now, mine)
            }
            main.post {
                if (turn != mine) {
                    // Se ha cancelado mientras tanto.
                    result.getOrNull()?.second?.parentFile?.deleteRecursively()
                    return@post
                }
                result.onSuccess { (now, file) ->
                    found = now
                    apk = file
                    state = State.READY
                    note = ""
                    opens = true
                }.onFailure { reset(State.FOUND, it.message ?: "No se ha podido descargar") }
                changed()
            }
        }
    }

    /** Descarga el APK en la carpeta propia de la app y devuelve una copia ya comprobada, a la que no llega ninguna otra. */
    private fun fetch(app: Context, next: Found, mine: Int): File {
        val manager = app.getSystemService(DownloadManager::class.java)
        val folder = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: throw IOException("El almacenamiento no está disponible")
        folder.listFiles { file -> file.name.startsWith("DOCFilesPlus-") }?.forEach { it.delete() }
        val name = "DOCFilesPlus-${next.build}-${System.nanoTime()}.apk"
        val id = manager.enqueue(
            DownloadManager.Request(Uri.parse(base(app) + next.file))
                .setTitle("DOCFiles+, compilación ${next.build}")
                .setMimeType(MIME)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(app, Environment.DIRECTORY_DOWNLOADS, name),
        )
        main.post { if (turn == mine) download = id else manager.remove(id) }
        try {
            follow(manager, id, next.size, mine)
            say(mine, "Comprobando…")
            return verified(app, File(folder, name), next)
        } finally {
            // Quita también el archivo descargado: lo que se instala es la copia.
            manager.remove(id)
        }
    }

    private fun say(mine: Int, text: String) = main.post {
        if (turn == mine && note != text) {
            note = text
            changed()
        }
    }

    private fun follow(manager: DownloadManager, id: Long, size: Long, mine: Int) {
        while (true) {
            Thread.sleep(400)
            manager.query(DownloadManager.Query().setFilterById(id)).use { c ->
                if (c == null || !c.moveToFirst()) throw IOException("La descarga se ha cancelado")
                when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                    DownloadManager.STATUS_SUCCESSFUL -> return
                    DownloadManager.STATUS_FAILED -> throw IOException("No se ha podido descargar. Inténtalo de nuevo.")
                    DownloadManager.STATUS_RUNNING -> {
                        val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        say(mine, "Descargando… ${(done * 100 / size).coerceIn(0, 100)} %")
                    }
                    else -> say(mine, "Esperando la conexión…")
                }
            }
        }
    }

    private fun verified(app: Context, file: File, next: Found): File {
        val copy = File(ready(app), "${UUID.randomUUID()}/${next.file}")
        copy.parentFile!!.mkdirs()
        try {
            if (file.length() != next.size) throw IOException("La descarga no ha llegado entera. Inténtalo de nuevo.")
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                copy.outputStream().use { out ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                    }
                }
            }
            if (digest.digest().joinToString("") { "%02x".format(it) } != next.sha256) throw IOException("Lo descargado no es lo publicado, así que no se instala. Inténtalo de nuevo.")
            return copy
        } catch (e: Throwable) {
            copy.parentFile!!.deleteRecursively()
            throw e
        }
    }

    /** Se le está preguntando a la persona: que no se abra solo. */
    fun waitForAnswer() { opens = false }

    /** Abre el instalador de Android, que siempre pide confirmarlo y comprueba que la firma es la de siempre. */
    fun install(activity: Activity) {
        opens = false
        val file = apk?.takeIf { it.isFile }
        if (file == null) {
            reset(State.FOUND, "Hay que descargarla otra vez")
            return changed()
        }
        val uri = WorkProvider.share(file)
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, MIME).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: ActivityNotFoundException) {
            note = "No se ha podido abrir el instalador"
        }
        changed()
    }

    private const val MIME = "application/vnd.android.package-archive"
}
