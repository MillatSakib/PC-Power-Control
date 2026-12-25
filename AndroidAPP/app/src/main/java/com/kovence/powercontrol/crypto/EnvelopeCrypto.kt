package com.kovence.powercontrol.crypto

import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Application-layer AES-256-GCM envelope encryption.
 * Wire format matches Backend (Node.js) and NodeMCU (BearSSL) byte-for-byte:
 * {"v":1,"kid":"...","iv":"<b64 12B>","ct":"<b64>","tag":"<b64 16B>"}
 */
object EnvelopeCrypto {
    const val ENVELOPE_VERSION = 1
    const val IV_BYTES = 12
    const val TAG_BYTES = 16
    const val TAG_BITS = 128
    const val KEY_BYTES = 32

    private val secureRandom = SecureRandom()
    private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun isValidHexKey(hex: String): Boolean {
        if (hex.length != KEY_BYTES * 2) return false
        return hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    fun hexToBytes(hex: String): ByteArray {
        require(isValidHexKey(hex)) { "AES-256 key must be exactly 64 hex characters." }
        val result = ByteArray(KEY_BYTES)
        for (i in 0 until KEY_BYTES) {
            val hi = hex.substring(i * 2, i * 2 + 2).toInt(16)
            result[i] = hi.toByte()
        }
        return result
    }

    fun generateNonceHex(byteCount: Int = 16): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(byteCount * 2)
        for (b in bytes) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    fun buildApiAad(direction: String, method: String, path: String): String {
        return "api|$direction|${method.uppercase()}|$path"
    }

    fun buildWsAad(direction: String, channel: String): String {
        return "ws|$direction|$channel"
    }

    fun buildFcmAad(): String {
        return "fcm|s2c|alert"
    }

    fun encrypt(
        payload: JSONObject,
        key: ByteArray,
        keyId: String,
        aad: String
    ): JSONObject {
        require(key.size == KEY_BYTES) { "Key must be 32 bytes." }
        require(keyId.isNotBlank()) { "keyId must not be blank." }
        require(aad.isNotBlank()) { "aad must not be blank." }

        val iv = ByteArray(IV_BYTES)
        secureRandom.nextBytes(iv)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))

        val combined = cipher.doFinal(payload.toString().toByteArray(Charsets.UTF_8))
        val ctLen = combined.size - TAG_BYTES
        val ct = combined.copyOfRange(0, ctLen)
        val tag = combined.copyOfRange(ctLen, combined.size)

        return JSONObject().apply {
            put("v", ENVELOPE_VERSION)
            put("kid", keyId)
            put("iv", base64Encode(iv))
            put("ct", base64Encode(ct))
            put("tag", base64Encode(tag))
        }
    }

    fun decrypt(
        envelope: JSONObject,
        key: ByteArray,
        expectedKeyId: String?,
        aad: String
    ): JSONObject {
        require(key.size == KEY_BYTES) { "Key must be 32 bytes." }

        val version = envelope.optInt("v", -1)
        require(version == ENVELOPE_VERSION) { "Unsupported envelope version: $version" }

        val kid = envelope.optString("kid", "")
        require(kid.isNotBlank()) { "Missing envelope kid." }
        if (expectedKeyId != null && kid != expectedKeyId) {
            throw SecurityException("Envelope key ID mismatch.")
        }

        val iv = base64Decode(envelope.getString("iv"))
        val ct = base64Decode(envelope.getString("ct"))
        val tag = base64Decode(envelope.getString("tag"))

        require(iv.size == IV_BYTES) { "Invalid IV length: ${iv.size}" }
        require(tag.size == TAG_BYTES) { "Invalid tag length: ${tag.size}" }

        val combined = ByteArray(ct.size + tag.size)
        System.arraycopy(ct, 0, combined, 0, ct.size)
        System.arraycopy(tag, 0, combined, ct.size, tag.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))

        val plaintext = cipher.doFinal(combined)
        return JSONObject(String(plaintext, Charsets.UTF_8))
    }

    // Pure-Kotlin RFC 4648 Base64 works identically on Android API 24+ and JVM unit tests.
    internal fun base64Encode(data: ByteArray): String {
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val a = data[i].toInt() and 0xFF
            val hasB = i + 1 < data.size
            val hasC = i + 2 < data.size
            val b = if (hasB) data[i + 1].toInt() and 0xFF else 0
            val c = if (hasC) data[i + 2].toInt() and 0xFF else 0
            val triple = (a shl 16) or (b shl 8) or c

            out.append(B64_ALPHABET[(triple shr 18) and 0x3F])
            out.append(B64_ALPHABET[(triple shr 12) and 0x3F])
            out.append(if (hasB) B64_ALPHABET[(triple shr 6) and 0x3F] else '=')
            out.append(if (hasC) B64_ALPHABET[triple and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    internal fun base64Decode(input: String): ByteArray {
        if (input.isEmpty()) return ByteArray(0)
        require(input.length % 4 == 0) { "Invalid base64 length." }

        val padding = when {
            input.endsWith("==") -> 2
            input.endsWith("=") -> 1
            else -> 0
        }
        val outLen = (input.length / 4) * 3 - padding
        val out = ByteArray(outLen)
        var outIdx = 0
        var i = 0

        while (i < input.length) {
            val a = b64Val(input[i])
            val b = b64Val(input[i + 1])
            val padC = input[i + 2] == '='
            val padD = input[i + 3] == '='
            if ((padC || padD) && i + 4 < input.length) throw IllegalArgumentException("Misplaced base64 padding.")
            if (padC && !padD) throw IllegalArgumentException("Invalid base64 padding.")
            val c = if (padC) 0 else b64Val(input[i + 2])
            val d = if (padD) 0 else b64Val(input[i + 3])

            val triple = (a shl 18) or (b shl 12) or (c shl 6) or d
            out[outIdx++] = ((triple shr 16) and 0xFF).toByte()
            if (!padC) out[outIdx++] = ((triple shr 8) and 0xFF).toByte()
            if (!padD) out[outIdx++] = (triple and 0xFF).toByte()
            i += 4
        }
        return out
    }

    private fun b64Val(ch: Char): Int = when (ch) {
        in 'A'..'Z' -> ch - 'A'
        in 'a'..'z' -> 26 + (ch - 'a')
        in '0'..'9' -> 52 + (ch - '0')
        '+' -> 62
        '/' -> 63
        else -> throw IllegalArgumentException("Invalid base64 character: $ch")
    }
}
