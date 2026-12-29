package com.v2ray.ang.omni.engines

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Opera's free browser proxy, spoken the way Opera itself speaks it.
 *
 * Opera registers an anonymous SurfEasy subscriber and a device for this install,
 * asks for the geo list and discovers proxy endpoints for a region; the endpoints
 * are TLS-wrapped HTTP proxies that take a Proxy-Authorization of
 * SHA1(device id) and the device password. This engine does the same registration
 * for this phone (its own anonymous device, stored so it is reused, never a
 * shared or ready-made account), discovers real endpoints, proves one carries
 * traffic, and writes an ordinary HTTP profile that points at the local bridge,
 * which does the TLS leg Omni's HTTP profile cannot.
 *
 * The API leg follows the reference clients (opera-proxy, x-vpn): it dials the
 * API by IP with no SNI and does not verify the API certificate, which is
 * self-signed; the credentials on that leg are throwaway anonymous ones.
 * The proxy leg is the opposite: the upstream certificate is verified
 * strictly against its sec-tunnel.com name in the bridge, and discover
 * answers whose host is not under sec-tunnel.com are never trusted.
 */
object OperaEngine {

    const val GROUP_NAME = "Opera"
    private const val TAG = "OmniOpera"
    private const val API_HOST = "api2.sec-tunnel.com"
    private const val CLIENT_TYPE = "se0316"
    private const val CLIENT_VERSION = "Stable 114.0.5282.21"
    private const val API_LOGIN = "se0316"

    // The SurfEasy API password Opera ships in every install; it identifies the
    // Opera client to the API, it is not a person's credential.
    private const val API_PASSWORD = "SILrMEPBmJuhomxWkfm3JalqHX2Eheg1YhlEZiMh8II"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/128.0.0.0 Safari/537.36 OPR/114.0.0.0"

    private const val KEY_EMAIL = "omni_opera_email"
    private const val KEY_DEVICE_ID = "omni_opera_device_id"
    private const val KEY_DEVICE_PASSWORD = "omni_opera_device_password"
    private const val KEY_PASSWORD_AT = "omni_opera_password_at"
    private const val KEY_API_IP = "omni_opera_api_ip"

    /**
     * The device password is short-lived server-side (about an hour in the
     * reference clients): past this age it is regenerated before discover
     * instead of letting every endpoint answer 407 first.
     */
    private const val PASSWORD_MAX_AGE_MS = 60L * 60L * 1000L

    val regions = listOf("EU" to "Europe", "AS" to "Asia", "AM" to "Americas")

    /**
     * Built-in endpoints for when discover refuses this network's address:
     * SurfEasy answers return_code 801 ("No Available Proxies for Region")
     * to Iranian addresses whatever the hour, while the proxy servers
     * themselves accept them (Bridge-Android's field log; x-vpn and
     * cat-client ship the same fixed list, and these IPs were seen in a
     * live discover answer from a US exit on 2026-12-26). Registration
     * still goes direct — it works from Iran; only discover is refused —
     * and every endpoint here still has to pass the traffic proof with
     * this install's own device credentials before anything connects.
     */
    internal data class FallbackEndpoint(
        val region: String,
        val host: String,
        val ip: String,
        val port: Int,
    )

    internal val FALLBACK_ENDPOINTS = listOf(
        FallbackEndpoint("EU", "eu5.sec-tunnel.com", "77.111.247.23", 443),
        FallbackEndpoint("EU", "eu7.sec-tunnel.com", "77.111.247.36", 443),
        FallbackEndpoint("EU", "eu8.sec-tunnel.com", "77.111.247.80", 443),
        FallbackEndpoint("EU", "eu6.sec-tunnel.com", "77.111.247.25", 443),
        FallbackEndpoint("AM", "am0.sec-tunnel.com", "77.111.246.21", 443),
        FallbackEndpoint("AM", "am3.sec-tunnel.com", "77.111.246.64", 443),
        FallbackEndpoint("AM", "am2.sec-tunnel.com", "77.111.246.63", 443),
        FallbackEndpoint("AM", "am1.sec-tunnel.com", "77.111.246.27", 443),
        FallbackEndpoint("AS", "as4.sec-tunnel.com", "77.111.245.14", 443),
    )

    /** The built-in endpoints for [geo], carrying [username]/[password]. */
    internal fun fallbackUpstreams(
        geo: String,
        username: String,
        password: String,
    ): List<UpstreamProxyBridge.Upstream> =
        FALLBACK_ENDPOINTS.filter { it.region == geo.uppercase() }.map { endpoint ->
            UpstreamProxyBridge.Upstream(
                host = endpoint.ip,
                port = endpoint.port,
                username = username,
                password = password,
                sni = endpoint.host,
                certName = endpoint.host,
                noSni = true,
            )
        }

    /** True when [error] is discover's 801: no proxies for this address's region. */
    internal fun isNoProxiesForRegion(error: Throwable?): Boolean =
        (error as? OperaApiException)?.statusCode == 801

