package com.v2ray.ang.omni.panel

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.concurrent.TimeUnit

/**
 * Cloudflare API v4 with the user's own token — the calls the app makes
 * when it creates, repairs or updates the user's own panel. The token is
 * only ever an Authorization header to api.cloudflare.com; it is never
 * logged and never put in a URL.
 */
internal class CloudflareApi(private val token: String) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    data class Account(val id: String, val name: String)
    data class WorkerInfo(val name: String, val modifiedOn: String)
    data class VersionInfo(val id: String, val number: Int, val createdOn: String)

    private fun request(path: String): Request.Builder = Request.Builder()
        .url(API_BASE + path)
        .header("Authorization", "Bearer $token")
        .header("Accept", "application/json")

    /** One API call; returns the `result` payload, throws a Persian error. */
    suspend fun call(
        method: String,
        path: String,
        body: JsonObject? = null,
        bodyArray: JsonArray? = null,
    ): Any? = withContext(Dispatchers.IO) {
        val payload = body?.toString() ?: bodyArray?.toString()
        val builder = request(path)
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            else -> builder.method(
                method,
                (payload ?: "{}").toRequestBody(JSON_MEDIA),
            )
        }
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { parseJsonObject(text) ?: JsonObject() }.getOrNull()
            if (!response.isSuccessful || json?.bool("success", true) == false) {
                throw PanelException(cfError(json, response.code), response.code)
            }
            when {
                json == null -> text
                json.has("result") -> json.get("result")
                else -> json
            }
        }
    }

    suspend fun verifyToken(): String {
        val result = call("GET", "/user/tokens/verify") as? JsonObject
        val status = result?.str("status").orEmpty()
        if (status.isNotBlank() && status != "active") {
            throw PanelException("توکن Cloudflare فعال نیست (وضعیت: $status)")
        }
        return status.ifBlank { "active" }
    }

    suspend fun accounts(): List<Account> {
        val result = call("GET", "/accounts?per_page=50") as? JsonArray ?: return emptyList()
        return buildList {
            for (index in 0 until result.size()) {
                val item = result.objAt(index) ?: continue
                add(Account(item.str("id"), item.str("name")))
            }
        }.filter { it.id.isNotBlank() }
    }

    suspend fun workersSubdomain(accountId: String): String =
        (call("GET", "/accounts/$accountId/workers/subdomain") as? JsonObject)
            ?.str("subdomain").orEmpty()

    suspend fun createWorkersSubdomain(accountId: String, subdomain: String): String =
        (call(
            "PUT", "/accounts/$accountId/workers/subdomain",
            JsonObject().put("subdomain", subdomain),
        ) as? JsonObject)?.str("subdomain").orEmpty()

    suspend fun listWorkers(accountId: String): List<WorkerInfo> {
        val result = call("GET", "/accounts/$accountId/workers/scripts?per_page=100")
            as? JsonArray ?: return emptyList()
        return buildList {
            for (index in 0 until result.size()) {
                val item = result.objAt(index) ?: continue
                add(WorkerInfo(item.str("id"), item.str("modified_on")))
            }
        }.filter { it.name.isNotBlank() }
    }

    /** Script settings (bindings, compatibility); null when the worker is absent. */
    suspend fun workerSettings(accountId: String, workerName: String): JsonObject? = try {
        call("GET", "/accounts/$accountId/workers/scripts/$workerName/settings") as? JsonObject
    } catch (error: PanelException) {
        if (error.status == 404) null else throw error
    }

    suspend fun workerSubdomain(accountId: String, workerName: String): JsonObject? =
        call("GET", "/accounts/$accountId/workers/scripts/$workerName/subdomain") as? JsonObject

    suspend fun setWorkerSubdomain(accountId: String, workerName: String, enabled: Boolean) {
        call(
            "POST", "/accounts/$accountId/workers/scripts/$workerName/subdomain",
            JsonObject().put("enabled", enabled).put("previews_enabled", false),
        )
    }

    suspend fun workerSchedules(accountId: String, workerName: String): JsonArray =
        (call("GET", "/accounts/$accountId/workers/scripts/$workerName/schedules")
            as? JsonObject)?.arr("schedules") ?: JsonArray()

    suspend fun setWorkerSchedules(accountId: String, workerName: String, crons: List<String>) {
        val body = JsonArray().apply { crons.forEach { add(JsonObject().put("cron", it)) } }
        call("PUT", "/accounts/$accountId/workers/scripts/$workerName/schedules", bodyArray = body)
    }

    /** Creates the (empty) worker shell the versions API then deploys into. */
    suspend fun createWorker(accountId: String, workerName: String): String {
        val result = call(
            "POST", "/accounts/$accountId/workers/workers",
            JsonObject()
                .put("name", workerName)
                .put(
                    "subdomain",
                    JsonObject().put("enabled", false).put("previews_enabled", false),
                ),
        ) as? JsonObject
        return result?.str("id").orEmpty()
            .ifBlank { throw PanelException("Cloudflare شناسهٔ ورکر تازه را برنگرداند") }
    }

    /**
     * Uploads one module as a new deployed version of an existing worker id
     * (the panel's proven create path). [metadata] carries
     * main_module/compatibility/bindings; the module itself is attached
     * here, always.
     *
     * Root cause of the 1.0.17 create failure (Cloudflare 10021
     * "No such module: worker.js"): the body was built as
     * `parseJsonObject(metadata) ?: JsonObject().put("modules", …)`, and
     * because the parse always succeeds the Elvis branch never ran, so
     * `modules` was never attached and `main_module: worker.js` pointed
     * at a module that was not uploaded.
     */
    suspend fun deployVersion(
        accountId: String,
        workerId: String,
        script: String,
        metadata: JsonObject,
    ) {
        val body = versionBody(
            metadata,
            Base64.encodeToString(script.toByteArray(Charsets.UTF_8), Base64.NO_WRAP),
        )
        call(
            "POST",
            "/accounts/$accountId/workers/workers/$workerId/versions?deploy=true",
            body,
        )
    }

    /**
     * The versions-API body, exactly the panel installer's shape:
     * main_module, compatibility_date, compatibility_flags, bindings and
     * one `worker.js` module. Nothing else (no exports block, no
     * Durable Object binding) is invented here.
     */
    internal fun versionBody(metadata: JsonObject, moduleBase64: String): JsonObject {
        val body = JsonObject()
            .put("main_module", metadata.str("main_module", "worker.js"))
            .put("compatibility_date", metadata.str("compatibility_date", "2025-01-01"))
            .put(
                "compatibility_flags",
                metadata.arr("compatibility_flags") ?: JsonArray(),
            )
            .put("bindings", metadata.arr("bindings") ?: JsonArray())
        val module = JsonObject()
            .put("name", "worker.js")
            .put("content_type", "application/javascript+module")
            .put("content_base64", moduleBase64)
        body.put("modules", JsonArray().put(module))
        return body
    }

    /**
     * The active version's Durable Object `exports` declarations, read the
     * same way the panel's own upgrade path reads them. An in-place
     * repair/update that omits them is rejected for panels that have a
     * Durable Object class ("Cannot create binding for class … that is
     * not exported", 10061), so repair/update must carry them through.
     * Empty when the worker has no active version yet.
     */
    suspend fun workerExports(accountId: String, workerName: String): JsonObject {
        val workers = call("GET", "/accounts/$accountId/workers/workers") as? JsonArray
            ?: return JsonObject()
        var workerId = ""
        for (index in 0 until workers.size()) {
            val item = workers.objAt(index) ?: continue
            if (item.str("name") == workerName) workerId = item.str("id")
        }
        if (workerId.isBlank()) return JsonObject()
        val deployments = call(
            "GET", "/accounts/$accountId/workers/scripts/$workerName/deployments",
        ) as? JsonObject ?: return JsonObject()
        val first = deployments.arr("deployments")?.objAt(0) ?: return JsonObject()
        val versions = first.arr("versions") ?: return JsonObject()
        var activeId = ""
        var bestPercentage = -1
        for (index in 0 until versions.size()) {
            val item = versions.objAt(index) ?: continue
            val percentage = item.int("percentage", 0)
            if (percentage > bestPercentage) {
                bestPercentage = percentage
                activeId = item.str("version_id")
            }
        }
        if (activeId.isBlank()) return JsonObject()
        val all = call(
            "GET",
            "/accounts/$accountId/workers/workers/$workerId/versions?per_page=100",
        ) as? JsonArray ?: return JsonObject()
        for (index in 0 until all.size()) {
            val item = all.objAt(index) ?: continue
            if (item.str("id") == activeId) {
                return item.obj("exports") ?: JsonObject()
            }
        }
        return JsonObject()
    }

    /**
     * Writes one KV value. Used to keep the central panel's
     * `releases/current` bundle in step with the worker just uploaded, so
     * the panels created from it upgrade to the same bundle instead of
     * failing the panel-match check.
     */
    suspend fun putKvValue(
        accountId: String,
        namespaceId: String,
        key: String,
        value: String,
    ) = withContext(Dispatchers.IO) {
        val encodedKey = java.net.URLEncoder.encode(key, "UTF-8")
            .replace("+", "%20").replace("%2F", "/")
        val request = request(
            "/accounts/$accountId/storage/kv/namespaces/$namespaceId/values/$encodedKey",
        ).put(value.toRequestBody(JS_MEDIA)).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw PanelException(
                    "همگام‌سازی بستهٔ انتشار پنل ناموفق بود (HTTP ${response.code})",
                    response.code,
                )
            }
        }
    }

    /**
     * Reads one KV value; null when the key does not exist. Used by the
     * anti-downgrade guard to read the central panel's
     * `releases/current` bundle before anything overwrites it.
     */
    suspend fun getKvValue(
        accountId: String,
        namespaceId: String,
        key: String,
    ): String? = withContext(Dispatchers.IO) {
        val encodedKey = java.net.URLEncoder.encode(key, "UTF-8")
            .replace("+", "%20").replace("%2F", "/")
        val request = request(
            "/accounts/$accountId/storage/kv/namespaces/$namespaceId/values/$encodedKey",
        ).get().build()
        client.newCall(request).execute().use { response ->
            when {
                response.code == 404 -> null
                !response.isSuccessful -> throw PanelException(
                    "خواندن بستهٔ انتشار پنل ناموفق بود (HTTP ${response.code})؛ " +
                        "برای جلوگیری از دانگرید عملیات متوقف شد",
                    response.code,
                )
                else -> response.body?.string().orEmpty()
            }
        }
    }

    /**
     * Classic multipart script upload (the panel's repair path): replaces the
     * script and metadata of [workerName] in place. With
     * `keep_bindings: ["secret_text"]` in the metadata, existing secrets
     * survive an update; a repair after deletion must pass values explicitly.
     */
    suspend fun uploadScript(
        accountId: String,
        workerName: String,
        script: String,
        metadata: JsonObject,
    ) = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "metadata", "metadata.json",
                metadata.toString().toRequestBody(JSON_MEDIA),
            )
            .addFormDataPart(
                "worker.js", "worker.js",
                script.toRequestBody(JS_MEDIA),
            )
            .build()
        val request = request("/accounts/$accountId/workers/scripts/$workerName")
            .put(body)
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { parseJsonObject(text) ?: JsonObject() }.getOrNull()
            if (!response.isSuccessful || json?.bool("success", true) == false) {
                throw PanelException(cfError(json, response.code), response.code)
            }
        }
    }

    /** Current script source, for backup before a repair or update. */
    suspend fun downloadScript(accountId: String, workerName: String): String =
        withContext(Dispatchers.IO) {
            val request = request("/accounts/$accountId/workers/scripts/$workerName").get().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw PanelException(
                        "دریافت نسخهٔ فعلی ورکر ناموفق بود (HTTP ${response.code})",
                        response.code,
                    )
                }
                val contentType = response.header("content-type").orEmpty()
                val bytes = response.body?.bytes() ?: ByteArray(0)
                if (contentType.contains("multipart/")) {
                    extractModule(bytes, contentType)
                        ?: throw PanelException("بستهٔ چندماژولی ورکر قابل بازیابی خودکار نیست")
                } else {
                    String(bytes, Charsets.UTF_8)
                }
            }
        }

    suspend fun deleteWorker(accountId: String, workerName: String) {
        call("DELETE", "/accounts/$accountId/workers/scripts/$workerName")
    }

    /** Delete one Worker secret by name (legacy-secret cleanup). */
    suspend fun deleteSecret(accountId: String, workerName: String, secretName: String) {
        call(
            "DELETE",
            "/accounts/$accountId/workers/scripts/$workerName/secrets/$secretName",
        )
    }

    suspend fun listVersions(accountId: String, workerName: String): List<VersionInfo> {
        val result = call(
            "GET",
            "/accounts/$accountId/workers/scripts/$workerName/versions?per_page=20",
        ) as? JsonObject
        val items = result?.arr("items") ?: return emptyList()
        return buildList {
            for (index in 0 until items.size()) {
                val item = items.objAt(index) ?: continue
                add(
                    VersionInfo(
                        id = item.str("id"),
                        number = item.int("number", 0),
                        createdOn = item.obj("metadata")
                            ?.str("created_on").orEmpty(),
                    )
                )
            }
        }.filter { it.id.isNotBlank() }
    }

    /** Rollback: deploy an older version at 100%. */
    suspend fun deployExistingVersion(accountId: String, workerName: String, versionId: String) {
        call(
            "POST", "/accounts/$accountId/workers/scripts/$workerName/deployments",
            JsonObject()
                .put("strategy", "percentage")
                .put(
                    "versions",
                    JsonArray().put(
                        JsonObject().put("version_id", versionId).put("percentage", 100)
                    ),
                ),
        )
    }

    suspend fun createD1(accountId: String, name: String): String {
        val result = call(
            "POST", "/accounts/$accountId/d1/database",
            JsonObject().put("name", name),
        ) as? JsonObject
        return result?.str("uuid")?.takeIf { it.isNotBlank() }
            ?: result?.str("id").orEmpty()
                .ifBlank { throw PanelException("Cloudflare شناسهٔ D1 را برنگرداند") }
    }

    suspend fun deleteD1(accountId: String, databaseId: String) {
        call("DELETE", "/accounts/$accountId/d1/database/$databaseId")
    }

    /** One D1 query with bound parameters; returns the first result's rows. */
    suspend fun d1Query(
        accountId: String,
        databaseId: String,
        sql: String,
        params: List<String> = emptyList(),
    ): JsonArray {
        val body = JsonObject().put("sql", sql)
        if (params.isNotEmpty()) body.put("params", jsonArrayOfStrings(params))
        val result = call(
            "POST", "/accounts/$accountId/d1/database/$databaseId/query", body,
        ) as? JsonArray
        return result?.objAt(0)?.arr("results") ?: JsonArray()
    }

    suspend fun createKvNamespace(accountId: String, title: String): String {
        val result = call(
            "POST", "/accounts/$accountId/storage/kv/namespaces",
            JsonObject().put("title", title),
        ) as? JsonObject
        return result?.str("id").orEmpty()
            .ifBlank { throw PanelException("Cloudflare شناسهٔ KV را برنگرداند") }
    }

    suspend fun listKvNamespaces(accountId: String): List<Pair<String, String>> {
        val result = call("GET", "/accounts/$accountId/storage/kv/namespaces?per_page=100")
            as? JsonArray ?: return emptyList()
        return buildList {
            for (index in 0 until result.size()) {
                val item = result.objAt(index) ?: continue
                add(item.str("id") to item.str("title"))
            }
        }.filter { it.first.isNotBlank() }
    }

    private fun cfError(json: JsonObject?, status: Int): String {
        val messages = buildList {
            val errors = json?.arr("errors")
            if (errors != null) {
                for (index in 0 until errors.size()) {
                    val item = errors.objAt(index) ?: continue
                    val code = item.int("code", 0)
                    val message = item.str("message")
                    if (message.isNotBlank()) {
                        add(if (code != 0) "$message (کد $code)" else message)
                    }
                }
            }
        }
        val detail = messages.joinToString(" | ").take(500)
        return when {
            status == 401 || status == 403 ->
                "Cloudflare توکن را قبول نکرد یا دسترسی‌اش برای این کار کافی نیست" +
                    if (detail.isNotBlank()) ": $detail" else ""
            detail.isNotBlank() -> "Cloudflare: $detail"
            else -> "Cloudflare پاسخ HTTP $status داد"
        }
    }

    companion object {
        private const val API_BASE = "https://api.cloudflare.com/client/v4"
        private val JSON_MEDIA = "application/json".toMediaType()
        private val JS_MEDIA = "application/javascript+module".toMediaType()

        /** The single JS module out of a multipart script download, if any. */
        internal fun extractModule(bytes: ByteArray, contentType: String): String? {
            val boundary = contentType.substringAfter("boundary=", "")
                .trim().trim('"')
            if (boundary.isBlank()) return null
            val text = String(bytes, Charsets.UTF_8)
            val parts = text.split("--$boundary")
            val modules = parts.filter { part ->
                val name = Regex("""name="([^"]+)"""").find(part)?.groupValues?.get(1)
                name != null && name != "metadata" &&
                    (name.endsWith(".js") || name.endsWith(".mjs"))
            }
            if (modules.size != 1) return null
            val part = modules.single()
            val bodyStart = part.indexOf("\r\n\r\n")
            if (bodyStart < 0) return null
            return part.substring(bodyStart + 4).trimEnd('\r', '\n')
        }
    }
}
