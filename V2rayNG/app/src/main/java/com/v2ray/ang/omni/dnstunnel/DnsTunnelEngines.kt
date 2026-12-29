package com.v2ray.ang.omni.dnstunnel

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.fmt.DnsttFmt
import com.v2ray.ang.fmt.MasterDnsFmt
import com.v2ray.ang.fmt.SlipNetFmt
import com.v2ray.ang.fmt.SoarProfileFmt

/**
 * One catalog for every real DNS tunnel engine Omni ships, so the unified
 * «DNS tunnel» page, the engine race and the watchdog all describe the same
 * capabilities. Every flag below mirrors what the pinned native engine
 * actually accepts (see MASTERDNS_INTEGRATION.md / DNSTT_INTEGRATION.md and
 * the vendored client configs); nothing here promises a knob the engine
 * does not have.
 */
enum class DnsTunnelEngine(
    val id: String,
    val displayName: String,
    /** Transports the engine itself can speak to the resolver. */
    val transports: List<String>,
    /** The engine keeps several resolvers busy at once (pool / fanout). */
    val multiResolver: Boolean,
    /** The engine can send the same packet over several resolvers. */
    val packetDuplication: Boolean,
    /** The engine discovers its own usable MTU per resolver at startup. */
    val autoMtu: Boolean,
    /** A raw TCP stream exists that the built-in SSH layer can ride on. */
    val sshChain: Boolean,
    /** What the «key» field means for this engine; null = no key needed. */
    val keyKind: KeyKind?,
) {
    MASTERDNS(
        MasterDnsFmt.ENGINE_MASTERDNS, "MasterDNS",
        transports = listOf("udp"),
        multiResolver = true, packetDuplication = true, autoMtu = true,
        sshChain = false, keyKind = KeyKind.SHARED_SECRET,
    ),
    COTTENDNS(
        MasterDnsFmt.ENGINE_COTTENDNS, "CottenDNS",
        transports = listOf("udp", "tcp", "dot", "doh", "doh3", "doq"),
        multiResolver = true, packetDuplication = true, autoMtu = true,
        sshChain = false, keyKind = KeyKind.SHARED_SECRET,
    ),
    DNSTT_OFFICIAL(
        DnsttFmt.ENGINE_OFFICIAL, "DNSTT",
        transports = listOf("udp", "dot", "doh"),
        multiResolver = false, packetDuplication = false, autoMtu = false,
        sshChain = false, keyKind = KeyKind.NOISE_PUBLIC_KEY,
    ),
    DNSTT_COMPAT(
        DnsttFmt.ENGINE_DNSTT, "DNSTT (compat)",
        transports = listOf("udp", "tcp", "dot", "doh"),
        multiResolver = true, packetDuplication = true, autoMtu = false,
        sshChain = true, keyKind = KeyKind.NOISE_PUBLIC_KEY,
    ),
    NOIZDNS(
        DnsttFmt.ENGINE_NOIZDNS, "NoizDNS",
        transports = listOf("udp", "tcp", "dot", "doh"),
        multiResolver = true, packetDuplication = true, autoMtu = false,
        sshChain = true, keyKind = KeyKind.NOISE_PUBLIC_KEY,
    ),
    VAYDNS(
        DnsttFmt.ENGINE_VAYDNS, "VayDNS",
        transports = listOf("udp", "tcp", "dot", "doh"),
        multiResolver = true, packetDuplication = true, autoMtu = false,
        sshChain = true, keyKind = KeyKind.NOISE_PUBLIC_KEY,
    ),
    SLIPSTREAM(
        DnsttFmt.ENGINE_SLIPSTREAM, "Slipstream",
        transports = listOf("udp"),
        multiResolver = true, packetDuplication = false, autoMtu = false,
        sshChain = true, keyKind = null,
    ),
    SOAR(
        DnsttFmt.ENGINE_SOAR, "Soar",
        transports = listOf("udp", "tcp"),
        multiResolver = true, packetDuplication = false, autoMtu = false,
        sshChain = false, keyKind = KeyKind.SOAR_PUBLIC_KEY,
    ),
    ;

    enum class KeyKind { SHARED_SECRET, NOISE_PUBLIC_KEY, SOAR_PUBLIC_KEY }

    val isMasterFamily: Boolean get() = this == MASTERDNS || this == COTTENDNS

    companion object {
        fun ofProfile(profile: ProfileItem): DnsTunnelEngine? = when (profile.configType) {
            EConfigType.MASTERDNS -> entries.firstOrNull {
                it.isMasterFamily && it.id == (profile.masterDnsEngine ?: MasterDnsFmt.ENGINE_MASTERDNS)
            }
            EConfigType.DNSTT -> entries.firstOrNull {
                !it.isMasterFamily && it.id == (profile.dnsttEngine ?: DnsttFmt.ENGINE_OFFICIAL)
            }
            else -> null
        }

        fun byId(id: String?): DnsTunnelEngine? = entries.firstOrNull { it.id == id?.trim()?.lowercase() }
    }
}