    /**
     * What the user reads for an 801 that no fallback could save: the
     * refusal is about this network's address, not the account, and the
     * servers themselves were still tried directly.
     */
    internal const val NO_PROXIES_FA =
        "اپرا برای آی‌پی این شبکه سرور نمی‌دهد (801: No Available Proxies for Region)؛ " +
            "سرورهای داخلی هر سه منطقه مستقیم هم تست شدند و ترافیک ندادند"

    data class Geo(val code: String, val name: String)

    private data class Device(val id: String, val password: String) {
        val proxyUsername: String get() = sha1Hex(id)
    }

    /** The geo list Opera offers this device, or the three standing regions when the list is empty. */
    suspend fun fetchGeos(): List<Geo> = withContext(Dispatchers.IO) {
        val json = withDevice { client, device ->
            // geo_list keys the device by device_id (the SHA1 of the assigned
            // id), not by serial_no; serial_no is discover's field.
            postForm(client, "/v4/geo_list", mapOf("device_id" to device.proxyUsername))
        }
        parseGeos(json)
    }

    internal fun parseGeos(json: JsonObject): List<Geo> {
        val geos = ArrayList<Geo>()
        collectObjects(json) { obj ->
            // country_code before country: an entry carrying both has the
            // code in country_code and a human name in country, and taking
            // the name as the code dropped or mislabelled the geo.
            val code = obj.stringOf("geo", "code", "country_code", "country", "id")
            val name = obj.stringOf("name", "country_name", "label")
            if (code.isNotBlank() && code.length <= 8 && name.isNotBlank()) {
                geos.add(Geo(code.uppercase(), name))
            }
        }
        return geos.distinctBy { it.code }.ifEmpty { regions.map { Geo(it.first, it.second) } }
    }

    /**
     * Discovers the upstream proxies for [geo] and returns them ready for
     * the bridge, in the order the API gave them; connectProfile ranks them
     * by a real traffic probe.
     */
    suspend fun discover(geo: String): List<UpstreamProxyBridge.Upstream> = withContext(Dispatchers.IO) {
        discoverWith(geo) { apiClient() }
    }

    /** Discover for [geo] over clients from [clientFactory] (direct, or via Tor). */
    private fun discoverWith(
        geo: String,
        clientFactory: () -> OkHttpClient,
    ): List<UpstreamProxyBridge.Upstream> =
        withDevice(clientFactory) { client, device ->
            val json = postForm(
                client,
                "/v4/discover",
                mapOf(
                    "serial_no" to device.proxyUsername,
                    "requested_geo" to requestedGeo(geo),
                ),
            )
            parseDiscover(json, device.proxyUsername, device.password)
        }

    /** The stored device's credentials without any API call, or null. */
    private fun storedDevice(): Device? {
        val id = MmkvManager.decodeSettingsString(KEY_DEVICE_ID).orEmpty()
        val password = MmkvManager.decodeSettingsString(KEY_DEVICE_PASSWORD).orEmpty()
        return if (id.isNotBlank() && password.isNotBlank()) Device(id, password) else null
    }

    private fun regionCacheKey(geo: String): String = "opera-${geo.lowercase()}"

    /**
     * Endpoints cached for [geo] from an earlier discover (direct or via
     * Tor), rewritten to the current device credentials: a cached endpoint
     * probed with the password of its day only earns a 407.
     */
    private fun cachedRegionUpstreams(geo: String): List<UpstreamProxyBridge.Upstream> {
        val device = storedDevice() ?: return emptyList()
        return EngineBridgeConfig.loadList(regionCacheKey(geo)).map { upstream ->
            upstream.copy(username = device.proxyUsername, password = device.password)
        }
    }

    /** The exact requested_geo form the reference clients send: "\"EU\",,". */
    internal fun requestedGeo(geo: String): String = "\"${geo.uppercase()}\",,"

    internal fun parseDiscover(
        json: JsonObject,
        username: String,
        password: String,
    ): List<UpstreamProxyBridge.Upstream> {
        // The discover answer is data.ips[]: each entry carries its own
        // geo.country_code, optional host, ip and ports. Flattening the
        // whole tree (the old collectObjects walk) lost which country
        // each IP belonged to, so the certificate name could not be
        // built when host was absent.
        val ips = json.getAsJsonObject("data")?.getAsJsonArray("ips")
        val upstreams = ArrayList<UpstreamProxyBridge.Upstream>()
        ips?.forEach { element ->
            val obj = element as? JsonObject ?: return@forEach
            val ip = obj.stringOf("ip", "ip_address", "address")
            val country = obj.getAsJsonObject("geo")?.stringOf("country_code").orEmpty()
            // The API leg is not certificate-verified, so a discover answer
            // is only as trustworthy as the proxy certificate check behind
            // it: the host must be a sec-tunnel.com name that check can
            // pin. Anything else is replaced by the constructed
            // {cc}0.sec-tunnel.com name, and an entry with neither is
            // dropped rather than dialled unverified.
            val host = validProxyHost(obj.stringOf("hostname", "host", "domain", "fqdn"))
                ?: constructedProxyHost(country)
                ?: return@forEach
            val ports = obj.get("ports")?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { runCatching { it.asInt }.getOrNull() }
                ?: listOfNotNull(obj.intOf("port").takeIf { it > 0 })
            // Dial the IP the API returned: the proxy hostname may not
            // resolve on a DNS-filtered network either. The no-SNI form is
            // primary (the sec-tunnel.com SNI is DPI-filtered on some
            // networks); the hostname stays as the certificate name the
            // bridge verifies strictly.
            val target = ip.ifBlank { host }
            if (ports.isNotEmpty()) {
                upstreams.add(
                    UpstreamProxyBridge.Upstream(
                        host = target,
                        port = ports.first(),
                        username = username,
                        password = password,
                        sni = host,
                        certName = host,
                        noSni = true,
                    ),
                )
            }
        }
        return upstreams.distinctBy { "${it.host}:${it.port}" }
    }

