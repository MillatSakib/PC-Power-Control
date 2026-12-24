package com.kovence.powercontrol.data

import org.json.JSONArray
import org.json.JSONObject

enum class PcPowerState {
    ON, OFF, UNKNOWN;

    companion object {
        fun fromString(raw: String?): PcPowerState = when (raw?.uppercase()) {
            "ON" -> ON
            "OFF" -> OFF
            else -> UNKNOWN
        }
    }
}

enum class ConnectionStatus {
    CONNECTING,
    LIVE,
    RECONNECTING,
    OFFLINE
}

data class AuthSession(
    val token: String,
    val refreshToken: String,
    val sessionId: String,
    val sessionKeyHex: String,
    val username: String,
    val expiresAt: Long,
    val refreshExpiresAt: Long,
    val deviceId: String
)

data class UserPreferences(
    val pulseDurationMs: Int = 600,
    val restartDurationMs: Int = 600,
    val forceShutdownDurationMs: Int = 6000,
    val safetyConfirmEnabled: Boolean = false,
    val upsAlertsEnabled: Boolean = false,
    val alertPowerOutageEnabled: Boolean = true,
    val alertBatteryLowEnabled: Boolean = true,
    val alertPcOffEnabled: Boolean = true,
    val autoShutdownOnLowBattery: Boolean = true,
    val updatedAt: Long = 0L
) {
    companion object {
        fun fromJson(json: JSONObject): UserPreferences = UserPreferences(
            pulseDurationMs = json.optInt("pulseDurationMs", 600).coerceIn(500, 700),
            restartDurationMs = json.optInt("restartDurationMs", 600).coerceIn(500, 700),
            forceShutdownDurationMs = json.optInt("forceShutdownDurationMs", 6000).coerceIn(4000, 8000),
            safetyConfirmEnabled = json.optBoolean("safetyConfirmEnabled", false),
            upsAlertsEnabled = json.optBoolean("upsAlertsEnabled", false),
            alertPowerOutageEnabled = json.optBoolean("alertPowerOutageEnabled", true),
            alertBatteryLowEnabled = json.optBoolean("alertBatteryLowEnabled", true),
            alertPcOffEnabled = json.optBoolean("alertPcOffEnabled", true),
            autoShutdownOnLowBattery = json.optBoolean("autoShutdownOnLowBattery", true),
            updatedAt = json.optLong("updatedAt", 0L)
        )
    }
}

data class UpsAlert(
    val id: String,
    val event: String,
    val label: String,
    val detail: String,
    val pulseMs: Int? = null,
    val simulated: Boolean = false,
    val ts: Long = System.currentTimeMillis()
) {
    companion object {
        fun fromJson(json: JSONObject): UpsAlert = UpsAlert(
            id = json.optString("id", "u_${System.currentTimeMillis()}"),
            event = json.optString("event", "POWER_OUTAGE").uppercase(),
            label = json.optString("label", "Power Alert"),
            detail = json.optString("detail", "Check your PC and UPS immediately."),
            pulseMs = if (json.isNull("pulseMs")) null else json.optInt("pulseMs"),
            simulated = json.optBoolean("simulated", false),
            ts = json.optLong("ts", System.currentTimeMillis())
        )
    }
}

data class CommandRecord(
    val cmdId: String,
    val action: String,
    val durationMs: Int,
    val triggeredBy: String,
    val status: String,
    val createdAt: Long,
    val startedAt: Long?,
    val ackAt: Long?,
    val error: String?
) {
    companion object {
        fun fromJson(json: JSONObject): CommandRecord = CommandRecord(
            cmdId = json.optString("cmdId", ""),
            action = json.optString("action", "POWER_PULSE"),
            durationMs = json.optInt("durationMs", 600),
            triggeredBy = json.optString("triggeredBy", "admin"),
            status = json.optString("status", "unknown"),
            createdAt = json.optLong("createdAt", 0L),
            startedAt = if (json.isNull("startedAt")) null else json.optLong("startedAt"),
            ackAt = if (json.isNull("ackAt")) null else json.optLong("ackAt"),
            error = if (json.isNull("error")) null else json.optString("error").takeIf { it.isNotBlank() }
        )

        fun listFromJson(array: JSONArray?): List<CommandRecord> {
            if (array == null) return emptyList()
            return buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    add(fromJson(obj))
                }
            }
        }
    }
}