/** Stealth/speed posture applied only through knobs each engine really has. */
enum class DnsTunnelMode { FAST, BALANCED, STEALTH }

/** The simple connect form: domain + key, everything else automatic. */
data class DnsTunnelSimpleInput(
    val engine: DnsTunnelEngine,
    val domain: String,
    val key: String = "",
    /** Resolver endpoints, best first; empty = engine default. */
    val resolvers: List<String> = emptyList(),
    val mode: DnsTunnelMode = DnsTunnelMode.BALANCED,
    val remarks: String = "",
    /** Optional SSH chain (only engines with [DnsTunnelEngine.sshChain]). */
    val sshUsername: String = "",
    val sshPassword: String = "",
    val sshHost: String = "127.0.0.1",
    val sshPort: Int = 22,
)

object DnsTunnelProfiles {

    /**
     * Builds a validated profile from the simple form, or null when the
     * engine's own normalizer rejects it. The caller shows a plain error;
     * no half-valid profile is ever saved.
     */
    fun build(input: DnsTunnelSimpleInput): ProfileItem? {
        val domain = input.domain.trim().lowercase().removeSuffix(".")
        if (domain.isEmpty()) return null
        val remarks = input.remarks.trim().ifEmpty { input.engine.displayName }
        val profile = if (input.engine.isMasterFamily) {
            buildMasterFamily(input, domain, remarks)
        } else {
            buildDnsttFamily(input, domain, remarks)
        } ?: return null
        return profile.takeIf { validate(it) == null }
    }

    /** Engine-normalizer problem text, or null when the profile is valid. */
    fun validate(profile: ProfileItem): String? = when (profile.configType) {
        EConfigType.MASTERDNS -> MasterDnsFmt.normalize(profile.copy())?.name
        EConfigType.DNSTT -> DnsttFmt.normalize(profile.copy())?.name
        else -> "NOT_DNS_TUNNEL"
    }

    private fun buildMasterFamily(input: DnsTunnelSimpleInput, domain: String, remarks: String): ProfileItem? {
        val key = input.key.trim()
        if (key.isEmpty()) return null
        val resolvers = input.resolvers.filter { it.isNotBlank() }
            .ifEmpty { listOf("8.8.8.8", "1.1.1.1", "9.9.9.9") }
        val document = if (input.engine == DnsTunnelEngine.COTTENDNS) {
            cottenDocument(domain, key, input.mode)
        } else {
            masterDocument(domain, key, input.mode)
        }
        val profile = ProfileItem.create(EConfigType.MASTERDNS).also {
            it.remarks = remarks
            it.masterDnsEngine = input.engine.id
            it.masterDnsConfig = document
            it.masterDnsResolvers = resolvers.joinToString("\n")
        }
        return profile.takeIf { MasterDnsFmt.normalize(it) == null }
    }

