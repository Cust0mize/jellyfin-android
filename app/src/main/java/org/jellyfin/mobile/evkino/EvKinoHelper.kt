package org.jellyfin.mobile.evkino

import android.content.Intent
import android.webkit.JavascriptInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.BuildConfig
import org.jellyfin.mobile.MainViewModel
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class DeepLinkTarget(
    val itemId: String?,
    val serverId: String?,
    val authCode: String?,
)

data class RedeemedAuth(
    val serverUrl: String,
    val serverId: String,
    val userId: String,
    val accessToken: String,
    val credentialsJson: String,
)

data class DeepLinkAction(
    val reloadWithCreds: Boolean,
    val itemId: String?,
    val serverId: String?,
)

object EvKinoHelper {
    val DEFAULT_SERVER_URL: String get() = BuildConfig.EVKINO_SERVER_URL.trim().trimEnd('/')
    val LAN_SERVER_URL: String get() = BuildConfig.EVKINO_LAN_SERVER_URL.trim().trimEnd('/')
    val DEFAULT_SERVER_ID: String get() = BuildConfig.EVKINO_SERVER_ID.trim()
    private val APP_HOST: String get() = BuildConfig.EVKINO_APP_HOST.trim().lowercase()
    private val REDEEM_URL: String get() = "https://${BuildConfig.EVKINO_APP_HOST.trim()}/api/redeem"
    private val SAFE_ID = Regex("[^a-zA-Z0-9_-]")

    fun sanitizeId(raw: String?): String? {
        val cleaned = raw?.replace(SAFE_ID, "")?.take(64).orEmpty()
        return cleaned.ifEmpty { null }
    }

    fun isLanUrl(url: String?): Boolean {
        val lan = LAN_SERVER_URL
        if (lan.isBlank() || url.isNullOrBlank()) return false
        return url.trim().trimEnd('/').equals(lan, ignoreCase = true)
    }

    fun buildCredentialsJson(
        serverUrl: String,
        serverId: String,
        userId: String,
        accessToken: String,
    ): String {
        val normalizedUrl = serverUrl.trim().trimEnd('/')
        val normalizedUserId = userId.trim().replace("-", "")
        val safeServerId = sanitizeId(serverId) ?: DEFAULT_SERVER_ID
        val serverObj = JSONObject().apply {
            put("ManualAddress", normalizedUrl)
            put("LastConnectionMode", 2)
            put("Id", safeServerId)
            put("UserId", normalizedUserId)
            put("AccessToken", accessToken)
            put("DateLastAccessed", System.currentTimeMillis())
        }
        return JSONObject().apply {
            put("Servers", JSONArray().put(serverObj))
        }.toString()
    }

    /**
     * Pick LAN server URL if reachable within ~400ms and verified by exact EVKINO_SERVER_ID;
     * otherwise fall back to CrazeDNS public URL.
     */
    suspend fun resolveBestServerUrl(): String = withContext(Dispatchers.IO) {
        val lanUrl = LAN_SERVER_URL
        val expectedId = DEFAULT_SERVER_ID
        if (lanUrl.isBlank() || expectedId.isBlank()) {
            return@withContext DEFAULT_SERVER_URL
        }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$lanUrl/System/Info/Public").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 350
                readTimeout = 400
                useCaches = false
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (body.isNotBlank()) {
                    val actualId = JSONObject(body).optString("Id", "").trim()
                    if (actualId.equals(expectedId, ignoreCase = true)) {
                        Timber.i("EvKino: using LAN server %s (verified Id)", lanUrl)
                        return@withContext lanUrl
                    }
                    Timber.w("EvKino: LAN endpoint ServerId mismatch (%s != %s), staying on WAN", actualId, expectedId)
                }
            }
        } catch (e: Exception) {
            Timber.d("EvKino: LAN probe unavailable (%s), using WAN", e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
        DEFAULT_SERVER_URL
    }

    fun parseIntent(intent: Intent?): DeepLinkTarget? {
        val uri = intent?.data ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: ""
        val valid = (scheme == "evkino") || (scheme == "https" && host == APP_HOST)
        if (!valid) return null

        val itemId = sanitizeId(uri.getQueryParameter("id"))
        val serverId = sanitizeId(uri.getQueryParameter("server")) ?: DEFAULT_SERVER_ID
        val authCode = sanitizeId(uri.getQueryParameter("c"))
        if (itemId == null && authCode == null) return null
        return DeepLinkTarget(itemId = itemId, serverId = serverId, authCode = authCode)
    }

    fun buildTargetUrl(serverUrl: String, itemId: String?, serverId: String?): String {
        val base = serverUrl.trimEnd('/')
        val cleanId = sanitizeId(itemId)
        val cleanSrv = sanitizeId(serverId) ?: DEFAULT_SERVER_ID
        return if (cleanId != null) {
            "$base/web/#!/details?id=$cleanId&serverId=$cleanSrv"
        } else {
            "$base/web/"
        }
    }

    suspend fun redeemCode(code: String): RedeemedAuth? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val encoded = URLEncoder.encode(code, "UTF-8")
            conn = (URL("$REDEEM_URL?c=$encoded").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/json")
            }
            val status = conn.responseCode
            val body = (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()
                ?.use { it.readText() }
                .orEmpty()

            if (status !in 200..299 || body.isBlank()) {
                Timber.w("EvKino redeem failed: HTTP %d %s", status, body.take(120))
                return@withContext null
            }

            val json = JSONObject(body)
            val serverUrl = json.optString("serverUrl", DEFAULT_SERVER_URL).trimEnd('/')
            val serverId = sanitizeId(json.optString("serverId", DEFAULT_SERVER_ID)) ?: DEFAULT_SERVER_ID
            val userId = json.optString("userId", "").trim()
            val accessToken = json.optString("accessToken", "").trim()
            if (userId.isBlank() || accessToken.isBlank()) return@withContext null

            val creds = buildCredentialsJson(serverUrl, serverId, userId, accessToken)

            RedeemedAuth(
                serverUrl = serverUrl,
                serverId = serverId,
                userId = userId,
                accessToken = accessToken,
                credentialsJson = creds,
            )
        } catch (e: Exception) {
            Timber.e(e, "EvKino redeemCode error")
            null
        } finally {
            conn?.disconnect()
        }
    }
}

class EvKinoBridge(private val mainViewModel: MainViewModel) {
    @JavascriptInterface
    fun consumePendingCredentials(): String? = mainViewModel.consumePendingCredentials()
}
