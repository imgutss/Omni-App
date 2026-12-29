package com.v2ray.ang.omni

import android.content.Context
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.TrojanFmt
import com.v2ray.ang.fmt.VlessFmt
import com.v2ray.ang.fmt.VmessFmt
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.vm.SubEditRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** Hub operations over the existing subscription database; there is no central Omni panel. */
class OmniHubRepository(context: Context) {
    private val appContext = context.applicationContext
    private val store = OmniPanelStore(appContext)
    private val subscriptions = SubEditRepository()
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    suspend fun panels(): List<OmniPanel> = withContext(Dispatchers.IO) { store.load() }

    suspend fun remove(panel: OmniPanel): Unit = withContext(Dispatchers.IO) {
        if (!subscriptions.deleteSubscription(panel.subscriptionId)) {
            throw OmniHubException("The panel could not be removed; its subscription was left intact")
        }
        store.remove(panel.id)
    }

    suspend fun scopedScopes(panel: OmniPanel): Set<String> = withContext(Dispatchers.IO) {
        store.scopedSession(panel.id)?.scopes ?: emptySet()
    }

    suspend fun scopedSessionInfo(panel: OmniPanel): OmniScopedSessionInfo? = withContext(Dispatchers.IO) {
        store.scopedSessionInfo(panel.id)
    }

    /** Local-only erasure for expired/offline sessions; this never claims a server-side revoke. */
    suspend fun forgetScopedSession(panel: OmniPanel): Unit = withContext(Dispatchers.IO) {
        store.removeScopedSession(panel.id)
    }

    /** Publishes only through the token-bound Scanner Pack route; no administrator fallback exists. */
    suspend fun publishScannerPack(panel: OmniPanel, profiles: List<ProfileItem>): OmniScannerPublishResult = withContext(Dispatchers.IO) {
        require(profiles.size <= 2000) { "Up to 2000 configurations are allowed" }
        val session = requireScoped(panel, "scanner:publish")
        val uris = profiles.map { profile ->
            when (profile.configType) {
                EConfigType.VLESS -> VlessFmt.toUri(profile)
                EConfigType.VMESS -> VmessFmt.toUri(profile)
                EConfigType.TROJAN -> TrojanFmt.toUri(profile)
                else -> throw OmniHubException("Only VLESS, VMess and Trojan Scanner Pack entries are supported")
            }.also { uri -> if (uri.isBlank()) throw OmniHubException("A built configuration could not be serialized") }
        }
        val body = JSONObject().put("uris", JSONArray(uris)).toString().toRequestBody(JSON)
        val response = try {
            client.newCall(Request.Builder()
                .url("${panel.baseUrl}/api/app/scanner-packs")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer ${session.accessToken}")
                .post(body)
                .build()).execute()
        } catch (error: Exception) {
            throw networkFailure(error)
        }
        response.use {
            val text = it.body.string()
            if (!it.isSuccessful) throw OmniHubException("Scanner Publish refused: HTTP ${it.code}", it.code)
            val json = runCatching { JSONObject(text) }.getOrElse { throw OmniHubException("Scanner Publish returned invalid JSON") }
            if (!json.optBoolean("ok", false)) throw OmniHubException("Scanner Publish was not accepted")
            OmniScannerPublishResult(
                count = json.optInt("count", 0),
                group = json.optString("group", "scanner"),
                otherGroupsPreserved = json.optBoolean("otherGroupsPreserved", false),
                relaysUnchanged = json.optBoolean("relaysUnchanged", false),
            )
        }
    }

    suspend fun revokeScoped(panel: OmniPanel): Unit = withContext(Dispatchers.IO) {
        val session = store.scopedSession(panel.id)
            ?: throw OmniHubException("No active scoped session exists; use local Forget if the token expired")
        val response = try {
            client.newCall(Request.Builder()
                .url("${panel.baseUrl}/api/app/revoke")
                .header("Authorization", "Bearer ${session.accessToken}")
                .post("{}".toRequestBody(JSON))
                .build()).execute()
        } catch (error: Exception) {
            throw networkFailure(error)
        }
        response.use {
            if (!it.isSuccessful) throw OmniHubException("Scoped revoke refused: HTTP ${it.code}", it.code)
        }
        store.removeScopedSession(panel.id)
    }

