package com.v2ray.ang.omni.panel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.v2ray.ang.R
import com.v2ray.ang.omni.engines.EngineActivity
import com.v2ray.ang.omni.engines.EngineButton
import com.v2ray.ang.omni.engines.EngineCard
import com.v2ray.ang.omni.engines.EngineField
import com.v2ray.ang.omni.engines.EngineNote
import com.v2ray.ang.omni.engines.EngineOutlinedButton
import com.v2ray.ang.omni.engines.EngineProof
import com.v2ray.ang.omni.engines.EngineScreen
import com.v2ray.ang.omni.engines.EngineStatus
import com.v2ray.ang.ui.mobile.compose.OmniAlertDialog as AlertDialog
import com.v2ray.ang.ui.mobile.compose.OmniTextButton as TextButton
import kotlinx.coroutines.launch
import java.io.File

/**
 * «پنل من» — the Omni panel inside the app: connect your own Cloudflare
 * account, list your panels, create a new one, sign in directly,
 * WARP/MASQUE studio, relays, guardian health/repair (1101), backup,
 * update, rollback, temporary password and delete. Panel operations
 * live only here and in the panel.
 *
 * The live panel is never harmed from here: listing, health
 * and direct sign-in are read-only; creation only makes a new worker on the
 * connected account; destructive operations act only on the panel picked
 * and confirmed here, after a backup.
 */
class OmniPanelActivity : EngineActivity() {
    @Composable
    override fun ScreenContent() {
        OmniPanelScreen(
            onBack = { finish() },
            onConnect = { guid -> connect(guid) },
        )
    }
}

private enum class ConfirmKind { CREATE, REPAIR, UPDATE, ROLLBACK, DELETE, TEMP_PASSWORD }

