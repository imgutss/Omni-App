package com.v2ray.ang.omni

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
import com.v2ray.ang.ui.mobile.compose.OmniTextField as OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.Locale

/**
 * Item 11: the Checker. Exit IP + location, ping, download/upload speed, a DNS-leak measurement
 * and check-host.net — all real requests. The path is decided by evidence, not by hope: if the
 * local proxy actually carries a request, checks run through it and say so; otherwise they run
 * direct from this app (which its own TUN excludes) and say that instead.
 */
class OmniCheckerActivity : BaseComponentActivity() {
    @Composable
    override fun ScreenContent() {
        OmniCheckerScreen(onBack = { finish() })
    }
}

private data class OmniCheckerSection(val id: String, val title: String, val lines: List<String>)

@Composable
fun OmniCheckerScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var pathViaProxy by remember { mutableStateOf<Boolean?>(null) }
    var sections by remember { mutableStateOf<List<OmniCheckerSection>>(emptyList()) }
    var hostInput by remember { mutableStateOf("") }
    var checkNodes by remember { mutableStateOf<List<OmniCheckerProbe.CheckHostNode>>(emptyList()) }
    var checkRunning by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun putSection(id: String, title: String, lines: List<String>) {
        sections = sections.filterNot { it.id == id } + OmniCheckerSection(id, title, lines)
    }

    fun failureLine(error: Exception): String =
        context.getString(R.string.omni_checker_failed, error.message ?: error.javaClass.simpleName)

    /** The client the checks run on, with the path proven before anything is measured. */
    suspend fun provenClient(): Pair<OkHttpClient, Boolean> {
        val viaProxy = OmniServiceState.isRunning(context) && OmniServiceState.proxyCarriesTraffic()
        pathViaProxy = viaProxy
        val client = if (viaProxy) {
            OmniServiceState.proxyClient(timeoutMs = 30_000L) ?: OmniServiceState.directClient(30_000L)
        } else {
            OmniServiceState.directClient(timeoutMs = 30_000L)
        }
        return client to viaProxy
    }

    fun runChecks() {
        if (running) return
        running = true
        sections = emptyList()
        job = scope.launch {
            try {
                val (client, _) = provenClient()

                var exitCountry = ""
                try {
                    val url = MmkvManager.decodeSettingsString(AppConfig.PREF_IP_API_URL)
                        .takeIf { !it.isNullOrBlank() } ?: AppConfig.IP_API_URL
                    val exit = OmniCheckerProbe.exitInfo(client, url)
                    exitCountry = exit.country
                    if (hostInput.isBlank()) hostInput = exit.ip
                    putSection(
                        "exit",
                        context.getString(R.string.omni_checker_exit),
                        listOfNotNull(
                            exit.ip,
                            listOf(exit.city, exit.region, exit.country)
                                .filter { it.isNotBlank() }.joinToString(", ").takeIf { it.isNotBlank() },
                            listOf(exit.isp, exit.asn)
                                .filter { it.isNotBlank() }.joinToString(" · ").takeIf { it.isNotBlank() },
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    putSection("exit", context.getString(R.string.omni_checker_exit), listOf(failureLine(error)))
                }

                try {
                    val ping = OmniCheckerProbe.ping(client)
                    putSection(
                        "ping",
                        context.getString(R.string.omni_checker_ping),
                        listOf(
                            if (ping.samplesMs.isEmpty()) {
                                failureLine(Exception("0/${ping.failures} answered"))
                            } else {
                                context.getString(
                                    R.string.omni_checker_ping_result,
                                    ping.bestMs ?: 0L,
                                    ping.medianMs ?: 0L,
                                    ping.jitterMs,
                                    ping.samplesMs.size,
                                    ping.samplesMs.size + ping.failures,
                                )
                            }
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    putSection("ping", context.getString(R.string.omni_checker_ping), listOf(failureLine(error)))
                }

                val speedLines = mutableListOf<String>()
                try {
                    val download = OmniCheckerProbe.download(client)
                    speedLines += context.getString(
                        R.string.omni_checker_download,
                        "%.1f".format(Locale.US, download.megabitsPerSecond),
                        "%.1f".format(Locale.US, download.bytes / 1_000_000.0),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    speedLines += failureLine(error)
                }
                try {
                    val upload = OmniCheckerProbe.upload(client)
                    speedLines += context.getString(
                        R.string.omni_checker_upload,
                        "%.1f".format(Locale.US, upload.megabitsPerSecond),
                        "%.1f".format(Locale.US, upload.bytes / 1_000_000.0),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    speedLines += failureLine(error)
                }
                putSection("speed", context.getString(R.string.omni_checker_speed), speedLines)

                val dnsLines = mutableListOf<String>()
                val systemDns = OmniCheckerProbe.systemDnsServers(context)
                dnsLines += if (systemDns.isEmpty()) {
                    context.getString(R.string.omni_checker_system_dns_none)
                } else {
                    context.getString(R.string.omni_checker_system_dns, systemDns.joinToString(", "))
                }
                try {
                    val resolvers = OmniCheckerProbe.dnsLeak(client)
                    if (resolvers.isEmpty()) {
                        dnsLines += context.getString(R.string.omni_checker_dns_none)
                    } else {
                        resolvers.forEach { resolver ->
                            dnsLines += context.getString(
                                R.string.omni_checker_dns_resolver,
                                resolver.ip,
                                resolver.country,
                                resolver.isp,
                            ).trim()
                        }
                        val mismatch = exitCountry.isNotBlank() && resolvers.any {
                            it.country.isNotBlank() &&
                                !it.country.equals(exitCountry, ignoreCase = true) &&
                                !exitCountry.contains(it.country, ignoreCase = true)
                        }
                        if (mismatch) dnsLines += context.getString(R.string.omni_checker_dns_mismatch)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    dnsLines += failureLine(error)
                }
                dnsLines += context.getString(R.string.omni_checker_dns_note)
                putSection("dns", context.getString(R.string.omni_checker_dns), dnsLines)
            } finally {
                running = false
            }
        }
    }

    fun runCheckHost(http: Boolean) {
        val host = hostInput.trim()
        if (host.isEmpty() || checkRunning) return
        checkRunning = true
        checkNodes = emptyList()
        scope.launch {
            try {
                val (client, _) = provenClient()
                OmniCheckerProbe.checkHost(client, host, http) { nodes -> checkNodes = nodes }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                checkNodes = listOf(
                    OmniCheckerProbe.CheckHostNode(
                        node = "check-host.net",
                        location = "",
                        lines = listOf(failureLine(error)),
                        finished = true,
                    )
                )
            } finally {
                checkRunning = false
            }
        }
    }

    Scaffold(topBar = { AppTopBar(title = stringResource(R.string.title_omni_checker), onBackClick = onBack) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(stringResource(R.string.omni_checker_subtitle), style = MaterialTheme.typography.bodyLarge)
                pathViaProxy?.let { viaProxy ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(
                            if (viaProxy) R.string.omni_checker_path_proxy else R.string.omni_checker_path_direct
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { runChecks() }, enabled = !running) {
                        Text(stringResource(if (running) R.string.omni_checker_running else R.string.omni_checker_run))
                    }
                    if (running) CircularProgressIndicator()
                }
            }
            items(sections, key = { it.id }) { section ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(section.title, fontWeight = FontWeight.Bold)
                        section.lines.forEach { line ->
                            Text(line, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.omni_checker_checkhost), fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = hostInput,
                        onValueChange = { hostInput = it },
                        label = { Text(stringResource(R.string.omni_checker_host_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(
                            onClick = { runCheckHost(http = false) },
                            enabled = !checkRunning && hostInput.isNotBlank(),
                        ) { Text(stringResource(R.string.omni_checker_check_ping)) }
                        OutlinedButton(
                            onClick = { runCheckHost(http = true) },
                            enabled = !checkRunning && hostInput.isNotBlank(),
                        ) { Text(stringResource(R.string.omni_checker_check_http)) }
                        if (checkRunning) CircularProgressIndicator()
                    }
                }
            }
            items(checkNodes, key = { it.node }) { node ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (node.location.isBlank()) node.node else "${node.node} — ${node.location}",
                            fontWeight = FontWeight.Bold,
                        )
                        if (!node.finished) {
                            Text(stringResource(R.string.omni_checker_node_pending))
                        } else {
                            node.lines.forEach { line ->
                                Text(line, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }
    }
}
