package com.v2ray.ang.omni

import com.v2ray.ang.ui.mobile.compose.OmniHubOrbit
import android.content.Intent
import com.v2ray.ang.omni.engines.ByeDpiActivity
import com.v2ray.ang.omni.engines.GephActivity
import com.v2ray.ang.omni.engines.LanternActivity
import com.v2ray.ang.omni.engines.OperaActivity
import com.v2ray.ang.omni.panel.OmniPanelActivity
import com.v2ray.ang.omni.engines.FrontingActivity
import com.v2ray.ang.omni.engines.TorBridgesActivity
import com.v2ray.ang.omni.engines.TorFetchActivity
import androidx.activity.viewModels
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.items
import com.v2ray.ang.ui.mobile.compose.OmniAlertDialog as AlertDialog
import com.v2ray.ang.ui.mobile.compose.OmniCard as Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import com.v2ray.ang.ui.mobile.compose.OmniTextButton as TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.omni.dns.OmniDnsScannerActivity
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date

class OmniHubActivity : BaseComponentActivity() {
    private val model: OmniHubViewModel by viewModels()

    override fun onResume() {
        super.onResume()
        model.refresh()
    }

    @Composable
    override fun ScreenContent() {
        OmniHubScreen(
            model = model,
            onBack = { finish() },
        )
    }
}

