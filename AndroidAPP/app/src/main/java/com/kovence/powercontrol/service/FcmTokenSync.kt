package com.kovence.powercontrol.service

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.kovence.powercontrol.data.ApiClient
import com.kovence.powercontrol.data.ApiResult
import com.kovence.powercontrol.data.AuthSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Safely manages optional Firebase Cloud Messaging token registration.
 * When app/google-services.json is absent, every method is a clean no-op so
 * the self-hosted WebSocket monitor continues working with zero errors.
 */
object FcmTokenSync {
    private const val PREFS_NAME = "pc_power_fcm"
    private const val KEY_TOKEN = "fcm_token"
    private const val KEY_SYNCED_SIGNATURE = "synced_signature"

    fun isAvailable(context: Context): Boolean {
        return try {
            FirebaseApp.getApps(context.applicationContext).isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    fun saveToken(context: Context, token: String) {
        val clean = token.trim()
        if (clean.isEmpty()) return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TOKEN, clean)
            .apply()
    }

    fun getCachedToken(context: Context): String? {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TOKEN, null)
            ?.takeIf { it.isNotBlank() }
    }

    fun syncToken(
        context: Context,
        apiClient: ApiClient,
        session: AuthSession,
        scope: CoroutineScope,
        force: Boolean = false
    ) {
        val appCtx = context.applicationContext
        if (!apiClient.isConfigured || !isAvailable(appCtx)) return

        try {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (!task.isSuccessful) return@addOnCompleteListener
                val token = task.result?.trim().orEmpty()
                if (token.isEmpty()) return@addOnCompleteListener
                saveToken(appCtx, token)
                scope.launch(Dispatchers.IO) {
                    uploadTokenIfNeeded(appCtx, apiClient, session, token, force)
                }
            }
        } catch (_: Exception) {
            // Safe fallback when Firebase isn't initialized yet.
        }
    }

    suspend fun uploadTokenIfNeeded(
        context: Context,
        apiClient: ApiClient,
        session: AuthSession,
        token: String,
        force: Boolean = false
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val signature = "${session.sessionId}|$token"
        if (!force && prefs.getString(KEY_SYNCED_SIGNATURE, null) == signature) {
            return
        }
        when (apiClient.registerPushToken(session, token)) {
            is ApiResult.Success -> {
                prefs.edit()
                    .putString(KEY_TOKEN, token)
                    .putString(KEY_SYNCED_SIGNATURE, signature)
                    .apply()
            }
            is ApiResult.Failure -> {
                // Retry automatically on next foreground or token refresh.
            }
        }
    }

    fun unregisterToken(
        context: Context,
        apiClient: ApiClient,
        session: AuthSession,
        scope: CoroutineScope
    ) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val token = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }
        prefs.edit().remove(KEY_SYNCED_SIGNATURE).apply()
        if (token == null || !apiClient.isConfigured) return
        scope.launch(Dispatchers.IO) {
            apiClient.unregisterPushToken(session, token)
        }
    }
}
