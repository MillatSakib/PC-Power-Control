package com.kovence.powercontrol.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware/Keystore-backed AES-256-GCM session persistence.
 * Avoids storing session tokens or per-session keys in plaintext SharedPreferences.
 */
class SessionStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    fun save(session: AuthSession) {
        val json = JSONObject().apply {
            put("token", session.token)
            put("refreshToken", session.refreshToken)
            put("sessionId", session.sessionId)
            put("sessionKeyHex", session.sessionKeyHex)
            put("username", session.username)
            put("expiresAt", session.expiresAt)
            put("refreshExpiresAt", session.refreshExpiresAt)
            put("deviceId", session.deviceId)
        }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ct = cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))

        // commit() ensures credentials survive immediate app swipe/kill right after login.
        prefs.edit()
            .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(KEY_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
            .commit()
    }

    fun load(): AuthSession? {
        val ivB64 = prefs.getString(KEY_IV, null) ?: return null
        val ctB64 = prefs.getString(KEY_CT, null) ?: return null

        return try {
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val ct = Base64.decode(ctB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            val plain = String(cipher.doFinal(ct), Charsets.UTF_8)
            val json = JSONObject(plain)
            val refreshToken = json.optString("refreshToken", "")
            if (refreshToken.isBlank()) {
                // Legacy non-JWT session saved before upgrade -> ask user to sign in once.
                clear()
                return null
            }
            // Authoritative expiry check happens on server via /api/auth/refresh so skewed phone clocks never drop valid sessions.
            AuthSession(
                token = json.getString("token"),
                refreshToken = refreshToken,
                sessionId = json.getString("sessionId"),
                sessionKeyHex = json.getString("sessionKeyHex"),
                username = json.optString("username", "admin"),
                expiresAt = json.optLong("expiresAt", 0L),
                refreshExpiresAt = json.optLong("refreshExpiresAt", 0L),
                deviceId = json.optString("deviceId", "pc-01")
            )
        } catch (_: Exception) {
            clear()
            null
        }
    }

    fun clear() {
        prefs.edit().remove(KEY_IV).remove(KEY_CT).commit()
    }

    companion object {
        private const val PREFS_NAME = "pc_power_secure_session"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "pc_power_session_master_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_IV = "session_iv"
        private const val KEY_CT = "session_ct"
    }
}
