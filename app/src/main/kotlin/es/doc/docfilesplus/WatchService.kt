package es.doc.docfilesplus

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Log

/**
 * Acompaña a las ediciones abiertas: evita que Android congele la app, detecta los
 * guardados y los sube. Si aun así muere, SyncJob continúa desde la cola en disco.
 */
class WatchService : Service() {
    private lateinit var handler: Handler
    private var lastActivity = 0L
    private var retryMs = RETRY_MIN
    private var retryAt = 0L
    private val refresh = { showState() }

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post {
                retryAt = 0
                retryMs = RETRY_MIN
            }
            check(0)
        }
    }

    private val tick = Runnable { work() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = this
        handler = Handler(HandlerThread("watch").apply { start() }.looper)
        lastActivity = SystemClock.elapsedRealtime()
        Work.listeners.add(refresh)
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(
                Notices.WATCH_ID,
                Notices.watching(this, Work.store(this).visible()),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (e: IllegalStateException) {
            // Android no siempre permite volver a primer plano: sigue el trabajo programado.
            Log.w("DOCFiles+", "Sin primer plano", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == STOP) {
            handler.post { finishIfIdle() }
        } else {
            lastActivity = SystemClock.elapsedRealtime()
            handler.post {
                retryAt = 0
                retryMs = RETRY_MIN
            }
            check(0)
        }
        return START_STICKY
    }

    private fun check(delayMs: Long) {
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, delayMs)
    }

    private fun work() {
        val now = SystemClock.elapsedRealtime()
        try {
            val pending = Work.syncer(this).scan()
            if (pending > 0) lastActivity = now
            // Queda programado antes de intentarlo, por si el proceso muere a mitad.
            Work.schedule(this)
            if (pending > 0 && now >= retryAt) {
                val left = Work.syncNow(this)
                if (left > 0) {
                    // Los primeros intentos son rápidos: el editor puede estar aún escribiendo.
                    retryAt = SystemClock.elapsedRealtime() + retryMs
                    retryMs = (retryMs * 2).coerceAtMost(RETRY_MAX)
                } else {
                    retryMs = RETRY_MIN
                    retryAt = 0
                    Work.schedule(this)
                }
            }
        } catch (e: Exception) {
            Log.w("DOCFiles+", "Revisión fallida", e)
            retryAt = SystemClock.elapsedRealtime() + RETRY_MAX
        }
        Notices.problems(this)
        if (now - lastActivity > IDLE_MS && finishIfIdle()) return
        val wait = if (retryAt > 0) retryAt - SystemClock.elapsedRealtime() else POLL_MS
        check(wait.coerceIn(500, POLL_MS))
    }

    /** Solo se detiene si no queda nada por subir. */
    private fun finishIfIdle(): Boolean {
        val pending = runCatching { Work.syncer(this).scan() }.getOrDefault(1)
        if (pending > 0) {
            check(0)
            return false
        }
        stopSelf()
        return true
    }

    private fun showState() {
        if (running !== this) return
        getSystemService(NotificationManager::class.java)
            .notify(Notices.WATCH_ID, Notices.watching(this, Work.store(this).visible()))
    }

    override fun onDestroy() {
        running = null
        Work.listeners.remove(refresh)
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        handler.removeCallbacksAndMessages(null)
        handler.looper.quitSafely()
        super.onDestroy()
    }

    companion object {
        const val STOP = "es.doc.docfilesplus.STOP"
        private const val POLL_MS = 10_000L
        private const val RETRY_MIN = 2_500L
        private const val RETRY_MAX = 5 * 60_000L
        private const val IDLE_MS = 2 * 60 * 60_000L

        @Volatile
        private var running: WatchService? = null

        /** Llamar con la app en pantalla. */
        fun start(context: Context) {
            context.startForegroundService(Intent(context, WatchService::class.java))
        }

        /** Un editor ha terminado de escribir. */
        fun changed(context: Context) {
            val service = running
            if (service != null) {
                service.handler.post {
                    service.retryAt = 0
                    service.retryMs = RETRY_MIN
                }
                service.check(2_200)
            } else {
                runCatching { Work.syncer(context).scan() }
                Work.schedule(context)
            }
        }
    }
}
