package com.kovence.powercontrol.ui

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import androidx.compose.material.icons.rounded.PhoneInTalk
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
import com.kovence.powercontrol.ui.theme.AccentBlue
import com.kovence.powercontrol.ui.theme.AccentGreen
import com.kovence.powercontrol.ui.theme.AccentRed
import com.kovence.powercontrol.ui.theme.AccentRedTint
import com.kovence.powercontrol.ui.theme.BorderStrong
import com.kovence.powercontrol.ui.theme.CanvasBg
import com.kovence.powercontrol.ui.theme.MyApplicationTheme
import com.kovence.powercontrol.ui.theme.SurfaceElevated
import com.kovence.powercontrol.ui.theme.TextMuted
import com.kovence.powercontrol.ui.theme.TextPrimary
import com.kovence.powercontrol.ui.theme.TextSecondary

private enum class CallStage {
    RINGING,
    CONNECTING,
    SPEAKING,
    ENDING,
    ENDED
}

/**
 * Full-screen incoming call alert screen:
 * - Attaches to AlertDispatcher's ringtone & vibration (so background alerts already ring immediately).
 * - Answer: stops ringtone, routes audio to MODE_IN_COMMUNICATION + earpiece (front speaker) by default,
 *   waits 2s before speaking, allows live Speaker toggle, waits 2s after voice finishes, then plays a
 *   standard phone call-disconnect tone before closing.
 * - Decline / End: cancels pending playback, plays the call-disconnect tone, restores audio, and closes.
 */
class IncomingAlertActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var toneGenerator: ToneGenerator? = null
    private var isResolved = false
    private var isEndingWithTone = false

    private var audioSessionActive = false
    private var prevAudioMode = AudioManager.MODE_NORMAL
    private var prevSpeakerphoneOn = false
    private var audioFocusRequest: AudioFocusRequest? = null

    private var alertState by mutableStateOf<UpsAlert?>(null)
    private var callStage by mutableStateOf(CallStage.RINGING)
    private var isSpeakerOn by mutableStateOf(false)
    private var secondsLeft by mutableIntStateOf(AlertDispatcher.RING_TIMEOUT_SEC)

    private val startVoiceRunnable = Runnable {
        beginVoicePlayback()
    }

    private val autoEndRunnable = Runnable {
        endCallWithDisconnectTone()
    }

    private val finishAfterToneRunnable = Runnable {
        finishResolved()
    }

    private val ringCallback = object : AlertDispatcher.RingCallback {
        override fun onTick(alertId: String, secondsLeft: Int) {
            if (alertState?.id == alertId && callStage == CallStage.RINGING) {
                this@IncomingAlertActivity.secondsLeft = secondsLeft
            }
        }

        override fun onMissed(alertId: String) {
            if (alertState?.id == alertId && !isResolved) {
                finishResolved()
            }
        }

        override fun onDismissed(alertId: String) {
            if (alertState?.id == alertId && !isResolved && !isEndingWithTone) {
                finishResolved()
            }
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
        AlertDispatcher.setRingCallback(ringCallback)

        setContent {
            MyApplicationTheme {
                val active = alertState ?: return@MyApplicationTheme
                IncomingAlertScreen(
                    alert = active,
                    callStage = callStage,
                    isSpeakerOn = isSpeakerOn,
                    secondsLeft = secondsLeft,
                    onAnswer = { answerCall() },
                    onDecline = { endCallWithDisconnectTone() },
                    onToggleSpeaker = { toggleSpeaker() }
                )
            }
        }

        when (intent.getStringExtra(AlertDispatcher.EXTRA_AUTO_ACTION)) {
            AlertDispatcher.AUTO_ACTION_ANSWER -> answerCall()
            AlertDispatcher.AUTO_ACTION_DECLINE -> endCallWithDisconnectTone()
            else -> AlertDispatcher.ensureRinging(applicationContext, alert)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val alert = parseAlert(intent) ?: return
        cancelScheduledCallbacks()
        stopMediaPlayerOnly()
        releaseToneGenerator()
        restoreCallAudioRouting()
        isResolved = false
        isEndingWithTone = false
        callStage = CallStage.RINGING
        isSpeakerOn = false
        secondsLeft = AlertDispatcher.RING_TIMEOUT_SEC
        alertState = alert
        AlertDispatcher.setRingCallback(ringCallback)

        when (intent.getStringExtra(AlertDispatcher.EXTRA_AUTO_ACTION)) {
            AlertDispatcher.AUTO_ACTION_ANSWER -> answerCall()
            AlertDispatcher.AUTO_ACTION_DECLINE -> endCallWithDisconnectTone()
            else -> AlertDispatcher.ensureRinging(applicationContext, alert)
        }
    }

    override fun onDestroy() {
        AlertDispatcher.setRingCallback(null)
        cancelScheduledCallbacks()
        stopMediaPlayerOnly()
        releaseToneGenerator()
        restoreCallAudioRouting()
        super.onDestroy()
    }

    private fun cancelScheduledCallbacks() {
        mainHandler.removeCallbacks(startVoiceRunnable)
        mainHandler.removeCallbacks(autoEndRunnable)
        mainHandler.removeCallbacks(finishAfterToneRunnable)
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

    private fun prepareCallAudioRouting(speakerOn: Boolean) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (!audioSessionActive) {
            prevAudioMode = audioManager.mode
            @Suppress("DEPRECATION")
            prevSpeakerphoneOn = audioManager.isSpeakerphoneOn
            requestVoiceAudioFocus(audioManager)
            audioSessionActive = true
        }
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        applySpeakerRoute(audioManager, speakerOn)
    }

    private fun applySpeakerRoute(audioManager: AudioManager, speakerOn: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val targetType = if (speakerOn) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } else {
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
                val device = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == targetType
                }
                if (device != null) {
                    audioManager.setCommunicationDevice(device)
                } else if (!speakerOn) {
                    audioManager.clearCommunicationDevice()
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = speakerOn
            }
        } catch (_: Exception) {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = speakerOn
        }
    }

    private fun requestVoiceAudioFocus(audioManager: AudioManager) {
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(attrs)
                    .setWillPauseWhenDucked(false)
                    .build()
                audioFocusRequest = req
                audioManager.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    null,
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun restoreCallAudioRouting() {
        if (!audioSessionActive) return
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = prevSpeakerphoneOn
            }
        } catch (_: Exception) {
        }
        try {
            audioManager.mode = prevAudioMode
        } catch (_: Exception) {
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (_: Exception) {
        }
        volumeControlStream = AudioManager.USE_DEFAULT_STREAM_TYPE
        audioSessionActive = false
    }

    private fun toggleSpeaker() {
        if (callStage != CallStage.CONNECTING && callStage != CallStage.SPEAKING && callStage != CallStage.ENDING) {
            return
        }
        val next = !isSpeakerOn
        isSpeakerOn = next
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        applySpeakerRoute(audioManager, next)
    }

    private fun stopMediaPlayerOnly() {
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

    private fun releaseToneGenerator() {
        try {
            toneGenerator?.stopTone()
        } catch (_: Exception) {
        }
        try {
            toneGenerator?.release()
        } catch (_: Exception) {
        }
        toneGenerator = null
    }

    private fun answerCall() {
        if (isResolved || isEndingWithTone || callStage != CallStage.RINGING) return
        val alert = alertState ?: return
        AlertDispatcher.stopRinging(alert.id)
        AlertDispatcher.cancelCallNotification(applicationContext, alert.id)
        callStage = CallStage.CONNECTING
        isSpeakerOn = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                if (km.isKeyguardLocked) {
                    km.requestDismissKeyguard(this, null)
                }
            } catch (_: Exception) {
            }
        }

        // Route voice call to earpiece (front speaker) by default immediately, then speak after 2s.
        prepareCallAudioRouting(speakerOn = false)
        mainHandler.removeCallbacks(startVoiceRunnable)
        mainHandler.postDelayed(startVoiceRunnable, ANSWER_SPEAK_DELAY_MS)
    }

    private fun beginVoicePlayback() {
        if (isResolved || isEndingWithTone || callStage != CallStage.CONNECTING) return
        val alert = alertState ?: return
        callStage = CallStage.SPEAKING

        val voiceRes = AlertDispatcher.voiceResForEvent(alert.event)
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            resources.openRawResourceFd(voiceRes).use { afd ->
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            mp.setOnCompletionListener {
                if (isResolved || isEndingWithTone) return@setOnCompletionListener
                stopMediaPlayerOnly()
                callStage = CallStage.ENDING
                mainHandler.removeCallbacks(autoEndRunnable)
                mainHandler.postDelayed(autoEndRunnable, POST_SPEAK_END_DELAY_MS)
            }
            mp.setOnErrorListener { _, _, _ ->
                endCallWithDisconnectTone()
                true
            }
            mp.prepare()
            mediaPlayer = mp
            mp.start()
        } catch (_: Exception) {
            endCallWithDisconnectTone()
        }
    }

    private fun endCallWithDisconnectTone() {
        if (isResolved || isEndingWithTone) return
        isEndingWithTone = true
        callStage = CallStage.ENDED
        cancelScheduledCallbacks()
        stopMediaPlayerOnly()

        val alert = alertState
        if (alert != null) {
            AlertDispatcher.dismissAlert(applicationContext, alert.id)
        } else {
            AlertDispatcher.stopRinging()
        }

        // Standard telecom call-ended beep over STREAM_VOICE_CALL (respects current earpiece/speaker route).
        val playedTone = try {
            val tg = ToneGenerator(AudioManager.STREAM_VOICE_CALL, DISCONNECT_TONE_VOLUME)
            toneGenerator = tg
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, DISCONNECT_TONE_MS)
        } catch (_: Exception) {
            false
        }

        if (playedTone) {
            mainHandler.postDelayed(finishAfterToneRunnable, DISCONNECT_FINISH_DELAY_MS)
        } else {
            finishResolved()
        }
    }

    private fun finishResolved() {
        if (isResolved) return
        isResolved = true
        cancelScheduledCallbacks()
        stopMediaPlayerOnly()
        releaseToneGenerator()
        restoreCallAudioRouting()
        finish()
    }

    companion object {
        private const val ANSWER_SPEAK_DELAY_MS = 2_000L
        private const val POST_SPEAK_END_DELAY_MS = 2_000L
        private const val DISCONNECT_TONE_MS = 320
        private const val DISCONNECT_FINISH_DELAY_MS = 480L
        private const val DISCONNECT_TONE_VOLUME = 65
    }
}

