package es.doc.docfilesplus

import android.app.job.JobParameters
import android.app.job.JobService
import kotlin.concurrent.thread

/** Subidas que Android lanza cuando hay red, también tras cerrar la app o reiniciar. */
class SyncJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "sync-job") {
            val left = runCatching { Work.syncNow(this) }.getOrDefault(1)
            Notices.problems(this)
            jobFinished(params, left > 0)
            // La revisión periódica puede haber encontrado cambios nuevos.
            if (left > 0) Work.schedule(this)
        }
        return true
    }

    // La copia y la cola están en disco: basta con repetir.
    override fun onStopJob(params: JobParameters) = true
}
