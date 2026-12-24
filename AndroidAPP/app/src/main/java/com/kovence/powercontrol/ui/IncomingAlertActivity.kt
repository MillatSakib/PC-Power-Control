package com.kovence.powercontrol.ui

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.ElectricBolt
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kovence.powercontrol.data.UpsAlert
import com.kovence.powercontrol.service.AlertDispatcher
import com.kovence.powercontrol.ui.theme.AccentAmber
import com.kovence.powercontrol.ui.theme.AccentAmberTint
import com.kovence.powercontrol.ui.theme.AccentGreen
import com.kovence.powercontrol.ui.theme.AccentRed
import com.kovence.powercontrol.ui.theme.AccentRedTint
import com.kovence.powercontrol.ui.theme.CanvasBg
import com.kovence.powercontrol.ui.theme.MyApplicationTheme
import com.kovence.powercontrol.ui.theme.TextMuted
import com.kovence.powercontrol.ui.theme.TextPrimary
import com.kovence.powercontrol.ui.theme.TextSecondary

/**
 * Full-screen incoming call alert screen:
 * - Rings phone's default ringtone for up to 60s (respects Silent/Vibrate via USAGE_NOTIFICATION_RINGTONE).
 * - Answer: stops ringtone, plays the matching voice MP3 once, then auto-closes.
 * - Decline: stops ringtone and closes.
 * - Unanswered after 60s: stops ringtone, posts a missed-alert notification with exact event details, and closes.
 */
class IncomingAlertActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var ringtone: Ringtone? = null
    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var isResolved = false

    private var alertState by mutableStateOf<UpsAlert?>(null)
    private var isPlayingVoice by mutableStateOf(false)
    private var secondsLeft by mutableIntStateOf(RING_TIMEOUT_SEC)

    private val countdownRunnable = object : Runnable {
        override fun run() {
            if (isResolved || isPlayingVoice) return
            if (secondsLeft <= 1) {
                handleMissedTimeout()
                return
            }
            secondsLeft -= 1
            // On Android < 28, Ringtone.isLooping doesn't exist — restart if it stopped naturally.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P && ringtone?.isPlaying == false) {
                try {
                    ringtone?.play()
                } catch (_: Exception) {
                }
            }
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureLockScreenFlags()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(CanvasBg.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(CanvasBg.toArgb())
        )

        val alert = parseAlert(intent)
        if (alert == null) {
            finish()
            return
        }
        alertState = alert

        setContent {
            MyApplicationTheme {
                val active = alertState ?: return@MyApplicationTheme
                IncomingAlertScreen(
                    alert = active,
                    isPlayingVoice = isPlayingVoice,
                    secondsLeft = secondsLeft,
                    onAnswer = { answerCall() },
                    onDecline = { declineCall() }
                )
            }
        }

        when (intent.getStringExtra(AlertDispatcher.EXTRA_AUTO_ACTION)) {
            AlertDispatcher.AUTO_ACTION_ANSWER -> answerCall()
            AlertDispatcher.AUTO_ACTION_DECLINE -> declineCall()
            else -> startRinging()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val alert = parseAlert(intent) ?: return
        stopRingingAndVibration()
        stopVoicePlayback()
        mainHandler.removeCallbacks(countdownRunnable)
        isResolved = false
        isPlayingVoice = false
        secondsLeft = RING_TIMEOUT_SEC
        alertState = alert

        when (intent.getStringExtra(AlertDispatcher.EXTRA_AUTO_ACTION)) {
            AlertDispatcher.AUTO_ACTION_ANSWER -> answerCall()
            AlertDispatcher.AUTO_ACTION_DECLINE -> declineCall()
            else -> startRinging()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(countdownRunnable)
        stopRingingAndVibration()
        stopVoicePlayback()
        super.onDestroy()
    }

    private fun parseAlert(intent: Intent?): UpsAlert? {
        intent ?: return null
        val id = intent.getStringExtra(AlertDispatcher.EXTRA_ALERT_ID) ?: return null
        return UpsAlert(
            id = id,
            event = intent.getStringExtra(AlertDispatcher.EXTRA_ALERT_EVENT) ?: "POWER_OUTAGE",
            label = intent.getStringExtra(AlertDispatcher.EXTRA_ALERT_LABEL) ?: "Power Alert",
            detail = intent.getStringExtra(AlertDispatcher.EXTRA_ALERT_DETAIL) ?: "Check your PC and UPS.",
            simulated = intent.getBooleanExtra(AlertDispatcher.EXTRA_ALERT_SIMULATED, false),
            ts = intent.getLongExtra(AlertDispatcher.EXTRA_ALERT_TS, System.currentTimeMillis())
        )
    }

    private fun configureLockScreenFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun startRinging() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val ringerMode = audioManager.ringerMode

        if (ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            try {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ringtone = RingtoneManager.getRingtone(applicationContext, uri)?.apply {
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
                // Keep UI responsive even if default ringtone URI is unavailable.
            }
        }

        if (ringerMode != AudioManager.RINGER_MODE_SILENT) {
            startVibration()
        }

        secondsLeft = RING_TIMEOUT_SEC
        mainHandler.removeCallbacks(countdownRunnable)
        mainHandler.postDelayed(countdownRunnable, 1000L)
    }

    private fun startVibration() {
        try {
            vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            val pattern = longArrayOf(0L, 700L, 500L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(pattern, 0)
            }
        } catch (_: Exception) {
        }
    }

    private fun stopRingingAndVibration() {
        try {
            ringtone?.stop()
        } catch (_: Exception) {
        }
        ringtone = null
        try {
            vibrator?.cancel()
        } catch (_: Exception) {
        }
        vibrator = null
    }

    private fun stopVoicePlayback() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    private fun answerCall() {
        if (isResolved || isPlayingVoice) return
        val alert = alertState ?: return
        mainHandler.removeCallbacks(countdownRunnable)
        stopRingingAndVibration()
        AlertDispatcher.cancelCallNotification(applicationContext, alert.id)
        isPlayingVoice = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                if (km.isKeyguardLocked) {
                    km.requestDismissKeyguard(this, null)
                }
            } catch (_: Exception) {
            }
        }

        val voiceRes = AlertDispatcher.voiceResForEvent(alert.event)
        try {
            val mp = MediaPlayer.create(applicationContext, voiceRes)
            if (mp == null) {
                finishResolved()
                return
            }
            mediaPlayer = mp.apply {
                setOnCompletionListener { finishResolved() }
                setOnErrorListener { _, _, _ ->
                    finishResolved()
                    true
                }
                start()
            }
        } catch (_: Exception) {
            finishResolved()
        }
    }

    private fun declineCall() {
        if (isResolved) return
        val alert = alertState
        mainHandler.removeCallbacks(countdownRunnable)
        stopRingingAndVibration()
        stopVoicePlayback()
        if (alert != null) {
            AlertDispatcher.cancelCallNotification(applicationContext, alert.id)
        }
        finishResolved()
    }

    private fun handleMissedTimeout() {
        if (isResolved) return
        val alert = alertState
        mainHandler.removeCallbacks(countdownRunnable)
        stopRingingAndVibration()
        stopVoicePlayback()
        if (alert != null) {
            AlertDispatcher.cancelCallNotification(applicationContext, alert.id)
            AlertDispatcher.showMissedAlert(applicationContext, alert)
        }
        finishResolved()
    }

    private fun finishResolved() {
        isResolved = true
        finish()
    }

    companion object {
        private const val RING_TIMEOUT_SEC = 60
    }
}

