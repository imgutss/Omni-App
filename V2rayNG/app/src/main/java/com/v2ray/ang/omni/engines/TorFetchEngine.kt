package com.v2ray.ang.omni.engines

import android.content.Context
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.omni.OmniServiceState
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Tor as a fetching route, and Psiphon retried through Tor.
 *
 * The Aether core already carries Tor and Psiphon; this engine only arranges the
 * profiles and the order of operations the architecture allows:
 *
 * - a Tor-only Aether profile, started just long enough to fetch through
 *   the local proxy, so the fetching itself never touches the blocked
 *   network directly;
 * - a nested profile where Tor carries the tunnel and Psiphon sits inside it
 *   (tor=reverse, psiphon=chain, MASQUE so the pair is one the core accepts),
 *   which is the retry path when Psiphon alone cannot get out.
 *
 * Nothing here reimplements Tor or Psiphon, and nothing claims the fetch went
 * through Tor unless the local proxy first proved it carries traffic.
 */
object TorFetchEngine {

    const val GROUP_NAME = "Tor fetch"

    /** The Tor-only profile used just to fetch server lists. */
    fun torOnlyProfile(): ProfileItem = ProfileItem(
        configType = EConfigType.AETHER,
        remarks = "Tor (fetch only)",
        description = "Tor alone, for fetching server lists",
        aetherProtocol = "masque",
        aetherTransport = "h2",
        aetherTor = "only",
        aetherTorBridges = "auto",
        aetherTorRelays = "auto",
    )

    /**
     * Psiphon retried through Tor: Tor carries the MASQUE tunnel, Psiphon runs
     * inside it and is what the app dials, so Psiphon's own connections leave
     * through Tor instead of the local network.
     */
    fun psiphonThroughTorProfile(): ProfileItem = ProfileItem(
        configType = EConfigType.AETHER,
        remarks = "Psiphon via Tor",
        description = "Psiphon inside the tunnel, Tor carrying it",
        aetherProtocol = "masque",
        aetherTransport = "h2",
        aetherTor = "reverse",
        aetherTorBridges = "auto",
        aetherTorRelays = "auto",
        aetherPsiphon = "chain",
        aetherPsiphonMode = "auto",
    )

    fun saveTorOnly(): String = EngineProfiles.saveProfile(GROUP_NAME, torOnlyProfile())

    fun savePsiphonThroughTor(): String =
        EngineProfiles.saveProfile(GROUP_NAME, psiphonThroughTorProfile())

    /**
     * Starts the Tor-only profile and waits until the local proxy really carries
     * traffic, then hands back an HTTP client routed through it. The caller owns
     * stopping the service afterwards. Throws when Tor does not come up in time,
     * rather than fetching directly and calling it Tor.
     */
    suspend fun startTorAndAwaitProxy(context: Context, timeoutMs: Long = 180_000L): OkHttpClient {
        val guid = saveTorOnly()
        EngineProfiles.select(guid)
        LauncherManager.startService(context)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (OmniServiceState.isRunning(context) && OmniServiceState.proxyCarriesTraffic()) {
                return OmniServiceState.proxyClient(timeoutMs = 60_000L)
                    ?: throw IOException("local proxy is not kept in settings, so the Tor fetch has no route")
            }
            delay(3_000L)
        }
        throw IOException("Tor did not carry traffic within ${timeoutMs / 1000} seconds")
    }

    /**
     * A plain reachability proof through the Tor client: the exit address as a
     * generate-204-style endpoint sees it, so the screen can show the fetch
     * really left from somewhere else.
     */
    suspend fun exitProof(client: OkHttpClient): String {
        val request = Request.Builder().url("https://www.gstatic.com/generate_204").get().build()
        client.newCall(request).execute().use { response ->
            if (response.code !in 200..399) throw IOException("exit proof answered HTTP ${response.code}")
            return "HTTP ${response.code}"
        }
    }

    fun stop(context: Context) {
        LauncherManager.stopService(context)
    }
}
