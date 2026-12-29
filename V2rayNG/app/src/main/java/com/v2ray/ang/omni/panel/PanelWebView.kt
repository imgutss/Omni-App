package com.v2ray.ang.omni.panel

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.omni.engines.EngineProof
import com.v2ray.ang.ui.mobile.compose.OmniTextButton as TextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * ورود مستقیم به پنل داخل اپ — the panel itself, full-screen, exactly
 * like the Firefox sign-in page (FirefoxWebSignIn), which renders fine
 * on this phone.
 *
 * History, so this is not "fixed" back into a black page:
 *  - 1.0.11: a plain WebView rendered the panel dashboard in-app. The
 *    only defect was the hamburger drawer: without the wide viewport
 *    the page laid out at desktop width, the mobile drawer rules never
 *    fired, and the sidebar landed under the dashboard.
 *  - 1.0.12–1.0.14: each round added a layer on top — a forced fixed
 *    drawer, injected CSS killing the panel's effects/animations, a
 *    loading overlay that hid the WebView until a JS probe passed,
 *    software layer rendering, cache/service-worker interception.
 *    The panel went fully black and stayed on loading on the phone,
 *    every time. Those layers were the bug, not the panel.
 *
 * So this page is deliberately plain: the WebView is visible from the
 * first frame, nothing covers it, rendering is the platform default.
 * The wide viewport (without overview zoom) makes the panel's own
 * mobile layout render.
 *
 *  - 1.0.16: restating the drawer stacking in CSS still left the
 *    drawer under the dashboard on the phone. CSS patching the
 *    WebView drawer is a dead end, so 1.0.17 does it a new way from
 *    zero: a NATIVE Compose menu drawn above the WebView (platform
 *    layering, not page compositing) lists every panel section and
 *    asks the panel itself to navigate ([PanelLogic.panelNavJs]).
 *    The broken in-page burger/sidebar are hidden
 *    ([PanelLogic.PANEL_HIDE_DRAWER_JS]); nothing else is touched.
 *
 * The admin session is handed back through [onSession] so the in-app
 * sections (studio, relays, backup) share the same sign-in.
 *
 * The native menu opens from the physical RIGHT edge: the app runs RTL,
 * so `Alignment.CenterEnd` painted it on the left (1.0.17, Ali's phone
 * report). [BiasAbsoluteAlignment] with bias +1 is the right edge in
 * either layout direction, and the menu content itself is forced RTL.
 *
 * «اتصال داخل Omni» buttons inside the panel are `omni://connect?…`
 * links, intercepted here. A `sub` link imports the user's subscription
 * into Omni and does not connect. An old `config` link is turned into a
 * profile through [PanelConnect], connected through [onConnect], and
 * «وصل شد» is shown only after [EngineProof] proves real traffic.
 *
 * The panel can also hand the subscription over directly through the
 * `window.OmniApp` bridge (`OmniApp.importSubscription(json)`): the sub
 * URL, its label, and the configs themselves. That path stores the
 * configs without fetching the sub from inside the app — the fetch is
 * what failed on the phone's network and left the group empty, while
 * the panel page had loaded fine. Status and group refresh are the
 * same as the `sub` link's.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun PanelWebView(
    baseUrl: String,
    sessionCookiePair: String,
    onSession: (String) -> Unit = {},
    onConnect: (String) -> Unit = {},
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var progress by remember { mutableIntStateOf(0) }
    var loadError by remember { mutableStateOf("") }
    var menuOpen by remember { mutableStateOf(false) }
    var connectStatus by remember { mutableStateOf("") }
    val webView = remember(attempt) { WebView(context) }

    /**
     * Imports one panel subscription into Omni — the `sub` link's path
     * when [configs] is null (the app fetches [url] itself), the
     * `window.OmniApp` bridge's when the panel handed its configs over
     * (stored directly, no fetch). Either way only this subscription,
     * under the panel's own label, and success is said only with configs
     * really stored. Then the main screen is told at once — without
     * this it kept showing the stale group list (empty «import sub»)
     * until the app was closed and reopened. Main thread only.
     */
    fun importPanelSubscription(url: String, label: String, configs: List<String>?) {
        val shownLabel = label.ifBlank { "پنل" }
        connectStatus = "در حال وارد کردن ساب «$shownLabel» به Omni…"
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (configs == null) {
                        AngConfigManager.importSubscriptionUrl(url, label)
                    } else {
                        AngConfigManager.importSubscriptionWithConfigs(url, label, configs)
                    }
                }
                SettingsChangeManager.makeSetupGroupTab()
                MessageHelper.sendMsg2UI(context, AppConfig.MSG_SERVERS_CHANGED, "")
                connectStatus = if (result.success) {
                    "ساب وارد Omni شد «$shownLabel» (${result.configCount} کانفیگ)"
                } else {
                    "ساب «$shownLabel» ساخته شد ولی کانفیگ‌هایش گرفته نشد؛ " +
                        "اتصال را بررسی کنید و دوباره «اتصال داخل Omni» را بزنید."
                }
            } catch (error: Exception) {
                connectStatus = "ناموفق: ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    /**
     * The `window.OmniApp` bridge the panel's «اتصال داخل Omni» calls
     * when it is there: one JSON string, `{"sub":…,"label":…,"configs":[…]}`,
     * configs possibly empty. Called on the WebView's bridge thread, so
     * the import itself is posted to the main scope, which runs it in IO
     * and reports exactly like the `sub` link.
     */
    val omniAppBridge = remember {
        object {
            @JavascriptInterface
            fun importSubscription(json: String) {
                val request = parsePanelImportRequest(json)
                scope.launch {
                    if (request == null) {
                        connectStatus =
                            "ناموفق: درخواست وارد کردن ساب از پنل خوانده نشد؛ " +
                                "دوباره «اتصال داخل Omni» را بزنید."
                    } else {
                        importPanelSubscription(request.sub, request.label, request.configs)
                    }
                }
            }
        }
    }

    /**
     * Panel «اتصال داخل Omni» link. A `sub` link only imports the
     * subscription (creating it and updating its configs) — no connect,
     * no [onConnect], no traffic proof. An old `config` link keeps the
     * profile → connect → prove-traffic path.
     */
    fun handleOmniConnect(url: String): Boolean {
        val omniLink = PanelLogic.parseOmniLink(url) ?: return false
        if (omniLink is PanelOmniLink.Subscription) {
            val sub = omniLink.link
            importPanelSubscription(sub.url, sub.label, configs = null)
            return true
        }
        val link = (omniLink as PanelOmniLink.Config).link
        connectStatus = "در حال اتصال «${link.label}» داخل Omni…"
        scope.launch {
            try {
                val guid = PanelConnect.saveLink(link)
                onConnect(guid)
                connectStatus = when (val proof = EngineProof.awaitTraffic(context, 90_000L)) {
                    is EngineProof.Result.Proven ->
                        proof.exit?.let {
                            "وصل شد. ترافیک «${link.label}» ثابت شد، خروجی ${it.ip} (${it.country})"
                        } ?: "وصل شد. ترافیک «${link.label}» ثابت شد."
                    EngineProof.Result.Unprovable ->
                        "پروفایل وصل شد ولی پروکسی محلی خاموش است و ترافیک قابل اثبات نیست."
                    EngineProof.Result.TimedOut ->
                        "ناموفق: ${EngineProof.lastFailure?.takeIf { it.isNotBlank() } ?: "ترافیکی از تونل رد نشد"}"
                }
            } catch (error: Exception) {
                connectStatus = "ناموفق: ${error.message ?: error.javaClass.simpleName}"
            }
        }
        return true
    }

    fun captureSession() {
        val cookie = PanelLogic.sessionCookieOf(
            CookieManager.getInstance().getCookie(baseUrl)
        )
        if (cookie.isNotBlank()) onSession(cookie)
    }

    DisposableEffect(attempt) {
        onDispose {
            runCatching { captureSession() }
            runCatching {
                webView.removeJavascriptInterface("OmniApp")
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.destroy()
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
            TextButton(onClick = { menuOpen = true }) { Text("☰ منوی پنل") }
            Text(
                "ورود مستقیم به پنل",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f).padding(top = 10.dp),
            )
            TextButton(
                onClick = {
                    loadError = ""
                    progress = 0
                    webView.reload()
                }
            ) { Text("تازه‌سازی") }
            TextButton(
                onClick = {
                    captureSession()
                    onClose()
                }
            ) { Text("بستن") }
        }
        if (progress in 1..99) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (connectStatus.isNotBlank()) {
            Text(
                connectStatus,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        if (loadError.isNotBlank()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text(
                    loadError,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        loadError = ""
                        progress = 0
                        attempt++
                    }
                ) { Text("تلاش دوباره") }
            }
        }
        // The WebView itself, visible from the first frame. Nothing
        // covers it: if the panel is slow, its own boot page shows,
        // exactly as in the phone browser.
        androidx.compose.runtime.key(attempt) {
            AndroidView(
                factory = {
                    val cookieManager = CookieManager.getInstance()
                    cookieManager.setAcceptCookie(true)
                    cookieManager.setAcceptThirdPartyCookies(webView, true)
                    if (sessionCookiePair.isNotBlank()) {
                        cookieManager.setCookie(
                            baseUrl,
                            "$sessionCookiePair; Path=/; Secure",
                        )
                        cookieManager.flush()
                    }
                    webView.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        loadsImagesAutomatically = true
                        // Honour the panel's viewport meta so its own
                        // phone layout (fixed hamburger drawer above
                        // the topbar) renders. No overview zoom: that
                        // shrinks the whole panel to its widest table.
                        useWideViewPort = true
                        loadWithOverviewMode = false
                        allowFileAccess = false
                        allowContentAccess = false
                    }
                    // The panel's «اتصال داخل Omni» hands its configs
                    // over through this bridge when it finds it, instead
                    // of only linking the sub for the app to fetch.
                    webView.addJavascriptInterface(omniAppBridge, "OmniApp")
                    webView.webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            progress = newProgress
                        }
                    }
                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val url = request?.url?.toString().orEmpty()
                            return url.startsWith("omni://", ignoreCase = true) &&
                                handleOmniConnect(url)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            url: String?,
                        ): Boolean =
                            url.orEmpty().startsWith("omni://", ignoreCase = true) &&
                                handleOmniConnect(url.orEmpty())

                        override fun onPageStarted(
                            view: WebView?,
                            url: String?,
                            favicon: Bitmap?,
                        ) {
                            loadError = ""
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            progress = 100
                            // Hide the broken in-page drawer only; the
                            // native menu above replaces it.
                            view?.evaluateJavascript(
                                PanelLogic.PANEL_HIDE_DRAWER_JS, null,
                            )
                            captureSession()
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?,
                        ) {
                            if (request?.isForMainFrame == true) {
                                progress = 100
                                loadError =
                                    "صفحهٔ پنل باز نشد " +
                                        "(${error?.description ?: "خطای شبکه"}). " +
                                        "اتصال اینترنت را بررسی کنید و «تلاش دوباره» را بزنید؛ " +
                                        "اگر خطای 1101 می‌بینید، از بخش عملیات " +
                                        "«ترمیم و رفع 1101» را بزنید."
                            }
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?,
                        ) {
                            if (request?.isForMainFrame == true &&
                                (errorResponse?.statusCode ?: 0) >= 400
                            ) {
                                progress = 100
                                loadError =
                                    "پنل خطای ${errorResponse?.statusCode} داد و صفحه " +
                                        "باز نشد. «تلاش دوباره» را بزنید؛ اگر خطای 1101 است، " +
                                        "از بخش عملیات «ترمیم و رفع 1101» را بزنید."
                            }
                        }

                        override fun onReceivedSslError(
                            view: WebView?,
                            handler: SslErrorHandler?,
                            error: android.net.http.SslError?,
                        ) {
                            handler?.cancel()
                            progress = 100
                            loadError =
                                "گواهی امنیتی پنل تأیید نشد و صفحه باز نشد. " +
                                    "اتصال و ساعت گوشی را بررسی کنید و «تلاش دوباره» را بزنید."
                        }

                        override fun onRenderProcessGone(
                            view: WebView?,
                            detail: RenderProcessGoneDetail?,
                        ): Boolean {
                            progress = 100
                            loadError =
                                "موتور نمایش صفحه متوقف شد. «تلاش دوباره» را بزنید " +
                                    "تا پنل از نو باز شود."
                            return true
                        }
                    }
                    webView.loadUrl(baseUrl)
                    webView
                },
                modifier = Modifier.fillMaxSize(),
            )

        }
    }
    // Native panel menu, drawn by Compose ABOVE the WebView. This is
    // the whole point of 1.0.17: platform layering cannot paint it
    // under the dashboard the way the in-page drawer did.
    if (menuOpen) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable { menuOpen = false }
        )
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Column(
            Modifier
                // Physical right edge in either layout direction; in
                // this RTL app CenterEnd was the LEFT edge.
                .align(BiasAbsoluteAlignment(1f, 0f))
                .fillMaxHeight()
                .width(288.dp)
                .background(MaterialTheme.colorScheme.surface)
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Row(Modifier.fillMaxWidth()) {
                Text(
                    "منوی پنل",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).padding(top = 10.dp),
                )
                TextButton(onClick = { menuOpen = false }) { Text("بستن") }
            }
            var lastGroup = ""
            for (view in PanelLogic.PANEL_VIEWS) {
                if (view.group != lastGroup) {
                    lastGroup = view.group
                    Spacer(Modifier.height(14.dp))
                    Text(
                        view.group,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    view.label,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            menuOpen = false
                            val js = PanelLogic.panelNavJs(view.id)
                            if (js.isNotBlank()) {
                                webView.evaluateJavascript(js, null)
                            }
                        }
                        .padding(vertical = 12.dp),
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                "خروج از پنل",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        menuOpen = false
                        webView.evaluateJavascript(
                            PanelLogic.PANEL_LOGOUT_JS, null,
                        )
                    }
                    .padding(vertical = 12.dp),
            )
        }
        }
    }
    }
}

/** One `OmniApp.importSubscription` call from the panel, read. */
internal data class PanelImportRequest(
    val sub: String,
    val label: String,
    val configs: List<String>,
)

/**
 * Reads the panel bridge's JSON — `{"sub":…,"label":…,"configs":[…]}` —
 * or null when it is not that: unparseable, or no sub URL to make the
 * group from. A missing label stays blank (the group naming falls back
 * as it does for a `sub` link) and a missing or empty `configs` stays
 * empty, which the import answers by fetching the sub as before.
 * Nothing here is logged: the sub URL carries its token.
 */
internal fun parsePanelImportRequest(json: String): PanelImportRequest? {
    val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
    val sub = root.optString("sub").trim()
    if (sub.isBlank()) return null
    val label = root.optString("label").trim()
    val array = root.optJSONArray("configs")
    val configs = buildList {
        if (array != null) {
            for (index in 0 until array.length()) {
                val config = array.optString(index).trim()
                if (config.isNotEmpty()) add(config)
            }
        }
    }
    return PanelImportRequest(sub, label, configs)
}