    /** [raw] as a proxy host only when it is a name under sec-tunnel.com. */
    internal fun validProxyHost(raw: String): String? {
        val host = raw.trim().trimEnd('.').lowercase()
        if (!host.endsWith(".sec-tunnel.com")) return null
        val labels = host.split('.')
        if (labels.any { label ->
                label.isEmpty() || label.length > 63 ||
                    !label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
            }
        ) {
            return null
        }
        return host
    }

    /** The {cc}0.sec-tunnel.com name for a country code, or null. */
    internal fun constructedProxyHost(countryCode: String): String? {
        val cc = countryCode.trim().lowercase()
        if (cc.length !in 2..3 || !cc.all { it in 'a'..'z' }) return null
        return "${cc}0.sec-tunnel.com"
    }

    /**
     * Runs [call] against an authenticated SurfEasy session for this install's
     * device. The session cookie from register/login is what authorizes
     * geo_list and discover; without it the API answers HTTP 401. When the
     * stored device is refused anyway (expired or revoked server-side), the
     * stored identity is dropped, a fresh anonymous device is registered, and
     * the call is retried exactly once.
     */
    private fun <T> withDevice(
        clientFactory: () -> OkHttpClient = { apiClient() },
        call: (OkHttpClient, Device) -> T,
    ): T {
        return try {
            val client = clientFactory()
            call(client, ensureDevice(client))
        } catch (error: OperaApiException) {
            if (!error.isAuthRefusal) throw error
            LogUtil.w(TAG, "opera session refused (HTTP ${error.httpCode}); registering a fresh device")
            forgetDevice()
            val freshClient = clientFactory()
            val freshDevice = ensureDevice(freshClient)
            call(freshClient, freshDevice)
        }
    }

    private fun forgetDevice() {
        MmkvManager.encodeSettings(KEY_EMAIL, "")
        MmkvManager.encodeSettings(KEY_DEVICE_ID, "")
        MmkvManager.encodeSettings(KEY_DEVICE_PASSWORD, "")
        MmkvManager.encodeSettings(KEY_PASSWORD_AT, 0L)
        // Upstreams saved under the dead device's credentials are stale.
        EngineBridgeConfig.clear("opera")
        regions.forEach { (code, _) -> EngineBridgeConfig.clear(regionCacheKey(code)) }
    }

    class OperaApiException(val httpCode: Int, val statusCode: Int, message: String) : IOException(message) {
        // Only authentication refusals mean the stored device/session is
        // dead and a fresh registration can help. Any other return_code
        // (geo unavailable, rate limit, malformed request) must not nuke a
        // working device identity.
        val isAuthRefusal: Boolean
            get() = httpCode == 401 || httpCode == 403 || statusCode == 401 || statusCode == 403
    }

    private data class ProbeResult(
        val upstream: UpstreamProxyBridge.Upstream,
        val latencyMs: Long?,
        val error: Throwable?,
    )

    /**
     * Ranks every candidate endpoint for [geo] by a real traffic probe,
     * saves the ranked list for the bridge's failover, points the bridge at
     * the fastest proven upstream, saves the Opera profile and returns its
     * guid with that upstream. Throws with the reason when none answers, so
     * a dead region is reported instead of saved as a broken profile.
     *
     * Discover refusing this address (801) or answering empty is not the
     * end: registration still works direct, so the built-in endpoints for
     * the region and the per-region cache are probed direct with this
     * install's device credentials — the servers accept addresses the API
     * will not serve. When even that proves nothing and a [context] is
     * given, the whole API leg (register + discover for all three regions)
     * is retried through Tor, the Bridge pattern, each region's endpoints
     * are cached, Tor stops, and the chosen region is probed direct again.
     *
     * When every candidate answers 407 the credentials are the problem, not
     * the endpoints: the device password is regenerated once and the probe
     * repeats; if that still draws 407 everywhere, a fresh anonymous device
     * is registered and probed once more.
     */
    suspend fun connectProfile(
        geo: String,
        context: android.content.Context? = null,
    ): Pair<String, UpstreamProxyBridge.Upstream> = withContext(Dispatchers.IO) {
        try {
            connectOnce(geo, torEndpoints = null)
        } catch (directError: Exception) {
            if (context == null) throw directError
            LogUtil.w(
                TAG,
                "opera direct path proved nothing (${directError.message}); " +
                    "retrying the API leg through Tor",
            )
            val viaTor = runCatching { discoverAllViaTor(context) }
                .getOrElse { torError ->
                    LogUtil.w(TAG, "opera Tor API leg failed: ${torError.message}")
                    throw directError
                }
            connectOnce(geo, torEndpoints = viaTor[geo.uppercase()].orEmpty())
        }
    }

