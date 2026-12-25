package es.doc.docfilesplus

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log

/** Evita que Android congele la app mientras copia, comprime o extrae, y permite cancelarlo. */
class BusyService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val update = object : Runnable {
        override fun run() {
            manager().notify(ID, notification())
            main.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
    private fun manager() = getSystemService(NotificationManager::class.java)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        manager().createNotificationChannel(
            NotificationChannel(CHANNEL, "Copias y comprimidos", NotificationManager.IMPORTANCE_LOW),
        )
        startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        running = this
        if (intent?.action == CANCEL) Browser.cancel()
        main.removeCallbacks(update)
        // Si acabó antes de que arrancara el servicio, no hay nada que esperar.
        if (Browser.canCancel || Browser.busy != null) main.postDelayed(update, 1000) else stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = null
        main.removeCallbacks(update)
        super.onDestroy()
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, BusyService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(Browser.busy ?: "Terminando…")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, Browser.percent ?: 0, Browser.percent == null)
            .addAction(Notification.Action.Builder(null, "Cancelar", cancel).build())
            .build()
    }

    companion object {
        private const val ID = 4
        private const val CHANNEL = "operaciones"
        private const val CANCEL = "es.doc.docfilesplus.CANCEL"
        private var running: BusyService? = null

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, BusyService::class.java))
            } catch (e: IllegalStateException) {
                // Fuera de pantalla Android puede no permitirlo. La operación sigue igualmente.
                Log.w("DOCFiles+", "Sin aviso de la operación", e)
            }
        }

        /** Si aún no ha arrancado, se detiene solo en onStartCommand. */
        fun stop() {
            running?.stopSelf()
        }
    }
}
