<div align="center">

<img src="assets/hero.svg" width="100%" alt="Omni — free engines, your own panel, DNS tunnels and fresh cores in one Android app" />

<br/><br/>

# 🌌 Omni

**Free engines · Your own Cloudflare panel · DNS tunnels & scanners · Xray, sing-box and Aether cores — unified in one Android app.**

<br/>

<a href="https://github.com/imgutss/Omni-App/releases/tag/v1.0.3"><img src="https://img.shields.io/badge/⬇_Download-Omni_1.0.3-2563EB?style=for-the-badge&logo=android&logoColor=white" alt="Download Omni 1.0.3" /></a>&nbsp;
<a href="./README.fa.md"><img src="https://img.shields.io/badge/راهنمای_فارسی-Persian-06B6D4?style=for-the-badge" alt="Persian README" /></a>&nbsp;
<a href="https://github.com/imgutss/Omni-App/stargazers"><img src="https://img.shields.io/badge/★_Star-Support-F97316?style=for-the-badge" alt="Star Repository" /></a>

<br/><br/>

<sub><code>Android 10+</code> &nbsp;·&nbsp; <code>v1.0.3</code> &nbsp;·&nbsp; <code>5 APK variants</code> &nbsp;·&nbsp; <code>6 free engines</code> &nbsp;·&nbsp; <code>Panel 1.0.8</code> &nbsp;·&nbsp; <code>12 themes · TV UI</code></sub>

<br/>

