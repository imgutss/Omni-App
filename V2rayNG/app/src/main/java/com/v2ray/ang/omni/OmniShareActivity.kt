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
import com.v2ray.ang.ui.mobile.compose.OmniCard as Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Item 12: Share on LAN + bypass .ir domains, on the mechanisms the app already has.
 *
 * Sharing flips the existing `PREF_PROXY_SHARING` setting — CoreConfigManager already drops the
 * loopback bind on the SOCKS inbound (and its HTTP twin) when it is on — and shows the real LAN
 * addresses and ports another device should dial. The .ir switch toggles the stored routing
 * rule itself, so this screen and the Routing screen can never disagree. Either change is
 * applied to a running service by restarting it, and the screen says which happened.
 */
class OmniShareActivity : BaseComponentActivity() {
    @Composable
    override fun ScreenContent() {
        OmniShareScreen(onBack = { finish() })
    }
}

@Composable
fun OmniShareScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sharing by remember { mutableStateOf(MmkvManager.decodeSettingsBool(AppConfig.PREF_PROXY_SHARING, false)) }
    var irBypass by remember { mutableStateOf(false) }
    var addresses by remember { mutableStateOf<List<String>>(emptyList()) }
    var socksPort by remember { mutableStateOf(SettingsManager.getSocksPort()) }
    var httpPort by remember { mutableStateOf(SettingsManager.getHttpPort()) }
    var message by remember { mutableStateOf<String?>(null) }
    val hasAuth = SettingsManager.getSocksUsername() != null && SettingsManager.getSocksPassword() != null
    val dynamicPort = MmkvManager.decodeSettingsBool(AppConfig.PREF_DYNAMIC_SOCKS_PORT, false)

    LaunchedEffect(Unit) {
        addresses = withContext(Dispatchers.IO) { OmniLanShare.lanAddresses() }
        irBypass = OmniLanShare.irBypassEnabled(MmkvManager.decodeRoutingRulesets().orEmpty())
        socksPort = SettingsManager.getSocksPort()
        httpPort = SettingsManager.getHttpPort()
    }

    /** Restarts a running daemon so a bind/routing change takes effect now; honest either way. */
    fun applyToService(extraNote: String?) {
        scope.launch {
            val restarted = if (OmniServiceState.isRunning(context)) {
                LauncherManager.restartService(context)
                true
            } else {
                false
            }
            // A restart with a dynamic port picks a new one; show the port that is now true.
            socksPort = SettingsManager.getSocksPort()
            httpPort = SettingsManager.getHttpPort()
            val base = context.getString(
                if (restarted) R.string.omni_share_applied_restart else R.string.omni_share_applied_next_start
            )
            message = listOfNotNull(extraNote, base).joinToString(" ")
        }
    }

    fun onSharingChanged(enabled: Boolean) {
        sharing = enabled
        MmkvManager.encodeSettings(AppConfig.PREF_PROXY_SHARING, enabled)
        var note: String? = null
        if (enabled && !SettingsManager.isLocalProxyKept()) {
            // Sharing binds the local proxy; with it configured away there is nothing to share.
            MmkvManager.encodeSettings(AppConfig.PREF_ENABLE_LOCAL_PROXY, true)
            note = context.getString(R.string.omni_share_local_proxy_enabled)
        }
        applyToService(note)
    }

    fun onIrBypassChanged(enabled: Boolean) {
        irBypass = enabled
        val stored = SettingsManager.changeRoutingRulesets {
            val current = MmkvManager.decodeRoutingRulesets().orEmpty()
            MmkvManager.encodeRoutingRulesets(
                OmniLanShare.withIrBypass(current, enabled).toMutableList()
            )
        }
        if (!stored) {
            irBypass = OmniLanShare.irBypassEnabled(MmkvManager.decodeRoutingRulesets().orEmpty())
        }
        applyToService(null)
    }

    Scaffold(topBar = { AppTopBar(title = stringResource(R.string.title_omni_share), onBackClick = onBack) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(stringResource(R.string.omni_share_subtitle), style = MaterialTheme.typography.bodyLarge)
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.omni_share_enable),
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(checked = sharing, onCheckedChange = { onSharingChanged(it) })
                        }
                        Text(
                            stringResource(R.string.omni_share_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            stringResource(if (hasAuth) R.string.omni_share_auth_on else R.string.omni_share_auth_off),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (dynamicPort) {
                            Text(
                                stringResource(R.string.omni_share_dynamic_port),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            stringResource(R.string.omni_share_needs_service),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (addresses.isEmpty()) {
                item { Text(stringResource(R.string.omni_share_no_lan)) }
            } else {
                items(addresses, key = { it }) { address ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                stringResource(R.string.omni_share_socks, address, socksPort),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                stringResource(R.string.omni_share_http, address, httpPort),
                                fontFamily = FontFamily.Monospace,
                            )
                            if (!sharing) {
                                Text(
                                    stringResource(R.string.omni_share_needs_service),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.omni_ir_bypass),
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(checked = irBypass, onCheckedChange = { onIrBypassChanged(it) })
                        }
                        Text(
                            stringResource(R.string.omni_ir_bypass_summary),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            message?.let {
                item {
                    Spacer(Modifier.height(4.dp))
                    Text(it, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}
