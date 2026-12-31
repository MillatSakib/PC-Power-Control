package com.kovence.powercontrol.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kovence.powercontrol.R
import com.kovence.powercontrol.data.CommandRecord
import com.kovence.powercontrol.data.ConnectionStatus
import com.kovence.powercontrol.data.PcPowerState
import com.kovence.powercontrol.ui.MainUiState
import com.kovence.powercontrol.ui.theme.AccentAmber
import com.kovence.powercontrol.ui.theme.AccentAmberTint
import com.kovence.powercontrol.ui.theme.AccentBlue
import com.kovence.powercontrol.ui.theme.AccentBlueBright
import com.kovence.powercontrol.ui.theme.AccentBlueTint
import com.kovence.powercontrol.ui.theme.AccentGreen
import com.kovence.powercontrol.ui.theme.AccentGreenTint
import com.kovence.powercontrol.ui.theme.AccentRed
import com.kovence.powercontrol.ui.theme.AccentRedTint
import com.kovence.powercontrol.ui.theme.BorderStrong
import com.kovence.powercontrol.ui.theme.BorderSubtle
import com.kovence.powercontrol.ui.theme.CanvasBg
import com.kovence.powercontrol.ui.theme.CanvasRecessed
import com.kovence.powercontrol.ui.theme.SurfaceCard
import com.kovence.powercontrol.ui.theme.SurfaceElevated
import com.kovence.powercontrol.ui.theme.TextMuted
import com.kovence.powercontrol.ui.theme.TextPrimary
import com.kovence.powercontrol.ui.theme.TextSecondary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class ControlMode { POWER, RESTART, FORCE_SHUTDOWN }
private const val RESTART_HOLD_MS = 5000