    private suspend fun connectOnce(
        geo: String,
        torEndpoints: List<UpstreamProxyBridge.Upstream>?,
    ): Pair<String, UpstreamProxyBridge.Upstream> {
        var stage = 0
        var sawNoProxies = false
        while (true) {
            // A previously proven per-region list is probed beside fresh
            // discover: when the API itself is filtered, cached endpoints
            // that still carry traffic connect without it. They still have
            // to pass the same traffic proof; the cache is never trusted
            // blind. After a credential refresh the cache is cleared and
            // only fresh endpoints are probed.
            val cached = if (stage == 0) {
                (cachedRegionUpstreams(geo) +
                    EngineBridgeConfig.loadList("opera") +
                    listOfNotNull(EngineBridgeConfig.load("opera")))
                    .distinctBy { "${it.host}:${it.port}" }
            } else {
                emptyList()
            }
            val discovered = if (torEndpoints != null) {
                torEndpoints
            } else {
                runCatching { discover(geo) }.getOrElse { error ->
                    if (isNoProxiesForRegion(error)) {
                        // 801 is about this address, not the device: the
                        // built-in endpoints below are the answer, and the
                        // device identity must not be nuked over it.
                        sawNoProxies = true
                        LogUtil.w(
                            TAG,
                            "opera discover refused this address (801); " +
                                "probing built-in $geo endpoints direct",
                        )
                    } else {
                        LogUtil.w(TAG, "opera discover failed: ${error.message}")
                    }
                    emptyList()
                }
            }
            if (discovered.isNotEmpty()) {
                EngineBridgeConfig.saveList(regionCacheKey(geo), discovered)
            }
            // Discover empty or refused: the built-in endpoints for the
            // region, with the current device credentials. Registration
            // already happened inside discover (or the stored device is
            // reused); with no device at all there is nothing honest to
            // probe and the Tor leg owns the retry.
            val fallback = if (discovered.isEmpty()) {
                storedDevice()?.let { device ->
                    fallbackUpstreams(geo, device.proxyUsername, device.password)
                }.orEmpty()
            } else {
                emptyList()
            }
            // Fresh credentials win the dedupe: a cached copy of an
            // endpoint carries the password of its day.
            val candidates = (discovered + cached + fallback)
                .distinctBy { "${it.host}:${it.port}" }
            if (candidates.isEmpty()) {
                throw if (sawNoProxies) {
                    IOException(NO_PROXIES_FA)
                } else {
                    IOException("Opera returned no proxies for $geo")
                }
            }

            val results = probeAll(candidates)
            val proven = results.filter { it.latencyMs != null }
                .sortedBy { it.latencyMs }
            if (proven.isNotEmpty()) {
                // Proven endpoints ranked fastest first; the rest stay
                // behind them in discover order as extra failover. The
                // winner is cached per region too, so the next connect
                // starts from an endpoint that already carried traffic.
                val ranked = proven.map { it.upstream } +
                    results.filter { it.latencyMs == null }.map { it.upstream }
                EngineBridgeConfig.saveList("opera", ranked)
                EngineBridgeConfig.saveList(regionCacheKey(geo), ranked)
                val winner = ranked.first()
                val profile = ProfileItem(
                    configType = EConfigType.HTTP,
                    remarks = "Opera ${geo.uppercase()}",
                    description = "Opera free proxy via ${winner.host}",
                    server = AppConfig.LOOPBACK,
                    serverPort = EngineProfiles.OPERA_BRIDGE_PORT.toString(),
                )
                val guid = EngineProfiles.saveProfile(GROUP_NAME, profile)
                return guid to winner
            }

            val allRefused407 = results.all { result ->
                (result.error as? UpstreamProxyBridge.ProxyRefusedException)?.status == 407
            }
            when {
                allRefused407 && stage == 0 -> {
                    LogUtil.w(TAG, "opera every endpoint refused credentials (407); refreshing device password")
                    val refreshed = runCatching { refreshStoredPassword() }
                        .getOrElse { error ->
                            LogUtil.w(TAG, "opera password refresh failed: ${error.message}")
                            false
                        }
                    if (refreshed) {
                        stage = 1
                    } else {
                        registerFreshDevice()
                        stage = 2
                    }
                }
                allRefused407 && stage == 1 -> {
                    LogUtil.w(TAG, "opera still 407 after password refresh; registering a fresh device")
                    registerFreshDevice()
                    stage = 2
                }
                else -> {
                    val first = results.firstOrNull { it.error != null }?.error
                    // An 801 behind a failed fallback probe is reported
                    // as what it is, in Persian, with the probe's own
                    // reason after it — never as a bare API refusal.
                    if (sawNoProxies) {
                        throw IOException(
                            "$NO_PROXIES_FA (${first?.message ?: "traffic proof failed"})",
                        )
                    }
                    throw (first as? IOException)
                        ?: IOException("Opera traffic proof failed for $geo: ${first?.message}")
                }
            }
        }
        // The loop only leaves by returning or throwing above.
        @Suppress("UNREACHABLE_CODE")
        throw IOException("Opera connect failed for $geo")
    }

