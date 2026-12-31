package com.kovence.powercontrol.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kovence.powercontrol.BuildConfig
import com.kovence.powercontrol.data.ApiClient
import com.kovence.powercontrol.data.ApiResult
import com.kovence.powercontrol.data.AuthSession
import com.kovence.powercontrol.data.CommandRecord
import com.kovence.powercontrol.data.ConnectionStatus
import com.kovence.powercontrol.data.DeviceState
import com.kovence.powercontrol.data.PreferencesStore
import com.kovence.powercontrol.data.RealtimeClient
import com.kovence.powercontrol.data.SessionStore
import com.kovence.powercontrol.data.UserPreferences
import com.kovence.powercontrol.service.AlertDispatcher
import com.kovence.powercontrol.service.FcmTokenSync
import com.kovence.powercontrol.service.PowerMonitorService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

data class MainUiState(
    val isBootstrapping: Boolean = true,
    val session: AuthSession? = null,
    val isConfigured: Boolean = true,
    val configProblem: String? = null,
    val apiBaseUrlDisplay: String = "",
    val isLoggingIn: Boolean = false,
    val loginError: String? = null,
    val connectionStatus: ConnectionStatus = ConnectionStatus.OFFLINE,
    val deviceState: DeviceState = DeviceState(deviceId = BuildConfig.DEFAULT_DEVICE_ID),
    val commands: List<CommandRecord> = emptyList(),
    val selectedDurationMs: Int = 600,
    val selectedRestartMs: Int = 600,
    val selectedForceShutdownMs: Int = 6000,
    val safetyConfirmEnabled: Boolean = false,
    val upsAlertsEnabled: Boolean = false,
    val alertPowerOutageEnabled: Boolean = true,
    val alertBatteryLowEnabled: Boolean = true,
    val alertPcOffEnabled: Boolean = true,
    val autoShutdownOnLowBattery: Boolean = true,
    val isSendingPower: Boolean = false,
    val isSendingHotspot: Boolean = false,
    val isSendingLdr: Boolean = false,
    val isRefreshing: Boolean = false,
    val hasLoadedState: Boolean = false,
    val cooldownRemainingMs: Long = 0L,
    val bannerMessage: String? = null,
    val bannerIsError: Boolean = false
) {
    val canTriggerPower: Boolean
        get() = session != null &&
            connectionStatus == ConnectionStatus.LIVE &&
            deviceState.online &&
            !deviceState.bootId.isNullOrBlank() &&
            !isSendingPower &&
            !deviceState.commandInProgress &&
            !deviceState.relayActive &&
            cooldownRemainingMs <= 0L
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val apiClient = ApiClient()
    private val sessionStore = SessionStore(application.applicationContext)
    private val preferencesStore = PreferencesStore(application.applicationContext)

    private val _uiState = MutableStateFlow(
        preferencesStore.load().let { cachedPrefs ->
            MainUiState(
                isConfigured = apiClient.isConfigured,
                configProblem = apiClient.configProblem,
                apiBaseUrlDisplay = apiClient.baseUrl,
                selectedDurationMs = cachedPrefs.pulseDurationMs,
                selectedRestartMs = cachedPrefs.restartDurationMs,
                selectedForceShutdownMs = cachedPrefs.forceShutdownDurationMs,
                safetyConfirmEnabled = cachedPrefs.safetyConfirmEnabled,
                upsAlertsEnabled = cachedPrefs.upsAlertsEnabled,
                alertPowerOutageEnabled = cachedPrefs.alertPowerOutageEnabled,
                alertBatteryLowEnabled = cachedPrefs.alertBatteryLowEnabled,
                alertPcOffEnabled = cachedPrefs.alertPcOffEnabled,
                autoShutdownOnLowBattery = cachedPrefs.autoShutdownOnLowBattery
            )
        }
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()
    private val toastedCommandIds = mutableSetOf<String>()

    private fun reportError(message: String) {
        _uiState.update { it.copy(bannerMessage = message, bannerIsError = true) }
        _toastEvents.tryEmit(message)
    }

    private var cooldownJob: Job? = null
    private val refreshMutex = Mutex()
    private var lastRefreshedAtMs: Long = 0L

    private val realtimeClient: RealtimeClient = RealtimeClient(
        apiClient = apiClient,
        scope = viewModelScope,
        onConnectionChanged = { status ->
            _uiState.update { it.copy(connectionStatus = status) }
        },
        onStateSnapshot = { state, commands ->
            applyDeviceState(state, commands)
        },
        onCommandUpdated = { command ->
            applyCommandUpdate(command)
        },
        onPreferencesUpdated = { preferences ->
            applyPreferences(preferences)
        },
        onUpsAlert = { alert ->
            AlertDispatcher.dispatch(getApplication(), alert)
        },
        onSessionExpired = {
            viewModelScope.launch {
                val refreshed = tryRefreshSession(force = true)
                if (refreshed != null) {
                    realtimeClient.start(refreshed)
                    refreshStateInternal(allowRefresh = false)
                }
            }
        }
    )

    init {
        val saved = sessionStore.load()
        if (saved != null && apiClient.isConfigured) {
            _uiState.update {
                it.copy(
                    isBootstrapping = false,
                    session = saved,
                    deviceState = it.deviceState.copy(deviceId = saved.deviceId)
                )
            }
            // Immediately rotate refresh JWT on app open so 30-day rolling inactivity window resets.
            PowerMonitorService.sync(getApplication(), _uiState.value.upsAlertsEnabled)
            resumeWithRefresh()
        } else {
            _uiState.update { it.copy(isBootstrapping = false) }
        }
    }

    fun onForeground() {
        val session = _uiState.value.session ?: return
        if (!apiClient.isConfigured) return
        PowerMonitorService.sync(getApplication(), _uiState.value.upsAlertsEnabled)
        FcmTokenSync.syncToken(getApplication(), apiClient, session, viewModelScope)
        val shouldRefresh = System.currentTimeMillis() - lastRefreshedAtMs > 5 * 60_000L
        if (shouldRefresh) {
            resumeWithRefresh()
        } else {
            realtimeClient.start(session)
        }
    }

    private fun resumeWithRefresh() {
        viewModelScope.launch {
            val active = tryRefreshSession(force = false) ?: _uiState.value.session ?: return@launch
            realtimeClient.start(active)
            refreshStateInternal(allowRefresh = false)
        }
    }

    /**
     * Rotates the 30-day refresh JWT and access JWT transparently.
     * Only clears saved session when the server explicitly rejects refresh with HTTP 401.
     */
    private suspend fun tryRefreshSession(force: Boolean): AuthSession? = refreshMutex.withLock {
        val current = _uiState.value.session ?: return@withLock null
        val now = System.currentTimeMillis()
        // Avoid duplicate concurrent rotations if another coroutine refreshed moments ago.
        if (!force && now - lastRefreshedAtMs < 30_000L && lastRefreshedAtMs > 0L) {
            return@withLock current
        }

        return@withLock when (val result = apiClient.refreshSession(current.refreshToken, current.username)) {
            is ApiResult.Success -> {
                val updated = result.data
                sessionStore.save(updated)
                lastRefreshedAtMs = System.currentTimeMillis()
                _uiState.update {
                    it.copy(
                        session = updated,
                        deviceState = it.deviceState.copy(deviceId = updated.deviceId)
                    )
                }
                updated
            }
            is ApiResult.Failure -> {
                if (result.statusCode == 401) {
                    handleSessionExpired(result.message)
                    null
                } else {
                    // Transient network failure -> keep persisted session intact.
                    reportError(result.message)
                    null
                }
            }
        }
    }

    fun onBackground() {
        realtimeClient.stop()
    }

    fun login(username: String, password: String) {
        if (_uiState.value.isLoggingIn) return
        if (username.isBlank() || password.isEmpty()) {
            _uiState.update { it.copy(loginError = "Enter both username and password.") }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoggingIn = true, loginError = null) }
            when (val result = apiClient.login(username, password)) {
                is ApiResult.Failure -> {
                    _uiState.update {
                        it.copy(isLoggingIn = false, loginError = result.message)
                    }
                }
                is ApiResult.Success -> {
                    val session = result.data
                    sessionStore.save(session)
                    lastRefreshedAtMs = System.currentTimeMillis()
                    PowerMonitorService.sync(getApplication(), _uiState.value.upsAlertsEnabled)
                    FcmTokenSync.syncToken(getApplication(), apiClient, session, viewModelScope, force = true)
                    _uiState.update {
                        it.copy(
                            isLoggingIn = false,
                            session = session,
                            loginError = null,
                            bannerMessage = null,
                            deviceState = it.deviceState.copy(deviceId = session.deviceId)
                        )
                    }
                    startSessionSync(session)
                }
            }
        }
    }

    fun logout() {
        val session = _uiState.value.session ?: return
        realtimeClient.stop()
        cooldownJob?.cancel()
        FcmTokenSync.unregisterToken(getApplication(), apiClient, session, viewModelScope)
        sessionStore.clear()
        preferencesStore.clear()
        PowerMonitorService.stop(getApplication())

        viewModelScope.launch {
            apiClient.logout(session)
        }

        _uiState.update {
            MainUiState(
                isBootstrapping = false,
                isConfigured = apiClient.isConfigured,
                configProblem = apiClient.configProblem,
                apiBaseUrlDisplay = apiClient.baseUrl
            )
        }
    }

    fun refreshState() {
        if (_uiState.value.session == null || _uiState.value.isRefreshing) return
        viewModelScope.launch {
            refreshStateInternal(allowRefresh = true)
        }
    }

    private suspend fun refreshStateInternal(allowRefresh: Boolean) {
        val session = _uiState.value.session ?: return
        _uiState.update { it.copy(isRefreshing = true) }
        when (val result = apiClient.fetchState(session)) {
            is ApiResult.Failure -> {
                if (result.statusCode == 401 && allowRefresh) {
                    val refreshed = tryRefreshSession(force = true)
                    if (refreshed != null) {
                        realtimeClient.start(refreshed, forceReconnect = true)
                        refreshStateInternal(allowRefresh = false)
                    } else {
                        _uiState.update { it.copy(isRefreshing = false) }
                    }
                } else if (result.statusCode == 401) {
                    handleSessionExpired(result.message)
                } else {
                    _uiState.update { it.copy(isRefreshing = false) }
                    reportError(result.message)
                }
            }
            is ApiResult.Success -> {
                _uiState.update { it.copy(isRefreshing = false) }
                applyDeviceState(result.data.state, result.data.commands)
                result.data.preferences?.let { applyPreferences(it) }
            }
        }
    }

    private fun snapshotCurrentPreferences(state: MainUiState = _uiState.value): UserPreferences {
        return UserPreferences(
            pulseDurationMs = state.selectedDurationMs,
            restartDurationMs = state.selectedRestartMs,
            forceShutdownDurationMs = state.selectedForceShutdownMs,
            safetyConfirmEnabled = state.safetyConfirmEnabled,
            upsAlertsEnabled = state.upsAlertsEnabled,
            alertPowerOutageEnabled = state.alertPowerOutageEnabled,
            alertBatteryLowEnabled = state.alertBatteryLowEnabled,
            alertPcOffEnabled = state.alertPcOffEnabled,
            autoShutdownOnLowBattery = state.autoShutdownOnLowBattery,
            updatedAt = System.currentTimeMillis()
        )
    }

    fun selectDuration(durationMs: Int) {
        val clamped = durationMs.coerceIn(500, 700)
        val previous = snapshotCurrentPreferences()
        val next = previous.copy(pulseDurationMs = clamped)
        preferencesStore.save(next)
        _uiState.update { it.copy(selectedDurationMs = clamped) }
        persistPreferencesToServer(previous = previous, pulseDurationMs = clamped)
    }

    fun selectRestartDuration(durationMs: Int) {
        val clamped = durationMs.coerceIn(500, 700)
        val previous = snapshotCurrentPreferences()
        val next = previous.copy(restartDurationMs = clamped)
        preferencesStore.save(next)
        _uiState.update { it.copy(selectedRestartMs = clamped) }
        persistPreferencesToServer(previous = previous, restartDurationMs = clamped)
    }

    fun selectForceShutdownDuration(durationMs: Int) {
        val clamped = durationMs.coerceIn(4000, 8000)
        val previous = snapshotCurrentPreferences()
        val next = previous.copy(forceShutdownDurationMs = clamped)
        preferencesStore.save(next)
        _uiState.update { it.copy(selectedForceShutdownMs = clamped) }
        persistPreferencesToServer(previous = previous, forceShutdownDurationMs = clamped)
    }

    fun setSafetyConfirm(enabled: Boolean) {
        val previous = snapshotCurrentPreferences()
        val next = previous.copy(safetyConfirmEnabled = enabled)
        preferencesStore.save(next)
        _uiState.update { it.copy(safetyConfirmEnabled = enabled) }
        persistPreferencesToServer(previous = previous, safetyConfirmEnabled = enabled)
    }

    fun setUpsAlertsEnabled(enabled: Boolean) {
        val current = _uiState.value
        val previous = snapshotCurrentPreferences(current)
        // Turning master switch ON resets all sub-options to ON by default; user can customize afterward.
        val next = if (enabled) {
            previous.copy(
                upsAlertsEnabled = true,
                alertPowerOutageEnabled = true,
                alertBatteryLowEnabled = true,
                alertPcOffEnabled = true,
                autoShutdownOnLowBattery = true
            )
        } else {
            previous.copy(upsAlertsEnabled = false)
        }
        preferencesStore.save(next)
        _uiState.update {
            it.copy(
                upsAlertsEnabled = next.upsAlertsEnabled,
                alertPowerOutageEnabled = next.alertPowerOutageEnabled,
                alertBatteryLowEnabled = next.alertBatteryLowEnabled,
                alertPcOffEnabled = next.alertPcOffEnabled,
                autoShutdownOnLowBattery = next.autoShutdownOnLowBattery
            )
        }
        PowerMonitorService.sync(getApplication(), current.session != null && enabled)
        persistPreferencesToServer(
            previous = previous,
            upsAlertsEnabled = enabled,
            alertPowerOutageEnabled = if (enabled) true else null,
            alertBatteryLowEnabled = if (enabled) true else null,
            alertPcOffEnabled = if (enabled) true else null,
            autoShutdownOnLowBattery = if (enabled) true else null
        )
    }

    fun setAlertPowerOutageEnabled(enabled: Boolean) {
        val previous = snapshotCurrentPreferences()
        preferencesStore.save(previous.copy(alertPowerOutageEnabled = enabled))
        _uiState.update { it.copy(alertPowerOutageEnabled = enabled) }
        persistPreferencesToServer(previous = previous, alertPowerOutageEnabled = enabled)
    }

    fun setAlertBatteryLowEnabled(enabled: Boolean) {
        val previous = snapshotCurrentPreferences()
        preferencesStore.save(previous.copy(alertBatteryLowEnabled = enabled))
        _uiState.update { it.copy(alertBatteryLowEnabled = enabled) }
        persistPreferencesToServer(previous = previous, alertBatteryLowEnabled = enabled)
    }

    fun setAlertPcOffEnabled(enabled: Boolean) {
        val previous = snapshotCurrentPreferences()
        preferencesStore.save(previous.copy(alertPcOffEnabled = enabled))
        _uiState.update { it.copy(alertPcOffEnabled = enabled) }
        persistPreferencesToServer(previous = previous, alertPcOffEnabled = enabled)
    }

    fun setAutoShutdownOnLowBattery(enabled: Boolean) {
        val previous = snapshotCurrentPreferences()
        preferencesStore.save(previous.copy(autoShutdownOnLowBattery = enabled))
        _uiState.update { it.copy(autoShutdownOnLowBattery = enabled) }
        persistPreferencesToServer(previous = previous, autoShutdownOnLowBattery = enabled)
    }

    private fun applyPreferences(preferences: UserPreferences) {
        preferencesStore.save(preferences)
        val hasSession = _uiState.value.session != null
        _uiState.update {
            it.copy(
                selectedDurationMs = preferences.pulseDurationMs,
                selectedRestartMs = preferences.restartDurationMs,
                selectedForceShutdownMs = preferences.forceShutdownDurationMs,
                safetyConfirmEnabled = preferences.safetyConfirmEnabled,
                upsAlertsEnabled = preferences.upsAlertsEnabled,
                alertPowerOutageEnabled = preferences.alertPowerOutageEnabled,
                alertBatteryLowEnabled = preferences.alertBatteryLowEnabled,
                alertPcOffEnabled = preferences.alertPcOffEnabled,
                autoShutdownOnLowBattery = preferences.autoShutdownOnLowBattery
            )
        }
        PowerMonitorService.sync(getApplication(), hasSession && preferences.upsAlertsEnabled)
    }

    private fun persistPreferencesToServer(
        previous: UserPreferences,
        pulseDurationMs: Int? = null,
        restartDurationMs: Int? = null,
        forceShutdownDurationMs: Int? = null,
        safetyConfirmEnabled: Boolean? = null,
        upsAlertsEnabled: Boolean? = null,
        alertPowerOutageEnabled: Boolean? = null,
        alertBatteryLowEnabled: Boolean? = null,
        alertPcOffEnabled: Boolean? = null,
        autoShutdownOnLowBattery: Boolean? = null,
        allowRefresh: Boolean = true
    ) {
        val session = _uiState.value.session ?: return
        viewModelScope.launch {
            when (
                val result = apiClient.updatePreferences(
                    session = session,
                    pulseDurationMs = pulseDurationMs,
                    restartDurationMs = restartDurationMs,
                    forceShutdownDurationMs = forceShutdownDurationMs,
                    safetyConfirmEnabled = safetyConfirmEnabled,
                    upsAlertsEnabled = upsAlertsEnabled,
                    alertPowerOutageEnabled = alertPowerOutageEnabled,
                    alertBatteryLowEnabled = alertBatteryLowEnabled,
                    alertPcOffEnabled = alertPcOffEnabled,
                    autoShutdownOnLowBattery = autoShutdownOnLowBattery
                )
            ) {
                is ApiResult.Success -> applyPreferences(result.data)
                is ApiResult.Failure -> {
                    if (result.statusCode == 401 && allowRefresh) {
                        val refreshed = tryRefreshSession(force = true)
                        if (refreshed != null) {
                            persistPreferencesToServer(
                                previous = previous,
                                pulseDurationMs = pulseDurationMs,
                                restartDurationMs = restartDurationMs,
                                forceShutdownDurationMs = forceShutdownDurationMs,
                                safetyConfirmEnabled = safetyConfirmEnabled,
                                upsAlertsEnabled = upsAlertsEnabled,
                                alertPowerOutageEnabled = alertPowerOutageEnabled,
                                alertBatteryLowEnabled = alertBatteryLowEnabled,
                                alertPcOffEnabled = alertPcOffEnabled,
                                autoShutdownOnLowBattery = autoShutdownOnLowBattery,
                                allowRefresh = false
                            )
                        }
                    } else if (result.statusCode != 401) {
                        // Revert UI back to last confirmed state so unsaved changes never appear applied.
                        applyPreferences(previous)
                        reportError(result.message)
                    }
                }
            }
        }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(bannerMessage = null, bannerIsError = false) }
    }

    fun triggerPowerPulse() {
        val current = _uiState.value
        val session = current.session ?: return
        if (!current.canTriggerPower) return

        // Fresh idempotency key per intentional button click -> guarantees at most one execution.
        val idempotencyKey = "and_${UUID.randomUUID()}"
        val durationMs = current.selectedDurationMs

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSendingPower = true,
                    bannerMessage = "Sending encrypted command...",
                    bannerIsError = false
                )
            }

            val result = apiClient.triggerPowerPulse(session, idempotencyKey, durationMs)
            val finalResult = if (result is ApiResult.Failure && result.statusCode == 401) {
                val refreshed = tryRefreshSession(force = true)
                if (refreshed != null) {
                    realtimeClient.start(refreshed, forceReconnect = true)
                    apiClient.triggerPowerPulse(refreshed, idempotencyKey, durationMs)
                } else {
                    _uiState.update { it.copy(isSendingPower = false) }
                    return@launch
                }
            } else {
                result
            }

            when (finalResult) {
                is ApiResult.Failure -> {
                    if (finalResult.statusCode == 401) {
                        handleSessionExpired(finalResult.message)
                    } else {
                        _uiState.update { it.copy(isSendingPower = false) }
                        reportError(finalResult.message)
                        if (finalResult.statusCode == 503 || finalResult.statusCode == 409) {
                            refreshState()
                        }
                    }
                }
                is ApiResult.Success -> {
                    if (finalResult.data.deduplicated) {
                        _toastEvents.tryEmit("Duplicate click prevented.")
                    }
                    _uiState.update { it.copy(isSendingPower = false, bannerMessage = null, bannerIsError = false) }
                    applyCommandUpdate(finalResult.data.command)
                    applyDeviceState(finalResult.data.state, null)
                }
            }
        }
    }

    fun triggerRestart() {
        val current = _uiState.value
        val session = current.session ?: return
        if (!current.canTriggerPower) return

        val idempotencyKey = "and_rst_${UUID.randomUUID()}"
        val durationMs = current.selectedRestartMs

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSendingPower = true,
                    bannerMessage = "Sending restart command (${durationMs} ms)...",
                    bannerIsError = false
                )
            }

            val result = apiClient.triggerRestart(session, idempotencyKey, durationMs)
            val finalResult = if (result is ApiResult.Failure && result.statusCode == 401) {
                val refreshed = tryRefreshSession(force = true)
                if (refreshed != null) {
                    realtimeClient.start(refreshed, forceReconnect = true)
                    apiClient.triggerRestart(refreshed, idempotencyKey, durationMs)
                } else {
                    _uiState.update { it.copy(isSendingPower = false) }
                    return@launch
                }
            } else {
                result
            }

            when (finalResult) {
                is ApiResult.Failure -> {
                    if (finalResult.statusCode == 401) {
                        handleSessionExpired(finalResult.message)
                    } else {
                        _uiState.update { it.copy(isSendingPower = false) }
                        reportError(finalResult.message)
                        if (finalResult.statusCode == 503 || finalResult.statusCode == 409) {
                            refreshState()
                        }
                    }
                }
                is ApiResult.Success -> {
                    if (finalResult.data.deduplicated) {
                        _toastEvents.tryEmit("Duplicate restart prevented.")
                    }
                    _uiState.update { it.copy(isSendingPower = false, bannerMessage = null, bannerIsError = false) }
                    applyCommandUpdate(finalResult.data.command)
                    applyDeviceState(finalResult.data.state, null)
                }
            }
        }
    }

    fun simulateUpsAlert(event: String) {
        val current = _uiState.value
        val session = current.session ?: return
        viewModelScope.launch {
            when (val result = apiClient.simulateUpsAlert(session, event)) {
                is ApiResult.Success -> {
                    AlertDispatcher.dispatch(getApplication(), result.data)
                    _toastEvents.tryEmit("Test alert call triggered (${result.data.label})")
                }
                is ApiResult.Failure -> {
                    if (result.statusCode == 401) {
                        handleSessionExpired(result.message)
                    } else {
                        _toastEvents.tryEmit(result.message)
                    }
                }
            }
        }
    }

    fun triggerForceShutdown() {
        val current = _uiState.value
        val session = current.session ?: return
        if (!current.canTriggerPower) return

        val idempotencyKey = "and_fs_${UUID.randomUUID()}"
        val durationMs = current.selectedForceShutdownMs
        val durationSec = durationMs / 1000

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSendingPower = true,
                    bannerMessage = "Sending force shutdown command (${durationSec}s)...",
                    bannerIsError = false
                )
            }

            val result = apiClient.triggerForceShutdown(session, idempotencyKey, durationMs)
            val finalResult = if (result is ApiResult.Failure && result.statusCode == 401) {
                val refreshed = tryRefreshSession(force = true)
                if (refreshed != null) {
                    realtimeClient.start(refreshed, forceReconnect = true)
                    apiClient.triggerForceShutdown(refreshed, idempotencyKey, durationMs)
                } else {
                    _uiState.update { it.copy(isSendingPower = false) }
                    return@launch
                }
            } else {
                result
            }

            when (finalResult) {
                is ApiResult.Failure -> {
                    if (finalResult.statusCode == 401) {
                        handleSessionExpired(finalResult.message)
                    } else {
                        _uiState.update { it.copy(isSendingPower = false) }
                        reportError(finalResult.message)
                        if (finalResult.statusCode == 503 || finalResult.statusCode == 409) {
                            refreshState()
                        }
                    }
                }
                is ApiResult.Success -> {
                    if (finalResult.data.deduplicated) {
                        _toastEvents.tryEmit("Duplicate force shutdown prevented.")
                    }
                    _uiState.update { it.copy(isSendingPower = false, bannerMessage = null, bannerIsError = false) }
                    applyCommandUpdate(finalResult.data.command)
                    applyDeviceState(finalResult.data.state, null)
                }
            }
        }
    }

    fun triggerHotspotAction(action: String) {
        val current = _uiState.value
        val session = current.session ?: return
        if (current.isSendingHotspot || !current.deviceState.online) return

        val idempotencyKey = "and_ap_${UUID.randomUUID()}"
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSendingHotspot = true,
                    bannerMessage = when (action) {
                        "ENABLE_AP" -> "Enabling Controller hotspot..."
                        "RESET_AP" -> "Resetting hotspot credentials..."
                        else -> "Turning hotspot off..."
                    },
                    bannerIsError = false
                )
            }
            val result = apiClient.triggerHotspotAction(session, idempotencyKey, action)
            val finalResult = if (result is ApiResult.Failure && result.statusCode == 401) {
                val refreshed = tryRefreshSession(force = true)
                if (refreshed != null) {
                    realtimeClient.start(refreshed)
                    apiClient.triggerHotspotAction(refreshed, idempotencyKey, action)
                } else {
                    _uiState.update { it.copy(isSendingHotspot = false) }
                    return@launch
                }
            } else {
                result
            }
            when (finalResult) {
                is ApiResult.Failure -> {
                    if (finalResult.statusCode == 401) {
                        handleSessionExpired(finalResult.message)
                    } else {
                        _uiState.update { it.copy(isSendingHotspot = false) }
                        reportError(finalResult.message)
                    }
                }
                is ApiResult.Success -> {
                    _uiState.update { it.copy(isSendingHotspot = false) }
                    applyCommandUpdate(finalResult.data.command)
                    applyDeviceState(finalResult.data.state, null)
                }
            }
        }
    }

    fun triggerSetLdrThresholds(onThreshold: Int?, offThreshold: Int?, reset: Boolean = false) {
        val current = _uiState.value
        val session = current.session ?: return
        if (current.isSendingLdr || !current.deviceState.online) return

        if (!reset) {
            if (onThreshold == null || offThreshold == null || offThreshold < 0 || onThreshold > 1023 || offThreshold >= onThreshold) {
                reportError("Invalid range: require 0 <= OFF < ON <= 1023.")
                return
            }
        }

        val idempotencyKey = "and_ldr_${UUID.randomUUID()}"
        viewModelScope.launch {
            _uiState.update { it.copy(isSendingLdr = true) }
            val result = apiClient.triggerSetLdrThresholds(session, idempotencyKey, onThreshold, offThreshold, reset)
            val finalResult = if (result is ApiResult.Failure && result.statusCode == 401) {
                val refreshed = tryRefreshSession(force = true)
                if (refreshed != null) {
                    realtimeClient.start(refreshed)
                    apiClient.triggerSetLdrThresholds(refreshed, idempotencyKey, onThreshold, offThreshold, reset)
                } else {
                    _uiState.update { it.copy(isSendingLdr = false) }
                    return@launch
                }
            } else {
                result
            }
            when (finalResult) {
                is ApiResult.Failure -> {
                    if (finalResult.statusCode == 401) {
                        handleSessionExpired(finalResult.message)
                    } else {
                        _uiState.update { it.copy(isSendingLdr = false) }
                        reportError(finalResult.message)
                    }
                }
                is ApiResult.Success -> {
                    _uiState.update { it.copy(isSendingLdr = false) }
                    applyCommandUpdate(finalResult.data.command)
                    applyDeviceState(finalResult.data.state, null)
                }
            }
        }
    }

    private fun startSessionSync(session: AuthSession) {
        realtimeClient.start(session)
        refreshState()
    }

    private fun applyDeviceState(state: DeviceState, commands: List<CommandRecord>?) {
        _uiState.update { prev ->
            prev.copy(
                deviceState = state,
                commands = commands ?: prev.commands,
                hasLoadedState = true,
                cooldownRemainingMs = state.cooldownRemainingMs
            )
        }
        startCooldownTicker(state.cooldownRemainingMs)
    }

    private fun applyCommandUpdate(record: CommandRecord) {
        val isForceShutdown = record.action == "FORCE_SHUTDOWN"
        val isRestart = record.action == "RESTART"
        val isApAction = record.action == "ENABLE_AP" || record.action == "RESET_AP" || record.action == "DISABLE_AP"
        val isLdrAction = record.action == "SET_LDR_THRESHOLDS"
        val durationLabel = if (isForceShutdown) "${record.durationMs / 1000}s" else "${record.durationMs} ms"
        if (isForceShutdown && record.status == "completed" && record.cmdId.isNotBlank() &&
            synchronized(toastedCommandIds) { toastedCommandIds.add(record.cmdId) }
        ) {
            _toastEvents.tryEmit("Force shutdown completed ($durationLabel)")
        } else if (isRestart && record.status == "completed" && record.cmdId.isNotBlank() &&
            synchronized(toastedCommandIds) { toastedCommandIds.add(record.cmdId) }
        ) {
            _toastEvents.tryEmit("Restart pulse completed ($durationLabel)")
        } else if (isLdrAction && record.status == "completed" && record.cmdId.isNotBlank() &&
            synchronized(toastedCommandIds) { toastedCommandIds.add(record.cmdId) }
        ) {
            _toastEvents.tryEmit(
                if (record.durationMs == 0) "Light sensor reset to default (100 / 50)"
                else "Light sensor thresholds saved to Controller EEPROM"
            )
        } else if (isApAction && record.status == "completed" && record.cmdId.isNotBlank() &&
            synchronized(toastedCommandIds) { toastedCommandIds.add(record.cmdId) }
        ) {
            val toastText = when (record.action) {
                "ENABLE_AP" -> "Controller hotspot enabled (10 min)"
                "RESET_AP" -> "Hotspot reset to default credentials"
                else -> "Controller hotspot turned off"
            }
            _toastEvents.tryEmit(toastText)
        } else if (record.action == "POWER_PULSE" && record.status == "completed" && record.cmdId.isNotBlank() &&
            synchronized(toastedCommandIds) { toastedCommandIds.add(record.cmdId) }
        ) {
            _toastEvents.tryEmit("Power pulse completed ($durationLabel)")
        } else if (record.status == "duplicate" && record.cmdId.isNotBlank() &&
            synchronized(toastedCommandIds) { toastedCommandIds.add("${record.cmdId}_dup") }
        ) {
            _toastEvents.tryEmit("Duplicate command blocked by Controller.")
        } else if (record.status in setOf("expired", "rejected", "busy", "timeout", "failed") &&
            record.cmdId.isNotBlank() &&
            synchronized(toastedCommandIds) { toastedCommandIds.add("${record.cmdId}_${record.status}") }
        ) {
            _toastEvents.tryEmit(record.error ?: "Command ${record.status}.")
        }

        _uiState.update { prev ->
            val updatedList = prev.commands.toMutableList()
            val idx = updatedList.indexOfFirst { it.cmdId == record.cmdId }
            if (idx >= 0) {
                updatedList[idx] = record
            } else {
                updatedList.add(0, record)
            }

            val banner = when (record.status) {
                "relay_active" -> Pair(
                    when {
                        isForceShutdown -> "Force shutdown active — holding switch ($durationLabel)"
                        isRestart -> "Restart active — pulsing reset switch ($durationLabel)"
                        else -> "Relay active — pressing PC power button ($durationLabel)"
                    },
                    false
                )
                "completed" -> Pair(
                    when (record.action) {
                        "ENABLE_AP" -> "Controller hotspot enabled for 10 min."
                        "RESET_AP" -> "Hotspot reset to factory default credentials."
                        "DISABLE_AP" -> "Controller hotspot turned off."
                        "FORCE_SHUTDOWN" -> "Force shutdown pulse completed ($durationLabel)."
                        "RESTART" -> "Restart pulse completed ($durationLabel)."
                        else -> "Power button pulse completed ($durationLabel)."
                    },
                    false
                )
                "duplicate" -> Pair("Duplicate command blocked by Controller.", false)
                "expired" -> Pair(record.error ?: "Command expired before delivery.", true)
                "rejected", "busy", "timeout", "failed" -> Pair(record.error ?: "Command ${record.status}.", true)
                else -> Pair(prev.bannerMessage, prev.bannerIsError)
            }

            prev.copy(
                commands = updatedList.take(20),
                deviceState = prev.deviceState.copy(lastCommand = record),
                bannerMessage = banner.first,
                bannerIsError = banner.second
            )
        }
    }

    private fun startCooldownTicker(initialMs: Long) {
        if (initialMs <= 0L) {
            if (cooldownJob != null) {
                cooldownJob?.cancel()
                cooldownJob = null
            }
            if (_uiState.value.cooldownRemainingMs != 0L) {
                _uiState.update { it.copy(cooldownRemainingMs = 0L) }
            }
            return
        }

        cooldownJob?.cancel()
        val endAt = System.currentTimeMillis() + initialMs
        cooldownJob = viewModelScope.launch {
            while (isActive) {
                val remaining = (endAt - System.currentTimeMillis()).coerceAtLeast(0L)
                _uiState.update { it.copy(cooldownRemainingMs = remaining) }
                if (remaining <= 0L) break
                delay(200L)
            }
        }
    }

    private fun handleSessionExpired(message: String) {
        realtimeClient.stop()
        cooldownJob?.cancel()
        sessionStore.clear()
        preferencesStore.clear()
        PowerMonitorService.stop(getApplication())
        _uiState.update {
            MainUiState(
                isBootstrapping = false,
                isConfigured = apiClient.isConfigured,
                configProblem = apiClient.configProblem,
                apiBaseUrlDisplay = apiClient.baseUrl,
                loginError = message
            )
        }
    }

    override fun onCleared() {
        realtimeClient.stop()
        cooldownJob?.cancel()
        super.onCleared()
    }
}
