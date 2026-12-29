package com.v2ray.ang.ui.mobile.server

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.AETHER_ECH_DNS
import com.v2ray.ang.AppConfig.AETHER_ECH_DOMAIN
import com.v2ray.ang.AppConfig.AETHER_MASQUE_SNI
import com.v2ray.ang.AppConfig.DEFAULT_PORT
import com.v2ray.ang.AppConfig.MASQUE_LOCAL_ADDRESS_V4
import com.v2ray.ang.AppConfig.MASQUE_LOCAL_ADDRESS_V6
import com.v2ray.ang.AppConfig.MASQUE_LOCAL_REMOTE_DNS
import com.v2ray.ang.AppConfig.REALITY
import com.v2ray.ang.AppConfig.WIREGUARD_LOCAL_ADDRESS_V4
import com.v2ray.ang.AppConfig.WIREGUARD_LOCAL_ADDRESS_V6
import com.v2ray.ang.AppConfig.WIREGUARD_LOCAL_MTU
import com.v2ray.ang.AppConfig.WIREGUARD_LOCAL_REMOTE_DNS
import com.v2ray.ang.AppConfig.XDRIVE_SERVICE_GOOGLE_DRIVE
import com.v2ray.ang.core.AetherCore
import com.v2ray.ang.core.AetherCoreManager
import com.v2ray.ang.core.CoreOutboundBuilder
import com.v2ray.ang.core.GutsCore
import com.v2ray.ang.core.TcpUserTimeoutRule
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherFingerprint
import com.v2ray.ang.enums.AetherIpVersion
import com.v2ray.ang.enums.AetherObfuscation
import com.v2ray.ang.enums.AetherOpener
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.AetherPsiphon
import com.v2ray.ang.enums.AetherPsiphonCdnSet
import com.v2ray.ang.enums.AetherPsiphonMode
import com.v2ray.ang.enums.AetherPsiphonTactics
import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.enums.AetherTor
import com.v2ray.ang.enums.AetherTorBridges
import com.v2ray.ang.enums.AetherTorRelays
import com.v2ray.ang.enums.AetherTransport
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.NetworkType
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.fmt.DnsttFmt
import com.v2ray.ang.fmt.GutsFmt
import com.v2ray.ang.fmt.MasterDnsFmt
import com.v2ray.ang.util.JsonUtil

