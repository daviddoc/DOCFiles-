package es.doc.docfilesplus

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** Operaciones comunes de los sitios que maneja Rclone. Todas bloquean. */
abstract class Rclone {
    /** Nombre del sitio en Rclone, con la carpeta de la que parten las rutas. */
    abstract val fs: String

    /** Puede haber documentos de Google, que no son archivos. */
    protected open val googleDocs get() = false

    fun list(path: String): List<RemoteItem> {
        val opt = JSONObject().put("noMimeType", true)
        val items = Engine.call(
            "operations/list",
            JSONObject().put("fs", fs).put("remote", path).put("opt", opt),
        ).getJSONArray("list")
        return (0 until items.length()).map {
            val item = items.getJSONObject(it)
            RemoteItem(
                name = item.getString("Name"),
                path = item.getString("Path"),
                isDir = item.getBoolean("IsDir"),
                size = item.optLong("Size", -1),
                modified = item.optString("ModTime").takeUnless { it.startsWith("0001") }.orEmpty(),
                link = if (googleDocs && !item.getBoolean("IsDir") && item.optLong("Size", -1) < 0) "https://drive.google.com/open?id=${item.optString("ID")}" else "",
            )
        }
    }

    fun makeFolder(path: String) {
        Engine.call("operations/mkdir", JSONObject().put("fs", fs).put("remote", path))
    }

    /** Copia dentro de un mismo sitio. El destino no debe existir. */
    fun duplicate(path: String, isDir: Boolean, to: String) {
        if (isDir) Engine.call("sync/copy", folders(path, to)) else Engine.call("operations/copyfile", files(path, to))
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

    /** En OneDrive, a la papelera. En SMB y FTP se borra para siempre. */
    fun remove(path: String, isDir: Boolean) {
        Engine.call(
            if (isDir) "operations/purge" else "operations/deletefile",
            JSONObject().put("fs", fs).put("remote", path),
        )
    }

    private fun files(from: String, to: String) =
        JSONObject().put("srcFs", fs).put("srcRemote", from).put("dstFs", fs).put("dstRemote", to)

    private fun folders(from: String, to: String) =
        JSONObject().put("srcFs", fs + from).put("dstFs", fs + to)
            .put("createEmptySrcDirs", true).put("deleteEmptySrcDirs", true)

    protected fun copy(srcFs: String, src: String, dstFs: String, dst: String) {
        // IgnoreTimes: escribe siempre. Si no, dos guardados del mismo tamaño en el mismo segundo parecerían iguales.
        // IgnoreSize e IgnoreChecksum: si Rclone ve que lo recibido no coincide, BORRA el destino. OneDrive retoca
        // los documentos de Office, así que borraría el original. La comprobación se hace aparte, sin borrar nada.
        // Inplace: el nombre provisional ya lo pone la app donde hace falta.
        val config = JSONObject().put("IgnoreTimes", true).put("IgnoreSize", true).put("IgnoreChecksum", true).put("Inplace", true)
        Engine.call(
            "operations/copyfile",
            JSONObject().put("srcFs", srcFs).put("srcRemote", src).put("dstFs", dstFs).put("dstRemote", dst)
                .put("_config", config).put("_group", group),
        )
    }

    companion object {
        const val GROUP = "traspaso"

        /** Las copias van en un grupo aparte, para medirlas y cortarlas sin tocar lo que se esté abriendo. */
        const val COPIES = "copias"
        private val groups = ThreadLocal<String>()
        fun useGroup(name: String) = groups.set(name)
        val group: String get() = groups.get() ?: GROUP

        /** Bytes recibidos y enviados por un grupo desde que arrancó la app. */
        fun transferred(group: String): Long = Engine.call("core/stats", JSONObject().put("group", group)).optLong("bytes")

        /** Ejecuta una descarga o una subida que [watch] puede cortar. */
        fun cancellable(watch: Watch, block: () -> Unit) {
            watch.check()
            val mine = group
            watch.onCancel = { runCatching { Engine.call("job/stopgroup", JSONObject().put("group", mine)) } }
            try {
                block()
            } catch (e: IOException) {
                watch.check()
                throw e
            } finally {
                watch.onCancel = {}
            }
            watch.check()
        }
    }
}

/** Nubes que dan la huella de cada archivo: se comprueba lo subido sin volver a descargarlo. */
abstract class HashedDrive : Rclone(), Remote {
    /** Nombre de la huella en Rclone. */
    protected abstract val hashName: String

