package com.kovence.powercontrol

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import com.kovence.powercontrol.ui.MainViewModel
import com.kovence.powercontrol.ui.screens.DashboardScreen
import com.kovence.powercontrol.ui.screens.LoginScreen
import com.kovence.powercontrol.ui.screens.NodeMcuConfigScreen
import com.kovence.powercontrol.ui.theme.AccentBlue
import com.kovence.powercontrol.ui.theme.CanvasBg
import com.kovence.powercontrol.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    private val localNetworkPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                viewModel.onForeground()
            }
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* Handled softly */ }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun openBatteryOptimizationSettings() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun openFullScreenIntentSettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                openBatteryOptimizationSettings()
            }
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        }
    }

    private fun openOverlaySettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestLocalNetworkPermissionIfNeeded()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(CanvasBg.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(CanvasBg.toArgb())
        )
        setContent {
            MyApplicationTheme {
                val uiState by viewModel.uiState.collectAsState()
                var showNodeMcuConfig by rememberSaveable { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    viewModel.toastEvents.collect { message ->
                        Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                    }
                }
                LaunchedEffect(uiState.session) {
                    if (uiState.session == null) showNodeMcuConfig = false
                }
                BackHandler(enabled = showNodeMcuConfig && uiState.session != null) {
                    showNodeMcuConfig = false
                }
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = CanvasBg
                ) { innerPadding ->
                    when {
                        uiState.isBootstrapping -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(CanvasBg)
                                    .padding(innerPadding),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(color = AccentBlue)
                            }
                        }
                        uiState.session == null -> {
                            LoginScreen(
                                uiState = uiState,
                                onLogin = viewModel::login,
                                modifier = Modifier.padding(innerPadding)
                            )
                        }
                        showNodeMcuConfig -> {
                            NodeMcuConfigScreen(
                                uiState = uiState,
                                isEmbedded = false,
                                onBack = { showNodeMcuConfig = false },
                                onRemoteHotspotAction = viewModel::triggerHotspotAction,
                                onRemoteSetLdrThresholds = viewModel::triggerSetLdrThresholds,
                                onSimulateUpsAlert = viewModel::simulateUpsAlert,
                                modifier = Modifier.padding(innerPadding)
                            )
                        }
                        else -> {
                            DashboardScreen(
                                uiState = uiState,
                                onPowerPress = viewModel::triggerPowerPulse,
                                onRestartPress = viewModel::triggerRestart,
                                onForceShutdown = viewModel::triggerForceShutdown,
                                onSelectDuration = viewModel::selectDuration,
                                onSelectRestartDuration = viewModel::selectRestartDuration,
                                onSelectForceShutdownDuration = viewModel::selectForceShutdownDuration,
                                onToggleSafetyConfirm = viewModel::setSafetyConfirm,
                                onToggleUpsAlerts = { enabled ->
                                    if (enabled) requestNotificationPermissionIfNeeded()
                                    viewModel.setUpsAlertsEnabled(enabled)
                                },
                                onToggleAlertPowerOutage = viewModel::setAlertPowerOutageEnabled,
                                onToggleAlertBatteryLow = viewModel::setAlertBatteryLowEnabled,
                                onToggleAlertPcOff = viewModel::setAlertPcOffEnabled,
                                onToggleAutoShutdownLowBattery = viewModel::setAutoShutdownOnLowBattery,
                                onOpenBatterySettings = { openBatteryOptimizationSettings() },
                                onOpenFullScreenIntentSettings = { openFullScreenIntentSettings() },
                                onOpenOverlaySettings = { openOverlaySettings() },
                                onRefresh = viewModel::refreshState,
                                onOpenConfig = { showNodeMcuConfig = true },
                                onLogout = viewModel::logout,
                                modifier = Modifier.padding(innerPadding)
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onForeground()
    }

    override fun onStop() {
        // Keep the live WebSocket open across configuration changes (e.g. screen rotation).
        if (!isChangingConfigurations) {
            viewModel.onBackground()
        }
        super.onStop()
    }

    private fun requestLocalNetworkPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 37) {
            val permission = "android.permission.ACCESS_LOCAL_NETWORK"
            val granted = ContextCompat.checkSelfPermission(this, permission) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                localNetworkPermissionLauncher.launch(permission)
            }
        }
    }
}
