// Omni Lantern sidecar: runs Lantern's official radiance backend in SOCKS
// mode and connects to Lantern's own free servers. The app spawns this as
// liblantern.so and dials the loopback SOCKS port it opens; traffic proof
// stays with the app, this process only carries it.
//
// Built with the `novpn` tag (see compile-engines.sh): radiance then opens
// a loopback SOCKS inbound on RADIANCE_SOCKS_ADDRESS instead of a TUN
// device. Without that tag nothing listens on the SOCKS port and every
// connection dies — the 1.0.6 failure.
package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/getlantern/radiance/backend"
)

func stage(format string, args ...any) {
	fmt.Fprintf(os.Stderr, "lantern: "+format+"\n", args...)
}

// persistentDataDir keeps Lantern's identity, fetched config and server
// cache across runs. The app hands us a per-session temp dir; identity
// stored there is wiped on every stop, so each start re-registered from
// zero and re-fetched everything on a censored network. Derive a stable
// sibling of the session dir instead: <cache>/omni-engines/lantern.
func persistentDataDir(sessionDir string) string {
	if sessionDir == "" || sessionDir == "." {
		if home, err := os.UserHomeDir(); err == nil && home != "" {
			return filepath.Join(home, "omni-engines", "lantern")
		}
		return "omni-lantern-data"
	}
	// sessionDir is <cache>/quic-sessions/<uuid>; walk up two levels.
	cacheDir := filepath.Dir(filepath.Dir(sessionDir))
	return filepath.Join(cacheDir, "omni-engines", "lantern")
}

// stableDeviceID returns the same device id on every run. On Android
// radiance expects the host to supply one; a fresh id each start looks
// like a new device to Lantern's config service.
func stableDeviceID(dataDir string) string {
	path := filepath.Join(dataDir, "device-id")
	if raw, err := os.ReadFile(path); err == nil {
		if id := strings.TrimSpace(string(raw)); id != "" {
			return id
		}
	}
	buf := make([]byte, 16)
	if _, err := rand.Read(buf); err != nil {
		return ""
	}
	id := hex.EncodeToString(buf)
	_ = os.WriteFile(path, []byte(id), 0o600)
	return id
}

func main() {
	socks := os.Getenv("OMNI_LANTERN_SOCKS")
	if socks == "" {
		socks = "127.0.0.1:18003"
	}
	dataDir := persistentDataDir(os.Getenv("OMNI_LANTERN_DATA"))
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		stage("data dir: %v", err)
		os.Exit(1)
	}
	env := map[string]string{
		"RADIANCE_SOCKS_ADDRESS": socks,
		"RADIANCE_LOG_TO_STDOUT": "true",
	}
	if country := os.Getenv("OMNI_LANTERN_COUNTRY"); country != "" {
		env["RADIANCE_COUNTRY"] = country
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()
	stage("starting backend, socks %s", socks)
	be, err := backend.NewLocalBackend(ctx, backend.Options{
		DataDir:      dataDir,
		LogDir:       dataDir,
		Locale:       "en",
		LogLevel:     "info",
		DeviceID:     stableDeviceID(dataDir),
		EnvOverrides: env,
	})
	if err != nil {
		stage("backend: %v", err)
		os.Exit(1)
	}
	defer be.Close()
	be.Start()
	// The app gives the sidecar a 90s warm-up budget before it stops the
	// session, so retries must fit inside it: three attempts, not six
	// 90-second ones the app would kill mid-flight. ConnectVPN itself
	// waits for the fetched server config.
	deadline := time.Now().Add(80 * time.Second)
	var lastErr error
	for attempt := 1; attempt <= 3; attempt++ {
		remaining := time.Until(deadline)
		if remaining <= 0 {
			break
		}
		stage("connect attempt %d", attempt)
		cctx, cancel := context.WithTimeout(ctx, remaining)
		lastErr = be.ConnectVPN(cctx, "")
		cancel()
		if lastErr == nil {
			break
		}
		stage("connect attempt %d failed: %v", attempt, lastErr)
		select {
		case <-ctx.Done():
			return
		case <-time.After(3 * time.Second):
		}
	}
	if lastErr != nil {
		stage("connect: %v", lastErr)
		os.Exit(1)
	}
	stage("connected, socks on %s", socks)
	<-ctx.Done()
	stage("stopping")
}