    /**
     * The Bridge pattern for an address discover will not serve: the whole
     * API leg — register/login and discover for all three regions — goes
     * through Tor (TorFetchEngine's proven local proxy), each region's
     * endpoints are cached, Tor stops, and the caller probes the chosen
     * region direct. The proxy leg itself never rides Tor.
     */
    private suspend fun discoverAllViaTor(
        context: android.content.Context,
    ): Map<String, List<UpstreamProxyBridge.Upstream>> {
        val torClient = TorFetchEngine.startTorAndAwaitProxy(context)
        try {
            val proxy = torClient.proxy
                ?: throw IOException("Tor proxy client carries no proxy")
            val byRegion = regions.associate { (code, _) ->
                code to discoverWith(code) { apiClientVia(proxy) }
            }
            byRegion.forEach { (code, endpoints) ->
                if (endpoints.isNotEmpty()) {
                    EngineBridgeConfig.saveList(regionCacheKey(code), endpoints)
                }
            }
            LogUtil.i(
                TAG,
                "opera discover via Tor: " +
                    byRegion.entries.joinToString { "${it.key}=${it.value.size}" },
            )
            return byRegion
        } finally {
            TorFetchEngine.stop(context)
            // Let the Tor service actually end before the direct probe and
            // the Opera profile start, so no probe rides the old tunnel.
            val deadline = System.currentTimeMillis() + 15_000L
            while (System.currentTimeMillis() < deadline &&
                com.v2ray.ang.omni.OmniServiceState.isRunning(context)
            ) {
                kotlinx.coroutines.delay(500L)
            }
        }
    }

    /** The API client routed through [proxy] (the Tor local proxy). */
    private fun apiClientVia(proxy: Proxy): OkHttpClient =
        newApiClient().newBuilder().proxy(proxy).build()

    /**
     * Probes every candidate in parallel (bounded) and returns one result
     * per candidate in candidate order. Each candidate is tried in its
     * no-SNI form first; only a non-407 failure earns the SNI form a try,
     * because the credentials a 407 refused are the same in both forms.
     */
    private suspend fun probeAll(
        candidates: List<UpstreamProxyBridge.Upstream>,
    ): List<ProbeResult> {
        val semaphore = Semaphore(8)
        val slots = candidates.map {
            java.util.concurrent.atomic.AtomicReference<ProbeResult?>(null)
        }
        // A standalone scope: on timeout the caller must not wait for
        // blocking socket probes that cancellation cannot interrupt; they
        // die by their own socket timeouts in the background.
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val deferred = candidates.mapIndexed { index, candidate ->
            scope.async {
                val result = semaphore.withPermit { probeCandidate(candidate) }
                slots[index].set(result)
                result
            }
        }
        val completed = withTimeoutOrNull(35_000L) { deferred.awaitAll() }
        if (completed != null) return completed
        deferred.forEach { it.cancel() }
        return candidates.zip(slots).map { (candidate, slot) ->
            slot.get() ?: ProbeResult(
                candidate,
                null,
                EngineNet.StageException("traffic proof", "probe did not answer inside 35s"),
            )
        }
    }

    private fun probeCandidate(candidate: UpstreamProxyBridge.Upstream): ProbeResult {
        // Older cached upstreams carry no certName; pin it from the
        // hostname form before the no-SNI copy drops that name.
        val named = candidate.copy(certName = candidate.effectiveCertName)
        val primary = named.copy(noSni = true)
        val started = System.nanoTime()
        try {
            val status = UpstreamProxyBridge.probeUpstream(primary, timeoutMs = 6_000)
            if (status !in 200..399) {
                throw EngineNet.StageException(
                    "traffic proof",
                    "${candidate.host} answered HTTP $status",
                )
            }
            return ProbeResult(primary, (System.nanoTime() - started) / 1_000_000, null)
        } catch (error: UpstreamProxyBridge.ProxyRefusedException) {
            return ProbeResult(primary, null, error)
        } catch (error: Exception) {
            if (!named.effectiveCertName.any { it.isLetter() }) {
                return ProbeResult(primary, null, error)
            }
            val sniForm = named.copy(noSni = false, sni = named.effectiveCertName)
            return try {
                val status = UpstreamProxyBridge.probeUpstream(sniForm, timeoutMs = 6_000)
                if (status !in 200..399) {
                    throw EngineNet.StageException(
                        "traffic proof",
                        "${candidate.host} answered HTTP $status",
                    )
                }
                ProbeResult(sniForm, (System.nanoTime() - started) / 1_000_000, null)
            } catch (fallbackError: Exception) {
                ProbeResult(primary, null, fallbackError)
            }
        }
    }

