package com.kovence.powercontrol.data

import com.kovence.powercontrol.BuildConfig
import com.kovence.powercontrol.crypto.EnvelopeCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class StatePayload(
    val state: DeviceState,
    val commands: List<CommandRecord>,
    val preferences: UserPreferences? = null
)

data class PowerTriggerResult(
    val deduplicated: Boolean,
    val command: CommandRecord,
    val state: DeviceState
)

class ApiClient(
    val baseUrl: String = BuildConfig.API_BASE_URL.trimEnd('/'),
    val appKeyHex: String = BuildConfig.APP_PAYLOAD_KEY_HEX.trim().lowercase(),
    val appKeyId: String = BuildConfig.APP_KEY_ID.trim()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    val isConfigured: Boolean
        get() = configProblem == null

    val configProblem: String?
        get() = when {
            baseUrl.isBlank() -> "API_BASE_URL is not configured. Set it in AndroidAPP/.env or OS environment variables."
            !baseUrl.startsWith("http://") && !baseUrl.startsWith("https://") ->
                "API_BASE_URL must start with http:// or https://"
            !EnvelopeCrypto.isValidHexKey(appKeyHex) ->
                "APP_PAYLOAD_KEY_HEX must be a valid 64-char hex string matching Backend/.env."
            else -> null
        }

    fun buildWebSocketUrl(): String {
        val wsBase = when {
            baseUrl.startsWith("https://") -> "wss://" + baseUrl.removePrefix("https://")
            baseUrl.startsWith("http://") -> "ws://" + baseUrl.removePrefix("http://")
            else -> baseUrl
        }
        return "$wsBase/ws"
    }

    fun appKeyBytes(): ByteArray = EnvelopeCrypto.hexToBytes(appKeyHex)

    @Volatile
    private var serverClockOffsetMs: Long = 0L

    @Volatile
    private var clockSynced: Boolean = false

    fun currentServerTimeMs(): Long = System.currentTimeMillis() + serverClockOffsetMs

    private fun syncServerClockIfNeeded(force: Boolean = false) {
        if (clockSynced && !force) return
        try {
            val req = Request.Builder()
                .url("$baseUrl/api/health")
                .get()
                .build()
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return
                val raw = res.body?.string() ?: return
                val serverTime = JSONObject(raw).optLong("time", 0L)
                if (serverTime > 0L) {
                    serverClockOffsetMs = serverTime - System.currentTimeMillis()
                    clockSynced = true
                }
            }
        } catch (_: Exception) {
            // Fall back to local clock; the main API call will report the real network error.
        }
    }

    suspend fun login(username: String, password: String): ApiResult<AuthSession> {
        val problem = configProblem
        if (problem != null) return ApiResult.Failure(problem, "CONFIG_ERROR")

        val path = "/api/auth/login"
        val body = JSONObject().apply {
            put("username", username.trim())
            put("password", password)
        }

        val result = executeEncryptedPost(
            path = path,
            payload = body,
            key = appKeyBytes(),
            keyId = appKeyId,
            bearerToken = null
        )

        return when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> ApiResult.Success(parseAuthSession(result.data, username.trim()))
        }
    }

    suspend fun refreshSession(refreshToken: String, fallbackUsername: String): ApiResult<AuthSession> {
        val problem = configProblem
        if (problem != null) return ApiResult.Failure(problem, "CONFIG_ERROR")

        val path = "/api/auth/refresh"
        val body = JSONObject().apply {
            put("refreshToken", refreshToken)
        }

        val result = executeEncryptedPost(
            path = path,
            payload = body,
            key = appKeyBytes(),
            keyId = appKeyId,
            bearerToken = null
        )

        return when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> ApiResult.Success(parseAuthSession(result.data, fallbackUsername))
        }
    }

    private fun parseAuthSession(json: JSONObject, fallbackUsername: String): AuthSession {
        return AuthSession(
            token = json.getString("token"),
            refreshToken = json.getString("refreshToken"),
            sessionId = json.getString("sessionId"),
            sessionKeyHex = json.getString("sessionKeyHex"),
            username = json.optString("username", fallbackUsername),
            expiresAt = json.optLong("expiresAt", currentServerTimeMs() + 3_600_000L),
            refreshExpiresAt = json.optLong("refreshExpiresAt", currentServerTimeMs() + 30L * 86_400_000L),
            deviceId = json.optString("deviceId", BuildConfig.DEFAULT_DEVICE_ID)
        )
    }

    suspend fun logout(session: AuthSession): ApiResult<Unit> {
        val path = "/api/auth/logout"
        val result = executeEncryptedPost(
            path = path,
            payload = JSONObject(),
            key = EnvelopeCrypto.hexToBytes(session.sessionKeyHex),
            keyId = session.sessionId,
            bearerToken = session.token
        )
        return when (result) {
            is ApiResult.Success -> ApiResult.Success(Unit)
            is ApiResult.Failure -> result
        }
    }

    suspend fun fetchState(session: AuthSession): ApiResult<StatePayload> {
        val path = "/api/device/state"
        val result = executeEncryptedGet(
            path = path,
            key = EnvelopeCrypto.hexToBytes(session.sessionKeyHex),
            keyId = session.sessionId,
            bearerToken = session.token
        )
        return when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                val json = result.data
                val stateJson = json.optJSONObject("state") ?: JSONObject()
                val commandsJson = json.optJSONArray("commands")
                val prefsJson = json.optJSONObject("preferences")
                ApiResult.Success(
                    StatePayload(
                        state = DeviceState.fromJson(stateJson),
                        commands = CommandRecord.listFromJson(commandsJson),
                        preferences = prefsJson?.let { UserPreferences.fromJson(it) }
                    )
                )
            }
        }
    }

    suspend fun updatePreferences(
        session: AuthSession,
        pulseDurationMs: Int? = null,
        restartDurationMs: Int? = null,
        forceShutdownDurationMs: Int? = null,
        safetyConfirmEnabled: Boolean? = null,
        upsAlertsEnabled: Boolean? = null,
        alertPowerOutageEnabled: Boolean? = null,
        alertBatteryLowEnabled: Boolean? = null,
        alertPcOffEnabled: Boolean? = null,
        autoShutdownOnLowBattery: Boolean? = null
    ): ApiResult<UserPreferences> {
        val path = "/api/preferences"
        val payload = JSONObject().apply {
            if (pulseDurationMs != null) put("pulseDurationMs", pulseDurationMs.coerceIn(500, 700))
            if (restartDurationMs != null) put("restartDurationMs", restartDurationMs.coerceIn(500, 700))
            if (forceShutdownDurationMs != null) put("forceShutdownDurationMs", forceShutdownDurationMs.coerceIn(4000, 8000))
            if (safetyConfirmEnabled != null) put("safetyConfirmEnabled", safetyConfirmEnabled)
            if (upsAlertsEnabled != null) put("upsAlertsEnabled", upsAlertsEnabled)
            if (alertPowerOutageEnabled != null) put("alertPowerOutageEnabled", alertPowerOutageEnabled)
            if (alertBatteryLowEnabled != null) put("alertBatteryLowEnabled", alertBatteryLowEnabled)
            if (alertPcOffEnabled != null) put("alertPcOffEnabled", alertPcOffEnabled)
            if (autoShutdownOnLowBattery != null) put("autoShutdownOnLowBattery", autoShutdownOnLowBattery)
        }
        val result = executeEncryptedPut(
            path = path,
            payload = payload,
            key = EnvelopeCrypto.hexToBytes(session.sessionKeyHex),
            keyId = session.sessionId,
            bearerToken = session.token
        )
        return when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                val prefsJson = result.data.optJSONObject("preferences") ?: JSONObject()
                // Detect older backends that silently ignore new preference fields and return 200 OK.
                if (restartDurationMs != null && !prefsJson.has("restartDurationMs")) {
                    return ApiResult.Failure(
                        "Server needs an update to save restart timing.",
                        "SERVER_OUTDATED",
                        200
                    )
                }
                if (upsAlertsEnabled != null && !prefsJson.has("upsAlertsEnabled")) {
                    return ApiResult.Failure(
                        "Server needs an update to save UPS alert settings.",
                        "SERVER_OUTDATED",
                        200
                    )
                }
                if (
                    (alertPowerOutageEnabled != null && !prefsJson.has("alertPowerOutageEnabled")) ||
                    (alertBatteryLowEnabled != null && !prefsJson.has("alertBatteryLowEnabled")) ||
                    (alertPcOffEnabled != null && !prefsJson.has("alertPcOffEnabled")) ||
                    (autoShutdownOnLowBattery != null && !prefsJson.has("autoShutdownOnLowBattery"))
                ) {
                    return ApiResult.Failure(
                        "Server needs an update to save alert options.",
                        "SERVER_OUTDATED",
                        200
                    )
                }
                if (forceShutdownDurationMs != null && !prefsJson.has("forceShutdownDurationMs")) {
                    return ApiResult.Failure(
                        "Server needs an update to save force shutdown timing.",
                        "SERVER_OUTDATED",
                        200
                    )
                }
                ApiResult.Success(UserPreferences.fromJson(prefsJson))
            }
        }
    }

    suspend fun triggerPowerPulse(
        session: AuthSession,
        idempotencyKey: String,
        durationMs: Int
    ): ApiResult<PowerTriggerResult> {
        val path = "/api/device/power"
        val payload = JSONObject().apply {
            put("idempotencyKey", idempotencyKey)
            put("durationMs", durationMs.coerceIn(500, 700))
        }
        val result = executeEncryptedPost(
            path = path,
            payload = payload,
            key = EnvelopeCrypto.hexToBytes(session.sessionKeyHex),
            keyId = session.sessionId,
            bearerToken = session.token
        )
        return when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                val json = result.data
                ApiResult.Success(
                    PowerTriggerResult(
                        deduplicated = json.optBoolean("deduplicated", false),
                        command = CommandRecord.fromJson(json.getJSONObject("command")),
                        state = DeviceState.fromJson(json.getJSONObject("state"))
                    )
                )
            }
        }
    }

    suspend fun triggerRestart(
        session: AuthSession,
        idempotencyKey: String,
        durationMs: Int
    ): ApiResult<PowerTriggerResult> {
        val path = "/api/device/restart"
        val payload = JSONObject().apply {
            put("idempotencyKey", idempotencyKey)
            put("durationMs", durationMs.coerceIn(500, 700))
        }
        val result = executeEncryptedPost(
            path = path,
            payload = payload,
            key = EnvelopeCrypto.hexToBytes(session.sessionKeyHex),
            keyId = session.sessionId,
            bearerToken = session.token
        )
        return when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                val json = result.data
                ApiResult.Success(
                    PowerTriggerResult(
                        deduplicated = json.optBoolean("deduplicated", false),
                        command = CommandRecord.fromJson(json.getJSONObject("command")),
                        state = DeviceState.fromJson(json.getJSONObject("state"))
                    )
                )
            }
        }
    }

    suspend fun simulateUpsAlert(
        session: AuthSession,
        event: String
    ): ApiResult<UpsAlert> {
        val path = "/api/device/ups/simulate"
        val payload = JSONObject().apply {
            put("event", event)
        }
        val result = executeEncryptedPost(
            path = path,
            payload = payload,
            key = EnvelopeCrypto.hexToBytes(session.sessionKeyHex),
            keyId = session.sessionId,
            bearerToken = session.token
        )
        return when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                val alertJson = result.data.optJSONObject("alert") ?: JSONObject()
                ApiResult.Success(UpsAlert.fromJson(alertJson))
            }
        }
    }

    suspend fun registerPushToken(
        session: AuthSession,
        token: String
    ): ApiResult<Boolean> {
        val path = "/api/device/push-token"
        val payload = JSONObject().apply {
            put("token", token)
        }
        return when (
            val result = executeEncryptedPost(
                path = path,
                payload = payload,
                key = EnvelopeCrypto.hexToBytes(session.sessionKeyHex),
                keyId = session.sessionId,
                bearerToken = session.token
            )
        ) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> ApiResult.Success(result.data.optBoolean("fcmEnabled", false))
        }
    }

    suspend fun unregisterPushToken(
        session: AuthSession,
        token: String
    ): ApiResult<Unit> {
        val path = "/api/device/push-token"
        val payload = JSONObject().apply {
            put("token", token)
        }
        return when (
            val result = executeEncryptedDelete(
                path = path,
                payload = payload,
                key = EnvelopeCrypto.hexToBytes(session.sessionKeyHex),
                keyId = session.sessionId,
                bearerToken = session.token
            )
        ) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> ApiResult.Success(Unit)
        }
    }

    suspend fun triggerForceShutdown(
        session: AuthSession,
        idempotencyKey: String,
        durationMs: Int
    ): ApiResult<PowerTriggerResult> {
        val path = "/api/device/force-shutdown"
        val payload = JSONObject().apply {
            put("idempotencyKey", idempotencyKey)
            put("durationMs", durationMs.coerceIn(4000, 8000))
        }
        val result = executeEncryptedPost(
            path = path,
            payload = payload,
            key = EnvelopeCrypto.hexToBytes(session.sessionKeyHex),
            keyId = session.sessionId,
            bearerToken = session.token
        )
        return when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                val json = result.data
                ApiResult.Success(
                    PowerTriggerResult(
                        deduplicated = json.optBoolean("deduplicated", false),
                        command = CommandRecord.fromJson(json.getJSONObject("command")),
                        state = DeviceState.fromJson(json.getJSONObject("state"))
                    )
                )
            }
        }
    }

    suspend fun triggerHotspotAction(
        session: AuthSession,
        idempotencyKey: String,
        action: String
    ): ApiResult<PowerTriggerResult> {
        val path = "/api/device/hotspot"
        val payload = JSONObject().apply {
            put("idempotencyKey", idempotencyKey)
            put("action", action)
        }
        val result = executeEncryptedPost(
            path = path,
            payload = payload,
            key = EnvelopeCrypto.hexToBytes(session.sessionKeyHex),
            keyId = session.sessionId,
            bearerToken = session.token
        )
        return when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                val json = result.data
                ApiResult.Success(
                    PowerTriggerResult(
                        deduplicated = json.optBoolean("deduplicated", false),
                        command = CommandRecord.fromJson(json.getJSONObject("command")),
                        state = DeviceState.fromJson(json.getJSONObject("state"))
                    )
                )
            }
        }
    }

    suspend fun triggerSetLdrThresholds(
        session: AuthSession,
        idempotencyKey: String,
        onThreshold: Int?,
        offThreshold: Int?,
        reset: Boolean = false
    ): ApiResult<PowerTriggerResult> {
        val path = "/api/device/ldr-thresholds"
        val payload = JSONObject().apply {
            put("idempotencyKey", idempotencyKey)
            if (reset) {
                put("reset", true)
            } else {
                put("onThreshold", onThreshold)
                put("offThreshold", offThreshold)
            }
        }
        val result = executeEncryptedPost(
            path = path,
            payload = payload,
            key = EnvelopeCrypto.hexToBytes(session.sessionKeyHex),
            keyId = session.sessionId,
            bearerToken = session.token
        )
        return when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                val json = result.data
                ApiResult.Success(
                    PowerTriggerResult(
                        deduplicated = json.optBoolean("deduplicated", false),
                        command = CommandRecord.fromJson(json.getJSONObject("command")),
                        state = DeviceState.fromJson(json.getJSONObject("state"))
                    )
                )
            }
        }
    }

    private suspend fun executeEncryptedPost(
        path: String,
        payload: JSONObject,
        key: ByteArray,
        keyId: String,
        bearerToken: String?,
        allowClockRetry: Boolean = true
    ): ApiResult<JSONObject> = executeEncryptedBodyRequest(
        method = "POST",
        path = path,
        payload = payload,
        key = key,
        keyId = keyId,
        bearerToken = bearerToken,
        allowClockRetry = allowClockRetry
    )

    private suspend fun executeEncryptedPut(
        path: String,
        payload: JSONObject,
        key: ByteArray,
        keyId: String,
        bearerToken: String,
        allowClockRetry: Boolean = true
    ): ApiResult<JSONObject> = executeEncryptedBodyRequest(
        method = "PUT",
        path = path,
        payload = payload,
        key = key,
        keyId = keyId,
        bearerToken = bearerToken,
        allowClockRetry = allowClockRetry
    )

    private suspend fun executeEncryptedBodyRequest(
        method: String,
        path: String,
        payload: JSONObject,
        key: ByteArray,
        keyId: String,
        bearerToken: String?,
        allowClockRetry: Boolean = true
    ): ApiResult<JSONObject> = withContext(Dispatchers.IO) {
        try {
            syncServerClockIfNeeded(force = false)
            val withMeta = JSONObject(payload.toString()).apply {
                put("ts", currentServerTimeMs())
                put("nonce", EnvelopeCrypto.generateNonceHex())
            }
            val envelope = EnvelopeCrypto.encrypt(
                payload = withMeta,
                key = key,
                keyId = keyId,
                aad = EnvelopeCrypto.buildApiAad("c2s", method, path)
            )
            val body = envelope.toString().toRequestBody(jsonMediaType)
            val requestBuilder = Request.Builder()
                .url("$baseUrl$path")
                .method(method, body)
                .header("Accept", "application/json")
            if (!bearerToken.isNullOrBlank()) {
                requestBuilder.header("Authorization", "Bearer $bearerToken")
            }

            val parsed = httpClient.newCall(requestBuilder.build()).execute().use { response ->
                parseEncryptedResponse(response.code, response.body?.string(), method, path, key, keyId)
            }
            if (allowClockRetry && parsed is ApiResult.Failure && parsed.code == "STALE_REQUEST") {
                syncServerClockIfNeeded(force = true)
                return@withContext executeEncryptedBodyRequest(method, path, payload, key, keyId, bearerToken, allowClockRetry = false)
            }
            parsed
        } catch (e: IOException) {
            val detail = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "network error"
            ApiResult.Failure("Cannot reach server ($baseUrl): $detail", "NETWORK_ERROR")
        } catch (e: Exception) {
            ApiResult.Failure(e.message ?: "Unexpected encryption error.", "CLIENT_ERROR")
        }
    }

    private suspend fun executeEncryptedGet(
        path: String,
        key: ByteArray,
        keyId: String,
        bearerToken: String,
        allowClockRetry: Boolean = true
    ): ApiResult<JSONObject> = withContext(Dispatchers.IO) {
        try {
            syncServerClockIfNeeded(force = false)
            val meta = JSONObject().apply {
                put("ts", currentServerTimeMs())
                put("nonce", EnvelopeCrypto.generateNonceHex())
            }
            val envelope = EnvelopeCrypto.encrypt(
                payload = meta,
                key = key,
                keyId = keyId,
                aad = EnvelopeCrypto.buildApiAad("c2s", "GET", path)
            )
            val request = Request.Builder()
                .url("$baseUrl$path")
                .get()
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $bearerToken")
                .header("X-Enc-Envelope", envelope.toString())
                .build()

            val parsed = httpClient.newCall(request).execute().use { response ->
                parseEncryptedResponse(response.code, response.body?.string(), "GET", path, key, keyId)
            }
            if (allowClockRetry && parsed is ApiResult.Failure && parsed.code == "STALE_REQUEST") {
                syncServerClockIfNeeded(force = true)
                return@withContext executeEncryptedGet(path, key, keyId, bearerToken, allowClockRetry = false)
            }
            parsed
        } catch (e: IOException) {
            val detail = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "network error"
            ApiResult.Failure("Cannot reach server ($baseUrl): $detail", "NETWORK_ERROR")
        } catch (e: Exception) {
            ApiResult.Failure(e.message ?: "Unexpected encryption error.", "CLIENT_ERROR")
        }
    }

    private suspend fun executeEncryptedDelete(
        path: String,
        payload: JSONObject,
        key: ByteArray,
        keyId: String,
        bearerToken: String,
        allowClockRetry: Boolean = true
    ): ApiResult<JSONObject> = withContext(Dispatchers.IO) {
        if (configProblem != null) {
            return@withContext ApiResult.Failure(configProblem!!, "CONFIG_ERROR")
        }
        try {
            syncServerClockIfNeeded(force = false)
            val withMeta = JSONObject(payload.toString()).apply {
                put("ts", currentServerTimeMs())
                put("nonce", EnvelopeCrypto.generateNonceHex())
            }
            val envelope = EnvelopeCrypto.encrypt(
                payload = withMeta,
                key = key,
                keyId = keyId,
                aad = EnvelopeCrypto.buildApiAad("c2s", "DELETE", path)
            )
            val request = Request.Builder()
                .url("$baseUrl$path")
                .delete()
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $bearerToken")
                .header("X-Enc-Envelope", envelope.toString())
                .build()

            val parsed = httpClient.newCall(request).execute().use { response ->
                parseEncryptedResponse(response.code, response.body?.string(), "DELETE", path, key, keyId)
            }
            if (allowClockRetry && parsed is ApiResult.Failure && parsed.code == "STALE_REQUEST") {
                syncServerClockIfNeeded(force = true)
                return@withContext executeEncryptedDelete(path, payload, key, keyId, bearerToken, allowClockRetry = false)
            }
            parsed
        } catch (e: IOException) {
            val detail = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "network error"
            ApiResult.Failure("Cannot reach server ($baseUrl): $detail", "NETWORK_ERROR")
        } catch (e: Exception) {
            ApiResult.Failure(e.message ?: "Unexpected encryption error.", "CLIENT_ERROR")
        }
    }

    private fun parseEncryptedResponse(
        statusCode: Int,
        rawBody: String?,
        method: String,
        path: String,
        key: ByteArray,
        keyId: String
    ): ApiResult<JSONObject> {
        if (rawBody.isNullOrBlank()) {
            return ApiResult.Failure("Empty server response (HTTP $statusCode).", "EMPTY_RESPONSE", statusCode)
        }

        val json = try {
            JSONObject(rawBody)
        } catch (_: Exception) {
            return ApiResult.Failure("Malformed JSON response (HTTP $statusCode).", "BAD_JSON", statusCode)
        }

        // Handle unencrypted auth or missing-route responses (e.g. expired token or outdated server).
        if (!json.has("ct") && statusCode == 401) {
            return ApiResult.Failure(
                message = json.optString("message", "Session expired. Please sign in again."),
                code = json.optString("error", "UNAUTHORIZED"),
                statusCode = statusCode
            )
        }
        if (!json.has("ct") && statusCode == 404) {
            return ApiResult.Failure(
                message = "Feature unavailable on server — please update the backend.",
                code = json.optString("error", "SERVER_OUTDATED"),
                statusCode = statusCode
            )
        }

        val decrypted = try {
            EnvelopeCrypto.decrypt(
                envelope = json,
                key = key,
                expectedKeyId = keyId,
                aad = EnvelopeCrypto.buildApiAad("s2c", method, path)
            )
        } catch (_: Exception) {
            return ApiResult.Failure(
                "Response decryption/integrity check failed. Verify APP_PAYLOAD_KEY_HEX matches backend.",
                "DECRYPT_FAILED",
                statusCode
            )
        }

        if (statusCode in 200..299) {
            return ApiResult.Success(decrypted)
        }

        return ApiResult.Failure(
            message = decrypted.optString("message", "Request failed (HTTP $statusCode)."),
            code = decrypted.optString("error", "HTTP_$statusCode"),
            statusCode = statusCode
        )
    }
}
