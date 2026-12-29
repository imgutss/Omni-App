package com.v2ray.ang.omni.panel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.google.gson.JsonObject
import java.util.concurrent.TimeUnit

/**
 * The panel worker's own API, with the admin session cookie the panel itself
 * issues (`omni_sid`). This is the same surface the panel web UI uses, so
 * managing users, building configs and the WARP/MASQUE studio from the app
 * changes nothing about how the live panel or its bot behave.
 */
internal class PanelApi(val baseUrl: String, sessionCookie: String = "") {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    @Volatile
    private var sessionCookie: String = PanelLogic.sessionCookieOf(sessionCookie)

    val signedIn: Boolean get() = sessionCookie.isNotBlank()

    /** Session cookie pair for direct entry in the in-app WebView. */
    fun sessionCookiePair(): String = sessionCookie

    private fun request(path: String): Request.Builder {
        val builder = Request.Builder()
            .url(baseUrl.trimEnd('/') + path)
            .header("Accept", "application/json")
            .header("x-omni-csrf", "1")
        if (sessionCookie.isNotBlank()) builder.header("Cookie", sessionCookie)
        return builder
    }

    /** One JSON call; the panel's own Persian error is surfaced as-is. */
    suspend fun call(method: String, path: String, body: JsonObject? = null): JsonObject =
        withContext(Dispatchers.IO) {
            val builder = request(path)
            when (method) {
                "GET" -> builder.get()
                "DELETE" -> builder.delete()
                else -> builder.method(
                    method,
                    (body?.toString() ?: "{}").toRequestBody(JSON_MEDIA),
                )
            }
            client.newCall(builder.build()).execute().use { response ->
                captureCookie(response.headers("set-cookie"))
                val text = response.body?.string().orEmpty()
                val json = runCatching { parseJsonObject(text) ?: JsonObject() }.getOrNull()
                    ?: throw PanelException(
                        "پنل پاسخ JSON نداد (HTTP ${response.code})" +
                            if (response.code == 1101) " — خطای 1101 ورکر" else "",
                        response.code,
                    )
                if (!response.isSuccessful || json.bool("ok", true) == false) {
                    val message = json.str("error").ifBlank {
                        "پنل پاسخ HTTP ${response.code} داد"
                    }
                    throw PanelException(message, response.code)
                }
                json
            }
        }

    private fun captureCookie(headers: List<String>) {
        for (header in headers) {
            val pair = header.substringBefore(';').trim()
            if (pair.startsWith("omni_sid=") && pair.length > "omni_sid=".length) {
                sessionCookie = pair
            }
        }
    }

    suspend fun whoami(): JsonObject = call("GET", "/api/whoami")

    suspend fun version(): JsonObject = runCatching { call("GET", "/api/version") }
        .getOrDefault(JsonObject())

    /** First-run setup of a panel this app just created. */
    suspend fun setup(username: String, password: String): JsonObject =
        call(
            "POST", "/api/setup",
            JsonObject().put("username", username).put("password", password),
        )

    /**
     * Admin sign-in. A wrong stored username (the panel's admin is often
     * not called what the user typed when adding the panel) falls back to
     * the panel's own single-account login, exactly like its web form.
     */
    suspend fun login(username: String, password: String): JsonObject {
        val name = username.trim()
        return try {
            call(
                "POST", "/api/login",
                JsonObject().put("username", name).put("password", password),
            )
        } catch (error: PanelException) {
            if (name.isBlank() || error.status != 401) throw error
            sessionCookie = ""
            call(
                "POST", "/api/login",
                JsonObject().put("username", "").put("password", password),
            )
        }
    }

    /** True when the restored session cookie is a live admin session. */
    suspend fun sessionIsAdmin(): Boolean {
        if (sessionCookie.isBlank()) return false
        val me = runCatching { whoami() }.getOrNull() ?: return false
        return me.str("role") == "admin" && me.str("username").isNotBlank()
    }

