package com.kovence.powercontrol.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.kovence.powercontrol.data.ApiClient
import com.kovence.powercontrol.data.ApiResult
import com.kovence.powercontrol.data.ConnectionStatus
import com.kovence.powercontrol.data.PreferencesStore
import com.kovence.powercontrol.data.RealtimeClient
import com.kovence.powercontrol.data.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Persistent self-hosted foreground service that maintains an encrypted WebSocket
 * for incoming UPS & power-loss call alerts even when the UI is swiped away or after reboot.
 */
class PowerMonitorService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var apiClient: ApiClient
    private lateinit var sessionStore: SessionStore
    private lateinit var preferencesStore: PreferencesStore
    private var realtimeClient: RealtimeClient? = null
    private var refreshRetryJob: Job? = null
    private var networkCallbackRegistered = false
    private var lastNotificationConnected: Boolean? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            serviceScope.launch {
                val session = sessionStore.load() ?: return@launch
                val prefs = preferencesStore.load()
                if (!prefs.upsAlertsEnabled || !apiClient.isConfigured) return@launch
                val client = realtimeClient ?: return@launch
                if (!client.isAuthenticated()) {
                    client.start(session, forceReconnect = true)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        apiClient = ApiClient()
        sessionStore = SessionStore(applicationContext)
        preferencesStore = PreferencesStore(applicationContext)
        AlertDispatcher.ensureChannels(this)
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            try {
                promoteToForeground(connected = false)
            } catch (_: Exception) {
            }
            shutdownService()
            return START_NOT_STICKY
        }

        val session = sessionStore.load()
        val prefs = preferencesStore.load()
        if (session == null || !prefs.upsAlertsEnabled || !apiClient.isConfigured) {
            // Promote briefly before stopping when launched via startForegroundService so Android 8+ never throws.
            try {
                promoteToForeground(connected = false)
            } catch (_: Exception) {
            }
            shutdownService()
            return START_NOT_STICKY
        }

        isServiceRunning = true

        val currentlyLive = realtimeClient?.isAuthenticated() == true
        promoteToForeground(connected = currentlyLive)
        scheduleWatchdog(this, WATCHDOG_INTERVAL_MS)

        if (realtimeClient == null) {
            realtimeClient = RealtimeClient(
                apiClient = apiClient,
                scope = serviceScope,
                onConnectionChanged = { status ->
                    updateForegroundNotification(status == ConnectionStatus.LIVE)
                },
                onStateSnapshot = { _, _ -> },
                onCommandUpdated = { },
                onPreferencesUpdated = { updated ->
                    preferencesStore.save(updated)
                    if (!updated.upsAlertsEnabled) {
                        stop(applicationContext)
                    }
                },
                onSessionExpired = {
                    scheduleSessionRefreshRetry()
                },
                onUpsAlert = { alert ->
                    AlertDispatcher.dispatch(applicationContext, alert)
                }
            )
        }

        val forceReconnect = intent?.action == ACTION_WATCHDOG && !currentlyLive
        realtimeClient?.start(session, forceReconnect = forceReconnect)
        return START_STICKY
    }

    private fun scheduleSessionRefreshRetry() {
        if (refreshRetryJob?.isActive == true) return
        refreshRetryJob = serviceScope.launch {
            while (isActive) {
                val current = sessionStore.load() ?: run {
                    stop(applicationContext)
                    return@launch
                }
                if (!preferencesStore.load().upsAlertsEnabled) {
                    stop(applicationContext)
                    return@launch
                }
                when (val refreshed = apiClient.refreshSession(current.refreshToken, current.username)) {
                    is ApiResult.Success -> {
                        sessionStore.save(refreshed.data)
                        realtimeClient?.start(refreshed.data, forceReconnect = true)
                        return@launch
                    }
                    is ApiResult.Failure -> {
                        if (refreshed.statusCode == 401) {
                            sessionStore.clear()
                            stop(applicationContext)
                            return@launch
                        }
                        // Transient outage: keep retrying instead of leaving alerts dead.
                        delay(15_000L)
                    }
                }
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Re-arm watchdog quickly if the user swipes the app out of Recents.
        val session = sessionStore.load()
        val prefs = preferencesStore.load()
        if (session != null && prefs.upsAlertsEnabled) {
            scheduleWatchdog(applicationContext, 1_500L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isServiceRunning = false
        unregisterNetworkCallback()
        refreshRetryJob?.cancel()
        realtimeClient?.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun shutdownService() {
        isServiceRunning = false
        cancelWatchdog(this)
        refreshRetryJob?.cancel()
        realtimeClient?.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
        networkCallbackRegistered = false
    }

    private fun promoteToForeground(connected: Boolean) {
        val notification = AlertDispatcher.buildMonitorNotification(this, connected)
        lastNotificationConnected = connected
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                AlertDispatcher.MONITOR_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(AlertDispatcher.MONITOR_NOTIFICATION_ID, notification)
        }
    }

    private fun updateForegroundNotification(connected: Boolean) {
        if (lastNotificationConnected == connected) return
        lastNotificationConnected = connected
        try {
            val notification = AlertDispatcher.buildMonitorNotification(this, connected)
            NotificationManagerCompat.from(this)
                .notify(AlertDispatcher.MONITOR_NOTIFICATION_ID, notification)
        } catch (_: Exception) {
            // Safe if POST_NOTIFICATIONS was revoked mid-session.
        }
    }

    companion object {
        const val ACTION_STOP = "com.kovence.powercontrol.ACTION_STOP_MONITOR"
        const val ACTION_WATCHDOG = "com.kovence.powercontrol.ACTION_WATCHDOG"
        private const val WATCHDOG_INTERVAL_MS = 15L * 60L * 1000L

        @Volatile
        private var isServiceRunning = false

        fun sync(context: Context, shouldRun: Boolean) {
            if (shouldRun) {
                start(context)
            } else {
                stop(context)
            }
        }

        fun start(context: Context, action: String? = null) {
            val intent = Intent(context, PowerMonitorService::class.java).apply {
                if (action != null) this.action = action
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                // Guard against background FGS start rejections on restricted OEMs.
                scheduleWatchdog(context, 15_000L)
            }
        }

        fun stop(context: Context) {
            cancelWatchdog(context)
            if (!isServiceRunning) return
            try {
                // Use stopService() rather than startService(ACTION_STOP) to avoid
                // ForegroundServiceDidNotStartInTimeException races with startForegroundService().
                context.stopService(Intent(context, PowerMonitorService::class.java))
            } catch (_: Exception) {
                // Service already stopped.
            }
        }

        private fun scheduleWatchdog(context: Context, delayMs: Long) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, BootReceiver::class.java).apply {
                action = ACTION_WATCHDOG
            }
            val pi = PendingIntent.getBroadcast(
                context,
                9101,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }

        private fun cancelWatchdog(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, BootReceiver::class.java).apply {
                action = ACTION_WATCHDOG
            }
            val pi = PendingIntent.getBroadcast(
                context,
                9101,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            ) ?: return
            alarmManager.cancel(pi)
        }
    }
}
