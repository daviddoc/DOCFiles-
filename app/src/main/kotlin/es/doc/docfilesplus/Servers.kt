package es.doc.docfilesplus

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.UUID

/** Una conexión añadida por la persona. Contraseñas y sesiones no están aquí: van en la configuración cifrada del motor. */
data class Server(
    val id: String,
    val type: Type,
    val label: String,
    val host: String,
    val port: Int,
    val user: String,
    val domain: String = "",
    /** Carpeta del servidor de la que parten las rutas. */
    val folder: String = "",
    val security: Security = Security.NONE,
    /** Se acepta un certificado que nadie avala, como el de muchos servidores domésticos. */
    val trust: Boolean = false,
) {
    /** [kind] es su nombre en Rclone. */
    enum class Type(val title: String, val kind: String, val port: Int, val cloud: Boolean = false) {
        SMB("SMB", "smb", 445), FTP("FTP", "ftp", 21),
        GDRIVE("Google Drive", "drive", 0, true), KDRIVE("kDrive", "kdrive", 0, true);

        companion object {
            val network = listOf(SMB, FTP)
        }
    }
    enum class Security { NONE, EXPLICIT, IMPLICIT }

    /** Falla enseguida si no se llega al servidor. */
    fun probe() {
        if (System.currentTimeMillis() < (failed[id] ?: 0)) throw unreachable()
        try {
            Socket().use { it.connect(InetSocketAddress(host, port), 4000) }
        } catch (e: IOException) {
            failed[id] = System.currentTimeMillis() + 5000
            throw unreachable()
        }
    }

    private fun unreachable() = IOException("No se llega a «$label» ($host). Comprueba que está encendido y que estás en su red.")

    private companion object {
        /** Hasta cuándo se da por inalcanzable, para no esperar por cada archivo. */
        val failed = java.util.concurrent.ConcurrentHashMap<String, Long>()
    }
}

/** Conexiones guardadas. */
object Servers {
    private const val PREFIX = "red-"
    private var store: SharedPreferences? = null

    @Volatile var list = listOf<Server>()
        private set

    fun isServer(id: String) = id.startsWith(PREFIX)
    fun newId() = PREFIX + UUID.randomUUID().toString().take(8)
    fun find(id: String) = list.firstOrNull { it.id == id }
    fun remote(id: String): Remote? = find(id)?.let { if (it.type.cloud) CloudDrive(it) else NetDrive(it) }
    fun disk(server: Server): Disk = if (server.type.cloud) CloudStore(server.id, server.label, CloudDrive(server)) else NetDisk(server)

    /** Para el sincronizador: null si la cuenta es de OneDrive, y un error si el servidor se ha quitado. */
    fun remoteFor(account: String): Remote? =
        if (!isServer(account)) null else remote(account) ?: throw EngineException("Esa conexión ya no existe")

    @Synchronized
    fun load(context: Context) {
        if (store != null) return
        store = context.applicationContext.getSharedPreferences("servidores", Context.MODE_PRIVATE)
        val array = JSONArray(store!!.getString("json", "[]"))
        list = (0 until array.length()).mapNotNull { runCatching { read(array.getJSONObject(it)) }.getOrNull() }
    }

    private fun read(o: JSONObject) = Server(
        o.getString("id"), Server.Type.valueOf(o.getString("tipo")), o.getString("nombre"), o.getString("servidor"), o.getInt("puerto"),
        o.getString("usuario"), o.optString("dominio"), o.optString("carpeta"),
        Server.Security.valueOf(o.optString("cifrado", "NONE")), o.optBoolean("confiar"),
    )

    private fun write(next: List<Server>) {
        val array = JSONArray()
        for (s in next) {
            array.put(
                JSONObject().put("id", s.id).put("tipo", s.type.name).put("nombre", s.label).put("servidor", s.host).put("puerto", s.port)
                    .put("usuario", s.user).put("dominio", s.domain).put("carpeta", s.folder).put("cifrado", s.security.name).put("confiar", s.trust),
            )
        }
        check(store!!.edit().putString("json", array.toString()).commit()) { "No se ha podido guardar la conexión" }
        list = next
    }