    /** Panel backup JSON (users + settings), the bot's «بکاپ دیتابیس». */
    suspend fun backup(): String = withContext(Dispatchers.IO) {
        val request = request("/api/backup").get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw PanelException(
                    "بکاپ پنل گرفته نشد (HTTP ${response.code})", response.code,
                )
            }
            response.body?.string().orEmpty()
        }
    }

    suspend fun restoreBackup(payload: String): JsonObject =
        call("POST", "/api/backup", parseJsonObject(payload) ?: JsonObject())

    suspend fun settings(): JsonObject = call("GET", "/api/settings")

    suspend fun putSettings(patch: JsonObject): JsonObject =
        call("PUT", "/api/settings", patch)

    suspend fun changePassword(current: String, next: String): JsonObject =
        call(
            "POST", "/api/password",
            JsonObject().put("current", current).put("next", next),
        )

    // ── WARP / MASQUE studio ────────────────────────────────────────────────

    suspend fun warpStatus(): JsonObject = call("GET", "/api/gaming/warp/status")

    suspend fun warpGenerate(force: Boolean = false): JsonObject =
        call("POST", "/api/gaming/warp/generate", JsonObject().put("force", force))

    suspend fun masqueStatus(): JsonObject = call("GET", "/api/masque/status")

    suspend fun masqueRegister(): JsonObject =
        call("POST", "/api/masque/register", JsonObject())

    /** MASQUE links in the rocket shape the app parses into a profile. */
    suspend fun masqueGenerate(mode: String = "h2"): JsonObject =
        call(
            "POST", "/api/masque/generate",
            JsonObject()
                .put("client", "rocket")
                .put("mode", mode)
                .put("count", 1),
        )

    // ── Exit route / relays ─────────────────────────────────────────────────

    suspend fun meshBoard(): JsonObject = call("GET", "/api/mesh/board")

    /** Probes an exit endpoint from the worker; does not save anything. */
    suspend fun meshExitProbe(endpoint: String): JsonObject =
        call("POST", "/api/mesh/exit", JsonObject().put("ep", endpoint))

    /** Saves the exit endpoint on the panel's WARP/game route. */
    suspend fun meshApply(endpoint: String): JsonObject =
        call(
            "POST", "/api/mesh/apply",
            JsonObject().put("ep", endpoint).put("mode", "game"),
        )

    /** The panel's relay bridges (Deno/Render/Falix/Railway/Arvan/BotHost). */
    suspend fun bridges(): JsonObject = call("GET", "/api/bridge")

    suspend fun vercelRelays(): JsonObject = call("GET", "/api/vercel-relays")

    companion object {
        private val JSON_MEDIA = "application/json".toMediaType()

        /** Raw subscription body from the user's own subscription link. */
        suspend fun fetchSubscription(url: String): String = withContext(Dispatchers.IO) {
            val client = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder()
                .url(url.trim())
                .header("Accept", "text/plain, */*")
                .header("User-Agent", "Omni")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw PanelException(
                        "اشتراک گرفته نشد (HTTP ${response.code})", response.code,
                    )
                }
                response.body?.string().orEmpty()
                    .ifBlank { throw PanelException("اشتراک خالی برگشت") }
            }
        }

        private fun encode(value: String): String =
            java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        /**
         * Live health, read exactly like the bot's doctor: `/healthz` must
         * answer `ok` and `/api/whoami` must answer with the database up.
         * Read-only: checking a panel never changes it.
         */
        suspend fun health(baseUrl: String): PanelHealth = withContext(Dispatchers.IO) {
            val client = OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
            fun probe(path: String): Pair<Int, String> = try {
                val request = Request.Builder()
                    .url(baseUrl.trimEnd('/') + path)
                    .header("cache-control", "no-cache")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    response.code to response.body?.string().orEmpty()
                }
            } catch (error: Exception) {
                0 to (error.message ?: error.javaClass.simpleName)
            }
            val (workerStatus, edgeText) = probe("/healthz")
            val (apiStatus, apiText) = probe("/api/whoami")
            val info = runCatching { parseJsonObject(apiText) }.getOrNull()
            val workerOk = workerStatus in 200..299 && edgeText.trim() == "ok"
            val dbOk = apiStatus in 200..299 && info?.bool("ok", false) == true
            val installed = info?.bool("installed", false) == true
            val state = when {
                !workerOk -> "offline"
                !dbOk -> "degraded"
                !installed -> "setup"
                else -> "healthy"
            }
            val versionJson = if (workerOk) {
                val (_, versionText) = probe("/api/version")
                runCatching { parseJsonObject(versionText) }.getOrNull()
            } else {
                null
            }
            val version = listOf(
                versionJson?.str("version").orEmpty(),
                versionJson?.str("v").orEmpty(),
            ).firstOrNull { it.isNotBlank() }.orEmpty()
            val revision = versionJson?.int("rev", 0) ?: 0
            val buildMd5 = versionJson?.str("md5").orEmpty()
            PanelHealth(
                state = state,
                workerOk = workerOk,
                dbOk = dbOk,
                installed = installed,
                workerStatus = workerStatus,
                apiStatus = apiStatus,
                panelName = info?.str("panelName")?.ifBlank { "Omni" } ?: "Omni",
                version = version,
                revision = revision,
                buildMd5 = buildMd5,
                detail = when {
                    workerStatus == 1101 || edgeText.contains("1101") ->
                        "خطای 1101 ورکر دیده شد"
                    !workerOk && edgeText.isNotBlank() -> edgeText.take(200)
                    !dbOk && apiText.isNotBlank() -> apiText.take(200)
                    else -> ""
                },
            )
        }
    }
}
