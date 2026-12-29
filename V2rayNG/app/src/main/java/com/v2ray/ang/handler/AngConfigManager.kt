package com.v2ray.ang.handler

import android.content.Context
import android.graphics.Bitmap
import android.text.TextUtils
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.TlsSettingsCheck
import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.dto.entities.SubscriptionUsageInfo
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.fmt.AnyTlsFmt
import com.v2ray.ang.fmt.TrustTunnelFmt
import com.v2ray.ang.fmt.NaiveFmt
import com.v2ray.ang.fmt.ClashFmt
import com.v2ray.ang.fmt.CustomFmt
import com.v2ray.ang.fmt.CustomOutboundFmt
import com.v2ray.ang.fmt.DnsttFmt
import com.v2ray.ang.fmt.EngineFmt
import com.v2ray.ang.fmt.OpenVpnFmt
import com.v2ray.ang.fmt.GutsFmt
import com.v2ray.ang.fmt.Hysteria2Fmt
import com.v2ray.ang.fmt.MasqueFmt
import com.v2ray.ang.fmt.MasterDnsFmt
import com.v2ray.ang.fmt.ShadowQuicFmt
import com.v2ray.ang.fmt.ShadowsocksFmt
import com.v2ray.ang.fmt.SingBoxFmt
import com.v2ray.ang.fmt.SlipNetFmt
import com.v2ray.ang.fmt.SocksFmt
import com.v2ray.ang.fmt.TrojanFmt
import com.v2ray.ang.fmt.TuicFmt
import com.v2ray.ang.fmt.V2rayNFmt
import com.v2ray.ang.fmt.VlessFmt
import com.v2ray.ang.fmt.VmessFmt
import com.v2ray.ang.fmt.WireguardFmt
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.QRCodeDecoder
import com.v2ray.ang.util.Utils
import okhttp3.Headers
import java.net.URI

object AngConfigManager {

    private data class ParsedProfile(
        val profile: ProfileItem,
        val rawConfig: String? = null,
    )

    // Parser mapping for different config types (lazy initialized)
    private val configFmtParsers: Map<String, (String) -> ProfileItem?> by lazy {
        mapOf(
            EConfigType.VMESS.protocolScheme to VmessFmt::parse,
            EConfigType.SHADOWSOCKS.protocolScheme to ShadowsocksFmt::parse,
            EConfigType.SOCKS.protocolScheme to SocksFmt::parse,
            AppConfig.SOCKS4 to SocksFmt::parse,
            AppConfig.SOCKS5 to SocksFmt::parse,
            EConfigType.TROJAN.protocolScheme to TrojanFmt::parse,
            EConfigType.VLESS.protocolScheme to VlessFmt::parse,
            EConfigType.WIREGUARD.protocolScheme to WireguardFmt::parse,
            EConfigType.NAIVE.protocolScheme to NaiveFmt::parse,
            "naive://" to NaiveFmt::parse,
            EConfigType.TUIC.protocolScheme to TuicFmt::parse,
            EConfigType.ANYTLS.protocolScheme to AnyTlsFmt::parse,
            EConfigType.TRUSTTUNNEL.protocolScheme to TrustTunnelFmt::parse,
            EConfigType.SHADOWQUIC.protocolScheme to ShadowQuicFmt::parse,
            EConfigType.HYSTERIA2.protocolScheme to Hysteria2Fmt::parse,
            EConfigType.MASQUE.protocolScheme to MasqueFmt::parse,
            AppConfig.HY2 to Hysteria2Fmt::parse,
            EConfigType.AETHER.protocolScheme to AetherFmt::parse,
            EConfigType.MASTERDNS.protocolScheme to MasterDnsFmt::parse,
            AppConfig.COTTENDNS to MasterDnsFmt::parse,
            AppConfig.STORMDNS to MasterDnsFmt::parse,
            AppConfig.SOAR to DnsttFmt::parse,
            EConfigType.DNSTT.protocolScheme to DnsttFmt::parse,
            AppConfig.SLIPNET to SlipNetFmt::parse,
            EConfigType.GUTS.protocolScheme to GutsFmt::parse,
            EConfigType.BYEDPI.protocolScheme to EngineFmt::parseByedpi,
            EConfigType.GEPH.protocolScheme to EngineFmt::parseGeph,
            EConfigType.LANTERN.protocolScheme to EngineFmt::parseLantern,
        )
    }

