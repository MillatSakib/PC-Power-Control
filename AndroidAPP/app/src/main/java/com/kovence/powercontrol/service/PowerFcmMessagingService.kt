package com.kovence.powercontrol.service

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.kovence.powercontrol.crypto.EnvelopeCrypto
import com.kovence.powercontrol.data.ApiClient
import com.kovence.powercontrol.data.PreferencesStore
import com.kovence.powercontrol.data.SessionStore
import com.kovence.powercontrol.data.UpsAlert
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Receives high-priority AES-256-GCM encrypted FCM wake-up data messages.
 * Wakes the background PowerMonitorService and dispatches IncomingAlertActivity
 * through AlertDispatcher (sharing the same dedup ID set as the WebSocket).
 */
class PowerFcmMessagingService : FirebaseMessagingService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        FcmTokenSync.saveToken(applicationContext, token)
        val session = SessionStore(applicationContext).load() ?: return
        val apiClient = ApiClient()
        if (!apiClient.isConfigured) return
        serviceScope.launch {
            FcmTokenSync.uploadTokenIfNeeded(applicationContext, apiClient, session, token, force = true)
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val rawEnvelope = message.data["env"] ?: return
        val apiClient = ApiClient()
        if (!apiClient.isConfigured) return

        val decrypted = try {
            EnvelopeCrypto.decrypt(
                envelope = JSONObject(rawEnvelope),
                key = apiClient.appKeyBytes(),
                expectedKeyId = apiClient.appKeyId,
                aad = EnvelopeCrypto.buildFcmAad()
            )
        } catch (_: Exception) {
            return
        }

        if (decrypted.optString("type") != "ups_alert") return
        val alertJson = decrypted.optJSONObject("alert") ?: return
        val alert = UpsAlert.fromJson(alertJson)

        val session = SessionStore(applicationContext).load() ?: return
        val prefs = PreferencesStore(applicationContext).load()
        val allowed = if (alert.simulated) {
            true
        } else if (!prefs.upsAlertsEnabled) {
            false
        } else {
            when (alert.event) {
                "POWER_OUTAGE" -> prefs.alertPowerOutageEnabled
                "BATTERY_LOW" -> prefs.alertBatteryLowEnabled
                "PC_OFF" -> prefs.alertPcOffEnabled
                else -> true
            }
        }
        if (!allowed) return

        // Revive the persistent self-hosted WebSocket monitor if the OS killed it.
        if (session.sessionId.isNotBlank() && prefs.upsAlertsEnabled) {
            PowerMonitorService.sync(applicationContext, true)
        }
        AlertDispatcher.dispatch(applicationContext, alert)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