@Composable
private fun IncomingAlertScreen(
    alert: UpsAlert,
    isPlayingVoice: Boolean,
    secondsLeft: Int,
    onAnswer: () -> Unit,
    onDecline: () -> Unit
) {
    val isBattery = alert.event == "BATTERY_LOW"
    val accent = if (isBattery) AccentAmber else AccentRed
    val accentTint = if (isBattery) AccentAmberTint else AccentRedTint
    val icon = when (alert.event) {
        "BATTERY_LOW" -> Icons.Rounded.BatteryAlert
        "PC_OFF" -> Icons.Rounded.PowerSettingsNew
        else -> Icons.Rounded.ElectricBolt
    }

    val pulse = rememberInfiniteTransition(label = "call_pulse")
    val ringScale by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 1.18f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "ring_scale"
    )
    val ringAlpha by pulse.animateFloat(
        initialValue = 0.55f,
        targetValue = 0.12f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "ring_alpha"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CanvasBg)
            .padding(horizontal = 28.dp, vertical = 56.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (isPlayingVoice) "PLAYING VOICE ALERT" else "INCOMING POWER ALERT",
                style = MaterialTheme.typography.labelLarge,
                color = accent
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = if (alert.simulated) {
                    "Test Call • ${AlertDispatcher.formatAlertTime(alert.ts)}"
                } else {
                    AlertDispatcher.formatAlertTime(alert.ts)
                },
                style = MaterialTheme.typography.labelSmall,
                color = TextMuted
            )
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier.size(176.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(156.dp)
                        .graphicsLayer {
                            scaleX = ringScale
                            scaleY = ringScale
                            alpha = ringAlpha
                        }
                        .clip(CircleShape)
                        .background(accentTint)
                )
                Surface(
                    modifier = Modifier.size(116.dp),
                    shape = CircleShape,
                    color = accentTint,
                    border = BorderStroke(2.dp, accent.copy(alpha = 0.7f))
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isPlayingVoice) Icons.AutoMirrored.Rounded.VolumeUp else icon,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(54.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            Text(
                text = alert.label,
                style = MaterialTheme.typography.headlineSmall,
                color = TextPrimary,
                textAlign = TextAlign.Center,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = alert.detail,
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = if (isPlayingVoice) {
                    "Voice message will close automatically when finished"
                } else {
                    "Missed alert notification after ${secondsLeft}s"
                },
                style = MaterialTheme.typography.labelSmall,
                color = TextMuted,
                textAlign = TextAlign.Center
            )
        }

        if (isPlayingVoice) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CallCircleButton(
                    icon = Icons.Rounded.CallEnd,
                    label = "End",
                    containerColor = AccentRed,
                    onClick = onDecline
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                CallCircleButton(
                    icon = Icons.Rounded.CallEnd,
                    label = "Decline",
                    containerColor = AccentRed,
                    onClick = onDecline
                )
                CallCircleButton(
                    icon = Icons.Rounded.Call,
                    label = "Answer",
                    containerColor = AccentGreen,
                    onClick = onAnswer
                )
            }
        }
    }
}

@Composable
private fun CallCircleButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    containerColor: Color,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(containerColor)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = Color.White,
                modifier = Modifier.size(32.dp)
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = TextPrimary,
            fontWeight = FontWeight.SemiBold
        )
    }
}