    /**
     * Comprueba la conexión y la guarda. Con [password] null conserva la que hubiera. Se prueba con otro
     * nombre: si falla, la conexión anterior sigue como estaba.
     */
    fun save(server: Server, password: String?) {
        val trial = "prueba-${server.id}"
        val kept = if (password == null) Engine.call("config/get", JSONObject().put("name", server.id)).optString("pass") else null
        try {
            configure(trial, server, password, kept)
            NetDrive(server, trial).list("")
            configure(server.id, server, password, kept)
        } finally {
            runCatching { Engine.call("config/delete", JSONObject().put("name", trial)) }
        }
        put(server)
    }

    /** Guarda los datos que no son secretos, como el nombre. */
    fun put(server: Server) = write(if (find(server.id) == null) list + server else list.map { if (it.id == server.id) server else it })

    /**
     * Inicia sesión en una nube y la guarda. Se hace con otro nombre: si se cancela o falla,
     * la sesión anterior sigue como estaba.
     */
    fun login(server: Server, parameters: JSONObject, ask: (title: String, options: List<Choice>) -> String) {
        val trial = "prueba-${server.id}"
        try {
            Login.run(trial, server.type.kind, parameters, ask)
            val token = Engine.call("config/get", JSONObject().put("name", trial)).optString("token")
            if (token.isEmpty()) throw EngineException("La conexión no se ha completado")
            val final = JSONObject(parameters.toString()).put("token", token)
            if (server.type == Server.Type.KDRIVE && final.optString("drive_id").isEmpty()) final.put("drive_id", findDrive(token, ask))
            Login.run(trial, server.type.kind, final, ask)
            CloudDrive(server, trial).list("")
            // La prueba puede haber renovado la sesión.
            final.put("token", Engine.call("config/get", JSONObject().put("name", trial)).getString("token"))
            Login.run(server.id, server.type.kind, final, ask)
        } finally {
            runCatching { Engine.call("config/delete", JSONObject().put("name", trial)) }
        }
        put(server)
    }

    /** Una cuenta de Infomaniak puede tener varios kDrive. Si no se puede saber cuáles, se pregunta. */
    private fun findDrive(token: String, ask: (String, List<Choice>) -> String): String {
        val drives = runCatching {
            val web = URL("https://api.infomaniak.com/2/drive/init?with=drives").openConnection() as HttpURLConnection
            web.connectTimeout = 15_000
            web.readTimeout = 15_000
            web.setRequestProperty("Authorization", "Bearer " + JSONObject(token).getString("access_token"))
            val list = web.inputStream.use { JSONObject(it.reader().readText()) }.getJSONObject("data").getJSONArray("drives")
            (0 until list.length()).map { list.getJSONObject(it) }.map { Choice(it.getLong("id").toString(), it.optString("name", "kDrive")) }
        }.getOrDefault(emptyList())
        if (drives.size == 1) return drives[0].value
        if (drives.size > 1) return ask("Elige el kDrive", drives)
        val typed = ask("Abre tu kDrive en la web y copia aquí su dirección, o el número que va detrás de «/drive/»", emptyList())
        return driveNumber(typed) ?: throw EngineException("Ahí no está el número del kDrive. Es el que va detrás de «/drive/» en su dirección.")
    }

    fun driveNumber(text: String): String? =
        (Regex("/drive/(\\d+)").find(text) ?: Regex("^\\s*(\\d+)\\s*$").find(text))?.groupValues?.get(1)

