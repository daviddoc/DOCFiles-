package es.doc.docfilesplus

import org.json.JSONObject

data class Choice(val value: String, val label: String)

/** La cuenta de OneDrive. Sus operaciones bloquean. */
object OneDrive : HashedDrive() {
    private const val REMOTE = "onedrive"
    override val fs = "$REMOTE:"
    override val hashName = "quickxor"

    /** Biblioteca conectada; vacío si no hay sesión. */
    override fun account(): String {
        val config = Engine.call("config/get", JSONObject().put("name", REMOTE))
        return if (config.optString("token").isEmpty()) "" else config.optString("drive_id")
    }

    fun isConnected(): Boolean = account().isNotEmpty()

    fun connect(choose: (title: String, options: List<Choice>) -> String) {
        var completed = false
        try {
            Login.run(REMOTE, "onedrive", JSONObject().put("config_type", "onedrive"), choose)
            if (!isConnected()) throw EngineException("La conexión no se ha completado")
            // Una lectura real confirma que la cuenta permite el acceso.
            list("")
            completed = true
        } finally {
            if (!completed) runCatching { disconnect() }
        }
    }

    /** Borra la sesión guardada en este dispositivo. */
    fun disconnect() {
        Engine.call("config/delete", JSONObject().put("name", REMOTE))
    }
}