@Composable
private fun OmniPanelScreen(onBack: () -> Unit, onConnect: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { PanelStore(context) }

    var tokenInput by remember { mutableStateOf("") }
    var hasToken by remember { mutableStateOf(store.cloudflareToken().isNotBlank()) }
    var panels by remember { mutableStateOf(store.panels()) }
    var selectedId by remember { mutableStateOf(panels.firstOrNull()?.id ?: "") }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val stages = remember { mutableStateListOf<String>() }

    var newWorkerName by remember { mutableStateOf("") }
    var newAdminUser by remember { mutableStateOf("admin") }
    var newAdminPass by remember { mutableStateOf("") }
    var manualUrl by remember { mutableStateOf("") }
    var manualUser by remember { mutableStateOf("admin") }
    var manualPass by remember { mutableStateOf("") }

    var webPanel by remember { mutableStateOf<OwnedPanel?>(null) }
    var webCookie by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<ConfirmKind?>(null) }
    var deleteDatabaseToo by remember { mutableStateOf(false) }

    var subscriptionUrl by remember { mutableStateOf("") }
    var studioText by remember { mutableStateOf("") }
    var relayText by remember { mutableStateOf("") }
    var exitEndpoint by remember { mutableStateOf("") }

    val selected = panels.firstOrNull { it.id == selectedId }

    fun refreshPanels() {
        panels = store.panels()
        if (panels.none { it.id == selectedId }) {
            selectedId = panels.firstOrNull()?.id ?: ""
        }
    }

    fun fail(error: Exception) {
        status = "ناموفق: ${error.message ?: error.javaClass.simpleName}"
    }

    fun run(work: suspend () -> String) {
        busy = true
        stages.clear()
        scope.launch {
            try {
                status = work()
            } catch (error: Exception) {
                fail(error)
            } finally {
                busy = false
                refreshPanels()
            }
        }
    }

    fun provisioner(): PanelProvisioner {
        val token = store.cloudflareToken()
        if (token.isBlank()) throw PanelException("اول توکن Cloudflare خودتان را وصل کنید")
        return PanelProvisioner(context, CloudflareApi(token))
    }

    /**
     * One sign-in for the whole screen: the session direct entry captured,
     * or the stored admin password. Whichever works is saved back
     * (encrypted) so studio, relays and backup never say «وارد نشده‌ای»
     * right after the user signed in through the panel page.
     */
    suspend fun signedInApi(panel: OwnedPanel): PanelApi {
        val current = store.panels().firstOrNull { it.id == panel.id } ?: panel
        if (current.sessionCookie.isNotBlank()) {
            val restored = PanelApi(current.baseUrl, current.sessionCookie)
            if (restored.sessionIsAdmin()) return restored
        }
        if (current.adminPassword.isBlank()) {
            throw PanelException(
                "هنوز به این پنل وارد نشده‌اید؛ یک بار «ورود مستقیم» را بزنید و وارد شوید " +
                    "تا نشستتان ذخیره شود، یا پنل را با رمز مدیرش اضافه کنید"
            )
        }
        val api = PanelApi(current.baseUrl)
        val login = api.login(current.adminUsername, current.adminPassword)
        val cookie = api.sessionCookiePair()
        if (cookie.isNotBlank()) {
            store.replace(
                current.copy(
                    sessionCookie = cookie,
                    adminUsername = login.str("username")
                        .ifBlank { current.adminUsername },
                )
            )
            refreshPanels()
        }
        return api
    }

    suspend fun prove(name: String) {
        when (val proof = EngineProof.awaitTraffic(context, 90_000L)) {
            is EngineProof.Result.Proven -> {
                status = proof.exit?.let { "وصل شد. ترافیک $name ثابت شد، خروجی ${it.ip} (${it.country})" }
                    ?: "وصل شد. ترافیک $name ثابت شد."
            }
            EngineProof.Result.Unprovable ->
                status = "پروفایل وصل شد ولی پروکسی محلی خاموش است و ترافیک قابل اثبات نیست."
            EngineProof.Result.TimedOut ->
                status = "ناموفق: ${EngineProof.lastFailure?.takeIf { it.isNotBlank() } ?: "ترافیکی از تونل رد نشد"}"
        }
    }

    if (webPanel != null) {
        PanelWebView(
            baseUrl = webPanel!!.baseUrl,
            sessionCookiePair = webCookie,
            onSession = { cookie ->
                val panel = webPanel
                if (panel != null && cookie.isNotBlank() &&
                    panel.sessionCookie != cookie
                ) {
                    store.replace(panel.copy(sessionCookie = cookie))
                    refreshPanels()
                }
            },
            onConnect = { guid -> onConnect(guid) },
            onClose = { webPanel = null; webCookie = "" },
        )
        return
    }

    EngineScreen(title = stringResource(R.string.title_omni_my_panel), onBack = onBack) {
        EngineNote(
            "پنل Omni داخل خود اپ؛ کار پنل فقط با اپ و خود پنل است. پنل زنده دست نمی‌خورد: " +
                "فهرست، سلامت و ورود مستقیم فقط خواندنی‌اند؛ ساخت پنل فقط روی حساب خودتان و با تأیید " +
                "صریح شما یک ورکر تازه می‌سازد؛ ترمیم و آپدیت و حذف فقط روی پنلی که اینجا انتخاب و " +
                "تأیید کنید و بعد از بکاپ انجام می‌شوند."
        )
        if (busy) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.width(22.dp).height(22.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text("در حال انجام…", style = MaterialTheme.typography.bodyMedium)
            }
        }
        stages.forEach { EngineNote(it) }
        EngineStatus(status)

        // ── حساب Cloudflare ──────────────────────────────────────────────
        EngineCard {
            EngineNote("حساب Cloudflare شما")
            if (hasToken) {
                EngineNote("توکن وصل است و رمزنگاری‌شده روی همین گوشی ذخیره شده؛ هیچ‌جا نمایش داده یا لاگ نمی‌شود.")
                EngineOutlinedButton("قطع توکن از اپ", enabled = !busy) {
                    store.forgetCloudflareToken()
                    hasToken = false
                    status = "توکن از اپ پاک شد. پنل‌های ذخیره‌شده سر جایشان ماندند."
                }
            } else {
                EngineField(tokenInput, { tokenInput = it }, "توکن API کلودفلر", password = true)
                EngineNote(
                    "توکن باید دسترسی Workers و D1 و KV روی حساب خودتان داشته باشد. " +
                        "رمزنگاری‌شده روی گوشی ذخیره می‌شود و فقط به api.cloudflare.com می‌رود."
                )
                EngineButton("وصل کردن توکن", enabled = !busy && tokenInput.isNotBlank()) {
                    val token = tokenInput.trim()
                    if (!PanelLogic.validToken(token)) {
                        status = "ناموفق: ساختار توکن معتبر نیست"
                    } else {
                        run {
                            val cf = CloudflareApi(token)
                            cf.verifyToken()
                            val accounts = cf.accounts()
                            store.saveCloudflareToken(token)
                            hasToken = true
                            tokenInput = ""
                            "توکن وصل شد. حساب‌های در دسترس: " +
                                accounts.joinToString { it.name }.ifBlank { "—" }
                        }
                    }
                }
            }
            EngineOutlinedButton("ساخت توکن خودکار Omni (قالب آماده)", enabled = !busy) {
                runCatching {
                    context.startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse(PanelLogic.CLOUDFLARE_TOKEN_TEMPLATE_URL),
                        )
                    )
                }.onFailure {
                    status = "ناموفق: مرورگر برای باز کردن صفحهٔ ساخت توکن پیدا نشد"
                }
            }
            EngineNote(
                    "صفحهٔ ساخت توکن Cloudflare با دسترسی‌های آماده باز می‌شود " +
                    "(Workers Scripts: Edit و Workers KV Storage: Edit و D1: Edit و " +
                    "Account Settings: Read و Account Analytics: Read). فقط پایین صفحه " +
                    "«Continue to summary» و بعد «Create Token» را بزنید، توکن را کپی کنید " +
                    "و همین‌جا بچسبانید."
            )
        }

        // ── فهرست پنل‌ها و سلامت ────────────────────────────────────────
        EngineCard {
            EngineNote("پنل‌های من")
            EngineButton("فهرست پنل‌ها از حسابم", enabled = !busy && hasToken) {
                run {
                    val found = provisioner().discoverPanels()
                    val known = store.panels().associateBy { it.id }
                    found.forEach { panel ->
                        val old = known[panel.id]
                        store.replace(
                            panel.copy(
                                adminUsername = old?.adminUsername ?: panel.adminUsername,
                                adminPassword = old?.adminPassword ?: panel.adminPassword,
                                sessionCookie = old?.sessionCookie ?: panel.sessionCookie,
                                createdByApp = old?.createdByApp ?: false,
                                lastHealth = old?.lastHealth ?: "",
                                lastCheckedAt = old?.lastCheckedAt ?: 0L,
                            )
                        )
                    }
                    refreshPanels()
                    if (found.isEmpty()) {
                        "پنلی روی حساب شما پیدا نشد. از بخش «ساخت پنل تازه» یکی بسازید."
                    } else {
                        "${found.size} پنل روی حساب شما پیدا و ذخیره شد."
                    }
                }
            }
            if (panels.isEmpty()) {
                EngineNote("هنوز پنلی ذخیره نشده است.")
            }
            panels.forEach { panel ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        (if (panel.id == selectedId) "● " else "○ ") + panel.workerName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    EngineNote(panel.baseUrl)
                    if (panel.lastHealth.isNotBlank()) {
                        EngineNote("آخرین سلامت: ${PanelHealth(panel.lastHealth, false, false, false, 0, 0, "").persian()}")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { selectedId = panel.id }, enabled = !busy) {
                            Text("انتخاب")
                        }
                        TextButton(
                            onClick = {
                                run {
                                    val health = PanelApi.health(panel.baseUrl)
                                    store.replace(
                                        panel.copy(
                                            lastHealth = health.state,
                                            lastCheckedAt = health.checkedAt,
                                        )
                                    )
                                    "سلامت ${panel.workerName}: ${health.persian()}" +
                                        (if (health.version.isNotBlank()) " — نسخه ${health.version}" else "") +
                                        (if (health.detail.isNotBlank()) " — ${health.detail}" else "")
                                }
                            },
                            enabled = !busy,
                        ) { Text("سلامت زنده") }
                        TextButton(
                            onClick = {
                                run {
                                    webCookie = runCatching {
                                        signedInApi(panel).sessionCookiePair()
                                    }.getOrDefault("")
                                    webPanel = panel
                                    "ورود مستقیم به ${panel.workerName} باز شد."
                                }
                            },
                            enabled = !busy,
                        ) { Text("ورود مستقیم") }
                        TextButton(
                            onClick = {
                                store.remove(panel.id)
                                refreshPanels()
                                status = "پنل از فهرست اپ برداشته شد؛ خود پنل روی Cloudflare دست نخورد."
                            },
                            enabled = !busy,
                        ) { Text("برداشتن از اپ") }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            EngineNote("افزودن پنل موجود با آدرس و رمز مدیرش (برای مدیریت و ورود مستقیم):")
            EngineField(manualUrl, { manualUrl = it }, "آدرس پنل")
            EngineField(manualUser, { manualUser = it }, "نام کاربری مدیر")
            EngineField(manualPass, { manualPass = it }, "رمز مدیر", password = true)
            EngineOutlinedButton("افزودن این پنل", enabled = !busy && manualUrl.isNotBlank()) {
                val base = PanelLogic.normalizeBaseUrl(manualUrl)
                if (base == null) {
                    status = "ناموفق: آدرس پنل معتبر نیست"
                } else {
                    run {
                        val health = PanelApi.health(base)
                        // Verify the admin sign-in before saving anything:
                        // a wrong username/password saved silently was why
                        // every later section said «ورود ناموفق».
                        var cookie = ""
                        var verifiedUser = manualUser.trim().ifBlank { "admin" }
                        if (manualPass.isNotBlank()) {
                            val api = PanelApi(base)
                            val login = api.login(verifiedUser, manualPass)
                            cookie = api.sessionCookiePair()
                            verifiedUser = login.str("username").ifBlank { verifiedUser }
                        }
                        val workerName = PanelLogic.workerNameOf(base)
                            ?: base.substringAfter("://").substringBefore('.')
                        val existing = store.panels().firstOrNull {
                            it.baseUrl == base || it.workerName == workerName
                        }
                        val panel = OwnedPanel(
                            workerName = workerName,
                            accountId = existing?.accountId
                                ?: selected?.accountId ?: "",
                            baseUrl = base,
                            databaseId = existing?.databaseId ?: "",
                            adminUsername = verifiedUser,
                            adminPassword = manualPass.ifBlank {
                                existing?.adminPassword ?: ""
                            },
                            sessionCookie = cookie.ifBlank {
                                existing?.sessionCookie ?: ""
                            },
                            createdByApp = existing?.createdByApp ?: false,
                            lastHealth = health.state,
                            lastCheckedAt = health.checkedAt,
                        )
                        store.replace(panel)
                        selectedId = panel.id
                        manualPass = ""
                        if (cookie.isNotBlank()) {
                            "پنل اضافه و ورود مدیر تأیید شد. سلامت: ${health.persian()}"
                        } else {
                            "پنل اضافه شد. سلامت: ${health.persian()} — " +
                                "برای بخش‌های داخلی یک بار «ورود مستقیم» را بزنید."
                        }
                    }
                }
            }
        }

        // ── ساخت پنل تازه ───────────────────────────────────────────────
        EngineCard {
            EngineNote("ساخت پنل تازه روی حساب خودتان")
            EngineNote(
                    "ورکر پنل با آخرین نسخهٔ منتشرشدهٔ پنل و دیتابیس D1 روی حساب خودتان " +
                    "ساخته می‌شود؛ برای آپدیت‌های بعدی پنل نسخهٔ تازهٔ اپ لازم نیست. " +
                    "اگر نامی از قبل باشد، هیچ‌چیز بازنویسی نمی‌شود."
            )
            EngineField(newWorkerName, { newWorkerName = it }, "نام ورکر (انگلیسی کوچک)")
            EngineField(newAdminUser, { newAdminUser = it }, "نام کاربری مدیر")
            EngineField(newAdminPass, { newAdminPass = it }, "رمز مدیر (حداقل ۱۰ کاراکتر)", password = true)
            EngineButton(
                "ساخت پنل تازه",
                enabled = !busy && hasToken && newWorkerName.isNotBlank() &&
                    PanelLogic.validNewAdminPassword(newAdminPass),
            ) { confirm = ConfirmKind.CREATE }
        }

        // ── اشتراک خوددرمان ─────────────────────────────────────────────
        EngineCard {
            EngineNote("اشتراک خوددرمان")
            EngineNote(
                "لینک اشتراک پنل را بگذارید؛ کانفیگ‌های مرده با تست سلامت مسیر حذف " +
                    "می‌شوند و سالم‌ترین کانفیگ مستقیم داخل Omni وصل می‌شود."
            )
            EngineField(subscriptionUrl, { subscriptionUrl = it }, "لینک اشتراک")
            EngineButton(
                "گرفتن اشتراک و اتصال کانفیگ سالم",
                enabled = !busy && subscriptionUrl.isNotBlank(),
            ) {
                busy = true
                scope.launch {
                    try {
                        val body = PanelApi.fetchSubscription(subscriptionUrl)
                        val all = PanelLogic.subscriptionConfigs(body)
                        if (all.isEmpty()) {
                            throw PanelException("در این اشتراک کانفیگ قابل خواندنی نیست")
                        }
                        stages.clear()
                        stages += "سلامت ${all.size} کانفیگ اشتراک سنجیده می‌شود…"
                        val healthy = PanelConnect.healthyMap(all)
                        val chosen = PanelLogic.subscriptionConfigs(body, healthy)
                        val dead = all.size - chosen.size
                        stages += if (dead > 0) {
                            "$dead کانفیگ مرده از اشتراک حذف شد."
                        } else {
                            "کانفیگ مرده‌ای در اشتراک نبود."
                        }
                        val first = chosen.first()
                        val guid = PanelConnect.saveLink(first)
                        onConnect(guid)
                        prove(first.label)
                    } catch (error: Exception) {
                        fail(error)
                    } finally {
                        busy = false
                    }
                }
            }
        }

        if (selected != null) {
            val panel = selected

            // ── ورود به پنل ─────────────────────────────────────────────
            // Users live inside the panel itself (Ali's order): no user
            // status/create here, the full panel opens in-app instead.
            EngineCard {
                EngineNote("پنل «${panel.workerName}»")
                EngineNote(
                    "کاربران و کانفیگ‌ها داخل خود پنل هستند؛ از ورود مستقیم بازش کنید. " +
                        "نشستی که آنجا می‌گیرید برای استودیو و رله‌ها و بکاپ همین‌جا هم کار می‌کند."
                )
                EngineButton("ورود مستقیم به پنل", enabled = !busy) {
                    run {
                        webCookie = runCatching { signedInApi(panel).sessionCookiePair() }
                            .getOrDefault(panel.sessionCookie)
                        webPanel = panel
                        "ورود مستقیم به ${panel.workerName} باز شد."
                    }
                }
            }

            // ── مسیر خروج و رله‌ها ──────────────────────────────────────
            EngineCard {
                EngineNote("مسیر خروج و رله‌ها")
                EngineButton("وضعیت رله‌ها و مسیر خروج", enabled = !busy) {
                    run {
                        val api = signedInApi(panel)
                        val bridges = runCatching { api.bridges() }.getOrNull()
                        val vercel = runCatching { api.vercelRelays() }.getOrNull()
                        val mesh = runCatching { api.meshBoard() }.getOrNull()
                        if (bridges == null && vercel == null && mesh == null) {
                            throw PanelException(
                                "پنل وضعیت رله‌ها را جواب نداد؛ اول «ورود مستقیم» را بزنید " +
                                    "و وارد شوید، بعد دوباره تلاش کنید"
                            )
                        }
                        relayText = PanelLogic.relaySummary(bridges, vercel, mesh)
                        "وضعیت رله‌ها و مسیر خروج گرفته شد."
                    }
                }
                if (relayText.isNotBlank()) EngineNote(relayText)
                EngineField(
                    exitEndpoint, { exitEndpoint = it },
                    "اندپوینت خروج WARP (IP:port، مثل 162.159.192.1:2408)",
                )
                EngineOutlinedButton(
                    "ثبت مسیر خروج روی پنل",
                    enabled = !busy && exitEndpoint.isNotBlank(),
                ) {
                    run {
                        val api = signedInApi(panel)
                        val probe = runCatching {
                            api.meshExitProbe(exitEndpoint.trim())
                        }.getOrNull()
                        api.meshApply(exitEndpoint.trim())
                        val alive = probe?.bool("alive", false) == true
                        "مسیر خروج روی پنل ثبت شد" +
                            if (alive) " و اندپوینت از ورکر جواب داد."
                            else "؛ اندپوینت از ورکر جواب نداد، اگر وصل نشد اندپوینت دیگری بگذارید."
                    }
                }
                EngineOutlinedButton("ساخت و مدیریت رله‌ها داخل پنل", enabled = !busy) {
                    run {
                        webCookie = runCatching { signedInApi(panel).sessionCookiePair() }
                            .getOrDefault(panel.sessionCookie)
                        webPanel = panel
                        "نمای کامل پنل برای رله‌ها باز شد."
                    }
                }
            }

            // ── استودیو WARP و MASQUE ───────────────────────────────────
            EngineCard {
                EngineNote("استودیو WARP و MASQUE")
                EngineButton("وضعیت WARP و MASQUE", enabled = !busy) {
                    run {
                        val api = signedInApi(panel)
                        val warp = api.warpStatus()
                        val masque = api.masqueStatus()
                        studioText = "WARP: " +
                            if (warp.bool("needsKey", true)) "کلید ندارد" else "کلید آماده است" +
                            " — MASQUE: " +
                            if (masque.bool("needsKey", true)) "کلید ندارد" else "کلید آماده است"
                        "وضعیت استودیو گرفته شد."
                    }
                }
                if (studioText.isNotBlank()) EngineNote(studioText)
                EngineButton("ساخت کانفیگ WARP و اتصال در Omni", enabled = !busy) {
                    busy = true
                    scope.launch {
                        try {
                            val api = signedInApi(panel)
                            var account = api.warpStatus().obj("account")
                            if (account == null || account.str("privateKey").isBlank()) {
                                account = api.warpGenerate().obj("account")
                            }
                            val guid = PanelConnect.saveWarp(
                                account ?: throw PanelException("حساب WARP برنگشت")
                            )
                            onConnect(guid)
                            prove("WARP")
                        } catch (error: Exception) {
                            fail(error)
                        } finally {
                            busy = false
                        }
                    }
                }
                EngineButton("ساخت کانفیگ MASQUE و اتصال در Omni", enabled = !busy) {
                    busy = true
                    scope.launch {
                        try {
                            val api = signedInApi(panel)
                            if (api.masqueStatus().bool("needsKey", true)) {
                                api.masqueRegister()
                            }
                            val generated = api.masqueGenerate()
                            val guid = PanelConnect.saveMasqueGenerated(generated)
                            onConnect(guid)
                            prove("MASQUE")
                        } catch (error: Exception) {
                            fail(error)
                        } finally {
                            busy = false
                        }
                    }
                }
            }

            // ── نگهبان و عملیات پنل ─────────────────────────────────────
            EngineCard {
                EngineNote("نگهبان و عملیات پنل «${panel.workerName}»")
                EngineButton("نگهبان: سلامت‌سنجی زنده", enabled = !busy) {
                    run {
                        val health = PanelApi.health(panel.baseUrl)
                        store.replace(
                            panel.copy(
                                lastHealth = health.state,
                                lastCheckedAt = health.checkedAt,
                            )
                        )
                        "نگهبان: سلامت ${panel.workerName}: ${health.persian()}" +
                            (if (health.version.isNotBlank()) " — نسخه ${health.version}" else "") +
                            (if (health.detail.isNotBlank()) " — ${health.detail}" else "")
                    }
                }
                EngineButton(
                    "نگهبان: ترمیم و رفع 1101 (خودکار، با بکاپ)",
                    enabled = !busy && hasToken,
                ) { confirm = ConfirmKind.REPAIR }
                EngineButton("بکاپ دیتابیس پنل", enabled = !busy) {
                    run {
                        val api = signedInApi(panel)
                        val payload = api.backup()
                        val dir = File(context.cacheDir, "omni-panel").apply { mkdirs() }
                        val file = File(
                            dir,
                            "omni-backup-${panel.workerName}-${System.currentTimeMillis()}.json",
                        )
                        file.writeText(payload)
                        val uri = FileProvider.getUriForFile(
                            context, "${context.packageName}.cache", file,
                        )
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "application/json"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(share, "بکاپ پنل"))
                        "بکاپ گرفته شد (${PanelLogic.formatBytes(file.length())}) و برای ذخیره/اشتراک باز شد."
                    }
                }
                EngineOutlinedButton("آپدیت به آخرین نسخه", enabled = !busy && hasToken) {
                    confirm = ConfirmKind.UPDATE
                }
                EngineOutlinedButton("بازگشت به نسخهٔ قبلی", enabled = !busy && hasToken) {
                    confirm = ConfirmKind.ROLLBACK
                }
                EngineOutlinedButton("صدور رمز موقت مدیر", enabled = !busy && hasToken) {
                    confirm = ConfirmKind.TEMP_PASSWORD
                }
                EngineOutlinedButton("حذف پنل از Cloudflare", enabled = !busy && hasToken) {
                    deleteDatabaseToo = false
                    confirm = ConfirmKind.DELETE
                }
            }
        }
    }

    confirm?.let { kind ->
        val panel = selected
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = {
                Text(
                    when (kind) {
                        ConfirmKind.CREATE -> "ساخت پنل تازه"
                        ConfirmKind.REPAIR -> "ترمیم و رفع 1101"
                        ConfirmKind.UPDATE -> "آپدیت پنل"
                        ConfirmKind.ROLLBACK -> "بازگشت به نسخهٔ قبلی"
                        ConfirmKind.DELETE -> "حذف پنل"
                        ConfirmKind.TEMP_PASSWORD -> "صدور رمز موقت"
                    }
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        when (kind) {
                            ConfirmKind.CREATE ->
                                "یک ورکر و دیتابیس تازه با نام «$newWorkerName» روی حساب Cloudflare " +
                                    "خودتان ساخته می‌شود. هیچ پنل موجودی دست نمی‌خورد."
                            ConfirmKind.REPAIR ->
                                "نگهبان اول سلامت را می‌سنجد؛ اگر پنل سالم بود دست نمی‌خورد. " +
                                    "اگر سالم نبود، اول بکاپ گرفته و بررسی می‌شود، بعد ورکر " +
                                    "«${panel?.workerName}» درجا بازنشر می‌شود تا دیتابیس، کاربران، " +
                                    "لینک‌ها و همهٔ سکرت‌ها بمانند. فقط اگر بازنشر درجا جواب نداد، " +
                                    "ورکر روی همان دیتابیس از نو ساخته می‌شود."
                            ConfirmKind.UPDATE ->
                                "آخرین نسخهٔ پنل روی ورکر «${panel?.workerName}» منتشر می‌شود و " +
                                    "پنل مستقیم از همان ورکر باز می‌شود؛ دیتابیس، کاربران و " +
                                    "سکرت‌ها می‌مانند و قبلش بکاپ گرفته می‌شود. برای آپدیت پنل " +
                                    "دیگر نسخهٔ تازهٔ اپ لازم نیست."
                            ConfirmKind.ROLLBACK ->
                                "«${panel?.workerName}» به نسخهٔ قبلی منتشرشده برمی‌گردد."
                            ConfirmKind.DELETE ->
                                "ورکر «${panel?.workerName}» از Cloudflare حذف می‌شود. این کار برگشت ندارد."
                            ConfirmKind.TEMP_PASSWORD ->
                                "رمز مدیر «${panel?.workerName}» عوض می‌شود و نشست‌های فعلی بسته " +
                                    "می‌شوند. رمز تازه یک بار اینجا نشان داده می‌شود."
                        }
                    )
                    if (kind == ConfirmKind.DELETE) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.Checkbox(
                                checked = deleteDatabaseToo,
                                onCheckedChange = { deleteDatabaseToo = it },
                            )
                            Text("دیتابیس D1 هم حذف شود (کاربران و لینک‌ها برنمی‌گردند)")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirm = null
                        when (kind) {
                            ConfirmKind.CREATE -> run {
                                val created = provisioner().createPanel(
                                    newWorkerName.trim(),
                                    newAdminUser.trim().ifBlank { "admin" },
                                    newAdminPass,
                                ) { stage -> stages += stage }
                                store.replace(created)
                                selectedId = created.id
                                newAdminPass = ""
                                "پنل تازه ساخته شد: ${created.baseUrl} — سلامت: " +
                                    PanelHealth(created.lastHealth, false, false, false, 0, 0, "").persian()
                            }
                            ConfirmKind.REPAIR -> if (panel != null) run {
                                provisioner().guardian(panel, repairIfNeeded = true) { stage ->
                                    stages += stage
                                }
                            }
                            ConfirmKind.UPDATE -> if (panel != null) run {
                                provisioner().updatePanel(panel) { stage -> stages += stage }
                            }
                            ConfirmKind.ROLLBACK -> if (panel != null) run {
                                provisioner().rollbackPanel(panel)
                            }
                            ConfirmKind.DELETE -> if (panel != null) run {
                                val result = provisioner().deletePanel(panel, deleteDatabaseToo)
                                store.remove(panel.id)
                                result
                            }
                            ConfirmKind.TEMP_PASSWORD -> if (panel != null) run {
                                val password = provisioner().temporaryPassword(panel)
                                val clipboard = context.getSystemService(
                                    Context.CLIPBOARD_SERVICE,
                                ) as ClipboardManager
                                clipboard.setPrimaryClip(
                                    ClipData.newPlainText("omni-panel-temp", password)
                                )
                                store.replace(panel.copy(adminPassword = password, sessionCookie = ""))
                                "رمز موقت مدیر ساخته و کپی شد: $password — " +
                                    "بعد از ورود از داخل پنل عوضش کنید."
                            }
                        }
                    }
                ) { Text("تأیید و انجام") }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }) { Text("انصراف") }
            },
        )
    }
}
