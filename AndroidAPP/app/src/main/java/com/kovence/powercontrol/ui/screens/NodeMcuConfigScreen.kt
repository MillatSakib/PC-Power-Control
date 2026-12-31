package com.kovence.powercontrol.ui.screens

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kovence.powercontrol.data.ApiResult
import com.kovence.powercontrol.data.LocalNodeMcuStatus
import com.kovence.powercontrol.data.LocalPingInfo
import com.kovence.powercontrol.data.NodeMcuLocalClient
import com.kovence.powercontrol.data.ScannedWifiNetwork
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
import kotlinx.coroutines.launch

@Composable
fun NodeMcuConfigScreen(
    uiState: MainUiState?,
    isEmbedded: Boolean = false,
    onBack: (() -> Unit)? = null,
    onRemoteHotspotAction: ((String) -> Unit)? = null,
    onRemoteSetLdrThresholds: ((Int?, Int?, Boolean) -> Unit)? = null,
    onSimulateUpsAlert: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val localClient = remember(context) { NodeMcuLocalClient(context.applicationContext) }

    var setupKey by rememberSaveable { mutableStateOf("") }
    var setupKeyVisible by rememberSaveable { mutableStateOf(false) }

    var pingInfo by remember { mutableStateOf<LocalPingInfo?>(null) }
    var localStatus by remember { mutableStateOf<LocalNodeMcuStatus?>(null) }
    var networks by remember { mutableStateOf<List<ScannedWifiNetwork>>(emptyList()) }

    var routerSsid by rememberSaveable { mutableStateOf("") }
    var routerPass by rememberSaveable { mutableStateOf("") }
    var routerPassVisible by rememberSaveable { mutableStateOf(false) }

    var apSsid by rememberSaveable { mutableStateOf("") }
    var apPass by rememberSaveable { mutableStateOf("") }
    var apPassVisible by rememberSaveable { mutableStateOf(false) }

    var ldrOnInput by rememberSaveable {
        mutableStateOf((uiState?.deviceState?.ldrOnThreshold ?: 100).toString())
    }
    var ldrOffInput by rememberSaveable {
        mutableStateOf((uiState?.deviceState?.ldrOffThreshold ?: 50).toString())
    }

    var isChecking by remember { mutableStateOf(false) }
    var isScanning by remember { mutableStateOf(false) }
    var isSavingWifi by remember { mutableStateOf(false) }
    var isSavingAp by remember { mutableStateOf(false) }
    var isResettingAp by remember { mutableStateOf(false) }
    var isSavingLdr by remember { mutableStateOf(false) }

    var confirmLocalReset by remember { mutableStateOf(false) }
    var confirmRemoteReset by remember { mutableStateOf(false) }
    var confirmUpdateAp by remember { mutableStateOf(false) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = AccentBlue,
        unfocusedBorderColor = BorderSubtle,
        focusedTextColor = TextPrimary,
        unfocusedTextColor = TextPrimary,
        focusedLabelColor = AccentBlueBright,
        unfocusedLabelColor = TextSecondary,
        focusedPlaceholderColor = TextMuted,
        unfocusedPlaceholderColor = TextMuted,
        cursorColor = AccentBlueBright,
        focusedContainerColor = CanvasRecessed,
        unfocusedContainerColor = CanvasRecessed
    )

    fun showFeedback(message: String, isError: Boolean) {
        Toast.makeText(
            context,
            message,
            if (isError) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
        ).show()
    }

    fun triggerScan(key: String) {
        if (isScanning) return
        scope.launch {
            isScanning = true
            when (val res = localClient.scanNetworks(key)) {
                is ApiResult.Success -> {
                    networks = res.data
                    showFeedback("Found ${res.data.size} 2.4 GHz network(s).", false)
                }
                is ApiResult.Failure -> showFeedback(res.message, true)
            }
            isScanning = false
        }
    }

    fun checkHotspot() {
        if (isChecking) return
        scope.launch {
            isChecking = true
            when (val ping = localClient.ping()) {
                is ApiResult.Failure -> {
                    pingInfo = null
                    localStatus = null
                    networks = emptyList()
                    showFeedback(ping.message, true)
                }
                is ApiResult.Success -> {
                    pingInfo = ping.data
                    if (apSsid.isBlank()) apSsid = ping.data.apSsid
                    if (setupKey.length >= 8) {
                        when (val status = localClient.fetchStatus(setupKey)) {
                            is ApiResult.Success -> {
                                localStatus = status.data
                                if (routerSsid.isBlank() && status.data.staSsid.isNotBlank()) {
                                    routerSsid = status.data.staSsid
                                }
                                apSsid = status.data.apSsid
                                ldrOnInput = status.data.ldrOnThreshold.toString()
                                ldrOffInput = status.data.ldrOffThreshold.toString()
                                showFeedback("Connected to ${status.data.apSsid}. Scanning nearby networks...", false)
                                triggerScan(setupKey)
                            }
                            is ApiResult.Failure -> {
                                localStatus = null
                                networks = emptyList()
                                showFeedback(status.message, true)
                            }
                        }
                    } else {
                        localStatus = null
                        networks = emptyList()
                        showFeedback("Hotspot detected (${ping.data.apSsid}). Enter the setup key to unlock.", false)
                    }
                }
            }
            isChecking = false
        }
    }

    if (confirmLocalReset) {
        AlertDialog(
            onDismissRequest = { confirmLocalReset = false },
            containerColor = SurfaceCard,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            shape = RoundedCornerShape(18.dp),
            title = { Text("Reset Hotspot to Default?") },
            text = {
                Text("Hotspot name and password will revert to factory defaults. Your router Wi-Fi stays saved. Reconnect your phone afterward.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmLocalReset = false
                        scope.launch {
                            isResettingAp = true
                            when (val res = localClient.resetHotspot(setupKey)) {
                                is ApiResult.Success -> {
                                    localStatus = null
                                    networks = emptyList()
                                    showFeedback(res.data, false)
                                }
                                is ApiResult.Failure -> showFeedback(res.message, true)
                            }
                            isResettingAp = false
                        }
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentAmber, contentColor = CanvasBg)
                ) {
                    Text("Reset Hotspot", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmLocalReset = false }) {
                    Text("Cancel", color = TextSecondary)
                }
            }
        )
    }

    if (confirmRemoteReset && onRemoteHotspotAction != null) {
        AlertDialog(
            onDismissRequest = { confirmRemoteReset = false },
            containerColor = SurfaceCard,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            shape = RoundedCornerShape(18.dp),
            title = { Text("Reset Hotspot Password?") },
            text = {
                Text("Sends a remote command to reset the Controller hotspot back to factory defaults and enables it for 10 minutes.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmRemoteReset = false
                        onRemoteHotspotAction("RESET_AP")
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentAmber, contentColor = CanvasBg)
                ) {
                    Text("Reset Remotely", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemoteReset = false }) {
                    Text("Cancel", color = TextSecondary)
                }
            }
        )
    }

    if (confirmUpdateAp) {
        AlertDialog(
            onDismissRequest = { confirmUpdateAp = false },
            containerColor = SurfaceCard,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            shape = RoundedCornerShape(18.dp),
            title = { Text("Update Hotspot Credentials?") },
            text = {
                Text("The Controller hotspot will restart as \"$apSsid\". Your phone will disconnect and need the new password.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmUpdateAp = false
                        scope.launch {
                            isSavingAp = true
                            when (val res = localClient.updateHotspot(setupKey, apSsid, apPass)) {
                                is ApiResult.Success -> {
                                    setupKey = apPass
                                    localStatus = null
                                    networks = emptyList()
                                    showFeedback(res.data, false)
                                }
                                is ApiResult.Failure -> showFeedback(res.message, true)
                            }
                            isSavingAp = false
                        }
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = TextPrimary)
                ) {
                    Text("Update Hotspot", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmUpdateAp = false }) {
                    Text("Cancel", color = TextSecondary)
                }
            }
        )
    }

    val containerModifier = if (isEmbedded) {
        modifier.fillMaxWidth()
    } else {
        modifier
            .fillMaxSize()
            .background(CanvasBg)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp)
    }

    val isUnlocked = localStatus != null

    Column(
        modifier = containerModifier,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!isEmbedded) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onBack != null) {
                    Surface(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(onClick = onBack),
                        shape = RoundedCornerShape(12.dp),
                        color = SurfaceCard,
                        border = BorderStroke(1.dp, BorderSubtle)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back",
                                tint = TextSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                }
                Column {
                    Text(
                        text = "Config Controller",
                        style = MaterialTheme.typography.titleLarge,
                        color = TextPrimary
                    )
                    Text(
                        text = "Wi-Fi, hotspot & alert diagnostics",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextMuted
                    )
                }
            }
        }

        // Remote Hotspot Control (logged-in only)
        if (uiState != null && uiState.session != null && onRemoteHotspotAction != null) {
            val remoteOnline = uiState.deviceState.online
            val apActive = uiState.deviceState.apActive
            val apSec = uiState.deviceState.apSec

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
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
                            ConfigIconWell(
                                icon = Icons.Rounded.WifiTethering,
                                tint = if (apActive && remoteOnline) AccentGreen else TextSecondary,
                                background = if (apActive && remoteOnline) AccentGreenTint else SurfaceElevated
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Remote Hotspot",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = TextPrimary
                                )
                                Text(
                                    text = when {
                                        !remoteOnline -> "Controller offline"
                                        apActive && apSec > 0 -> "Auto-off in ${apSec / 60}m ${apSec % 60}s"
                                        apActive -> "Active right now"
                                        else -> "Off to save power & RAM"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextMuted
                                )
                            }
                        }
                        ConfigStatusBadge(
                            text = when {
                                !remoteOnline -> "Offline"
                                apActive -> "Active"
                                else -> "Off"
                            },
                            color = when {
                                !remoteOnline -> TextMuted
                                apActive -> AccentGreen
                                else -> TextSecondary
                            },
                            background = when {
                                !remoteOnline -> SurfaceElevated
                                apActive -> AccentGreenTint
                                else -> SurfaceElevated
                            }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { onRemoteHotspotAction(if (apActive) "DISABLE_AP" else "ENABLE_AP") },
                            enabled = remoteOnline && !uiState.isSendingHotspot,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (apActive) SurfaceElevated else AccentBlue,
                                contentColor = TextPrimary,
                                disabledContainerColor = SurfaceElevated,
                                disabledContentColor = TextMuted
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp)
                        ) {
                            Text(
                                text = if (apActive) "Turn Off" else "Enable Hotspot",
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                        OutlinedButton(
                            onClick = { confirmRemoteReset = true },
                            enabled = remoteOnline && !uiState.isSendingHotspot,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(
                                1.dp,
                                if (remoteOnline) AccentAmber.copy(alpha = 0.5f) else BorderSubtle
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = AccentAmber,
                                disabledContentColor = TextMuted
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp)
                        ) {
                            Text("Reset Key", fontWeight = FontWeight.Medium, maxLines = 1)
                        }
                    }
                }
            }
        }

        // Card 1: Hotspot Connection (Primary setup card)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, if (isUnlocked) AccentGreen.copy(alpha = 0.35f) else BorderSubtle)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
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
                        ConfigIconWell(
                            icon = Icons.Rounded.Wifi,
                            tint = when {
                                isUnlocked -> AccentGreen
                                pingInfo != null -> AccentAmber
                                else -> AccentBlueBright
                            },
                            background = when {
                                isUnlocked -> AccentGreenTint
                                pingInfo != null -> AccentAmberTint
                                else -> AccentBlueTint
                            }
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Hotspot Connection",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = if (isUnlocked) localStatus?.apSsid.orEmpty() else "Direct setup • 192.168.4.1",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextMuted
                            )
                        }
                    }
                    ConfigStatusBadge(
                        text = when {
                            isUnlocked -> "Connected"
                            pingInfo != null -> "Locked"
                            else -> "Disconnected"
                        },
                        color = when {
                            isUnlocked -> AccentGreen
                            pingInfo != null -> AccentAmber
                            else -> TextSecondary
                        },
                        background = when {
                            isUnlocked -> AccentGreenTint
                            pingInfo != null -> AccentAmberTint
                            else -> SurfaceElevated
                        }
                    )
                }

                if (localStatus != null) {
                    val st = localStatus!!
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = CanvasRecessed,
                        border = BorderStroke(1.dp, BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = if (st.staConnected) st.staSsid else "Router disconnected",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (st.staConnected) TextPrimary else AccentAmber,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = buildString {
                                        append(if (st.staConnected) st.staIp else "No IP")
                                        append(" • Server ${if (st.mqttConnected) "online" else "waiting"}")
                                        append(" • ${st.freeHeap / 1024} KB free")
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextMuted
                                )
                            }
                            IconButton(onClick = { checkHotspot() }, enabled = !isChecking) {
                                if (isChecking) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = AccentBlueBright
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = "Refresh hotspot status",
                                        tint = TextSecondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                } else {
                    // Clean 2-step quick-connect guide
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = CanvasRecessed,
                        border = BorderStroke(1.dp, BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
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
                                    StepNumberBadge("1")
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = "Join Wi-Fi \"PowerCtrl-Setup\"",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = TextPrimary
                                    )
                                }
                                Surface(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            context.startActivity(
                                                Intent(Settings.ACTION_WIFI_SETTINGS)
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        },
                                    shape = RoundedCornerShape(8.dp),
                                    color = SurfaceElevated,
                                    border = BorderStroke(1.dp, BorderStrong)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Wi-Fi",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextPrimary,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                            contentDescription = "Open Wi-Fi Settings",
                                            tint = TextSecondary,
                                            modifier = Modifier.size(12.dp)
                                        )
                                    }
                                }
                            }
                            HorizontalDivider(color = BorderSubtle)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StepNumberBadge("2")
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = "Enter setup key below to unlock settings",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TextSecondary
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = setupKey,
                        onValueChange = { setupKey = it },
                        label = { Text("Setup key") },
                        placeholder = { Text("Hotspot password") },
                        singleLine = true,
                        visualTransformation = if (setupKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        trailingIcon = {
                            IconButton(onClick = { setupKeyVisible = !setupKeyVisible }) {
                                Icon(
                                    imageVector = if (setupKeyVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (setupKeyVisible) "Hide setup key" else "Show setup key",
                                    tint = TextSecondary
                                )
                            }
                        },
                        colors = fieldColors,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Button(
                        onClick = { checkHotspot() },
                        enabled = !isChecking,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AccentBlue,
                            contentColor = TextPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        if (isChecking) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = TextPrimary
                            )
                        } else {
                            Text("Connect to Hotspot", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        // Card 2: Router Wi-Fi (progressive disclosure — compact locked row when disconnected)
        if (!isUnlocked) {
            LockedSectionRow(
                icon = Icons.Rounded.Router,
                title = "Router Wi-Fi",
                subtitle = "Connect above to scan 2.4 GHz networks"
            )
        } else {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ConfigIconWell(icon = Icons.Rounded.Router, tint = AccentBlueBright, background = AccentBlueTint)
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Router Wi-Fi",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = TextPrimary
                                )
                                Text(
                                    text = "2.4 GHz network only",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextMuted
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = { triggerScan(setupKey) },
                            enabled = !isScanning,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, BorderStrong),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary)
                        ) {
                            if (isScanning) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = AccentBlueBright
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            Text(if (isScanning) "Scanning" else "Scan", style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    if (networks.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = CanvasRecessed,
                            border = BorderStroke(1.dp, BorderSubtle),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column {
                                networks.take(8).forEachIndexed { idx, net ->
                                    if (idx > 0) HorizontalDivider(color = BorderSubtle)
                                    val selected = routerSsid == net.ssid
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(if (selected) AccentBlueTint.copy(alpha = 0.55f) else Color.Transparent)
                                            .clickable { routerSsid = net.ssid }
                                            .padding(horizontal = 14.dp, vertical = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text(
                                                text = net.ssid,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = if (selected) AccentBlueBright else TextPrimary,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                maxLines = 1
                                            )
                                            if (net.secure) {
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Icon(
                                                    imageVector = Icons.Rounded.Lock,
                                                    contentDescription = "Secured",
                                                    tint = TextMuted,
                                                    modifier = Modifier.size(13.dp)
                                                )
                                            }
                                        }
                                        Text(
                                            text = "${net.rssi} dBm",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextSecondary,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = routerSsid,
                        onValueChange = { routerSsid = it },
                        label = { Text("Network name") },
                        supportingText = { Text("Preserves exact spaces", color = TextMuted) },
                        singleLine = true,
                        enabled = !isSavingWifi,
                        colors = fieldColors,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = routerPass,
                        onValueChange = { routerPass = it },
                        label = { Text("Wi-Fi password") },
                        supportingText = { Text("Leave blank for open networks", color = TextMuted) },
                        singleLine = true,
                        enabled = !isSavingWifi,
                        visualTransformation = if (routerPassVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        trailingIcon = {
                            IconButton(onClick = { routerPassVisible = !routerPassVisible }) {
                                Icon(
                                    imageVector = if (routerPassVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (routerPassVisible) "Hide password" else "Show password",
                                    tint = TextSecondary
                                )
                            }
                        },
                        colors = fieldColors,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Button(
                        onClick = {
                            if (routerSsid.isEmpty()) {
                                showFeedback("Enter a router Wi-Fi name.", true)
                                return@Button
                            }
                            if (routerPass.isNotEmpty() && routerPass.length < 8) {
                                showFeedback("Password must be empty or at least 8 characters.", true)
                                return@Button
                            }
                            scope.launch {
                                isSavingWifi = true
                                when (val res = localClient.saveRouterWifi(setupKey, routerSsid, routerPass)) {
                                    is ApiResult.Success -> showFeedback(res.data, false)
                                    is ApiResult.Failure -> showFeedback(res.message, true)
                                }
                                isSavingWifi = false
                            }
                        },
                        enabled = !isSavingWifi,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = TextPrimary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        if (isSavingWifi) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = TextPrimary)
                        } else {
                            Text("Save & Connect", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        // Card 3: Hotspot Security (progressive disclosure)
        if (!isUnlocked) {
            LockedSectionRow(
                icon = Icons.Rounded.Shield,
                title = "Hotspot Security",
                subtitle = "Change hotspot name & WPA2 password"
            )
        } else {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ConfigIconWell(icon = Icons.Rounded.Shield, tint = TextPrimary, background = SurfaceElevated)
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Hotspot Security",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = "WPA2-PSK credentials",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextMuted
                            )
                        }
                    }

                    OutlinedTextField(
                        value = apSsid,
                        onValueChange = { apSsid = it },
                        label = { Text("Hotspot name") },
                        supportingText = { Text("1–32 characters", color = TextMuted) },
                        singleLine = true,
                        enabled = !isSavingAp,
                        colors = fieldColors,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = apPass,
                        onValueChange = { apPass = it },
                        label = { Text("New password") },
                        supportingText = { Text("8–63 characters", color = TextMuted) },
                        singleLine = true,
                        enabled = !isSavingAp,
                        visualTransformation = if (apPassVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        trailingIcon = {
                            IconButton(onClick = { apPassVisible = !apPassVisible }) {
                                Icon(
                                    imageVector = if (apPassVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (apPassVisible) "Hide password" else "Show password",
                                    tint = TextSecondary
                                )
                            }
                        },
                        colors = fieldColors,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                if (apSsid.length !in 1..32) {
                                    showFeedback("Hotspot name must be 1–32 characters.", true)
                                    return@Button
                                }
                                if (apPass.length !in 8..63) {
                                    showFeedback("Password must be 8–63 characters.", true)
                                    return@Button
                                }
                                confirmUpdateAp = true
                            },
                            enabled = !isSavingAp,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = TextPrimary),
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp)
                        ) {
                            Text(if (isSavingAp) "Saving..." else "Save Changes", fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { confirmLocalReset = true },
                            enabled = !isResettingAp,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, AccentAmber.copy(alpha = 0.5f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentAmber),
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp)
                        ) {
                            Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (isResettingAp) "Resetting..." else "Reset Default", maxLines = 1)
                        }
                    }
                }
            }
        }

        // Card 4: Light Sensor Thresholds (EEPROM — works via Local Hotspot OR Internet!)
        val remoteLdrAvailable = uiState != null &&
            uiState.session != null &&
            uiState.deviceState.online &&
            onRemoteSetLdrThresholds != null
        val canEditLdr = isUnlocked || remoteLdrAvailable
        val ldrBusy = isSavingLdr || (uiState?.isSendingLdr == true)
        val liveLdrRaw = if (isUnlocked && localStatus?.ldrRaw != null) {
            localStatus?.ldrRaw
        } else if (uiState?.deviceState?.online == true) {
            uiState.deviceState.ldrRaw
        } else {
            null
        }
        val activeLdrOn = if (isUnlocked) {
            localStatus?.ldrOnThreshold ?: 100
        } else {
            uiState?.deviceState?.ldrOnThreshold ?: 100
        }
        val activeLdrOff = if (isUnlocked) {
            localStatus?.ldrOffThreshold ?: 50
        } else {
            uiState?.deviceState?.ldrOffThreshold ?: 50
        }

        if (!canEditLdr) {
            LockedSectionRow(
                icon = Icons.Rounded.Sensors,
                title = "Light Sensor Thresholds",
                subtitle = "Connect via hotspot or go online to calibrate"
            )
        } else {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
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
                            ConfigIconWell(
                                icon = Icons.Rounded.Sensors,
                                tint = AccentGreen,
                                background = AccentGreenTint
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Light Sensor Thresholds",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = TextPrimary
                                )
                                Text(
                                    text = "Saved in Controller EEPROM • no reflash",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextMuted
                                )
                            }
                        }
                        ConfigStatusBadge(
                            text = if (isUnlocked) "Local" else "Internet",
                            color = if (isUnlocked) AccentGreen else AccentBlueBright,
                            background = if (isUnlocked) AccentGreenTint else AccentBlueTint
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = CanvasRecessed,
                        border = BorderStroke(1.dp, BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Active: OFF ≤ $activeLdrOff  •  ON ≥ $activeLdrOn",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                text = if (liveLdrRaw != null) "Live: $liveLdrRaw" else "Live: --",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (liveLdrRaw != null) AccentGreen else TextMuted,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = ldrOffInput,
                            onValueChange = { value ->
                                if (value.length <= 4 && value.all { it.isDigit() }) {
                                    ldrOffInput = value
                                }
                            },
                            label = { Text("OFF ≤") },
                            placeholder = { Text("50") },
                            singleLine = true,
                            enabled = !ldrBusy,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                imeAction = ImeAction.Next
                            ),
                            colors = fieldColors,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = ldrOnInput,
                            onValueChange = { value ->
                                if (value.length <= 4 && value.all { it.isDigit() }) {
                                    ldrOnInput = value
                                }
                            },
                            label = { Text("ON ≥") },
                            placeholder = { Text("100") },
                            singleLine = true,
                            enabled = !ldrBusy,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                imeAction = ImeAction.Done
                            ),
                            colors = fieldColors,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val offVal = ldrOffInput.toIntOrNull()
                                val onVal = ldrOnInput.toIntOrNull()
                                if (offVal == null || onVal == null || offVal < 0 || onVal > 1023 || offVal >= onVal) {
                                    showFeedback("Invalid range: require 0 ≤ OFF < ON ≤ 1023.", true)
                                    return@Button
                                }
                                if (isUnlocked) {
                                    scope.launch {
                                        isSavingLdr = true
                                        when (val res = localClient.updateLdrThresholds(setupKey, onVal, offVal, reset = false)) {
                                            is ApiResult.Success -> {
                                                localStatus = localStatus?.copy(
                                                    ldrOnThreshold = res.data.onThreshold,
                                                    ldrOffThreshold = res.data.offThreshold
                                                )
                                                ldrOnInput = res.data.onThreshold.toString()
                                                ldrOffInput = res.data.offThreshold.toString()
                                                showFeedback(res.data.message, false)
                                            }
                                            is ApiResult.Failure -> showFeedback(res.message, true)
                                        }
                                        isSavingLdr = false
                                    }
                                } else {
                                    onRemoteSetLdrThresholds?.invoke(onVal, offVal, false)
                                }
                            },
                            enabled = !ldrBusy,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = TextPrimary),
                            modifier = Modifier
                                .weight(1f)
                                .height(46.dp)
                        ) {
                            Text(
                                text = if (ldrBusy) "Saving..." else "Save Thresholds",
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                if (isUnlocked) {
                                    scope.launch {
                                        isSavingLdr = true
                                        when (val res = localClient.updateLdrThresholds(setupKey, null, null, reset = true)) {
                                            is ApiResult.Success -> {
                                                localStatus = localStatus?.copy(
                                                    ldrOnThreshold = res.data.onThreshold,
                                                    ldrOffThreshold = res.data.offThreshold
                                                )
                                                ldrOnInput = res.data.onThreshold.toString()
                                                ldrOffInput = res.data.offThreshold.toString()
                                                showFeedback(res.data.message, false)
                                            }
                                            is ApiResult.Failure -> showFeedback(res.message, true)
                                        }
                                        isSavingLdr = false
                                    }
                                } else {
                                    ldrOnInput = "100"
                                    ldrOffInput = "50"
                                    onRemoteSetLdrThresholds?.invoke(null, null, true)
                                }
                            },
                            enabled = !ldrBusy,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, BorderStrong),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary),
                            modifier = Modifier
                                .weight(0.9f)
                                .height(46.dp)
                        ) {
                            Text("Default (100/50)", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }

        // Test Alert Call Card (logged-in only)
        if (!isEmbedded && onSimulateUpsAlert != null) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = SurfaceCard,
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ConfigIconWell(icon = Icons.Rounded.NotificationsActive, tint = TextPrimary, background = SurfaceElevated)
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Test Alert Call",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = "Preview ringtone & voice alert screen",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextMuted
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            "POWER_OUTAGE" to "Outage",
                            "BATTERY_LOW" to "Low Batt",
                            "PC_OFF" to "PC Off"
                        ).forEach { (event, label) ->
                            OutlinedButton(
                                onClick = { onSimulateUpsAlert(event) },
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, BorderStrong),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = CanvasRecessed,
                                    contentColor = TextPrimary
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(42.dp)
                            ) {
                                Text(label, maxLines = 1, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }

        // Structured Hardware Recovery Card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, BorderSubtle)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Hardware Recovery",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary
                    )
                    Text(
                        text = "Hold onboard FLASH (D3) or push switch on D5–G",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextMuted
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    RecoveryStepRow("2s", "Enable hotspot for 10 min")
                    RecoveryStepRow("5s", "Reset hotspot name & password")
                    RecoveryStepRow("10s", "Full Wi-Fi & hotspot reset")
                }
            }
        }
    }
}

