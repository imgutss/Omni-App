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
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * Item 14: update every subscription in one go (bounded parallelism, per-subscription report)
 * and list the nodes that would carry traffic without real protection. Updating goes through
 * the same [AngConfigManager.updateConfigViaSub] the rest of the app uses — no second importer —
 * and the safety scan reads the stored profiles through [OmniNodeSafety].
 */
class OmniSubsActivity : BaseComponentActivity() {
    @Composable
    override fun ScreenContent() {
        OmniSubsScreen(onBack = { finish() })
    }
}

private enum class OmniSubUpdateState { IDLE, RUNNING, OK, FAILED, SKIPPED }

private data class OmniSubRow(
    val guid: String,
    val name: String,
    val host: String,
    val enabled: Boolean,
    val insecureUrl: Boolean,
    val profileCount: Int,
    val lastUpdated: Long,
    val state: OmniSubUpdateState = OmniSubUpdateState.IDLE,
    val updatedProfiles: Int = 0,
)

private data class OmniUnsafeRow(
    val guid: String,
    val name: String,
    val type: String,
    val verdict: OmniNodeVerdict,
    val selected: Boolean,
)

@Composable
fun OmniSubsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var subs by remember { mutableStateOf<List<OmniSubRow>>(emptyList()) }
    var unsafe by remember { mutableStateOf<List<OmniUnsafeRow>>(emptyList()) }
    var totalProfiles by remember { mutableStateOf(0) }
    var updating by remember { mutableStateOf(false) }
    var summary by remember { mutableStateOf<String?>(null) }

    suspend fun reload() {
        val loaded = withContext(Dispatchers.IO) { loadSubsAndSafety() }
        subs = loaded.first
        unsafe = loaded.second
        totalProfiles = loaded.third
    }

    LaunchedEffect(Unit) { reload() }

    fun updateAll() {
        if (updating || subs.isEmpty()) return
        updating = true
        summary = null
        subs = subs.map { it.copy(state = OmniSubUpdateState.RUNNING, updatedProfiles = 0) }
        scope.launch {
            try {
                val results = withContext(Dispatchers.IO) {
                    val stored = MmkvManager.decodeSubscriptions()
                        .filter { it.subscription.url.isNotBlank() }
                    // Together, but bounded: three panels at a time is fast without stampeding
                    // the store or the network the way an unbounded fan-out would.
                    val gate = Semaphore(3)
                    coroutineScope {
                        stored.map { subscription ->
                            async {
                                gate.withPermit {
                                    subscription.guid to runCatching {
                                        AngConfigManager.updateConfigViaSub(subscription)
                                    }.getOrElse { SubscriptionUpdateResult(failureCount = 1) }
                                }
                            }
                        }.awaitAll()
                    }
                }
                var ok = 0
                var failed = 0
                var skipped = 0
                var profiles = 0
                val byGuid = results.toMap()
                subs = subs.map { row ->
                    val result = byGuid[row.guid]
                    when {
                        result == null -> row.copy(state = OmniSubUpdateState.SKIPPED)
                            .also { skipped++ }
                        result.successCount > 0 -> row.copy(
                            state = OmniSubUpdateState.OK,
                            updatedProfiles = result.configCount,
                        ).also { ok++; profiles += result.configCount }
                        result.skipCount > 0 -> row.copy(state = OmniSubUpdateState.SKIPPED)
                            .also { skipped++ }
                        else -> row.copy(state = OmniSubUpdateState.FAILED)
                            .also { failed++ }
                    }
                }
                summary = context.getString(R.string.omni_subs_summary, ok, failed, skipped, profiles)
                if (profiles > 0) {
                    MessageHelper.sendMsg2UI(context, AppConfig.MSG_SERVERS_CHANGED, "")
                }
                // Counts and the safety list may have changed under the update; read them anew,
                // keeping each row's just-reported result.
                val reported = subs.associateBy { it.guid }
                reload()
                subs = subs.map { row ->
                    reported[row.guid]?.let {
                        row.copy(state = it.state, updatedProfiles = it.updatedProfiles)
                    } ?: row
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                summary = error.message ?: error.javaClass.simpleName
            } finally {
                updating = false
            }
        }
    }

    Scaffold(topBar = { AppTopBar(title = stringResource(R.string.title_omni_subs), onBackClick = onBack) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(stringResource(R.string.omni_subs_subtitle), style = MaterialTheme.typography.bodyLarge)
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { updateAll() }, enabled = !updating && subs.isNotEmpty()) {
                        Text(stringResource(if (updating) R.string.omni_subs_updating else R.string.omni_subs_update_all))
                    }
                    if (updating) CircularProgressIndicator()
                }
            }
            summary?.let { item { Text(it, color = MaterialTheme.colorScheme.primary) } }
            if (subs.isEmpty()) {
                item { Text(stringResource(R.string.omni_subs_none)) }
            }
            items(subs, key = { it.guid }) { row ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(row.name, fontWeight = FontWeight.Bold)
                        if (row.host.isNotBlank()) {
                            Text(
                                row.host,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            stringResource(
                                R.string.omni_subs_row,
                                row.profileCount,
                                if (row.lastUpdated > 0L) {
                                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                        .format(Date(row.lastUpdated))
                                } else {
                                    stringResource(R.string.omni_subs_never)
                                },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (row.insecureUrl) {
                            Text(
                                stringResource(R.string.omni_subs_insecure_url),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        when (row.state) {
                            OmniSubUpdateState.RUNNING ->
                                Text(stringResource(R.string.omni_subs_result_running))
                            OmniSubUpdateState.OK -> Text(
                                stringResource(R.string.omni_subs_result_ok, row.updatedProfiles),
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold,
                            )
                            OmniSubUpdateState.FAILED -> Text(
                                stringResource(R.string.omni_subs_result_failed),
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Bold,
                            )
                            OmniSubUpdateState.SKIPPED ->
                                Text(stringResource(R.string.omni_subs_result_skipped))
                            OmniSubUpdateState.IDLE -> Unit
                        }
                    }
                }
            }
            item {
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.omni_nodes_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text(
                    if (unsafe.isEmpty()) {
                        stringResource(R.string.omni_nodes_none, totalProfiles)
                    } else {
                        stringResource(R.string.omni_nodes_count, unsafe.size, totalProfiles)
                    }
                )
                if (unsafe.any { it.selected }) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.omni_nodes_selected_unsafe),
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            items(unsafe, key = { it.guid }) { row ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "${row.name} · ${row.type}",
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                stringResource(
                                    if (row.verdict.risk == OmniNodeRisk.HIGH) {
                                        R.string.omni_node_risk_high
                                    } else {
                                        R.string.omni_node_risk_warn
                                    }
                                ),
                                color = if (row.verdict.risk == OmniNodeRisk.HIGH) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        row.verdict.issues.forEach { issue ->
                            Text(
                                "• " + stringResource(
                                    when (issue) {
                                        OmniNodeIssue.ALLOW_INSECURE -> R.string.omni_node_issue_allow_insecure
                                        OmniNodeIssue.NO_TRANSPORT_SECURITY -> R.string.omni_node_issue_no_transport
                                        OmniNodeIssue.NO_ENCRYPTION -> R.string.omni_node_issue_no_encryption
                                        OmniNodeIssue.PLAINTEXT_PROXY -> R.string.omni_node_issue_plaintext_proxy
                                        OmniNodeIssue.REALITY_WITHOUT_KEY -> R.string.omni_node_issue_reality_key
                                        OmniNodeIssue.TLS_IP_WITHOUT_SNI -> R.string.omni_node_issue_tls_ip_sni
                                    }
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Subscriptions (host only — a subscription URL can carry a token) plus the safety scan. */
private suspend fun loadSubsAndSafety(): Triple<List<OmniSubRow>, List<OmniUnsafeRow>, Int> {
    val stored = MmkvManager.decodeSubscriptions()
        .filter { it.subscription.url.isNotBlank() }
    val rows = stored.map { entry ->
        OmniSubRow(
            guid = entry.guid,
            name = entry.subscription.remarks.ifBlank { entry.guid },
            host = runCatching { java.net.URI(entry.subscription.url).host }.getOrNull().orEmpty(),
            enabled = entry.subscription.enabled,
            insecureUrl = entry.subscription.allowInsecureUrl ||
                !entry.subscription.url.startsWith("https://", ignoreCase = true),
            profileCount = MmkvManager.decodeServerList(entry.guid).size,
            lastUpdated = entry.subscription.lastUpdated,
        )
    }
    val selected = MmkvManager.getSelectServer()
    val profiles = OmniProfileCatalogRepository().loadSubscriptions()
        .flatMap { it.profiles }
        .distinctBy { it.guid }
    val unsafe = profiles.mapNotNull { entry ->
        val profile = entry.profile
        val verdict = OmniNodeSafety.inspect(
            OmniNodeFields(
                configType = profile.configType.name,
                server = profile.server,
                security = profile.security,
                method = profile.method,
                insecure = profile.insecure,
                pinnedCA256 = profile.pinnedCA256,
                publicKey = profile.publicKey,
                sni = profile.sni,
            )
        )
        if (!verdict.unsafe) {
            null
        } else {
            OmniUnsafeRow(
                guid = entry.guid,
                name = profile.remarks.ifBlank { profile.configType.name },
                type = profile.configType.name,
                verdict = verdict,
                selected = entry.guid == selected,
            )
        }
    }.sortedWith(
        compareBy<OmniUnsafeRow> { if (it.verdict.risk == OmniNodeRisk.HIGH) 0 else 1 }
            .thenBy { it.name.lowercase() }
    )
    return Triple(rows, unsafe, profiles.size)
}
