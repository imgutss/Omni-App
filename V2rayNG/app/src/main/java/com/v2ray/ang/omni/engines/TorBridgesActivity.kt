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
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.omni.OmniServiceState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Automatic Tor bridges: fetch obfs4/WebTunnel/Snowflake lines from the Tor
 * Project's moat API and public collectors, live-test them from this
 * network, keep the reachable ones, and either write them into the existing
 * Tor profiles or connect Tor alone through them. A source that cannot be
 * reached is named with its error, and bridges can always be pasted by hand.
 */
class TorBridgesActivity : EngineActivity() {
    @Composable
    override fun ScreenContent() {
        TorBridgesScreen(onBack = { finish() }, onConnect = { guid -> connect(guid) })
    }
}

@Composable
private fun TorBridgesScreen(onBack: () -> Unit, onConnect: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var sourceLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var kept by remember { mutableStateOf(TorBridgesEngine.storedLines()) }
    var keptDetail by remember { mutableStateOf<List<String>>(emptyList()) }
    var manual by remember { mutableStateOf(TorBridgesEngine.manualLines().joinToString("\n")) }
    var torProfileNames by remember {
        mutableStateOf(TorBridgesEngine.torProfiles().map { it.second })
    }

    fun fail(error: Exception) {
        status = context.getString(
            R.string.omni_bridges_failed,
            error.message ?: error.javaClass.simpleName,
        )
    }

    EngineScreen(title = stringResource(R.string.title_omni_tor_bridges), onBack = onBack) {
        EngineCard {
            EngineNote(stringResource(R.string.omni_bridges_note))
            if (kept.isNotEmpty()) {
                EngineNote(context.getString(R.string.omni_bridges_stored, kept.size))
            }
            EngineButton(
                stringResource(R.string.omni_bridges_fetch_test),
                enabled = !busy,
            ) {
                busy = true
                status = context.getString(R.string.omni_bridges_fetching)
                sourceLines = emptyList()
                scope.launch {
                    try {
                        val report = TorBridgesEngine.fetchAll()
                        sourceLines = report.sources.map { source ->
                            if (source.error == null) {
                                context.getString(
                                    R.string.omni_bridges_source_ok,
                                    source.name,
                                    source.lines,
                                )
                            } else {
                                context.getString(
                                    R.string.omni_bridges_source_failed,
                                    source.name,
                                    source.error,
                                )
                            }
                        }
                        if (report.candidates.isEmpty()) {
                            status = context.getString(R.string.omni_bridges_none)
                            return@launch
                        }
                        val tested = TorBridgesEngine.testAll(report.candidates) { done, total ->
                            status = context.getString(
                                R.string.omni_bridges_testing,
                                done,
                                total,
                            )
                        }
                        val lines = TorBridgesEngine.pickLines(tested)
                        if (lines.isNotEmpty()) {
                            kept = lines
                            TorBridgesEngine.saveLines(lines)
                        }
                        keptDetail = tested
                            .filter { it.bridge.line in lines }
                            .map { item ->
                                val latency = item.latencyMs?.let { " · $it ms" }.orEmpty()
                                "${item.bridge.transport} ${item.bridge.host.orEmpty()}$latency"
                            }
                        status = context.getString(
                            R.string.omni_bridges_summary,
                            tested.size,
                            tested.count { it.reachable },
                            lines.size,
                        )
                    } catch (error: Exception) {
                        fail(error)
                    } finally {
                        busy = false
                    }
                }
            }
            sourceLines.forEach { EngineNote(it) }
            if (keptDetail.isNotEmpty()) {
                EngineNote(stringResource(R.string.omni_bridges_kept_title))
                keptDetail.forEach { EngineNote(it) }
            }
            EngineButton(
                context.getString(R.string.omni_bridges_apply, torProfileNames.size),
                enabled = !busy && kept.isNotEmpty() && torProfileNames.isNotEmpty(),
            ) {
                try {
                    val report = TorBridgesEngine.applyToTorProfiles(kept)
                    torProfileNames = TorBridgesEngine.torProfiles().map { it.second }
                    status = buildString {
                        append(
                            context.getString(
                                R.string.omni_bridges_applied,
                                report.appliedTo.joinToString(", "),
                            )
                        )
                        if (report.skipped.isNotEmpty()) {
                            append('\n')
                            append(
                                context.getString(
                                    R.string.omni_bridges_skipped,
                                    report.skipped.joinToString(", "),
                                )
                            )
                        }
                        append('\n')
                        append(context.getString(R.string.omni_bridges_reconnect_note))
                    }
                } catch (error: Exception) {
                    fail(error)
                }
            }
            if (torProfileNames.isEmpty()) {
                EngineNote(stringResource(R.string.omni_bridges_no_tor_profile))
            } else {
                EngineNote(torProfileNames.joinToString(", "))
            }
            EngineButton(
                stringResource(R.string.omni_bridges_connect),
                enabled = !busy && kept.isNotEmpty(),
            ) {
                busy = true
                scope.launch {
                    try {
                        val guid = TorBridgesEngine.saveTorProfile(kept)
                        check(guid.isNotBlank()) { "profile could not be stored" }
                        torProfileNames = TorBridgesEngine.torProfiles().map { it.second }
                        if (OmniServiceState.isRunning(context)) {
                            LauncherManager.stopService(context)
                            var waits = 0
                            while (waits < 20 && OmniServiceState.isRunning(context)) {
                                delay(500L)
                                waits++
                            }
                        }
                        onConnect(guid)
                        status = when (
                            val result = EngineProof.awaitTraffic(context, 300_000L) { left ->
                                status = context.getString(R.string.omni_bridges_waiting, left)
                            }
                        ) {
                            is EngineProof.Result.Proven -> result.exit?.let { exit ->
                                context.getString(
                                    R.string.omni_bridges_connected,
                                    "${exit.ip} (${exit.country})",
                                )
                            } ?: context.getString(R.string.omni_bridges_connected_no_exit)
                            EngineProof.Result.Unprovable ->
                                context.getString(R.string.omni_bridges_unprovable)
                            EngineProof.Result.TimedOut ->
                                context.getString(R.string.omni_bridges_timeout)
                        }
                    } catch (error: Exception) {
                        fail(error)
                    } finally {
                        busy = false
                    }
                }
            }
            EngineOutlinedButton(stringResource(R.string.omni_bridges_stop), enabled = !busy) {
                LauncherManager.stopService(context)
                status = context.getString(R.string.omni_bridges_stopped)
            }
            EngineStatus(status)
        }
        EngineCard {
            EngineNote(stringResource(R.string.omni_bridges_manual_title))
            EngineNote(stringResource(R.string.omni_bridges_manual_hint))
            EngineField(
                manual,
                { manual = it },
                stringResource(R.string.omni_bridges_manual_title),
                singleLine = false,
                minLines = 4,
            )
            EngineButton(
                stringResource(R.string.omni_bridges_manual_save),
                enabled = !busy && manual.isNotBlank(),
            ) {
                val bridges = TorBridgesEngine.saveManual(manual)
                if (bridges.isEmpty()) {
                    status = context.getString(R.string.omni_bridges_manual_invalid)
                } else {
                    kept = bridges.map { it.line }
                    keptDetail = bridges.map { "${it.transport} ${it.host.orEmpty()}" }
                    status = context.getString(R.string.omni_bridges_manual_saved, bridges.size)
                }
            }
        }
    }
}