@Composable
private fun ConfigIconWell(
    icon: ImageVector,
    tint: Color,
    background: Color
) {
    Surface(
        modifier = Modifier.size(38.dp),
        shape = RoundedCornerShape(10.dp),
        color = background,
        border = BorderStroke(1.dp, BorderSubtle)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun ConfigStatusBadge(
    text: String,
    color: Color,
    background: Color
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = background,
        border = BorderStroke(1.dp, color.copy(alpha = 0.25f))
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun StepNumberBadge(number: String) {
    Surface(
        modifier = Modifier.size(22.dp),
        shape = CircleShape,
        color = SurfaceElevated,
        border = BorderStroke(1.dp, BorderStrong)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = number,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = TextPrimary
            )
        }
    }
}

@Composable
private fun LockedSectionRow(
    icon: ImageVector,
    title: String,
    subtitle: String
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = SurfaceCard,
        border = BorderStroke(1.dp, BorderSubtle)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                ConfigIconWell(icon = icon, tint = TextMuted, background = CanvasRecessed)
                Spacer(modifier = Modifier.width(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = TextSecondary
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = TextMuted
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = "Locked",
                tint = TextMuted,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun RecoveryStepRow(duration: String, description: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier.width(44.dp),
            shape = RoundedCornerShape(8.dp),
            color = CanvasRecessed,
            border = BorderStroke(1.dp, BorderStrong)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.padding(vertical = 4.dp)
            ) {
                Text(
                    text = duration,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = description,
            style = MaterialTheme.typography.labelMedium,
            color = TextSecondary
        )
    }
}
