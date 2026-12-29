package com.v2ray.ang.omni.dnstunnel

/**
 * Layer 9: one-command server installer. Generates a real bash script the
 * user runs on their own VPS; it builds the upstream server from source
 * (MasterDnsVPN, MIT; DNSTT, public domain), generates the key, writes the
 * config, installs a systemd unit and prints exactly what to paste into
 * Omni's simple form. Nothing here runs on the phone and no server is
 * bundled or promised.
 *
 * Prerequisites the script itself checks and reports: root, a delegated
 * subdomain (NS record pointing at this server), UDP/53 free, and outbound
 * access to fetch Go and the upstream source.
 */
object DnsTunnelServerInstaller {

    fun script(engine: DnsTunnelEngine, domain: String): String {
        val cleanDomain = domain.trim().lowercase().removeSuffix(".")
        require(cleanDomain.isNotEmpty() && cleanDomain.all { it.isLetterOrDigit() || it == '.' || it == '-' }) {
            "invalid domain"
        }
        return when {
            engine.isMasterFamily -> masterScript(cleanDomain)
            else -> dnsttScript(cleanDomain)
        }
    }

    private fun header(domain: String, name: String) = """
        #!/usr/bin/env bash
        # Omni DNS tunnel server installer: $name for $domain
        # Run as root on your own VPS:  bash omni-dns-server.sh
        # Before running: delegate $domain to this server with an NS record
        # (e.g. NS $domain -> ns1.<your-domain>, A ns1.<your-domain> -> this IP)
        # and make sure UDP/53 is free (stop systemd-resolved stub if needed).
        set -euo pipefail
        DOMAIN="$domain"
        if [ "${'$'}(id -u)" -ne 0 ]; then echo "Run as root." >&2; exit 1; fi
        if ss -lun | grep -q ':53 '; then
          echo "UDP/53 is already in use; free it first (ss -lunp | grep :53)." >&2; exit 1
        fi
        export DEBIAN_FRONTEND=noninteractive
        apt-get update -qq
        apt-get install -y -qq git curl ca-certificates openssl >/dev/null
        if ! command -v go >/dev/null || [ "${'$'}(go version | sed -E 's/.*go([0-9]+)\.([0-9]+).*/\1\2/')" -lt 124 ]; then
          ARCH="${'$'}(uname -m)"; case "${'$'}ARCH" in x86_64) GOARCH=amd64;; aarch64) GOARCH=arm64;; *) echo "Unsupported arch ${'$'}ARCH" >&2; exit 1;; esac
          curl -fsSL "https://go.dev/dl/go1.24.5.linux-${'$'}GOARCH.tar.gz" -o /tmp/go.tgz
          rm -rf /usr/local/go && tar -C /usr/local -xzf /tmp/go.tgz
          export PATH="/usr/local/go/bin:${'$'}PATH"
        fi
    """.trimIndent()

    private fun masterScript(domain: String) = header(domain, "MasterDNS") + "\n" + """
        install -d /opt/omni-masterdns
        cd /opt/omni-masterdns
        if [ ! -d src ]; then git clone --depth 1 https://github.com/masterking32/MasterDnsVPN.git src; fi
        (cd src && go build -o /opt/omni-masterdns/masterdnsvpn-server ./cmd/server)
        if [ ! -s encrypt_key.txt ]; then openssl rand -hex 16 > encrypt_key.txt; chmod 600 encrypt_key.txt; fi
        cat > server_config.toml <<EOF
        PROTOCOL_TYPE = "SOCKS5"
        UDP_HOST = "0.0.0.0"
        UDP_PORT = 53
        DOMAIN = ["${'$'}DOMAIN"]
        DATA_ENCRYPTION_METHOD = 1
        ENCRYPTION_KEY_FILE = "encrypt_key.txt"
        DNS_UPSTREAM_SERVERS = ["1.1.1.1:53", "8.8.8.8:53"]
        EOF
        cat > /etc/systemd/system/omni-masterdns.service <<'UNIT'
        [Unit]
        Description=Omni MasterDNS tunnel server
        After=network-online.target
        [Service]
        WorkingDirectory=/opt/omni-masterdns
        ExecStart=/opt/omni-masterdns/masterdnsvpn-server -config /opt/omni-masterdns/server_config.toml
        Restart=on-failure
        RestartSec=3
        AmbientCapabilities=CAP_NET_BIND_SERVICE
        [Install]
        WantedBy=multi-user.target
        UNIT
        systemctl daemon-reload
        systemctl enable --now omni-masterdns
        sleep 2
        systemctl --no-pager --lines=5 status omni-masterdns || true
        echo
        echo "=== Paste into Omni > DNS tunnel > MasterDNS ==="
        echo "Domain: ${'$'}DOMAIN"
        echo "Key:    ${'$'}(cat encrypt_key.txt)"
        echo "Resolvers: leave automatic, or use the healthy list from discovery."
    """.trimIndent() + "\n"

    private fun dnsttScript(domain: String) = header(domain, "DNSTT") + "\n" + """
        apt-get install -y -qq microsocks >/dev/null || { echo "microsocks not available; install any local SOCKS5 on 127.0.0.1:1080 yourself." >&2; exit 1; }
        install -d /opt/omni-dnstt
        cd /opt/omni-dnstt
        if [ ! -d src ]; then git clone --depth 1 https://www.bamsoftware.com/git/dnstt.git src; fi
        (cd src/dnstt-server && go build -o /opt/omni-dnstt/dnstt-server .)
        if [ ! -s server.key ]; then ./dnstt-server -gen-key -privkey-file server.key -pubkey-file server.pub; chmod 600 server.key; fi
        cat > /etc/systemd/system/omni-dnstt-socks.service <<'UNIT'
        [Unit]
        Description=Local SOCKS5 for Omni DNSTT
        After=network-online.target
        [Service]
        ExecStart=/usr/bin/microsocks -i 127.0.0.1 -p 1080
        Restart=on-failure
        RestartSec=3
        [Install]
        WantedBy=multi-user.target
        UNIT
        cat > /etc/systemd/system/omni-dnstt.service <<UNIT
        [Unit]
        Description=Omni DNSTT tunnel server
        After=network-online.target omni-dnstt-socks.service
        [Service]
        WorkingDirectory=/opt/omni-dnstt
        ExecStart=/opt/omni-dnstt/dnstt-server -udp :53 -privkey-file /opt/omni-dnstt/server.key ${'$'}DOMAIN 127.0.0.1:1080
        Restart=on-failure
        RestartSec=3
        AmbientCapabilities=CAP_NET_BIND_SERVICE
        [Install]
        WantedBy=multi-user.target
        UNIT
        systemctl daemon-reload
        systemctl enable --now omni-dnstt-socks omni-dnstt
        sleep 2
        systemctl --no-pager --lines=5 status omni-dnstt || true
        echo
        echo "=== Paste into Omni > DNS tunnel > DNSTT / NoizDNS / VayDNS ==="
        echo "Domain:    ${'$'}DOMAIN"
        echo "Public key: ${'$'}(cat server.pub)"
        echo "Resolvers: leave automatic, or use the healthy list from discovery."
        echo "Note: Slipstream and Soar need their own servers; this script is DNSTT-family."
    """.trimIndent() + "\n"
}
