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

    /** Extrae un RAR en una carpeta vacía. */
    fun extractRar(archive: File, into: File, password: String?, watch: Watch) {
        into.mkdirs()
        watch.check()
        watch.onCancel = { Bridge.cancelRar() }
        watch.outside = { Bridge.rarProgress() }
        try {
            Bridge.extractRar(archive.path, password.orEmpty(), into.path)
        } catch (e: Exception) {
            watch.check()
            if (e.message == Bridge.RarPassword) throw BadPassword()
            throw EngineException(e.message ?: "No se ha podido extraer el RAR")
        } finally {
            watch.onCancel = {}
            val done = Bridge.rarProgress()
            watch.outside = { done }
        }
    }

    /** Pone un archivo ya comprobado en el sitio de otro, sin que el servidor se quede nunca sin ninguno. */
    fun replace(fs: String, temp: String, dest: String, overwrite: Boolean) = try {
        Bridge.replace(fs, temp, dest, overwrite)
    } catch (e: Exception) {
        throw EngineException(e.message ?: "No se ha podido sustituir el archivo")
    }

    fun previousName(path: String): String = Bridge.previousName(path)

    fun listRar(archive: File, password: String?): List<Archives.Entry> {
        val text = try {
            Bridge.listRar(archive.path, password.orEmpty())
        } catch (e: Exception) {
            if (e.message == Bridge.RarPassword) throw BadPassword()
            throw EngineException(e.message ?: "No se ha podido leer el RAR")
        }
        val found = org.json.JSONArray(text)
        return (0 until found.length()).map(found::getJSONObject).map { Archives.Entry(it.getString("Name"), it.getBoolean("Dir"), it.getLong("Size"), it.getLong("Modified")) }
    }

    fun rarSize(archive: File, password: String?): Long = Bridge.rarSize(archive.path, password.orEmpty())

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