    private fun ensureDevice(client: OkHttpClient): Device {
        val storedId = MmkvManager.decodeSettingsString(KEY_DEVICE_ID).orEmpty()
        val storedPassword = MmkvManager.decodeSettingsString(KEY_DEVICE_PASSWORD).orEmpty()
        val storedEmail = MmkvManager.decodeSettingsString(KEY_EMAIL).orEmpty()
        if (storedId.isNotBlank() && storedPassword.isNotBlank() && storedEmail.isNotBlank()) {
            // The device alone does not authorize discover: the API wants the
            // subscriber session cookie, and a fresh client has none. Log the
            // stored anonymous subscriber back in (its password is the SHA1 of
            // its email, by construction) before any geo/discover call.
            // Skipping this login is what made discover answer HTTP 401.
            subscriberLogin(client, storedEmail)
            val passwordAt = MmkvManager.decodeSettingsLong(KEY_PASSWORD_AT, 0L)
            if (isPasswordStale(passwordAt, System.currentTimeMillis())) {
                // Regenerate before discover, not after a round of 407s.
                // A refusal here means the device itself is dead and the
                // caller's fresh-registration retry owns it; any other
                // failure keeps the stored password, which the 407 path in
                // connectProfile can still recover from.
                try {
                    val fresh = generatePassword(client, storedId)
                    storePassword(fresh)
                    EngineBridgeConfig.clear("opera")
                    LogUtil.i(TAG, "opera device password refreshed (age limit)")
                    return Device(storedId, fresh)
                } catch (error: OperaApiException) {
                    if (error.isAuthRefusal) throw error
                    LogUtil.w(TAG, "opera password refresh refused: ${error.message}; keeping stored")
                } catch (error: Exception) {
                    LogUtil.w(TAG, "opera password refresh failed: ${error.message}; keeping stored")
                }
            }
            return Device(storedId, storedPassword)
        }
        val email = storedEmail.ifBlank {
            "${randomEmailLocal()}@$CLIENT_TYPE.best.vpn".also {
                MmkvManager.encodeSettings(KEY_EMAIL, it)
            }
        }
        postForm(
            client,
            "/v4/register_subscriber",
            mapOf(
                "email" to email,
                "password" to sha1Hex(email),
            ),
        )
        val registered = postForm(
            client,
            "/v4/register_device",
            mapOf(
                "client_type" to CLIENT_TYPE,
                "device_hash" to randomHex(20),
                "device_name" to "Opera-Browser-Client",
            ),
        )
        val deviceId = findString(registered, "device_id", "assigned_device_id", "id", "serial_no")
            ?: throw IOException("Opera device registration returned no device id")
        var password = findString(registered, "device_password", "password", "vpn_password")
        if (password.isNullOrBlank()) {
            password = generatePassword(client, deviceId)
        }
        MmkvManager.encodeSettings(KEY_DEVICE_ID, deviceId)
        storePassword(password)
        LogUtil.i(TAG, "opera anonymous device registered for this install")
        return Device(deviceId, password)
    }

    internal fun isPasswordStale(passwordAtMs: Long, nowMs: Long): Boolean =
        passwordAtMs <= 0L || nowMs - passwordAtMs > PASSWORD_MAX_AGE_MS

    private fun storePassword(password: String) {
        MmkvManager.encodeSettings(KEY_DEVICE_PASSWORD, password)
        MmkvManager.encodeSettings(KEY_PASSWORD_AT, System.currentTimeMillis())
    }

    private fun subscriberLogin(client: OkHttpClient, email: String) {
        postForm(
            client,
            "/v4/subscriber_login",
            mapOf(
                "login" to email,
                "password" to sha1Hex(email),
                "client_type" to CLIENT_TYPE,
            ),
        )
    }

    private fun generatePassword(client: OkHttpClient, deviceId: String): String {
        // device_generate_password keys the raw assigned device id.
        val generated = postForm(
            client,
            "/v4/device_generate_password",
            mapOf("device_id" to deviceId),
        )
        val password = findString(generated, "device_password", "password", "vpn_password")
        if (password.isNullOrBlank()) throw IOException("Opera returned no device password")
        return password
    }

    /**
     * Forces a fresh device password for the stored device
     * (subscriber_login + device_generate_password), whatever its age, and
     * drops the upstream cache saved under the old one. False when there is
     * no stored device to refresh.
     */
    private fun refreshStoredPassword(): Boolean {
        val storedId = MmkvManager.decodeSettingsString(KEY_DEVICE_ID).orEmpty()
        val storedEmail = MmkvManager.decodeSettingsString(KEY_EMAIL).orEmpty()
        if (storedId.isBlank() || storedEmail.isBlank()) return false
        val client = apiClient()
        subscriberLogin(client, storedEmail)
        storePassword(generatePassword(client, storedId))
        EngineBridgeConfig.clear("opera")
        LogUtil.i(TAG, "opera device password refreshed after 407")
        return true
    }

    private fun registerFreshDevice() {
        forgetDevice()
        ensureDevice(apiClient())
    }

    /**
     * The API client. Trust-all and no hostname verification apply to this
     * leg only: the SurfEasy API certificate is self-signed, the reference
     * clients do not verify it, and the anonymous credentials sent here are
     * throwaway. What keeps a forged API answer from becoming a forged
     * proxy is the other leg: discover hosts must sit under sec-tunnel.com
     * and the bridge verifies the proxy certificate against that name
     * strictly. Redirects are off so this client can never be bounced to a
     * host it did not choose. No SNI is sent: postForm dials the API by IP
     * literal (an IP host carries no SNI) and pins the Host header.
     */
    internal fun newApiClient(): OkHttpClient {
        val trustManager = apiTrustManager()
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        return OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .cookieJar(OperaCookieJar())
            .authenticator(DigestAuthenticator(API_LOGIN, API_PASSWORD))
            .build()
    }

