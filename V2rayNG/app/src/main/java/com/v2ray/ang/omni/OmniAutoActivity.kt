package com.v2ray.ang.omni

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import com.v2ray.ang.ui.mobile.compose.OmniButton as Button
import com.v2ray.ang.ui.mobile.compose.OmniCard as Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import com.v2ray.ang.ui.mobile.compose.OmniOutlinedButton as OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.dto.RealPingResult
import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.extension.serializable
import com.v2ray.ang.firefox.FirefoxBridge
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Item 9: Omni Auto. One tap tests every candidate at once through the existing real-ping test
 * service (Aether profiles, the Firefox account row and user profiles are all ordinary rows in
 * the same store, so one round covers every engine), connects the fastest through the existing
 * daemon, then watches it: a start failure or repeated dead probes move to the next candidate.
 * The watcher lives with this screen; leaving the screen stops the watching, not the tunnel.
 */
class OmniAutoActivity : BaseComponentActivity() {
    @Composable
    override fun ScreenContent() {
        OmniAutoScreen(onBack = { finish() })
    }
}

private enum class OmniAutoPhase { IDLE, TESTING, CONNECTING, WATCHING }

@Composable
fun OmniAutoScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var candidates by remember { mutableStateOf<List<OmniAutoCandidate>>(emptyList()) }
    var phase by remember { mutableStateOf(OmniAutoPhase.IDLE) }
    var message by remember { mutableStateOf<String?>(null) }
    var currentGuid by remember { mutableStateOf<String?>(null) }
    var hasFirefoxRow by remember { mutableStateOf(true) }
    var autoJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) { loadAutoCandidates() }
        candidates = loaded.first
        hasFirefoxRow = loaded.second
        currentGuid = MmkvManager.getSelectServer()
    }

    fun stopAuto(disconnect: Boolean) {
        autoJob?.cancel()
        autoJob = null
        phase = OmniAutoPhase.IDLE
        if (disconnect) {
            LauncherManager.stopService(context)
            message = context.getString(R.string.omni_auto_stopped_disconnected)
        } else {
            message = context.getString(R.string.omni_auto_stopped)
        }
    }

    suspend fun connectCandidate(candidate: OmniAutoCandidate): Boolean {
        phase = OmniAutoPhase.CONNECTING
        message = context.getString(R.string.omni_auto_connecting, candidate.name)
        val alreadyRunning = OmniServiceState.isRunning(context)
        val outcome = OmniServiceState.awaitStart(context, OmniAutoLogic.CONNECT_TIMEOUT_MS) {
            if (alreadyRunning) {
                // The daemon reloads with whatever the store says is selected.
                MmkvManager.setSelectServer(candidate.guid)
                LauncherManager.restartService(context)
            } else {
                LauncherManager.startService(context, candidate.guid)
            }
        }
        if (outcome !is OmniServiceState.StartOutcome.Success) return false
        currentGuid = candidate.guid
        // A daemon that says "started" but carries nothing is a failed candidate, not a win.
        if (SettingsManager.isLocalProxyKept()) {
            repeat(3) { attempt ->
                if (OmniServiceState.proxyCarriesTraffic()) return true
                if (attempt < 2) delay(3_000L)
            }
            return false
        }
        return OmniServiceState.isRunning(context)
    }

    fun startAuto() {
        if (autoJob?.isActive == true) return
        if (candidates.isEmpty()) {
            message = context.getString(R.string.omni_auto_no_candidates)
            return
        }
        autoJob = scope.launch {
            try {
                phase = OmniAutoPhase.TESTING
                message = context.getString(R.string.omni_auto_testing, candidates.size)
                candidates = candidates.map {
                    it.copy(state = OmniAutoCandidateState.TESTING, delayMs = null, jitterMs = 0L)
                }
                runAutoTestRound(context, candidates.map { it.guid }) { result ->
                    candidates = OmniAutoLogic.withResult(
                        candidates, result.guid, result.delayMillis, result.jitterMillis,
                    )
                    val tested = candidates.count {
                        it.state == OmniAutoCandidateState.OK || it.state == OmniAutoCandidateState.FAILED
                    }
                    message = context.getString(R.string.omni_auto_tested, tested, candidates.size)
                }
                // Whatever the test service never answered for counts as no answer, not as fast.
                candidates = candidates.map {
                    if (it.state == OmniAutoCandidateState.TESTING) {
                        it.copy(state = OmniAutoCandidateState.FAILED, delayMs = -1L)
                    } else {
                        it
                    }
                }
                if (OmniAutoLogic.fastest(candidates) == null) {
                    phase = OmniAutoPhase.IDLE
                    message = context.getString(R.string.omni_auto_none_answered)
                    return@launch
                }

                val tried = mutableSetOf<String>()
                while (true) {
                    val next = OmniAutoLogic.nextAfter(candidates, tried)
                    if (next == null) {
                        // Bench empty: stop the dead tunnel instead of leaving a black hole up.
                        LauncherManager.stopService(context)
                        phase = OmniAutoPhase.IDLE
                        message = context.getString(R.string.omni_auto_all_failed)
                        return@launch
                    }
                    tried += next.guid
                    if (!connectCandidate(next)) {
                        candidates = candidates.map {
                            if (it.guid == next.guid) {
                                it.copy(state = OmniAutoCandidateState.FAILED)
                            } else {
                                it
                            }
                        }
                        continue
                    }
                    phase = OmniAutoPhase.WATCHING
                    message = context.getString(
                        R.string.omni_auto_connected, next.name, next.delayMs ?: 0L,
                    )
                    // Watch until this candidate drops, then fall over to the next one.
                    var failures = 0
                    var dropped = false
                    while (!dropped) {
                        delay(OmniAutoLogic.HEALTH_INTERVAL_MS)
                        val alive = OmniServiceState.isRunning(context) &&
                            (!SettingsManager.isLocalProxyKept() || OmniServiceState.proxyCarriesTraffic())
                        failures = if (alive) 0 else failures + 1
                        if (OmniAutoLogic.shouldFailOver(failures)) dropped = true
                    }
                    candidates = candidates.map {
                        if (it.guid == next.guid) it.copy(state = OmniAutoCandidateState.FAILED) else it
                    }
                    val following = OmniAutoLogic.nextAfter(candidates, tried)
                    if (following != null) {
                        message = context.getString(
                            R.string.omni_auto_failover, next.name, following.name,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                phase = OmniAutoPhase.IDLE
                message = error.message ?: error.javaClass.simpleName
            }
        }
    }

    val vpnPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startAuto()
        } else {
            message = context.getString(R.string.omni_auto_vpn_permission)
        }
    }

    fun onStartClicked() {
        if (SettingsManager.isVpnMode() && !SettingsManager.isRootMode()) {
            val prepare = VpnService.prepare(context)
            if (prepare != null) {
                vpnPermission.launch(prepare)
                return
            }
        }
        startAuto()
    }

    val running = phase != OmniAutoPhase.IDLE
    Scaffold(topBar = { AppTopBar(title = stringResource(R.string.title_omni_auto), onBackClick = onBack) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(stringResource(R.string.omni_auto_subtitle), style = MaterialTheme.typography.bodyLarge)
                if (!hasFirefoxRow) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.omni_auto_no_firefox),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!running) {
                        Button(onClick = { onStartClicked() }, enabled = candidates.isNotEmpty()) {
                            Text(stringResource(R.string.omni_auto_start))
                        }
                    } else {
                        Button(onClick = { stopAuto(disconnect = false) }) {
                            Text(stringResource(R.string.omni_auto_stop))
                        }
                        OutlinedButton(onClick = { stopAuto(disconnect = true) }) {
                            Text(stringResource(R.string.omni_auto_disconnect_too))
                        }
                    }
                    if (phase == OmniAutoPhase.TESTING || phase == OmniAutoPhase.CONNECTING) {
                        CircularProgressIndicator()
                    }
                }
            }
            message?.let { item { Text(it, color = MaterialTheme.colorScheme.primary) } }
            if (candidates.isEmpty()) {
                item { Text(stringResource(R.string.omni_auto_no_candidates)) }
            }
            items(OmniAutoLogic.rank(candidates), key = { it.guid }) { candidate ->
                Card(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(candidate.name, fontWeight = FontWeight.Bold)
                            Text(
                                candidate.engine +
                                    if (candidate.guid == currentGuid) {
                                        " · " + stringResource(R.string.omni_auto_current)
                                    } else {
                                        ""
                                    },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            when (candidate.state) {
                                OmniAutoCandidateState.OK ->
                                    stringResource(R.string.omni_auto_ms, candidate.delayMs ?: 0L)
                                OmniAutoCandidateState.FAILED ->
                                    stringResource(R.string.omni_auto_failed)
                                else -> stringResource(R.string.omni_auto_untested)
                            },
                            color = when (candidate.state) {
                                OmniAutoCandidateState.OK -> MaterialTheme.colorScheme.primary
                                OmniAutoCandidateState.FAILED -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }
    }
}

/** Every stored profile as an Auto candidate, plus whether a Firefox row exists at all. */
private suspend fun loadAutoCandidates(): Pair<List<OmniAutoCandidate>, Boolean> {
    val firefoxGuid = FirefoxBridge.firefoxGuid()
    val profiles = OmniProfileCatalogRepository().loadSubscriptions()
        .flatMap { it.profiles }
        .distinctBy { it.guid }
    val candidates = profiles.map { entry ->
        OmniAutoCandidate(
            guid = entry.guid,
            name = entry.profile.remarks.ifBlank { entry.profile.configType.name },
            engine = OmniAutoLogic.engineLabel(entry.profile.configType, entry.guid == firefoxGuid),
        )
    }
    return candidates to (firefoxGuid != null)
}

/**
 * One round of the existing real-ping test service over [guids], streaming each result to
 * [onResult] as it lands. Ends on the service's finish broadcast, when every guid answered,
 * or after [OmniAutoLogic.TEST_TIMEOUT_MS] with whatever arrived by then.
 */
private suspend fun runAutoTestRound(
    context: Context,
    guids: List<String>,
    onResult: (RealPingResult) -> Unit,
) {
    val app = context.applicationContext
    val requestId = "omni-auto-${UUID.randomUUID()}"
    withTimeoutOrNull(OmniAutoLogic.TEST_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            val answered = mutableSetOf<String>()
            var finished = false
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context?, intent: Intent?) {
                    val safeIntent = intent ?: return
                    if (safeIntent.getStringExtra(MessageHelper.EXTRA_REQUEST_ID) != requestId) return
                    when (safeIntent.getIntExtra("key", 0)) {
                        AppConfig.MSG_MEASURE_CONFIG_SUCCESS -> {
                            val result = safeIntent.serializable<RealPingResult>("content") ?: return
                            answered += result.guid
                            onResult(result)
                            if (answered.size >= guids.size) finish()
                        }
                        AppConfig.MSG_MEASURE_CONFIG_FINISH,
                        AppConfig.MSG_MEASURE_CONFIG_CANCEL -> finish()
                    }
                }

                private fun finish() {
                    if (finished) return
                    finished = true
                    runCatching { app.unregisterReceiver(this) }
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
            ContextCompat.registerReceiver(
                app,
                receiver,
                IntentFilter(AppConfig.BROADCAST_ACTION_ACTIVITY),
                Utils.receiverFlags(),
            )
            continuation.invokeOnCancellation {
                runCatching { app.unregisterReceiver(receiver) }
                MessageHelper.sendMsg2TestService(
                    app, TestServiceMessage(key = AppConfig.MSG_MEASURE_CONFIG_CANCEL), requestId,
                )
            }
            MessageHelper.sendMsg2TestService(
                app,
                TestServiceMessage(
                    key = AppConfig.MSG_MEASURE_CONFIG_START,
                    serverGuids = guids,
                ),
                requestId,
            )
        }
    }
}