    /** MasterDnsVPN JSON document; keys are the upstream client's own. */
    internal fun masterDocument(domain: String, key: String, mode: DnsTunnelMode): String {
        val doc = JsonObject()
        doc.add("DOMAINS", com.google.gson.JsonArray().apply { add(domain) })
        // 1 = XOR in the upstream client; the server installer uses the same.
        doc.addProperty("DATA_ENCRYPTION_METHOD", 1)
        doc.addProperty("ENCRYPTION_KEY", key)
        doc.addProperty("PROTOCOL_TYPE", "SOCKS5")
        when (mode) {
            DnsTunnelMode.FAST -> {
                doc.addProperty("RESOLVER_BALANCING_STRATEGY", 5) // hybrid loss+latency
                doc.addProperty("PACKET_DUPLICATION_COUNT", 3)
                doc.addProperty("SETUP_PACKET_DUPLICATION_COUNT", 4)
                doc.addProperty("UPLOAD_COMPRESSION_TYPE", 1) // ZSTD
                doc.addProperty("DOWNLOAD_COMPRESSION_TYPE", 1)
                doc.addProperty("MAX_UPLOAD_MTU", 150)
                doc.addProperty("MAX_DOWNLOAD_MTU", 4000)
                doc.addProperty("SESSION_INIT_RACING_COUNT", 3)
            }
            DnsTunnelMode.BALANCED -> {
                doc.addProperty("RESOLVER_BALANCING_STRATEGY", 3) // least loss
                doc.addProperty("PACKET_DUPLICATION_COUNT", 2)
                doc.addProperty("SETUP_PACKET_DUPLICATION_COUNT", 2)
                doc.addProperty("MAX_UPLOAD_MTU", 150)
                doc.addProperty("MAX_DOWNLOAD_MTU", 1232)
            }
            DnsTunnelMode.STEALTH -> {
                // Smaller queries, no duplication burst, lazy keepalive: the
                // traffic looks like ordinary small DNS lookups, at real
                // speed cost. MasterDNS has no DoT/DoH hop, so UDP it is.
                doc.addProperty("RESOLVER_BALANCING_STRATEGY", 3)
                doc.addProperty("PACKET_DUPLICATION_COUNT", 1)
                doc.addProperty("SETUP_PACKET_DUPLICATION_COUNT", 1)
                doc.addProperty("MAX_UPLOAD_MTU", 80)
                doc.addProperty("MAX_DOWNLOAD_MTU", 512)
                doc.addProperty("SESSION_INIT_RACING_COUNT", 1)
                doc.addProperty("PING_AGGRESSIVE_INTERVAL_SECONDS", 1.0)
                doc.addProperty("PING_LAZY_INTERVAL_SECONDS", 3.0)
            }
        }
        doc.addProperty("AUTO_REMOVE_LOW_MTU_SERVERS", true)
        doc.addProperty("RECHECK_INACTIVE_SERVERS_ENABLED", true)
        doc.addProperty("AUTO_DISABLE_TIMEOUT_SERVERS", true)
        return doc.toString()
    }

    /** CottenDNS TOML document; keys are the upstream client's own. */
    internal fun cottenDocument(domain: String, key: String, mode: DnsTunnelMode): String {
        fun esc(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"")
        val lines = mutableListOf(
            "DOMAINS = [\"${esc(domain)}\"]",
            "DATA_ENCRYPTION_METHOD = 1",
            "ENCRYPTION_KEY = \"${esc(key)}\"",
            "TUNNEL_MODE = \"legacy\"",
        )
        when (mode) {
            DnsTunnelMode.FAST -> lines += listOf(
                "CONFIG_PRESET = \"speed\"",
                "RESOLVER_TRANSPORT = \"auto\"",
            )
            DnsTunnelMode.BALANCED -> lines += listOf(
                "RESOLVER_TRANSPORT = \"auto\"",
            )
            DnsTunnelMode.STEALTH -> lines += listOf(
                // Encrypted resolver hop + padding + case randomization.
                // Needs a resolver that really serves DoT on 853; the page
                // says so instead of silently falling back to plaintext.
                "CONFIG_PRESET = \"survival\"",
                "RESOLVER_TRANSPORT = \"dot\"",
                "RESOLVER_DOT_PORT = 853",
                "DNS_PADDING_BLOCK_SIZE = 128",
                "DNS_QNAME_CASE_RANDOMIZATION = true",
                "QNAME_LABEL_COUNT_JITTER = true",
                "QUERY_TIMING_JITTER = 0.3",
                "EDNS_UDP_SIZE = 1232",
            )
        }
        return lines.joinToString("\n") + "\n"
    }

