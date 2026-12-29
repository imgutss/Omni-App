package com.v2ray.ang.omni

import android.content.Context
import android.net.ConnectivityManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.InetAddress
import java.util.UUID
import kotlin.math.roundToLong

/**
 * Item 11: the network half of the Checker. Every function performs the real request it claims
 * to, on the client it is handed — the caller decides proxy-vs-direct and labels it honestly in
 * the UI. Nothing here fabricates a number when a request fails; failures come back as failures.
 */
object OmniCheckerProbe {

    data class ExitInfo(
        val ip: String,
        val country: String,
        val region: String,
        val city: String,
        val isp: String,
        val asn: String,
        val elapsedMs: Long,
    )

    /** Exit IP + location from the app's configured IP API (the same one Doctor uses). */
    suspend fun exitInfo(client: OkHttpClient, url: String): ExitInfo = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val body = client.newCall(
            Request.Builder().url(url).header("Accept", "application/json").get().build()
        ).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            response.body?.string().orEmpty()
        }
        val json = JSONObject(body)
        fun first(vararg keys: String): String =
            keys.firstNotNullOfOrNull { key -> json.optString(key).takeIf { it.isNotBlank() } }.orEmpty()
        val location = json.optJSONObject("location")
        val ip = first("ip", "clientIp", "ip_addr", "query")
        if (ip.isBlank()) error("IP API returned no address")
        ExitInfo(
            ip = ip,
            country = first("country_name", "country", "country_code", "countryCode")
                .ifBlank { location?.optString("country_code").orEmpty() },
            region = first("region", "region_name", "state"),
            city = first("city"),
            isp = first("isp", "org", "organization", "as_name"),
            asn = first("asn", "as"),
            elapsedMs = elapsedMs(started),
        )
    }

    data class PingResult(val samplesMs: List<Long>, val failures: Int) {
        val bestMs: Long? get() = samplesMs.minOrNull()
        val medianMs: Long?
            get() = samplesMs.sorted().takeIf { it.isNotEmpty() }?.let { it[it.size / 2] }
        val jitterMs: Long
            get() = if (samplesMs.size < 2) 0L
            else samplesMs.zipWithNext { a, b -> kotlin.math.abs(b - a) }.average().roundToLong()
    }

    /** [count] timed HTTPS requests to a generate-204 endpoint on [client]'s path. */
    suspend fun ping(client: OkHttpClient, count: Int = 5): PingResult = withContext(Dispatchers.IO) {
        val samples = mutableListOf<Long>()
        var failures = 0
        repeat(count) {
            val started = System.nanoTime()
            val ok = runCatching {
                client.newCall(
                    Request.Builder().url("https://www.gstatic.com/generate_204").get().build()
                ).execute().use { it.code in 200..399 }
            }.getOrDefault(false)
            if (ok) samples += elapsedMs(started) else failures++
        }
        PingResult(samples, failures)
    }

    data class SpeedResult(val bytes: Long, val elapsedMs: Long) {
        val megabitsPerSecond: Double
            get() = if (elapsedMs <= 0L) 0.0 else bytes * 8.0 / (elapsedMs / 1000.0) / 1_000_000.0
    }

    /** Downloads [bytes] from Cloudflare's speed endpoint and times the body, not just headers. */
    suspend fun download(client: OkHttpClient, bytes: Int = 4 * 1024 * 1024): SpeedResult =
        withContext(Dispatchers.IO) {
            val started = System.nanoTime()
            var read = 0L
            client.newCall(
                Request.Builder().url("https://speed.cloudflare.com/__down?bytes=$bytes").get().build()
            ).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                val buffer = ByteArray(64 * 1024)
                response.body?.byteStream()?.use { stream ->
                    while (true) {
                        val chunk = stream.read(buffer)
                        if (chunk < 0) break
                        read += chunk
                    }
                }
            }
            if (read <= 0L) error("Download returned no data")
            SpeedResult(read, elapsedMs(started))
        }

    /** Uploads [bytes] of zeroes to Cloudflare's speed endpoint and times the whole call. */
    suspend fun upload(client: OkHttpClient, bytes: Int = 1024 * 1024): SpeedResult =
        withContext(Dispatchers.IO) {
            val started = System.nanoTime()
            val body = ByteArray(bytes).toRequestBody("application/octet-stream".toMediaType())
            client.newCall(
                Request.Builder().url("https://speed.cloudflare.com/__up").post(body).build()
            ).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                response.body?.string()
            }
            SpeedResult(bytes.toLong(), elapsedMs(started))
        }

    /** The DNS servers the active network handed this phone, as the system reports them. */
    fun systemDnsServers(context: Context): List<String> = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val network = manager.activeNetwork ?: return emptyList()
        manager.getLinkProperties(network)?.dnsServers
            ?.mapNotNull { it.hostAddress }
            ?.distinct()
            .orEmpty()
    }.getOrDefault(emptyList())

    data class DnsResolver(val ip: String, val country: String, val isp: String)

    /**
     * A real DNS-leak measurement via bash.ws: resolve a batch of unique subdomains with the
     * system resolver, then ask bash.ws which resolvers actually queried its authoritative
     * server. Those are the resolvers this app's lookups leak to — the app is excluded from its
     * own TUN, so this measures the app/direct path, and the UI says exactly that.
     */
    suspend fun dnsLeak(client: OkHttpClient): List<DnsResolver> = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        repeat(10) { index ->
            runCatching { InetAddress.getAllByName("omni$index.$id.bash.ws") }
        }
        // Give the authoritative side a moment to record the queries before asking for them.
        delay(1_500L)
        val body = client.newCall(
            Request.Builder().url("https://bash.ws/dnsleak/test/$id?json")
                .header("User-Agent", "OmniChecker")
                .get().build()
        ).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            response.body?.string().orEmpty()
        }
        parseDnsLeak(body)
    }

    /** bash.ws answers a JSON array; only entries of type "dns" are resolvers. */
    fun parseDnsLeak(body: String): List<DnsResolver> {
        val array = org.json.JSONArray(body)
        return buildList {
            for (index in 0 until array.length()) {
                val entry = array.optJSONObject(index) ?: continue
                if (entry.optString("type") != "dns") continue
                val ip = entry.optString("ip").takeIf { it.isNotBlank() } ?: continue
                add(
                    DnsResolver(
                        ip = ip,
                        country = entry.optString("country_name").ifBlank { entry.optString("country") },
                        isp = entry.optString("isp"),
                    )
                )
            }
        }
    }

    data class CheckHostNode(
        val node: String,
        val location: String,
        /** Human result lines ("12.3 ms", "HTTP 200 in 0.4 s", "failed"); empty while pending. */
        val lines: List<String>,
        val finished: Boolean,
    )

    /**
     * check-host.net: ask its external nodes to ping [host] and (when [http] is set) fetch it
     * over HTTP, then poll until every node answered or the budget runs out. [onUpdate] receives
     * the live per-node state after each poll so the UI shows results as they land.
     */
    suspend fun checkHost(
        client: OkHttpClient,
        host: String,
        http: Boolean,
        onUpdate: (List<CheckHostNode>) -> Unit,
    ): List<CheckHostNode> = withContext(Dispatchers.IO) {
        val kind = if (http) "check-http" else "check-ping"
        val startBody = client.newCall(
            Request.Builder()
                .url("https://check-host.net/$kind?host=${java.net.URLEncoder.encode(host, "UTF-8")}&max_nodes=5")
                .header("Accept", "application/json")
                .get().build()
        ).execute().use { response ->
            if (!response.isSuccessful) error("check-host.net HTTP ${response.code}")
            response.body?.string().orEmpty()
        }
        val start = JSONObject(startBody)
        if (start.optInt("ok") != 1) error(start.optString("error").ifBlank { "check-host.net refused the check" })
        val requestId = start.optString("request_id").takeIf { it.isNotBlank() }
            ?: error("check-host.net returned no request id")
        val nodes = start.optJSONObject("nodes")
        val locations = buildMap {
            nodes?.keys()?.forEach { node ->
                val info = nodes.optJSONArray(node)
                val place = listOfNotNull(
                    info?.optString(1)?.takeIf { it.isNotBlank() },
                    info?.optString(2)?.takeIf { it.isNotBlank() },
                ).joinToString(", ")
                put(node, place)
            }
        }
        var latest: List<CheckHostNode> = locations.keys.map { CheckHostNode(it, locations[it].orEmpty(), emptyList(), false) }
        onUpdate(latest)
        val deadline = System.nanoTime() + 45_000_000_000L
        while (System.nanoTime() < deadline) {
            delay(2_000L)
            val resultBody = runCatching {
                client.newCall(
                    Request.Builder().url("https://check-host.net/check-result/$requestId")
                        .header("Accept", "application/json")
                        .get().build()
                ).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    response.body?.string().orEmpty()
                }
            }.getOrNull() ?: continue
            latest = parseCheckHostResult(resultBody, locations, http)
            onUpdate(latest)
            if (latest.isNotEmpty() && latest.all { it.finished }) break
        }
        latest
    }

    /** Parses one check-result payload; a node still pending maps to null in the JSON. */
    fun parseCheckHostResult(
        body: String,
        locations: Map<String, String>,
        http: Boolean,
    ): List<CheckHostNode> {
        val root = JSONObject(body)
        val nodeNames = (locations.keys + root.keys().asSequence().toList()).distinct()
        return nodeNames.map { node ->
            val entry = if (root.isNull(node)) null else root.optJSONArray(node)
            if (entry == null) {
                CheckHostNode(node, locations[node].orEmpty(), emptyList(), finished = false)
            } else {
                CheckHostNode(
                    node = node,
                    location = locations[node].orEmpty(),
                    lines = checkHostLines(entry, http),
                    finished = true,
                )
            }
        }
    }

    private fun checkHostLines(entry: org.json.JSONArray, http: Boolean): List<String> {
        // check-http: [[1, 0.123, "OK", "200", "1.2.3.4"]] ; check-ping: [[["OK",0.012,"1.2.3.4"],...]]
        val first = entry.optJSONArray(0) ?: return listOf("failed")
        return if (http) {
            val ok = first.optInt(0) == 1
            val seconds = first.optDouble(1, -1.0)
            val status = first.optString(3)
            listOf(
                when {
                    ok && status.isNotBlank() && seconds >= 0 -> "HTTP $status in ${"%.2f".format(seconds)} s"
                    ok -> "HTTP OK"
                    else -> "failed (${first.optString(2).ifBlank { "no answer" }})"
                }
            )
        } else {
            buildList {
                for (index in 0 until first.length()) {
                    val probe = first.optJSONArray(index) ?: continue
                    val status = probe.optString(0)
                    val seconds = probe.optDouble(1, -1.0)
                    add(
                        if (status == "OK" && seconds >= 0) {
                            "${"%.1f".format(seconds * 1000)} ms"
                        } else {
                            status.ifBlank { "failed" }
                        }
                    )
                }
                if (isEmpty()) add("failed")
            }
        }
    }

    private fun elapsedMs(startedNanos: Long): Long = (System.nanoTime() - startedNanos) / 1_000_000L
}
