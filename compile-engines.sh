#!/usr/bin/env bash
# Builds the free-engine sidecar clients as native libraries the app spawns,
# each opening a loopback SOCKS port Xray dials:
#
#   libmieru.so    official mieru client (enfein/mieru, GPL-3.0)
#   libbyedpi.so   ciadpi DPI desync proxy (hufrea/byedpi, MIT)
#   libolcrtc.so   olcRTC TCP-over-WebRTC client (ghostlane-project/olcrtc)
#   libgeph.so     official geph5 client (geph-official/geph5, MPL-2.0)
#   liblantern.so  Lantern's official radiance backend in SOCKS mode, through
#                  the small wrapper in lantern-sidecar/ (getlantern/radiance)
#
# Go clients are built for android/arm64 with 16-KiB segment alignment,
# CGO-free except Lantern: radiance's Android dependencies (osversion's
# system-property read, outline-sdk's cgo CNAME lookup) only exist in a
# cgo build, so liblantern.so is built CGO_ENABLED=1 with the NDK clang,
# the way radiance's own android-test.sh builds it. GOOS=android matters:
# a linux build has no /etc/resolv.conf on
# the phone, so Go's pure resolver falls back to 127.0.0.1:53 and every
# hostname lookup dies; radiance also reads runtime.GOOS to decide it is on
# Android (device id, platform paths). ciadpi and geph5-client are built for
# Android with the NDK. Only arm64-v8a is produced; other ABIs report the
# engine unsupported.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUTPUT_DIR="${1:-$ROOT_DIR/V2rayNG/app/libs/arm64-v8a}"
WORK_DIR="${ENGINES_WORK_DIR:-$ROOT_DIR/third_party/engines}"
GO_BIN="${GO:-go}"
mkdir -p "$OUTPUT_DIR" "$WORK_DIR"

fetch() { # name repo commit
  local dir="$WORK_DIR/$1"
  if [[ ! -d "$dir/.git" ]]; then
    git clone --quiet "$2" "$dir"
  fi
  git -C "$dir" fetch --quiet origin "$3" || true
  git -C "$dir" checkout --quiet "$3"
}

