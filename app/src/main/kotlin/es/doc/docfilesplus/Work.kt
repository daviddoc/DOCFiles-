package es.doc.docfilesplus

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.ArrayAdapter
import android.widget.TextView
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

/** Une el sincronizador con Android. */
object Work {
    private const val JOB_NOW = 1
    private const val JOB_REVIEW = 2
    private const val REVIEW_MS = 15 * 60 * 1000L
    private const val LENT_MS = 24 * 60 * 60 * 1000L
    private const val KEEP_MS = 7 * 24 * 60 * 60 * 1000L

    private val main = Handler(Looper.getMainLooper())
    private var instance: Pair<WorkStore, Syncer>? = null

    /** Avisos de cambio, siempre en el hilo principal. */
    val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun store(context: Context) = parts(context).first
    fun syncer(context: Context) = parts(context).second

    @Synchronized
    private fun parts(context: Context): Pair<WorkStore, Syncer> = instance ?: run {
        Servers.load(context)
        val store = WorkStore(context.applicationContext.filesDir.resolve("trabajo"))
        store.removeUnfinished()
        (store to Syncer(store, OneDrive, device = deviceName(context), others = Servers::remoteFor, lent = { id -> lentFolder(context)?.resolve(id) }) { notifyChange() }).also { instance = it }
    }

    /** Carpeta de la app que otras apps pueden ver. Solo para documentos de Office de una nube o un servidor. */
    fun lentFolder(context: Context): File? {
        @Suppress("DEPRECATION")
        return context.applicationContext.externalMediaDirs.firstOrNull()?.resolve("editar")
    }

    private fun remote(path: String): Remote =
        if (Disks.isCloud(path)) OneDrive else Servers.remote(Paths.place(path)) ?: throw EngineException("Esa conexión ya no existe")

    // Con la ruta completa, para cualquier sitio que no esté en el dispositivo.

    fun open(context: Context, path: String) = syncer(context).open(Paths.raw(path), remote(path))
    fun requireClean(context: Context, path: String) = syncer(context).requireClean(Paths.raw(path), remote(path))
    fun alter(context: Context, path: String, to: String?, change: () -> Unit) =
        syncer(context).alter(Paths.raw(path), to?.let(Paths::raw), remote(path), change)

    /** Lo que se ha escrito aquí y aún no está en el servidor, si lo hay. */
    fun unsent(context: Context, path: String): WorkItem? {
        val account = if (Disks.isCloud(path)) OneDrive.account() else Paths.place(path)
        return store(context).find(account, Paths.raw(path))?.takeIf { syncer(context).isDirty(it) }
    }

    /** El nombre que la persona ha puesto al dispositivo o, si no hay, el modelo. */
    fun deviceName(context: Context): String =
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            ?.takeIf { it.isNotBlank() } ?: "${Build.MANUFACTURER} ${Build.MODEL}"

    fun notifyChange() {
        main.post { listeners.forEach { it() } }
    }

    /** Sube lo pendiente. Bloquea. Devuelve cuántos archivos quedan sin subir. */
    fun syncNow(context: Context): Int {
        // Lo primero es anotar los cambios: no depende del motor ni de la red.
        syncer(context).scan()
        Engine.start(context)
        val left = syncer(context).syncAll()
        syncer(context).cleanUp(System.currentTimeMillis() - KEEP_MS)
        syncer(context).takeBack(System.currentTimeMillis() - LENT_MS)
        return left
    }