    private fun configure(name: String, s: Server, password: String?, kept: String?) {
        val p = JSONObject().put("host", s.host).put("port", s.port.toString())
        val anonymous = s.user.isEmpty()
        if (s.type == Server.Type.SMB) {
            p.put("user", s.user.ifEmpty { "guest" }).put("domain", s.domain.ifEmpty { "WORKGROUP" })
        } else {
            p.put("user", s.user.ifEmpty { "anonymous" })
                .put("tls", (s.security == Server.Security.IMPLICIT).toString())
                .put("explicit_tls", (s.security == Server.Security.EXPLICIT).toString())
                .put("no_check_certificate", s.trust.toString())
        }
        val plain = if (anonymous && s.type == Server.Type.FTP && password.isNullOrEmpty()) "anonymous" else password
        p.put("pass", plain ?: kept.orEmpty())
        Engine.call(
            "config/create",
            JSONObject().put("name", name).put("type", s.type.kind).put("parameters", p)
                .put("opt", JSONObject().put("nonInteractive", true).put(if (plain != null) "obscure" else "noObscure", true)),
        )
    }

    /** Quita la conexión. Lo que hay en el servidor no cambia. */
    fun delete(context: Context, id: String) {
        val waiting = Work.store(context).list().count { it.account == id && Work.syncer(context).isDirty(it) }
        if (waiting > 0) throw EngineException("Hay cambios sin subir a este servidor. Súbelos o quítalos en Cambios antes.")
        Engine.call("config/delete", JSONObject().put("name", id))
        write(list.filter { it.id != id })
    }
}

/**
 * Archivos de un servidor SMB o FTP. No dan huellas, así que se comprueba releyendo. Una subida va
 * primero a un nombre provisional y solo sustituye al original cuando se ha leído entera y coincide.
 */
class NetDrive(private val server: Server, name: String = server.id) : Rclone(), Remote {
    override val fs = "$name:" + server.folder.trim('/').let { if (it.isEmpty()) "" else "$it/" }
    override val label get() = server.label
    override val slowHash get() = true

    override fun account(): String {
        server.probe()
        return server.id
    }

    override fun hash(file: File) = Syncer.sha256(file)

    private fun sum(path: String): String = Engine.call(
        "operations/hashsumfile",
        JSONObject().put("fs", fs).put("remote", path).put("hashType", "sha256").put("download", true).put("_group", group),
    ).getString("hash")

    /** Tamaño y fecha, o null si no existe. */
    private fun info(path: String): Pair<Long, String>? {
        val out = Engine.call(
            "operations/stat",
            JSONObject().put("fs", fs).put("remote", path).put("opt", JSONObject().put("filesOnly", true).put("noMimeType", true)),
        )
        if (!out.has("item")) throw EngineException("Respuesta inesperada al consultar el archivo")
        return if (out.isNull("item")) null else out.getJSONObject("item").let { it.getLong("Size") to it.optString("ModTime") }
    }

    override fun stat(path: String): RemoteState? {
        var found = info(path)
        if (found == null) {
            // ¿Se cortó una sustitución a la mitad? Entonces el original está con su nombre provisional.
            val previous = Engine.previousName(path)
            if (info(previous) == null) return null
            Engine.replace(fs, previous, path, false)
            found = info(path) ?: throw EngineException("No se ha podido recuperar «${Paths.name(path)}»")
        }
        return RemoteState(sum(path), found.first)
    }

    override fun download(path: String, target: File) {
        val before = info(path) ?: throw EngineException("«${Paths.name(path)}» ya no está en ${server.label}")
        copy(fs, path, target.parent!!, target.name)
        if (info(path) != before || target.length() != before.first) {
            target.delete()
            throw EngineException("«${Paths.name(path)}» ha cambiado durante la descarga. Inténtalo de nuevo.")
        }
    }

    override fun upload(source: File, path: String) = put(source, path, true)

    /**
     * Algunos FTP cifrados responden a veces «426» aunque la conexión vaya bien: cierran el canal antes de tiempo.
     * Repetir es seguro, porque lo que se escribe aún no sustituye a nada.
     */
    fun steady(block: () -> Unit) {
        for (left in 2 downTo 0) {
            try {
                return block()
            } catch (e: EngineException) {
                if (left == 0 || server.type != Server.Type.FTP || "426" !in e.message.orEmpty()) throw e
            }
        }
    }

