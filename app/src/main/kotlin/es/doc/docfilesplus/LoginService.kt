package es.doc.docfilesplus

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/**
 * Mantiene viva la app mientras la persona está en el navegador. Sin esto, Android
 * podría congelarla y Microsoft no tendría a quién devolver la autorización.
 */
class LoginService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Inicio de sesión", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Esperando el inicio de sesión")
            .setContentText("Toca para volver a DOCFiles+")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        running = this
        // Si la conexión acabó antes de que arrancara el servicio, no hay nada que esperar.
        if (!Session.connecting) stopSelf()
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "login"

        private var running: LoginService? = null

        fun start(context: Context) {
            context.startForegroundService(Intent(context, LoginService::class.java))
        }

        /**
         * Si el servicio aún no ha arrancado, se detiene solo en onStartCommand.
         * Pararlo antes de mostrar la notificación haría que Android cerrase la app.
         */
        fun stop() {
            running?.stopSelf()
        }
    }
}
