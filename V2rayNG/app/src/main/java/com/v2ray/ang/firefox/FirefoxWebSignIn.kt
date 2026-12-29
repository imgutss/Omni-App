package com.v2ray.ang.firefox

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.v2ray.ang.ui.mobile.compose.OmniCard as Card
import com.v2ray.ang.ui.mobile.compose.OmniOutlinedButton as OutlinedButton
import com.v2ray.ang.ui.mobile.compose.OmniTextButton as TextButton
import org.json.JSONObject

/**
 * Sign-in on Mozilla's own page, inside the app.
 *
 * The page is accounts.firefox.com itself, so 2FA, email confirmation and challenges are
 * handled by Mozilla exactly as in a browser — including accounts with no password (Google /
 * Apple sign-in), which the direct email+password path cannot add. When the page finishes, it
 * reports the session through the WebChannel `fxaccounts:login` message (the same channel
 * Firefox desktop uses, asked for with `context=fx_desktop_v3`); a small injected listener
 * forwards only that message's email + session token to the engine, which exchanges it and
 * stores the account. The token is never logged, and the WebView's cookies/storage are wiped
 * when the page closes.
 *
 * Honest limit: this build cannot point the WebView at the engine's sign-in proxy — Android
 * needs the androidx.webkit proxy-override API for that, and the dependency is not in this
 * build. So the page loads on the phone's own connection (or through whatever VPN is already
 * up), while the token exchange and everything after it go through the engine's rescue paths
 * (encrypted DNS, ClientHello split, relay). The screen says this plainly instead of implying
 * the page itself is proxied.
 */
