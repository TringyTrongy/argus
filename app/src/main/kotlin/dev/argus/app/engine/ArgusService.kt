package dev.argus.app.engine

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
import dev.argus.app.MainActivity
import dev.argus.app.R
import dev.argus.app.graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the process, and with it the loaded model, alive so Argus answers without a cold start.
 * Milestone 3 adds the microphone type to this service for the voice loop.
 */
class ArgusService : Service() {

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
        } catch (e: ForegroundServiceStartNotAllowedException) {
            // A sticky restart from the background isn't allowed to go foreground; wait for the app to open.
            Log.w("Argus", "Foreground start refused", e)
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
            runCatching {
                startForeground(
                    ID, notification(graph.engine.state.value),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            }.onFailure { Log.w("Argus", "Microphone service type refused", it) }
        }
        graph.engine.ensureLoaded()
        graph.speech.ensureLoaded()
        if (intent?.hasExtra(EXTRA_WAKE) == true) graph.wake.setEnabled(intent.getBooleanExtra(EXTRA_WAKE, false))
        return START_STICKY
    }

    override fun onDestroy() {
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
            this, 1, Intent(this, ArgusService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_argus)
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
        private const val CHANNEL = "argus_ready"
        private const val ID = 1
        private const val ACTION_STOP = "dev.argus.app.STOP"
        private const val ACTION_MIC = "dev.argus.app.MIC"
        private const val EXTRA_WAKE = "wake"

        fun start(context: Context, wake: Boolean? = null) {
            val intent = Intent(context, ArgusService::class.java)
            wake?.let { intent.putExtra(EXTRA_WAKE, it) }
            context.startForegroundService(intent)
        }

        /** Keeps the microphone usable if the user leaves the app mid-turn. Call while the app is visible. */
        fun useMicrophone(context: Context) {
            context.startForegroundService(Intent(context, ArgusService::class.java).setAction(ACTION_MIC))
        }
    }
}
