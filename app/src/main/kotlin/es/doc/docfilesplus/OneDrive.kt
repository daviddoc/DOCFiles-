package es.doc.docfilesplus

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class RemoteItem(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val modified: String,
)

data class Choice(val value: String, val label: String)

/** Operaciones de OneDrive. Todas bloquean. */
object OneDrive : Remote {
    private const val REMOTE = "onedrive"
    private const val FS = "$REMOTE:"
    private const val HASH = "quickxor"
    const val TEST_FOLDER = "DOCFiles-pruebas"

    /** Biblioteca conectada; vacío si no hay sesión. */
    override fun account(): String {
        val config = Engine.call("config/get", JSONObject().put("name", REMOTE))
        return if (config.optString("token").isEmpty()) "" else config.optString("drive_id")
    }

    override fun stat(path: String): RemoteState? = stat(FS, path)

    override fun hash(file: File): String =
        stat(file.parent!!, file.name)?.hash ?: throw EngineException("Falta la copia en el móvil")

    private fun stat(fs: String, path: String): RemoteState? {
        val opt = JSONObject()
            .put("filesOnly", true)
            .put("noModTime", true)
            .put("noMimeType", true)
            .put("showHash", true)
            .put("hashTypes", JSONArray().put(HASH))
        val out = Engine.call(
            "operations/stat",
            JSONObject().put("fs", fs).put("remote", path).put("opt", opt),
        )
        if (!out.has("item")) throw EngineException("Respuesta inesperada al consultar el archivo")
        if (out.isNull("item")) return null
        val item = out.getJSONObject("item")
        return RemoteState(item.optJSONObject("Hashes")?.optString(HASH).orEmpty(), item.getLong("Size"))
    }

    override fun download(path: String, target: File) = copy(FS, path, target.parent!!, target.name)

    override fun upload(source: File, path: String) = copy(source.parent!!, source.name, FS, path)

    fun isConnected(): Boolean {
        return account().isNotEmpty()
    }

    /**
     * Ejecuta el asistente de Rclone. Se detiene mientras la persona inicia sesión
     * en el navegador; [authUrl] da entonces la dirección que hay que abrir.
     */
    fun connect(choose: (title: String, options: List<Choice>) -> String) {
        var completed = false
        try {
            var step = wizard("config/create", JSONObject().put("nonInteractive", true))
            var count = 0
            while (step.optString("State").isNotEmpty()) {
                if (++count > 20) throw EngineException("El asistente de conexión no termina")
                step.optString("Error").takeIf { it.isNotEmpty() }?.let { throw EngineException(it) }
                val option = step.optJSONObject("Option")
                    ?: throw EngineException("Respuesta inesperada del asistente de conexión")
                step = wizard(
                    "config/update",
                    JSONObject()
                        .put("nonInteractive", true)
                        .put("continue", true)
                        .put("state", step.getString("State"))
                        .put("result", answer(option, choose)),
                )
            }
            if (!isConnected()) throw EngineException("La conexión no se ha completado")
            // Una lectura real confirma que la cuenta permite el acceso.
            list("")
            completed = true
        } finally {
            if (!completed) runCatching { disconnect() }
        }
    }

    private fun answer(option: JSONObject, choose: (String, List<Choice>) -> String): String {
        val examples = option.optJSONArray("Examples") ?: JSONArray()
        val choices = (0 until examples.length()).map {
            val item = examples.getJSONObject(it)
            Choice(item.getString("Value"), item.optString("Help").ifBlank { item.getString("Value") })
        }
        return when (option.getString("Name")) {
            "config_driveid" -> choices.singleOrNull()?.value ?: choose("Elige la biblioteca", choices)
            "config_drive_ok" -> "true"
            else -> throw EngineException("Pregunta no prevista: ${option.getString("Name")}")
        }
    }

    private fun wizard(method: String, opt: JSONObject): JSONObject {
        val parameters = JSONObject()
            .put("config_is_local", "true")
            .put("config_type", "onedrive")
        return Engine.call(
            method,
            JSONObject()
                .put("name", REMOTE)
                .put("type", "onedrive")
                .put("parameters", parameters)
                .put("opt", opt),
        )
    }

    /** Dirección local de inicio de sesión, o null si aún no está lista. */
    fun authUrl(): String? =
        Engine.call("config/oauthstatus").optString("authUrl").takeIf { it.isNotEmpty() }

    fun cancelConnect() {
        runCatching { Engine.call("config/oauthstop") }
    }

    /** Borra la sesión guardada en este dispositivo. */
    fun disconnect() {
        Engine.call("config/delete", JSONObject().put("name", REMOTE))
    }

    fun list(path: String): List<RemoteItem> {
        val opt = JSONObject().put("noMimeType", true)
        val items = Engine.call(
            "operations/list",
            JSONObject().put("fs", FS).put("remote", path).put("opt", opt),
        ).getJSONArray("list")
        return (0 until items.length()).map {
            val item = items.getJSONObject(it)
            RemoteItem(
                name = item.getString("Name"),
                path = item.getString("Path"),
                isDir = item.getBoolean("IsDir"),
                size = item.optLong("Size", -1),
                modified = item.optString("ModTime"),
            )
        }
    }

    fun downloadInto(path: String, folder: File): File {
        folder.mkdirs()
        val target = File(folder, path.substringAfterLast('/'))
        copy(FS, path, folder.path, target.name)
        if (!target.isFile) throw EngineException("La descarga no ha creado el archivo")
        return target
    }

    /**
     * Sube un archivo generado, lo vuelve a descargar y compara las huellas.
     * Solo escribe dentro de [TEST_FOLDER].
     */
    fun roundTrip(workDir: File, progress: (String) -> Unit): String {
        val folder = File(workDir, "prueba-${UUID.randomUUID()}")
        val sent = File(folder, "enviado").apply { mkdirs() }
        val received = File(folder, "recibido")
        try {
            val name = "prueba-${UUID.randomUUID()}.txt"
            val original = File(sent, name)
            original.bufferedWriter().use { out ->
                out.appendLine("Prueba de DOCFiles+: á é í ó ú ñ €")
                repeat(3000) { out.appendLine(UUID.randomUUID().toString()) }
            }
            val remotePath = "$TEST_FOLDER/$name"

            progress("Creando la carpeta $TEST_FOLDER…")
            Engine.call("operations/mkdir", JSONObject().put("fs", FS).put("remote", TEST_FOLDER))
            progress("Subiendo…")
            val uploadMs = time { copy(sent.path, name, FS, remotePath) }
            progress("Descargando…")
            lateinit var copy: File
            val downloadMs = time { copy = downloadInto(remotePath, received) }
            progress("Comparando…")
            if (Syncer.sha256(original) != Syncer.sha256(copy)) {
                throw EngineException("El archivo recibido es distinto del enviado")
            }
            return "Correcto: el archivo descargado es idéntico al subido.\n\n" +
                "Tamaño: ${original.length() / 1024} KB\n" +
                "Subida: $uploadMs ms\nDescarga: $downloadMs ms\n\n" +
                "Está en OneDrive: $remotePath"
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun copy(srcFs: String, src: String, dstFs: String, dst: String) {
        Engine.call(
            "operations/copyfile",
            JSONObject().put("srcFs", srcFs).put("srcRemote", src).put("dstFs", dstFs).put("dstRemote", dst)
                // Escribe siempre. Si no, dos guardados del mismo tamaño en el mismo segundo parecerían iguales.
                .put("_config", JSONObject().put("IgnoreTimes", true)),
        )
    }

    private inline fun time(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return (System.nanoTime() - start) / 1_000_000
    }
}
