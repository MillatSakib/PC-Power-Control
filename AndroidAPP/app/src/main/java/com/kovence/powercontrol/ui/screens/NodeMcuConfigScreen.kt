package com.kovence.powercontrol.ui.screens

import android.content.Intent
import android.provider.Settings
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wifi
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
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
import com.kovence.powercontrol.ui.theme.AccentGreen
import com.kovence.powercontrol.ui.theme.AccentGreenTint
import com.kovence.powercontrol.ui.theme.AccentRed
import com.kovence.powercontrol.ui.theme.AccentRedTint
import com.kovence.powercontrol.ui.theme.BorderStrong
import com.kovence.powercontrol.ui.theme.BorderSubtle
import com.kovence.powercontrol.ui.theme.CanvasBg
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

    var isChecking by remember { mutableStateOf(false) }
    var isScanning by remember { mutableStateOf(false) }
    var isSavingWifi by remember { mutableStateOf(false) }
    var isSavingAp by remember { mutableStateOf(false) }
    var isResettingAp by remember { mutableStateOf(false) }

    var statusBanner by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    var confirmLocalReset by remember { mutableStateOf(false) }
    var confirmRemoteReset by remember { mutableStateOf(false) }
    var confirmUpdateAp by remember { mutableStateOf(false) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = AccentBlue,
        unfocusedBorderColor = BorderStrong,
        focusedTextColor = TextPrimary,
        unfocusedTextColor = TextPrimary,
        focusedLabelColor = AccentBlueBright,
        unfocusedLabelColor = TextSecondary,
        cursorColor = AccentBlueBright,
        focusedContainerColor = SurfaceElevated,
        unfocusedContainerColor = SurfaceElevated
    )

    fun showFeedback(message: String, isError: Boolean) {
        statusBanner = message
        statusIsError = isError
    }

    fun checkHotspot() {
        if (isChecking) return
        scope.launch {
            isChecking = true
            statusBanner = null
            when (val ping = localClient.ping()) {
                is ApiResult.Failure -> {
                    pingInfo = null
                    localStatus = null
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
                                showFeedback("Connected to Controller (${status.data.apSsid}).", false)
                            }
                            is ApiResult.Failure -> {
                                localStatus = null
                                showFeedback(status.message, true)
                            }
                        }
                    } else {
                        localStatus = null
                        showFeedback("Hotspot detected (${ping.data.apSsid}). Enter its password below to unlock settings.", false)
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
                Text("Hotspot SSID and password will revert to factory defaults. Router Wi-Fi stays intact. Reconnect your phone afterward.")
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
                Text("This sends a remote command to reset the Controller hotspot SSID and password back to factory defaults and enables it for 10 minutes.")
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

    Column(
        modifier = containerModifier,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (!isEmbedded) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onBack != null) {
                    Surface(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onBack),
                        shape = RoundedCornerShape(10.dp),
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
                        text = "Wi-Fi & hotspot setup",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextMuted
                    )
                }
            }
        }

        // Remote hotspot control (available when logged in & viewing from Dashboard)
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
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "Remote Hotspot Control",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = when {
                                    !remoteOnline -> "Controller is offline via server"
                                    apActive && apSec > 0 -> "Hotspot active (${apSec / 60}m ${apSec % 60}s left)"
                                    apActive -> "Hotspot active"
                                    else -> "Hotspot is off (saves power & RAM)"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = when {
                                    !remoteOnline -> TextMuted
                                    apActive -> AccentGreen
                                    else -> TextSecondary
                                }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { onRemoteHotspotAction(if (apActive) "DISABLE_AP" else "ENABLE_AP") },
                            enabled = remoteOnline && !uiState.isSendingHotspot,
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (apActive) SurfaceElevated else AccentBlue,
                                contentColor = TextPrimary,
                                disabledContainerColor = SurfaceElevated,
                                disabledContentColor = TextMuted
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = if (apActive) "Turn Off" else "Enable (10m)",
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                        OutlinedButton(
                            onClick = { confirmRemoteReset = true },
                            enabled = remoteOnline && !uiState.isSendingHotspot,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, if (remoteOnline) AccentAmber.copy(alpha = 0.6f) else BorderSubtle),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = AccentAmber,
                                disabledContentColor = TextMuted
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Reset Password", maxLines = 1)
                        }
                    }

                    if (!uiState.bannerMessage.isNullOrBlank()) {
                        Text(
                            text = uiState.bannerMessage,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (uiState.bannerIsError) AccentRed else AccentGreen
                        )
                    }
                }
            }
        }

        // Transient local config banner
        if (!statusBanner.isNullOrBlank()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = if (statusIsError) AccentRedTint else AccentGreenTint,
                border = BorderStroke(1.dp, (if (statusIsError) AccentRed else AccentGreen).copy(alpha = 0.45f))
            ) {
                Text(
                    text = statusBanner.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (statusIsError) AccentRed else AccentGreen,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }
        }

        // Direct Hotspot Connection Card (192.168.4.1)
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
                        Icon(
                            imageVector = Icons.Rounded.Wifi,
                            contentDescription = null,
                            tint = if (localStatus != null) AccentGreen else AccentBlueBright,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Hotspot Connection",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPrimary
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = when {
                            localStatus != null -> AccentGreenTint
                            pingInfo != null -> AccentAmberTint
                            else -> SurfaceElevated
                        },
                        border = BorderStroke(
                            1.dp,
                            when {
                                localStatus != null -> AccentGreen.copy(alpha = 0.35f)
                                pingInfo != null -> AccentAmber.copy(alpha = 0.35f)
                                else -> BorderSubtle
                            }
                        )
                    ) {
                        Text(
                            text = when {
                                localStatus != null -> "Unlocked"
                                pingInfo != null -> "Locked"
                                else -> "Offline"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = when {
                                localStatus != null -> AccentGreen
                                pingInfo != null -> AccentAmber
                                else -> TextMuted
                            },
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }

                Text(
                    text = "Connect your phone to the Controller hotspot (default: PowerCtrl-Setup), then enter its password to configure Wi-Fi.",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextSecondary
                )

                localStatus?.let { st ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = SurfaceElevated,
                        border = BorderStroke(1.dp, BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Router: ${if (st.staConnected) "${st.staSsid} (${st.staIp})" else "Disconnected"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (st.staConnected) AccentGreen else AccentAmber
                            )
                            Text(
                                text = "Server: ${if (st.mqttConnected) "Connected" else "Waiting"} • Heap: ${st.freeHeap / 1024} KB",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = setupKey,
                    onValueChange = { setupKey = it },
                    label = { Text("Hotspot Password (Setup Key)") },
                    singleLine = true,
                    visualTransformation = if (setupKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    trailingIcon = {
                        IconButton(onClick = { setupKeyVisible = !setupKeyVisible }) {
                            Icon(
                                imageVector = if (setupKeyVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (setupKeyVisible) "Hide password" else "Show password",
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
                    OutlinedButton(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        },
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, BorderStrong),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Wi-Fi Settings", maxLines = 1)
                    }
                    Button(
                        onClick = { checkHotspot() },
                        enabled = !isChecking,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = TextPrimary),
                        modifier = Modifier.weight(1f)
                    ) {
                        if (isChecking) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = TextPrimary)
                        } else {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Connect", fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }
                }
            }
        }

        // Router Wi-Fi Configuration Card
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
                        Icon(
                            imageVector = Icons.Rounded.Router,
                            contentDescription = null,
                            tint = AccentBlueBright,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Router Wi-Fi",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPrimary
                        )
                    }
                    TextButton(
                        onClick = {
                            scope.launch {
                                isScanning = true
                                when (val res = localClient.scanNetworks(setupKey)) {
                                    is ApiResult.Success -> {
                                        networks = res.data
                                        showFeedback("Found ${res.data.size} network(s).", false)
                                    }
                                    is ApiResult.Failure -> showFeedback(res.message, true)
                                }
                                isScanning = false
                            }
                        },
                        enabled = localStatus != null && !isScanning
                    ) {
                        if (isScanning) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = AccentBlueBright)
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text("Scan 2.4 GHz", color = if (localStatus != null) AccentBlueBright else TextMuted)
                    }
                }

                if (networks.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = SurfaceElevated,
                        border = BorderStroke(1.dp, BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column {
                            networks.take(8).forEachIndexed { idx, net ->
                                if (idx > 0) HorizontalDivider(color = BorderSubtle)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { routerSsid = net.ssid }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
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
                                            color = TextPrimary,
                                            maxLines = 1
                                        )
                                        if (net.secure) {
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Icon(
                                                imageVector = Icons.Rounded.Lock,
                                                contentDescription = null,
                                                tint = TextMuted,
                                                modifier = Modifier.size(13.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = "${net.rssi} dBm",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TextSecondary
                                    )
                                }
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = routerSsid,
                    onValueChange = { routerSsid = it },
                    label = { Text("Router Wi-Fi SSID (exact spaces)") },
                    singleLine = true,
                    enabled = localStatus != null && !isSavingWifi,
                    colors = fieldColors,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = routerPass,
                    onValueChange = { routerPass = it },
                    label = { Text("Router Wi-Fi Password") },
                    singleLine = true,
                    enabled = localStatus != null && !isSavingWifi,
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
                            showFeedback("Enter a router Wi-Fi SSID.", true)
                            return@Button
                        }
                        if (routerPass.isNotEmpty() && routerPass.length < 8) {
                            showFeedback("Wi-Fi password must be empty (open) or at least 8 characters.", true)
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
                    enabled = localStatus != null && !isSavingWifi,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AccentBlue,
                        contentColor = TextPrimary,
                        disabledContainerColor = SurfaceElevated,
                        disabledContentColor = TextMuted
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    if (isSavingWifi) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = TextPrimary)
                    } else {
                        Text("Save & Connect Router", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Hotspot Security Settings Card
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
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = AccentAmber,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Hotspot Security",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary
                    )
                }

                OutlinedTextField(
                    value = apSsid,
                    onValueChange = { apSsid = it },
                    label = { Text("Hotspot SSID (1-32 chars)") },
                    singleLine = true,
                    enabled = localStatus != null && !isSavingAp,
                    colors = fieldColors,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = apPass,
                    onValueChange = { apPass = it },
                    label = { Text("New Hotspot Password (8-63 chars)") },
                    singleLine = true,
                    enabled = localStatus != null && !isSavingAp,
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
                                showFeedback("Hotspot SSID must be 1-32 characters.", true)
                                return@Button
                            }
                            if (apPass.length !in 8..63) {
                                showFeedback("Hotspot password must be 8-63 characters (WPA2).", true)
                                return@Button
                            }
                            confirmUpdateAp = true
                        },
                        enabled = localStatus != null && !isSavingAp,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AccentBlue,
                            contentColor = TextPrimary,
                            disabledContainerColor = SurfaceElevated,
                            disabledContentColor = TextMuted
                        ),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (isSavingAp) "Saving..." else "Update Hotspot", fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { confirmLocalReset = true },
                        enabled = localStatus != null && !isResettingAp,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, if (localStatus != null) AccentAmber.copy(alpha = 0.6f) else BorderSubtle),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = AccentAmber,
                            disabledContentColor = TextMuted
                        ),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (isResettingAp) "Resetting..." else "Reset Default", maxLines = 1)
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
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.NotificationsActive,
                            contentDescription = null,
                            tint = AccentAmber,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Test Alert Call",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPrimary
                        )
                    }
                    Text(
                        text = "Triggers the full-screen incoming call alert and voice message to verify ringtone, lock-screen wake, and audio playback.",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { onSimulateUpsAlert("POWER_OUTAGE") },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, AccentRed.copy(alpha = 0.55f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentRed),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Outage", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = { onSimulateUpsAlert("BATTERY_LOW") },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, AccentAmber.copy(alpha = 0.55f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentAmber),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Low Batt", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = { onSimulateUpsAlert("PC_OFF") },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, AccentBlueBright.copy(alpha = 0.55f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentBlueBright),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("PC Off", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }

        // Forgot Password Recovery Card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = SurfaceCard,
            border = BorderStroke(1.dp, BorderSubtle)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Forgot hotspot password?",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                Text(
                    text = "Hold the onboard FLASH (D3) button or an external push switch wired between D5 and GND (G):",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextSecondary
                )
                Text(
                    text = "• 2s: Enable hotspot for 10 min\n• 5s: Reset hotspot SSID & password to default\n• 10s: Full Wi-Fi + hotspot reset",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted
                )
            }
        }
    }
}
