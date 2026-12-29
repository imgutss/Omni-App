package com.v2ray.ang.firefox

import android.content.Intent
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.R
import com.v2ray.ang.firefox.hub.FirefoxLabels
import com.v2ray.ang.firefox.hub.FirefoxNetSettings
import com.v2ray.ang.firefox.hub.QuotaMath
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.FirefoxLogoImage
import com.v2ray.ang.ui.mobile.compose.NavigationBarsSpacer
import com.v2ray.ang.ui.mobile.compose.OmniButton as Button
import com.v2ray.ang.ui.mobile.compose.OmniCard as Card
import com.v2ray.ang.ui.mobile.compose.OmniOutlinedButton as OutlinedButton
import com.v2ray.ang.ui.mobile.compose.OmniSwitch as Switch
import com.v2ray.ang.ui.mobile.compose.OmniTextField as TextField
import com.v2ray.ang.ui.mobile.compose.OmniTextButton as TextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Firefox section, rebuilt simple: three sections and nothing else.
 *
 * - **اتصال** — one-tap connect (edges tested first, real traffic proven before "connected"
 *   is said), live exit/speed/quota, and the network rescue card (ClientHello split, relay,
 *   Iran bypass, guards) folded away until needed.
 * - **حساب‌ها** — every account with its own quota, automatic rotation, sign-in both ways
 *   (direct, and Mozilla's own page), backup export/import.
 * - **مکان‌ها** — every exit location with measured latency, one tap to choose.
 *
 * The old six-tab hub (control / doctor / tools as separate tabs) is gone; the doctor lives
 * inside the network card where its answer is acted on.
 */
@Composable
fun FirefoxHubScreen(
    viewModel: FirefoxHubViewModel,
    onBack: () -> Unit,
    onConnect: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var section by rememberSaveable { mutableStateOf(0) }

    Scaffold(
        topBar = {
            AppTopBar(
                title = stringResource(R.string.firefox_hub_title),
                titleIcon = { FirefoxLogoImage(Modifier.size(28.dp)) },
                onBackClick = if (state.showWebSignIn) viewModel::closeWebSignIn else onBack,
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (state.showWebSignIn) {
                FirefoxWebSignIn(
                    onCaptured = viewModel::onWebSignInCaptured,
                    onClose = viewModel::closeWebSignIn,
                )
                return@Column
            }
            SectionTabs(selected = section, onSelect = { section = it })
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.engine == FirefoxHubViewModel.Engine.MISSING) {
                    item(key = "engine_missing") { EngineMissingCard(state, viewModel) }
                }
                if (state.problem.isNotBlank()) {
                    item(key = "problem") {
                        NoteCard(state.problem, MaterialTheme.colorScheme.error) { viewModel.clearMessage() }
                    }
                }
                if (state.message.isNotBlank()) {
                    item(key = "message") {
                        NoteCard(state.message, MaterialTheme.colorScheme.primary) { viewModel.clearMessage() }
                    }
                }
                when (section) {
                    0 -> connectSection(
                        state = state,
                        viewModel = viewModel,
                        onConnect = { viewModel.oneTapConnect(onConnect) },
                        onNeedAccount = { section = 1 },
                    )
                    1 -> accountsSection(state, viewModel)
                    else -> locationsSection(state, viewModel)
                }
                item(key = "nav_spacer") { NavigationBarsSpacer() }
            }
        }
    }
}

@Composable
private fun SectionTabs(selected: Int, onSelect: (Int) -> Unit) {
    val titles = listOf(
        stringResource(R.string.firefox_section_connect),
        stringResource(R.string.firefox_section_accounts),
        stringResource(R.string.firefox_section_locations),
    )
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        titles.forEachIndexed { index, title ->
            if (index == selected) {
                Button(onClick = { onSelect(index) }, modifier = Modifier.weight(1f)) { Text(title) }
            } else {
                OutlinedButton(onClick = { onSelect(index) }, modifier = Modifier.weight(1f)) { Text(title) }
            }
        }
    }
}

@Composable
private fun EngineMissingCard(state: FirefoxHubViewModel.UiState, viewModel: FirefoxHubViewModel) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("موتور فایرفاکس بالا نیامده", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                state.problem.ifBlank { "موتور حساب روی این گوشی پاسخ نمی‌دهد." },
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { viewModel.refresh() }, enabled = !state.busy) {
                Text("تلاش دوباره")
            }
        }
    }
}