apply_patches() { # workdir patchdir — idempotent: already-applied is fine,
  # a patch that neither applies nor reverse-applies fails the build
  # instead of silently shipping unpatched code.
  local dir="$1" patchdir="$2" p
  for p in "$patchdir"/*.patch; do
    [[ -e "$p" ]] || continue
    if git -C "$dir" apply --check "$p" 2>/dev/null; then
      git -C "$dir" apply "$p"
      echo "applied patch: $p"
    elif git -C "$dir" apply --reverse --check "$p" 2>/dev/null; then
      echo "patch already applied: $p"
    else
      echo "patch does not apply (upstream moved?): $p" >&2
      exit 1
    fi
  done
}

go_build() { # dir package output tags
  # -checklinkname=0: olcRTC's anet dependency (Android interface
  # enumeration) linknames net.zoneCache, which Go >= 1.23 refuses
  # without it ("invalid reference to net.zoneCache" at link time).
  (cd "$1" && CGO_ENABLED=0 GOOS=android GOARCH=arm64 GOTOOLCHAIN=auto \
    "$GO_BIN" build -tags "$4" -trimpath \
    -ldflags='-s -w -buildid= -R=16384 -checklinkname=0' -o "$3" "$2")
  chmod 755 "$3"
}

go_build_cgo() { # dir package output tags
  if [[ -z "${NDK_HOME:-}" ]]; then
    echo "Android NDK: NDK_HOME not found. please set env \$NDK_HOME" >&2
    exit 1
  fi
  local ndk_bin="$NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
  # -static-libstdc++: the cgo link otherwise NEEDs libc++_shared.so,
  # which Android does not ship and the APK does not carry, so the
  # spawned sidecar would die in the linker before main.
  (cd "$1" && CGO_ENABLED=1 GOOS=android GOARCH=arm64 GOTOOLCHAIN=auto \
    CC="$ndk_bin/aarch64-linux-android29-clang" \
    CXX="$ndk_bin/aarch64-linux-android29-clang++" \
    "$GO_BIN" build -tags "$4" -trimpath \
    -ldflags='-s -w -buildid= -R=16384 -checklinkname=0 -extldflags=-static-libstdc++' \
    -o "$3" "$2")
  chmod 755 "$3"
}

# Lantern (radiance + Omni wrapper)
fetch radiance https://github.com/getlantern/radiance.git 12674b8132c03399555954910413d87444220487
# Omni patches (see patches/lantern/): without 0001 the sidecar dies on
# Android with "netlink socket in Android is banned" — radiance forces
# AutoDetectInterface=true and, with no platform interface registered,
# sing-box builds a netlink monitor Android forbids for apps.
apply_patches "$WORK_DIR/radiance" "$ROOT_DIR/patches/lantern"
mkdir -p "$WORK_DIR/radiance/cmd/omni-lantern"
cp "$ROOT_DIR/lantern-sidecar/main.go" "$WORK_DIR/radiance/cmd/omni-lantern/main.go"
# novpn is the tag that makes radiance open a loopback SOCKS inbound
# (vpn/boxoptions_novpn.go, RADIANCE_SOCKS_ADDRESS) instead of a TUN device
# this sidecar cannot own. Without it the process runs but nothing ever
# listens on the SOCKS port Xray dials — the 1.0.6 Lantern failure. Tag set
# matches radiance's own tester build (README: novpn + sing-box features).
go_build_cgo "$WORK_DIR/radiance" ./cmd/omni-lantern "$OUTPUT_DIR/liblantern.so" \
  "novpn,with_gvisor,with_quic,with_dhcp,with_wireguard,with_utls,with_acme,with_clash_api"

# ByeDPI (C, NDK)
if [[ -z "${NDK_HOME:-}" ]]; then
  echo "Android NDK: NDK_HOME not found. please set env \$NDK_HOME" >&2
  exit 1
fi
NDK_BIN="$NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
fetch byedpi https://github.com/hufrea/byedpi.git 856cc4872f99b0b8d314c27210b21eac0aa40a20
(cd "$WORK_DIR/byedpi" && "$NDK_BIN/aarch64-linux-android29-clang" \
  -D_DEFAULT_SOURCE -I. -std=c99 -O2 -Wall -Wno-unused \
  -Wl,-z,max-page-size=16384 \
  -o "$OUTPUT_DIR/libbyedpi.so" \
  packets.c main.c conev.c proxy.c desync.c mpool.c extend.c)
chmod 755 "$OUTPUT_DIR/libbyedpi.so"

# Geph (Rust, NDK linker)
fetch geph5 https://github.com/geph-official/geph5.git 36d4053f051e3a3d9f462e387f8d879ced88cb2a
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_BIN/aarch64-linux-android29-clang"
export CC_aarch64_linux_android="$NDK_BIN/aarch64-linux-android29-clang"
export CXX_aarch64_linux_android="$NDK_BIN/aarch64-linux-android29-clang++"
export AR_aarch64_linux_android="$NDK_BIN/llvm-ar"
export RANLIB_aarch64_linux_android="$NDK_BIN/llvm-ranlib"
(cd "$WORK_DIR/geph5" && cargo build --release --target aarch64-linux-android \
  -p geph5-client --bin geph5-client)
cp "$WORK_DIR/geph5/target/aarch64-linux-android/release/geph5-client" \
  "$OUTPUT_DIR/libgeph.so"
chmod 755 "$OUTPUT_DIR/libgeph.so"


ls -la "$OUTPUT_DIR"/libbyedpi.so "$OUTPUT_DIR"/libgeph.so "$OUTPUT_DIR"/liblantern.so