    private fun buildDnsttFamily(input: DnsTunnelSimpleInput, domain: String, remarks: String): ProfileItem? {
        val engine = input.engine
        val resolvers = input.resolvers.filter { it.isNotBlank() }
        val transport = when {
            engine == DnsTunnelEngine.SLIPSTREAM -> "udp"
            input.mode == DnsTunnelMode.STEALTH && "doh" in engine.transports -> "doh"
            input.mode == DnsTunnelMode.STEALTH && "dot" in engine.transports -> "dot"
            else -> "udp"
        }
        val resolverValue = when {
            resolvers.isNotEmpty() -> resolvers.joinToString(",")
            transport == "doh" -> "https://dns.google/dns-query"
            transport == "dot" -> "dns.google:853"
            else -> "8.8.8.8"
        }
        val profile = ProfileItem.create(EConfigType.DNSTT).also {
            it.remarks = remarks
            it.dnsttEngine = engine.id
            it.dnsttTransport = transport
            it.dnsttResolver = if (engine.multiResolver) resolverValue else resolverValue.substringBefore(',')
            it.dnsttDomain = domain
            it.dnsttPublicKey = input.key.trim()
            it.dnsttResolverMode = "fanout"
            it.dnsttRrSpreadCount = 3
        }
        applyMode(profile, engine, input.mode)
        if (input.sshUsername.isNotBlank()) {
            if (!engine.sshChain) return null
            profile.dnsttSshEnabled = true
            profile.dnsttSshUsername = input.sshUsername.trim()
            profile.dnsttSshPassword = input.sshPassword
            profile.dnsttSshHost = input.sshHost.trim().ifEmpty { "127.0.0.1" }
            profile.dnsttSshPort = input.sshPort
            profile.dnsttSshAuthType = "password"
        }
        return profile.takeIf { DnsttFmt.normalize(it) == null }
    }

    /**
     * Applies the posture through fields the selected engine accepts.
     * Engines without a knob simply keep their default; the UI capability
     * line says which knobs exist instead of pretending.
     */
    fun applyMode(profile: ProfileItem, engine: DnsTunnelEngine, mode: DnsTunnelMode) {
        when (engine) {
            DnsTunnelEngine.NOIZDNS, DnsTunnelEngine.DNSTT_COMPAT -> {
                profile.dnsttNoiz = engine == DnsTunnelEngine.NOIZDNS || mode != DnsTunnelMode.FAST
                profile.dnsttStealth = mode == DnsTunnelMode.STEALTH
                profile.dnsttMaxPayload = when (mode) {
                    DnsTunnelMode.FAST -> 0
                    DnsTunnelMode.BALANCED -> 180
                    DnsTunnelMode.STEALTH -> 90
                }
                profile.dnsttRrSpreadCount = when (mode) {
                    DnsTunnelMode.FAST -> 5
                    DnsTunnelMode.BALANCED -> 3
                    DnsTunnelMode.STEALTH -> 1
                }
            }
            DnsTunnelEngine.VAYDNS -> {
                profile.vaydnsRecordType = "txt"
                profile.vaydnsMaxQnameLen = when (mode) {
                    DnsTunnelMode.FAST -> 253
                    DnsTunnelMode.BALANCED -> 160
                    DnsTunnelMode.STEALTH -> 101
                }
                profile.vaydnsRps = when (mode) {
                    DnsTunnelMode.FAST -> 0.0
                    DnsTunnelMode.BALANCED -> 50.0
                    DnsTunnelMode.STEALTH -> 8.0
                }
                profile.dnsttMaxPayload = if (mode == DnsTunnelMode.STEALTH) 90 else 0
            }
            DnsTunnelEngine.SLIPSTREAM -> {
                profile.slipstreamCongestionControl = "bbr"
                profile.slipstreamKeepAlive = when (mode) {
                    DnsTunnelMode.FAST -> 2_000
                    DnsTunnelMode.BALANCED -> 5_000
                    DnsTunnelMode.STEALTH -> 15_000
                }
            }
            else -> Unit // official DNSTT / Soar / master family: transport or document carries the mode
        }
    }

