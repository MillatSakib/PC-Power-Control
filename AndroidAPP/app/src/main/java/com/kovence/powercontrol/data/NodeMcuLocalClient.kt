package com.kovence.powercontrol.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class LocalPingInfo(
    val deviceId: String,
    val apSsid: String,
    val apRemainingSec: Int
)

data class LocalNodeMcuStatus(
    val deviceId: String,
    val staConnected: Boolean,
    val staSsid: String,
    val staIp: String,
    val rssi: Int,
    val mqttConnected: Boolean,
    val apSsid: String,
    val apAlwaysOn: Boolean,
    val apRemainingSec: Int,
    val freeHeap: Long,
    val ldrRaw: Int? = null,
    val ldrOnThreshold: Int = 100,
    val ldrOffThreshold: Int = 50
)

data class LdrUpdateResult(
    val message: String,
    val onThreshold: Int,
    val offThreshold: Int
)

data class ScannedWifiNetwork(
    val ssid: String,
    val rssi: Int,
    val secure: Boolean
)

/**
 * Direct HTTP client for the NodeMCU SoftAP config portal (http://192.168.4.1).
 * Binds sockets to the active Wi-Fi Network so requests reach the hotspot even when Mobile Data is ON.
 */
class NodeMcuLocalClient(
    private val context: Context,
    private val baseUrl: String = "http://192.168.4.1"
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val defaultClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .build()

    @Suppress("DEPRECATION")
    private fun findWifiNetwork(): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        return cm.allNetworks.firstOrNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@firstOrNull false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }

    private fun clientForWifi(): OkHttpClient {
        val wifiNetwork = findWifiNetwork() ?: return defaultClient
        return defaultClient.newBuilder()
            .socketFactory(wifiNetwork.socketFactory)
            .build()
    }

    suspend fun ping(): ApiResult<LocalPingInfo> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url("$baseUrl/api/ping").get().build()
            clientForWifi().newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    return@withContext ApiResult.Failure("Unexpected response (HTTP ${res.code}).", "HTTP_${res.code}", res.code)
                }
                val json = JSONObject(raw)
                ApiResult.Success(
                    LocalPingInfo(
                        deviceId = json.optString("deviceId", "pc-01"),
                        apSsid = json.optString("apSsid", "PowerCtrl-Setup"),
                        apRemainingSec = json.optInt("apRemainingSec", 0)
                    )
                )
            }
        } catch (e: IOException) {
            ApiResult.Failure(
                "Could not reach Controller hotspot ($baseUrl). Connect your phone to the Controller Wi-Fi first.",
                "UNREACHABLE"
            )
        } catch (e: Exception) {
            ApiResult.Failure(e.message ?: "Unexpected error.", "CLIENT_ERROR")
        }
    }

    suspend fun fetchStatus(setupKey: String): ApiResult<LocalNodeMcuStatus> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("$baseUrl/api/status")
                .get()
                .header("X-Setup-Key", setupKey)
                .build()
            clientForWifi().newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                val json = runCatching { JSONObject(raw) }.getOrNull()
                if (res.code == 401) {
                    return@withContext ApiResult.Failure(
                        json?.optString("message", "Invalid hotspot password.") ?: "Invalid hotspot password.",
                        "UNAUTHORIZED",
                        401
                    )
                }
                if (!res.isSuccessful || json == null) {
                    return@withContext ApiResult.Failure("Failed to read status (HTTP ${res.code}).", "HTTP_${res.code}", res.code)
                }
                ApiResult.Success(
                    LocalNodeMcuStatus(
                        deviceId = json.optString("deviceId", "pc-01"),
                        staConnected = json.optBoolean("staConnected", false),
                        staSsid = json.optString("staSsid", ""),
                        staIp = json.optString("staIp", ""),
                        rssi = json.optInt("rssi", 0),
                        mqttConnected = json.optBoolean("mqttConnected", false),
                        apSsid = json.optString("apSsid", ""),
                        apAlwaysOn = json.optBoolean("apAlwaysOn", false),
                        apRemainingSec = json.optInt("apRemainingSec", 0),
                        freeHeap = json.optLong("freeHeap", 0L),
                        ldrRaw = json.optInt("ldrRaw", -1).takeIf { it >= 0 },
                        ldrOnThreshold = json.optInt("ldrOnThreshold", 100),
                        ldrOffThreshold = json.optInt("ldrOffThreshold", 50)
                    )
                )
            }
        } catch (_: IOException) {
            ApiResult.Failure("Lost connection to Controller hotspot ($baseUrl).", "UNREACHABLE")
        } catch (e: Exception) {
            ApiResult.Failure(e.message ?: "Unexpected error.", "CLIENT_ERROR")
        }
    }

    suspend fun scanNetworks(setupKey: String): ApiResult<List<ScannedWifiNetwork>> = withContext(Dispatchers.IO) {
        try {
            val client = clientForWifi()
            repeat(8) { attempt ->
                val req = Request.Builder()
                    .url("$baseUrl/api/scan")
                    .get()
                    .header("X-Setup-Key", setupKey)
                    .build()
                val outcome = client.newCall(req).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                    when {
                        res.code == 401 -> ApiResult.Failure(
                            json?.optString("message", "Invalid hotspot password.") ?: "Invalid hotspot password.",
                            "UNAUTHORIZED",
                            401
                        )
                        res.code == 202 || json?.optBoolean("scanning", false) == true -> null
                        !res.isSuccessful || json == null -> ApiResult.Failure(
                            "Scan failed (HTTP ${res.code}).",
                            "HTTP_${res.code}",
                            res.code
                        )
                        else -> {
                            val arr = json.optJSONArray("networks")
                            val list = buildList {
                                if (arr != null) {
                                    for (i in 0 until arr.length()) {
                                        val item = arr.optJSONObject(i) ?: continue
                                        val ssid = item.optString("ssid", "")
                                        if (ssid.isNotEmpty()) {
                                            add(
                                                ScannedWifiNetwork(
                                                    ssid = ssid,
                                                    rssi = item.optInt("rssi", -90),
                                                    secure = item.optBoolean("secure", true)
                                                )
                                            )
                                        }
                                    }
                                }
                            }.sortedByDescending { it.rssi }
                            ApiResult.Success(list)
                        }
                    }
                }
                if (outcome != null) return@withContext outcome
                if (attempt < 7) delay(1000L)
            }
            ApiResult.Failure("Wi-Fi scan timed out. Try again.", "TIMEOUT")
        } catch (_: IOException) {
            ApiResult.Failure("Lost connection to Controller hotspot ($baseUrl).", "UNREACHABLE")
        } catch (e: Exception) {
            ApiResult.Failure(e.message ?: "Unexpected error.", "CLIENT_ERROR")
        }
    }

    suspend fun saveRouterWifi(setupKey: String, ssid: String, password: String): ApiResult<String> =
        postJson("/api/wifi", setupKey, JSONObject().put("ssid", ssid).put("password", password))

    suspend fun updateHotspot(setupKey: String, ssid: String, password: String): ApiResult<String> =
        postJson("/api/ap", setupKey, JSONObject().put("ssid", ssid).put("password", password))

    suspend fun resetHotspot(setupKey: String): ApiResult<String> =
        postJson("/api/ap/reset", setupKey, JSONObject())

    suspend fun turnOffHotspot(setupKey: String): ApiResult<String> =
        postJson("/api/ap/off", setupKey, JSONObject())

    suspend fun updateLdrThresholds(
        setupKey: String,
        onThreshold: Int?,
        offThreshold: Int?,
        reset: Boolean = false
    ): ApiResult<LdrUpdateResult> = withContext(Dispatchers.IO) {
        try {
            val bodyObj = JSONObject().apply {
                if (reset) {
                    put("reset", true)
                } else {
                    put("onThreshold", onThreshold)
                    put("offThreshold", offThreshold)
                }
            }
            val req = Request.Builder()
                .url("$baseUrl/api/ldr")
                .post(bodyObj.toString().toRequestBody(jsonMediaType))
                .header("X-Setup-Key", setupKey)
                .build()
            clientForWifi().newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                val json = runCatching { JSONObject(raw) }.getOrNull()
                val msg = json?.optString("message", "").orEmpty()
                if (res.code == 401) {
                    return@withContext ApiResult.Failure(
                        msg.ifBlank { "Invalid hotspot password." },
                        "UNAUTHORIZED",
                        401
                    )
                }
                if (res.code == 404) {
                    return@withContext ApiResult.Failure(
                        "Controller firmware needs an update to save thresholds locally.",
                        "FIRMWARE_OUTDATED",
                        404
                    )
                }
                if (!res.isSuccessful || json?.optBoolean("ok", false) != true) {
                    return@withContext ApiResult.Failure(
                        msg.ifBlank { "Failed to update thresholds (HTTP ${res.code})." },
                        "HTTP_${res.code}",
                        res.code
                    )
                }
                ApiResult.Success(
                    LdrUpdateResult(
                        message = msg.ifBlank { "Saved to Controller EEPROM." },
                        onThreshold = json.optInt("ldrOnThreshold", onThreshold ?: 100),
                        offThreshold = json.optInt("ldrOffThreshold", offThreshold ?: 50)
                    )
                )
            }
        } catch (_: IOException) {
            ApiResult.Failure("Could not reach Controller hotspot ($baseUrl).", "UNREACHABLE")
        } catch (e: Exception) {
            ApiResult.Failure(e.message ?: "Unexpected error.", "CLIENT_ERROR")
        }
    }

    private suspend fun postJson(path: String, setupKey: String, bodyObj: JSONObject): ApiResult<String> =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url("$baseUrl$path")
                    .post(bodyObj.toString().toRequestBody(jsonMediaType))
                    .header("X-Setup-Key", setupKey)
                    .build()
                clientForWifi().newCall(req).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                    val msg = json?.optString("message", "").orEmpty()
                    if (res.code == 401) {
                        return@withContext ApiResult.Failure(
                            msg.ifBlank { "Invalid hotspot password." },
                            "UNAUTHORIZED",
                            401
                        )
                    }
                    if (!res.isSuccessful || json?.optBoolean("ok", false) != true) {
                        return@withContext ApiResult.Failure(
                            msg.ifBlank { "Request failed (HTTP ${res.code})." },
                            "HTTP_${res.code}",
                            res.code
                        )
                    }
                    ApiResult.Success(msg.ifBlank { "Saved." })
                }
            } catch (_: IOException) {
                ApiResult.Failure("Could not reach Controller hotspot ($baseUrl).", "UNREACHABLE")
            } catch (e: Exception) {
                ApiResult.Failure(e.message ?: "Unexpected error.", "CLIENT_ERROR")
            }
        }
}