    /**
     * Shares the configuration to the clipboard.
     *
     * @param context The context.
     * @param guid The GUID of the configuration.
     * @return The result code.
     */
    fun share2Clipboard(context: Context, guid: String): Int {
        try {
            val conf = shareConfig(guid)
            if (TextUtils.isEmpty(conf)) {
                return -1
            }

            Utils.setClipboard(context, conf)

        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share config to clipboard", e)
            return -1
        }
        return 0
    }

    /**
     * Shares non-custom configurations to the clipboard.
     *
     * @param context The context.
     * @param serverList The list of server GUIDs.
     * @return The number of configurations shared.
     */
    fun shareNonCustomConfigsToClipboard(context: Context, serverList: List<String>): Int {
        try {
            val sb = StringBuilder()
            for (guid in serverList) {
                val url = shareConfig(guid)
                if (TextUtils.isEmpty(url)) {
                    continue
                }
                sb.append(url)
                sb.appendLine()
            }
            if (sb.count() > 0) {
                Utils.setClipboard(context, sb.toString())
            }
            return sb.lines().count() - 1
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share non-custom configs to clipboard", e)
            return -1
        }
    }

    /**
     * Shares the configuration as a QR code.
     *
     * @param guid The GUID of the configuration.
     * @return The QR code bitmap.
     */
    fun share2QRCode(guid: String): Bitmap? {
        try {
            val conf = shareConfig(guid)
            if (TextUtils.isEmpty(conf)) {
                return null
            }
            return QRCodeDecoder.createQRCode(conf)

        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share config as QR code", e)
            return null
        }
    }