@Composable
fun DashboardScreen(
    uiState: MainUiState,
    onPowerPress: () -> Unit,
    onRestartPress: () -> Unit,
    onForceShutdown: () -> Unit,
    onSelectDuration: (Int) -> Unit,
    onSelectRestartDuration: (Int) -> Unit,
    onSelectForceShutdownDuration: (Int) -> Unit,
    onToggleSafetyConfirm: (Boolean) -> Unit,
    onToggleUpsAlerts: (Boolean) -> Unit,
    onToggleAlertPowerOutage: (Boolean) -> Unit,
    onToggleAlertBatteryLow: (Boolean) -> Unit,
    onToggleAlertPcOff: (Boolean) -> Unit,
    onToggleAutoShutdownLowBattery: (Boolean) -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenFullScreenIntentSettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRefresh: () -> Unit,
    onOpenConfig: () -> Unit,
    onLogout: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val state = uiState.deviceState
    var showConfirmDialog by remember { mutableStateOf(false) }
    var showRestartOnConfirmDialog by remember { mutableStateOf(false) }
    var showRestartOffWarningDialog by remember { mutableStateOf(false) }
    var showRestartOffHoldDialog by remember { mutableStateOf(false) }
    var controlMode by remember { mutableStateOf(ControlMode.POWER) }
    var isHoldingAction by remember { mutableStateOf(false) }
    val holdProgress = remember { Animatable(0f) }
    val offRestartHoldProgress = remember { Animatable(0f) }
    var isHoldingOffRestart by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val isPcRunning = state.online && state.pcState == PcPowerState.ON
    val isForceShutdownMode = controlMode == ControlMode.FORCE_SHUTDOWN
    val isRestartMode = controlMode == ControlMode.RESTART
    var permissionRefreshTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissionRefreshTick += 1
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val isBatteryUnrestricted = remember(context, uiState.upsAlertsEnabled, permissionRefreshTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } else {
            true
        }
    }
    val canUseFullScreenIntent = remember(context, uiState.upsAlertsEnabled, permissionRefreshTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.canUseFullScreenIntent()
        } else {
            true
        }
    }
    val canDrawOverlays = remember(context, uiState.upsAlertsEnabled, permissionRefreshTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    if (showConfirmDialog) {
        val dialogAccent = if (isPcRunning) AccentAmber else AccentBlueBright
        val dialogTint = if (isPcRunning) AccentAmberTint else AccentBlueTint
        val dialogBorder = if (isPcRunning) AccentAmber.copy(alpha = 0.45f) else AccentBlue.copy(alpha = 0.45f)

        AlertDialog(
            onDismissRequest = { showConfirmDialog = false },
            containerColor = SurfaceCard,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            shape = RoundedCornerShape(20.dp),
            icon = {
                Surface(
                    shape = CircleShape,
                    color = dialogTint,
                    border = BorderStroke(1.dp, dialogBorder),
                    modifier = Modifier.size(44.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.PowerSettingsNew,
                            contentDescription = null,
                            tint = dialogAccent,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            },
            title = {
                Text(if (isPcRunning) "PC is Currently ON" else "Trigger Power Switch?")
            },
            text = {
                Text(
                    if (isPcRunning) {
                        "Your PC is running. Sending a ${uiState.selectedDurationMs} ms power pulse may shut it down or put it to sleep."
                    } else {
                        "The relay will pulse for ${uiState.selectedDurationMs} ms and automatically release."
                    }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmDialog = false
                        onPowerPress()
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isPcRunning) AccentAmber else AccentBlue,
                        contentColor = if (isPcRunning) CanvasBg else TextPrimary
                    )
                ) {
                    Text(
                        text = if (isPcRunning) "Pulse Anyway" else "Pulse Once",
                        fontWeight = FontWeight.SemiBold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDialog = false }) {
                    Text("Cancel", color = TextSecondary)
                }
            }
        )
    }

    if (showRestartOnConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showRestartOnConfirmDialog = false },
            containerColor = SurfaceCard,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            shape = RoundedCornerShape(20.dp),
            icon = {
                Surface(
                    shape = CircleShape,
                    color = AccentAmberTint,
                    border = BorderStroke(1.dp, AccentAmber.copy(alpha = 0.45f)),
                    modifier = Modifier.size(44.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.RestartAlt,
                            contentDescription = null,
                            tint = AccentAmber,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            },
            title = { Text("Confirm PC Restart") },
            text = {
                Text("Your PC is currently ON. Confirm to pulse the restart switch for ${uiState.selectedRestartMs} ms.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showRestartOnConfirmDialog = false
                        onRestartPress()
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AccentAmber,
                        contentColor = CanvasBg
                    )
                ) {
                    Text("Restart Now", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestartOnConfirmDialog = false }) {
                    Text("Cancel", color = TextSecondary)
                }
            }
        )
    }

    if (showRestartOffWarningDialog) {
        AlertDialog(
            onDismissRequest = { showRestartOffWarningDialog = false },
            containerColor = SurfaceCard,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            shape = RoundedCornerShape(20.dp),
            icon = {
                Surface(
                    shape = CircleShape,
                    color = AccentAmberTint,
                    border = BorderStroke(1.dp, AccentAmber.copy(alpha = 0.45f)),
                    modifier = Modifier.size(44.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.RestartAlt,
                            contentDescription = null,
                            tint = AccentAmber,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            },
            title = { Text("PC Appears to Be OFF") },
            text = {
                Text("Your PC does not appear to be running. If you still want to send a ${uiState.selectedRestartMs} ms restart pulse, continue to unlock the 5-second hold button.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showRestartOffWarningDialog = false
                        showRestartOffHoldDialog = true
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AccentAmber,
                        contentColor = CanvasBg
                    )
                ) {
                    Text("Continue", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestartOffWarningDialog = false }) {
                    Text("Cancel", color = TextSecondary)
                }
            }
        )
    }

    if (showRestartOffHoldDialog) {
        LaunchedEffect(isHoldingOffRestart, uiState.canTriggerPower) {
            if (!isHoldingOffRestart || !uiState.canTriggerPower) {
                offRestartHoldProgress.animateTo(0f, animationSpec = tween(durationMillis = 150))
                return@LaunchedEffect
            }
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            offRestartHoldProgress.snapTo(0f)
            offRestartHoldProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = RESTART_HOLD_MS, easing = LinearEasing)
            )
            if (isHoldingOffRestart && uiState.canTriggerPower) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                isHoldingOffRestart = false
                showRestartOffHoldDialog = false
                onRestartPress()
            }
        }
        AlertDialog(
            onDismissRequest = {
                isHoldingOffRestart = false
                showRestartOffHoldDialog = false
            },
            containerColor = SurfaceCard,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            shape = RoundedCornerShape(20.dp),
            title = { Text("Hold 5s to Restart") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Press and hold the button below for 5 seconds to trigger the ${uiState.selectedRestartMs} ms restart pulse.",
                        textAlign = TextAlign.Center
                    )
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.size(136.dp)
                    ) {
                        ForceShutdownRing(
                            holdProgress = offRestartHoldProgress,
                            isForceShutdownMode = true,
                            isEnabled = uiState.canTriggerPower,
                            ringColor = AccentAmber,
                            ringSize = 130.dp
                        )
                        Surface(
                            modifier = Modifier
                                .size(110.dp)
                                .clip(CircleShape)
                                .pointerInput(uiState.canTriggerPower) {
                                    if (!uiState.canTriggerPower) return@pointerInput
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        down.consume()
                                        isHoldingOffRestart = true
                                        try {
                                            while (true) {
                                                val event = awaitPointerEvent()
                                                val change = event.changes.firstOrNull { it.id == down.id }
                                                if (change == null || !change.pressed) break
                                                change.consume()
                                            }
                                        } finally {
                                            isHoldingOffRestart = false
                                        }
                                    }
                                },
                            shape = CircleShape,
                            color = AccentAmberTint,
                            border = BorderStroke(2.dp, AccentAmber)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.RestartAlt,
                                    contentDescription = "Hold 5 seconds to restart",
                                    tint = AccentAmber,
                                    modifier = Modifier.size(44.dp)
                                )
                            }
                        }
                    }
                    PowerCaption(
                        holdProgress = offRestartHoldProgress,
                        selectedForceShutdownMs = RESTART_HOLD_MS,
                        isHoldingForceShutdown = isHoldingOffRestart,
                        isForceShutdownMode = true,
                        isEnabled = uiState.canTriggerPower,
                        accentColor = AccentAmber,
                        baseCaption = "Press & hold 5s — release early to cancel"
                    )
                }
            },
            confirmButton = { },
            dismissButton = {
                TextButton(
                    onClick = {
                        isHoldingOffRestart = false
                        showRestartOffHoldDialog = false
                    }
                ) {
                    Text("Cancel", color = TextSecondary)
                }
            }
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(CanvasBg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Branded Header Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Surface(
                    modifier = Modifier.size(42.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = SurfaceCard,
                    border = BorderStroke(1.dp, BorderStrong)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.brand_logo),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "PC Power Control",
                        style = MaterialTheme.typography.titleLarge,
                        color = TextPrimary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    val (connLabel, connColor) = when (uiState.connectionStatus) {
                        ConnectionStatus.LIVE -> "LIVE" to AccentGreen
                        ConnectionStatus.CONNECTING -> "SYNCING" to AccentAmber
                        ConnectionStatus.RECONNECTING -> "RETRYING" to AccentAmber
                        ConnectionStatus.OFFLINE -> "OFFLINE" to AccentRed
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PulsingDot(
                            color = connColor,
                            size = 6.dp,
                            pulse = uiState.connectionStatus == ConnectionStatus.LIVE
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = connLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = connColor
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "• ${state.deviceId}",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMuted
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HeaderIconButton(
                    icon = Icons.Rounded.Tune,
                    contentDescription = "Config Controller",
                    onClick = onOpenConfig
                )
                HeaderIconButton(
                    icon = Icons.Rounded.Refresh,
                    contentDescription = "Refresh status",
                    isLoading = uiState.isRefreshing,
                    onClick = onRefresh
                )
                HeaderIconButton(
                    icon = Icons.AutoMirrored.Rounded.Logout,
                    contentDescription = "Sign out",
                    onClick = onLogout
                )
            }
        }

        // Hero PC Status Card with subtle semantic top edge
        val isAwaitingInitialData = !uiState.hasLoadedState
        val isInitialServerError = isAwaitingInitialData &&
            uiState.bannerIsError &&
            !uiState.bannerMessage.isNullOrBlank()
        val statusAccent = when {
            isInitialServerError -> AccentAmber
            isAwaitingInitialData -> AccentBlueBright
            !state.online -> AccentRed
            state.pcState == PcPowerState.ON -> AccentGreen
            state.pcState == PcPowerState.OFF -> AccentBlueBright
            else -> AccentAmber
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, BorderSubtle)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .background(
                            Brush.horizontalGradient(
                                colors = listOf(
                                    statusAccent.copy(alpha = 0.0f),
                                    statusAccent.copy(alpha = 0.7f),
                                    statusAccent.copy(alpha = 0.0f)
                                )
                            )
                        )
                )
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        StatusPill(
                            label = when {
                                isInitialServerError -> "Server Unreachable"
                                isAwaitingInitialData -> "Syncing..."
                                state.online -> "Controller Online"
                                else -> "Controller Offline"
                            },
                            color = when {
                                isInitialServerError -> AccentAmber
                                isAwaitingInitialData -> AccentBlueBright
                                state.online -> AccentGreen
                                else -> AccentRed
                            },
                            background = when {
                                isInitialServerError -> AccentAmberTint
                                isAwaitingInitialData -> AccentBlueTint
                                state.online -> AccentGreenTint
                                else -> AccentRedTint
                            },
                            pulse = (isAwaitingInitialData && !isInitialServerError) || state.online
                        )
                    }

                    Spacer(modifier = Modifier.height(18.dp))

                    Text(
                        text = "PC POWER STATE",
                        style = MaterialTheme.typography.labelLarge,
                        color = TextMuted
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    val (pcText, pcColor) = when {
                        isInitialServerError -> "Waiting..." to AccentAmber
                        isAwaitingInitialData -> "Loading..." to TextSecondary
                        !state.online -> "Offline" to TextMuted
                        state.pcState == PcPowerState.ON -> "PC is ON" to AccentGreen
                        state.pcState == PcPowerState.OFF -> "PC is OFF" to TextPrimary
                        else -> "Reading..." to AccentAmber
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = pcText,
                                style = MaterialTheme.typography.displaySmall,
                                color = pcColor
                            )
                        }
                        if (!isAwaitingInitialData) {
                            state.lastSeenAt?.let {
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = if (state.online) "UPDATED" else "LAST SEEN",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = TextMuted
                                    )
                                    Text(
                                        text = formatClockTime(it),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TextSecondary
                                    )
                                }
                            }
                        }
                    }

                    if (isAwaitingInitialData) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = if (isInitialServerError) {
                                "Could not load device status yet — retrying..."
                            } else {
                                "Fetching latest device status from server..."
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isInitialServerError) AccentAmber.copy(alpha = 0.9f) else TextSecondary
                        )
                    } else if (!state.online) {
                        Spacer(modifier = Modifier.height(6.dp))
                        val reasonText = when (state.offlineReason) {
                            "heartbeat_timeout" -> "No heartbeat received from Controller"
                            "lwt" -> "Connection lost unexpectedly"
                            "disconnected" -> "Controller disconnected"
                            "never_connected" -> "Waiting for Controller to connect"
                            else -> "Controller is currently unreachable"
                        }
                        Text(
                            text = reasonText,
                            style = MaterialTheme.typography.labelMedium,
                            color = AccentRed.copy(alpha = 0.9f)
                        )
                    } else if (state.autoShutdownSec > 0) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Low UPS battery — safe auto-shutdown in ${state.autoShutdownSec}s",
                            style = MaterialTheme.typography.labelMedium,
                            color = AccentAmber,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        // Precision Hardware Push Switch Card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, BorderSubtle)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                val isBusy = uiState.isSendingPower || state.commandInProgress || state.relayActive
                val isEnabled = uiState.canTriggerPower
                val interactionSource = remember { MutableInteractionSource() }
                val isPressed by interactionSource.collectIsPressedAsState()
                val scale by animateFloatAsState(
                    targetValue = if ((isPressed || isHoldingAction) && isEnabled) 0.94f else 1f,
                    animationSpec = tween(durationMillis = 120),
                    label = "powerButtonScale"
                )
                val activeHoldDurationMs = when (controlMode) {
                    ControlMode.FORCE_SHUTDOWN -> uiState.selectedForceShutdownMs.coerceIn(4000, 8000)
                    ControlMode.RESTART -> RESTART_HOLD_MS
                    ControlMode.POWER -> 0
                }
                val isHoldOnMainButton = isForceShutdownMode || (isRestartMode && isPcRunning)

                LaunchedEffect(isHoldingAction, isEnabled, controlMode, isPcRunning, activeHoldDurationMs) {
                    if (!isHoldingAction || !isEnabled || !isHoldOnMainButton) {
                        holdProgress.animateTo(0f, animationSpec = tween(durationMillis = 160))
                        return@LaunchedEffect
                    }
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    holdProgress.snapTo(0f)
                    holdProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = activeHoldDurationMs, easing = LinearEasing)
                    )
                    if (isHoldingAction && isEnabled && isHoldOnMainButton) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        isHoldingAction = false
                        if (isForceShutdownMode) {
                            onForceShutdown()
                        } else if (isRestartMode && isPcRunning) {
                            showRestartOnConfirmDialog = true
                        }
                    }
                }

                // Mode switcher (Power | Restart | Force SD)
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = CanvasRecessed,
                    border = BorderStroke(1.dp, BorderSubtle),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val modes = listOf(
                            ControlMode.POWER to "Power",
                            ControlMode.RESTART to "Restart",
                            ControlMode.FORCE_SHUTDOWN to "Force SD"
                        )
                        modes.forEach { (mode, label) ->
                            val selected = controlMode == mode
                            val isForceTab = mode == ControlMode.FORCE_SHUTDOWN
                            val isRestartTab = mode == ControlMode.RESTART
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = !isBusy) {
                                        controlMode = mode
                                        isHoldingAction = false
                                    },
                                shape = RoundedCornerShape(8.dp),
                                color = when {
                                    selected && isForceTab -> AccentRedTint
                                    selected && isRestartTab -> AccentAmberTint
                                    selected -> SurfaceElevated
                                    else -> Color.Transparent
                                },
                                border = when {
                                    selected && isForceTab -> BorderStroke(1.dp, AccentRed.copy(alpha = 0.55f))
                                    selected && isRestartTab -> BorderStroke(1.dp, AccentAmber.copy(alpha = 0.55f))
                                    selected -> BorderStroke(1.dp, BorderStrong)
                                    else -> null
                                }
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = when {
                                            selected && isForceTab -> AccentRed
                                            selected && isRestartTab -> AccentAmber
                                            selected -> TextPrimary
                                            else -> TextMuted
                                        },
                                        maxLines = 1,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                val modeAccent = when (controlMode) {
                    ControlMode.FORCE_SHUTDOWN -> AccentRed
                    ControlMode.RESTART -> AccentAmber
                    ControlMode.POWER -> AccentBlueBright
                }
                val buttonGlowColor by animateColorAsState(
                    targetValue = when {
                        state.relayActive -> AccentAmber.copy(alpha = 0.28f)
                        isForceShutdownMode && isHoldingAction -> AccentRed.copy(alpha = 0.34f)
                        isForceShutdownMode && isEnabled -> AccentRed.copy(alpha = 0.18f)
                        isRestartMode && isHoldingAction -> AccentAmber.copy(alpha = 0.34f)
                        isRestartMode && isEnabled -> AccentAmber.copy(alpha = 0.18f)
                        isEnabled -> AccentBlue.copy(alpha = 0.20f)
                        else -> Color.Transparent
                    },
                    label = "powerGlow"
                )
                val buttonBg by animateColorAsState(
                    targetValue = when {
                        state.relayActive -> AccentAmberTint
                        isForceShutdownMode && isEnabled -> AccentRedTint
                        isRestartMode && isEnabled -> AccentAmberTint
                        isEnabled -> AccentBlueTint
                        else -> SurfaceElevated
                    },
                    label = "powerBg"
                )
                val buttonBorder by animateColorAsState(
                    targetValue = when {
                        state.relayActive -> AccentAmber
                        isForceShutdownMode && isEnabled -> AccentRed.copy(alpha = 0.85f)
                        isRestartMode && isEnabled -> AccentAmber.copy(alpha = 0.85f)
                        isEnabled -> AccentBlueBright.copy(alpha = 0.85f)
                        else -> BorderSubtle
                    },
                    label = "powerBorder"
                )
                val iconTint by animateColorAsState(
                    targetValue = when {
                        state.relayActive -> AccentAmber
                        isForceShutdownMode && isEnabled -> AccentRed
                        isRestartMode && isEnabled -> AccentAmber
                        isEnabled -> AccentBlueBright
                        else -> TextMuted
                    },
                    label = "powerIcon"
                )

                val holdPointerModifier = if (isHoldOnMainButton && isEnabled) {
                    Modifier.pointerInput(isEnabled, controlMode, isPcRunning) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            isHoldingAction = true
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                    if (change == null || !change.pressed) break
                                    val dx = change.position.x - size.width / 2f
                                    val dy = change.position.y - size.height / 2f
                                    val maxRadius = (size.width / 2f) * 1.25f
                                    if (dx * dx + dy * dy > maxRadius * maxRadius) break
                                    change.consume()
                                }
                            } finally {
                                isHoldingAction = false
                            }
                        }
                    }
                } else {
                    Modifier
                }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(188.dp)
                ) {
                    // Ambient halo
                    Box(
                        modifier = Modifier
                            .size(188.dp)
                            .background(
                                Brush.radialGradient(
                                    colors = listOf(buttonGlowColor, Color.Transparent)
                                )
                            )
                    )
                    // Outer recessed hardware bezel + circular hold progress bar
                    Surface(
                        modifier = Modifier.size(162.dp),
                        shape = CircleShape,
                        color = CanvasRecessed,
                        border = BorderStroke(1.dp, BorderSubtle)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            ForceShutdownRing(
                                holdProgress = holdProgress,
                                isForceShutdownMode = isHoldOnMainButton,
                                isEnabled = isEnabled,
                                ringColor = if (isRestartMode) AccentAmber else AccentRed
                            )

                            val buttonModifier = Modifier
                                .size(134.dp)
                                .scale(scale)
                                .clip(CircleShape)
                                .then(
                                    if (isHoldOnMainButton) {
                                        holdPointerModifier
                                    } else {
                                        Modifier.clickable(
                                            interactionSource = interactionSource,
                                            indication = null,
                                            enabled = isEnabled,
                                            role = Role.Button,
                                            onClick = {
                                                if (isRestartMode) {
                                                    // PC is OFF -> warning first, then unlock 5s hold button.
                                                    showRestartOffWarningDialog = true
                                                } else if (uiState.safetyConfirmEnabled || isPcRunning) {
                                                    // Always confirm when PC is ON, regardless of the toggle setting.
                                                    showConfirmDialog = true
                                                } else {
                                                    onPowerPress()
                                                }
                                            }
                                        )
                                    }
                                )

                            Surface(
                                modifier = buttonModifier,
                                shape = CircleShape,
                                color = buttonBg,
                                border = BorderStroke(2.dp, buttonBorder)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    if ((isAwaitingInitialData && !isInitialServerError) ||
                                        uiState.isSendingPower || state.commandInProgress
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(46.dp),
                                            strokeWidth = 3.dp,
                                            color = if (state.relayActive) AccentAmber else modeAccent
                                        )
                                    } else {
                                        Icon(
                                            imageVector = if (isRestartMode) Icons.Rounded.RestartAlt else Icons.Rounded.PowerSettingsNew,
                                            contentDescription = when {
                                                !isEnabled -> "Control button disabled"
                                                isForceShutdownMode -> "Hold to force shutdown"
                                                isRestartMode && isPcRunning -> "Hold 5 seconds to restart PC"
                                                isRestartMode -> "Restart PC (PC appears OFF)"
                                                else -> "Press PC power button"
                                            },
                                            tint = iconTint,
                                            modifier = Modifier.size(54.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                val forceSec = uiState.selectedForceShutdownMs / 1000
                PowerCaption(
                    holdProgress = holdProgress,
                    selectedForceShutdownMs = activeHoldDurationMs,
                    isHoldingForceShutdown = isHoldingAction,
                    isForceShutdownMode = isHoldOnMainButton,
                    isEnabled = isEnabled,
                    accentColor = if (isRestartMode) AccentAmber else AccentRed,
                    baseCaption = when {
                        isInitialServerError -> "Waiting for server connection..."
                        isAwaitingInitialData -> "Syncing device status..."
                        uiState.connectionStatus != ConnectionStatus.LIVE -> "Disabled — server stream disconnected"
                        !state.online -> "Disabled — Controller is offline"
                        state.bootId.isNullOrBlank() -> "Disabled — awaiting device handshake"
                        state.relayActive -> when (state.lastCommand?.action) {
                            "FORCE_SHUTDOWN" -> "Force shutdown active — holding switch"
                            "RESTART" -> "Restart active — pulsing reset switch"
                            else -> "Relay energized — holding switch"
                        }
                        uiState.isSendingPower || state.commandInProgress -> "Sending command..."
                        uiState.cooldownRemainingMs > 0L ->
                            "Cooldown ready in ${((uiState.cooldownRemainingMs + 999L) / 1000L)}s"
                        isForceShutdownMode -> "Press and hold ${forceSec}s to force shutdown"
                        isRestartMode && isPcRunning -> "Hold 5s, then confirm to restart (${uiState.selectedRestartMs} ms)"
                        isRestartMode -> "Tap to warn & unlock 5s restart hold (${uiState.selectedRestartMs} ms)"
                        else -> "Tap once to pulse relay (${uiState.selectedDurationMs} ms)"
                    }
                )

                Spacer(modifier = Modifier.height(18.dp))

                // Unified segmented duration selector (500/600/700 ms OR 4s/6s/8s)
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = CanvasRecessed,
                    border = BorderStroke(1.dp, BorderSubtle)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (isForceShutdownMode) {
                            listOf(4000, 6000, 8000).forEach { ms ->
                                val selected = uiState.selectedForceShutdownMs == ms
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = !isBusy && !isHoldingAction) {
                                            onSelectForceShutdownDuration(ms)
                                        },
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (selected) AccentRedTint else Color.Transparent,
                                    border = if (selected) BorderStroke(1.dp, AccentRed.copy(alpha = 0.55f)) else null
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier.padding(vertical = 9.dp)
                                    ) {
                                        Text(
                                            text = "${ms / 1000}s",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (selected) AccentRed else TextMuted,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                        )
                                    }
                                }
                            }
                        } else if (isRestartMode) {
                            listOf(500, 600, 700).forEach { ms ->
                                val selected = uiState.selectedRestartMs == ms
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = !isBusy && !isHoldingAction) {
                                            onSelectRestartDuration(ms)
                                        },
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (selected) AccentAmberTint else Color.Transparent,
                                    border = if (selected) BorderStroke(1.dp, AccentAmber.copy(alpha = 0.55f)) else null
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier.padding(vertical = 9.dp)
                                    ) {
                                        Text(
                                            text = "$ms ms",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (selected) AccentAmber else TextMuted,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                        )
                                    }
                                }
                            }
                        } else {
                            listOf(500, 600, 700).forEach { ms ->
                                val selected = uiState.selectedDurationMs == ms
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = !isBusy) { onSelectDuration(ms) },
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (selected) SurfaceElevated else Color.Transparent,
                                    border = if (selected) BorderStroke(1.dp, BorderStrong) else null
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier.padding(vertical = 9.dp)
                                    ) {
                                        Text(
                                            text = "$ms ms",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (selected) TextPrimary else TextMuted,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider(color = BorderSubtle)
                Spacer(modifier = Modifier.height(12.dp))

                if (isForceShutdownMode) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = AccentRed,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "Hold-to-confirm guard active",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = "Release before ${forceSec}s completes to cancel",
                                style = MaterialTheme.typography.labelMedium,
                                color = TextMuted
                            )
                        }
                    }
                } else if (isRestartMode) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = AccentAmber,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = if (isPcRunning) "5s hold + confirmation guard" else "OFF warning + 5s hold guard",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = if (isPcRunning) {
                                    "Hold 5s, then confirm dialog to pulse reset switch"
                                } else {
                                    "Confirm warning first, then hold 5s to restart"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = TextMuted
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text(
                                text = "Confirm before press",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = "Always asks when PC is ON; guards OFF taps",
                                style = MaterialTheme.typography.labelMedium,
                                color = TextMuted
                            )
                        }
                        Switch(
                            checked = uiState.safetyConfirmEnabled,
                            onCheckedChange = onToggleSafetyConfirm,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = TextPrimary,
                                checkedTrackColor = AccentBlue,
                                uncheckedThumbColor = TextSecondary,
                                uncheckedTrackColor = SurfaceElevated,
                                uncheckedBorderColor = BorderStrong
                            )
                        )
                    }
                }
            }
        }

        // UPS & Power Call Alerts Card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, if (uiState.upsAlertsEnabled) AccentAmber.copy(alpha = 0.35f) else BorderSubtle)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        IconWell(
                            icon = Icons.Rounded.NotificationsActive,
                            tint = if (uiState.upsAlertsEnabled) AccentAmber else TextMuted
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "UPS & Power Call Alerts",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = if (uiState.upsAlertsEnabled) {
                                    "Always-on background monitor enabled"
                                } else {
                                    "Calls on outage, low battery, or PC OFF"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = TextMuted
                            )
                        }
                    }
                    Switch(
                        checked = uiState.upsAlertsEnabled,
                        onCheckedChange = onToggleUpsAlerts,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = CanvasBg,
                            checkedTrackColor = AccentAmber,
                            uncheckedThumbColor = TextSecondary,
                            uncheckedTrackColor = SurfaceElevated,
                            uncheckedBorderColor = BorderStrong
                        )
                    )
                }
                AnimatedVisibility(
                    visible = uiState.upsAlertsEnabled,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = CanvasRecessed,
                        border = BorderStroke(1.dp, BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            AlertSubToggleRow(
                                title = "Electricity Outage",
                                subtitle = "Call on 10s power-loss pulse",
                                checked = uiState.alertPowerOutageEnabled,
                                onCheckedChange = onToggleAlertPowerOutage
                            )
                            HorizontalDivider(color = BorderSubtle)
                            AlertSubToggleRow(
                                title = "Low UPS Battery",
                                subtitle = "Call on 2s low-charge pulse",
                                checked = uiState.alertBatteryLowEnabled,
                                onCheckedChange = onToggleAlertBatteryLow
                            )
                            HorizontalDivider(color = BorderSubtle)
                            AlertSubToggleRow(
                                title = "Unexpected PC OFF",
                                subtitle = "Call when PC turns OFF outside manual control",
                                checked = uiState.alertPcOffEnabled,
                                onCheckedChange = onToggleAlertPcOff
                            )
                            HorizontalDivider(color = BorderSubtle)
                            AlertSubToggleRow(
                                title = "Auto-Shutdown on Low Battery",
                                subtitle = if (state.online) {
                                    "Graceful pulse after 2 min if PC is ON"
                                } else {
                                    "Syncs to Controller when online"
                                },
                                checked = uiState.autoShutdownOnLowBattery,
                                onCheckedChange = onToggleAutoShutdownLowBattery
                            )
                        }
                    }
                }
                if (uiState.upsAlertsEnabled && !isBatteryUnrestricted) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Set Battery to Unrestricted for 24/7 reliability",
                            style = MaterialTheme.typography.labelSmall,
                            color = AccentAmber,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onOpenBatterySettings) {
                            Text("Allow", color = AccentAmber, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (uiState.upsAlertsEnabled && !canUseFullScreenIntent) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Allow full-screen call alerts when app is closed",
                            style = MaterialTheme.typography.labelSmall,
                            color = AccentAmber,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onOpenFullScreenIntentSettings) {
                            Text("Allow", color = AccentAmber, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (uiState.upsAlertsEnabled && !canDrawOverlays) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Display call screen over other apps",
                            style = MaterialTheme.typography.labelSmall,
                            color = AccentAmber,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onOpenOverlaySettings) {
                            Text("Allow", color = AccentAmber, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        // LDR Power LED Sensor Card with Threshold Marker Track
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, BorderSubtle)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconWell(icon = Icons.Rounded.Sensors, tint = AccentBlueBright)
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "Power LED Sensor",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = "LDR • Saved in Controller EEPROM",
                                style = MaterialTheme.typography.labelMedium,
                                color = TextMuted
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = SurfaceElevated,
                        border = BorderStroke(1.dp, BorderSubtle)
                    ) {
                        Text(
                            text = if (state.online && state.ldrRaw != null) "${state.ldrRaw} / 1023" else "-- / 1023",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (state.online && state.ldrRaw != null) TextPrimary else TextMuted,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                val activeLdr = if (state.online) state.ldrRaw else null
                val fraction = ((activeLdr ?: 0).toFloat() / 1023f).coerceIn(0f, 1f)
                val offMark = (state.ldrOffThreshold.toFloat() / 1023f).coerceIn(0f, 1f)
                val onMark = (state.ldrOnThreshold.toFloat() / 1023f).coerceIn(0f, 1f)
                val fillColor = when {
                    !state.online -> TextMuted
                    state.pcState == PcPowerState.ON -> AccentGreen
                    state.pcState == PcPowerState.OFF -> AccentBlueBright
                    else -> TextMuted
                }

                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(14.dp)
                ) {
                    val trackHeight = 8.dp.toPx()
                    val trackY = (size.height - trackHeight) / 2f
                    val radius = CornerRadius(trackHeight / 2f, trackHeight / 2f)

                    // Base track
                    drawRoundRect(
                        color = SurfaceElevated,
                        topLeft = Offset(0f, trackY),
                        size = Size(size.width, trackHeight),
                        cornerRadius = radius
                    )
                    // Hysteresis deadzone shading
                    drawRect(
                        color = BorderStrong.copy(alpha = 0.35f),
                        topLeft = Offset(size.width * offMark, trackY),
                        size = Size((size.width * (onMark - offMark)).coerceAtLeast(0f), trackHeight)
                    )
                    // Live LDR reading fill (hidden when NodeMCU is offline)
                    val fillW = if (activeLdr != null && activeLdr > 0) {
                        (size.width * fraction).coerceAtLeast(6.dp.toPx())
                    } else {
                        0f
                    }
                    if (fillW > 0f) {
                        drawRoundRect(
                            color = fillColor,
                            topLeft = Offset(0f, trackY),
                            size = Size(fillW, trackHeight),
                            cornerRadius = radius
                        )
                    }
                    // OFF & ON threshold ticks
                    val tickW = 2.dp.toPx()
                    drawRect(
                        color = AccentBlueBright.copy(alpha = 0.7f),
                        topLeft = Offset(size.width * offMark - tickW / 2f, 0f),
                        size = Size(tickW, size.height)
                    )
                    drawRect(
                        color = AccentGreen.copy(alpha = 0.85f),
                        topLeft = Offset(size.width * onMark - tickW / 2f, 0f),
                        size = Size(tickW, size.height)
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "OFF <= ${state.ldrOffThreshold}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                    Text(
                        text = "ON >= ${state.ldrOnThreshold}",
                        style = MaterialTheme.typography.labelSmall,
                        color = AccentGreen
                    )
                }
            }
        }

        // Diagnostics 2x2 Grid
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            WifiSignalTile(
                rssi = if (state.online) state.rssi else null,
                modifier = Modifier.weight(1f)
            )
            MetricTile(
                icon = Icons.Rounded.Schedule,
                label = "Uptime",
                value = if (state.online) state.uptimeSec?.let { formatUptime(it) } ?: "--" else "--",
                valueColor = if (state.online && state.uptimeSec != null) TextPrimary else TextMuted,
                modifier = Modifier.weight(1f)
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Max),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            MetricTile(
                icon = Icons.Rounded.Lock,
                label = "NTP Clock",
                value = when {
                    !state.online -> "--"
                    state.ntpSynced -> "Synced"
                    else -> "Syncing"
                },
                valueColor = when {
                    !state.online -> TextMuted
                    state.ntpSynced -> AccentGreen
                    else -> AccentAmber
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
            FreeHeapTile(
                freeHeapBytes = if (state.online) state.freeHeap else null,
                totalHeapBytes = state.totalHeap,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
        }

        // Recent Commands History
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, BorderSubtle)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconWell(icon = Icons.Rounded.History, tint = TextSecondary)
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "Recent Commands",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPrimary
                        )
                    }
                    if (uiState.commands.isNotEmpty()) {
                        Text(
                            text = "${uiState.commands.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMuted
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                if (uiState.commands.isEmpty()) {
                    Text(
                        text = if (isAwaitingInitialData) {
                            "Loading recent commands..."
                        } else {
                            "No power pulse commands recorded yet."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextMuted
                    )
                } else {
                    uiState.commands.take(6).forEachIndexed { idx, cmd ->
                        if (idx > 0) {
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 10.dp),
                                color = BorderSubtle
                            )
                        }
                        CommandRow(cmd)
                    }
                }
            }
        }
    }
}