[All Capabilities](#capabilities) &nbsp;·&nbsp; [What's New in 1.0.3](#whats-new) &nbsp;·&nbsp; [Architecture](#architecture) &nbsp;·&nbsp; [Engines](#engines) &nbsp;·&nbsp; [Quick Start](#start) &nbsp;·&nbsp; [Download](#download)

</div>

<br/>

<img src="assets/orbit-engines.svg" width="100%" alt="Six free engines orbiting the Omni core" />

## 🔗 How It Works

<img src="assets/panel-flow.svg" width="100%" alt="Your panel sends its subscription straight into Omni" />

Omni routes each connection the smart way: **free engines** when you have no config, **your own Cloudflare panel** when you want your own users and configs, and **your profiles on fresh cores** when you bring your own server — with rules deciding which apps go through the tunnel and which go direct.


<br/>

**Omni** is a native Android client for connections you set up yourself. The tunnel engines run on the phone, your profiles and subscriptions live in one place, and the app ships no servers or subscription of its own. Since 1.0.2 it has grown into a complete suite: free engines, a personal panel, professional scanners, DNS tunnels and fresh cores, all inside one app.

Add a profile from a link, a QR code or a subscription URL. Omni opens the common share formats, plus its own `omni://`, `guts://` and `masterdns://` links. Rules decide which apps go through the tunnel and which go around it — per-app routing, routing rule sets and DNS sit together. The interface is native Jetpack Compose with 12 clean themes; whatever you pick is still there after a restart.


<a id="inside"></a>

## 📦 What's Inside (the complete original description)

Add a profile from a link, a QR code or a subscription URL. Omni opens the common share formats, plus its own `omni://`, `guts://` and `masterdns://` links.

Rules decide which apps go through the tunnel and which go around it. Per-app routing, routing rule sets and DNS sit together.

Omni Hub holds the extras: DNS and routing helpers, sync, privacy options, speed and ping tests, logs and diagnostics. It can also connect to panels you run yourself and keep their subscriptions in sync.

The interface is native Jetpack Compose, with 12 clean themes and three effect levels. Whatever you pick is still there after a restart.

## 🧱 How It's Put Together

<img src="assets/layers.svg" alt="Four layers from top to bottom: profiles, rules, engines, and Android's VpnService." width="100%">

A profile goes to an engine, the rules decide which traffic reaches it, and Android's VpnService carries it. There is no WebView anywhere in that chain; the tunnel engines run on the phone itself and your profiles and subscriptions live in one place.

<a id="capabilities"></a>

## ✨ Every Module of the App — Crisp & Complete




### ⚡ Free Engines, With Real Traffic Proof
**Firefox** rebuilt from zero — direct in-app login, multiple accounts and automatic quota rotation. Plus free **Opera**, **Lantern**, **Geph** with an account code, **ByeDPI** and automatic **Tor** bridges. In the free engines, “connected” is shown only when real traffic has actually passed through the tunnel.

### 👤 My Panel — App and Panel Became One
Create **your own panel on your own Cloudflare**, with only your own token — a ready-made token-creation button sets the permissions for you. Log in to the panel directly inside Omni and manage users, quota, expiry, configs, egress and relays. No Telegram bot is needed anymore; everything happens with the app and the panel.

### 🔗 “Connect in Omni” — Subscription in One Tap
In the panel's configs, MASQUE Studio and relays, the **“Connect in Omni”** button drops the subscription — with all its configs — straight into Omni in the same moment. No copying links, no closing and reopening the app. The panel updates separately from the app: “Update to latest” lands it on every installer's Worker while database, users and links stay intact.

### 📚 DNS Tunnel, Unified
One unified DNS-tunnel page with multiple engines. Direct import of **SlipNet**, **WhiteDNS** and **MasterDNS** configs in their own formats, Iran / survival / speed presets, several resolvers at once with packet duplication and automatic MTU, SSH chaining, share link & QR, a one-command server installer, and a connection guardian that live-swaps a broken resolver or engine.

### 🎯 Layered Scanner With a Real Score
Layered probing — TCP, TLS, HTTP and a real tunnel proof — scored by ping, jitter, packet loss and download speed. Separate memory per network, automatic best-IP selection, and automatic rescanning when a path breaks. A **server-proving scanner** picks only resolvers that truly reach your config's server, and poisoned DNS is detected against a safe answer.

### 🧠 Fresh Cores & Protocols
**Aether 2.5.4** with Smart Tor and Psiphon tactics, **Xray v26.12.27**, a full **sing-box** core beside Xray, complete **XHTTP + REALITY**, **AnyTLS** and **TrustTunnel**, multi-SNI **MASQUE**, Psiphon handshake over IPv6 with country choice from the first install, and v2rayN configs imported straight into the destination subscription.

### 🏁 Omni Auto, Checker & LAN Share
**Omni Auto** races the engines and picks the fastest healthy path. **Omni Checker** shows exit IP, country, ping, speed and DNS leak. **Share on LAN** shares your connection on the local network, all subscriptions update together, and unsafe configs are detected. Domain Fronting is there for advanced users.

### 🎨 Omni Hub, Themes & TV
A fresh **Omni Hub** in a horizontal app-store layout, a dedicated icon for every section, and Opera, Lantern, Geph and ByeDPI each with their own card and page. The real Firefox icon, 12 clean themes, a complete TV interface, and cleaned-up menus and editors with the clutter removed.

<br/>

<a id="whats-new"></a>

## 🔥 What's New in 1.0.3 — Everything Added Since 1.0.2

<img src="assets/dns-radar.svg" width="100%" alt="Layered scanner radar finding healthy resolvers" />


### Cores

- Aether 2.5.4 (Smart Tor, Psiphon tactics)
- Xray v26.12.27
- sing-box core

### Protocols

- XHTTP + REALITY
- AnyTLS
- TrustTunnel
- multi-SNI MASQUE
- Psiphon IPv6 handshake + countries

### Presets & fixes

- dialMode presets Decoy222 / `oob.0,0` / `ttl.10`
- finalMask `merge`
- fingerprint shuffle
- Mux, Base64, geo-assets, certificate and XHTTP fixes
- v2rayN import to destination subscription

### Free engines

- Firefox rebuilt (direct login, multi-account, quota rotation)
- Opera
- Lantern
- Geph
- ByeDPI
- automatic Tor bridges
- fetching Tor/Psiphon servers through Tor

### Tools

- Omni Auto engine race
- Omni Checker
- Share on LAN
- update-all-subscriptions
- unsafe-config detection
- Domain Fronting

### Scanner

- Layered TCP/TLS/HTTP + tunnel proof
- real score
- per-network memory
- auto best IP
- auto rescan
- poisoned-DNS detection
- server-proving resolver scan

### DNS tunnel

- Unified page
- SlipNet / WhiteDNS / MasterDNS direct import
- Iran, survival and speed presets
- multi-resolver + duplication + auto MTU
- SSH chaining
- share link/QR
- server installer
- live-swap guardian

### My Panel

- Own Cloudflare panel with own token
- ready token button
- direct in-app login with native right-side menu
- full user/quota/expiry/config/egress/relay management
- create, repair, backup, rollback, temporary password, delete
- panel guardian + self-healing subscription
- WARP & MASQUE Studio in-app
- “Connect in Omni”
- panel password at least 10 digits
- panel 1.0.8 hardened against error 1101 with no capability lost
- panel updates separately from the app

### Look & feel

- App-store Omni Hub
- dedicated icon per section
- separate Opera/Lantern/Geph/ByeDPI cards and pages
- real Firefox icon
- 12 clean themes
- complete TV UI
- clutter removed

<br/>


## 🔎 Every New Module in Full — What It Does for You

- **Firefox, rebuilt:** direct login inside the app, no other VPN needed to sign in; several accounts side by side with automatic quota rotation, a connection guardian and real traffic proof — it never says "connected" for show.
- **Free Opera:** Opera's free proxy inside the app, with its own Hub card and page; no account, no ready-made config.
- **Lantern, Geph and ByeDPI:** three more free paths for when the usual routes are closed; Geph with your own account code, ByeDPI to get past DPI filtering without a server.
- **Tor and automatic bridges:** bridges are fetched automatically, and Tor/Psiphon servers can be fetched through Tor itself, for networks where even reaching the servers is hard.
- **Omni Auto:** tries every engine at once and picks the fastest healthy path itself; no more testing them one by one.
- **Omni Checker:** exit IP, country, ping, speed and DNS leak in one place, so you know where your traffic really leaves.
- **Share on LAN:** share your connection with the other devices on your local network.
- **Layered scanner:** not just ping — it really probes TCP, TLS, HTTP and the tunnel itself, scoring ping, jitter, packet loss and download speed. It remembers the best IP per network and rescans by itself when a path breaks.
- **Server-proving scanner:** for DNS tunnels, only a resolver that truly reaches your config's server is picked; fake resolvers and poisoned DNS are set aside.
- **Unified DNS tunnel:** SlipNet, WhiteDNS and MasterDNS configs import directly in their own formats with no field lost. Iran, survival and speed presets, several resolvers at once with packet duplication, automatic MTU, SSH chaining, share link & QR and a one-command server installer. A guardian live-swaps a broken resolver or engine.
- **My Panel:** your own panel is built on your own Cloudflare with your own token — not our server, not our account. The token button prepares the permissions; you only press Continue and Create. Log in inside the app and manage users, quota, expiry, configs, egress and relays.
- **"Connect in Omni":** in the panel's configs, MASQUE Studio and relays, one tap drops the subscription with all its configs straight into Omni — no copying links, no restarting the app, no empty subscription.
- **Panel guardian & self-healing subscription:** dead configs are removed and a healthy path replaces them, and panel 1.0.8 is hardened so error 1101 does not appear, with no capability lost.
- **Panel updates separate from the app:** "Update to latest" lands the panel on every installer's Worker while database, users and links stay intact; no fresh app download for every panel change.
- **Fresh cores:** Aether 2.5.4 with Smart Tor and Psiphon tactics, Xray v26.12.27 and sing-box beside it; XHTTP + REALITY, AnyTLS, TrustTunnel, multi-SNI MASQUE and Psiphon handshake over IPv6 with country choice from the first install.
- **Presets and small fixes:** dialMode with Decoy222, `oob.0,0` and `ttl.10`, finalMask `merge`, fingerprint shuffle, and Mux, Base64, geo-assets, certificate and XHTTP fixes; v2rayN configs land straight in their destination subscription.
- **Look and feel:** horizontal app-store Omni Hub with a dedicated icon per section, separate cards and pages for Opera, Lantern, Geph and ByeDPI, the real Firefox icon, 12 clean themes and a complete TV interface; clutter removed.

<a id="architecture"></a>

<p align="center">
<img src="docs/media/hub.jpg" width="31%" alt="Omni Hub" />
<img src="docs/media/menu.jpg" width="31%" alt="Omni menu" />
<img src="docs/media/settings.jpg" width="31%" alt="Omni settings" />
</p>

## 🌳 Full-App Branching Architecture

Every path begins at the same Omni Hub — cleanly isolating the free engines, your personal panel, the DNS tunnel and scanner, and the cores and profiles:

<br/>

<img src="assets/constellation.svg" width="100%" alt="Omni modules as one constellation around the core" />

<details>
<summary><b>🔀 Compact branch tree &amp; honest platform boundaries</b></summary>

```text
Omni 1.0.3 · Omni Hub
├── ⚡ Free Engines
│   ├── Firefox (rebuilt) · Opera · Lantern · Geph · ByeDPI · Tor bridges
│   └── Omni Auto race · Omni Checker · Share on LAN · unsafe-config detection
├── 👤 My Panel (your own Cloudflare)
│   ├── Own token → your panel · direct login · users, quota, configs, relays
│   ├── WARP & MASQUE Studio · guardian · self-healing subscription · anti-1101
│   └── “Connect in Omni” → subscription with all configs lands in the app
├── 📚 DNS Tunnel & Scanner
│   ├── SlipNet · WhiteDNS · MasterDNS direct import · Iran/survival/speed presets
│   └── Layered + server-proving scan · per-network memory · live-swap guardian
└── 🧠 Cores, Profiles & Rules
    ├── Xray · sing-box · Aether/WARP · Naive · TUIC · ShadowQUIC · GUTS Fetch
    └── Profiles & subscriptions · per-app routing · rule sets · DNS · 12 themes · TV
```

<sub>Omni ships no servers or subscription of its own: profiles come from a provider you trust, your own server, the free engines, or your own panel. Whether a given config connects depends on the provider, your settings and your network.</sub>

</details>

<br/>

<img src="assets/glance-rings.svg" width="100%" alt="Omni 1.0.3 at a glance" />

<br/>

<a id="engines"></a>

## 🛠️ Engines



### Xray

VLESS, VMess, Trojan, Shadowsocks, Hysteria2, WireGuard and more — XHTTP + REALITY included

### sing-box

Second full core beside Xray — AnyTLS, TrustTunnel and more

### Aether / WARP

Profiles for the Aether engine (2.5.4, Smart Tor) and WARP, multi-SNI MASQUE

### Firefox

Rebuilt free engine — direct login, multiple accounts, automatic quota rotation

### Opera · Lantern · Geph · ByeDPI · Tor

Free engines, each with its own Hub card and page; “connected” only after real traffic proof

### WireGuard

Plain WireGuard configurations

### NaiveProxy

Needs your own server running Caddy with authentication

### TUIC v5

QUIC with UUID authentication, relays TCP and UDP. Needs your own server

### ShadowQUIC

Dedicated QUIC server with a JLS name and per-user credentials

### GUTS Fetch

Goes through your own Google Apps Script deployment, with a personal device certificate. No UDP

### MasterDNS / DNS tunnels

DNS tunnel clients. Import JSON, TOML or Base64 configs, or `masterdns://`, SlipNet and WhiteDNS links

## 🖥️ Set Up Your Own Server

Four engines need a server you run yourself. Each guide walks through the server, the config and the profile in Omni, step by step, in English and Persian.

### NaiveProxy

VPS, a domain, a valid TLS certificate and Caddy with forwardproxy
[English](docs/protocols/naiveproxy.md) · [فارسی](docs/protocols/naiveproxy.fa.md)

### TUIC v5

A UDP-reachable VPS, a domain/certificate and a TUIC v5 server
[English](docs/protocols/tuic.md) · [فارسی](docs/protocols/tuic.fa.md)

### ShadowQUIC

A UDP-reachable VPS, a ShadowQUIC server and a matching JLS name
[English](docs/protocols/shadowquic.md) · [فارسی](docs/protocols/shadowquic.fa.md)

### GUTS Fetch

A Google account, an Apps Script web app and a personal device certificate
[English](docs/protocols/guts.md) · [فارسی](docs/protocols/guts.fa.md)

The guides come with example server configs you can copy and adapt. They are collected in [docs/protocols](docs/protocols/README.md), along with the ports, firewall notes and safety checks to read before you start.

### GUTS, without a VPS

GUTS Fetch goes through your own Google Apps Script deployment, so there is no VPS and no exit node to run. Download [Code.gs](docs/guts/Code.gs), deploy it to [Google Apps Script](https://script.google.com/), set a private shared key and paste the `/exec` URL into Omni. It carries HTTP/HTTPS for apps that trust your own device certificate, not raw TCP or UDP. Read the [certificate and privacy notes](docs/protocols/guts.md) before you install a CA.

<br/>

<a id="start"></a>

## 🚀 Quick Start

<img src="assets/steps.svg" alt="Install the APK, add a profile, press connect." width="100%">

1. **Install** — Download the APK for your phone from [Releases](https://github.com/imgutss/Omni-App/releases/tag/v1.0.3). The first time, Android asks you to allow installs from your browser or file manager.
2. **Add a connection** — A config or subscription from a provider you trust, one from your own server, a free engine from Omni Hub, or your own panel with “Connect in Omni”.
3. **Connect** — Pick the profile, press the power button and approve Android's VPN permission.


### First Connection, Step by Step

1. Install the APK. The first time, Android asks you to allow installs from your browser or file manager.
2. Add a profile: a configuration or subscription from a provider you trust, or one from your own server — or start from the free engines in the Hub and your own panel.
3. Pick the profile, press the power button and approve Android's VPN permission.

Omni has no subscription service of its own, so profiles need a working configuration. Whether it connects depends on your provider, your settings and your network. Installing over an existing official build keeps your local setup; you don't need to uninstall first.

<br/>

<a id="download"></a>

## 📦 Download



### Most current Android phones

`arm64-v8a`
[**⬇️ Download**](https://github.com/imgutss/Omni-App/releases/tag/v1.0.3)

### Older 32-bit ARM phones

`armeabi-v7a`
[**⬇️ Download**](https://github.com/imgutss/Omni-App/releases/tag/v1.0.3)

### Not sure

`universal`
[**⬇️ Download**](https://github.com/imgutss/Omni-App/releases/tag/v1.0.3)

### Intel devices and emulators

`x86`
[**⬇️ Download**](https://github.com/imgutss/Omni-App/releases/tag/v1.0.3)

### 64-bit Intel devices and emulators

`x86_64`
[**⬇️ Download**](https://github.com/imgutss/Omni-App/releases/tag/v1.0.3)

Files are named like `Omni_<version>_arm64-v8a.apk`. The universal APK is several times larger because it holds every architecture. Every release also carries a `SHA256SUMS` file.

<details>
<summary><b>🔒 Check your download</b></summary>

Every APK is signed. Hash the file you downloaded and compare it with the matching line in `SHA256SUMS`.

```sh
# Linux
sha256sum -c SHA256SUMS --ignore-missing

```powershell
# Windows
Get-FileHash .\Omni_*_arm64-v8a.apk -Algorithm SHA256

</details>


## 📖 Source and Credits

Omni's Android core is built on the v2rayNG lineage and uses Xray-core and the engines above. The source is in this repository; upstream credits and licenses are preserved in [docs/CREDITS.md](docs/CREDITS.md) and [LICENSE](LICENSE).

More guides: [Getting started](docs/GETTING_STARTED.md) · [Privacy](docs/PRIVACY.md) · [Build & release](docs/BUILDING.md) · [Protocol guides](docs/protocols/README.md)

## License

See [LICENSE](LICENSE).

---

<div align="center">

**Omni** · free engines, your own panel, DNS tunnels and fresh cores in one Android app.

[Releases](https://github.com/imgutss/Omni-App/releases) &nbsp;·&nbsp; [Persian guide](./README.fa.md) &nbsp;·&nbsp; [Credits](./docs/CREDITS.md) &nbsp;·&nbsp; [License](./LICENSE)

<sub>Omni's Android core is built on the v2rayNG lineage and uses Xray-core and the engines above. Upstream credits and licenses are preserved in [docs/CREDITS.md](docs/CREDITS.md) and [LICENSE](LICENSE).</sub>

<sub>Made by <a href="https://github.com/imgutss">Guts · imgutss</a></sub>

</div>
