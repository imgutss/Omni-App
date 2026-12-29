package com.v2ray.ang.omni.engines

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.v2ray.ang.R
import kotlinx.coroutines.launch

/**
 * The free engines, each dialled for real and each held to the same rule:
 * candidates prove traffic before anything is called connected, and the
 * status line names the stage that failed when one does.
 *
 * Opera discovers its own proxies; Lantern brings its servers through its
 * official backend; Geph runs its official client on the user's free
 * account; ByeDPI desyncs locally with no server at all.
 */
/** Each free engine's own page, opened from its own Omni Hub card. */
enum class FreeEngineSection { OPERA, LANTERN, GEPH, BYEDPI }

class FreeEnginesActivity : EngineActivity() {
    @Composable
    override fun ScreenContent() {
        FreeEnginesScreen(
            section = null,
            onBack = { finish() },
            onConnect = { guid, mode -> connect(guid, mode) },
        )
    }
}

class OperaActivity : EngineActivity() {
    @Composable
    override fun ScreenContent() {
        FreeEnginesScreen(FreeEngineSection.OPERA, { finish() }) { guid, mode -> connect(guid, mode) }
    }
}

class LanternActivity : EngineActivity() {
    @Composable
    override fun ScreenContent() {
        FreeEnginesScreen(FreeEngineSection.LANTERN, { finish() }) { guid, mode -> connect(guid, mode) }
    }
}

class GephActivity : EngineActivity() {
    @Composable
    override fun ScreenContent() {
        FreeEnginesScreen(FreeEngineSection.GEPH, { finish() }) { guid, mode -> connect(guid, mode) }
    }
}

class ByeDpiActivity : EngineActivity() {
    @Composable
    override fun ScreenContent() {
        FreeEnginesScreen(FreeEngineSection.BYEDPI, { finish() }) { guid, mode -> connect(guid, mode) }
    }
}

