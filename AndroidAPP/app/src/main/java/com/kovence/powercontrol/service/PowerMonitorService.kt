package com.kovence.powercontrol.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Persistent self-hosted foreground service that maintains an encrypted WebSocket
 * for incoming UPS & power-loss call alerts even when the UI is closed or after reboot.
 */
class PowerMonitorService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var apiClient: ApiClient
    private lateinit var sessionStore: SessionStore
    private lateinit var preferencesStore: PreferencesStore
    private var realtimeClient: RealtimeClient? = null
    private var lastNotificationConnected: Boolean? = null

    override fun onCreate() {
        super.onCreate()
        apiClient = ApiClient()
        sessionStore = SessionStore(applicationContext)
        preferencesStore = PreferencesStore(applicationContext)
        AlertDispatcher.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            cancelWatchdog(this)
            realtimeClient?.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val session = sessionStore.load()
        val prefs = preferencesStore.load()
        if (session == null || !prefs.upsAlertsEnabled || !apiClient.isConfigured) {
            cancelWatchdog(this)
            realtimeClient?.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        promoteToForeground(connected = false)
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
                    serviceScope.launch {
                        val current = sessionStore.load() ?: run {
                            stop(applicationContext)
                            return@launch
                        }
                        when (val refreshed = apiClient.refreshSession(current.refreshToken, current.username)) {
                            is ApiResult.Success -> {
                                sessionStore.save(refreshed.data)
                                realtimeClient?.start(refreshed.data, forceReconnect = true)
                            }
                            is ApiResult.Failure -> {
                                if (refreshed.statusCode == 401) {
                                    sessionStore.clear()
                                    stop(applicationContext)
                                }
                            }
                        }
                    }
                },
                onUpsAlert = { alert ->
                    AlertDispatcher.dispatch(applicationContext, alert)
                }
            )
        }

        realtimeClient?.start(session)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Re-arm watchdog quickly if the user swipes the app out of Recents.
        val session = sessionStore.load()
        val prefs = preferencesStore.load()
        if (session != null && prefs.upsAlertsEnabled) {
            scheduleWatchdog(applicationContext, 3_000L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        realtimeClient?.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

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

        fun sync(context: Context, shouldRun: Boolean) {
            if (shouldRun) start(context) else stop(context)
        }

        fun start(context: Context) {
            val intent = Intent(context, PowerMonitorService::class.java)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                // Guard against rare background FGS start rejections on locked/restricted OEMs.
                scheduleWatchdog(context, 15_000L)
            }
        }

        fun stop(context: Context) {
            cancelWatchdog(context)
            val intent = Intent(context, PowerMonitorService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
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
