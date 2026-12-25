package es.doc.docfilesplus

import android.content.Context
import es.doc.docfilesplus.engine.bridge.Bridge
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

class EngineException(message: String) : IOException(message)

/** Acceso al motor Rclone. Sus llamadas bloquean: nunca desde el hilo principal. */
object Engine {
    @Synchronized
    fun start(context: Context) {
        val config = File(context.noBackupFilesDir, "motor.conf")
        Bridge.start(config.path, Vault.password(context), context.cacheDir.path)
    }

    fun call(method: String, input: JSONObject = JSONObject()): JSONObject {
        val result = Bridge.call(method, input.toString())
        val output = try {
            JSONObject(result.output.ifBlank { "{}" })
        } catch (e: JSONException) {
            throw EngineException("Respuesta no válida del motor en $method")
        }
        if (result.status != 200L) {
            throw EngineException(output.optString("error").ifBlank { "Error ${result.status} en $method" })
        }
        return output
    }
}
