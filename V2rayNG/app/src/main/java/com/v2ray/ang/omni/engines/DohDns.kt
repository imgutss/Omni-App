package com.v2ray.ang.omni.engines

import com.google.gson.JsonParser
import com.v2ray.ang.util.LogUtil
import okhttp3.Call
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.net.URLEncoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Name resolution that does not depend on the network's own DNS.
 *
 * Some networks filter the system resolver for specific hosts, so the name
 * never resolves even though the service itself is reachable. This resolver
 * races DNS-over-HTTPS providers against each other — IP literals first, so
 * resolving the provider needs no DNS at all, then provider hostnames, and
 * less-known resolvers beside the famous ones — with a short stagger, a
 * hard overall budget, positive and negative caching, and single-flight
 * per name (a burst of probes for one host shares one race instead of
 * starting one each), so a filtered provider can no longer eat the whole
 * request timeout one after another.
 * OkHttp still dials the original hostname's URL, so TLS SNI, the Host
 * header and certificate verification all keep using the real name; only
 * the address lookup changes.
 */
object DohDns : Dns {

    private const val TAG = "OmniDohDns"

    /** Whole name lookup budget; a lookup never stalls a request longer. */
    private const val BUDGET_MS = 2_000L

    /** The system resolver's own cap when DoH gave nothing. */
    private const val SYSTEM_BUDGET_MS = 1_500L
    private const val STAGGER_MS = 150L
    private const val NEGATIVE_CACHE_MS = 30_000L

    /** One record from a DoH JSON answer. */
    data class DohAnswer(val address: String, val ttlSeconds: Long)

    // JSON DoH endpoints. IP literals first: they need no DNS of their own and
    // their certificates carry the IP as a SAN. Hostname endpoints follow for
    // networks that block the well-known resolver IPs but resolve the names.
    // The tail is deliberately less-known resolvers: a filter list that
    // blocks the famous DoH names rarely carries these, and a provider that
    // does not speak the JSON shape simply loses its race slot. A failure
    // also launches the next provider at once (see raceProviders), so the
    // long tail is reachable inside the budget when the head dies fast.
    internal val providers = listOf(
        "https://1.1.1.1/dns-query",
        "https://8.8.8.8/resolve",
        "https://9.9.9.9/dns-query",
        "https://cloudflare-dns.com/dns-query",
        "https://dns.google/resolve",
        "https://dns.quad9.net/dns-query",
        "https://dns.mullvad.net/dns-query",
        "https://dns.adguard-dns.com/dns-query",
        "https://unfiltered.adguard-dns.com/dns-query",
        "https://doh.libredns.gr/dns-query",
        "https://doh.dns.sb/dns-query",
        "https://dns.alidns.com/dns-query",
        "https://doh.pub/dns-query",
        "https://wikimedia-dns.org/dns-query",
        "https://doh.applied-privacy.net/query",
        "https://dns.digitale-gesellschaft.ch/dns-query",
        "https://doh.ffmuc.net/dns-query",
        "https://odvr.nic.cz/dns-query",
        "https://unfiltered.joindns4.eu/dns-query",
        "https://common.dot.dns.yandex.net/dns-query",
    )

    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    private val racers = Executors.newCachedThreadPool { task ->
        Thread(task, "omni-doh-race").apply { isDaemon = true }
    }

    private data class Cached(val expiresAtMs: Long, val addresses: List<InetAddress>)

    private val cache = ConcurrentHashMap<String, Cached>()
    private val negativeCache = ConcurrentHashMap<String, Long>()

