package es.doc.docfilesplus

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Estado que debe sobrevivir a la pantalla. Se modifica solo en el hilo principal. */
object Session {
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
    var path = ""
        private set
    var items: List<RemoteItem> = emptyList()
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
            // Restos de una prueba anterior o de una conexión sin terminar.
            app.cacheDir.listFiles()?.filter { it.name.startsWith("prueba-") || it.name == "descarga" }
                ?.forEach { it.deleteRecursively() }
            // Compara las copias de trabajo por si algún cambio no llegó a anotarse.
            Work.syncer(app).scan()
            Work.schedule(app)
            OneDrive.isConnected().also { if (!it) OneDrive.disconnect() }
        }) {
            started = true
            connected = it
            if (it) open("")
        }
    }

    fun connect(context: Context) {
        if (connecting || connected || busy != null) return
        val app = context.applicationContext
        connecting = true
        authUrl = null
        changed()
        LoginService.start(app)

        thread(name = "login-url") {
            while (connecting) {
                val url = runCatching { OneDrive.authUrl() }.getOrNull()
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
            val result = runCatching { OneDrive.connect(::ask) }
            main.post {
                connecting = false
                authUrl = null
                question = null
                LoginService.stop()
                result.onSuccess {
                    connected = true
                    message = "Conectado" to "Tu cuenta permite el acceso desde DOCFiles+."
                    open("")
                }.onFailure { message = "No se ha podido conectar" to explain(it) }
                changed()
            }
        }
    }

    fun cancelConnect() {
        question?.cancel()
        thread { OneDrive.cancelConnect() }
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
        if (Work.syncer(context).scan() > 0) {
            throw EngineException("Hay cambios sin subir. Súbelos o quítalos en Cambios antes de desconectar.")
        }
        OneDrive.disconnect()
    }) {
        connected = false
        path = ""
        items = emptyList()
    }

    fun open(newPath: String) = run("Leyendo la carpeta…", work = {
        OneDrive.list(newPath).sortedWith(
            compareByDescending<RemoteItem> { it.isDir }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
        )
    }) {
        path = newPath
        items = it
    }

    fun download(context: Context, item: RemoteItem) {
        val folder = context.applicationContext.cacheDir.resolve("descarga")
        run("Descargando ${item.name}…", work = {
            try {
                val file = OneDrive.downloadInto(item.path, folder)
                "${file.length()} bytes\nSHA-256: ${Syncer.sha256(file)}\n\n" +
                    "La copia de prueba se ha borrado del móvil."
            } finally {
                folder.deleteRecursively()
            }
        }) { message = "Descarga correcta" to it }
    }

    /** Prepara la copia de trabajo y la entrega ya lista para un editor. */
    fun edit(context: Context, item: RemoteItem, ready: (WorkItem) -> Unit) {
        val app = context.applicationContext
        run("Preparando ${item.name}…", work = { Work.syncer(app).open(item.path) }, done = ready)
    }

    fun roundTrip(context: Context) {
        val dir = context.applicationContext.cacheDir
        run("Preparando la prueba…", work = {
            OneDrive.roundTrip(dir) { step -> main.post { if (busy != null) { busy = step; changed() } } }
        }) { message = "Prueba de subida y descarga" to it }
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

    private fun explain(error: Throwable): String {
        val detail = error.message ?: error.javaClass.simpleName
        val hint = when {
            error is java.util.concurrent.CancellationException ||
                "authentication was cancelled" in detail -> return "Has cancelado la conexión."
            listOf("AADSTS65001", "AADSTS90094", "AADSTS90095", "access_denied", "consent")
                .any { it in detail } ->
                "Puede que tu organización exija la aprobación de un administrador.\n\n"
            "address already in use" in detail ->
                "Otra app, quizá RSAF, está usando la conexión local. Deténla y repite.\n\n"
            else -> ""
        }
        return hint + detail
    }
}
