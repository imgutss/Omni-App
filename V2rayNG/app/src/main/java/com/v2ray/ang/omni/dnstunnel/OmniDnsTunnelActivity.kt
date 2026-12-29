package com.v2ray.ang.omni.dnstunnel

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.v2ray.ang.R
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.extension.toast
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.mobile.base.HelperBaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.OmniButton
import com.v2ray.ang.ui.mobile.compose.OmniCard
import com.v2ray.ang.ui.mobile.compose.OmniOutlinedButton
import com.v2ray.ang.ui.mobile.compose.OmniTextField
import com.v2ray.ang.util.QRCodeDecoder
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The unified «DNS tunnel» page (layers 2–9 of the DNS upgrade map):
 * every engine, simple domain+key connect, resolver discovery, engine
 * race with traffic proof, link/QR profiles, watchdog and the one-command
 * server installer. Technical fields live under «Advanced».
 */
class OmniDnsTunnelActivity : HelperBaseComponentActivity() {

    private var pendingStartGuid: String? = null
    private val vpnPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            pendingStartGuid?.let { LauncherManager.startService(this, it) }
        }
        pendingStartGuid = null
    }

    /** Starts the tunnel, asking for VPN permission first when needed. */
    fun connect(guid: String) {
        if (!SettingsManager.isVpnMode()) {
            LauncherManager.startService(this, guid)
            return
        }
        val intent: Intent? = VpnService.prepare(this)
        if (intent == null) {
            LauncherManager.startService(this, guid)
        } else {
            pendingStartGuid = guid
            vpnPermission.launch(intent)
        }
    }

    fun scanQr(onResult: (String?) -> Unit) = launchQRCodeScanner(onResult)

    @Composable
    override fun ScreenContent() {
        OmniDnsTunnelScreen(
            activity = this,
            onBack = { finish() },
        )
    }
}

private data class SavedProfile(val guid: String, val profile: ProfileItem, val engine: DnsTunnelEngine)

