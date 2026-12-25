package es.doc.docfilesplus

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Choice(val value: String, val label: String)

/** Operaciones de OneDrive. Todas bloquean. */
object OneDrive : Rclone(), Remote {
    private const val REMOTE = "onedrive"
    override val fs = "$REMOTE:"
    private const val HASH = "quickxor"
    private const val EMPTY = "vacio"

    /** Biblioteca conectada; vacío si no hay sesión. */
    override fun account(): String {
        val config = Engine.call("config/get", JSONObject().put("name", REMOTE))
        return if (config.optString("token").isEmpty()) "" else config.optString("drive_id")
    }

    override fun stat(path: String): RemoteState? = stat(fs, path)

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

    override fun download(path: String, target: File) = copy(fs, path, target.parent!!, target.name)

    override fun upload(source: File, path: String) = copy(source.parent!!, source.name, fs, path)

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
}
