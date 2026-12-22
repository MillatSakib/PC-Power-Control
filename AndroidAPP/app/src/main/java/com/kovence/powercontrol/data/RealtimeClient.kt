package com.kovence.powercontrol.data

import com.kovence.powercontrol.crypto.EnvelopeCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

class RealtimeClient(
    private val apiClient: ApiClient,
    private val scope: CoroutineScope,
    private val onConnectionChanged: (ConnectionStatus) -> Unit,
    private val onStateSnapshot: (DeviceState, List<CommandRecord>?) -> Unit,
    private val onCommandUpdated: (CommandRecord) -> Unit,
    private val onPreferencesUpdated: (UserPreferences) -> Unit,
    private val onSessionExpired: () -> Unit
) {
    private var webSocket: WebSocket? = null
    private var activeSession: AuthSession? = null
    private var cachedSessionKey: ByteArray? = null
    private var shouldRun = false
    private var authenticated = false
    private var authRejectedHandled = false
    private var reconnectAttempt = 0
    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null

    fun start(session: AuthSession) {
        if (shouldRun && activeSession?.token == session.token && activeSession?.sessionId == session.sessionId) return
        stop()
        activeSession = session
        cachedSessionKey = EnvelopeCrypto.hexToBytes(session.sessionKeyHex)
        shouldRun = true
        authRejectedHandled = false
        reconnectAttempt = 0
        connectInternal()
    }

    fun stop() {
        shouldRun = false
        authenticated = false
        reconnectJob?.cancel()
        reconnectJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        webSocket?.close(1000, "Client stopped")
        webSocket = null
        activeSession = null
        cachedSessionKey = null
    }

    fun requestState() {
        val session = activeSession ?: return
        val ws = webSocket ?: return
        if (!authenticated) return
        sendEncryptedSessionMessage(ws, session, JSONObject().put("type", "request_state"))
    }

    private fun connectInternal() {
        val session = activeSession ?: return
        if (!shouldRun) return
        if (apiClient.configProblem != null) {
            onConnectionChanged(ConnectionStatus.OFFLINE)
            return
        }

        onConnectionChanged(
            if (reconnectAttempt == 0) ConnectionStatus.CONNECTING else ConnectionStatus.RECONNECTING
        )

        val request = Request.Builder()
            .url(apiClient.buildWebSocketUrl())
            .build()

        webSocket = apiClient.httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== this@RealtimeClient.webSocket) return
                authenticated = false
                try {
                    val authPayload = JSONObject().apply {
                        put("type", "auth")
                        put("token", session.token)
                        put("ts", apiClient.currentServerTimeMs())
                        put("nonce", EnvelopeCrypto.generateNonceHex())
                    }
                    val envelope = EnvelopeCrypto.encrypt(
                        payload = authPayload,
                        key = apiClient.appKeyBytes(),
                        keyId = apiClient.appKeyId,
                        aad = EnvelopeCrypto.buildWsAad("c2s", "auth")
                    )
                    webSocket.send(envelope.toString())
                } catch (_: Exception) {
                    webSocket.close(1002, "Encrypt failed")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== this@RealtimeClient.webSocket) return
                val envelope = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }

                if (!authenticated) {
                    handleAuthResponse(webSocket, session, envelope)
                    return
                }

                val sessionKey = cachedSessionKey ?: return
                val decrypted = try {
                    EnvelopeCrypto.decrypt(
                        envelope = envelope,
                        key = sessionKey,
                        expectedKeyId = session.sessionId,
                        aad = EnvelopeCrypto.buildWsAad("s2c", "msg")
                    )
                } catch (_: Exception) {
                    return
                }

                when (decrypted.optString("type")) {
                    "device_state" -> {
                        val stateObj = decrypted.optJSONObject("state") ?: return
                        val commands = if (decrypted.has("commands")) {
                            CommandRecord.listFromJson(decrypted.optJSONArray("commands"))
                        } else {
                            null
                        }
                        onStateSnapshot(DeviceState.fromJson(stateObj), commands)
                    }
                    "command_update" -> {
                        val cmdObj = decrypted.optJSONObject("command") ?: return
                        onCommandUpdated(CommandRecord.fromJson(cmdObj))
                    }
                    "preferences_update" -> {
                        val prefsObj = decrypted.optJSONObject("preferences") ?: return
                        onPreferencesUpdated(UserPreferences.fromJson(prefsObj))
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== this@RealtimeClient.webSocket) return
                authenticated = false
                heartbeatJob?.cancel()
                if (code == 4401) {
                    shouldRun = false
                    onConnectionChanged(ConnectionStatus.OFFLINE)
                    if (!authRejectedHandled) {
                        authRejectedHandled = true
                        onSessionExpired()
                    }
                    return
                }
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== this@RealtimeClient.webSocket) return
                authenticated = false
                heartbeatJob?.cancel()
                scheduleReconnect()
            }
        })
    }

    private fun handleAuthResponse(ws: WebSocket, session: AuthSession, envelope: JSONObject) {
        // First try decrypting auth_ok with the per-session key.
        val sessionKey = cachedSessionKey ?: EnvelopeCrypto.hexToBytes(session.sessionKeyHex)
        val okMsg = try {
            EnvelopeCrypto.decrypt(
                envelope = envelope,
                key = sessionKey,
                expectedKeyId = session.sessionId,
                aad = EnvelopeCrypto.buildWsAad("s2c", "msg")
            )
        } catch (_: Exception) {
            null
        }

        if (okMsg != null && okMsg.optString("type") == "auth_ok") {
            authenticated = true
            reconnectAttempt = 0
            onConnectionChanged(ConnectionStatus.LIVE)
            okMsg.optJSONObject("state")?.let { stateObj ->
                val commands = CommandRecord.listFromJson(okMsg.optJSONArray("commands"))
                onStateSnapshot(DeviceState.fromJson(stateObj), commands)
            }
            okMsg.optJSONObject("preferences")?.let { prefsObj ->
                onPreferencesUpdated(UserPreferences.fromJson(prefsObj))
            }
            startHeartbeat(ws, session)
            return
        }

        // Otherwise check if backend returned an encrypted auth_error using the app key.
        val errMsg = try {
            EnvelopeCrypto.decrypt(
                envelope = envelope,
                key = apiClient.appKeyBytes(),
                expectedKeyId = apiClient.appKeyId,
                aad = EnvelopeCrypto.buildWsAad("s2c", "auth")
            )
        } catch (_: Exception) {
            null
        }

        val errCode = errMsg?.optString("code")
        if (errCode == "SESSION_EXPIRED" || errCode == "TOKEN_EXPIRED") {
            shouldRun = false
            authRejectedHandled = true
            ws.close(4401, "Session refresh required")
            onConnectionChanged(ConnectionStatus.OFFLINE)
            onSessionExpired()
        } else {
            ws.close(4401, "Auth failed")
        }
    }

    private fun startHeartbeat(ws: WebSocket, session: AuthSession) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive && shouldRun && authenticated && ws === webSocket) {
                delay(20_000L)
                sendEncryptedSessionMessage(ws, session, JSONObject().put("type", "ping"))
            }
        }
    }

    private fun sendEncryptedSessionMessage(ws: WebSocket, session: AuthSession, payload: JSONObject) {
        val sessionKey = cachedSessionKey ?: EnvelopeCrypto.hexToBytes(session.sessionKeyHex)
        try {
            val withMeta = JSONObject(payload.toString()).apply {
                put("ts", apiClient.currentServerTimeMs())
                put("nonce", EnvelopeCrypto.generateNonceHex())
            }
            val envelope = EnvelopeCrypto.encrypt(
                payload = withMeta,
                key = sessionKey,
                keyId = session.sessionId,
                aad = EnvelopeCrypto.buildWsAad("c2s", "msg")
            )
            ws.send(envelope.toString())
        } catch (_: Exception) {
            // Reconnect listener handles dropped sockets.
        }
    }

    private fun scheduleReconnect() {
        if (!shouldRun) return
        onConnectionChanged(ConnectionStatus.RECONNECTING)
        reconnectJob?.cancel()
        val delayMs = (1500L shl reconnectAttempt.coerceAtMost(4)).coerceAtMost(20_000L)
        reconnectAttempt += 1
        reconnectJob = scope.launch(Dispatchers.IO) {
            delay(delayMs)
            if (isActive && shouldRun) {
                connectInternal()
            }
        }
    }
}