@Composable
private fun FreeEnginesScreen(
    section: FreeEngineSection?,
    onBack: () -> Unit,
    onConnect: (String, String?) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var gephSecret by remember { mutableStateOf("") }
    var gephUsername by remember { mutableStateOf("") }
    var gephPassword by remember { mutableStateOf("") }

    // After the service starts, traffic through the tunnel is the only
    // "connected" this screen says.
    suspend fun proveConnected(
        name: String,
        host: String,
        timeoutMs: Long = 90_000L,
    ): Boolean {
        return when (val proof = EngineProof.awaitTraffic(context, timeoutMs)) {
            is EngineProof.Result.Proven -> {
                status = proof.exit?.let { exit ->
                    context.getString(
                        R.string.omni_free_connected,
                        name,
                        "${exit.ip} (${exit.country})",
                    )
                } ?: context.getString(R.string.omni_free_connected, name, host)
                true
            }
            EngineProof.Result.Unprovable -> {
                status = context.getString(R.string.omni_free_failed, "local proxy off; traffic unprovable")
                false
            }
            EngineProof.Result.TimedOut -> {
                // The daemon's own start-failure reason when it gave one;
                // the generic timeout line only when it truly said nothing.
                status = context.getString(
                    R.string.omni_free_failed,
                    EngineProof.lastFailure?.takeIf { it.isNotBlank() }
                        ?: "no traffic through the tunnel in ${timeoutMs / 1000}s",
                )
                false
            }
        }
    }

    fun fail(error: Exception) {
        status = context.getString(
            R.string.omni_free_failed,
            EngineNet.describe(error),
        )
    }

    fun run(name: String, host: String, block: suspend () -> String) {
        busy = true
        status = context.getString(R.string.omni_free_working)
        scope.launch {
            try {
                val guid = block()
                onConnect(guid, null)
                proveConnected(name, host)
            } catch (error: Exception) {
                fail(error)
            } finally {
                busy = false
            }
        }
    }

    EngineScreen(
        title = stringResource(
            when (section) {
                FreeEngineSection.OPERA -> R.string.title_omni_free_engines
                FreeEngineSection.LANTERN -> R.string.omni_lantern_title
                FreeEngineSection.GEPH -> R.string.omni_geph_title
                FreeEngineSection.BYEDPI -> R.string.omni_byedpi_title
                null -> R.string.title_omni_free_engines
            }
        ),
        onBack = onBack,
    ) {
        if (section == null || section == FreeEngineSection.OPERA) EngineCard {
            EngineNote(stringResource(R.string.omni_opera_title))
            EngineNote(stringResource(R.string.omni_opera_note))
            OperaEngine.regions.forEach { (code, name) ->
                EngineButton("$name ($code)", enabled = !busy) {
                    busy = true
                    status = context.getString(R.string.omni_free_working)
                    scope.launch {
                        try {
                            val (guid, upstream) = OperaEngine.connectProfile(code, context)
                            onConnect(guid, EngineBridgeService.MODE_OPERA)
                            proveConnected("Opera $code", upstream.host)
                        } catch (error: Exception) {
                            fail(error)
                        } finally {
                            busy = false
                        }
                    }
                }
            }
            EngineOutlinedButton(stringResource(R.string.omni_free_stop_bridge), enabled = !busy) {
                EngineBridgeService.stop(context, EngineBridgeService.MODE_OPERA)
            }
        }

        if (section == null || section == FreeEngineSection.LANTERN) EngineCard {
            EngineNote(stringResource(R.string.omni_lantern_title))
            EngineNote(stringResource(R.string.omni_lantern_note))
            EngineButton(stringResource(R.string.omni_lantern_connect), enabled = !busy) {
                run("Lantern", "lantern.io") { FreeEngineProfiles.saveLantern() }
            }
        }

        if (section == null || section == FreeEngineSection.GEPH) EngineCard {
            EngineNote(stringResource(R.string.omni_geph_title))
            EngineNote(stringResource(R.string.omni_geph_note))
            // The account code is the primary credential: Geph closed the
            // username/password route server-side for secret accounts.
            EngineField(
                gephSecret, { gephSecret = it },
                stringResource(R.string.omni_geph_secret),
            )
            EngineNote(stringResource(R.string.omni_geph_secret_hint))
            EngineNote(stringResource(R.string.omni_geph_advanced_warning))
            EngineField(
                gephUsername, { gephUsername = it },
                stringResource(R.string.omni_geph_username),
            )
            EngineField(
                gephPassword, { gephPassword = it },
                stringResource(R.string.omni_geph_password), password = true,
            )
            EngineButton(
                stringResource(R.string.omni_geph_connect),
                enabled = !busy && (gephSecret.isNotBlank() ||
                    (gephUsername.isNotBlank() && gephPassword.isNotBlank())),
            ) {
                if (gephSecret.isNotBlank()) {
                    val secret = FreeEngineProfiles.normalizeGephSecret(gephSecret)
                    if (secret == null) {
                        status = context.getString(
                            R.string.omni_free_failed,
                            context.getString(R.string.omni_geph_secret_invalid),
                        )
                    } else {
                        run("Geph", "geph.io") { FreeEngineProfiles.saveGephSecret(secret) }
                    }
                } else {
                    run("Geph", "geph.io") {
                        FreeEngineProfiles.saveGeph(gephUsername.trim(), gephPassword)
                    }
                }
            }
        }

        if (section == null || section == FreeEngineSection.BYEDPI) EngineCard {
            EngineNote(stringResource(R.string.omni_byedpi_title))
            EngineNote(stringResource(R.string.omni_byedpi_note))
            FreeEngineProfiles.BYEDPI_PRESETS.forEach { (label, args) ->
                EngineButton(label, enabled = !busy) {
                    run("ByeDPI", "127.0.0.1") { FreeEngineProfiles.saveByedpi(args) }
                }
            }
        }

        EngineStatus(status)
    }
}