    /**
     * Replaces the resolver set of an existing profile with [resolvers]
     * (best first), capped at what the engine can use. Returns null when
     * the result would be invalid.
     */
    fun withResolvers(profile: ProfileItem, resolvers: List<String>): ProfileItem? {
        val engine = DnsTunnelEngine.ofProfile(profile) ?: return null
        val clean = resolvers.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return null
        val candidate = profile.copy()
        if (engine.isMasterFamily) {
            candidate.masterDnsResolvers = clean.joinToString("\n")
        } else {
            candidate.dnsttTransport = "udp"
            candidate.dnsttResolver = if (engine.multiResolver) clean.joinToString(",") else clean.first()
            candidate.dnsttResolverAuthorities = null
        }
        return candidate.takeIf { validate(it) == null }
    }

    /** Current resolver endpoints of a profile, in stored order. */
    fun resolversOf(profile: ProfileItem): List<String> {
        val engine = DnsTunnelEngine.ofProfile(profile) ?: return emptyList()
        return if (engine.isMasterFamily) {
            MasterDnsFmt.normalizeResolvers(profile.masterDnsResolvers)
                .split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        } else {
            DnsttFmt.engineResolver(profile.dnsttResolver.orEmpty())
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }
    }

    /** Share link for a DNS tunnel profile (same URI the importer accepts). */
    fun shareLink(profile: ProfileItem): String {
        val engine = DnsTunnelEngine.ofProfile(profile) ?: return ""
        return when {
            engine == DnsTunnelEngine.COTTENDNS -> AppConfig.COTTENDNS + MasterDnsFmt.toUri(profile)
            engine.isMasterFamily -> profile.configType.protocolScheme + MasterDnsFmt.toUri(profile)
            engine == DnsTunnelEngine.SOAR -> AppConfig.SOAR + DnsttFmt.toUri(profile)
            else -> profile.configType.protocolScheme + DnsttFmt.toUri(profile)
        }
    }

    /**
     * Parses a pasted/scanned DNS tunnel link in its original shape:
     * slipnet://, stormdns://, masterdns://, cottendns://, soar://,
     * dnstt://, or a raw MasterDNS/CottenDNS/StormDNS client document.
     * Null when it is none of those.
     */
    fun parseLink(text: String): ProfileItem? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        SlipNetFmt.parse(trimmed)?.let { return it }
        MasterDnsFmt.parse(trimmed)?.let { return it }
        DnsttFmt.parse(trimmed)?.let { return it }
        MasterDnsFmt.parseAny(trimmed)?.let { return it }
        return null
    }

    /** Domain + key summary for lists; never includes the secret itself. */
    fun domainOf(profile: ProfileItem): String {
        val engine = DnsTunnelEngine.ofProfile(profile) ?: return profile.server.orEmpty()
        return if (engine.isMasterFamily) {
            MasterDnsFmt.document(profile.masterDnsConfig.orEmpty())?.domains?.firstOrNull()
                ?: profile.server.orEmpty()
        } else {
            profile.dnsttDomain ?: profile.server.orEmpty()
        }
    }

    /** True when the loopback SOCKS listener needs auth (watchdog probe limit). */
    fun socksNeedsAuth(profile: ProfileItem): Boolean {
        val engine = DnsTunnelEngine.ofProfile(profile) ?: return false
        return if (engine.isMasterFamily) {
            !MasterDnsFmt.document(profile.masterDnsConfig.orEmpty())?.socksPass.isNullOrEmpty()
        } else {
            !profile.dnsttSocksUsername.isNullOrEmpty()
        }
    }

    internal fun masterDocumentField(document: String, key: String): String? = runCatching {
        JsonParser.parseString(document).asJsonObject.get(key)?.toString()
    }.getOrNull()
}

