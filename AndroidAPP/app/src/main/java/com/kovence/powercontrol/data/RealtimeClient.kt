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
import java.util.concurrent.atomic.AtomicBoolean

class RealtimeClient(
    private val apiClient: ApiClient,
    private val scope: CoroutineScope,
    private val onConnectionChanged: (ConnectionStatus) -> Unit,
    private val onStateSnapshot: (DeviceState, List<CommandRecord>?) -> Unit,
    private val onCommandUpdated: (CommandRecord) -> Unit,
    private val onPreferencesUpdated: (UserPreferences) -> Unit,
    private val onSessionExpired: () -> Unit,
    private val onUpsAlert: (UpsAlert) -> Unit = {}
) {
    private val lock = Any()
    private var connectionGeneration = 0L
    private var webSocket: WebSocket? = null
    private var activeSession: AuthSession? = null
    private var cachedSessionKey: ByteArray? = null
    private var shouldRun = false
    private var authenticated = false
    private var authRejectedHandled = false
    private var reconnectAttempt = 0
    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null

    fun start(session: AuthSession, forceReconnect: Boolean = false) {
        val oldSocket: WebSocket?
        val oldReconnect: Job?
        val oldHeartbeat: Job?
        val generation: Long
        synchronized(lock) {
            if (!forceReconnect && shouldRun &&
                activeSession?.sessionId == session.sessionId &&
                activeSession?.sessionKeyHex == session.sessionKeyHex
            ) {
                // Keep live socket open when only JWT tokens rotated for the same session.
                activeSession = session
                return
            }
            connectionGeneration += 1
            generation = connectionGeneration
            oldSocket = webSocket
            webSocket = null
            oldReconnect = reconnectJob
            reconnectJob = null
            oldHeartbeat = heartbeatJob
            heartbeatJob = null
            activeSession = session
            cachedSessionKey = EnvelopeCrypto.hexToBytes(session.sessionKeyHex)
            shouldRun = true
            authenticated = false
            authRejectedHandled = false
            reconnectAttempt = 0
        }
        oldReconnect?.cancel()
        oldHeartbeat?.cancel()
        oldSocket?.close(1000, "Client restarted")
        connectInternal(generation)
    }

    fun stop() {
        val oldSocket: WebSocket?
        val oldReconnect: Job?
        val oldHeartbeat: Job?
        synchronized(lock) {
            connectionGeneration += 1
            shouldRun = false
            authenticated = false
            oldReconnect = reconnectJob
            reconnectJob = null
            oldHeartbeat = heartbeatJob
            heartbeatJob = null
            oldSocket = webSocket
            webSocket = null
            activeSession = null
            cachedSessionKey = null
        }
        oldReconnect?.cancel()
        oldHeartbeat?.cancel()
        oldSocket?.close(1000, "Client stopped")
    }

    fun isAuthenticated(): Boolean = synchronized(lock) { authenticated && shouldRun }

    fun requestState() {
        val ws: WebSocket
        val session: AuthSession
        val sessionKey: ByteArray
        synchronized(lock) {
            if (!authenticated) return
            ws = webSocket ?: return
            session = activeSession ?: return
            sessionKey = cachedSessionKey ?: return
        }
        sendEncryptedSessionMessage(ws, session, sessionKey, JSONObject().put("type", "request_state"))
    }

    private fun connectInternal(expectedGeneration: Long) {
        val session: AuthSession
        val attempt: Int
        synchronized(lock) {
            if (!shouldRun || expectedGeneration != connectionGeneration) return
            session = activeSession ?: return
            attempt = reconnectAttempt
        }
        if (apiClient.configProblem != null) {
            val notifyOffline = synchronized(lock) {
                if (!shouldRun || expectedGeneration != connectionGeneration) {
                    false
                } else {
                    shouldRun = false
                    true
                }
            }
            if (notifyOffline) {
                onConnectionChanged(ConnectionStatus.OFFLINE)
            }
            return
        }

        onConnectionChanged(
            if (attempt == 0) ConnectionStatus.CONNECTING else ConnectionStatus.RECONNECTING
        )

        val request = Request.Builder()
            .url(apiClient.buildWebSocketUrl())
            .build()

        val socketTerminated = AtomicBoolean(false)
        val createdSocket = apiClient.httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val isCurrent = synchronized(lock) {
                    if (!shouldRun || expectedGeneration != connectionGeneration || socketTerminated.get()) {
                        false
                    } else {
                        authenticated = false
                        true
                    }
                }
                if (!isCurrent) {
                    webSocket.close(1000, "Stale socket")
                    return
                }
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
                val isAuth: Boolean
                val currentSession: AuthSession
                val sessionKey: ByteArray
                synchronized(lock) {
                    if (!shouldRun || expectedGeneration != connectionGeneration || socketTerminated.get()) return
                    isAuth = authenticated
                    currentSession = activeSession ?: session
                    sessionKey = cachedSessionKey ?: return
                }

                val envelope = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }

                if (!isAuth) {
                    handleAuthResponse(webSocket, expectedGeneration, socketTerminated, currentSession, sessionKey, envelope)
                    return
                }

                val decrypted = try {
                    EnvelopeCrypto.decrypt(
                        envelope = envelope,
                        key = sessionKey,
                        expectedKeyId = currentSession.sessionId,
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
                    "ups_alert" -> {
                        val alertObj = decrypted.optJSONObject("alert") ?: return
                        onUpsAlert(UpsAlert.fromJson(alertObj))
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val oldHeartbeat: Job?
                val shouldNotifyExpired: Boolean
                val handleAuthClose: Boolean
                synchronized(lock) {
                    socketTerminated.set(true)
                    if (!shouldRun || expectedGeneration != connectionGeneration) return
                    authenticated = false
                    if (this@RealtimeClient.webSocket === webSocket) {
                        this@RealtimeClient.webSocket = null
                    }
                    oldHeartbeat = heartbeatJob
                    heartbeatJob = null
                    if (code == 4401) {
                        handleAuthClose = true
                        shouldRun = false
                        shouldNotifyExpired = !authRejectedHandled
                        if (shouldNotifyExpired) {
                            authRejectedHandled = true
                        }
                    } else {
                        handleAuthClose = false
                        shouldNotifyExpired = false
                    }
                }
                oldHeartbeat?.cancel()
                if (handleAuthClose) {
                    onConnectionChanged(ConnectionStatus.OFFLINE)
                    if (shouldNotifyExpired) {
                        onSessionExpired()
                    }
                    return
                }
                scheduleReconnect(expectedGeneration)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val oldHeartbeat: Job?
                synchronized(lock) {
                    socketTerminated.set(true)
                    if (!shouldRun || expectedGeneration != connectionGeneration) return
                    authenticated = false
                    if (this@RealtimeClient.webSocket === webSocket) {
                        this@RealtimeClient.webSocket = null
                    }
                    oldHeartbeat = heartbeatJob
                    heartbeatJob = null
                }
                oldHeartbeat?.cancel()
                scheduleReconnect(expectedGeneration)
            }
        })

        val closeStaleSocket = synchronized(lock) {
            if (!shouldRun || expectedGeneration != connectionGeneration) {
                true
            } else {
                if (!socketTerminated.get()) {
                    webSocket = createdSocket
                }
                false
            }
        }
        if (closeStaleSocket) {
            createdSocket.close(1000, "Stale socket")
        }
    }

    private fun handleAuthResponse(
        ws: WebSocket,
        expectedGeneration: Long,
        socketTerminated: AtomicBoolean,
        session: AuthSession,
        sessionKey: ByteArray,
        envelope: JSONObject
    ) {
        // First try decrypting auth_ok with the per-session key.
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
            val promoted = synchronized(lock) {
                if (!shouldRun || expectedGeneration != connectionGeneration || socketTerminated.get()) {
                    false
                } else {
                    authenticated = true
                    reconnectAttempt = 0
                    true
                }
            }
            if (!promoted) return
            onConnectionChanged(ConnectionStatus.LIVE)
            okMsg.optJSONObject("state")?.let { stateObj ->
                val commands = CommandRecord.listFromJson(okMsg.optJSONArray("commands"))
                onStateSnapshot(DeviceState.fromJson(stateObj), commands)
            }
            okMsg.optJSONObject("preferences")?.let { prefsObj ->
                onPreferencesUpdated(UserPreferences.fromJson(prefsObj))
            }
            startHeartbeat(ws, expectedGeneration, socketTerminated)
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
            val shouldNotify = synchronized(lock) {
                if (!shouldRun || expectedGeneration != connectionGeneration || socketTerminated.get()) {
                    false
                } else {
                    shouldRun = false
                    val notify = !authRejectedHandled
                    authRejectedHandled = true
                    notify
                }
            }
            ws.close(4401, "Session refresh required")
            if (shouldNotify) {
                onConnectionChanged(ConnectionStatus.OFFLINE)
                onSessionExpired()
            }
        } else {
            ws.close(4401, "Auth failed")
        }
    }

    private fun startHeartbeat(
        ws: WebSocket,
        expectedGeneration: Long,
        socketTerminated: AtomicBoolean
    ) {
        val oldHeartbeat: Job?
        synchronized(lock) {
            if (!shouldRun || !authenticated || expectedGeneration != connectionGeneration || socketTerminated.get()) {
                return
            }
            oldHeartbeat = heartbeatJob
            heartbeatJob = null
        }
        oldHeartbeat?.cancel()
        val job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(20_000L)
                val target = synchronized(lock) {
                    if (!shouldRun || !authenticated || expectedGeneration != connectionGeneration || socketTerminated.get()) {
                        null
                    } else {
                        val s = activeSession ?: return@synchronized null
                        val k = cachedSessionKey ?: return@synchronized null
                        Pair(s, k)
                    }
                } ?: break
                sendEncryptedSessionMessage(ws, target.first, target.second, JSONObject().put("type", "ping"))
            }
        }
        val cancelImmediately = synchronized(lock) {
            if (!shouldRun || !authenticated || expectedGeneration != connectionGeneration || socketTerminated.get()) {
                true
            } else {
                heartbeatJob = job
                false
            }
        }
        if (cancelImmediately) {
            job.cancel()
        }
    }

    private fun sendEncryptedSessionMessage(
        ws: WebSocket,
        session: AuthSession,
        sessionKey: ByteArray,
        payload: JSONObject
    ) {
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

    private fun scheduleReconnect(expectedGeneration: Long) {
        val delayMs: Long
        val oldReconnect: Job?
        synchronized(lock) {
            if (!shouldRun || expectedGeneration != connectionGeneration) return
            oldReconnect = reconnectJob
            delayMs = (1500L shl reconnectAttempt.coerceAtMost(4)).coerceAtMost(20_000L)
            reconnectAttempt += 1
        }
        oldReconnect?.cancel()
        onConnectionChanged(ConnectionStatus.RECONNECTING)
        val job = scope.launch(Dispatchers.IO) {
            delay(delayMs)
            if (isActive) {
                connectInternal(expectedGeneration)
            }
        }
        val cancelImmediately = synchronized(lock) {
            if (!shouldRun || expectedGeneration != connectionGeneration) {
                true
            } else {
                reconnectJob = job
                false
            }
        }
        if (cancelImmediately) {
            job.cancel()
        }
    }
}
