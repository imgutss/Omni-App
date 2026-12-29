#!/usr/bin/env bash
# Builds the sing-box-lx client for every ABI the app ships, as libsingbox.so.
#
# The pinned engine supplies TUIC v5, AnyTLS, WireGuard and OpenVPN
# endpoints and VLESS over XHTTP+REALITY. The app spawns it the way it
# spawns GUTS and lets Xray dial the loopback SOCKS port it opens, so it is packaged as a native library and executed from there.
# Like the other Go engines it is built for linux (CGO-free), not android, with 16-KiB segment
# alignment so Android 15's 16-KiB-page devices can load it.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SOURCE_DIR="$ROOT_DIR/third_party/sing-box-lx"
OUTPUT_DIR="${1:-$ROOT_DIR/libs-singbox}"
# build_one cds into the source tree, so a relative output dir would land there.
case "$OUTPUT_DIR" in
  /*) ;;
  *) OUTPUT_DIR="$PWD/$OUTPUT_DIR" ;;
esac
GO_BIN="${GO:-go}"

# Pinned upstream fork tag. Bump this (and the cache key follows the script hash) to update.
SINGBOX_REF="v1.14.4-lx.32"
SINGBOX_REPO="https://github.com/Leadaxe/sing-box-lx.git"
# Tag set for the protocols Omni rides on this client: TUIC v5 and TrustTunnel QUIC (with_quic,
# with_trusttunnel), WireGuard endpoint (with_wireguard, with_gvisor netstack for the endpoint),
# XHTTP transport for VLESS+XHTTP+REALITY (with_xhttp, which also needs with_quic for its HTTP/3
# mode and with_utls for the REALITY handshake), uTLS for the handshake, OpenVPN client/server
# endpoints for imported .ovpn profiles (with_openvpn; system:false also needs with_gvisor,
# already in the set). AnyTLS and ShadowTLS outbounds are registered unconditionally upstream.
SINGBOX_TAGS="with_quic,with_utls,with_wireguard,with_gvisor,with_trusttunnel,with_xhttp,with_openvpn"

if [[ ! -f "$SOURCE_DIR/go.mod" ]]; then
  echo "Fetching sing-box-lx $SINGBOX_REF"
  mkdir -p "$(dirname "$SOURCE_DIR")"
  git clone --quiet --depth 1 --branch "$SINGBOX_REF" "$SINGBOX_REPO" "$SOURCE_DIR"
  git -C "$SOURCE_DIR" submodule update --init --depth 1 \
    submodules/wireguard-go submodules/sing-tun submodules/gvisor submodules/utls
fi

mkdir -p "$OUTPUT_DIR"

build_one() {
  local abi="$1"
  local goarch="$2"
  local goarm="${3:-}"
  local target="$OUTPUT_DIR/$abi/libsingbox.so"
  mkdir -p "$(dirname "$target")"
  echo "Building sing-box-lx for $abi"
  (
    cd "$SOURCE_DIR"
    export CGO_ENABLED=0 GOOS=linux GOARCH="$goarch"
    if [[ -n "$goarm" ]]; then export GOARM="$goarm"; else unset GOARM || true; fi
    "$GO_BIN" build -trimpath -buildvcs=false \
      -tags "$SINGBOX_TAGS" \
      -ldflags='-s -w -buildid= -checklinkname=0 -R=16384' \
      -o "$target" ./cmd/sing-box
  )
  chmod 755 "$target"
  test -s "$target"
}

# SINGBOX_ABIS (space-separated) narrows the build, e.g. SINGBOX_ABIS=arm64-v8a; default is all.
want_abi() {
  [[ -z "${SINGBOX_ABIS:-}" ]] && return 0
  local abi
  for abi in $SINGBOX_ABIS; do [[ "$abi" == "$1" ]] && return 0; done
  return 1
}

# if/then, not `want_abi && build_one`: a function in a && list runs with errexit
# disabled, which would swallow a failed go build and carry on to chmod.
if want_abi arm64-v8a; then build_one arm64-v8a arm64; fi
if want_abi armeabi-v7a; then build_one armeabi-v7a arm 7; fi
if want_abi x86_64; then build_one x86_64 amd64; fi
if want_abi x86; then build_one x86 386; fi

sha256sum "$OUTPUT_DIR"/*/libsingbox.so