@Composable
private fun NoteCard(text: String, color: Color, onDismiss: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, color = color, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text("بستن") }
        }
    }
}

// ---------------------------------------------------------------- connect

private fun LazyListScope.connectSection(
    state: FirefoxHubViewModel.UiState,
    viewModel: FirefoxHubViewModel,
    onConnect: () -> Unit,
    onNeedAccount: () -> Unit,
) {
    item(key = "power") { PowerCard(state, viewModel, onConnect, onNeedAccount) }
    item(key = "live") { LiveCard(state) }
    item(key = "network") { NetworkCard(state, viewModel) }
}

@Composable
private fun PowerCard(
    state: FirefoxHubViewModel.UiState,
    viewModel: FirefoxHubViewModel,
    onConnect: () -> Unit,
    onNeedAccount: () -> Unit,
) {
    val phase = state.connectPhase
    val live = state.live
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                when (phase) {
                    FirefoxHubViewModel.ConnectPhase.OFF -> "اتصال خاموش است"
                    FirefoxHubViewModel.ConnectPhase.PREPARING -> "در حال تست لبه‌ها…"
                    FirefoxHubViewModel.ConnectPhase.STARTING -> "در حال راه‌اندازی تونل…"
                    FirefoxHubViewModel.ConnectPhase.VERIFYING -> "تونل بالا آمد؛ در حال اثبات ترافیک واقعی…"
                    FirefoxHubViewModel.ConnectPhase.CONNECTED -> "متصل — ترافیک واقعی ثابت شد"
                    FirefoxHubViewModel.ConnectPhase.UNVERIFIED -> "تونل بالا است ولی ترافیک ثابت نشده"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = when (phase) {
                    FirefoxHubViewModel.ConnectPhase.CONNECTED -> MaterialTheme.colorScheme.primary
                    FirefoxHubViewModel.ConnectPhase.UNVERIFIED -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
            val place = when {
                phase == FirefoxHubViewModel.ConnectPhase.CONNECTED && state.verifiedExitIp.isNotBlank() ->
                    "خروجی ${state.verifiedExitIp}" +
                        (if (state.verifiedCountry.isNotBlank()) " (${state.verifiedCountry})" else "") +
                        (if (state.verifiedMs > 0) " — ${state.verifiedMs} میلی‌ثانیه" else "")
                live != null && state.serviceRunning ->
                    FirefoxLabels.selectionName(live.selection, live.countryName.ifBlank { live.selectionName }) +
                        (if (live.cityName.isNotBlank()) "، ${live.cityName}" else "")
                state.activeAccount != null -> "حساب فعال: ${state.activeAccount?.email.orEmpty()}"
                state.accounts.isEmpty() -> "اول با حساب Firefox خودت وارد شو."
                else -> "حساب قابل استفاده‌ای نیست؛ بخش حساب‌ها را بررسی کن."
            }
            Spacer(Modifier.height(6.dp))
            Text(place, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(18.dp))
            when {
                phase == FirefoxHubViewModel.ConnectPhase.OFF -> {
                    Button(
                        onClick = {
                            if (state.usableAccounts.isEmpty()) onNeedAccount() else onConnect()
                        },
                        enabled = state.engine == FirefoxHubViewModel.Engine.READY && !state.busy,
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                    ) {
                        Text(
                            if (state.usableAccounts.isEmpty()) "ورود به حساب" else "اتصال",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
                phase == FirefoxHubViewModel.ConnectPhase.PREPARING ||
                    phase == FirefoxHubViewModel.ConnectPhase.STARTING ||
                    phase == FirefoxHubViewModel.ConnectPhase.VERIFYING -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        OutlinedButton(onClick = { viewModel.disconnect() }) { Text("لغو") }
                    }
                }
                else -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (phase == FirefoxHubViewModel.ConnectPhase.UNVERIFIED) {
                            Button(onClick = { viewModel.verifyConnection() }, enabled = !state.busy) {
                                Text("اثبات دوباره")
                            }
                            OutlinedButton(onClick = { viewModel.restartProxy() }, enabled = !state.busy) {
                                Text("شروع دوبارهٔ پراکسی")
                            }
                        }
                        OutlinedButton(onClick = { viewModel.disconnect() }) { Text("قطع اتصال") }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveCard(state: FirefoxHubViewModel.UiState) {
    val live = state.live
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("وضعیت زنده", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            if (live == null) {
                Text("موتور هنوز وضعیتی نفرستاده است.", style = MaterialTheme.typography.bodySmall)
                return@Column
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricTile("دانلود", QuotaMath.formatRate(live.downRate), Modifier.weight(1f))
                MetricTile("آپلود", QuotaMath.formatRate(live.upRate), Modifier.weight(1f))
                MetricTile(
                    "تأخیر",
                    if (live.latencyMs > 0) "${live.latencyMs} ms" else "—",
                    Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricTile(
                    "IP خروجی",
                    live.exitIpv4.ifBlank { state.verifiedExitIp }.ifBlank { "—" },
                    Modifier.weight(1f),
                )
                MetricTile(
                    "کشور خروجی",
                    live.exitCountry.ifBlank { live.countryName }.ifBlank { "—" },
                    Modifier.weight(1f),
                )
                MetricTile("مصرف امروز", QuotaMath.formatBytes(state.todayUsageBytes), Modifier.weight(1f))
            }
            Spacer(Modifier.height(14.dp))
            // Quota of the account being spent, from the engine's pass accounting.
            when {
                live.quotaUnlimited -> Text("سهمیه: بدون محدودیت", style = MaterialTheme.typography.bodySmall)
                live.quotaLimitBytes > 0 -> {
                    val used = QuotaMath.usedPercent(live.quotaLimitBytes, live.quotaRemainingBytes)
                    Text(
                        "سهمیه: ${QuotaMath.formatBytes(live.quotaRemainingBytes.coerceAtLeast(0))} مانده " +
                            "از ${QuotaMath.formatBytes(live.quotaLimitBytes)} (${used.toInt()}٪ مصرف)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { (used / 100.0).coerceIn(0.0, 1.0).toFloat() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                (state.activeAccount?.limitBytes ?: 0L) > 0 -> {
                    val account = state.activeAccount ?: return@Column
                    Text(
                        "سهمیهٔ ${account.email}: " +
                            "${QuotaMath.formatBytes(account.remainingBytes.coerceAtLeast(0))} مانده",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { (account.usedPercent / 100.0).coerceIn(0.0, 1.0).toFloat() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                else -> Text("سهمیه هنوز خوانده نشده است.", style = MaterialTheme.typography.bodySmall)
            }
            if (live.activeAccountEmail.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text("حسابی که خرج می‌شود: ${live.activeAccountEmail}", style = MaterialTheme.typography.labelSmall)
            }
            if (live.sleeping) {
                Spacer(Modifier.height(4.dp))
                Text("تونل در خواب سبک است؛ با اولین درخواست بیدار می‌شود.", style = MaterialTheme.typography.labelSmall)
            }
            val failure = FirefoxLabels.failure(live.connectFailure.ifBlank { live.wakeError })
            if (failure.isNotBlank() && state.serviceRunning) {
                Spacer(Modifier.height(6.dp))
                Text(failure, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun MetricTile(title: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier) {
        Column(Modifier.padding(10.dp)) {
            Text(title, style = MaterialTheme.typography.labelSmall)
            Spacer(Modifier.height(2.dp))
            Text(value, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

// ---------------------------------------------------------------- network rescue

@Composable
private fun NetworkCard(state: FirefoxHubViewModel.UiState, viewModel: FirefoxHubViewModel) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("شبکه و رله", fontWeight = FontWeight.SemiBold)
                    Text(
                        networkSummary(state),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "بستن" else "تنظیمات")
                }
            }
            if (!expanded) return@Column
            Spacer(Modifier.height(8.dp))
            val net = state.net
            ToggleRow(
                title = "تکه‌تکه‌کردن TLS",
                subtitle = "ClientHello تکه‌تکه می‌رود تا فیلتر اسم سرور (SNI) گیرش نیندازد. " +
                    "برای ورود با نت معمولی روشن بماند.",
                checked = net != null && net.helloSplit != FirefoxNetSettings.HELLO_OFF &&
                    net.helloSplit.isNotBlank(),
                enabled = net != null && !state.busy,
            ) { viewModel.setHelloSplit(it) }
            ToggleRow(
                title = "رلهٔ پشتیبان مشترک",
                subtitle = "وقتی موزیلا منطقه را با خطای 451 رد می‌کند، مجوز اتصال از رلهٔ " +
                    "مشترک گرفته می‌شود؛ ترافیک از تونل می‌رود.",
                checked = net?.sharedRelayEnabled == true,
                enabled = net != null && !state.busy,
            ) { viewModel.setSharedRelay(it) }
            ToggleRow(
                title = "عبور مستقیم .ir و شبکهٔ محلی",
                subtitle = routingSubtitle(state),
                checked = net?.routingEnabled == true,
                enabled = net != null && !state.busy,
            ) { viewModel.setRoutingBypass(it) }
            Spacer(Modifier.height(12.dp))
            RelaySettings(state, viewModel)
            Spacer(Modifier.height(16.dp))
            Text("محافظ‌ها", fontWeight = FontWeight.SemiBold)
            ToggleRow(
                title = "نگهبان سهمیه و چرخش حساب",
                subtitle = "نزدیک پایان سهمیه خبر می‌دهد و حساب بعدی خودکار وارد مدار می‌شود.",
                checked = state.quotaAutopilot,
                enabled = true,
            ) { viewModel.setQuotaAutopilot(it) }
            ToggleRow(
                title = "نگهبان نشست و اتصال",
                subtitle = "هر دقیقه ترافیک واقعی را ثابت می‌کند، نشست مرده را خبر می‌دهد و " +
                    "تونل گیرکرده را درجا از نو راه می‌اندازد.",
                checked = state.sessionGuardian,
                enabled = true,
            ) { viewModel.setSessionGuardian(it) }
            ToggleRow(
                title = "سپر هیبرید",
                subtitle = "اگر مسیر فایرفاکس کاملاً از کار افتاد، تونل به موتور دیگری از " +
                    "Omni می‌رود؛ هرگز مستقیم و بدون تونل نمی‌شود.",
                checked = state.hybridShield,
                enabled = true,
            ) { viewModel.setHybridShield(it) }
            Spacer(Modifier.height(12.dp))
            Text(
                "انتخاب برنامه‌ها (per-app) از تنظیمات اصلی Omni اعمال می‌شود و روی همین " +
                    "تونل هم کار می‌کند.",
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(16.dp))
            DoctorBlock(state, viewModel)
            Spacer(Modifier.height(16.dp))
            Text("آخرین رویدادها", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            if (state.events.isEmpty()) {
                Text("رویدادی ثبت نشده است.", style = MaterialTheme.typography.bodySmall)
            } else {
                state.events.forEach { event ->
                    Text(event, style = MaterialTheme.typography.labelSmall)
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "Firefox log")
                        putExtra(Intent.EXTRA_TEXT, viewModel.exportEvents())
                    }
                    runCatching { context.startActivity(Intent.createChooser(send, "ارسال گزارش")) }
                }) { Text("ارسال گزارش") }
                TextButton(onClick = { viewModel.clearEvents() }) { Text("پاک کردن") }
            }
        }
    }
}

private fun networkSummary(state: FirefoxHubViewModel.UiState): String {
    val net = state.net ?: return "در حال خواندن تنظیمات موتور…"
    val parts = mutableListOf<String>()
    parts += if (net.helloSplit == FirefoxNetSettings.HELLO_OFF || net.helloSplit.isBlank()) {
        "تکه‌تکه‌کردن خاموش"
    } else {
        "تکه‌تکه‌کردن روشن"
    }
    parts += if (net.encryptedDns) "DNS رمزنگاری‌شده" else "DNS ساده"
    parts += when {
        net.relayArmed -> "رلهٔ شخصی فعال"
        net.sharedRelayEnabled -> "رلهٔ پشتیبان آماده"
        else -> "بدون رله"
    }
    parts += if (net.routingEnabled) "عبور .ir روشن" else "عبور .ir خاموش"
    return parts.joinToString("، ")
}

private fun routingSubtitle(state: FirefoxHubViewModel.UiState): String {
    val routing = state.routing
    return when {
        state.net?.routingEnabled != true ->
            "سایت‌های ایرانی و شبکهٔ محلی مستقیم می‌روند و سهمیه خرج نمی‌کنند."
        routing == null -> "روشن است؛ وضعیت فهرست‌ها در حال خواندن است."
        routing.active -> "فعال است؛ فهرست‌ها روی گوشی‌اند و عبور مستقیم کار می‌کند."
        routing.updating -> "روشن است؛ فهرست‌ها در حال دانلودند، تا آماده شوند همه‌چیز از تونل می‌رود."
        routing.error.isNotBlank() ->
            "روشن است ولی فهرست‌ها دانلود نشده‌اند (${routing.error})؛ فعلاً همه‌چیز از تونل می‌رود."
        else -> "روشن است؛ فهرست‌ها هنوز آماده نیستند، فعلاً همه‌چیز از تونل می‌رود."
    }
}

@Composable
private fun RelaySettings(state: FirefoxHubViewModel.UiState, viewModel: FirefoxHubViewModel) {
    val savedUrl = state.net?.relayUrl.orEmpty()
    var url by rememberSaveable(savedUrl) { mutableStateOf(savedUrl) }
    var enabled by rememberSaveable(state.net?.relayEnabled) {
        mutableStateOf(state.net?.relayEnabled ?: true)
    }
    Text("رلهٔ شخصی (ورکر کلودفلر یا PHP)", fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(4.dp))
    Text(
        "اگر موزیلا منطقه‌ات را با خطای 451 رد می‌کند، رلهٔ خودت ورود و مجوز اتصال را " +
            "از یک نشانی بیرون از منطقه می‌گیرد؛ ترافیک VPN از رله نمی‌گذرد و رمز حسابت " +
            "هم به رله نمی‌رسد. آدرس ورکرت را اینجا بگذار.",
        style = MaterialTheme.typography.bodySmall,
    )
    Spacer(Modifier.height(10.dp))
    TextField(
        value = url,
        onValueChange = { url = it },
        label = { Text("آدرس رله") },
        placeholder = { Text("https://relay.example.workers.dev") },
        singleLine = true,
        enabled = !state.busy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth(),
    )
    ToggleRow(
        title = "استفاده از رلهٔ شخصی",
        subtitle = "رلهٔ شخصی بر رلهٔ مشترک مقدم است.",
        checked = enabled,
        enabled = !state.busy,
    ) { enabled = it }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { viewModel.saveRelay(url, enabled, testAfter = true) },
            enabled = !state.busy && !state.relayTesting,
        ) { Text("ذخیره و تست") }
        OutlinedButton(
            onClick = { viewModel.testRelay(url) },
            enabled = !state.busy && !state.relayTesting && url.isNotBlank(),
        ) { Text(if (state.relayTesting) "در حال تست…" else "فقط تست") }
    }
    state.relayTest?.let { result ->
        Spacer(Modifier.height(10.dp))
        Text(
            if (result.ok) {
                "رله سالم است: ${result.host} در ${result.totalMs} میلی‌ثانیه."
            } else {
                "رله جواب سالم نداد (${result.host}). مرحلهٔ ناموفق پایین مشخص است."
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (result.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        )
        result.steps.forEach { step ->
            Text(
                "${step.stage}: ${step.status}" +
                    (if (step.detail.isNotBlank()) " — ${step.detail}" else "") +
                    (if (step.ms > 0) " (${step.ms} ms)" else ""),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
private fun DoctorBlock(state: FirefoxHubViewModel.UiState, viewModel: FirefoxHubViewModel) {
    Text("بررسی اتصال", fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(4.dp))
    Text(
        "موتور، حساب، سهمیه، DNS، تونل و IP خروجی را قدم‌به‌قدم بررسی می‌کند.",
        style = MaterialTheme.typography.bodySmall,
    )
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = { viewModel.runDoctor(live = false) },
            enabled = !state.doctorRunning,
        ) { Text("بررسی سریع") }
        Button(
            onClick = { viewModel.runDoctor(live = true) },
            enabled = !state.doctorRunning,
        ) { Text(if (state.doctorRunning) "در حال بررسی…" else "بررسی با تست زنده") }
    }
    state.doctor?.let { report ->
        Spacer(Modifier.height(10.dp))
        val recommendation = FirefoxLabels.doctorRecommendation(report.recommendation)
        if (recommendation.isNotBlank()) {
            Text(recommendation, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
        }
        report.steps.forEach { step ->
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Text(
                    FirefoxLabels.doctorStepTitle(step.id),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    FirefoxLabels.doctorStatusWord(step.status) +
                        (if (step.ms > 0) " (${step.ms} ms)" else ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        step.ok -> MaterialTheme.colorScheme.primary
                        step.failed -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
            }
            if (step.detail.isNotBlank() && (step.failed || step.warn)) {
                Text(step.detail, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

// ---------------------------------------------------------------- accounts

private fun LazyListScope.accountsSection(
    state: FirefoxHubViewModel.UiState,
    viewModel: FirefoxHubViewModel,
) {
    if (state.signIn != null) {
        item(key = "signin_step") { SignInStepCard(state.signIn, state.busy, viewModel) }
    } else {
        item(key = "add_account") { AddAccountCard(state, viewModel) }
    }
    if (state.accounts.isNotEmpty()) {
        item(key = "rotation") { RotationCard(state, viewModel) }
        items(state.accounts, key = { it.id }) { account ->
            AccountCard(account, state, viewModel)
        }
    }
    item(key = "backup") { BackupCard(state, viewModel) }
}

@Composable
private fun AddAccountCard(state: FirefoxHubViewModel.UiState, viewModel: FirefoxHubViewModel) {
    var email by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("افزودن حساب Firefox", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(
                "حساب خودت روی همین گوشی می‌ماند؛ ورود با نت معمولی از مسیر نجات موتور " +
                    "می‌رود (DNS رمزنگاری‌شده، تکه‌تکه‌کردن TLS و رله برای خطای 451).",
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(12.dp))
            TextField(
                value = email,
                onValueChange = { email = it },
                label = { Text("ایمیل حساب Firefox") },
                singleLine = true,
                enabled = !state.busy,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Email,
                    imeAction = ImeAction.Next,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            TextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("رمز") },
                singleLine = true,
                enabled = !state.busy,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = {
                    viewModel.signIn(email, password)
                    password = ""
                },
                enabled = !state.busy && email.isNotBlank() && password.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("ورود مستقیم و افزودن حساب") }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { viewModel.openWebSignIn() },
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("ورود از صفحهٔ خود موزیلا") }
            Spacer(Modifier.height(4.dp))
            Text(
                "صفحهٔ موزیلا برای حساب‌های بدون رمز (گوگل/اپل) و وقتی تأیید دومرحله‌ای " +
                    "یا چالش لازم است بهتر است.",
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
private fun SignInStepCard(
    session: FirefoxEngineApi.SignIn,
    busy: Boolean,
    viewModel: FirefoxHubViewModel,
) {
    var answer by rememberSaveable(session.id) { mutableStateOf("") }
    val captchaBitmap = remember(session.captcha) {
        runCatching {
            val encoded = session.captcha.substringAfter(',', session.captcha)
            val bytes = Base64.decode(encoded, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(
                if (session.needsAnswer) "موزیلا چیزی می‌خواهد" else "در حال ورود…",
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            Text(FirefoxLabels.signInStep(session.step), style = MaterialTheme.typography.bodySmall)
            if (session.email.isNotBlank()) {
                Text(session.email, style = MaterialTheme.typography.labelSmall)
            }
            Spacer(Modifier.height(10.dp))
            when {
                session.step == "need_email_link" -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { viewModel.answer("opened") }, enabled = !busy) {
                            Text("باز کردم")
                        }
                        OutlinedButton(onClick = { viewModel.cancelSignIn() }, enabled = !busy) {
                            Text("انصراف")
                        }
                    }
                }
                session.needsAnswer -> {
                    if (captchaBitmap != null) {
                        Image(
                            bitmap = captchaBitmap.asImageBitmap(),
                            contentDescription = "تصویر امنیتی موزیلا",
                            modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp),
                            contentScale = ContentScale.Fit,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    TextField(
                        value = answer,
                        onValueChange = { answer = it },
                        label = { Text(if (session.captcha.isBlank()) "کد تأیید" else "پاسخ تصویر") },
                        singleLine = true,
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { viewModel.answer(answer) },
                            enabled = !busy && answer.isNotBlank(),
                        ) { Text("فرستادن") }
                        OutlinedButton(onClick = { viewModel.cancelSignIn() }, enabled = !busy) {
                            Text("انصراف")
                        }
                    }
                }
                else -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        OutlinedButton(onClick = { viewModel.cancelSignIn() }, enabled = !busy) {
                            Text("انصراف")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RotationCard(state: FirefoxHubViewModel.UiState, viewModel: FirefoxHubViewModel) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("چرخش خودکار حساب‌ها", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(
                "وقتی سهمیهٔ حساب فعال به این درصد رسید، حساب بعدی بدون قطع اتصال وارد " +
                    "مدار می‌شود. ترتیب حساب‌ها با دکمه‌های بالا/پایین هر حساب عوض می‌شود.",
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = { viewModel.setSwitchThreshold(state.switchThresholdPercent - 5) },
                    enabled = !state.busy && state.switchThresholdPercent > 50,
                ) { Text("−۵٪") }
                Text(
                    "${state.switchThresholdPercent.toInt()}٪",
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                OutlinedButton(
                    onClick = { viewModel.setSwitchThreshold(state.switchThresholdPercent + 5) },
                    enabled = !state.busy && state.switchThresholdPercent < 99,
                ) { Text("+۵٪") }
            }
        }
    }
}

@Composable
private fun AccountCard(
    account: FirefoxEngineApi.Account,
    state: FirefoxHubViewModel.UiState,
    viewModel: FirefoxHubViewModel,
) {
    val health = FirefoxLabels.accountHealth(
        status = account.status,
        reasonCode = account.reasonCode,
        active = account.active,
        unlimited = account.unlimited,
        limitBytes = account.limitBytes,
        remainingBytes = account.remainingBytes,
    )
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        account.email.ifBlank { "حساب فایرفاکس" },
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Text(
                        (if (account.position > 0) "اولویت ${account.position} — " else "") + health.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = when (health.tone) {
                            FirefoxLabels.HealthTone.OK -> MaterialTheme.colorScheme.primary
                            FirefoxLabels.HealthTone.WARN -> MaterialTheme.colorScheme.onSurface
                            FirefoxLabels.HealthTone.ERROR -> MaterialTheme.colorScheme.error
                        },
                    )
                }
                Switch(
                    checked = account.enabled,
                    onCheckedChange = { viewModel.setAccountEnabled(account.id, it) },
                    enabled = !state.busy,
                )
            }
            Spacer(Modifier.height(10.dp))
            when {
                account.unlimited ->
                    Text("این حساب محدودیت حجم ندارد.", style = MaterialTheme.typography.bodySmall)
                account.limitBytes <= 0 ->
                    Text("سهمیه خوانده نشده؛ «به‌روزرسانی سهمیه» را بزن.", style = MaterialTheme.typography.bodySmall)
                else -> {
                    Text(
                        "${QuotaMath.formatBytes(account.usedBytes)} از " +
                            "${QuotaMath.formatBytes(account.limitBytes)} مصرف شده — " +
                            "${QuotaMath.formatBytes(account.remainingBytes.coerceAtLeast(0))} مانده",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { (account.usedPercent / 100.0).coerceIn(0.0, 1.0).toFloat() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (account.resetAtMillis > 0) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "ریست سهمیه: ${QuotaMath.resetCountdown(account.resetAtMillis, System.currentTimeMillis())} دیگر",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
            if (account.reason.isNotBlank() && health.tone == FirefoxLabels.HealthTone.ERROR) {
                Spacer(Modifier.height(6.dp))
                Text(account.reason, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (account.needsSignIn) {
                    Button(onClick = { viewModel.reSignIn(account) }, enabled = !state.busy) {
                        Text("ورود دوباره")
                    }
                } else if (!account.active) {
                    OutlinedButton(onClick = { viewModel.activate(account.id) }, enabled = !state.busy) {
                        Text("فعال‌سازی")
                    }
                }
                OutlinedButton(onClick = { viewModel.refreshQuota(account.id) }, enabled = !state.busy) {
                    Text("به‌روزرسانی سهمیه")
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = { viewModel.moveAccount(account.id, -1) },
                    enabled = !state.busy && account.position > 1,
                ) { Text("بالا") }
                TextButton(
                    onClick = { viewModel.moveAccount(account.id, 1) },
                    enabled = !state.busy && account.position in 1 until state.accounts.size,
                ) { Text("پایین") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { viewModel.remove(account.id) }, enabled = !state.busy) {
                    Text("حذف از این گوشی")
                }
            }
        }
    }
}

@Composable
private fun BackupCard(state: FirefoxHubViewModel.UiState, viewModel: FirefoxHubViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val bytes = viewModel.exportBackupBytes() ?: return@launch
                withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    }
                }
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val bytes = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }.getOrNull()
                }
                if (bytes != null && bytes.isNotEmpty()) viewModel.importBackup(bytes)
            }
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("بکاپ حساب‌ها", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(
                "فایل بکاپ نشست حساب‌ها را دارد؛ مثل رمز نگهش دار و جایی نفرست. " +
                    "واردکردن، حساب‌های داخل فایل را به همین گوشی اضافه می‌کند.",
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { exportLauncher.launch("firefox-accounts-backup.zip") },
                    enabled = !state.busy && state.accounts.isNotEmpty(),
                ) { Text("گرفتن بکاپ") }
                OutlinedButton(
                    onClick = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
                    enabled = !state.busy,
                ) { Text("واردکردن بکاپ") }
            }
        }
    }
}

// ---------------------------------------------------------------- locations

private fun LazyListScope.locationsSection(
    state: FirefoxHubViewModel.UiState,
    viewModel: FirefoxHubViewModel,
) {
    item(key = "locations_head") {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("کشور خروجی", fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "تأخیر هر لبه با تست واقعی سنجیده می‌شود؛ اتصال یک‌ضربه‌ای هم قبل از " +
                        "شروع همهٔ لبه‌ها را تست می‌کند.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.pingAll() },
                        enabled = !state.pinging,
                        modifier = Modifier.weight(1f),
                    ) { Text(if (state.pinging) "در حال سنجش…" else "سنجش همهٔ کشورها") }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { viewModel.selectLocation("") },
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("پیشنهادی") }
                    OutlinedButton(
                        onClick = { viewModel.selectLocation("fastest") },
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("سریع‌ترین") }
                }
                ToggleRow(
                    title = "بهترین مکان خودکار",
                    subtitle = "فقط هنگام قطع یا افت شدید جابه‌جا می‌شود؛ وسط دانلود و " +
                        "تماشا هرگز، و قفل کشور و علاقه‌مندی‌ها را رعایت می‌کند.",
                    checked = state.autoBest,
                    enabled = true,
                ) { viewModel.setAutoBest(it) }
                if (state.countryLock.isNotBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "قفل کشور: ${state.countryLock}",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { viewModel.setCountryLock("") }) { Text("برداشتن قفل") }
                    }
                }
            }
        }
    }
    val sorted = state.locations.sortedWith(
        compareByDescending<FirefoxEngineApi.Location> { it.ok }
            .thenBy { if (it.pingMs > 0) it.pingMs else Long.MAX_VALUE }
            .thenByDescending { it.recommended }
            .thenBy { it.name },
    )
    items(sorted, key = { it.code }) { location ->
        LocationRow(location, state, viewModel)
    }
    if (state.locations.isEmpty()) {
        item(key = "locations_empty") {
            Text(
                "فهرست کشورها هنوز از موتور نیامده؛ «سنجش همهٔ کشورها» را بزن.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun LocationRow(
    location: FirefoxEngineApi.Location,
    state: FirefoxHubViewModel.UiState,
    viewModel: FirefoxHubViewModel,
) {
    val selection = state.live?.selection.orEmpty()
    val isCurrent = selection.equals(location.code, true) ||
        (selection.isBlank() && location.recommended)
    val isFavorite = location.code.uppercase() in state.favorites
    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    location.name.ifBlank { location.code } +
                        (if (location.city.isNotBlank()) " — ${location.city}" else "") +
                        (if (location.recommended) " (پیشنهادی)" else ""),
                    fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                )
                Text(
                    when {
                        location.ok -> "${location.pingMs} ms" +
                            (if (location.jitterMs > 0) " — نوسان ${location.jitterMs} ms" else "")
                        location.error.isNotBlank() -> "پاسخ نداد"
                        else -> "سنجیده نشده"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (location.error.isNotBlank() && !location.ok) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
            }
            TextButton(onClick = { viewModel.toggleFavorite(location.code) }) {
                Text(if (isFavorite) "★" else "☆")
            }
            TextButton(
                onClick = {
                    viewModel.setCountryLock(
                        if (state.countryLock.equals(location.code, true)) "" else location.code,
                    )
                },
            ) {
                Text(if (state.countryLock.equals(location.code, true)) "قفل است" else "قفل")
            }
            if (isCurrent) {
                Text(
                    "فعال",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            } else {
                OutlinedButton(
                    onClick = { viewModel.selectLocation(location.code) },
                    enabled = !state.busy,
                ) { Text("انتخاب") }
            }
        }
    }
}