@Composable
fun FirefoxWebSignIn(
    onCaptured: (email: String, sessionToken: String) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf("") }
    var captured by remember { mutableStateOf(false) }
    val webView = remember { WebView(context) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webView.stopLoading()
                webView.removeJavascriptInterface(BRIDGE_NAME)
                webView.clearCache(true)
                webView.clearHistory()
                webView.loadUrl("about:blank")
                webView.destroy()
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
                android.webkit.WebStorage.getInstance().deleteAllData()
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "ورود از صفحهٔ خود موزیلا",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onClose) { Text("بستن") }
                }
                Text(
                    "رمز، کد تأیید و چالش‌ها را خود صفحهٔ موزیلا می‌گیرد. این صفحه روی اتصال " +
                        "خود گوشی باز می‌شود؛ تبادل نشست و اتصال بعد از آن از مسیر نجات موتور " +
                        "(DNS رمزنگاری‌شده، تکه‌تکه‌کردن و رله) می‌روند. اگر صفحه باز نشد، " +
                        "ورود مستقیم با ایمیل و رمز را امتحان کن.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (captured) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(18.dp))
                        Text("نشست گرفته شد؛ حساب در حال اضافه‌شدن است…", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (loadError.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(loadError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(onClick = {
                        loadError = ""
                        loading = true
                        webView.loadUrl(SIGN_IN_URL)
                    }) { Text("تلاش دوباره") }
                }
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        AndroidView(
            factory = {
                configureWebView(
                    webView = webView,
                    onLoading = { loading = it },
                    onError = { loadError = it },
                    onCaptured = { email, token ->
                        if (!captured) {
                            captured = true
                            onCaptured(email, token)
                        }
                    },
                )
                webView.loadUrl(SIGN_IN_URL)
                webView
            },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private const val BRIDGE_NAME = "OmniFirefoxBridge"

/**
 * Mozilla's sign-in page asked to speak WebChannel, as Firefox desktop does: that is what makes
 * the page report `fxaccounts:login` with the session token when the sign-in completes.
 */
private const val SIGN_IN_URL =
    "https://accounts.firefox.com/?context=fx_desktop_v3&service=sync&action=email" +
        "&entrypoint=omni-firefox"

/** A session token as the engine accepts it: 32 bytes in hex. Anything else is not forwarded. */
private val SESSION_TOKEN = Regex("^[0-9a-fA-F]{64}$")

@SuppressLint("SetJavaScriptEnabled")
private fun configureWebView(
    webView: WebView,
    onLoading: (Boolean) -> Unit,
    onError: (String) -> Unit,
    onCaptured: (String, String) -> Unit,
) {
    val bridge = object {
        /**
         * Called by the injected listener with the WebChannel message JSON. Only a login
         * message carrying a well-formed session token is forwarded; everything else the page
         * says is answered or ignored here, and nothing is logged.
         */
        @JavascriptInterface
        fun onWebChannelMessage(json: String) {
            val root = runCatching { JSONObject(json) }.getOrNull() ?: return
            val message = root.optJSONObject("message") ?: return
            if (message.optString("command") != "fxaccounts:login") return
            val data = message.optJSONObject("data") ?: return
            val email = data.optString("email").trim()
            val token = data.optString("sessionToken").trim()
            if (email.isBlank() || !SESSION_TOKEN.matches(token)) return
            webView.post { onCaptured(email, token.lowercase()) }
        }
    }
    with(webView) {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.loadsImagesAutomatically = true
        // The page must never be framed or opened as a file; it is a remote sign-in only.
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        addJavascriptInterface(bridge, BRIDGE_NAME)
        webChromeClient = WebChromeClient()
        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                onLoading(true)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                onLoading(false)
                // Re-inject on every finished load: the sign-in is a single-page app, so the
                // listener has to survive its in-page steps; the guard inside keeps one copy.
                view?.evaluateJavascript(LISTENER_JS, null)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame == true) {
                    onLoading(false)
                    onError(
                        "صفحهٔ موزیلا از این شبکه باز نشد. ورود مستقیم با ایمیل و رمز از " +
                            "مسیر نجات موتور می‌رود و معمولاً همان‌جا جواب می‌دهد.",
                    )
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val host = request?.url?.host.orEmpty().lowercase()
                // Stay on the sign-in hosts; anything else (a stray link) does not navigate
                // this credential page away.
                val allowed = host == "accounts.firefox.com" ||
                    host.endsWith(".firefox.com") ||
                    host.endsWith(".mozilla.com") ||
                    host.endsWith(".mozilla.org") ||
                    host == "accounts.google.com" ||
                    host == "appleid.apple.com"
                return !allowed
            }
        }
    }
    CookieManager.getInstance().setAcceptCookie(true)
    CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
}

/**
 * Listens for the page's WebChannel messages and forwards them to the bridge, and answers the
 * two questions the page asks its host (`fxa_status`, `can_link_account`) so it does not wait
 * on a browser that is not there. Runs only on accounts.firefox.com.
 */
private val LISTENER_JS = """
(function() {
  if (window.__omniFirefoxBridge) return;
  if (location.hostname !== 'accounts.firefox.com') return;
  window.__omniFirefoxBridge = true;
  function reply(command, messageId, data) {
    var detail = { id: 'account_updates', message: { command: command, data: data } };
    if (messageId) detail.message.messageId = messageId;
    window.dispatchEvent(new CustomEvent('WebChannelMessageToContent', { detail: detail }));
  }
  window.addEventListener('WebChannelMessageToChrome', function(event) {
    try {
      var detail = event.detail || {};
      var message = detail.message || {};
      if (message.command === 'fxaccounts:fxa_status') {
        reply('fxaccounts:fxa_status', message.messageId, {
          signedInUser: null, capabilities: { choose_what_to_sync: false }
        });
      } else if (message.command === 'fxaccounts:can_link_account') {
        reply('fxaccounts:can_link_account', message.messageId, { ok: true });
      }
      if (window.$BRIDGE_NAME) {
        window.$BRIDGE_NAME.onWebChannelMessage(JSON.stringify(detail));
      }
    } catch (e) {}
  });
})();
""".trimIndent()