/**
 * One-tap postures applied onto a profile's existing settings. A preset only
 * writes the ordinary engine fields/documents the editors already expose, so
 * everything stays hand-editable afterwards; domain, key, resolvers and SSH
 * credentials are never touched.
 */
enum class DnsTunnelPreset { IRAN, SURVIVAL, SPEED }

object DnsTunnelPresets {

    /** Returns a validated copy with [preset] applied, or null if invalid. */
    fun apply(profile: ProfileItem, preset: DnsTunnelPreset): ProfileItem? {
        val engine = DnsTunnelEngine.ofProfile(profile) ?: return null
        val candidate = profile.copy()
        when {
            engine == DnsTunnelEngine.COTTENDNS -> applyCotten(candidate, preset)
            engine.isMasterFamily -> applyMaster(candidate, preset)
            engine == DnsTunnelEngine.SOAR -> applySoar(candidate, preset)
            else -> applyDnsttFamily(candidate, engine, preset)
        }
        return candidate.takeIf { DnsTunnelProfiles.validate(it) == null }
    }

    private fun applyMaster(profile: ProfileItem, preset: DnsTunnelPreset) {
        val raw = profile.masterDnsConfig.orEmpty()
        if (!raw.trimStart().startsWith("{")) {
            // Raw TOML MasterDNS/StormDNS document: same keys, line edits.
            var doc = raw
            fun set(key: String, value: String) {
                val line = "$key = $value"
                val pattern = Regex("(?m)^\\s*$key\\s*=.*$")
                doc = if (pattern.containsMatchIn(doc)) {
                    pattern.replace(doc, line)
                } else {
                    doc.trimEnd() + "\n" + line + "\n"
                }
            }
            when (preset) {
                DnsTunnelPreset.IRAN -> {
                    set("RESOLVER_BALANCING_STRATEGY", "3")
                    set("PACKET_DUPLICATION_COUNT", "2")
                    set("MAX_UPLOAD_MTU", "120")
                    set("MAX_DOWNLOAD_MTU", "1232")
                }
                DnsTunnelPreset.SURVIVAL -> {
                    set("RESOLVER_BALANCING_STRATEGY", "3")
                    set("PACKET_DUPLICATION_COUNT", "1")
                    set("MAX_UPLOAD_MTU", "80")
                    set("MAX_DOWNLOAD_MTU", "512")
                }
                DnsTunnelPreset.SPEED -> {
                    set("RESOLVER_BALANCING_STRATEGY", "5")
                    set("PACKET_DUPLICATION_COUNT", "3")
                    set("MAX_UPLOAD_MTU", "150")
                    set("MAX_DOWNLOAD_MTU", "4000")
                }
            }
            profile.masterDnsConfig = doc
            return
        }
        val doc = runCatching {
            JsonParser.parseString(raw).asJsonObject
        }.getOrNull() ?: return
        when (preset) {
            DnsTunnelPreset.IRAN -> {
                // Iranian paths drop and hijack: least-loss balancing, moderate
                // duplication, MTU that survives small-answer resolvers.
                doc.addProperty("RESOLVER_BALANCING_STRATEGY", 3)
                doc.addProperty("PACKET_DUPLICATION_COUNT", 2)
                doc.addProperty("SETUP_PACKET_DUPLICATION_COUNT", 3)
                doc.addProperty("MAX_UPLOAD_MTU", 120)
                doc.addProperty("MAX_DOWNLOAD_MTU", 1232)
                doc.addProperty("SESSION_INIT_RACING_COUNT", 3)
            }
            DnsTunnelPreset.SURVIVAL -> {
                doc.addProperty("RESOLVER_BALANCING_STRATEGY", 3)
                doc.addProperty("PACKET_DUPLICATION_COUNT", 1)
                doc.addProperty("SETUP_PACKET_DUPLICATION_COUNT", 2)
                doc.addProperty("MAX_UPLOAD_MTU", 80)
                doc.addProperty("MAX_DOWNLOAD_MTU", 512)
                doc.addProperty("SESSION_INIT_RACING_COUNT", 1)
                doc.addProperty("PING_AGGRESSIVE_INTERVAL_SECONDS", 1.0)
                doc.addProperty("PING_LAZY_INTERVAL_SECONDS", 3.0)
            }
            DnsTunnelPreset.SPEED -> {
                doc.addProperty("RESOLVER_BALANCING_STRATEGY", 5)
                doc.addProperty("PACKET_DUPLICATION_COUNT", 3)
                doc.addProperty("SETUP_PACKET_DUPLICATION_COUNT", 4)
                doc.addProperty("UPLOAD_COMPRESSION_TYPE", 1)
                doc.addProperty("DOWNLOAD_COMPRESSION_TYPE", 1)
                doc.addProperty("MAX_UPLOAD_MTU", 150)
                doc.addProperty("MAX_DOWNLOAD_MTU", 4000)
                doc.addProperty("SESSION_INIT_RACING_COUNT", 3)
            }
        }
        doc.addProperty("AUTO_REMOVE_LOW_MTU_SERVERS", true)
        doc.addProperty("RECHECK_INACTIVE_SERVERS_ENABLED", true)
        doc.addProperty("AUTO_DISABLE_TIMEOUT_SERVERS", true)
        profile.masterDnsConfig = doc.toString()
    }