    fun put(source: File, path: String, overwrite: Boolean) {
        val temp = Paths.join(Paths.parent(path), PART + UUID.randomUUID().toString().take(8))
        var placed = false
        try {
            val sha = Syncer.sha256(source)
            steady { copy(source.parent!!, source.name, fs, temp) }
            if (sum(temp) != sha) throw EngineException("«${Paths.name(path)}» no ha llegado bien a ${server.label}. El original sigue como estaba.")
            Engine.replace(fs, temp, path, overwrite)
            placed = true
        } finally {
            if (!placed) runCatching { remove(temp, false) }
        }
    }

    /** Quita solo lo que se ha copiado; si en la carpeta ha aparecido algo más, se queda. */
    fun removeCopied(path: String, isDir: Boolean, copied: List<String>) {
        copied.forEach { remove(it, false) }
        if (isDir) Engine.call("operations/rmdirs", JSONObject().put("fs", fs).put("remote", path))
    }

    companion object {
        /** Sin punto delante: algunos servidores FTP ocultan esos nombres y no se podrían comprobar. */
        const val PART = "docfiles-parte-"
    }
}

/** Google Drive o kDrive. */
class CloudDrive(private val server: Server, private val name: String = server.id) : HashedDrive() {
    override val fs = "$name:"
    override val label get() = server.label
    override val hashName = if (server.type == Server.Type.GDRIVE) "md5" else "xxh3"
    override val googleDocs get() = server.type == Server.Type.GDRIVE

    override fun account(): String =
        if (Engine.call("config/get", JSONObject().put("name", name)).optString("token").isEmpty()) "" else server.id
}

class NetDisk(server: Server) : Disk {
    override val id = server.id
    override val label = server.label
    val drive = NetDrive(server)
    private val probe = server::probe

    override fun list(path: String): List<RemoteItem> {
        probe()
        return drive.list(path).filter { !it.name.startsWith(NetDrive.PART) }.map { it.copy(path = "$id:${it.path}") }
    }
    override fun makeFolder(path: String) = drive.makeFolder(path)
    override fun duplicate(path: String, isDir: Boolean, to: String, watch: Watch) {
        watch.check()
        // Algunos FTP dan un error que Rclone no entiende si la carpeta de destino no existe.
        if (isDir) drive.makeFolder(to)
        drive.steady { drive.duplicate(path, isDir, to) }
    }
    override fun move(path: String, isDir: Boolean, to: String) = drive.move(path, isDir, to)

    /** Aquí no hay papelera. */
    override fun remove(path: String, isDir: Boolean) = drive.remove(path, isDir)

    override fun fetch(path: String, to: File, watch: Watch) {
        if (to.exists()) throw IOException("Ya existe «${to.name}»")
        to.parentFile?.mkdirs()
        val part = Parts.make(to.parentFile)
        try {
            Rclone.cancellable(watch) { drive.download(path, part) }
            if (!part.renameTo(to)) throw IOException("No se ha podido crear «${to.name}»")
        } finally {
            Parts.drop(part)
        }
    }

    override fun store(from: File, to: String, watch: Watch) {
        val before = from.lastModified() to from.length()
        Rclone.cancellable(watch) { drive.put(from, to, false) }
        if (before != from.lastModified() to from.length()) throw IOException("«${from.name}» ha cambiado mientras se copiaba")
    }
}

/** ¿Es de un servidor de red, y no de OneDrive? */
val WorkItem.isNet get() = Servers.isServer(account)

/** Ruta con el sitio delante. */
fun WorkItem.full(path: String = remotePath) = "${if (isNet) account else Disks.CLOUD}:$path"
val WorkItem.placeLabel get() = if (isNet) Servers.find(account)?.label ?: "un servidor que ya no está" else "OneDrive"