@Composable
private fun OmniDnsTunnelScreen(activity: OmniDnsTunnelActivity, onBack: () -> Unit) {
    val context = LocalContext.current
    var engine by remember { mutableStateOf(DnsTunnelEngine.MASTERDNS) }
    var domain by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(DnsTunnelMode.BALANCED) }
    var showAdvanced by remember { mutableStateOf(false) }
    var resolversText by remember { mutableStateOf("") }
    var sshEnabled by remember { mutableStateOf(false) }
    var sshUser by remember { mutableStateOf("") }
    var sshPass by remember { mutableStateOf("") }
    var sshHost by remember { mutableStateOf("127.0.0.1") }
    var message by remember { mutableStateOf<String?>(null) }
    var savedProfiles by remember { mutableStateOf(loadSavedProfiles()) }
    var selectedGuid by remember { mutableStateOf(MmkvManager.getSelectServer()) }
    val discovered = remember { mutableStateListOf<DiscoveredResolver>() }
    var discovering by remember { mutableStateOf(false) }
    var remembered by remember { mutableStateOf(DnsResolverDiscovery.remembered(context)) }
    val raceResults = remember { mutableStateListOf<DnsTunnelRaceResult>() }
    var racing by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var shareProfile by remember { mutableStateOf<SavedProfile?>(null) }
    var proving by remember { mutableStateOf(false) }
    val proveResults = remember { mutableStateListOf<DnsTunnelRaceResult>() }
    var watchdogOn by remember { mutableStateOf(DnsTunnelWatchdog.isEnabled()) }
    val watchdogState by DnsTunnelWatchdog.state.collectAsState()

    fun refreshProfiles() {
        savedProfiles = loadSavedProfiles()
        selectedGuid = MmkvManager.getSelectServer()
    }

    fun buildFromForm(): ProfileItem? = DnsTunnelProfiles.build(
        DnsTunnelSimpleInput(
            engine = engine,
            domain = domain,
            key = key,
            resolvers = resolversText.lines().map { it.trim() }.filter { it.isNotEmpty() },
            mode = mode,
            sshUsername = if (sshEnabled) sshUser else "",
            sshPassword = sshPass,
            sshHost = sshHost,
        ),
    )

    fun save(connectAfter: Boolean) {
        val profile = buildFromForm()
        if (profile == null) {
            message = context.getString(R.string.omni_dns_tunnel_invalid)
            return
        }
        val guid = MmkvManager.encodeServerConfig("", profile)
        MmkvManager.setSelectServer(guid)
        message = context.getString(R.string.omni_dns_tunnel_saved)
        refreshProfiles()
        if (connectAfter) activity.connect(guid)
    }

    LaunchedEffect(Unit) { refreshProfiles() }

    Scaffold(topBar = { AppTopBar(title = stringResource(R.string.omni_dns_tunnel_title), onBackClick = onBack) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().consumeWindowInsets(padding).imePadding(),
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                SectionCard {
                    Text(stringResource(R.string.omni_dns_tunnel_subtitle), style = MaterialTheme.typography.bodyMedium)
                    val selected = savedProfiles.firstOrNull { it.guid == selectedGuid }
                    Text(
                        text = if (selected == null) {
                            stringResource(R.string.omni_dns_tunnel_no_profile)
                        } else {
                            stringResource(
                                R.string.omni_dns_tunnel_selected,
                                selected.profile.remarks,
                                selected.engine.displayName,
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OmniButton(
                            onClick = {
                                selected?.let { activity.connect(it.guid) }
                            },
                            enabled = selected != null,
                        ) { Text(stringResource(R.string.omni_dns_tunnel_quick)) }
                        OmniOutlinedButton(
                            onClick = {
                                LauncherManager.stopService(context)
                            },
                        ) { Text(stringResource(R.string.omni_dns_tunnel_disconnect)) }
                    }
                    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }

            item {
                SectionCard {
                    Text(stringResource(R.string.omni_dns_tunnel_simple), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.omni_dns_tunnel_engine), style = MaterialTheme.typography.labelLarge)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(DnsTunnelEngine.entries) { candidate ->
                            FilterChip(
                                selected = engine == candidate,
                                onClick = { engine = candidate },
                                label = { Text(candidate.displayName) },
                            )
                        }
                    }
                    Text(
                        text = stringResource(
                            R.string.omni_dns_tunnel_capabilities,
                            engine.transports.joinToString("/"),
                            yesNo(engine.multiResolver),
                            yesNo(engine.packetDuplication),
                            yesNo(engine.autoMtu),
                            yesNo(engine.sshChain),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OmniTextField(
                        value = domain, onValueChange = { domain = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.omni_dns_tunnel_domain)) },
                    )
                    when (engine.keyKind) {
                        null -> Text(
                            stringResource(R.string.omni_dns_tunnel_key_none),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        else -> OmniTextField(
                            value = key, onValueChange = { key = it },
                            modifier = Modifier.fillMaxWidth(), singleLine = true,
                            label = {
                                Text(
                                    stringResource(
                                        when (engine.keyKind) {
                                            DnsTunnelEngine.KeyKind.SHARED_SECRET -> R.string.omni_dns_tunnel_key_shared
                                            DnsTunnelEngine.KeyKind.NOISE_PUBLIC_KEY -> R.string.omni_dns_tunnel_key_noise
                                            else -> R.string.omni_dns_tunnel_key_soar
                                        },
                                    ),
                                )
                            },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = mode == DnsTunnelMode.FAST,
                            onClick = { mode = DnsTunnelMode.FAST },
                            label = { Text(stringResource(R.string.omni_dns_tunnel_mode_fast)) },
                        )
                        FilterChip(
                            selected = mode == DnsTunnelMode.BALANCED,
                            onClick = { mode = DnsTunnelMode.BALANCED },
                            label = { Text(stringResource(R.string.omni_dns_tunnel_mode_balanced)) },
                        )
                        FilterChip(
                            selected = mode == DnsTunnelMode.STEALTH,
                            onClick = { mode = DnsTunnelMode.STEALTH },
                            label = { Text(stringResource(R.string.omni_dns_tunnel_mode_stealth)) },
                        )
                    }
                    if (mode == DnsTunnelMode.STEALTH) {
                        Text(
                            stringResource(R.string.omni_dns_tunnel_stealth_note),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.omni_dns_tunnel_advanced))
                        Switch(checked = showAdvanced, onCheckedChange = { showAdvanced = it })
                    }
                    if (showAdvanced) {
                        OmniTextField(
                            value = resolversText, onValueChange = { resolversText = it },
                            modifier = Modifier.fillMaxWidth(), minLines = 2,
                            label = { Text(stringResource(R.string.omni_dns_tunnel_resolvers)) },
                        )
                        if (engine.sshChain) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(stringResource(R.string.omni_dns_tunnel_ssh))
                                Switch(checked = sshEnabled, onCheckedChange = { sshEnabled = it })
                            }
                            if (sshEnabled) {
                                OmniTextField(
                                    value = sshUser, onValueChange = { sshUser = it },
                                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                                    label = { Text(stringResource(R.string.omni_dns_tunnel_ssh_user)) },
                                )
                                OmniTextField(
                                    value = sshPass, onValueChange = { sshPass = it },
                                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                                    label = { Text(stringResource(R.string.omni_dns_tunnel_ssh_pass)) },
                                )
                                OmniTextField(
                                    value = sshHost, onValueChange = { sshHost = it },
                                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                                    label = { Text(stringResource(R.string.omni_dns_tunnel_ssh_host)) },
                                )
                            }
                        } else {
                            Text(
                                stringResource(R.string.omni_dns_tunnel_ssh_unsupported),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OmniButton(onClick = { save(connectAfter = true) }) {
                            Text(stringResource(R.string.omni_dns_tunnel_save_connect))
                        }
                        OmniOutlinedButton(onClick = { save(connectAfter = false) }) {
                            Text(stringResource(R.string.omni_dns_tunnel_save))
                        }
                    }
                }
            }

            item {
                SectionCard {
                    Text(stringResource(R.string.omni_dns_tunnel_discovery), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.omni_dns_tunnel_discovery_hint), style = MaterialTheme.typography.bodySmall)
                    if (remembered.isNotEmpty()) {
                        Text(
                            stringResource(R.string.omni_dns_tunnel_remembered, remembered.joinToString(", ")),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OmniButton(
                            onClick = {
                                discovering = true
                                discovered.clear()
                                activity.lifecycleScope.launch {
                                    val results = DnsResolverDiscovery.discover(context) { result ->
                                        activity.lifecycleScope.launch(Dispatchers.Main) {
                                            discovered.removeAll { it.endpoint == result.endpoint }
                                            discovered.add(result)
                                        }
                                    }
                                    DnsResolverDiscovery.remember(context, results)
                                    withContext(Dispatchers.Main) {
                                        discovered.clear()
                                        discovered.addAll(results)
                                        remembered = DnsResolverDiscovery.remembered(context)
                                        discovering = false
                                    }
                                }
                            },
                            enabled = !discovering,
                        ) {
                            Text(
                                stringResource(
                                    if (discovering) R.string.omni_dns_tunnel_discovering
                                    else R.string.omni_dns_tunnel_discover_run,
                                ),
                            )
                        }
                        if (discovering) CircularProgressIndicator(Modifier.size(24.dp))
                    }
                    val healthy = discovered.filter { it.healthy && it.transport == ResolverTransport.UDP }
                    // Merely-healthy resolvers are never auto-selected: only
                    // the proving scan below puts resolvers into the form.
                    val proveBase = savedProfiles.firstOrNull { it.guid == selectedGuid }
                        ?: savedProfiles.firstOrNull()
                    if (proveBase != null && healthy.isNotEmpty()) {
                        OmniButton(
                            onClick = {
                                proving = true
                                proveResults.clear()
                                activity.lifecycleScope.launch {
                                    val results = DnsTunnelProver.proveResolvers(
                                        context,
                                        proveBase.profile,
                                        healthy.map { it.endpoint },
                                    ) { result ->
                                        activity.lifecycleScope.launch(Dispatchers.Main) {
                                            proveResults.add(result)
                                        }
                                    }
                                    withContext(Dispatchers.Main) {
                                        proveResults.clear()
                                        proveResults.addAll(results)
                                        proving = false
                                        val proven = DnsTunnelProver.provenEndpoints(results)
                                        message = if (proven.isEmpty()) {
                                            context.getString(R.string.omni_dns_tunnel_prove_none)
                                        } else {
                                            resolversText = proven.joinToString("\n")
                                            showAdvanced = true
                                            context.getString(
                                                R.string.omni_dns_tunnel_prove_done,
                                                proven.size,
                                            )
                                        }
                                    }
                                }
                            },
                            enabled = !proving,
                        ) {
                            Text(
                                stringResource(
                                    if (proving) R.string.omni_dns_tunnel_proving
                                    else R.string.omni_dns_tunnel_prove_run,
                                ),
                            )
                        }
                    }
                    proveResults.forEach { result ->
                        Text(
                            text = buildString {
                                append(result.resolvers.joinToString(", "))
                                if (result.proven) {
                                    append(" · ").append(context.getString(R.string.omni_dns_tunnel_proven))
                                    append(" · ").append(result.medianMs ?: -1).append(" ms")
                                    result.exitIp?.let { append(" · ").append(it) }
                                } else {
                                    append(" · ").append(result.error ?: "")
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    discovered.take(20).forEach { resolver ->
                        Text(
                            text = buildString {
                                append(resolver.endpoint)
                                append(" · ").append(resolver.transport.name)
                                when {
                                    resolver.nxdomainHijack -> append(" · ")
                                        .append(context.getString(R.string.omni_dns_tunnel_hijack))
                                    !resolver.answered -> append(" · ")
                                        .append(context.getString(R.string.omni_dns_tunnel_no_answer))
                                    else -> {
                                        append(" · ").append(resolver.medianRttMs ?: -1).append(" ms")
                                        if (resolver.edns) append(" · EDNS")
                                        append(" · ").append(resolver.maxAnswerBytes).append(" B")
                                        if (resolver.healthy) append(" · ")
                                            .append(context.getString(R.string.omni_dns_tunnel_healthy))
                                    }
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            item {
                SectionCard {
                    Text(stringResource(R.string.omni_dns_tunnel_race), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.omni_dns_tunnel_race_hint), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OmniButton(
                            onClick = {
                                racing = true
                                raceResults.clear()
                                activity.lifecycleScope.launch {
                                    val bases = loadSavedProfiles()
                                    // Proven-against-the-server resolvers first,
                                    // merely-remembered healthy ones after.
                                    val provenFirst = bases.flatMap { saved ->
                                        DnsResolverDiscovery.provenResolvers(
                                            context,
                                            saved.engine.id,
                                            DnsTunnelProfiles.domainOf(saved.profile),
                                        )
                                    }.distinct()
                                    val candidates = DnsTunnelRace.candidates(
                                        bases.map { it.profile },
                                        (provenFirst + remembered).distinct(),
                                    )
                                    val results = DnsTunnelRace.race(context, candidates) { result ->
                                        activity.lifecycleScope.launch(Dispatchers.Main) {
                                            raceResults.add(result)
                                        }
                                    }
                                    withContext(Dispatchers.Main) {
                                        raceResults.clear()
                                        raceResults.addAll(results)
                                        racing = false
                                        val winner = results.firstOrNull { it.proven }
                                        if (winner == null) {
                                            message = context.getString(R.string.omni_dns_tunnel_race_none)
                                        } else {
                                            val winnerGuid = bases.firstOrNull {
                                                DnsTunnelEngine.ofProfile(it.profile) == winner.engine &&
                                                    DnsTunnelProfiles.domainOf(it.profile) ==
                                                    DnsTunnelProfiles.domainOf(winner.profile)
                                            }?.guid
                                            if (winnerGuid != null) {
                                                MmkvManager.encodeServerConfig(winnerGuid, winner.profile)
                                                MmkvManager.setSelectServer(winnerGuid)
                                            }
                                            message = context.getString(
                                                R.string.omni_dns_tunnel_race_winner,
                                                winner.engine.displayName,
                                                winner.medianMs ?: -1L,
                                            )
                                            refreshProfiles()
                                        }
                                    }
                                }
                            },
                            enabled = !racing && savedProfiles.isNotEmpty(),
                        ) {
                            Text(
                                stringResource(
                                    if (racing) R.string.omni_dns_tunnel_racing
                                    else R.string.omni_dns_tunnel_race_run,
                                ),
                            )
                        }
                        if (racing) CircularProgressIndicator(Modifier.size(24.dp))
                    }
                    raceResults.forEach { result ->
                        Text(
                            text = buildString {
                                append(result.engine.displayName)
                                append(" · ").append(result.resolvers.joinToString(", "))
                                if (result.proven) {
                                    append(" · ").append(result.medianMs ?: -1).append(" ms · HTTP ")
                                        .append(result.httpStatus ?: -1)
                                    result.exitIp?.let { append(" · ").append(it) }
                                } else {
                                    append(" · ").append(result.error ?: "")
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            item {
                SectionCard {
                    Text(stringResource(R.string.omni_dns_tunnel_profiles), style = MaterialTheme.typography.titleMedium)
                    savedProfiles.forEach { saved ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(saved.profile.remarks, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "${saved.engine.displayName} · ${DnsTunnelProfiles.domainOf(saved.profile)}",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            OmniOutlinedButton(onClick = {
                                MmkvManager.setSelectServer(saved.guid)
                                activity.connect(saved.guid)
                                refreshProfiles()
                            }) { Text(stringResource(R.string.omni_dns_tunnel_quick)) }
                            OmniOutlinedButton(onClick = { shareProfile = saved }) {
                                Text(stringResource(R.string.omni_dns_tunnel_share))
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                DnsTunnelPreset.IRAN to R.string.omni_dns_tunnel_preset_iran,
                                DnsTunnelPreset.SURVIVAL to R.string.omni_dns_tunnel_preset_survival,
                                DnsTunnelPreset.SPEED to R.string.omni_dns_tunnel_preset_speed,
                            ).forEach { (preset, label) ->
                                FilterChip(
                                    selected = false,
                                    onClick = {
                                        val updated = DnsTunnelPresets.apply(saved.profile, preset)
                                        if (updated == null) {
                                            message = context.getString(
                                                R.string.omni_dns_tunnel_invalid,
                                            )
                                        } else {
                                            MmkvManager.encodeServerConfig(saved.guid, updated)
                                            message = context.getString(
                                                R.string.omni_dns_tunnel_preset_applied,
                                            )
                                            refreshProfiles()
                                        }
                                    },
                                    label = { Text(stringResource(label)) },
                                )
                            }
                        }
                    }
                    shareProfile?.let { saved ->
                        val link = remember(saved.guid) { DnsTunnelProfiles.shareLink(saved.profile) }
                        if (link.isNotEmpty()) {
                            val qr = remember(link) { QRCodeDecoder.createQRCode(link) }
                            qr?.let {
                                Image(
                                    bitmap = it.asImageBitmap(),
                                    contentDescription = null,
                                    modifier = Modifier.size(220.dp),
                                )
                            }
                            Text(link, style = MaterialTheme.typography.bodySmall)
                            OmniOutlinedButton(onClick = {
                                Utils.setClipboard(context, link)
                                context.toast(R.string.omni_dns_tunnel_copied)
                            }) { Text(stringResource(R.string.omni_dns_tunnel_share)) }
                        }
                    }
                }
            }

            item {
                SectionCard {
                    Text(stringResource(R.string.omni_dns_tunnel_import), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.omni_dns_tunnel_import_hint), style = MaterialTheme.typography.bodySmall)
                    OmniTextField(
                        value = importText, onValueChange = { importText = it },
                        modifier = Modifier.fillMaxWidth(), minLines = 2,
                        label = { Text(stringResource(R.string.omni_dns_tunnel_import)) },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OmniButton(onClick = {
                            val profile = DnsTunnelProfiles.parseLink(importText)
                            if (profile == null) {
                                message = context.getString(R.string.omni_dns_tunnel_import_failed)
                            } else {
                                val guid = MmkvManager.encodeServerConfig("", profile)
                                MmkvManager.setSelectServer(guid)
                                message = context.getString(R.string.omni_dns_tunnel_imported)
                                refreshProfiles()
                            }
                        }) { Text(stringResource(R.string.omni_dns_tunnel_import_run)) }
                        OmniOutlinedButton(onClick = {
                            activity.scanQr { scanned ->
                                if (scanned != null) importText = scanned
                            }
                        }) { Text(stringResource(R.string.omni_dns_tunnel_scan_qr)) }
                    }
                }
            }

            item {
                SectionCard {
                    Text(stringResource(R.string.omni_dns_tunnel_watchdog), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.omni_dns_tunnel_watchdog_hint), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(
                            checked = watchdogOn,
                            onCheckedChange = { enabled ->
                                watchdogOn = enabled
                                DnsTunnelWatchdog.setEnabled(context, enabled)
                            },
                        )
                        Text(watchdogState.lastEvent ?: "", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            item {
                SectionCard {
                    Text(stringResource(R.string.omni_dns_tunnel_installer), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.omni_dns_tunnel_installer_hint), style = MaterialTheme.typography.bodySmall)
                    OmniButton(
                        onClick = {
                            val script = runCatching {
                                DnsTunnelServerInstaller.script(engine, domain)
                            }.getOrNull()
                            if (script == null) {
                                message = context.getString(R.string.omni_dns_tunnel_invalid)
                            } else {
                                Utils.setClipboard(context, script)
                                context.toast(R.string.omni_dns_tunnel_copied)
                            }
                        },
                        enabled = domain.isNotBlank(),
                    ) { Text(stringResource(R.string.omni_dns_tunnel_installer_copy)) }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(content: @Composable () -> Unit) {
    OmniCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            content()
        }
    }
}

@Composable
private fun yesNo(value: Boolean): String =
    stringResource(if (value) R.string.omni_dns_tunnel_yes else R.string.omni_dns_tunnel_no)

private fun loadSavedProfiles(): List<SavedProfile> =
    MmkvManager.decodeAllServerList().mapNotNull { guid ->
        val profile = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
        val engine = DnsTunnelEngine.ofProfile(profile) ?: return@mapNotNull null
        SavedProfile(guid, profile, engine)
    }