    /**
     * Deja programadas las subidas para cuando haya red, aunque la app se cierre o el
     * móvil se reinicie. Android decide el momento exacto.
     */
    fun schedule(context: Context) {
        val jobs = context.getSystemService(JobScheduler::class.java)
        val items = store(context).list()
        val component = ComponentName(context, SyncJob::class.java)

        if (items.any { it.state != SyncState.SYNCED && it.state != SyncState.CONFLICT }) {
            if (jobs.getPendingJob(JOB_NOW) == null) {
                jobs.schedule(
                    JobInfo.Builder(JOB_NOW, component)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                        .setPersisted(true)
                        .build(),
                )
            }
        } else {
            jobs.cancel(JOB_NOW)
        }
        // Mientras haya copias de trabajo, se revisan por si un editor guardó sin avisar.
        if (items.isEmpty()) {
            jobs.cancel(JOB_REVIEW)
        } else if (jobs.getPendingJob(JOB_REVIEW) == null) {
            jobs.schedule(
                JobInfo.Builder(JOB_REVIEW, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(REVIEW_MS)
                    .setPersisted(true)
                    .build(),
            )
        }
    }

    /** Lo demás se abre solo para leer: así ver una foto no deja la app pendiente de cambios. */
    fun canEdit(path: String): Boolean {
        // OneDrive retoca estos formatos y no se puede comprobar la subida; un servidor de red no toca nada.
        if (Office.isReadOnly(path) && !Disks.isNet(path)) return false
        val type = mimeType(Paths.name(path))
        return listOf("image/", "audio/", "video/").none(type::startsWith) &&
            Paths.extension(path) !in setOf("apk", "zip", "7z", "rar", "gz", "tgz", "tar")
    }

    fun mimeType(name: String): String = when (val ext = Paths.extension(name)) {
        "md", "markdown" -> "text/markdown"
        "txt", "log", "csv", "json", "yaml", "yml", "ini", "conf", "ics", "css", "js", "py", "sh" -> "text/plain"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    /**
     * Abre la copia de trabajo con la app elegida la última vez para ese tipo de archivo.
     * Si no hay ninguna, o con [choose], Android pregunta y se recuerda la respuesta.
     */
    fun openEditor(activity: Activity, item: WorkItem, choose: Boolean) {
        val editable = canEdit(item.full())
        if (editable) WatchService.start(activity)
        val lent = if (editable && Office.isModern(item.name)) runCatching { syncer(activity).lend(item) }.getOrNull() else null
        val uri = lent?.let { WorkProvider.disk(it) } ?: Uri.Builder().scheme("content").authority(WorkProvider.AUTHORITY)
            .appendPath(item.id).appendPath(item.name).build()
        launch(activity, uri, item.name, editable, choose, lent)
    }

    /** Abre un archivo del dispositivo. Lo que guarde el editor va directo a él. */
    fun openLocal(activity: Activity, path: String, choose: Boolean) =
        launch(activity, WorkProvider.disk(path), Paths.name(path), true, choose, Disks.of(path).file(Paths.raw(path)))

    /** Abre una copia que no se devuelve a ningún sitio, como lo que hay en un comprimido: solo para leer. */
    fun openCopy(activity: Activity, file: File, choose: Boolean) = launch(activity, WorkProvider.share(file), file.name, false, choose, null)

    private fun launch(activity: Activity, uri: Uri, name: String, editable: Boolean, choose: Boolean, file: File?) {
        var flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (editable) {
            flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        }
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType(name))
            clipData = ClipData.newRawUri(name, uri)
            addFlags(flags)
        }

        val ext = Paths.extension(name)
        val known = Prefs.editors[ext]?.let(ComponentName::unflattenFromString)
        if (editable && file != null && Office.isOffice(name) && launchOffice(activity, view, file, ext, known.takeIf { !choose })) return
        if (known != null && !choose) {
            try {
                activity.startActivity(Intent(view).setComponent(known))
                return
            } catch (e: ActivityNotFoundException) {
                Prefs.setEditor(ext, null)
            } catch (e: SecurityException) {
                Prefs.setEditor(ext, null)
            }
        }
        // Android escribe en este aviso la app elegida; por eso debe ser modificable.
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val chosen = PendingIntent.getBroadcast(
            activity, ext.hashCode(),
            Intent(activity, EditorChosen::class.java).putExtra(EditorChosen.EXTENSION, ext),
            PendingIntent.FLAG_UPDATE_CURRENT or mutable,
        )
        activity.startActivity(
            Intent.createChooser(view, "Abrir $name con", chosen.intentSender).addFlags(flags),
        )
    }

    /**
     * Las apps de Microsoft tratan como de solo lectura lo que se les da como content://, aunque puedan
     * escribir en ello: solo guardan en el sitio si reciben la ruta (file://). Las demás siguen con [view].
     * El selector de Android no permite distinguirlas, así que la lista es propia.
     */
    private fun launchOffice(activity: Activity, view: Intent, file: File, ext: String, known: ComponentName?): Boolean {
        val direct = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.fromFile(file), view.type)
        val packages = activity.packageManager
        fun apps(intent: Intent) = packages.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).filter { it.activityInfo.exported }
        fun microsoft(name: String) = name.startsWith("com.microsoft.")
        val byPath = apps(direct).filter { microsoft(it.activityInfo.packageName) }.distinctBy { it.activityInfo.packageName }
        val able = byPath.map { it.activityInfo.packageName }.toSet()
        fun open(app: ComponentName): Boolean {
            // La actividad que admite rutas puede no ser la que se recordó.
            val target = byPath.firstOrNull { it.activityInfo.packageName == app.packageName }?.activityInfo?.let { ComponentName(it.packageName, it.name) }
            if (microsoft(app.packageName)) OpenLog.note("${app.packageName}: .$ext ${if (target != null) "por su ruta" else "sin ruta, no la admite"}")
            // Android no deja por defecto pasar rutas a otra app. Esta restricción no protege nada más aquí.
            if (target != null) StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().build())
            return try {
                activity.startActivity(if (target != null) direct.setComponent(target) else Intent(view).setComponent(app))
                true
            } catch (e: ActivityNotFoundException) {
                false
            } catch (e: SecurityException) {
                false
            }
        }
        if (known != null) {
            if (open(known)) return true
            Prefs.setEditor(ext, null)
        }
        val list = byPath + apps(view).filter { it.activityInfo.packageName !in able && it.activityInfo.packageName != activity.packageName }
        if (list.isEmpty()) return false
        val names = list.map { it.loadLabel(packages).toString() }
        val rows = object : ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1, names) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    val side = Ui.dp(context, 32)
                    setCompoundDrawables(list[position].loadIcon(packages).apply { setBounds(0, 0, side, side) }, null, null, null)
                    compoundDrawablePadding = Ui.dp(context, 16)
                }
        }
        AlertDialog.Builder(activity)
            .setTitle("Abrir ${file.name} con")
            .setAdapter(rows) { _, index ->
                val app = list[index].activityInfo.let { ComponentName(it.packageName, it.name) }
                if (open(app)) Prefs.setEditor(ext, app.flattenToString())
                else android.widget.Toast.makeText(activity, "${names[index]} no ha podido abrirlo", android.widget.Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Cancelar", null)
            .show()
        return true
    }
}

/** Recuerda la app elegida para cada tipo de archivo. */
class EditorChosen : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ext = intent.getStringExtra(EXTENSION) ?: return
        @Suppress("DEPRECATION")
        val app = intent.getParcelableExtra<ComponentName>(Intent.EXTRA_CHOSEN_COMPONENT) ?: return
        Prefs.load(context)
        Prefs.setEditor(ext, app.flattenToString())
    }

    companion object {
        const val EXTENSION = "extension"
    }
}