@Composable
private fun HeaderIconButton(
    icon: ImageVector,
    contentDescription: String,
    isLoading: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .size(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = !isLoading, onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = SurfaceCard,
        border = BorderStroke(1.dp, BorderSubtle)
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = TextSecondary
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun IconWell(
    icon: ImageVector,
    tint: Color
) {
    Surface(
        modifier = Modifier.size(30.dp),
        shape = RoundedCornerShape(8.dp),
        color = SurfaceElevated,
        border = BorderStroke(1.dp, BorderSubtle)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun PulsingDot(
    color: Color,
    size: Dp,
    pulse: Boolean
) {
    val alpha = if (pulse) {
        val transition = rememberInfiniteTransition(label = "dotPulse")
        val animated by transition.animateFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "dotAlpha"
        )
        animated
    } else {
        1f
    }
    Box(
        modifier = Modifier
            .size(size)
            .graphicsLayer { this.alpha = alpha }
            .clip(CircleShape)
            .background(color)
    )
}

@Composable
private fun ForceShutdownRing(
    holdProgress: Animatable<Float, AnimationVector1D>,
    isForceShutdownMode: Boolean,
    isEnabled: Boolean,
    ringColor: Color = AccentRed,
    ringSize: Dp = 154.dp
) {
    // Reading holdProgress.value exclusively inside Canvas draw phase avoids parent recompositions.
    Canvas(modifier = Modifier.size(ringSize)) {
        val progress = holdProgress.value
        if (!isForceShutdownMode && progress <= 0f) return@Canvas
        val strokePx = 6.dp.toPx()
        val inset = strokePx / 2f
        val arcSize = Size(size.width - strokePx, size.height - strokePx)
        drawArc(
            color = ringColor.copy(alpha = if (isEnabled) 0.16f else 0.08f),
            startAngle = -90f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = strokePx, cap = StrokeCap.Round)
        )
        if (progress > 0f) {
            drawArc(
                color = ringColor,
                startAngle = -90f,
                sweepAngle = 360f * progress,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )
        }
    }
}

@Composable
private fun PowerCaption(
    holdProgress: Animatable<Float, AnimationVector1D>,
    selectedForceShutdownMs: Int,
    isHoldingForceShutdown: Boolean,
    isForceShutdownMode: Boolean,
    isEnabled: Boolean,
    baseCaption: String,
    accentColor: Color = AccentRed
) {
    // Quantize countdown to 0.1s increments so text recomposes at most 10 Hz during hold.
    val remainingTenths by remember(holdProgress, selectedForceShutdownMs, isHoldingForceShutdown) {
        derivedStateOf {
            if (!isHoldingForceShutdown) -1
            else (((1f - holdProgress.value) * selectedForceShutdownMs) / 100f).toInt().coerceAtLeast(0)
        }
    }
    val text = if (isForceShutdownMode && isHoldingForceShutdown && remainingTenths >= 0) {
        String.format(Locale.US, "Hold %.1fs more — release to cancel", remainingTenths / 10f)
    } else {
        baseCaption
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = when {
            isForceShutdownMode && isHoldingForceShutdown -> accentColor
            isEnabled -> TextPrimary
            else -> TextSecondary
        }
    )
}

@Composable
private fun AlertSubToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = if (checked) TextPrimary else TextSecondary,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = TextMuted
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = TextPrimary,
                checkedTrackColor = AccentBlue,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = SurfaceElevated,
                uncheckedBorderColor = BorderStrong
            )
        )
    }
}