data class DeviceState(
    val deviceId: String = "pc-01",
    val online: Boolean = false,
    val pcState: PcPowerState = PcPowerState.UNKNOWN,
    val ldrRaw: Int? = null,
    val ldrOnThreshold: Int = 650,
    val ldrOffThreshold: Int = 450,
    val relayActive: Boolean = false,
    val ntpSynced: Boolean = false,
    val apActive: Boolean = false,
    val apSec: Int = 0,
    val autoShutdownEnabled: Boolean = true,
    val autoShutdownSec: Int = 0,
    val rssi: Int? = null,
    val uptimeSec: Long? = null,
    val freeHeap: Long? = null,
    val totalHeap: Long = 81_920L,
    val bootId: String? = null,
    val lastSeenAt: Long? = null,
    val lastTelemetryAt: Long? = null,
    val offlineReason: String? = "waiting_for_server",
    val cooldownRemainingMs: Long = 0L,
    val commandInProgress: Boolean = false,
    val relayMinDurationMs: Int = 500,
    val relayMaxDurationMs: Int = 700,
    val relayDefaultDurationMs: Int = 600,
    val forceShutdownMinMs: Int = 4000,
    val forceShutdownMaxMs: Int = 8000,
    val forceShutdownDefaultMs: Int = 6000,
    val lastCommand: CommandRecord? = null
) {
    companion object {
        fun fromJson(json: JSONObject): DeviceState = DeviceState(
            deviceId = json.optString("deviceId", "pc-01"),
            online = json.optBoolean("online", false),
            pcState = PcPowerState.fromString(json.optString("pcState", "UNKNOWN")),
            ldrRaw = if (json.isNull("ldrRaw")) null else json.optInt("ldrRaw"),
            ldrOnThreshold = json.optInt("ldrOnThreshold", 650),
            ldrOffThreshold = json.optInt("ldrOffThreshold", 450),
            relayActive = json.optBoolean("relayActive", false),
            ntpSynced = json.optBoolean("ntpSynced", false),
            apActive = json.optBoolean("apActive", false),
            apSec = json.optInt("apSec", 0).coerceAtLeast(0),
            autoShutdownEnabled = json.optBoolean("autoShutdownEnabled", true),
            autoShutdownSec = json.optInt("autoShutdownSec", 0).coerceAtLeast(0),
            rssi = if (json.isNull("rssi")) null else json.optInt("rssi"),
            uptimeSec = if (json.isNull("uptimeSec")) null else json.optLong("uptimeSec"),
            freeHeap = if (json.isNull("freeHeap")) null else json.optLong("freeHeap"),
            totalHeap = if (json.isNull("totalHeap")) 81_920L else json.optLong("totalHeap").coerceAtLeast(1L),
            bootId = if (json.isNull("bootId")) null else json.optString("bootId").takeIf { it.isNotBlank() },
            lastSeenAt = if (json.isNull("lastSeenAt")) null else json.optLong("lastSeenAt"),
            lastTelemetryAt = if (json.isNull("lastTelemetryAt")) null else json.optLong("lastTelemetryAt"),
            offlineReason = if (json.isNull("offlineReason")) null else json.optString("offlineReason").takeIf { it.isNotBlank() },
            cooldownRemainingMs = json.optLong("cooldownRemainingMs", 0L).coerceAtLeast(0L),
            commandInProgress = json.optBoolean("commandInProgress", false),
            relayMinDurationMs = json.optInt("relayMinDurationMs", 500).coerceIn(500, 700),
            relayMaxDurationMs = json.optInt("relayMaxDurationMs", 700).coerceIn(500, 700),
            relayDefaultDurationMs = json.optInt("relayDefaultDurationMs", 600).coerceIn(500, 700),
            forceShutdownMinMs = json.optInt("forceShutdownMinMs", 4000).coerceIn(4000, 8000),
            forceShutdownMaxMs = json.optInt("forceShutdownMaxMs", 8000).coerceIn(4000, 8000),
            forceShutdownDefaultMs = json.optInt("forceShutdownDefaultMs", 6000).coerceIn(4000, 8000),
            lastCommand = json.optJSONObject("lastCommand")?.let { CommandRecord.fromJson(it) }
        )
    }
}

sealed class ApiResult<out T> {
    data class Success<T>(val data: T) : ApiResult<T>()
    data class Failure(
        val message: String,
        val code: String = "ERROR",
        val statusCode: Int = 0
    ) : ApiResult<Nothing>()
}