    private fun apiClient(): OkHttpClient = newApiClient()

    internal fun apiTrustManager(): X509TrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /**
     * Session cookies for the one API host this client ever talks to,
     * replaced by name: a fresh session cookie from a later login replaces
     * the stale one instead of queueing behind it (the old append-only jar
     * sent both, and the API could read the dead one first). Keyed by name
     * alone because the dialled host is an IP that changes between calls
     * while the logical host never does.
     */
    internal class OperaCookieJar : CookieJar {
        private val byName = LinkedHashMap<String, Cookie>()

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            cookies.forEach { byName[it.name] = it }
        }

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            byName.entries.removeAll { it.value.expiresAt <= now }
            return byName.values.toList()
        }
    }

    /**
     * API addresses to dial, best first: the DoH answer for the API host
     * (public addresses only; DohDns drops private/loopback answers for
     * sec-tunnel.com), then the last IP that actually answered, so a
     * filtered DNS day still reaches the API. The successful IP is cached
     * in postForm.
     */
    private fun apiIps(): List<String> {
        val resolved = runCatching { DohDns.lookup(API_HOST) }
            .getOrDefault(emptyList())
            .filter { DohDns.isPublicAddress(it) }
            .mapNotNull { it.hostAddress }
        val cached = MmkvManager.decodeSettingsString(KEY_API_IP).orEmpty()
            .takeIf { ip ->
                DohDns.ipLiteral(ip)?.let { DohDns.isPublicAddress(it) } == true
            }
        val ips = (resolved + listOfNotNull(cached)).distinct()
        if (ips.isEmpty()) {
            throw EngineNet.StageException("DNS", "no public address for $API_HOST")
        }
        return ips
    }

    private fun postForm(client: OkHttpClient, path: String, fields: Map<String, String>): JsonObject {
        val body = FormBody.Builder().apply { fields.forEach { (key, value) -> add(key, value) } }.build()
        var lastError: IOException? = null
        for (ip in apiIps()) {
            // Dial by IP literal: no SNI on the wire (the sec-tunnel.com
            // name is DPI-filtered on some networks), Host pinned to the
            // real API name, certificate unverified on this leg only (see
            // newApiClient).
            val authority = if (ip.contains(':')) "[$ip]" else ip
            val request = Request.Builder()
                .url("https://$authority$path")
                .header("Host", API_HOST)
                .header("User-Agent", USER_AGENT)
                .header("SE-Client-Version", CLIENT_VERSION)
                .header("SE-Operating-System", "Windows")
                .header("Accept", "application/json")
                .post(body)
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    // The IP answered, whatever it said: remember it as the
                    // fallback for a day DNS is filtered.
                    MmkvManager.encodeSettings(KEY_API_IP, ip)
                    val text = response.body?.string().orEmpty()
                    val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                    if (json == null) {
                        throw OperaApiException(
                            response.code,
                            -1,
                            "Opera API $path answered HTTP ${response.code} without JSON",
                        )
                    }
                    // The SurfEasy API reports its result as return_code, a
                    // single-entry map like {"0":"OK"}. Reading status.code/code
                    // (fields that do not exist) defaulted every answer to success,
                    // so API refusals surfaced as empty discovers and the
                    // fresh-device retry never fired.
                    val returnCode = json.getAsJsonObject("return_code")
                    val code = returnCode?.entrySet()?.firstOrNull()?.key?.toIntOrNull()
                        ?: json.get("status")?.takeIf { it.isJsonObject }?.asJsonObject?.intOf("code")
                        ?: json.intOf("code")
                    if (!response.isSuccessful || code != 0) {
                        val message = returnCode?.entrySet()?.firstOrNull()?.value
                            ?.takeIf { it.isJsonPrimitive }?.asString?.ifBlank { null }
                            ?: json.stringOf("message", "error").ifBlank { "status $code" }
                        throw OperaApiException(
                            response.code,
                            code,
                            "Opera API $path refused (HTTP ${response.code}): $message",
                        )
                    }
                    return json
                }
            } catch (error: OperaApiException) {
                throw error
            } catch (error: IOException) {
                // Only a dial-stage failure earns the next IP; a failure
                // after the request went out is reported as itself.
                if (!isDialFailure(error)) throw error
                lastError = error
                LogUtil.w(TAG, "opera API dial $ip failed: ${error.javaClass.simpleName}; trying next")
            }
        }
        throw lastError ?: IOException("Opera API $path unreachable")
    }

    private fun isDialFailure(error: Throwable): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is ConnectException || cause is NoRouteToHostException ||
                cause is UnknownHostException || cause is SSLException
            ) {
                return true
            }
            cause = cause.cause
        }
        return false
    }

    /** HTTP Digest authentication, the way the SurfEasy API challenges its clients. */
    private class DigestAuthenticator(
        private val username: String,
        private val password: String,
    ) : Authenticator {
        override fun authenticate(route: Route?, response: Response): Request? {
            val challenge = response.header("WWW-Authenticate") ?: return null
            if (!challenge.startsWith("Digest", ignoreCase = true)) return null
            val params = parseDigestChallenge(challenge)
            // A second 401 for an already-authenticated request is final,
            // unless the server says the nonce merely went stale; then one
            // retry with the fresh nonce is the protocol's own recovery.
            val alreadyTried = response.request.header("Authorization") != null
            val stale = params["stale"]?.equals("true", ignoreCase = true) == true
            if (alreadyTried && !stale) return null
            var prior = response.priorResponse
            var attempts = 0
            while (prior != null) {
                attempts++
                prior = prior.priorResponse
            }
            if (attempts >= 3) return null
            val realm = params["realm"].orEmpty()
            val nonce = params["nonce"].orEmpty()
            if (nonce.isBlank()) return null
            // qop=auth is the only quality of protection accepted: an
            // auth-int-only challenge is refused instead of answered with
            // a digest the server never asked for. No qop at all keeps the
            // legacy RFC 2069 form.
            val qop = chooseQop(params["qop"]) ?: run {
                if (params["qop"] != null) return null
                null
            }
            val opaque = params["opaque"]
            val algorithm = params["algorithm"].orEmpty()
            val uri = response.request.url.encodedPath
            val method = response.request.method
            val cnonce = randomHex(8)
            val nc = "00000001"
            val digest = digestResponse(
                algorithm, username, realm, password, method, uri, nonce, nc, cnonce, qop,
            ) ?: return null
            val header = buildString {
                append("Digest username=\"$username\", realm=\"$realm\", nonce=\"$nonce\", ")
                append("uri=\"$uri\", response=\"$digest\"")
                if (algorithm.isNotBlank()) append(", algorithm=$algorithm")
                if (qop != null) append(", qop=$qop, nc=$nc, cnonce=\"$cnonce\"")
                if (opaque != null) append(", opaque=\"$opaque\"")
            }
            return response.request.newBuilder().header("Authorization", header).build()
        }
    }

    /** Digest challenge parameters; quoted values may carry commas (qop). */
    internal fun parseDigestChallenge(challenge: String): Map<String, String> =
        Regex("""(\w+)=(?:"([^"]*)"|([^,\s]+))""").findAll(challenge)
            .associate { match ->
                match.groupValues[1].lowercase() to
                    match.groupValues[2].ifEmpty { match.groupValues[3] }
            }

    /** "auth" when the offered qop list contains it, else null. */
    internal fun chooseQop(raw: String?): String? =
        raw?.split(',')?.map { it.trim().lowercase() }?.firstOrNull { it == "auth" }

    /**
     * The Digest response for MD5, MD5-sess, SHA-256 and SHA-256-SESS, or
     * null for an algorithm or qop this client does not speak.
     */
    internal fun digestResponse(
        algorithm: String,
        username: String,
        realm: String,
        password: String,
        method: String,
        uri: String,
        nonce: String,
        nc: String,
        cnonce: String,
        qop: String?,
    ): String? {
        if (qop != null && qop != "auth") return null
        val hashAlgorithm = when (algorithm.uppercase()) {
            "", "MD5", "MD5-SESS" -> "MD5"
            "SHA-256", "SHA-256-SESS" -> "SHA-256"
            else -> return null
        }
        var ha1 = hashHex(hashAlgorithm, "$username:$realm:$password")
        if (algorithm.uppercase().endsWith("-SESS")) {
            ha1 = hashHex(hashAlgorithm, "$ha1:$nonce:$cnonce")
        }
        val ha2 = hashHex(hashAlgorithm, "$method:$uri")
        return if (qop != null) {
            hashHex(hashAlgorithm, "$ha1:$nonce:$nc:$cnonce:$qop:$ha2")
        } else {
            hashHex(hashAlgorithm, "$ha1:$nonce:$ha2")
        }
    }

    private fun collectObjects(element: JsonElement, visit: (JsonObject) -> Unit) {
        when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                visit(obj)
                obj.entrySet().forEach { collectObjects(it.value, visit) }
            }
            element.isJsonArray -> element.asJsonArray.forEach { collectObjects(it, visit) }
        }
    }

    private fun findString(json: JsonObject, vararg keys: String): String? {
        var found: String? = null
        collectObjects(json) { obj ->
            if (found == null) {
                val value = obj.stringOf(*keys)
                if (value.isNotBlank()) found = value
            }
        }
        return found
    }

    private fun JsonObject.stringOf(vararg keys: String): String {
        for (key in keys) {
            val value = get(key)?.takeIf { it.isJsonPrimitive }?.asString
            if (!value.isNullOrBlank()) return value
        }
        return ""
    }

    private fun JsonObject.intOf(key: String): Int =
        get(key)?.takeIf { it.isJsonPrimitive }?.runCatching { asInt }?.getOrNull() ?: 0

    private fun sha1Hex(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it.toInt() and 0xff) }

    private fun hashHex(algorithm: String, text: String): String =
        MessageDigest.getInstance(algorithm).digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun randomHex(bytes: Int): String {
        val raw = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
        return raw.joinToString("") { "%02X".format(it.toInt() and 0xff) }
    }

    /** The subscriber email's local part: base64 of 32 random bytes. */
    internal fun randomEmailLocal(): String {
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }
}