    /** One in-flight lookup per name (and per TXT name); waiters share it. */
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<List<InetAddress>>>()
    private val inFlightTxt = ConcurrentHashMap<String, CompletableFuture<List<String>>>()

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.trim().trimEnd('.')
        if (host.isEmpty()) throw UnknownHostException("empty hostname")
        ipLiteral(host)?.let { return listOf(it) }
        val now = System.currentTimeMillis()
        cache[host]?.takeIf { it.expiresAtMs > now }?.let { return it.addresses }
        // Single-flight: the first caller for a name runs the race, the
        // rest wait for its answer inside the same budget.
        val mine = CompletableFuture<List<InetAddress>>()
        val existing = inFlight.putIfAbsent(host, mine)
        if (existing != null) {
            return try {
                existing.get(BUDGET_MS + SYSTEM_BUDGET_MS, TimeUnit.MILLISECONDS)
            } catch (error: Exception) {
                throw UnknownHostException(
                    "DNS stage: shared lookup for $host did not answer (${error.javaClass.simpleName})",
                )
            }
        }
        try {
            val addresses = lookupUnshared(host)
            mine.complete(addresses)
            return addresses
        } catch (error: Exception) {
            mine.completeExceptionally(error)
            throw error
        } finally {
            inFlight.remove(host, mine)
        }
    }

    private fun lookupUnshared(host: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        if ((negativeCache[host] ?: 0L) > now) {
            // A fresh failure is remembered briefly so retries do not each
            // pay the full race; the system resolver still gets its chance.
            return systemLookup(host)
        }

        val answers = raceProviders(host, "A") { parseDohJson(it) }
        val addresses = filterForHost(host, answers.mapNotNull { ipLiteral(it.address) })
        if (addresses.isNotEmpty()) {
            val ttlMs = answers.minOf { it.ttlSeconds }.coerceIn(30L, 3600L) * 1000L
            cache[host] = Cached(System.currentTimeMillis() + ttlMs, addresses)
            negativeCache.remove(host)
            return addresses
        }
        negativeCache[host] = System.currentTimeMillis() + NEGATIVE_CACHE_MS
        return systemLookup(host)
    }

    /**
     * TXT records for [name] through the same provider race. Empty when
     * no provider answers inside the budget; never throws for a dead race.
     */
    fun lookupTxt(name: String): List<String> {
        val host = name.trim().trimEnd('.')
        if (host.isEmpty()) return emptyList()
        val mine = CompletableFuture<List<String>>()
        val existing = inFlightTxt.putIfAbsent(host, mine)
        if (existing != null) {
            return runCatching {
                existing.get(BUDGET_MS, TimeUnit.MILLISECONDS)
            }.getOrDefault(emptyList())
        }
        try {
            val records = raceProviders(host, "TXT") { parseDohTxt(it) }
                .map { it.address.trim().trim('"') }
                .filter { it.isNotEmpty() }
                .distinct()
            mine.complete(records)
            return records
        } catch (error: Exception) {
            mine.completeExceptionally(error)
            throw error
        } finally {
            inFlightTxt.remove(host, mine)
        }
    }

    /**
     * The system resolver, capped: it runs on a side thread and the caller
     * stops waiting after [SYSTEM_BUDGET_MS] even if the native resolver
     * hangs, so a lookup's total stays bounded.
     */
    private fun systemLookup(host: String): List<InetAddress> {
        val future = racers.submit<List<InetAddress>> { Dns.SYSTEM.lookup(host) }
        return try {
            val addresses = filterForHost(host, future.get(SYSTEM_BUDGET_MS, TimeUnit.MILLISECONDS))
            if (addresses.isEmpty()) {
                throw UnknownHostException(
                    "DNS stage: only private/loopback addresses answered for $host",
                )
            }
            addresses
        } catch (error: UnknownHostException) {
            throw error
        } catch (error: Exception) {
            future.cancel(true)
            val cause = (error as? java.util.concurrent.ExecutionException)?.cause ?: error
            throw UnknownHostException(
                "DNS stage: no DoH provider answered for $host inside ${BUDGET_MS}ms " +
                    "and the system resolver failed or exceeded ${SYSTEM_BUDGET_MS}ms " +
                    "(${cause.javaClass.simpleName}: ${cause.message})",
            )
        }
    }

    /**
     * Starts providers [STAGGER_MS] apart; the first usable answer wins and
     * the rest are cancelled. A provider that fails or answers empty also
     * launches the next one immediately, so the less-known tail of the list
     * is reached inside the budget when the famous head is blocked fast
     * instead of waiting out every stagger. The whole race is bounded by
     * [BUDGET_MS] however the providers behave.
     */
    private fun raceProviders(
        host: String,
        type: String,
        parse: (String) -> List<DohAnswer>,
    ): List<DohAnswer> {
        val winner = AtomicReference<List<DohAnswer>?>(null)
        val done = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<Call>()
        val deadline = System.currentTimeMillis() + BUDGET_MS
        val launched = java.util.concurrent.atomic.AtomicInteger(0)
        fun launchNext() {
            val index = launched.getAndIncrement()
            if (index >= providers.size) return
            if (winner.get() != null || System.currentTimeMillis() >= deadline) return
            racers.execute {
                try {
                    val answers = queryProvider(providers[index], host, type, parse, calls)
                    if (answers.isNotEmpty() && winner.compareAndSet(null, answers)) {
                        done.countDown()
                    } else if (winner.get() == null) {
                        launchNext()
                    }
                } catch (error: Exception) {
                    LogUtil.w(TAG, "DoH provider failed for $host: ${error.javaClass.simpleName}")
                    if (winner.get() == null) launchNext()
                }
            }
        }
        launchNext()
        racers.execute {
            while (winner.get() == null && launched.get() < providers.size &&
                System.currentTimeMillis() < deadline
            ) {
                runCatching { Thread.sleep(STAGGER_MS) }
                launchNext()
            }
        }
        runCatching { done.await(BUDGET_MS, TimeUnit.MILLISECONDS) }
        calls.forEach { runCatching { it.cancel() } }
        return winner.get().orEmpty()
    }

    private fun queryProvider(
        provider: String,
        host: String,
        type: String,
        parse: (String) -> List<DohAnswer>,
        calls: CopyOnWriteArrayList<Call>,
    ): List<DohAnswer> {
        val encoded = URLEncoder.encode(host, "UTF-8")
        val request = Request.Builder()
            .url("$provider?name=$encoded&type=$type")
            .header("Accept", "application/dns-json")
            .get()
            .build()
        val call = dohClient.newCall(request)
        calls.add(call)
        call.execute().use { response ->
            if (!response.isSuccessful) {
                throw UnknownHostException("DoH $provider answered HTTP ${response.code} for $host")
            }
            return parse(response.body.string())
        }
    }

    /**
     * Parses a DNS JSON answer (Cloudflare/Google shape): keeps A records
     * only, in answer order, and returns nothing for a non-zero DNS status
     * (NXDOMAIN, SERVFAIL, ...) so the caller moves to the next provider.
     */
    internal fun parseDohJson(text: String): List<DohAnswer> = parseRecords(text, wantedType = 1) {
        ipLiteral(it) != null
    }

    /** TXT records from a DNS JSON answer, quotes stripped by the caller. */
    internal fun parseDohTxt(text: String): List<DohAnswer> = parseRecords(text, wantedType = 16) {
        it.isNotBlank()
    }

    private fun parseRecords(
        text: String,
        wantedType: Int,
        accept: (String) -> Boolean,
    ): List<DohAnswer> {
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return emptyList()
        val status = root.get("Status")?.takeIf { it.isJsonPrimitive }
            ?.runCatching { asInt }?.getOrNull() ?: return emptyList()
        if (status != 0) return emptyList()
        val answers = root.getAsJsonArray("Answer") ?: return emptyList()
        val out = ArrayList<DohAnswer>()
        for (element in answers) {
            if (!element.isJsonObject) continue
            val record = element.asJsonObject
            val type = record.get("type")?.takeIf { it.isJsonPrimitive }
                ?.runCatching { asInt }?.getOrNull() ?: continue
            if (type != wantedType) continue
            val data = record.get("data")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            if (!accept(data)) continue
            val ttl = record.get("TTL")?.takeIf { it.isJsonPrimitive }
                ?.runCatching { asLong }?.getOrNull() ?: 60L
            out.add(DohAnswer(data, ttl))
        }
        return out.distinctBy { it.address }
    }

    /**
     * Opera's sec-tunnel.com names only ever live on public addresses, and
     * the API leg dials the resolved IP with a self-signed certificate it
     * cannot check (see OperaEngine), so a private, loopback or otherwise
     * non-public answer for those names is a poisoned or filtered answer,
     * never a route: it is dropped before caching or dialling. Every other
     * host passes through untouched.
     */
    internal fun filterForHost(host: String, addresses: List<InetAddress>): List<InetAddress> {
        val name = host.lowercase().trimEnd('.')
        if (name != "sec-tunnel.com" && !name.endsWith(".sec-tunnel.com")) return addresses
        return addresses.filter { isPublicAddress(it) }
    }

    /** True only for a globally routable unicast address. */
    internal fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isLinkLocalAddress || address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return false
        }
        val bytes = address.address
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 0xff
            val b = bytes[1].toInt() and 0xff
            val c = bytes[2].toInt() and 0xff
            return when {
                a == 0 -> false // "this network"
                a == 100 && b in 64..127 -> false // CGNAT shared space
                a == 192 && b == 0 && c == 0 -> false // IETF special registry
                a == 192 && b == 0 && c == 2 -> false // TEST-NET-1
                a == 198 && b == 51 && c == 100 -> false // TEST-NET-2
                a == 203 && b == 0 && c == 113 -> false // TEST-NET-3
                a == 198 && (b == 18 || b == 19) -> false // benchmarking
                a >= 240 -> false // reserved, incl. broadcast
                else -> true
            }
        }
        if (bytes.size == 16) {
            // Unique-local fc00::/7 is not covered by isSiteLocalAddress.
            if ((bytes[0].toInt() and 0xfe) == 0xfc) return false
            // Documentation 2001:db8::/32.
            if (bytes[0].toInt() and 0xff == 0x20 && bytes[1].toInt() and 0xff == 0x01 &&
                bytes[2].toInt() and 0xff == 0x0d && bytes[3].toInt() and 0xff == 0xb8
            ) {
                return false
            }
            return true
        }
        return false
    }

    /** The address itself when [text] is an IPv4/IPv6 literal, else null. Never resolves. */
    internal fun ipLiteral(text: String): InetAddress? {
        val value = text.trim()
        val isV4 = value.count { it == '.' } == 3 && value.all { it.isDigit() || it == '.' } &&
            value.split('.').all { part ->
                part.isNotEmpty() && part.length <= 3 && (part.toIntOrNull() ?: 256) in 0..255 &&
                    (part.length == 1 || part[0] != '0')
            }
        val isV6 = value.contains(':') && value.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        if (!isV4 && !isV6) return null
        return runCatching { InetAddress.getByName(value) }.getOrNull()
    }
}