@Composable
fun OmniHubScreen(
    model: OmniHubViewModel,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val state by model.state.collectAsStateWithLifecycle()
    val panels = state.panels
    val busy = state.busy || state.loading
    val message = state.message
    val scopedScopes = state.scopedScopes
    val scopedSessions = state.scopedSessions
    var removeTarget by remember { mutableStateOf<OmniPanel?>(null) }

    Scaffold(
        topBar = { AppTopBar(title = stringResource(R.string.title_omni_panel), onBackClick = onBack) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "reference_orbit") { OmniHubOrbit(panels.size, busy, panels.maxOfOrNull { it.lastSyncAt } ?: 0L) }
            item {
                Text(stringResource(R.string.omni_hub_subtitle), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.omni_hub_secure_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // App-store shelves: horizontal rows of cards, each section with
            // its own icon, each card opening its own page. Opera, Lantern,
            // Geph and ByeDPI are no longer buried inside one Opera page —
            // every engine has its own card and its own screen.
            item {
                OmniHubShelf(
                    titleRes = R.string.omni_hub_tools_title,
                    cards = listOf(
                        OmniHubCardSpec(R.string.title_omni_my_panel, OmniHubIcon.PANEL, OmniPanelActivity::class.java),
                        OmniHubCardSpec(R.string.omni_dns_scanner_title, OmniHubIcon.DNS_SCANNER, OmniDnsScannerActivity::class.java),
                        OmniHubCardSpec(R.string.omni_dns_title, OmniHubIcon.DNS_LAB, OmniDnsLabActivity::class.java),
                        OmniHubCardSpec(R.string.title_omni_auto, OmniHubIcon.AUTO, OmniAutoActivity::class.java),
                        OmniHubCardSpec(R.string.title_omni_checker, OmniHubIcon.CHECKER, OmniCheckerActivity::class.java),
                        OmniHubCardSpec(R.string.title_omni_share, OmniHubIcon.SHARE, OmniShareActivity::class.java),
                        OmniHubCardSpec(R.string.title_omni_subs, OmniHubIcon.SUBS, OmniSubsActivity::class.java),
                    ),
                )
            }
            item {
                OmniHubShelf(
                    titleRes = R.string.omni_hub_shelf_engines,
                    cards = listOf(
                        OmniHubCardSpec(R.string.title_omni_free_engines, OmniHubIcon.OPERA, OperaActivity::class.java),
                        OmniHubCardSpec(R.string.omni_lantern_title, OmniHubIcon.LANTERN, LanternActivity::class.java),
                        OmniHubCardSpec(R.string.omni_geph_title, OmniHubIcon.GEPH, GephActivity::class.java),
                        OmniHubCardSpec(R.string.omni_byedpi_title, OmniHubIcon.BYEDPI, ByeDpiActivity::class.java),
                    ),
                )
            }
            item {
                OmniHubShelf(
                    titleRes = R.string.omni_hub_shelf_tor,
                    cards = listOf(
                        OmniHubCardSpec(R.string.title_omni_tor_fetch, OmniHubIcon.TOR_FETCH, TorFetchActivity::class.java),
                        OmniHubCardSpec(R.string.title_omni_fronting, OmniHubIcon.FRONTING, FrontingActivity::class.java),
                        OmniHubCardSpec(R.string.title_omni_tor_bridges, OmniHubIcon.TOR_BRIDGES, TorBridgesActivity::class.java),
                    ),
                )
            }
            message?.let { item { Text(it, color = if (state.messageIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) } }
            items(panels, key = { it.id }) { panel ->
                OmniPanelCard(
                    panel = panel,
                    busy = busy,
                    scopes = scopedScopes[panel.id].orEmpty(),
                    session = scopedSessions[panel.id],
                    onSync = { model.sync(panel.id) },
                    onCheck = { model.check(panel.id) },
                    onRemove = { removeTarget = panel },
                    onRevoke = { model.revokeScoped(panel.id) },
                    onReadTemplates = { model.readScopedTemplates(panel.id) },
                    onReportDevice = { model.reportDevice(panel.id) },
                )
            }
        }
    }

    removeTarget?.let { panel ->
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = { Text(stringResource(R.string.omni_hub_remove)) },
            text = {
                Column {
                    Text(stringResource(R.string.omni_hub_remove_confirm))
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.omni_hub_remove_warning))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    removeTarget = null
                    model.remove(panel.id)
                }) { Text(stringResource(R.string.omni_hub_remove)) }
            },
            dismissButton = {
                TextButton(onClick = { removeTarget = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

private enum class OmniHubIcon {
    PANEL, DNS_SCANNER, DNS_LAB, AUTO, CHECKER, SHARE, SUBS,
    OPERA, LANTERN, GEPH, BYEDPI, TOR_FETCH, FRONTING, TOR_BRIDGES,
}

private data class OmniHubCardSpec(
    @StringRes val titleRes: Int,
    val icon: OmniHubIcon,
    val target: Class<*>,
)

/** One app-store shelf: a title and a horizontal row of section cards. */
@Composable
private fun OmniHubShelf(@StringRes titleRes: Int, cards: List<OmniHubCardSpec>) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            stringResource(titleRes),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(cards, key = { it.titleRes }) { card ->
                OmniHubCard(card) {
                    context.startActivity(Intent(context, card.target))
                }
            }
        }
    }
}

@Composable
private fun OmniHubCard(card: OmniHubCardSpec, onClick: () -> Unit) {
    Card(
        Modifier
            .width(132.dp)
            .height(148.dp)
            .clickable(onClick = onClick),
    ) {
        Column(
            Modifier.fillMaxSize().padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OmniHubIconTile(card.icon)
            Text(
                stringResource(card.titleRes),
                style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Each section's own 3D icon from the icon sheet (drawable-nodpi, cut out
 * with a transparent background), shown at the card tile's 64dp size.
 * Opera keeps its own ring logo tile instead of a sheet icon.
 */
@DrawableRes
private fun omniHubIconRes(icon: OmniHubIcon): Int? = when (icon) {
    OmniHubIcon.PANEL -> R.drawable.ic_omni_hub_panel
    OmniHubIcon.DNS_SCANNER -> R.drawable.ic_omni_hub_dns_scanner
    OmniHubIcon.DNS_LAB -> R.drawable.ic_omni_hub_dns_lab
    OmniHubIcon.AUTO -> R.drawable.ic_omni_hub_auto
    OmniHubIcon.CHECKER -> R.drawable.ic_omni_hub_checker
    OmniHubIcon.SHARE -> R.drawable.ic_omni_hub_share
    OmniHubIcon.SUBS -> R.drawable.ic_omni_hub_subs
    // Opera renders its own tile below, not a sheet icon.
    OmniHubIcon.OPERA -> null
    OmniHubIcon.LANTERN -> R.drawable.ic_omni_hub_lantern
    OmniHubIcon.GEPH -> R.drawable.ic_omni_hub_geph
    OmniHubIcon.BYEDPI -> R.drawable.ic_omni_hub_byedpi
    OmniHubIcon.TOR_FETCH -> R.drawable.ic_omni_hub_tor_fetch
    OmniHubIcon.FRONTING -> R.drawable.ic_omni_hub_fronting
    OmniHubIcon.TOR_BRIDGES -> R.drawable.ic_omni_hub_tor_bridges
}

@Composable
private fun OmniHubIconTile(icon: OmniHubIcon) {
    val iconRes = omniHubIconRes(icon)
    if (iconRes != null) {
        Image(
            painter = painterResource(iconRes),
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            contentScale = ContentScale.Fit,
        )
        return
    }
    // Opera's own ring logo on its tile, unchanged.
    val tile = Color(0xFF3D0A0A)
    val ink = Color(0xFFFF5252)
    val tileShape = RoundedCornerShape(18.dp)
    Box(
        Modifier
            .size(64.dp)
            .clip(tileShape)
            .background(
                Brush.linearGradient(
                    listOf(
                        androidx.compose.ui.graphics.lerp(tile, ink, 0.28f),
                        tile,
                        androidx.compose.ui.graphics.lerp(tile, Color.Black, 0.35f),
                    ),
                ),
            )
            .border(1.dp, ink.copy(alpha = 0.38f), tileShape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(46.dp)) {
            val w = size.width
            val h = size.height
            // Soft halo and a top gloss, so the glyph sits in light instead of flat on the tile.
            drawCircle(
                Brush.radialGradient(
                    listOf(ink.copy(alpha = 0.30f), Color.Transparent),
                    center = Offset(w * 0.5f, h * 0.46f),
                    radius = w * 0.52f,
                ),
                radius = w * 0.52f,
                center = Offset(w * 0.5f, h * 0.46f),
            )
            drawOval(
                Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.20f), Color.Transparent)),
                topLeft = Offset(w * 0.14f, h * 0.02f),
                size = Size(w * 0.72f, h * 0.34f),
            )
            // Opera's ring.
            drawArc(
                ink, startAngle = -70f, sweepAngle = 320f, useCenter = false,
                topLeft = Offset(w * 0.18f, h * 0.1f), size = Size(w * 0.64f, h * 0.8f),
                style = Stroke(width = w * 0.13f, cap = androidx.compose.ui.graphics.StrokeCap.Round),
            )
        }
    }
}

@Composable
private fun OmniPanelCard(
    panel: OmniPanel,
    busy: Boolean,
    scopes: Set<String>,
    session: OmniScopedSessionInfo?,
    onSync: () -> Unit,
    onCheck: () -> Unit,
    onRemove: () -> Unit,
    onRevoke: () -> Unit,
    onReadTemplates: () -> Unit,
    onReportDevice: () -> Unit,
) {
    val status = runCatching { OmniPanelStatus.valueOf(panel.lastStatus) }.getOrDefault(OmniPanelStatus.INVALID)
    val statusDetail = omniSafePanelStatusDetail(panel.lastStatusDetail)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(panel.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(panel.baseUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(omniPanelStatusText(status), color = MaterialTheme.colorScheme.primary)
            if (statusDetail.isNotBlank()) {
                Text(statusDetail, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                if (panel.lastSyncAt > 0L) {
                    stringResource(
                        R.string.omni_hub_last_sync,
                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(panel.lastSyncAt)),
                    )
                } else stringResource(R.string.omni_hub_not_synced),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(stringResource(R.string.omni_hub_scoped_title), style = MaterialTheme.typography.labelLarge)
            if (session != null) {
                Text(
                    stringResource(
                        if (session.isActive(System.currentTimeMillis())) R.string.omni_hub_pairing_expiry else R.string.omni_hub_pairing_expired,
                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(session.expiresAt)),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (scopes.isEmpty()) {
                Text(stringResource(R.string.omni_hub_scoped_none), style = MaterialTheme.typography.bodySmall)
            } else {
                val capabilities = buildList {
                    if ("templates:read" in scopes) add(stringResource(R.string.omni_hub_scope_templates))
                    if ("device:report" in scopes) add(stringResource(R.string.omni_hub_scope_device))
                    if ("scanner:publish" in scopes) add(stringResource(R.string.omni_hub_scope_scanner))
                }
                Text(stringResource(R.string.omni_hub_scoped_capabilities, capabilities.joinToString()), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onRevoke, enabled = !busy) { Text(stringResource(R.string.omni_hub_revoke)) }
                if ("templates:read" in scopes) {
                    TextButton(onClick = onReadTemplates, enabled = !busy) { Text(stringResource(R.string.omni_hub_read_templates)) }
                }
                if ("device:report" in scopes) {
                    Text(stringResource(R.string.omni_hub_device_report_note), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = onReportDevice, enabled = !busy) { Text(stringResource(R.string.omni_hub_report_device)) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onSync, enabled = !busy) { Text(stringResource(R.string.omni_hub_sync)) }
                TextButton(onClick = onCheck, enabled = !busy) { Text(stringResource(R.string.omni_hub_check)) }
                TextButton(onClick = onRemove, enabled = !busy) { Text(stringResource(R.string.omni_hub_remove)) }
            }
        }
    }
}

@Composable
private fun omniPanelStatusText(status: OmniPanelStatus): String = stringResource(
    when (status) {
        OmniPanelStatus.NOT_CHECKED -> R.string.omni_hub_status_not_checked
        OmniPanelStatus.READY -> R.string.omni_hub_status_ready
        OmniPanelStatus.AUTH_OR_EDGE_REFUSED -> R.string.omni_hub_status_auth
        OmniPanelStatus.NOT_FOUND -> R.string.omni_hub_status_not_found
        OmniPanelStatus.TIMEOUT -> R.string.omni_hub_status_timeout
        OmniPanelStatus.DNS_ERROR -> R.string.omni_hub_status_dns
        OmniPanelStatus.TLS_ERROR -> R.string.omni_hub_status_tls
        OmniPanelStatus.NETWORK_ERROR -> R.string.omni_hub_status_network
        OmniPanelStatus.HTTP_ERROR -> R.string.omni_hub_status_http
        OmniPanelStatus.INVALID -> R.string.omni_hub_status_invalid
    }
)
