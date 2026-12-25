package com.kovence.powercontrol.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.kovence.powercontrol.MainActivity
import com.kovence.powercontrol.R
import com.kovence.powercontrol.data.UpsAlert
import com.kovence.powercontrol.ui.IncomingAlertActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AlertDispatcher {
    const val CHANNEL_MONITOR = "power_monitor_channel"
    const val CHANNEL_INCOMING_CALL = "ups_call_alert_channel"
    const val CHANNEL_MISSED_ALERT = "ups_missed_alert_channel"

    const val MONITOR_NOTIFICATION_ID = 1001
    private const val CALL_NOTIFICATION_BASE_ID = 2000
    private const val MISSED_NOTIFICATION_BASE_ID = 3000
    const val RING_TIMEOUT_SEC = 60

    const val ACTION_DECLINE_ALERT = "com.kovence.powercontrol.ACTION_DECLINE_ALERT"

    const val EXTRA_ALERT_ID = "extra_alert_id"
    const val EXTRA_ALERT_EVENT = "extra_alert_event"
    const val EXTRA_ALERT_LABEL = "extra_alert_label"
    const val EXTRA_ALERT_DETAIL = "extra_alert_detail"
    const val EXTRA_ALERT_TS = "extra_alert_ts"
    const val EXTRA_ALERT_SIMULATED = "extra_alert_simulated"
    const val EXTRA_AUTO_ACTION = "extra_auto_action"

    const val AUTO_ACTION_ANSWER = "answer"
    const val AUTO_ACTION_DECLINE = "decline"

    interface RingCallback {
        fun onTick(alertId: String, secondsLeft: Int)
        fun onMissed(alertId: String)
        fun onDismissed(alertId: String)
    }

    private val seenIds = LinkedHashSet<String>()
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var activeAlert: UpsAlert? = null
    @Volatile
    private var activeRingtone: Ringtone? = null
    @Volatile
    private var activeVibrator: Vibrator? = null
    @Volatile
    private var secondsLeft: Int = RING_TIMEOUT_SEC
    @Volatile
    private var ringCallback: RingCallback? = null

    private val ringTickRunnable = object : Runnable {
        override fun run() {
            val alert = activeAlert ?: return
            if (secondsLeft <= 1) {
                val ctx = appContext
                stopRingingInternal()
                if (ctx != null) {
                    cancelCallNotification(ctx, alert.id)
                    showMissedAlert(ctx, alert)
                }
                ringCallback?.onMissed(alert.id)
                return
            }
            secondsLeft -= 1
            // On Android < 28, Ringtone.isLooping isn't supported — restart manually if needed.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P && activeRingtone?.isPlaying == false) {
                try {
                    activeRingtone?.play()
                } catch (_: Exception) {
                }
            }
            ringCallback?.onTick(alert.id, secondsLeft)
            mainHandler.postDelayed(this, 1000L)
        }
    }

    fun setRingCallback(callback: RingCallback?) {
        ringCallback = callback
        val current = activeAlert
        if (callback != null && current != null) {
            callback.onTick(current.id, secondsLeft)
        }
    }

    fun isRingingFor(alertId: String): Boolean = activeAlert?.id == alertId

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val monitor = NotificationChannel(
            CHANNEL_MONITOR,
            "Power Monitor Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps live connection open for UPS & power outage call alerts."
            setShowBadge(false)
            setSound(null, null)
        }

        // Silent channel: AlertDispatcher drives the phone's default ringtone & vibration directly
        // so calls ring reliably EVEN when the app is swiped away, unlocked, or full-screen intent is denied,
        // and tapping Answer/Decline stops ringing instantly with zero double-ringing.
        val call = NotificationChannel(
            CHANNEL_INCOMING_CALL,
            "Critical Power Call Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Full-screen call alerts for power outage, low UPS battery, and unexpected PC shutdown."
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableVibration(false)
            setSound(
                null,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .build()
            )
        }

        val missed = NotificationChannel(
            CHANNEL_MISSED_ALERT,
            "Missed Power Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Shows missed UPS & power alerts with exact event details and time."
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableVibration(true)
        }

        manager.createNotificationChannels(listOf(monitor, call, missed))
    }

    fun buildMonitorNotification(context: Context, connected: Boolean): Notification {
        ensureChannels(context)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_MONITOR)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("PC Power Alerts Active")
            .setContentText(
                if (connected) "Connected — listening for UPS & power events"
                else "Connecting to server..."
            )
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pi)
            .build()
    }

    /**
     * Dispatches an incoming call alert once across both foreground & background WebSockets.
     * Owns ringtone, vibration, and 60s missed-alert timeout so alerts still ring even when
     * Android blocks background Activity launch after the app is swiped away.
     */
    fun dispatch(context: Context, alert: UpsAlert) {
        val isNew = synchronized(lock) {
            if (!seenIds.add(alert.id)) {
                false
            } else {
                while (seenIds.size > 64) {
                    val oldest = seenIds.iterator().next()
                    seenIds.remove(oldest)
                }
                true
            }
        }
        if (!isNew) return

        val ctx = context.applicationContext
        ensureChannels(ctx)
        wakeDeviceBriefly(ctx)
        startRinging(ctx, alert)

        val callIntent = buildCallIntent(ctx, alert, autoAction = null)
        val baseId = notificationIdFor(alert.id, CALL_NOTIFICATION_BASE_ID)
        val fullScreenPi = PendingIntent.getActivity(
            ctx,
            baseId,
            callIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val answerPi = PendingIntent.getActivity(
            ctx,
            baseId + 1,
            buildCallIntent(ctx, alert, autoAction = AUTO_ACTION_ANSWER),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val declineIntent = Intent(ctx, AlertActionReceiver::class.java).apply {
            action = ACTION_DECLINE_ALERT
            putExtra(EXTRA_ALERT_ID, alert.id)
        }
        val declinePi = PendingIntent.getBroadcast(
            ctx,
            baseId + 2,
            declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(ctx, CHANNEL_INCOMING_CALL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(alert.label)
            .setContentText(alert.detail)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setSilent(true)
            .setTimeoutAfter(65_000L)
            .setFullScreenIntent(fullScreenPi, true)
            .setContentIntent(fullScreenPi)
            .addAction(0, "Decline", declinePi)
            .addAction(0, "Answer", answerPi)
            .build()

        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(baseId, notification)

        // Attempt direct launch when allowed (foreground / lock-screen wake); fullScreenIntent + heads-up back it up otherwise.
        try {
            ctx.startActivity(callIntent)
        } catch (_: Exception) {
            // Android background start restrictions: ringtone + full-screen/heads-up notification handle delivery.
        }
    }

    fun ensureRinging(context: Context, alert: UpsAlert) {
        if (activeAlert?.id == alert.id) return
        startRinging(context.applicationContext, alert)
    }

    fun stopRinging(alertId: String? = null) {
        mainHandler.post {
            if (alertId != null && activeAlert != null && activeAlert?.id != alertId) return@post
            stopRingingInternal()
        }
    }

    fun dismissAlert(context: Context, alertId: String?) {
        val ctx = context.applicationContext
        mainHandler.post {
            val idToCancel = alertId ?: activeAlert?.id
            if (alertId == null || activeAlert?.id == alertId) {
                stopRingingInternal()
            }
            if (idToCancel != null) {
                cancelCallNotification(ctx, idToCancel)
                ringCallback?.onDismissed(idToCancel)
            }
        }
    }

    private fun startRinging(context: Context, alert: UpsAlert) {
        appContext = context.applicationContext
        mainHandler.post {
            stopRingingInternal()
            activeAlert = alert
            secondsLeft = RING_TIMEOUT_SEC

            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val ringerMode = audioManager.ringerMode

            if (ringerMode == AudioManager.RINGER_MODE_NORMAL) {
                try {
                    val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                    activeRingtone = RingtoneManager.getRingtone(context, uri)?.apply {
                        audioAttributes = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            isLooping = true
                        }
                        play()
                    }
                } catch (_: Exception) {
                }
            }

            if (ringerMode != AudioManager.RINGER_MODE_SILENT) {
                try {
                    activeVibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                        vm.defaultVibrator
                    } else {
                        @Suppress("DEPRECATION")
                        context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                    }
                    val pattern = longArrayOf(0L, 700L, 500L)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        activeVibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
                    } else {
                        @Suppress("DEPRECATION")
                        activeVibrator?.vibrate(pattern, 0)
                    }
                } catch (_: Exception) {
                }
            }

            ringCallback?.onTick(alert.id, secondsLeft)
            mainHandler.removeCallbacks(ringTickRunnable)
            mainHandler.postDelayed(ringTickRunnable, 1000L)
        }
    }

    private fun stopRingingInternal() {
        mainHandler.removeCallbacks(ringTickRunnable)
        activeAlert = null
        try {
            activeRingtone?.stop()
        } catch (_: Exception) {
        }
        activeRingtone = null
        try {
            activeVibrator?.cancel()
        } catch (_: Exception) {
        }
        activeVibrator = null
    }

    fun cancelCallNotification(context: Context, alertId: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(notificationIdFor(alertId, CALL_NOTIFICATION_BASE_ID))
    }

    fun showMissedAlert(context: Context, alert: UpsAlert) {
        ensureChannels(context)
        val timeText = formatAlertTime(alert.ts)
        val title = "Missed Alert: ${alert.label}"
        val body = "${alert.detail} ($timeText)"

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            notificationIdFor(alert.id, MISSED_NOTIFICATION_BASE_ID),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_MISSED_ALERT)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(notificationIdFor(alert.id, MISSED_NOTIFICATION_BASE_ID), notification)
    }

    fun buildCallIntent(context: Context, alert: UpsAlert, autoAction: String?): Intent {
        return Intent(context, IncomingAlertActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_ALERT_ID, alert.id)
            putExtra(EXTRA_ALERT_EVENT, alert.event)
            putExtra(EXTRA_ALERT_LABEL, alert.label)
            putExtra(EXTRA_ALERT_DETAIL, alert.detail)
            putExtra(EXTRA_ALERT_TS, alert.ts)
            putExtra(EXTRA_ALERT_SIMULATED, alert.simulated)
            if (autoAction != null) {
                putExtra(EXTRA_AUTO_ACTION, autoAction)
            }
        }
    }

    fun formatAlertTime(epochMs: Long): String {
        val formatter = SimpleDateFormat("h:mm:ss a", Locale.US)
        return formatter.format(Date(epochMs))
    }

    fun voiceResForEvent(event: String): Int {
        return when (event.uppercase()) {
            "BATTERY_LOW" -> R.raw.charge_finish_voice
            "PC_OFF" -> R.raw.pc_off_voice
            else -> R.raw.electricity_disconnect
        }
    }

    private fun notificationIdFor(alertId: String, base: Int): Int {
        return base + ((alertId.hashCode() and 0x7fffffff) % 900)
    }

    private fun wakeDeviceBriefly(context: Context) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "PC-Power-Control:UpsAlertWake"
            )
            wl.acquire(10_000L)
        } catch (_: Exception) {
        }
    }
}
