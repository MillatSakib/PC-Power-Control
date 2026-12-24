package com.kovence.powercontrol.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import android.os.PowerManager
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

    const val EXTRA_ALERT_ID = "extra_alert_id"
    const val EXTRA_ALERT_EVENT = "extra_alert_event"
    const val EXTRA_ALERT_LABEL = "extra_alert_label"
    const val EXTRA_ALERT_DETAIL = "extra_alert_detail"
    const val EXTRA_ALERT_TS = "extra_alert_ts"
    const val EXTRA_ALERT_SIMULATED = "extra_alert_simulated"
    const val EXTRA_AUTO_ACTION = "extra_auto_action"

    const val AUTO_ACTION_ANSWER = "answer"
    const val AUTO_ACTION_DECLINE = "decline"

    private val seenIds = LinkedHashSet<String>()
    private val lock = Any()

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

        // Silent channel: IncomingAlertActivity drives the phone's default ringtone directly
        // so tapping Answer stops it immediately with zero double-ringing.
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

        ensureChannels(context)
        wakeDeviceBriefly(context)

        val callIntent = buildCallIntent(context, alert, autoAction = null)
        val fullScreenPi = PendingIntent.getActivity(
            context,
            notificationIdFor(alert.id, CALL_NOTIFICATION_BASE_ID),
            callIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val answerPi = PendingIntent.getActivity(
            context,
            notificationIdFor(alert.id, CALL_NOTIFICATION_BASE_ID) + 1,
            buildCallIntent(context, alert, autoAction = AUTO_ACTION_ANSWER),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val declinePi = PendingIntent.getActivity(
            context,
            notificationIdFor(alert.id, CALL_NOTIFICATION_BASE_ID) + 2,
            buildCallIntent(context, alert, autoAction = AUTO_ACTION_DECLINE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_INCOMING_CALL)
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

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(notificationIdFor(alert.id, CALL_NOTIFICATION_BASE_ID), notification)

        // Attempt direct launch when allowed (foreground / lock-screen wake); fullScreenIntent backs it up otherwise.
        try {
            context.startActivity(callIntent)
        } catch (_: Exception) {
            // Android background start restrictions: full-screen notification handles delivery cleanly.
        }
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
            // Safe fallback if system denies wake lock.
        }
    }
}
