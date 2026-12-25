package es.doc.docfilesplus

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Estado que debe sobrevivir a la pantalla. Se modifica solo en el hilo principal. */
object Session {
    /** Lo que lleva 30 días en la papelera del dispositivo se borra. */
    private const val TRASH_MS = 30L * 24 * 60 * 60 * 1000

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    /** Pregunta pendiente durante la conexión. */
    class Question(val title: String, val options: List<Choice>, private val reply: CompletableFuture<String>) {
        fun answer(value: String) {
            reply.complete(value)
        }

        fun cancel() {
            reply.cancel(false)
        }
    }

    var onChange: (() -> Unit)? = null

    @Volatile
    var connecting = false
        private set
    var connected = false
        private set
    var started = false
        private set
    var busy: String? = null
        private set
    var authUrl: String? = null
        private set
    var question: Question? = null
        private set

    /** Título y texto que la pantalla muestra una vez. */
    var message: Pair<String, String>? = null

    fun start(context: Context) {
        if (started || busy != null) return
        val app = context.applicationContext
        run("Iniciando el motor…", work = {
            Engine.start(app)
            // Restos de otras sesiones.
            Prefs.load(app)
            Transfer.temp = app.cacheDir
            if (Disks.hasAccess(app)) {
                val old = System.currentTimeMillis() - TRASH_MS
                Disks.local.forEach { disk -> runCatching { disk.trash.cleanUp(old) } }
            }
            // Solo lo anterior a este arranque: puede haber ya una copia en marcha.
            val launched = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
            app.cacheDir.listFiles()?.filter { it.lastModified() < launched }?.filter { it.name.startsWith("prueba-") || it.name.startsWith("temporal-") || it.name == "compartir" }
                ?.forEach { it.deleteRecursively() }
            // Compara las copias de trabajo por si algún cambio no llegó a anotarse.
            Work.syncer(app).scan()
            Work.schedule(app)
            OneDrive.isConnected().also { if (!it) OneDrive.disconnect() }
        }) {
            started = true
            connected = it
            Browser.reload()
        }
    }

    fun connect(context: Context) {
        if (!connected) login(context, { OneDrive.connect(::ask) }) { connected = true }
    }

    /** Añade una nube, o vuelve a iniciar sesión en ella. */
    fun connect(context: Context, server: Server, parameters: JSONObject) =
        login(context, { Servers.login(server, parameters, ::ask) }) { Browser.go("${server.id}:") }

    private fun login(context: Context, work: () -> Unit, done: () -> Unit) {
        if (connecting || busy != null) {
            message = "Espera un momento" to (if (connecting) "Ya hay un inicio de sesión en marcha." else "La app está ocupada. Inténtalo de nuevo en unos segundos.")
            return changed()
        }
        val app = context.applicationContext
        connecting = true
        authUrl = null
        changed()
        LoginService.start(app)

        thread(name = "login-url") {
            while (connecting) {
                val url = runCatching { Login.authUrl() }.getOrNull()
                if (url != null) {
                    main.post {
                        if (connecting) {
                            authUrl = url
                            changed()
                        }
                    }
                    break
                }
                Thread.sleep(200)
            }
        }
        thread(name = "login") {
            val result = runCatching {
                Engine.start(app)
                work()
            }
            main.post {
                connecting = false
                authUrl = null
                question = null
                LoginService.stop()
                result.onSuccess {
                    done()
                    Browser.reload()
                }.onFailure { message = "No se ha podido conectar" to explain(it) }
                changed()
            }
        }
    }

    fun cancelConnect() {
        question?.cancel()
        thread { Login.cancel() }
    }

    fun authUrlOpened() {
        authUrl = null
    }

    private fun ask(title: String, options: List<Choice>): String {
        val reply = CompletableFuture<String>()
        main.post {
            question = Question(title, options, reply)
            changed()
        }
        return reply.get()
    }

    fun disconnect(context: Context) = run("Cerrando la sesión…", work = {
        if (Work.store(context).list().any { !it.isNet && Work.syncer(context).isDirty(it) }) {
            throw EngineException("Hay cambios sin subir. Súbelos o quítalos en Cambios antes de desconectar.")
        }
        OneDrive.disconnect()
    }) {
        connected = false
        Browser.forgetLists()
    }

    fun <T> run(label: String, work: () -> T, done: (T) -> Unit) {
        if (busy != null) return
        busy = label
        changed()
        worker.execute {
            val result = runCatching(work)
            main.post {
                busy = null
                result.onSuccess(done).onFailure { message = "Error" to explain(it) }
                changed()
            }
        }
    }

    private fun changed() {
        onChange?.invoke()
    }

    fun explain(error: Throwable): String {
        val detail = error.message ?: error.javaClass.simpleName
        val hint = when {
            error is java.util.concurrent.CancellationException ||
                "authentication was cancelled" in detail -> return "Has cancelado la conexión."
            listOf("AADSTS65001", "AADSTS90094", "AADSTS90095", "access_denied", "consent")
                .any { it in detail } ->
                "Puede que tu organización exija la aprobación de un administrador.\n\n"
            listOf("logon", "LOGON_FAILURE", "530 ", "user name or authentication").any { it in detail } ->
                "El servidor no acepta el usuario o la contraseña.\n\n"
            listOf("invalid_grant", "invalid_token", "token expired", "couldn't fetch token").any { it in detail } ->
                "La sesión ha caducado. En la barra lateral, mantén pulsada la conexión y vuelve a iniciar sesión.\n\n"
            listOf("rateLimitExceeded", "Quota exceeded", "RATE_LIMIT").any { it in detail } ->
                "Google está limitando las peticiones. Prueba más tarde. Si se repite, pon tu propio identificador: mantén pulsada la conexión en la barra lateral y elige «Editar».\n\n"
            "address already in use" in detail ->
                "Otra app, quizá RSAF, está usando la conexión local. Deténla y repite.\n\n"
            else -> ""
        }
        return hint + detail
    }
}