@Composable
private fun IncomingAlertScreen(
    alert: UpsAlert,
    callStage: CallStage,
    isSpeakerOn: Boolean,
    secondsLeft: Int,
    onAnswer: () -> Unit,
    onDecline: () -> Unit,
    onToggleSpeaker: () -> Unit
) {
    val isInCall = callStage == CallStage.CONNECTING || callStage == CallStage.SPEAKING || callStage == CallStage.ENDING
    val isEnded = callStage == CallStage.ENDED
    val isBattery = alert.event == "BATTERY_LOW"
    val accent = when {
        isEnded -> TextMuted
        isBattery -> AccentAmber
        else -> AccentRed
    }
    val accentTint = when {
        isEnded -> SurfaceElevated
        isBattery -> AccentAmberTint
        else -> AccentRedTint
    }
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
                text = when (callStage) {
                    CallStage.RINGING -> "INCOMING POWER ALERT"
                    CallStage.CONNECTING -> "CONNECTED"
                    CallStage.SPEAKING -> "PLAYING VOICE ALERT"
                    CallStage.ENDING -> "CALL ENDING"
                    CallStage.ENDED -> "CALL ENDED"
                },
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
                if (!isEnded) {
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
                }
                Surface(
                    modifier = Modifier.size(116.dp),
                    shape = CircleShape,
                    color = accentTint,
                    border = BorderStroke(2.dp, accent.copy(alpha = 0.7f))
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = when {
                                isEnded -> Icons.Rounded.CallEnd
                                isInCall && isSpeakerOn -> Icons.AutoMirrored.Rounded.VolumeUp
                                isInCall -> Icons.Rounded.PhoneInTalk
                                else -> icon
                            },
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
                text = when (callStage) {
                    CallStage.RINGING -> "Missed alert notification after ${secondsLeft}s"
                    CallStage.CONNECTING -> "Starting voice message in 2s..."
                    CallStage.SPEAKING -> if (isSpeakerOn) {
                        "Playing on loudspeaker"
                    } else {
                        "Playing on earpiece • tap Speaker for loudspeaker"
                    }
                    CallStage.ENDING -> "Ending call in 2s..."
                    CallStage.ENDED -> "Disconnected"
                },
                style = MaterialTheme.typography.labelSmall,
                color = TextMuted,
                textAlign = TextAlign.Center
            )
        }

        if (isInCall) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                CallCircleButton(
                    icon = Icons.AutoMirrored.Rounded.VolumeUp,
                    label = if (isSpeakerOn) "Speaker On" else "Speaker",
                    containerColor = if (isSpeakerOn) AccentBlue else SurfaceElevated,
                    borderColor = if (isSpeakerOn) AccentBlue else BorderStrong,
                    onClick = onToggleSpeaker
                )
                CallCircleButton(
                    icon = Icons.Rounded.CallEnd,
                    label = "End",
                    containerColor = AccentRed,
                    onClick = onDecline
                )
            }
        } else if (callStage == CallStage.RINGING) {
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
        } else {
            Spacer(modifier = Modifier.height(106.dp))
        }
    }
}

@Composable
private fun CallCircleButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    containerColor: Color,
    borderColor: Color? = null,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            modifier = Modifier
                .size(72.dp)
                .clip(CircleShape)
                .clickable(onClick = onClick),
            shape = CircleShape,
            color = containerColor,
            border = borderColor?.let { BorderStroke(1.dp, it) }
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = Color.White,
                    modifier = Modifier.size(32.dp)
                )
            }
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