    /** Reads panel templates without importing them or changing the local subscription. */
    suspend fun readScopedTemplates(panel: OmniPanel): OmniScopedTemplates = withContext(Dispatchers.IO) {
        val session = requireScoped(panel, "templates:read")
        val response = try {
            client.newCall(Request.Builder()
                .url("${panel.baseUrl}/api/app/templates")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer ${session.accessToken}")
                .get()
                .build()).execute()
        } catch (error: Exception) {
            throw networkFailure(error)
        }
        response.use {
            val text = it.body.string()
            if (!it.isSuccessful) throw OmniHubException("Template read refused: HTTP ${it.code}", it.code)
            val json = runCatching { JSONObject(text) }.getOrElse { throw OmniHubException("Template read returned invalid JSON") }
            if (!json.optBoolean("ok", false)) throw OmniHubException("Template read was not accepted")
            val userUuid = json.optString("user_uuid")
            if (userUuid != session.userUuid) throw OmniHubException("Template response belongs to a different panel user")
            val subscriptionUrl = json.optString("subscription_url")
            val parsedSubscription = validateUrl(subscriptionUrl, panel.allowInsecure)
            if (originOf(parsedSubscription) != originOf(validateUrl(panel.baseUrl, panel.allowInsecure))) {
                throw OmniHubException("Template response returned a different panel subscription")
            }
            val array = json.optJSONArray("templates") ?: JSONArray()
            if (array.length() > 128) throw OmniHubException("Template response has too many groups")
            val groups = buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: throw OmniHubException("Template response contains an invalid group")
                    val source = item.optString("source").trim()
                    if (source.isEmpty()) throw OmniHubException("Template response contains an unnamed group")
                    val uriArray = item.optJSONArray("uris") ?: JSONArray()
                    if (uriArray.length() > 2000) throw OmniHubException("Template group has too many configurations")
                    val uris = buildList {
                        for (uriIndex in 0 until uriArray.length()) {
                            val uri = uriArray.optString(uriIndex)
                            if (uri.isBlank() || uri.length > 32_768) throw OmniHubException("Template response contains an invalid configuration")
                            add(uri)
                        }
                    }
                    add(OmniScopedTemplateGroup(source, uris))
                }
            }
            OmniScopedTemplates(userUuid, json.optString("username"), subscriptionUrl, groups)
        }
    }

    /** Sends only explicit app/device metadata; configurations, URLs and tokens are never included. */
    suspend fun reportDevice(panel: OmniPanel, appVersion: String, device: String, androidVersion: String): Unit = withContext(Dispatchers.IO) {
        val session = requireScoped(panel, "device:report")
        if (appVersion.length > 40 || device.length > 80 || androidVersion.length > 20) {
            throw OmniHubException("Device report metadata is too long")
        }
        val body = JSONObject()
            .put("app_version", appVersion)
            .put("device", device)
            .put("android", androidVersion)
            .toString().toRequestBody(JSON)
        val response = try {
            client.newCall(Request.Builder()
                .url("${panel.baseUrl}/api/app/device-report")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer ${session.accessToken}")
                .post(body)
                .build()).execute()
        } catch (error: Exception) {
            throw networkFailure(error)
        }
        response.use {
            val text = it.body.string()
            if (!it.isSuccessful) throw OmniHubException("Device report refused: HTTP ${it.code}", it.code)
            val json = runCatching { JSONObject(text) }.getOrElse { throw OmniHubException("Device report returned invalid JSON") }
            if (!json.optBoolean("ok", false)) throw OmniHubException("Device report was not accepted")
        }
    }

    private fun requireScoped(panel: OmniPanel, scope: String): OmniScopedSession {
        val session = store.scopedSession(panel.id)
            ?: throw OmniHubException("This panel has no scoped device session")
        if (!session.hasScope(scope, System.currentTimeMillis())) {
            throw OmniHubException("This panel session has no active $scope capability")
        }
        return session
    }

    suspend fun sync(panel: OmniPanel): Int = withContext(Dispatchers.IO) {
        val subscription = MmkvManager.decodeSubscription(panel.subscriptionId)
            ?: throw OmniHubException("The panel subscription no longer exists")
        val result = AngConfigManager.updateConfigViaSub(SubscriptionCache(panel.subscriptionId, subscription))
        if (result.successCount <= 0 || result.configCount <= 0) {
            throw OmniHubException("Sync failed: no valid configurations were received")
        }
        store.replace(
            panel.copy(
                lastSyncAt = System.currentTimeMillis(),
                lastStatus = OmniPanelStatus.READY.name,
                lastStatusDetail = "Subscription sync succeeded: ${result.configCount} configurations",
            )
        )
        result.configCount
    }

    suspend fun check(panel: OmniPanel): OmniPanelHealth = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val health = try {
            val response = client.newCall(
                Request.Builder()
                    .url("${panel.baseUrl}/api/version")
                    .header("Accept", "application/json")
                    .get()
                    .build()
            ).execute()
            response.use {
                val elapsed = elapsedMillis(started)
                val status = when (it.code) {
                    in 200..299 -> OmniPanelStatus.READY
                    401, 403 -> OmniPanelStatus.AUTH_OR_EDGE_REFUSED
                    404 -> OmniPanelStatus.NOT_FOUND
                    408, 504 -> OmniPanelStatus.TIMEOUT
                    else -> OmniPanelStatus.HTTP_ERROR
                }
                OmniPanelHealth(
                    status = status,
                    httpStatus = it.code,
                    elapsedMillis = elapsed,
                    rawDetail = "HTTP ${it.code} ${it.message}; ${elapsed} ms; endpoint=/api/version",
                )
            }
        } catch (error: Exception) {
            val status = when (error) {
                is SocketTimeoutException -> OmniPanelStatus.TIMEOUT
                is UnknownHostException -> OmniPanelStatus.DNS_ERROR
                is SSLException -> OmniPanelStatus.TLS_ERROR
                else -> OmniPanelStatus.NETWORK_ERROR
            }
            OmniPanelHealth(
                status = status,
                elapsedMillis = elapsedMillis(started),
                rawDetail = "${error.javaClass.simpleName}; ${elapsedMillis(started)} ms",
            )
        }
        runCatching {
            store.replace(
                panel.copy(
                    lastStatus = health.status.name,
                    lastStatusDetail = health.rawDetail,
                    lastCheckedAt = System.currentTimeMillis(),
                )
            )
        }
        health
    }

    private fun validateUrl(raw: String, allowInsecure: Boolean): HttpUrl {
        val url = raw.trim().toHttpUrlOrNull() ?: throw OmniHubException("Enter a valid HTTP(S) URL")
        if (url.scheme !in setOf("http", "https")) throw OmniHubException("Only HTTP(S) panel URLs are supported")
        if (!allowInsecure && url.scheme == "http") {
            throw OmniHubException("HTTPS is required; enable insecure HTTP only for a trusted local panel")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw OmniHubException("Credentials must not be embedded in the URL")
        }
        return url
    }

    private fun originOf(url: HttpUrl): String =
        url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().trimEnd('/')

    private fun networkFailure(error: Exception): OmniHubException = when (error) {
        // Exception messages may contain the complete subscription URL; keep them out of UI and persisted status.
        is SocketTimeoutException -> OmniHubException("Panel timeout: no response")
        is UnknownHostException -> OmniHubException("DNS failed: host not found")
        is SSLException -> OmniHubException("TLS failed: handshake failed")
        is IOException -> OmniHubException("Network failed: I/O error")
        else -> OmniHubException("Panel request failed: ${error.javaClass.simpleName}")
    }

    private fun elapsedMillis(started: Long): Long = (System.nanoTime() - started) / 1_000_000L

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