    override fun stat(path: String): RemoteState? {
        val state = state(fs, path) ?: return null
        if (state.size < 0) throw EngineException("«${Paths.name(path)}» es un documento de Google: se abre y se edita en su app")
        // kDrive no la da de lo que se subió por partes: se calcula leyéndolo.
        return if (state.hash.isEmpty()) state.copy(hash = read(path)) else state
    }

    private fun read(path: String): String = Engine.call(
        "operations/hashsumfile",
        JSONObject().put("fs", fs).put("remote", path).put("hashType", hashName).put("download", true).put("_group", group),
    ).getString("hash")

    /** Un documento de Google no tiene tamaño. */
    fun isConverted(path: String) = googleDocs && (state(fs, path)?.size ?: 0) < 0

    override fun hash(file: File): String =
        state(file.parent!!, file.name)?.hash ?: throw EngineException("Falta la copia en el móvil")

    private fun state(fs: String, path: String): RemoteState? {
        val opt = JSONObject()
            .put("filesOnly", true)
            .put("noModTime", true)
            .put("noMimeType", true)
            .put("showHash", true)
            .put("hashTypes", JSONArray().put(hashName))
        val out = Engine.call(
            "operations/stat",
            JSONObject().put("fs", fs).put("remote", path).put("opt", opt),
        )
        if (!out.has("item")) throw EngineException("Respuesta inesperada al consultar el archivo")
        if (out.isNull("item")) return null
        val item = out.getJSONObject("item")
        val size = item.getLong("Size")
        // De un archivo vacío puede no haber huella. Todos son iguales, así que no hace falta.
        return RemoteState(if (size == 0L) "vacio" else item.optJSONObject("Hashes")?.optString(hashName).orEmpty(), size)
    }

    override fun download(path: String, target: File) = copy(fs, path, target.parent!!, target.name)
    override fun upload(source: File, path: String) = copy(source.parent!!, source.name, fs, path)
}

/** Asistente de conexión de Rclone para las nubes, que se autorizan en el navegador. */
object Login {
    /** Se detiene mientras la persona inicia sesión; [authUrl] da entonces la dirección que hay que abrir. */
    fun run(name: String, type: String, parameters: JSONObject, choose: (title: String, options: List<Choice>) -> String) {
        fun step(method: String, opt: JSONObject) = Engine.call(
            method,
            JSONObject().put("name", name).put("type", type).put("opt", opt)
                .put("parameters", JSONObject(parameters.toString()).put("config_is_local", "true")),
        )
        var state = step("config/create", JSONObject().put("nonInteractive", true))
        var count = 0
        while (state.optString("State").isNotEmpty()) {
            if (++count > 20) throw EngineException("El asistente de conexión no termina")
            state.optString("Error").takeIf { it.isNotEmpty() }?.let { throw EngineException(it) }
            val option = state.optJSONObject("Option") ?: throw EngineException("Respuesta inesperada del asistente de conexión")
            state = step(
                "config/update",
                JSONObject().put("nonInteractive", true).put("continue", true)
                    .put("state", state.getString("State")).put("result", answer(option, choose)),
            )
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
            "config_drive_ok", "config_is_local" -> "true"
            // Google: seguir con el identificador de Rclone, y la unidad de la persona, no una compartida.
            "config_shared_client_id" -> "true"
            "config_change_team_drive" -> "false"
            // Solo aparece al guardar una sesión recién iniciada.
            "config_refresh_token" -> "false"
            else -> throw EngineException("Pregunta no prevista: ${option.getString("Name")}")
        }
    }

    /** Dirección local de inicio de sesión, o null si aún no está lista. */
    fun authUrl(): String? = Engine.call("config/oauthstatus").optString("authUrl").takeIf { it.isNotEmpty() }

    fun cancel() {
        runCatching { Engine.call("config/oauthstop") }
    }
}