    private fun applyCotten(profile: ProfileItem, preset: DnsTunnelPreset) {
        var doc = profile.masterDnsConfig.orEmpty()
        fun set(key: String, value: String) {
            val line = "$key = $value"
            val pattern = Regex("(?m)^\\s*$key\\s*=.*$")
            doc = if (pattern.containsMatchIn(doc)) {
                pattern.replace(doc, line)
            } else {
                doc.trimEnd() + "\n" + line + "\n"
            }
        }
        when (preset) {
            DnsTunnelPreset.IRAN -> {
                set("RESOLVER_DISCOVERY_COUNTRY", "\"IR\"")
                set("RESOLVER_DISCOVERY_ENABLED", "true")
                set("RESOLVER_IGNORE_INJECTED_NXDOMAIN", "true")
                set("RESOLVER_TRANSPORT", "\"auto\"")
                set("ADAPTIVE_DUPLICATION", "true")
            }
            DnsTunnelPreset.SURVIVAL -> {
                set("CONFIG_PRESET", "\"survival\"")
                set("DNS_PADDING_BLOCK_SIZE", "128")
                set("DNS_QNAME_CASE_RANDOMIZATION", "true")
                set("QNAME_LABEL_COUNT_JITTER", "true")
                set("QUERY_TIMING_JITTER", "0.3")
                set("EDNS_UDP_SIZE", "1232")
            }
            DnsTunnelPreset.SPEED -> {
                set("CONFIG_PRESET", "\"speed\"")
                set("RESOLVER_TRANSPORT", "\"auto\"")
                set("ADAPTIVE_DUPLICATION", "true")
            }
        }
        profile.masterDnsConfig = doc
    }

