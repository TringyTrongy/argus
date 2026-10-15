package dev.sago.app.engine

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import dev.sago.app.MainActivity
import dev.sago.app.R
import dev.sago.app.graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps the process, and with it the loaded model, alive so Sago answers without a cold start.
 * Milestone 3 adds the microphone type to this service for the voice loop.
 */
class SagoService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var foreground = false

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_ready), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
        try {
            startForeground(ID, notification(graph.engine.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            foreground = true
            instance = this
        } catch (e: ForegroundServiceStartNotAllowedException) {
            // A sticky restart from the background isn't allowed to go foreground; wait for the app to open.
            Log.w("Sago", "Foreground start refused", e)
            stopSelf()
            return
        }
        scope.launch {
            graph.engine.state.collect { nm.notify(ID, notification(it)) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            graph.engine.unload()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!foreground) return START_NOT_STICKY
        if (intent?.getBooleanExtra(EXTRA_WAKE, false) == true || intent?.action == ACTION_MIC) {
            // The app is in the foreground (the user just pressed talk), so the microphone type may be added.
            retype(add = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        }
        graph.engine.ensureLoaded()
        graph.speech.ensureLoaded()
        if (intent?.hasExtra(EXTRA_WAKE) == true) graph.wake.setEnabled(intent.getBooleanExtra(EXTRA_WAKE, false))
        return START_STICKY
    }

    /** The service's types now: special use always, the microphone and camera while they are in use. */
    private var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE

    /** Main thread. False when Android refuses the change (a type whose permission isn't granted, say). */
    private fun retype(add: Int = 0, remove: Int = 0): Boolean {
        val next = (types or add) and remove.inv()
        if (next == types) return true
        return runCatching {
            startForeground(ID, notification(graph.engine.state.value), next)
            types = next
        }.onFailure { Log.w("Sago", "Service type $next refused", it) }.isSuccess
    }

    override fun onDestroy() {
        instance = null
        graph.wake.setEnabled(false)
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(state: EngineState): Notification {
        val text = when (state) {
            is EngineState.Ready -> getString(R.string.notif_ready, state.model)
            is EngineState.Loading -> getString(R.string.notif_loading, state.model)
            is EngineState.MissingModel -> getString(R.string.notif_missing)
            is EngineState.Failed -> getString(R.string.notif_failed)
            EngineState.Unloaded -> getString(R.string.notif_unloaded)
            is EngineState.Paused -> getString(R.string.notif_paused, state.reason)
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, SagoService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_sago)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, getString(R.string.notif_stop), stop).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "sago_ready"
        private const val ID = 1
        private const val ACTION_STOP = "dev.sago.app.STOP"
        private const val ACTION_MIC = "dev.sago.app.MIC"
        private const val EXTRA_WAKE = "wake"

        fun start(context: Context, wake: Boolean? = null) {
            val intent = Intent(context, SagoService::class.java)
            wake?.let { intent.putExtra(EXTRA_WAKE, it) }
            context.startForegroundService(intent)
        }

        @Volatile private var instance: SagoService? = null

        /**
         * Runs [block] with the camera type on the service: Android lets an app use the camera only from the
         * screen or from a service of that type, and Sago's overlay isn't counted as on screen. A service the
         * default assistant starts may take it from the background.
         */
        suspend fun <T> withCamera(block: suspend () -> T): T {
            val service = instance
            val camera = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            val added = service != null && withContext(Dispatchers.Main) { service.retype(add = camera) }
            try {
                return block()
            } finally {
                if (added) withContext(Dispatchers.Main + NonCancellable) { service?.retype(remove = camera) }
            }
        }

        /** Keeps the microphone usable if the user leaves the app mid-turn. Call while the app is visible. */
        fun useMicrophone(context: Context) {
            context.startForegroundService(Intent(context, SagoService::class.java).setAction(ACTION_MIC))
        }
    }
}