    /**
     * Shares the full content of the configuration to the clipboard.
     *
     * @param context The context.
     * @param guid The GUID of the configuration.
     * @return The result code.
     */
    fun shareFullContent2Clipboard(context: Context, guid: String?): Int {
        try {
            if (guid == null) return -1
            val result = CoreConfigManager.getV2rayConfig(context, guid)
            if (result.status) {
                Utils.setClipboard(context, result.content)
            } else {
                return -1
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share full content to clipboard", e)
            return -1
        }
        return 0
    }

    /**
     * Shares the configuration.
     *
     * @param guid The GUID of the configuration.
     * @return The configuration string.
     */
    private fun shareConfig(guid: String): String {
        try {
            val config = MmkvManager.decodeServerConfig(guid) ?: return ""

            val scheme = when {
                config.configType == EConfigType.MASTERDNS && config.masterDnsEngine == MasterDnsFmt.ENGINE_COTTENDNS -> AppConfig.COTTENDNS
                config.configType == EConfigType.DNSTT && config.dnsttEngine == DnsttFmt.ENGINE_SOAR -> AppConfig.SOAR
                else -> config.configType.protocolScheme
            }
            if (config.configType == EConfigType.OPENVPN) return config.openvpnConfig.orEmpty()
            return scheme + when (config.configType) {
                EConfigType.VMESS -> VmessFmt.toUri(config)
                EConfigType.SHADOWSOCKS -> ShadowsocksFmt.toUri(config)
                EConfigType.SOCKS -> SocksFmt.toUri(config)
                EConfigType.VLESS -> VlessFmt.toUri(config)
                EConfigType.TROJAN -> TrojanFmt.toUri(config)
                EConfigType.WIREGUARD -> WireguardFmt.toUri(config)
                EConfigType.NAIVE -> NaiveFmt.toUri(config).removePrefix(scheme)
                EConfigType.TUIC -> TuicFmt.toUri(config).removePrefix(scheme)
                EConfigType.ANYTLS -> AnyTlsFmt.toUri(config).removePrefix(scheme)
                EConfigType.TRUSTTUNNEL -> TrustTunnelFmt.toUri(config).removePrefix(scheme)
                EConfigType.SHADOWQUIC -> ShadowQuicFmt.toUri(config).removePrefix(scheme)
                EConfigType.HYSTERIA2 -> Hysteria2Fmt.toUri(config)
                EConfigType.MASQUE -> MasqueFmt.toUri(config)
                EConfigType.AETHER -> AetherFmt.toUri(config)
                EConfigType.MASTERDNS -> MasterDnsFmt.toUri(config)
                EConfigType.DNSTT -> DnsttFmt.toUri(config)
                EConfigType.GUTS -> GutsFmt.toUri(config).orEmpty()
                EConfigType.BYEDPI -> EngineFmt.byedpiToUri(config).removePrefix(scheme)
                EConfigType.GEPH -> EngineFmt.gephToUri(config).removePrefix(scheme)
                EConfigType.LANTERN -> EngineFmt.lanternToUri(config).removePrefix(scheme)
                // An OpenVPN profile shares as its .ovpn text, which re-imports as itself.
                EConfigType.OPENVPN -> config.openvpnConfig.orEmpty()
                else -> {}
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share config for GUID: $guid", e)
            return ""
        }
    }

    /**
     * Imports a batch of configurations.
     *
     * @param server The server string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return A pair containing the number of configurations and subscriptions imported.
     */
    fun importBatchConfig(server: String?, subid: String, append: Boolean): Pair<Int, Int> {
        return try {
            val decoded = Utils.decode(server)
            var count = parseBatchConfig(decoded, subid, append)
            if (count <= 0) {
                count = parseStructuredSubscription(decoded, subid, append) ?: 0
            }
            if (count <= 0) {
                count = parseBatchConfig(server, subid, append)
            }
            if (count <= 0) {
                count = parseCustomConfigServer(server, subid, append)
            }

            var countSub = parseBatchSubscription(server)
            if (countSub <= 0) {
                countSub = parseBatchSubscription(Utils.decode(server))
            }
            if (countSub > 0) {
                updateConfigViaSubAll()
            }

            count to countSub
        } catch (e: ProfileStorageException) {
            LogUtil.e(AppConfig.TAG, "Failed to store imported profiles", e)
            0 to 0
        }
    }

    /** What one «اتصال داخل Omni» subscription import did. */
    data class SubscriptionImportResult(
        val subscriptionId: String,
        val configCount: Int,
        val created: Boolean,
    ) {
        val success: Boolean get() = subscriptionId.isNotBlank() && configCount > 0
    }

    /**
     * The plan for importing [url] under [remarks]: reuse the subscription
     * already holding that exact URL (so re-tapping «اتصال داخل Omni» heals
     * an empty group instead of doing nothing), else create one named
     * [remarks] — never the generic "import sub" the batch importer used
     * when the URL carried no fragment, which also threw the panel's label
     * away. Pure, so the decision is unit-tested without storage.
     */
    internal fun subscriptionImportPlan(
        existing: List<Pair<String, String>>,
        url: String,
        remarks: String,
    ): Pair<String?, String> {
        val cleanUrl = url.trim()
        val reuse = existing.firstOrNull { it.second.trim() == cleanUrl }?.first
        val name = remarks.trim().ifBlank {
            runCatching { URI(Utils.fixIllegalUrl(cleanUrl)).fragment }.getOrNull()
                ?.trim()?.takeIf { it.isNotBlank() } ?: "import sub"
        }
        return reuse to name
    }

    /**
     * Imports one subscription URL (the panel's «اتصال داخل Omni»): creates
     * or reuses its group under [remarks], then updates ONLY that
     * subscription — the old path ran the batch importer, which updated
     * every subscription, discarded the result, and reported success when
     * the group was merely created, configs or not. A failed first update
     * is retried once, so a transient fetch failure does not leave an
     * empty group behind. Blocking; call off the main thread.
     */
    fun importSubscriptionUrl(url: String, remarks: String): SubscriptionImportResult {
        val cleanUrl = url.trim()
        if (!Utils.isValidSubUrl(cleanUrl)) {
            return SubscriptionImportResult("", 0, created = false)
        }
        val (cache, created) = ensureSubscriptionGroup(cleanUrl, remarks)
            ?: return SubscriptionImportResult("", 0, created = false)
        var result = updateConfigViaSub(cache)
        if (result.configCount <= 0) {
            result = updateConfigViaSub(cache)
        }
        return SubscriptionImportResult(
            subscriptionId = cache.guid,
            configCount = result.configCount,
            created = created,
        )
    }

    /**
     * The subscription group for [cleanUrl] under [remarks], created or
     * reused exactly as [importSubscriptionUrl] has always done it, with
     * whether it was created. Null when the storage refused the new group.
     */
    private fun ensureSubscriptionGroup(
        cleanUrl: String,
        remarks: String,
    ): Pair<SubscriptionCache, Boolean>? {
        val existing = MmkvManager.decodeSubscriptions()
        val (reuseId, name) = subscriptionImportPlan(
            existing.map { it.guid to it.subscription.url }, cleanUrl, remarks,
        )
        val cache = if (reuseId != null) {
            existing.first { it.guid == reuseId }.also { found ->
                // Heal the generic name earlier imports left behind.
                if (found.subscription.remarks == "import sub" && name != "import sub") {
                    found.subscription.remarks = name
                    MmkvManager.tryEncodeSubscription(found.guid, found.subscription)
                }
            }
        } else {
            val item = SubscriptionItem().apply {
                this.remarks = name
                this.url = cleanUrl
            }
            val guid = MmkvManager.tryEncodeSubscription("", item) ?: return null
            SubscriptionCache(guid, item)
        }
        return cache to (reuseId == null)
    }

    /**
     * Imports the panel's «اتصال داخل Omni» subscription together with the
     * configs the panel itself already holds: the group is created or
     * reused for [url] under [label] exactly as [importSubscriptionUrl]
     * does, then [configs] are stored into it directly, with no network
     * fetch at all — fetching the sub from inside the app is what failed
     * on the phone's network and left the group empty, while the panel
     * page that sent them had already loaded fine. Only when [configs]
     * is empty, or none of them parses, does this fall back to fetching
     * [url] through [updateConfigViaSub], retried once like
     * [importSubscriptionUrl]. Blocking; call off the main thread.
     */
    fun importSubscriptionWithConfigs(
        url: String,
        label: String,
        configs: List<String>,
    ): SubscriptionImportResult {
        val cleanUrl = url.trim()
        if (!Utils.isValidSubUrl(cleanUrl)) {
            return SubscriptionImportResult("", 0, created = false)
        }
        return importSubscriptionWithConfigs(
            cleanUrl, label, configs,
            ensureGroup = ::ensureSubscriptionGroup,
            storeDirect = ::storeDirectConfigs,
            fetch = { cache -> updateConfigViaSub(cache).configCount },
        )
    }

    /**
     * The decision inside [importSubscriptionWithConfigs], with its three
     * effects passed in so it is unit-tested without storage or network:
     * configs in hand that store are the whole import (no fetch), anything
     * else — no configs, or none of them stored — falls back to fetching
     * the sub, retried once. Success is only ever a stored config count.
     */
    internal fun importSubscriptionWithConfigs(
        url: String,
        label: String,
        configs: List<String>,
        ensureGroup: (String, String) -> Pair<SubscriptionCache, Boolean>?,
        storeDirect: (SubscriptionCache, List<String>) -> Int,
        fetch: (SubscriptionCache) -> Int,
    ): SubscriptionImportResult {
        val (cache, created) = ensureGroup(url, label)
            ?: return SubscriptionImportResult("", 0, created = false)
        val cleaned = configs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isNotEmpty()) {
            val stored = storeDirect(cache, cleaned)
            if (stored > 0) {
                return SubscriptionImportResult(cache.guid, stored, created)
            }
        }
        var count = fetch(cache)
        if (count <= 0) {
            count = fetch(cache)
        }
        return SubscriptionImportResult(cache.guid, count, created)
    }

    /**
     * Stores [configs] the panel handed over into [cache]'s group, the
     * same parsers a fetched sub goes through in [parseConfigViaSub]:
     * the URI lines through [parseBatchConfig] first, and when that
     * stores nothing, each config through the structured (Clash /
     * sing-box / OpenVPN) and custom paths. Replaces the group's
     * profiles, like a fetched update; a later config that stores
     * appends to the ones before it instead of replacing them. Returns
     * how many profiles are stored, 0 when none parsed.
     */
    private fun storeDirectConfigs(cache: SubscriptionCache, configs: List<String>): Int {
        var stored = parseBatchConfig(configs.joinToString("\n"), cache.guid, false)
        if (stored <= 0) {
            for (config in configs) {
                val structured = parseStructuredSubscription(config, cache.guid, stored > 0) ?: 0
                stored += if (structured > 0) {
                    structured
                } else {
                    parseCustomConfigServer(config, cache.guid, stored > 0)
                }
            }
        }
        if (stored <= 0) {
            return 0
        }
        // Stamp it like a fetched update, keeping the usage info the
        // group already had; a group removed meanwhile takes its
        // profiles with it, so nothing is claimed stored then.
        if (!MmkvManager.finishSubscriptionUpdate(
                cache.guid, System.currentTimeMillis(), cache.subscription.usageInfo,
            )
        ) {
            LogUtil.i(AppConfig.TAG, "Subscription removed during its panel import: ${cache.guid}")
            return 0
        }
        LogUtil.i(
            AppConfig.TAG,
            "Subscription imported from panel configs: ${cache.subscription.remarks}, $stored configs",
        )
        return stored
    }

    /**
     * Parses a batch of subscriptions.
     *
     * @param servers The servers string.
     * @return The number of subscriptions parsed.
     */
    private fun parseBatchSubscription(servers: String?): Int {
        try {
            if (servers == null) {
                return 0
            }

            var count = 0
            servers.lines()
                .distinct()
                .forEach { str ->
                    if (Utils.isValidSubUrl(str)) {
                        count += importUrlAsSubscription(str)
                    }
                }
            return count
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to parse batch subscription", e)
        }
        return 0
    }

    /**
     * Parses a batch of configurations.
     *
     * @param servers The servers string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return The number of configurations parsed.
     */
    private fun parseBatchConfig(servers: String?, subid: String, append: Boolean): Int {
        try {
            if (servers == null) {
                return 0
            }
            val subItem = MmkvManager.decodeSubscription(subid)

            // Parse all configs first (no I/O during parsing)
            val configs = mutableListOf<ProfileItem>()
            val v2raynLines = mutableListOf<String>()

            servers.lines()
                .distinct()
                .reversed()
                .forEach {
                    if (it.startsWith(AppConfig.V2RAYNFMTS, ignoreCase = true)) {
                        v2raynLines.add(it)
                    } else {
                        val config = parseConfig(it, subid, subItem)
                        if (config != null) {
                            configs.add(config)
                        }
                    }
                }

            val v2raynConfigs = V2rayNFmt.parse(v2raynLines, subid)
            val allConfigs = v2raynConfigs + configs
            // PattNG: WebSocket and HTTPUpgrade connect only with alpn http/1.1 or none, which shared links often lack
            allConfigs.forEach(TlsSettingsCheck::fixImportedAlpn)

            if (allConfigs.isNotEmpty()) {
                commitProfiles(
                    configs = allConfigs.map(::ParsedProfile),
                    subid = subid,
                    append = append,
                )
            }

            return allConfigs.size
        } catch (e: ProfileStorageException) {
            throw e
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to parse batch config", e)
        }
        return 0
    }

    /**
     * Commits parsed profiles before removing the profiles they replace.
     *
     * @param configs The parsed profiles to save.
     * @param subid The subscription ID.
     * @param append Whether to append to the existing server list.
     */
    private fun commitProfiles(
        configs: List<ParsedProfile>,
        subid: String,
        append: Boolean,
    ) {
        val keyToProfile = linkedMapOf<String, ProfileItem>()
        val rawConfigs = mutableMapOf<String, String>()

        configs.forEach { parsed ->
            val key = Utils.getUuid()
            keyToProfile[key] = parsed.profile
            parsed.rawConfig?.let { raw -> rawConfigs[key] = raw }
        }

        MmkvManager.saveServerProfiles(
            profiles = keyToProfile,
            rawConfigs = rawConfigs,
            subscriptionId = subid,
            append = append,
        )
    }

    /**
     * Parses a custom configuration server.
     *
     * @param server The server string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return The number of configurations parsed.
     */
    private fun parseCustomConfigServer(server: String?, subid: String, append: Boolean): Int {
        if (server == null) {
            return 0
        }
        MasterDnsFmt.parseAny(server)?.let { config ->
            config.subscriptionId = subid
            config.description = generateDescription(config)
            commitProfiles(listOf(ParsedProfile(config)), subid, append)
            return 1
        }
        // Clash/Mihomo YAML and sing-box JSON subscriptions become native profiles of their protocols.
        parseStructuredSubscription(server, subid, append)?.let { return it }
        if (server.contains("inbounds")
            && server.contains("outbounds")
            && server.contains("routing")
        ) {
            try {
                val serverList: Array<Any> =
                    JsonUtil.fromJson(server, Array<Any>::class.java) ?: arrayOf()

                if (serverList.isNotEmpty()) {
                    val configs = serverList.reversed().map { srv ->
                        val config = CustomFmt.parse(JsonUtil.toJson(srv))
                        config.subscriptionId = subid
                        config.description = generateDescription(config)
                        ParsedProfile(
                            profile = config,
                            rawConfig = JsonUtil.toJsonPretty(srv) ?: "",
                        )
                    }
                    commitProfiles(configs, subid, append)
                    return configs.size
                }
            } catch (e: ProfileStorageException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to parse custom config server JSON array", e)
            }

            try {
                // For compatibility
                val config = CustomFmt.parse(server)
                config.subscriptionId = subid
                config.description = generateDescription(config)
                commitProfiles(
                    configs = listOf(ParsedProfile(config, server)),
                    subid = subid,
                    append = append,
                )
                return 1
            } catch (e: ProfileStorageException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to parse custom config server as single config", e)
            }
            return 0
        } else if (!server.contains("outbounds") && server.contains("protocol")) {
            try {
                val (config, rawOutbound) = CustomOutboundFmt.parse(server)
                config.subscriptionId = subid
                config.description = generateDescription(config)
                commitProfiles(
                    configs = listOf(ParsedProfile(config, rawOutbound)),
                    subid = subid,
                    append = append,
                )
                return 1
            } catch (e: ProfileStorageException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to parse custom outbound", e)
            }
            return 0
        } else if (server.startsWith("[Interface]") && server.contains("[Peer]")) {
            try {
                val config = WireguardFmt.parseWireguardConfFile(server) ?: return 0
                config.subscriptionId = subid
                config.description = generateDescription(config)
                commitProfiles(
                    configs = listOf(ParsedProfile(config, server)),
                    subid = subid,
                    append = append,
                )
                return 1
            } catch (e: ProfileStorageException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to parse WireGuard config file", e)
            }
            return 0
        } else {
            return 0
        }
    }

    /**
     * Imports a Clash/Mihomo YAML or sing-box JSON document as native profiles. Returns the number
     * imported, or null when [server] is neither (so the caller falls through to its other parsers).
     */
    private fun parseStructuredSubscription(server: String, subid: String, append: Boolean): Int? {
        val profiles = when {
            ClashFmt.looksLikeClash(server) -> ClashFmt.parse(server)
            SingBoxFmt.looksLikeSingBox(server) -> SingBoxFmt.parse(server)
            OpenVpnFmt.looksLikeOpenVpn(server) ->
                listOfNotNull(OpenVpnFmt.parse(server))
            else -> return null
        }
        if (profiles.isEmpty()) return 0
        val parsed = profiles.map { config ->
            config.subscriptionId = subid
            config.description = generateDescription(config)
            TlsSettingsCheck.fixImportedAlpn(config)
            ParsedProfile(config)
        }
        commitProfiles(parsed, subid, append)
        return parsed.size
    }

    /**
     * Parses the configuration from a QR code or string.
     * Only parses and returns ProfileItem, does not save.
     *
     * @param str The configuration string.
     * @param subid The subscription ID.
     * @param subItem The subscription item.
     * @return The parsed ProfileItem or null if parsing fails or filtered out.
     */
    private fun parseConfig(
        str: String?,
        subid: String,
        subItem: SubscriptionItem?
    ): ProfileItem? {
        try {
            if (str == null || TextUtils.isEmpty(str)) {
                return null
            }

            val config = configFmtParsers.firstNotNullOfOrNull { (scheme, parser) ->
                if (str.startsWith(scheme)) parser(str) else null
            }

            if (config == null) {
                return null
            }

            // Apply filter
            if (subItem?.filter.isNotNullEmpty() && config.remarks.isNotNullEmpty()) {
                val matched = Regex(pattern = subItem?.filter.orEmpty())
                    .containsMatchIn(input = config.remarks)
                if (!matched) return null
            }

            applySubscriptionOverrides(config, subItem)

            config.subscriptionId = subid
            config.description = generateDescription(config)

            return config
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to parse config", e)
            return null
        }
    }

    /**
     * Replaces the address and/or port of a profile imported from a subscription with the
     * override values configured on that subscription. Blank values leave the profile unchanged.
     *
     * @param config The parsed profile.
     * @param subItem The subscription the profile belongs to, or null.
     */
    internal fun applySubscriptionOverrides(config: ProfileItem, subItem: SubscriptionItem?) {
        subItem ?: return
        subItem.overrideAddress?.trim()?.takeIf { it.isNotEmpty() }?.let { config.server = it }
        subItem.overridePort?.takeIf { it in 1..65535 }?.let { config.serverPort = it.toString() }
    }

    /**
     * Updates the configuration via all subscriptions.
     *
     * @return Detailed result of the subscription update operation.
     */
    fun updateConfigViaSubAll(): SubscriptionUpdateResult {
        return try {
            val subscriptions = MmkvManager.decodeSubscriptions()
            subscriptions.fold(SubscriptionUpdateResult()) { acc, subscription ->
                acc + updateConfigViaSub(subscription)
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to update config via all subscriptions", e)
            SubscriptionUpdateResult()
        }
    }

    /**
     * Updates the configuration via a subscription.
     *
     * @param it The subscription item.
     * @return Subscription update result.
     */
    fun updateConfigViaSub(it: SubscriptionCache): SubscriptionUpdateResult {
        try {
            // Check if disabled
            if (!it.subscription.enabled) {
                return SubscriptionUpdateResult(skipCount = 1)
            }

            // Validate subscription info
            if (TextUtils.isEmpty(it.guid)
                || TextUtils.isEmpty(it.subscription.remarks)
                || TextUtils.isEmpty(it.subscription.url)
            ) {
                return SubscriptionUpdateResult(skipCount = 1)
            }

            val url = HttpUtil.toIdnUrl(it.subscription.url)
            if (!Utils.isValidUrl(url)) {
                return SubscriptionUpdateResult(failureCount = 1)
            }
            if (!it.subscription.allowInsecureUrl) {
                if (!Utils.isValidSubUrl(url)) {
                    return SubscriptionUpdateResult(failureCount = 1)
                }
            }
            // Subscription URLs can contain bearer-like tokens; never write them to logcat.
            LogUtil.i(AppConfig.TAG, "Subscription update started")
            val userAgent = it.subscription.userAgent
            val requestHeaders = it.subscription.requestHeaders
            val proxyUsername = SettingsManager.getSocksUsername()
            val proxyPassword = SettingsManager.getSocksPassword()

            // Account info (traffic, expiry, support link) the panel sends in the response headers.
            var usageInfo: SubscriptionUsageInfo? = null
            val captureUsageInfo: (Headers) -> Unit = { headers ->
                usageInfo = SubscriptionInfoParser.parse(
                    userInfo = headers["Subscription-Userinfo"],
                    profileTitle = headers["Profile-Title"],
                    supportUrl = headers["Support-Url"],
                    webPageUrl = headers["Profile-Web-Page-Url"],
                )
            }

            // Two routes, each judged by what it actually yields: through the
            // local proxy first, then direct. A route that answers with a
            // body holding no parseable config (a half-dead engine's error
            // page, a captive portal, an empty pack) must not end the
            // update as "0 configs, 1 failure" while the other route would
            // have delivered the subscription — that was the empty
            // «import sub» group after «اتصال داخل Omni», healed only by
            // restarting the app (engine stopped, proxy port dead, the
            // direct route finally reached). Parsing only commits when it
            // found configs, so trying the next route loses nothing.
            var count = 0
            val routes = listOf(
                UrlContentRequest(
                    url = url,
                    userAgent = userAgent,
                    requestHeaders = requestHeaders,
                    timeout = 15000,
                    httpPort = SettingsManager.getHttpPort(),
                    proxyUsername = proxyUsername,
                    proxyPassword = proxyPassword
                ),
                UrlContentRequest(
                    url = url,
                    userAgent = userAgent,
                    requestHeaders = requestHeaders
                ),
            )
            for (route in routes) {
                usageInfo = null
                val configText = try {
                    HttpUtil.getUrlContentWithUserAgent(route, captureUsageInfo)
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Update subscription: a fetch route failed", e)
                    ""
                }
                if (configText.isBlank()) continue
                count = parseConfigViaSub(configText, it.guid, false)
                if (count > 0) break
                LogUtil.i(AppConfig.TAG, "Subscription route answered with no configs; trying the next route")
            }
            if (count <= 0) {
                return SubscriptionUpdateResult(failureCount = 1)
            }

            run {
                it.subscription.lastUpdated = System.currentTimeMillis()
                // Replaced on every successful update so the box disappears if the panel stops sending the headers.
                it.subscription.usageInfo = usageInfo
                // PattNG: the time and the usage info go onto the subscription as stored now, which keeps what an edit
                // wrote during the download; one removed meanwhile is not listed again, and the profiles just stored for
                // it go with it.
                if (!MmkvManager.finishSubscriptionUpdate(it.guid, it.subscription.lastUpdated, it.subscription.usageInfo)) {
                    LogUtil.i(AppConfig.TAG, "Subscription removed during its update: ${it.guid}")
                    return SubscriptionUpdateResult(skipCount = 1)
                }
                LogUtil.i(AppConfig.TAG, "Subscription updated: ${it.subscription.remarks}, $count configs")
                return SubscriptionUpdateResult(
                    configCount = count,
                    successCount = 1
                )
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to update config via subscription", e)
            return SubscriptionUpdateResult(failureCount = 1)
        }
    }

    /**
     * Removes invalid server configurations for a subscription.
     *
     * @param subId The subscription ID.
     */
    fun removeInvalidServer(subId: String) {
        // PattNG: among the profiles listed under the profile index lock, so that a profile an update stored, or a delete
        // of the subscription removed, meanwhile, is not undone, by their results under the lock of the test results, so
        // that a test passing one meanwhile keeps it; a refusal is logged there.
        MmkvManager.tryRemoveFailedServers(subId)
    }

    /**
     * Sorts servers by test results for a subscription.
     *
     * @param subId The subscription ID.
     */
    fun sortByTestResultsForSub(subId: String) {
        // PattNG: the list as stored under the profile index lock, so that a profile an update stored, or a delete of the
        // subscription removed, meanwhile, is not undone; a refusal is logged there.
        MmkvManager.trySortServerList(subId) { guid ->
            val delay = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
            if (delay <= 0L) Long.MAX_VALUE else delay
        }
    }

    /**
     * Parses the configuration via a subscription.
     *
     * @param server The server string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return The number of configurations parsed.
     */
    private fun parseConfigViaSub(server: String?, subid: String, append: Boolean): Int {
        val decoded = Utils.decode(server)
        var count = parseBatchConfig(decoded, subid, append)
        if (count <= 0) {
            count = parseStructuredSubscription(decoded, subid, append) ?: 0
        }
        if (count <= 0) {
            count = parseBatchConfig(server, subid, append)
        }
        if (count <= 0) {
            count = parseCustomConfigServer(server, subid, append)
        }
        return count
    }

    /**
     * Imports a URL as a subscription.
     *
     * @param url The URL.
     * @return The number of subscriptions imported.
     */
    private fun importUrlAsSubscription(url: String): Int {
        val subscriptions = MmkvManager.decodeSubscriptions()
        subscriptions.forEach {
            if (it.subscription.url == url) {
                return 0
            }
        }
        val uri = URI(Utils.fixIllegalUrl(url))
        val subItem = SubscriptionItem()
        subItem.remarks = uri.fragment ?: "import sub"
        subItem.url = url
        // PattNG: stored and listed in one hold of the profile index lock, checked; a refusal is logged there.
        return if (MmkvManager.tryEncodeSubscription("", subItem) != null) 1 else 0
    }

    /** Generates a description for the profile.
     *
     * @param profile The profile item.
     * @return The generated description.
     */
    fun generateDescription(profile: ProfileItem): String {
        // Hide xxx:xxx:***/xxx.xxx.xxx.***
        val server = profile.server
        val port = profile.serverPort
        if (server.isNullOrBlank() && port.isNullOrBlank()) return ""
        if (profile.configType == EConfigType.MASTERDNS || profile.configType == EConfigType.DNSTT ||
            profile.configType == EConfigType.GUTS
        ) {
            return server?.split('.')?.dropLast(1)?.joinToString(".", postfix = ".***").orEmpty()
        }

        val addrPart = server?.let {
            if (it.contains(":"))
                it.split(":").take(2).joinToString(":", postfix = ":***")
            else
                it.split('.').dropLast(1).joinToString(".", postfix = ".***")
        } ?: ""

        return "$addrPart : ${port ?: ""}"
    }
}
