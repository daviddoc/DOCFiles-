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
    private const val EMPTY = "vacio"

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
        val size = item.getLong("Size")
        // OneDrive puede no dar la huella de un archivo vacío. Todos son iguales, así que no hace falta.
        return RemoteState(if (size == 0L) EMPTY else item.optJSONObject("Hashes")?.optString(HASH).orEmpty(), size)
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

    /** Nombres que ya hay en una carpeta. Falla si no se puede leer: nunca se supone que está vacía. */
    fun names(folder: String): Set<String> = list(folder).map { it.name.lowercase() }.toSet()

    fun makeFolder(path: String) {
        Engine.call("operations/mkdir", JSONObject().put("fs", FS).put("remote", path))
    }

    /** Copia dentro de OneDrive. El destino no debe existir. */
    fun duplicate(item: RemoteItem, to: String) {
        if (item.isDir) {
            Engine.call("sync/copy", folders(item.path, to))
        } else {
            Engine.call("operations/copyfile", files(item.path, to))
        }
    }

    /** Mueve o cambia el nombre. El destino no debe existir, salvo si solo cambian las mayúsculas. */
    fun move(path: String, isDir: Boolean, to: String) {
        if (!isDir) {
            Engine.call("operations/movefile", files(path, to))
            return
        }
        if (path.equals(to, ignoreCase = true)) {
            val step = "$to ${UUID.randomUUID().toString().take(8)}"
            Engine.call("sync/move", folders(path, step))
            Engine.call("sync/move", folders(step, to))
        } else {
            Engine.call("sync/move", folders(path, to))
        }
    }

    /** Envía a la papelera de OneDrive. */
    fun remove(path: String, isDir: Boolean) {
        Engine.call(
            if (isDir) "operations/purge" else "operations/deletefile",
            JSONObject().put("fs", FS).put("remote", path),
        )
    }

    private fun files(from: String, to: String) =
        JSONObject().put("srcFs", FS).put("srcRemote", from).put("dstFs", FS).put("dstRemote", to)

    private fun folders(from: String, to: String) =
        JSONObject().put("srcFs", FS + from).put("dstFs", FS + to)
            .put("createEmptySrcDirs", true).put("deleteEmptySrcDirs", true)

    /** Bytes recibidos o enviados por la transferencia en curso. */
    fun transferred(): Long =
        Engine.call("core/stats").optJSONArray("transferring")?.optJSONObject(0)?.optLong("bytes") ?: 0

    private fun copy(srcFs: String, src: String, dstFs: String, dst: String) {
        // IgnoreTimes: escribe siempre. Si no, dos guardados del mismo tamaño en el mismo segundo parecerían iguales.
        // IgnoreSize e IgnoreChecksum: si Rclone ve que lo recibido no coincide, BORRA el destino. OneDrive retoca
        // los documentos de Office, así que borraría el original. La comprobación la hace Syncer, sin borrar nada.
        val config = JSONObject().put("IgnoreTimes", true).put("IgnoreSize", true).put("IgnoreChecksum", true)
        Engine.call(
            "operations/copyfile",
            JSONObject().put("srcFs", srcFs).put("srcRemote", src).put("dstFs", dstFs).put("dstRemote", dst)
                .put("_config", config),
        )
    }
}
