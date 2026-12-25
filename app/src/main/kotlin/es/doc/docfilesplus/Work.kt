package es.doc.docfilesplus

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.webkit.MimeTypeMap
import java.util.concurrent.CopyOnWriteArraySet

/** Une el sincronizador con Android. */
object Work {
    private const val JOB_NOW = 1
    private const val JOB_REVIEW = 2
    private const val REVIEW_MS = 15 * 60 * 1000L
    private const val KEEP_MS = 7 * 24 * 60 * 60 * 1000L

    /** Extensiones que OneDrive de empresa puede modificar al recibirlas: la comprobación fallaría. */
    private val rewritten = setOf(
        "doc", "docx", "dot", "dotx", "docm", "xls", "xlsx", "xlsm", "xlsb", "ppt", "pptx", "pptm", "html", "htm", "aspx",
    )

    private val main = Handler(Looper.getMainLooper())
    private var instance: Pair<WorkStore, Syncer>? = null

    /** Avisos de cambio, siempre en el hilo principal. */
    val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun store(context: Context) = parts(context).first
    fun syncer(context: Context) = parts(context).second

    @Synchronized
    private fun parts(context: Context): Pair<WorkStore, Syncer> = instance ?: run {
        val store = WorkStore(context.applicationContext.filesDir.resolve("trabajo"))
        store.removeUnfinished()
        (store to Syncer(store, OneDrive, device = deviceName(context)) { notifyChange() }).also { instance = it }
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

    fun canEdit(path: String): Boolean =
        path.startsWith("${OneDrive.TEST_FOLDER}/") && extension(path) !in rewritten

    private fun extension(path: String) = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()

    fun mimeType(name: String): String = when (val ext = extension(name)) {
        "md", "markdown" -> "text/markdown"
        "txt", "log", "csv", "json", "yaml", "yml", "ini", "conf" -> "text/plain"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    /** Intención para abrir la copia de trabajo con el editor que elija la persona. */
    fun editIntent(item: WorkItem): Intent {
        val uri = Uri.Builder().scheme("content").authority(WorkProvider.AUTHORITY)
            .appendPath(item.id).appendPath(item.name).build()
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType(item.name))
            clipData = ClipData.newRawUri(item.name, uri)
            addFlags(flags)
        }
        return Intent.createChooser(view, "Abrir ${item.name} con").addFlags(flags)
    }
}