    private fun applySoar(profile: ProfileItem, preset: DnsTunnelPreset) {
        val canonical = SoarProfileFmt.normalizeSettings(profile.soarSettings) ?: return
        val settings = JsonParser.parseString(canonical).asJsonObject
        when (preset) {
            DnsTunnelPreset.IRAN -> {
                settings.addProperty("country", "IR")
                settings.addProperty("discovery", true)
                settings.addProperty("discoveryWant", 4)
                settings.addProperty("safeQName", 101)
                settings.addProperty("maxAnswer", 1232)
            }
            DnsTunnelPreset.SURVIVAL -> {
                settings.addProperty("country", "IR")
                settings.addProperty("discovery", true)
                settings.addProperty("discoveryWant", 2)
                settings.addProperty("safeQName", 101)
                settings.addProperty("maxQName", 160)
                settings.addProperty("maxAnswer", 512)
                settings.addProperty("maxInflight", 32)
            }
            DnsTunnelPreset.SPEED -> {
                settings.addProperty("discovery", true)
                settings.addProperty("discoveryWant", 4)
                settings.addProperty("safeQName", 160)
                settings.addProperty("maxQName", 253)
                settings.addProperty("maxAnswer", 1232)
                settings.addProperty("maxInflight", 256)
                settings.addProperty("maxStreams", 128)
            }
        }
        profile.soarSettings = SoarProfileFmt.normalizeSettings(settings.toString())
            ?: profile.soarSettings
    }

    private fun applyDnsttFamily(
        profile: ProfileItem,
        engine: DnsTunnelEngine,
        preset: DnsTunnelPreset,
    ) {
        when (preset) {
            DnsTunnelPreset.IRAN -> {
                if (engine != DnsTunnelEngine.DNSTT_OFFICIAL) {
                    profile.dnsttResolverMode = "fanout"
                    profile.dnsttRrSpreadCount = 3
                }
                if (engine == DnsTunnelEngine.NOIZDNS || engine == DnsTunnelEngine.DNSTT_COMPAT) {
                    profile.dnsttNoiz = true
                    profile.dnsttStealth = true
                    profile.dnsttMaxPayload = 140
                }
                if (engine == DnsTunnelEngine.VAYDNS) {
                    profile.vaydnsRecordType = "txt"
                    profile.vaydnsMaxQnameLen = 130
                    profile.vaydnsRps = 25.0
                }
                if (engine == DnsTunnelEngine.SLIPSTREAM) {
                    profile.slipstreamCongestionControl = "bbr"
                    profile.slipstreamKeepAlive = 3_000
                }
            }
            DnsTunnelPreset.SURVIVAL -> {
                if (engine != DnsTunnelEngine.DNSTT_OFFICIAL &&
                    engine != DnsTunnelEngine.SLIPSTREAM
                ) {
                    profile.dnsttResolverMode = "roundrobin"
                    profile.dnsttRrSpreadCount = 1
                }
                if (engine == DnsTunnelEngine.NOIZDNS || engine == DnsTunnelEngine.DNSTT_COMPAT) {
                    profile.dnsttNoiz = true
                    profile.dnsttStealth = true
                    profile.dnsttMaxPayload = 90
                }
                if (engine == DnsTunnelEngine.VAYDNS) {
                    profile.vaydnsRecordType = "txt"
                    profile.vaydnsMaxQnameLen = 101
                    profile.vaydnsRps = 8.0
                    profile.dnsttMaxPayload = 90
                }
                if (engine == DnsTunnelEngine.SLIPSTREAM) {
                    profile.slipstreamCongestionControl = "bbr"
                    profile.slipstreamKeepAlive = 15_000
                }
            }
            DnsTunnelPreset.SPEED -> {
                if (engine != DnsTunnelEngine.DNSTT_OFFICIAL &&
                    engine != DnsTunnelEngine.SLIPSTREAM
                ) {
                    profile.dnsttResolverMode = "fanout"
                    profile.dnsttRrSpreadCount = 5
                }
                if (engine == DnsTunnelEngine.NOIZDNS || engine == DnsTunnelEngine.DNSTT_COMPAT) {
                    profile.dnsttStealth = false
                    profile.dnsttMaxPayload = 0
                }
                if (engine == DnsTunnelEngine.VAYDNS) {
                    profile.vaydnsMaxQnameLen = 253
                    profile.vaydnsRps = 0.0
                    profile.dnsttMaxPayload = 0
                }
                if (engine == DnsTunnelEngine.SLIPSTREAM) {
                    profile.slipstreamCongestionControl = "bbr"
                    profile.slipstreamKeepAlive = 2_000
                    profile.slipstreamGsoEnabled = true
                }
            }
        }
    }
}