class ServerUiState(
    configType: EConfigType,
    remarks: String = "",
    address: String = "",
    port: String = DEFAULT_PORT.toString(),
    password: String = "",
    method: String = "",
    flow: String = "",
    encryption: String = "",
    username: String = "",
    muxEnabled: Boolean = false,
    muxMaxInnerConns: Int? = AppConfig.DEFAULT_MUX_MAX_INNER_CONNS.toInt(),
    muxXudpMaxInnerConns: Int? = AppConfig.DEFAULT_MUX_XUDP_MAX_INNER_CONNS.toInt(),
    muxXudpProxyUDP443: String = "",
    muxMaxReuseTimes: Int? = null,
    muxXudpMaxReuseTimes: Int? = null,
    secretKey: String = "",
    publicKey: String = "",
    preSharedKey: String = "",
    reserved: String = "0,0,0",
    localAddress: String = if (configType == EConfigType.MASQUE) "$MASQUE_LOCAL_ADDRESS_V4,$MASQUE_LOCAL_ADDRESS_V6" else "$WIREGUARD_LOCAL_ADDRESS_V4,$WIREGUARD_LOCAL_ADDRESS_V6",
    mtu: String = WIREGUARD_LOCAL_MTU,
    obfs: String = "",
    remoteDNS: String = if (configType == EConfigType.MASQUE) MASQUE_LOCAL_REMOTE_DNS else WIREGUARD_LOCAL_REMOTE_DNS,
    obfsPassword: String = "",
    minPacketSize: String = "",
    maxPacketSize: String = "",
    portHopping: String = "",
    portHoppingInterval: String = "",
    bandwidthDown: String = "",
    bandwidthUp: String = "",
    network: String = NetworkType.TCP.type,
    headerType: String = "none",
    mode: String = "",
    xhttpMode: String = "",
    serviceName: String = "",
    authority: String = "",
    host: String = "",
    path: String = "",
    headers: String = "",
    xhttpExtra: String = "",
    xdriveService: String = "",
    xdriveSecrets: String = "",
    xdriveExtra: String = "",
    finalMask: String = "",
    seed: String = "",
    kcpMtu: String = "",
    kcpTti: String = "",
    browserDialerMode: String = "",
    dialMode: String = "",
    tcpUserTimeout: String = "",
    targetStrategy: String = "",
    streamSecurity: String = "",
    sni: String = "",
    allowInsecure: Boolean = false,
    fingerPrint: String = "",
    alpn: String = "",
    cipherSuites: String = "",
    curvePreferences: String = "",
    enableSessionResumption: Boolean = false,
    publicKeyReality: String = "",
    shortId: String = "",
    spiderX: String = "",
    mldsa65Verify: String = "",
    echConfigList: String = "",
    echOutbound: String = "",
    verifyPeerCertByName: String = "",
    pinnedCA256: String = "",
    isFetchingCert: Boolean = false,
    aetherProtocol: String = AetherProtocol.WIREGUARD.type,
    aetherTransport: String = AetherTransport.HTTP3.type,
    aetherMasqueSni: String = AETHER_MASQUE_SNI,
    aetherScanMode: String = AetherScanMode.BALANCED.type,
    aetherObfuscation: String = AetherObfuscation.AUTO.type,
    aetherFingerprint: String = AetherFingerprint.CHROME.type,
    aetherIpVersion: String = AetherIpVersion.V4.type,
    aetherWiwOuter: String = "",
    aetherWiwInner: String = "",
    aetherFragment: Boolean = false,
    aetherFragmentSize: String = "",
    aetherFragmentDelay: String = "",
    aetherEch: Boolean = false,
    aetherEchDns: String = AETHER_ECH_DNS,
    aetherEchDomain: String = AETHER_ECH_DOMAIN,
    aetherDns: String = "",
    aetherExitLoc: String = "",
    aetherHandshakeVia: String = "",
    aetherNat64: String = "",
    aetherOpener: String = "",
    aetherInsecure: Boolean = false,
    aetherExitNode: String = "",
    aetherPsiphon: String = AetherPsiphon.OFF.type,
    aetherPsiphonMode: String = AetherPsiphonMode.AUTO.type,
    aetherPsiphonTactics: String = AetherPsiphonTactics.AUTO.type,
    aetherPsiphonCdnIps: String = "",
    aetherPsiphonCdnSni: String = "",
    aetherPsiphonCdnSets: String = "",
    aetherPsiphonRegion: String = "",
    aetherPsiphonBundledList: Boolean = true,
    aetherTor: String = AetherTor.OFF.type,
    aetherTorBridges: String = AetherTorBridges.AUTO.type,
    aetherTorBridgeLines: String = "",
    aetherTorRelays: String = AetherTorRelays.AUTO.type,
    aetherCommand: String = "",
    masterDnsConfig: String = "",
    masterDnsResolvers: String = "8.8.8.8",
    masterDnsEngine: String = MasterDnsFmt.ENGINE_MASTERDNS,
    gutsDoors: String = "",
    gutsKey: String = "",
    gutsFetchMode: Boolean = false,
    gutsGoogleIp: String = "",
    gutsSni: String = GutsCore.DEFAULT_SNI,
    tuicParameters: String = "",
    shadowquicParameters: String = "",
    wireguardParameters: String = "",
    trusttunnelParameters: String = "",
    coreEngine: String = "",
    engineParameters: String = "",
    openvpnConfig: String = "",
    dnsttTransport: String = "doh",
    dnsttResolver: String = "https://cloudflare-dns.com/dns-query",
    dnsttResolverAuthorities: String = "",
    dnsttDomain: String = "",
    dnsttPublicKey: String = "",
    dnsttUtls: String = DnsttFmt.DEFAULT_UTLS,
    dnsttEngine: String = DnsttFmt.ENGINE_OFFICIAL,
    soarSettings: String = "",
    dnsttAuthoritative: Boolean = false,
    dnsttNoiz: Boolean = false,
    dnsttStealth: Boolean = false,
    dnsttMaxPayload: String = "0",
    vaydnsDnsttCompat: Boolean = false,
    vaydnsRecordType: String = "txt",
    vaydnsMaxQnameLen: String = "101",
    vaydnsRps: String = "0",
    vaydnsIdleTimeout: String = "0",
    vaydnsKeepAlive: String = "0",
    vaydnsUdpTimeout: String = "0",
    vaydnsMaxNumLabels: String = "0",
    vaydnsClientIdSize: String = "0",
    slipstreamKeepAlive: String = "5000",
    slipstreamCongestionControl: String = "bbr",
    slipstreamGsoEnabled: Boolean = false,
    dnsttResolverMode: String = "fanout",
    dnsttRrSpreadCount: String = "3",
    dnsttSocksUsername: String = "",
    dnsttSocksPassword: String = "",
    dnsttSshEnabled: Boolean = false,
    dnsttSshForwardDns: Boolean = false,
    dnsttSshUsername: String = "",
    dnsttSshPassword: String = "",
    dnsttSshHost: String = "127.0.0.1",
    dnsttSshPort: String = "22",
    dnsttSshAuthType: String = "password",
    dnsttSshPrivateKey: String = "",
    dnsttSshKeyPassphrase: String = "",
) {
    var configType by mutableStateOf(configType)
    var remarks by mutableStateOf(remarks)
    var address by mutableStateOf(address)
    var port by mutableStateOf(port)
    var password by mutableStateOf(password)
    var method by mutableStateOf(method)
    var flow by mutableStateOf(flow)
    var encryption by mutableStateOf(encryption)
    var username by mutableStateOf(username)
    var muxEnabled by mutableStateOf(muxEnabled)
    var muxMaxInnerConns by mutableStateOf(muxMaxInnerConns)
    var muxXudpMaxInnerConns by mutableStateOf(muxXudpMaxInnerConns)
    var muxXudpProxyUDP443 by mutableStateOf(muxXudpProxyUDP443)
    var muxMaxReuseTimes by mutableStateOf(muxMaxReuseTimes)
    var muxXudpMaxReuseTimes by mutableStateOf(muxXudpMaxReuseTimes)
    var secretKey by mutableStateOf(secretKey)
    var publicKey by mutableStateOf(publicKey)
    var preSharedKey by mutableStateOf(preSharedKey)
    var reserved by mutableStateOf(reserved)
    var localAddress by mutableStateOf(localAddress)
    var mtu by mutableStateOf(mtu)
    var remoteDNS by mutableStateOf(remoteDNS)
    var obfs by mutableStateOf(obfs)
    var obfsPassword by mutableStateOf(obfsPassword)
    var minPacketSize by mutableStateOf(minPacketSize)
    var maxPacketSize by mutableStateOf(maxPacketSize)
    var portHopping by mutableStateOf(portHopping)
    var portHoppingInterval by mutableStateOf(portHoppingInterval)
    var bandwidthDown by mutableStateOf(bandwidthDown)
    var bandwidthUp by mutableStateOf(bandwidthUp)
    var network by mutableStateOf(network)
    var headerType by mutableStateOf(headerType)
    var mode by mutableStateOf(mode)
    var xhttpMode by mutableStateOf(xhttpMode)
    var serviceName by mutableStateOf(serviceName)
    var authority by mutableStateOf(authority)
    var host by mutableStateOf(host)
    var path by mutableStateOf(path)
    var headers by mutableStateOf(headers)
    var xhttpExtra by mutableStateOf(xhttpExtra)
    var xdriveService by mutableStateOf(xdriveService)
    var xdriveSecrets by mutableStateOf(xdriveSecrets)
    var xdriveExtra by mutableStateOf(xdriveExtra)
    var finalMask by mutableStateOf(finalMask)
    var seed by mutableStateOf(seed)
    var kcpMtu by mutableStateOf(kcpMtu)
    var kcpTti by mutableStateOf(kcpTti)
    var browserDialerMode by mutableStateOf(browserDialerMode)
    var dialMode by mutableStateOf(dialMode)
    /**
     * PattNG: the tcpUserTimeout as typed, in milliseconds; blank for none. It counts only where the outbound connects
     * over TCP, see [tcpUserTimeoutApplies], and an Aether profile's where its core does, see [aetherConnectsOverTcp].
     */
    var tcpUserTimeout by mutableStateOf(tcpUserTimeout)
    /** The targetStrategy chosen; blank while the profile follows its default, see [shownTargetStrategy]. */
    var targetStrategy by mutableStateOf(targetStrategy)
    var streamSecurity by mutableStateOf(streamSecurity)
    var sni by mutableStateOf(sni)
    var allowInsecure by mutableStateOf(allowInsecure)
    var fingerPrint by mutableStateOf(fingerPrint)
    var alpn by mutableStateOf(alpn)
    var cipherSuites by mutableStateOf(cipherSuites)
    var curvePreferences by mutableStateOf(curvePreferences)
    var enableSessionResumption by mutableStateOf(enableSessionResumption)
    var publicKeyReality by mutableStateOf(publicKeyReality)
    var shortId by mutableStateOf(shortId)
    var spiderX by mutableStateOf(spiderX)
    var mldsa65Verify by mutableStateOf(mldsa65Verify)
    var echConfigList by mutableStateOf(echConfigList)
    var echOutbound by mutableStateOf(echOutbound)
    var verifyPeerCertByName by mutableStateOf(verifyPeerCertByName)
    var pinnedCA256 by mutableStateOf(pinnedCA256)
    var isFetchingCert by mutableStateOf(isFetchingCert)
    var aetherProtocol by mutableStateOf(aetherProtocol)
    var aetherTransport by mutableStateOf(aetherTransport)
    var aetherMasqueSni by mutableStateOf(aetherMasqueSni)
    var aetherScanMode by mutableStateOf(aetherScanMode)
    var aetherObfuscation by mutableStateOf(aetherObfuscation)
    var aetherFingerprint by mutableStateOf(aetherFingerprint)
    var aetherIpVersion by mutableStateOf(aetherIpVersion)
    var aetherWiwOuter by mutableStateOf(aetherWiwOuter)
    var aetherWiwInner by mutableStateOf(aetherWiwInner)
    var aetherFragment by mutableStateOf(aetherFragment)
    var aetherFragmentSize by mutableStateOf(aetherFragmentSize)
    var aetherFragmentDelay by mutableStateOf(aetherFragmentDelay)
    var aetherEch by mutableStateOf(aetherEch)
    var aetherEchDns by mutableStateOf(aetherEchDns)
    var aetherEchDomain by mutableStateOf(aetherEchDomain)
    var aetherDns by mutableStateOf(aetherDns)
    var aetherExitLoc by mutableStateOf(aetherExitLoc)
    var aetherHandshakeVia by mutableStateOf(aetherHandshakeVia)
    var aetherNat64 by mutableStateOf(aetherNat64)
    var aetherOpener by mutableStateOf(aetherOpener)
    var aetherInsecure by mutableStateOf(aetherInsecure)

    /** The name of the profile the core dials out through, see ProfileItem.aetherExitNode; blank for freedom. */
    var aetherExitNode by mutableStateOf(aetherExitNode)
    var aetherPsiphon by mutableStateOf(aetherPsiphon)
    var aetherPsiphonMode by mutableStateOf(aetherPsiphonMode)
    var aetherPsiphonTactics by mutableStateOf(aetherPsiphonTactics)
    var aetherPsiphonCdnIps by mutableStateOf(aetherPsiphonCdnIps)
    var aetherPsiphonCdnSni by mutableStateOf(aetherPsiphonCdnSni)
    var aetherPsiphonCdnSets by mutableStateOf(aetherPsiphonCdnSets)

    /** The CDN edge lists the Psiphon fronting scan tries, as chosen; none chosen means all of them. */
    val aetherPsiphonCdnSetChoice: Set<AetherPsiphonCdnSet>
        get() = AetherPsiphonCdnSet.parse(aetherPsiphonCdnSets).toSet()

    /** Chooses or drops one CDN edge list; the choice is kept in the order the core tries them. */
    fun setPsiphonCdnSet(set: AetherPsiphonCdnSet, chosen: Boolean) {
        val choice = aetherPsiphonCdnSetChoice.let { if (chosen) it + set else it - set }
        aetherPsiphonCdnSets = AetherPsiphonCdnSet.join(choice).orEmpty()
    }
    var aetherPsiphonRegion by mutableStateOf(aetherPsiphonRegion)
    var aetherPsiphonBundledList by mutableStateOf(aetherPsiphonBundledList)
    var aetherTor by mutableStateOf(aetherTor)
    var aetherTorBridges by mutableStateOf(aetherTorBridges)
    var aetherTorBridgeLines by mutableStateOf(aetherTorBridgeLines)
    var aetherTorRelays by mutableStateOf(aetherTorRelays)
    var aetherCommand by mutableStateOf(aetherCommand)
    var masterDnsConfig by mutableStateOf(masterDnsConfig)
    var masterDnsResolvers by mutableStateOf(masterDnsResolvers)
    var masterDnsEngine by mutableStateOf(masterDnsEngine)
    var gutsDoors by mutableStateOf(gutsDoors)
    var gutsKey by mutableStateOf(gutsKey)
    var gutsFetchMode by mutableStateOf(gutsFetchMode)
    var gutsGoogleIp by mutableStateOf(gutsGoogleIp)
    var gutsSni by mutableStateOf(gutsSni)
    var tuicParameters by mutableStateOf(tuicParameters)
    var shadowquicParameters by mutableStateOf(shadowquicParameters)
    var wireguardParameters by mutableStateOf(wireguardParameters)
    var trusttunnelParameters by mutableStateOf(trusttunnelParameters)
    var coreEngine by mutableStateOf(coreEngine)
    var engineParameters by mutableStateOf(engineParameters)
    var openvpnConfig by mutableStateOf(openvpnConfig)
    var dnsttTransport by mutableStateOf(dnsttTransport)
    var dnsttResolver by mutableStateOf(dnsttResolver)
    var dnsttResolverAuthorities by mutableStateOf(dnsttResolverAuthorities)
    var dnsttDomain by mutableStateOf(dnsttDomain)
    var dnsttPublicKey by mutableStateOf(dnsttPublicKey)
    var dnsttUtls by mutableStateOf(dnsttUtls)
    var dnsttEngine by mutableStateOf(dnsttEngine)
    var soarSettings by mutableStateOf(soarSettings)
    var dnsttAuthoritative by mutableStateOf(dnsttAuthoritative)
    var dnsttNoiz by mutableStateOf(dnsttNoiz)
    var dnsttStealth by mutableStateOf(dnsttStealth)
    var dnsttMaxPayload by mutableStateOf(dnsttMaxPayload)
    var vaydnsDnsttCompat by mutableStateOf(vaydnsDnsttCompat)
    var vaydnsRecordType by mutableStateOf(vaydnsRecordType)
    var vaydnsMaxQnameLen by mutableStateOf(vaydnsMaxQnameLen)
    var vaydnsRps by mutableStateOf(vaydnsRps)
    var vaydnsIdleTimeout by mutableStateOf(vaydnsIdleTimeout)
    var vaydnsKeepAlive by mutableStateOf(vaydnsKeepAlive)
    var vaydnsUdpTimeout by mutableStateOf(vaydnsUdpTimeout)
    var vaydnsMaxNumLabels by mutableStateOf(vaydnsMaxNumLabels)
    var vaydnsClientIdSize by mutableStateOf(vaydnsClientIdSize)
    var slipstreamKeepAlive by mutableStateOf(slipstreamKeepAlive)
    var slipstreamCongestionControl by mutableStateOf(slipstreamCongestionControl)
    var slipstreamGsoEnabled by mutableStateOf(slipstreamGsoEnabled)
    var dnsttResolverMode by mutableStateOf(dnsttResolverMode)
    var dnsttRrSpreadCount by mutableStateOf(dnsttRrSpreadCount)
    var dnsttSocksUsername by mutableStateOf(dnsttSocksUsername)
    var dnsttSocksPassword by mutableStateOf(dnsttSocksPassword)
    var dnsttSshEnabled by mutableStateOf(dnsttSshEnabled)
    var dnsttSshForwardDns by mutableStateOf(dnsttSshForwardDns)
    var dnsttSshUsername by mutableStateOf(dnsttSshUsername)
    var dnsttSshPassword by mutableStateOf(dnsttSshPassword)
    var dnsttSshHost by mutableStateOf(dnsttSshHost)
    var dnsttSshPort by mutableStateOf(dnsttSshPort)
    var dnsttSshAuthType by mutableStateOf(dnsttSshAuthType)
    var dnsttSshPrivateKey by mutableStateOf(dnsttSshPrivateKey)
    var dnsttSshKeyPassphrase by mutableStateOf(dnsttSshKeyPassphrase)

    /**
     * Whether an Aether setting the editor keeps folded away holds a value of its own, so that the
     * folded section opens by itself and nothing set stays out of sight.
     */
    val hasOtherAetherSettings: Boolean
        get() = aetherDns.isNotBlank() ||
            aetherExitLoc.isNotBlank() ||
            TcpUserTimeoutRule.parse(tcpUserTimeout) != null ||
            (targetStrategy.isNotBlank() && targetStrategy != defaultTargetStrategy)

    /**
     * PattNG: whether the outbound of the profile, as the screen sets it up now, connects over TCP, see
     * [TcpUserTimeoutRule.applies]: only then does its tcpUserTimeout count, and the screen shows it.
     */
    val tcpUserTimeoutApplies: Boolean
        get() = TcpUserTimeoutRule.applies(configType, network, streamSecurity, alpn)

    /**
     * PattNG: whether the core of the Aether profile, as the screen sets it up now, connects out over TCP, in its
     * settings or in the command it carries in their place, see [AetherCore.connectsOverTcp]: only then does the
     * tcpUserTimeout of its exit-node count, and the screen shows it.
     */
    val aetherConnectsOverTcp: Boolean
        get() = AetherCore.connectsOverTcp(
            ProfileItem.create(configType).also {
                it.aetherProtocol = aetherProtocol
                it.aetherTransport = aetherTransport
                it.aetherTor = aetherTor
                it.aetherPsiphon = aetherPsiphon
                it.aetherCommand = aetherCommand.nullIfBlank()
            }
        )

    /**
     * Whether the Aether core, as the screen sets it up now, takes a region to make its HTTP/3 handshake from, see
     * [AetherCoreManager.takesHandshakeVia]: only then does the screen show it.
     */
    val aetherTakesHandshakeVia: Boolean
        get() = AetherCoreManager.takesHandshakeVia(
            AetherProtocol.fromString(aetherProtocol),
            AetherTransport.fromString(aetherTransport),
            AetherTor.fromString(aetherTor),
            AetherPsiphon.fromString(aetherPsiphon),
        )

    /**
     * Whether the Aether core, as the screen sets it up now, runs Psiphon: in the tunnel, around it or alone, or to make
     * its HTTP/3 handshake. Only then do the Psiphon settings count, and the screen shows them.
     */
    val aetherUsesPsiphon: Boolean
        get() = AetherPsiphon.fromString(aetherPsiphon) != AetherPsiphon.OFF ||
            aetherTakesHandshakeVia && AetherCoreManager.handshakeRegionOf(aetherHandshakeVia) != null

    /**
     * PattNG: the targetStrategy of the profile as the screen sets it up now, while it stores none: an Aether
     * profile's follows where Tor and Psiphon stand, in its settings or in the command it carries in their place, see
     * [CoreOutboundBuilder.defaultTargetStrategy].
     */
    val defaultTargetStrategy: String
        get() = CoreOutboundBuilder.defaultTargetStrategy(
            ProfileItem.create(configType).also {
                it.aetherTor = aetherTor
                it.aetherPsiphon = aetherPsiphon
                it.aetherCommand = aetherCommand.nullIfBlank()
            }
        )

    /** The targetStrategy the screen shows: the one chosen, or the profile's default while none is. */
    val shownTargetStrategy: String
        get() = targetStrategy.ifBlank { defaultTargetStrategy }

    /**
     * PattNG: the Hysteria2 obfs the screen shows, by the rule the outbound and the link go by
     * (ProfileItem.isGeckoObfs): packet sizes make it gecko, whatever obfs names.
     */
    val shownHysteria2Obfs: String
        get() = when {
            obfs.equals("none", ignoreCase = true) -> "none"
            obfs.equals("gecko", ignoreCase = true) || minPacketSize.isNotBlank() || maxPacketSize.isNotBlank() -> "gecko"
            obfs.equals("salamander", ignoreCase = true) || obfsPassword.isNotBlank() -> "salamander"
            else -> "none"
        }

    /**
     * PattNG: picks the Hysteria2 obfs. Any pick but gecko drops gecko's packet sizes, which would keep the profile
     * gecko (see [shownHysteria2Obfs]); none drops the password too.
     */
    fun chooseHysteria2Obfs(type: String) {
        obfs = if (type == "none") "" else type
        if (type != "gecko") {
            minPacketSize = ""
            maxPacketSize = ""
        }
        if (type == "none") obfsPassword = ""
    }

    var isRemarksError by mutableStateOf(false)
    var isAddressError by mutableStateOf(false)
    var isPortError by mutableStateOf(false)
    var isPasswordError by mutableStateOf(false)
    var isMasterDnsConfigError by mutableStateOf(false)
    var isMasterDnsResolversError by mutableStateOf(false)
    var isGutsDoorsError by mutableStateOf(false)
    var isGutsKeyError by mutableStateOf(false)
    var isGutsGoogleIpError by mutableStateOf(false)
    var isGutsSniError by mutableStateOf(false)
    var isDnsttResolverError by mutableStateOf(false)
    var isDnsttDomainError by mutableStateOf(false)
    var isDnsttPublicKeyError by mutableStateOf(false)
    var isDnsttUtlsError by mutableStateOf(false)
    var isDnsttSshError by mutableStateOf(false)

    /**
     * The profile the editor holds, built on [initialConfig]. An Aether profile's command line counts
     * as one of its own only when it says something else than its settings would on [aetherListenPort],
     * the Aether listen port of the settings when null. PattNG: [keepCommand] keeps it as typed, trimmed and
     * unweighed, as the screen's saved state does, which has no port of its own to weigh it on.
     */
    fun toProfileItem(initialConfig: ProfileItem, aetherListenPort: Int? = null, keepCommand: Boolean = false): ProfileItem {
        val isVmess = configType == EConfigType.VMESS
        val isVless = configType == EConfigType.VLESS
        val isShadowsocks = configType == EConfigType.SHADOWSOCKS
        val isSocksOrHttp = configType == EConfigType.SOCKS || configType == EConfigType.HTTP
        val isWireguard = configType == EConfigType.WIREGUARD
        val isTuic = configType == EConfigType.TUIC || configType == EConfigType.NAIVE ||
            configType == EConfigType.TRUSTTUNNEL
        val isShadowQuic = configType == EConfigType.SHADOWQUIC
        val isMasque = configType == EConfigType.MASQUE
        val isHysteria2 = configType == EConfigType.HYSTERIA2
        val isAether = configType == EConfigType.AETHER
        val isMasterDns = configType == EConfigType.MASTERDNS
        val isGuts = configType == EConfigType.GUTS
        val isDnstt = configType == EConfigType.DNSTT
        val isVaydns = isDnstt && dnsttEngine == DnsttFmt.ENGINE_VAYDNS
        val isSlipstream = isDnstt && dnsttEngine == DnsttFmt.ENGINE_SLIPSTREAM
        val isPsiphon = isAether && aetherPsiphon != AetherPsiphon.OFF.type
        // The Psiphon that makes the HTTP/3 handshake takes Psiphon's settings as well, but the exit country.
        val usesPsiphon = isAether && aetherUsesPsiphon
        val isTor = isAether && aetherTor != AetherTor.OFF.type
        val isXdrive = network == NetworkType.XDRIVE.type

        val profile = initialConfig.copy(
            configType = configType,
            remarks = remarks,
            // A GUTS profile has no address of its own: the door's host is what its list entry shows.
            server = if (isGuts) GutsFmt.hostOf(GutsFmt.firstDoor(gutsDoors)).orEmpty() else address,
            serverPort = if (isGuts) DEFAULT_PORT.toString() else port,
            password = password,
            method = when {
                isVmess || isShadowsocks -> method
                isVless -> encryption
                else -> null
            },
            flow = if (isVless) flow else null,
            username = if (isSocksOrHttp || isTuic || isShadowQuic) username else null,
            muxEnabled = muxEnabled,
            muxMaxInnerConns = muxMaxInnerConns,
            muxXudpMaxInnerConns = muxXudpMaxInnerConns,
            muxXudpProxyUDP443 = muxXudpProxyUDP443,
            muxMaxReuseTimes = muxMaxReuseTimes,
            muxXudpMaxReuseTimes = muxXudpMaxReuseTimes,
            secretKey = if (isWireguard || isMasque) secretKey else null,
            publicKey = when {
                isWireguard || isMasque -> publicKey
                streamSecurity == REALITY -> publicKeyReality
                else -> null
            },
            preSharedKey = if (isWireguard) preSharedKey else null,
            reserved = if (isWireguard) reserved else null,
            localAddress = if (isWireguard || isMasque) localAddress else null,
            mtu = if (isWireguard) mtu.toIntOrNull() else null,
            remoteDNS = if (isWireguard || isMasque) remoteDNS else null,
            tuicParameters = if (configType == EConfigType.TUIC) tuicParameters.trim().nullIfBlank() else null,
            wireguardParameters = if (configType == EConfigType.WIREGUARD) wireguardParameters.trim().nullIfBlank() else null,
            trusttunnelParameters = if (configType == EConfigType.TRUSTTUNNEL) trusttunnelParameters.trim().nullIfBlank() else null,
            coreEngine = coreEngine.trim().lowercase().nullIfBlank(),
            engineParameters = if (configType in ENGINE_PARAMETER_TYPES) engineParameters.trim().nullIfBlank() else null,
            openvpnConfig = if (configType == EConfigType.OPENVPN) openvpnConfig.trim().nullIfBlank() else null,
            shadowquicParameters = if (isShadowQuic) shadowquicParameters.trim().nullIfBlank() else null,
            obfs = if (isHysteria2) obfs.nullIfBlank() else null,
            obfsPassword = if (isHysteria2) obfsPassword else null,
            minPacketSize = if (isHysteria2) minPacketSize.nullIfBlank() else null,
            maxPacketSize = if (isHysteria2) maxPacketSize.nullIfBlank() else null,
            portHopping = if (isHysteria2) portHopping else null,
            portHoppingInterval = if (isHysteria2) portHoppingInterval else null,
            bandwidthDown = if (isHysteria2) bandwidthDown else null,
            bandwidthUp = if (isHysteria2) bandwidthUp else null,
            network = network,
            headerType = headerType,
            mode = mode.nullIfBlank(),
            xhttpMode = xhttpMode.nullIfBlank(),
            serviceName = serviceName.nullIfBlank(),
            authority = authority.nullIfBlank(),
            host = host,
            path = path,
            headers = if (isMasque) headers.nullIfBlank() else null,
            xhttpExtra = if (network == NetworkType.XHTTP.type) xhttpExtra.nullIfBlank() else null,
            xdriveService = if (isXdrive) xdriveService.ifBlank { XDRIVE_SERVICE_GOOGLE_DRIVE } else null,
            xdriveSecrets = if (isXdrive) xdriveSecrets.nullIfBlank() else null,
            xdriveExtra = if (isXdrive) xdriveExtra.nullIfBlank() else null,
            finalMask = finalMask.nullIfBlank(),
            seed = seed.nullIfBlank(),
            kcpMtu = kcpMtu.toIntOrNull(),
            kcpTti = kcpTti.toIntOrNull(),
            browserDialerMode = if (network in listOf(NetworkType.WS.type, NetworkType.XHTTP.type)) {
                browserDialerMode.nullIfBlank()
            } else {
                null
            },
            dialMode = dialMode.nullIfBlank(),
            // Kept where it does not count, as the dialMode is; the outbound and the link leave it out there.
            tcpUserTimeout = TcpUserTimeoutRule.parse(tcpUserTimeout),
            // Set below, against the default of the profile as built here.
            targetStrategy = null,
            security = streamSecurity,
            sni = sni,
            insecure = allowInsecure,
            fingerPrint = fingerPrint,
            alpn = alpn,
            cipherSuites = cipherSuites,
            curvePreferences = curvePreferences,
            enableSessionResumption = enableSessionResumption,
            shortId = shortId,
            spiderX = spiderX,
            mldsa65Verify = mldsa65Verify,
            echConfigList = echConfigList,
            echOutbound = echOutbound.nullIfBlank(),
            verifyPeerCertByName = verifyPeerCertByName,
            pinnedCA256 = pinnedCA256,
            aetherProtocol = if (isAether) aetherProtocol else null,
            aetherTransport = if (isAether) aetherTransport else null,
            // Kept whatever the protocol, as the transport is.
            aetherMasqueSni = if (isAether) aetherMasqueSni.nullIfBlank() else null,
            aetherScanMode = if (isAether) aetherScanMode else null,
            aetherObfuscation = if (isAether) aetherObfuscation else null,
            aetherFingerprint = if (isAether) aetherFingerprint else null,
            aetherIpVersion = if (isAether) aetherIpVersion else null,
            aetherWiwOuter = if (isAether) aetherWiwOuter.nullIfBlank() else null,
            aetherWiwInner = if (isAether) aetherWiwInner.nullIfBlank() else null,
            aetherFragment = if (isAether) aetherFragment else null,
            aetherFragmentSize = if (isAether) aetherFragmentSize.nullIfBlank() else null,
            aetherFragmentDelay = if (isAether) aetherFragmentDelay.nullIfBlank() else null,
            aetherEch = if (isAether) aetherEch else null,
            // Kept while ECH is off as well, as the WARP keys page keeps its own.
            aetherEchDns = if (isAether) aetherEchDns.nullIfBlank() else null,
            aetherEchDomain = if (isAether) aetherEchDomain.nullIfBlank() else null,
            aetherDns = if (isAether) aetherDns.nullIfBlank() else null,
            aetherExitLoc = if (isAether) aetherExitLoc.nullIfBlank() else null,
            aetherHandshakeVia = if (isAether) aetherHandshakeVia.nullIfBlank() else null,
            aetherNat64 = if (isAether) aetherNat64.nullIfBlank() else null,
            aetherOpener = if (isAether) AetherOpener.fromString(aetherOpener).type.takeUnless { it == AetherOpener.AUTO.type } else null,
            aetherInsecure = if (isAether && aetherInsecure) true else null,
            aetherExitNode = if (isAether) aetherExitNode.nullIfBlank() else null,
            aetherPsiphon = if (isPsiphon) aetherPsiphon else null,
            aetherPsiphonMode = if (usesPsiphon) aetherPsiphonMode else null,
            aetherPsiphonTactics = if (usesPsiphon) aetherPsiphonTactics.takeUnless { it == AetherPsiphonTactics.AUTO.type } else null,
            aetherPsiphonCdnIps = if (usesPsiphon) aetherPsiphonCdnIps.nullIfBlank() else null,
            aetherPsiphonCdnSni = if (usesPsiphon) aetherPsiphonCdnSni.nullIfBlank() else null,
            aetherPsiphonCdnSets = if (usesPsiphon) aetherPsiphonCdnSets.nullIfBlank() else null,
            aetherPsiphonRegion = if (isPsiphon) aetherPsiphonRegion.nullIfBlank() else null,
            aetherPsiphonBundledList = if (usesPsiphon && !aetherPsiphonBundledList) false else null,
            aetherTor = if (isTor) aetherTor else null,
            aetherTorBridges = if (isTor) aetherTorBridges else null,
            aetherTorBridgeLines = if (isTor) aetherTorBridgeLines.nullIfBlank() else null,
            aetherTorRelays = if (isTor) aetherTorRelays else null,
            aetherCommand = null,
            masterDnsConfig = if (isMasterDns) masterDnsConfig.trim() else null,
            masterDnsResolvers = if (isMasterDns) masterDnsResolvers.trim() else null,
            masterDnsEngine = if (isMasterDns) masterDnsEngine else null,
            gutsDoors = if (isGuts) GutsCore.doorsIn(gutsDoors).joinToString("\n") else null,
            gutsKey = if (isGuts) gutsKey.trim().nullIfBlank() else null,
            gutsMode = if (isGuts && gutsFetchMode) GutsCore.Mode.FETCH.wire else null,
            gutsGoogleIp = if (isGuts) gutsGoogleIp.trim().nullIfBlank() else null,
            gutsSni = if (isGuts) gutsSni.trim().nullIfBlank() else null,
            dnsttTransport = if (isDnstt) dnsttTransport else null,
            dnsttResolver = if (isDnstt) dnsttResolver.trim() else null,
            dnsttResolverAuthorities = if (isDnstt) dnsttResolverAuthorities.nullIfBlank() else null,
            dnsttDomain = if (isDnstt) dnsttDomain.trim().lowercase() else null,
            dnsttPublicKey = if (isDnstt) dnsttPublicKey.trim() else null,
            dnsttUtls = if (isDnstt) dnsttUtls.trim() else null,
            dnsttEngine = if (isDnstt) dnsttEngine else null,
            soarSettings = if (isDnstt && dnsttEngine == DnsttFmt.ENGINE_SOAR) soarSettings.nullIfBlank() else null,
            dnsttAuthoritative = if (isDnstt) dnsttAuthoritative else null,
            dnsttNoiz = if (isDnstt) dnsttNoiz else null,
            dnsttStealth = if (isDnstt) dnsttStealth else null,
            dnsttMaxPayload = if (isDnstt) dnsttMaxPayload.toIntOrNull() ?: -1 else null,
            vaydnsDnsttCompat = if (isVaydns) vaydnsDnsttCompat else null,
            vaydnsRecordType = if (isVaydns) vaydnsRecordType else null,
            vaydnsMaxQnameLen = if (isVaydns) vaydnsMaxQnameLen.toIntOrNull() ?: -1 else null,
            vaydnsRps = if (isVaydns) vaydnsRps.toDoubleOrNull() ?: -1.0 else null,
            vaydnsIdleTimeout = if (isVaydns) vaydnsIdleTimeout.toIntOrNull() ?: -1 else null,
            vaydnsKeepAlive = if (isVaydns) vaydnsKeepAlive.toIntOrNull() ?: -1 else null,
            vaydnsUdpTimeout = if (isVaydns) vaydnsUdpTimeout.toIntOrNull() ?: -1 else null,
            vaydnsMaxNumLabels = if (isVaydns) vaydnsMaxNumLabels.toIntOrNull() ?: -1 else null,
            vaydnsClientIdSize = if (isVaydns) vaydnsClientIdSize.toIntOrNull() ?: -1 else null,
            slipstreamKeepAlive = if (isSlipstream) slipstreamKeepAlive.toIntOrNull() ?: -1 else null,
            slipstreamCongestionControl = if (isSlipstream) slipstreamCongestionControl else null,
            slipstreamGsoEnabled = if (isSlipstream) slipstreamGsoEnabled else null,
            dnsttResolverMode = if (isDnstt) dnsttResolverMode else null,
            dnsttRrSpreadCount = if (isDnstt) dnsttRrSpreadCount.toIntOrNull() ?: -1 else null,
            dnsttSocksUsername = if (isDnstt) dnsttSocksUsername.nullIfBlank() else null,
            dnsttSocksPassword = if (isDnstt) dnsttSocksPassword.nullIfBlank() else null,
            dnsttSshEnabled = if (isDnstt && dnsttSshEnabled) true else null,
            dnsttSshForwardDns = if (isDnstt && dnsttSshEnabled) dnsttSshForwardDns else null,
            dnsttSshUsername = if (isDnstt && dnsttSshEnabled) dnsttSshUsername else null,
            dnsttSshPassword = if (isDnstt && dnsttSshEnabled) dnsttSshPassword else null,
            dnsttSshHost = if (isDnstt && dnsttSshEnabled) dnsttSshHost else null,
            dnsttSshPort = if (isDnstt && dnsttSshEnabled) dnsttSshPort.toIntOrNull() ?: -1 else null,
            dnsttSshAuthType = if (isDnstt && dnsttSshEnabled) dnsttSshAuthType else null,
            dnsttSshPrivateKey = if (isDnstt && dnsttSshEnabled) dnsttSshPrivateKey else null,
            dnsttSshKeyPassphrase = if (isDnstt && dnsttSshEnabled) dnsttSshKeyPassphrase else null,
        )
        // A command that says what the settings say is no command of its own: the profile follows the settings.
        val command = aetherCommand.trim()
        val built = if (!isAether || command.isEmpty() ||
            !keepCommand && command == AetherCore.of(profile, aetherListenPort ?: AetherCoreManager.socksPort).command
        ) {
            profile
        } else {
            profile.copy(aetherCommand = command)
        }
        // The profile's default is stored as none, so that the profile follows it, as Tor and Psiphon move it; anything
        // else as it is.
        return built.copy(targetStrategy = targetStrategy.takeUnless { it.isBlank() || it == CoreOutboundBuilder.defaultTargetStrategy(built) })
    }

    companion object {
        fun fromProfileItem(
            initialConfig: ProfileItem
        ): ServerUiState =
            ServerUiState(
                configType = initialConfig.configType,
                remarks = initialConfig.remarks,
                address = initialConfig.server ?: "",
                port = initialConfig.serverPort
                    ?: if (initialConfig.configType == EConfigType.AETHER) "" else DEFAULT_PORT.toString(),
                password = initialConfig.password ?: "",
                method = initialConfig.method ?: "",
                flow = initialConfig.flow ?: "",
                encryption = initialConfig.method ?: "",
                username = initialConfig.username ?: "",
                muxEnabled = initialConfig.muxEnabled == true,
                muxMaxInnerConns = initialConfig.muxMaxInnerConns ?: AppConfig.DEFAULT_MUX_MAX_INNER_CONNS.toInt(),
                muxXudpMaxInnerConns = initialConfig.muxXudpMaxInnerConns ?: AppConfig.DEFAULT_MUX_XUDP_MAX_INNER_CONNS.toInt(),
                muxXudpProxyUDP443 = initialConfig.muxXudpProxyUDP443
                    ?.takeIf { it == "reject" || it == "allow" || it == "skip" }.orEmpty(),
                muxMaxReuseTimes = initialConfig.muxMaxReuseTimes,
                muxXudpMaxReuseTimes = initialConfig.muxXudpMaxReuseTimes,
                secretKey = initialConfig.secretKey ?: "",
                publicKey = initialConfig.publicKey ?: "",
                preSharedKey = initialConfig.preSharedKey ?: "",
                reserved = initialConfig.reserved ?: "0,0,0",
                localAddress = initialConfig.localAddress ?: "",
                mtu = initialConfig.mtu?.toString() ?: WIREGUARD_LOCAL_MTU,
                remoteDNS = initialConfig.remoteDNS ?: "",
                obfs = initialConfig.obfs ?: "",
                obfsPassword = initialConfig.obfsPassword ?: "",
                minPacketSize = initialConfig.minPacketSize ?: "",
                maxPacketSize = initialConfig.maxPacketSize ?: "",
                portHopping = initialConfig.portHopping ?: "",
                portHoppingInterval = initialConfig.portHoppingInterval ?: "",
                bandwidthDown = initialConfig.bandwidthDown ?: "",
                bandwidthUp = initialConfig.bandwidthUp ?: "",
                network = initialConfig.network ?: NetworkType.TCP.type,
                headerType = initialConfig.headerType ?: "none",
                mode = initialConfig.mode ?: "",
                xhttpMode = initialConfig.xhttpMode ?: "",
                serviceName = initialConfig.serviceName ?: "",
                authority = initialConfig.authority ?: "",
                host = initialConfig.host ?: "",
                path = initialConfig.path ?: "",
                headers = initialConfig.headers ?: "",
                xhttpExtra = initialConfig.xhttpExtra ?: "",
                xdriveService = initialConfig.xdriveService ?: "",
                xdriveSecrets = initialConfig.xdriveSecrets ?: "",
                xdriveExtra = initialConfig.xdriveExtra ?: "",
                finalMask = initialConfig.finalMask ?: "",
                seed = initialConfig.seed ?: "",
                kcpMtu = initialConfig.kcpMtu?.toString() ?: "",
                kcpTti = initialConfig.kcpTti?.toString() ?: "",
                browserDialerMode = initialConfig.browserDialerMode ?: "",
                dialMode = initialConfig.dialMode ?: "",
                tcpUserTimeout = initialConfig.tcpUserTimeout?.takeIf { it > 0 }?.toString() ?: "",
                targetStrategy = initialConfig.targetStrategy.orEmpty(),
                streamSecurity = initialConfig.security ?: "",
                sni = initialConfig.sni ?: "",
                allowInsecure = initialConfig.insecure == true,
                fingerPrint = initialConfig.fingerPrint ?: "",
                alpn = initialConfig.alpn ?: "",
                cipherSuites = initialConfig.cipherSuites ?: "",
                curvePreferences = initialConfig.curvePreferences ?: "",
                enableSessionResumption = initialConfig.enableSessionResumption == true,
                publicKeyReality = initialConfig.publicKey ?: "",
                shortId = initialConfig.shortId ?: "",
                spiderX = initialConfig.spiderX ?: "",
                mldsa65Verify = initialConfig.mldsa65Verify ?: "",
                echConfigList = initialConfig.echConfigList ?: "",
                echOutbound = initialConfig.echOutbound ?: "",
                verifyPeerCertByName = initialConfig.verifyPeerCertByName ?: "",
                pinnedCA256 = initialConfig.pinnedCA256 ?: "",
                // Normalized so the dropdowns always hold one of their own values, whatever was persisted.
                aetherProtocol = AetherProtocol.fromString(initialConfig.aetherProtocol).type,
                aetherTransport = AetherTransport.fromString(initialConfig.aetherTransport).type,
                // Shown filled in, as the ECH settings are, so that what the core is told is in sight.
                aetherMasqueSni = initialConfig.aetherMasqueSni.nullIfBlank() ?: AETHER_MASQUE_SNI,
                aetherScanMode = AetherScanMode.fromString(initialConfig.aetherScanMode).type,
                aetherObfuscation = AetherObfuscation.fromString(initialConfig.aetherObfuscation).type,
                aetherFingerprint = AetherFingerprint.fromString(initialConfig.aetherFingerprint).type,
                aetherIpVersion = AetherIpVersion.fromString(initialConfig.aetherIpVersion).type,
                aetherWiwOuter = initialConfig.aetherWiwOuter ?: "",
                aetherWiwInner = initialConfig.aetherWiwInner ?: "",
                aetherFragment = initialConfig.aetherFragment ?: false,
                aetherFragmentSize = initialConfig.aetherFragmentSize ?: "",
                aetherFragmentDelay = initialConfig.aetherFragmentDelay ?: "",
                aetherEch = initialConfig.aetherEch == true,
                // Shown filled in, so that what the core is told is in sight.
                aetherEchDns = initialConfig.aetherEchDns.nullIfBlank() ?: AETHER_ECH_DNS,
                aetherEchDomain = initialConfig.aetherEchDomain.nullIfBlank() ?: AETHER_ECH_DOMAIN,
                aetherDns = initialConfig.aetherDns ?: "",
                aetherExitLoc = initialConfig.aetherExitLoc ?: "",
                aetherHandshakeVia = initialConfig.aetherHandshakeVia ?: "",
                aetherNat64 = initialConfig.aetherNat64 ?: "",
                aetherOpener = AetherOpener.fromString(initialConfig.aetherOpener).type,
                aetherInsecure = initialConfig.aetherInsecure == true,
                aetherExitNode = initialConfig.aetherExitNode ?: "",
                aetherPsiphon = AetherPsiphon.fromString(initialConfig.aetherPsiphon).type,
                aetherPsiphonMode = AetherPsiphonMode.fromString(initialConfig.aetherPsiphonMode).type,
                aetherPsiphonTactics = AetherPsiphonTactics.fromString(initialConfig.aetherPsiphonTactics).type,
                aetherPsiphonCdnIps = initialConfig.aetherPsiphonCdnIps ?: "",
                aetherPsiphonCdnSni = initialConfig.aetherPsiphonCdnSni ?: "",
                aetherPsiphonCdnSets = initialConfig.aetherPsiphonCdnSets ?: "",
                aetherPsiphonRegion = initialConfig.aetherPsiphonRegion ?: "",
                aetherPsiphonBundledList = initialConfig.aetherPsiphonBundledList != false,
                aetherTor = AetherTor.fromString(initialConfig.aetherTor).type,
                aetherTorBridges = AetherTorBridges.fromString(initialConfig.aetherTorBridges).type,
                aetherTorBridgeLines = initialConfig.aetherTorBridgeLines ?: "",
                aetherTorRelays = AetherTorRelays.fromString(initialConfig.aetherTorRelays).type,
                aetherCommand = initialConfig.aetherCommand ?: "",
                masterDnsConfig = initialConfig.masterDnsConfig ?: "",
                masterDnsResolvers = initialConfig.masterDnsResolvers ?: "8.8.8.8",
                masterDnsEngine = initialConfig.masterDnsEngine ?: MasterDnsFmt.ENGINE_MASTERDNS,
                gutsDoors = initialConfig.gutsDoors ?: "",
                gutsKey = initialConfig.gutsKey ?: "",
                gutsFetchMode = GutsCore.modeOf(initialConfig) == GutsCore.Mode.FETCH,
                gutsGoogleIp = initialConfig.gutsGoogleIp ?: "",
                gutsSni = initialConfig.gutsSni ?: GutsCore.DEFAULT_SNI,
                tuicParameters = initialConfig.tuicParameters ?: "",
                shadowquicParameters = initialConfig.shadowquicParameters ?: "",
                wireguardParameters = initialConfig.wireguardParameters ?: "",
                trusttunnelParameters = initialConfig.trusttunnelParameters ?: "",
                coreEngine = initialConfig.coreEngine ?: "",
                engineParameters = initialConfig.engineParameters ?: "",
                openvpnConfig = initialConfig.openvpnConfig ?: "",
                dnsttTransport = initialConfig.dnsttTransport ?: "doh",
                dnsttResolver = initialConfig.dnsttResolver ?: "https://cloudflare-dns.com/dns-query",
                dnsttResolverAuthorities = initialConfig.dnsttResolverAuthorities ?: "",
                dnsttDomain = initialConfig.dnsttDomain ?: "",
                dnsttPublicKey = initialConfig.dnsttPublicKey ?: "",
                dnsttUtls = initialConfig.dnsttUtls ?: DnsttFmt.DEFAULT_UTLS,
                dnsttEngine = initialConfig.dnsttEngine ?: DnsttFmt.ENGINE_OFFICIAL,
                soarSettings = initialConfig.soarSettings ?: "",
                dnsttAuthoritative = initialConfig.dnsttAuthoritative == true,
                dnsttNoiz = initialConfig.dnsttNoiz == true,
                dnsttStealth = initialConfig.dnsttStealth == true,
                dnsttMaxPayload = (initialConfig.dnsttMaxPayload ?: 0).toString(),
                vaydnsDnsttCompat = initialConfig.vaydnsDnsttCompat == true,
                vaydnsRecordType = initialConfig.vaydnsRecordType ?: "txt",
                vaydnsMaxQnameLen = (initialConfig.vaydnsMaxQnameLen ?: 101).toString(),
                vaydnsRps = (initialConfig.vaydnsRps ?: 0.0).toString(),
                vaydnsIdleTimeout = (initialConfig.vaydnsIdleTimeout ?: 0).toString(),
                vaydnsKeepAlive = (initialConfig.vaydnsKeepAlive ?: 0).toString(),
                vaydnsUdpTimeout = (initialConfig.vaydnsUdpTimeout ?: 0).toString(),
                vaydnsMaxNumLabels = (initialConfig.vaydnsMaxNumLabels ?: 0).toString(),
                vaydnsClientIdSize = (initialConfig.vaydnsClientIdSize ?: 0).toString(),
                slipstreamKeepAlive = (initialConfig.slipstreamKeepAlive ?: 5_000).toString(),
                slipstreamCongestionControl = initialConfig.slipstreamCongestionControl ?: "bbr",
                slipstreamGsoEnabled = initialConfig.slipstreamGsoEnabled == true,
                dnsttResolverMode = initialConfig.dnsttResolverMode ?: "fanout",
                dnsttRrSpreadCount = (initialConfig.dnsttRrSpreadCount ?: 3).toString(),
                dnsttSocksUsername = initialConfig.dnsttSocksUsername ?: "",
                dnsttSocksPassword = initialConfig.dnsttSocksPassword ?: "",
                dnsttSshEnabled = initialConfig.dnsttSshEnabled == true,
                dnsttSshForwardDns = initialConfig.dnsttSshForwardDns == true,
                dnsttSshUsername = initialConfig.dnsttSshUsername ?: "",
                dnsttSshPassword = initialConfig.dnsttSshPassword ?: "",
                dnsttSshHost = initialConfig.dnsttSshHost ?: "127.0.0.1",
                dnsttSshPort = (initialConfig.dnsttSshPort ?: 22).toString(),
                dnsttSshAuthType = initialConfig.dnsttSshAuthType ?: "password",
                dnsttSshPrivateKey = initialConfig.dnsttSshPrivateKey ?: "",
                dnsttSshKeyPassphrase = initialConfig.dnsttSshKeyPassphrase ?: "",
            )

        fun from(
            initialConfig: ProfileItem
        ): ServerUiState = fromProfileItem(initialConfig)

        /** Profile types whose tuning lives in engineParameters. */
        val ENGINE_PARAMETER_TYPES = setOf(
            EConfigType.BYEDPI,
            EConfigType.GEPH, EConfigType.LANTERN,
        )

        val Saver: Saver<ServerUiState, String> = Saver(
            // PattNG: kept as typed, trimmed, see toProfileItem: weighing it would read the listen port of the settings.
            // Temporarily hidden fields are preserved without changing what a permanent save writes.
            save = {
                JsonUtil.toJson(it.toProfileItem(ProfileItem.create(it.configType), keepCommand = true).also { draft ->
                    if (draft.publicKey == null) draft.publicKey = it.publicKeyReality
                    draft.xhttpExtra = it.xhttpExtra
                    draft.xdriveService = it.xdriveService
                    draft.xdriveSecrets = it.xdriveSecrets
                    draft.xdriveExtra = it.xdriveExtra
                    draft.browserDialerMode = it.browserDialerMode
                    // PattNG: Psiphon's and Tor's options, which a profile stores only while it uses them.
                    draft.aetherPsiphonMode = it.aetherPsiphonMode
                    draft.aetherPsiphonTactics = it.aetherPsiphonTactics
                    draft.aetherPsiphonCdnIps = it.aetherPsiphonCdnIps
                    draft.aetherPsiphonCdnSni = it.aetherPsiphonCdnSni
                    draft.aetherPsiphonCdnSets = it.aetherPsiphonCdnSets
                    draft.aetherPsiphonRegion = it.aetherPsiphonRegion
                    draft.aetherPsiphonBundledList = it.aetherPsiphonBundledList
                    draft.aetherTorBridges = it.aetherTorBridges
                    draft.aetherTorBridgeLines = it.aetherTorBridgeLines
                    draft.aetherTorRelays = it.aetherTorRelays
                })
            },
            restore = { saved ->
                JsonUtil.fromJsonSafe(saved, ProfileItem::class.java)?.let {
                    fromProfileItem(it)
                }
            }
        )
    }
}
