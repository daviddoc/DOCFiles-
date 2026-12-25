package es.doc.docfilesplus

import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/** Operaciones comunes de los sitios que maneja Rclone. Todas bloquean. */
abstract class Rclone {
    /** Nombre del sitio en Rclone, con la carpeta de la que parten las rutas. */
    abstract val fs: String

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
                .put("_config", config).put("_group", GROUP),
        )
    }

    companion object {
        const val GROUP = "traspaso"

        /** Bytes recibidos o enviados por la transferencia en curso. */
        fun transferred(): Long =
            Engine.call("core/stats", JSONObject().put("group", GROUP)).optJSONArray("transferring")?.optJSONObject(0)?.optLong("bytes") ?: 0

        /** Ejecuta una descarga o una subida que [watch] puede cortar. */
        fun cancellable(watch: Watch, block: () -> Unit) {
            watch.check()
            watch.onCancel = { runCatching { Engine.call("job/stopgroup", JSONObject().put("group", GROUP)) } }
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