@Composable
private fun StatusPill(
    label: String,
    color: Color,
    background: Color,
    icon: ImageVector? = null,
    pulse: Boolean = false
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = background,
        border = BorderStroke(1.dp, color.copy(alpha = 0.30f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = color,
                    modifier = Modifier.size(12.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = color
            )
        }
    }
}

@Composable
private fun WifiSignalTile(
    rssi: Int?,
    modifier: Modifier = Modifier
) {
    val bars = rssiToSignalBars(rssi)
    val activeColor = when {
        bars >= 4 -> AccentGreen
        bars >= 2 -> AccentAmber
        bars == 1 -> AccentRed
        else -> BorderStrong
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = SurfaceCard,
        border = BorderStroke(1.dp, BorderSubtle)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconWell(icon = Icons.Rounded.Wifi, tint = if (bars > 0) activeColor else TextMuted)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "WI-FI",
                    style = MaterialTheme.typography.labelLarge,
                    color = TextMuted
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = rssi?.let { "$it dBm" } ?: "--",
                    style = MaterialTheme.typography.titleMedium,
                    color = if (rssi != null) TextPrimary else TextMuted,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    SignalTowerIndicator(
                        bars = bars,
                        activeColor = activeColor,
                        inactiveColor = BorderStrong.copy(alpha = 0.55f)
                    )
                    if (rssi != null) {
                        Text(
                            text = signalQualityLabel(bars),
                            style = MaterialTheme.typography.labelSmall,
                            color = activeColor,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SignalTowerIndicator(
    bars: Int,
    activeColor: Color,
    inactiveColor: Color,
    modifier: Modifier = Modifier
) {
    val barHeights = listOf(4.dp, 7.dp, 10.dp, 13.dp, 16.dp)
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        barHeights.forEachIndexed { index, height ->
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(height)
                    .clip(RoundedCornerShape(1.dp))
                    .background(if (index < bars) activeColor else inactiveColor)
            )
        }
    }
}

internal fun rssiToSignalBars(rssi: Int?): Int = when {
    rssi == null -> 0
    rssi >= -55 -> 5
    rssi >= -65 -> 4
    rssi >= -72 -> 3
    rssi >= -80 -> 2
    else -> 1
}

internal fun signalQualityLabel(bars: Int): String = when (bars) {
    5 -> "Best"
    4 -> "Good"
    3 -> "Fair"
    2 -> "Low"
    1 -> "Poor"
    else -> ""
}

@Composable
private fun FreeHeapTile(
    freeHeapBytes: Long?,
    totalHeapBytes: Long,
    modifier: Modifier = Modifier
) {
    val safeTotal = totalHeapBytes.coerceAtLeast(1L)
    val freeRatio = freeHeapBytes?.let { (it.toFloat() / safeTotal.toFloat()).coerceIn(0f, 1f) } ?: 0f
    val usedRatio = (1f - freeRatio).coerceIn(0f, 1f)
    val freePercent = (freeRatio * 100f).toInt()
    val freeKb = freeHeapBytes?.let { String.format(Locale.US, "%.1f", it / 1024f) }
    val totalKb = String.format(Locale.US, "%.0f", safeTotal / 1024f)
    val statusColor = when {
        freeHeapBytes == null -> BorderStrong
        freePercent >= 25 -> AccentGreen
        freePercent >= 15 -> AccentAmber
        else -> AccentRed
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = SurfaceCard,
        border = BorderStroke(1.dp, BorderSubtle)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconWell(icon = Icons.Rounded.Memory, tint = if (freeHeapBytes != null) statusColor else TextMuted)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "FREE HEAP",
                    style = MaterialTheme.typography.labelLarge,
                    color = TextMuted
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = if (freeKb != null) "$freeKb / $totalKb KB" else "--",
                style = MaterialTheme.typography.titleMedium,
                color = if (freeKb != null) TextPrimary else TextMuted,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (freeHeapBytes != null) SurfaceCard else SurfaceElevated)
                ) {
                    if (freeHeapBytes != null) {
                        if (usedRatio > 0f) {
                            Box(
                                modifier = Modifier
                                    .weight(usedRatio)
                                    .fillMaxHeight()
                                    .background(AccentRed)
                            )
                        }
                        if (usedRatio > 0f && freeRatio > 0f) {
                            Spacer(
                                modifier = Modifier
                                    .width(1.dp)
                                    .fillMaxHeight()
                                    .background(SurfaceCard)
                            )
                        }
                        if (freeRatio > 0f) {
                            Box(
                                modifier = Modifier
                                    .weight(freeRatio)
                                    .fillMaxHeight()
                                    .background(AccentGreen)
                            )
                        }
                    }
                }
                if (freeHeapBytes != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "$freePercent% free",
                        style = MaterialTheme.typography.labelSmall,
                        color = AccentGreen,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricTile(
    icon: ImageVector,
    label: String,
    value: String,
    valueColor: Color = TextPrimary,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = SurfaceCard,
        border = BorderStroke(1.dp, BorderSubtle)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconWell(icon = icon, tint = TextSecondary)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = label.uppercase(Locale.US),
                    style = MaterialTheme.typography.labelLarge,
                    color = TextMuted
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                color = valueColor,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun CommandRow(cmd: CommandRecord) {
    val (statusLabel, statusColor, statusBg) = when (cmd.status) {
        "completed" -> Triple("Completed", AccentGreen, AccentGreenTint)
        "relay_active" -> Triple("Active", AccentAmber, AccentAmberTint)
        "awaiting_device", "publishing" -> Triple("Sending", AccentBlueBright, AccentBlueTint)
        "duplicate" -> Triple("Duplicate", AccentAmber, AccentAmberTint)
        "expired", "rejected", "busy", "timeout", "failed" ->
            Triple(cmd.status.replaceFirstChar { it.uppercase() }, AccentRed, AccentRedTint)
        else -> Triple(cmd.status, TextSecondary, SurfaceElevated)
    }

    val isForceShutdown = cmd.action == "FORCE_SHUTDOWN"
    val isRestart = cmd.action == "RESTART"
    val isApAction = cmd.action == "ENABLE_AP" || cmd.action == "RESET_AP" || cmd.action == "DISABLE_AP"
    val isLdrAction = cmd.action == "SET_LDR_THRESHOLDS"
    val actionTitle = when (cmd.action) {
        "FORCE_SHUTDOWN" -> "Force Shutdown"
        "RESTART" -> "Restart PC"
        "ENABLE_AP" -> "Hotspot Enabled"
        "RESET_AP" -> "Hotspot Reset"
        "DISABLE_AP" -> "Hotspot Off"
        "SET_LDR_THRESHOLDS" -> "LDR Thresholds"
        else -> "Power Pulse"
    }
    val durationLabel = when {
        isForceShutdown -> "${cmd.durationMs / 1000}s"
        isApAction -> "Wi-Fi"
        isLdrAction -> if (cmd.durationMs == 0) "Default" else "EEPROM"
        else -> "${cmd.durationMs} ms"
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = actionTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isForceShutdown) AccentRed else TextPrimary,
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (isForceShutdown) AccentRedTint else SurfaceElevated,
                    border = BorderStroke(1.dp, if (isForceShutdown) AccentRed.copy(alpha = 0.35f) else BorderSubtle)
                ) {
                    Text(
                        text = durationLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isForceShutdown) AccentRed else TextSecondary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "${formatClockTime(cmd.createdAt)} • ${cmd.triggeredBy}",
                style = MaterialTheme.typography.labelSmall,
                color = TextMuted
            )
            if (!cmd.error.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = cmd.error,
                    style = MaterialTheme.typography.labelMedium,
                    color = AccentRed
                )
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = statusBg,
            border = BorderStroke(1.dp, statusColor.copy(alpha = 0.30f))
        ) {
            Text(
                text = statusLabel,
                style = MaterialTheme.typography.labelMedium,
                color = statusColor,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
    }
}

private val CLOCK_FORMATTER: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
    SimpleDateFormat("h:mm:ss a", Locale.US)
}

private fun formatClockTime(epochMs: Long): String {
    return CLOCK_FORMATTER.get()?.format(Date(epochMs)).orEmpty()
}

// Uses 365-day years and 30-day months; caps months at 11 to avoid displaying "12mo".
internal fun formatUptime(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    val totalDays = safe / 86_400L
    val hours = (safe % 86_400L) / 3_600L
    val minutes = (safe % 3_600L) / 60L
    val secs = safe % 60L
    return when {
        totalDays >= 365L -> {
            val years = totalDays / 365L
            val remDays = totalDays % 365L
            val months = (remDays / 30L).coerceAtMost(11L)
            if (months > 0L) "${years}y ${months}mo" else "${years}y ${remDays}d"
        }
        totalDays >= 30L -> {
            val months = (totalDays / 30L).coerceAtMost(11L)
            val days = totalDays - months * 30L
            "${months}mo ${days}d"
        }
        totalDays > 0L -> "${totalDays}d ${hours}h"
        hours > 0L -> "${hours}h ${minutes}m"
        minutes > 0L -> "${minutes}m ${secs}s"
        else -> "${secs}s"
    }
}
