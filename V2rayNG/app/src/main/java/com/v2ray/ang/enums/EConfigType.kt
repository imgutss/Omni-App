package com.v2ray.ang.enums

import com.v2ray.ang.AppConfig

enum class EConfigType(val value: Int, val protocolScheme: String) {
    VMESS(1, AppConfig.VMESS),
    CUSTOM(2, AppConfig.CUSTOM),
    SHADOWSOCKS(3, AppConfig.SHADOWSOCKS),
    SOCKS(4, AppConfig.SOCKS),
    VLESS(5, AppConfig.VLESS),
    TROJAN(6, AppConfig.TROJAN),
    WIREGUARD(7, AppConfig.WIREGUARD),

    TUIC(8, AppConfig.TUIC),
    HYSTERIA2(9, AppConfig.HYSTERIA2),
    HYSTERIA(900, AppConfig.HYSTERIA),
    HTTP(10, AppConfig.HTTP),
    MASQUE(11, AppConfig.MASQUE),

    // Fork-only type. Its value stays clear of the ranges upstream v2rayNG assigns so that a
    // type added upstream later cannot collide with it on merge.
    AETHER(500, AppConfig.AETHER),
    MASTERDNS(501, AppConfig.MASTERDNS),
    DNSTT(502, AppConfig.DNSTT),
    GUTS(503, AppConfig.GUTS),
    SHADOWQUIC(504, AppConfig.SHADOWQUIC),
    // 505 belonged to a retired fork-only type; never reuse it — stored
    // profiles under it are removed by the removed-engines migration.
    NAIVE(506, AppConfig.NAIVE),
    ANYTLS(507, AppConfig.ANYTLS),
    TRUSTTUNNEL(508, AppConfig.TRUSTTUNNEL),
    // 509 and 511 belonged to retired fork-only types; never reuse them —
    // stored profiles under them are removed by the removed-engines migration.
    BYEDPI(510, AppConfig.BYEDPI),
    OPENVPN(512, AppConfig.OPENVPN),
    GEPH(513, AppConfig.GEPH),
    LANTERN(514, AppConfig.LANTERN),
    POLICYGROUP(101, AppConfig.CUSTOM),
    PROXYCHAIN(102, AppConfig.CUSTOM),
    CUSTOM_OUTBOUND(103, AppConfig.CUSTOM);

    companion object {
        fun fromInt(value: Int) = entries.firstOrNull { it.value == value }
    }
}
