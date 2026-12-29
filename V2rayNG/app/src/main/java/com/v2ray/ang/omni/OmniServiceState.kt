package com.v2ray.ang.omni

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * How the Omni screens talk to the daemon that already runs the tunnel: ask whether it is up,
 * wait for a start to succeed or fail, and probe the local proxy it exposes. The daemon lives
 * in another process, so all of this goes through the same broadcasts and loopback ports the
 * main screen uses — never a second core in the UI process.
 */
object OmniServiceState {

    /**
     * Whether a daemon answers right now. The ordered broadcast is only taken by a running
     * service, so silence is an honest "not running" (the same query the main screen makes).
     */
    suspend fun isRunning(context: Context): Boolean {
        val app = context.applicationContext
        return withTimeoutOrNull(2_500L) {
            suspendCancellableCoroutine { continuation ->
                MessageHelper.sendMsg2ServiceForResult(app, AppConfig.MSG_REGISTER_CLIENT, "") { acknowledged ->
                    if (continuation.isActive) continuation.resume(acknowledged)
                }
            }
        } ?: false
    }

    sealed interface StartOutcome {
        data object Success : StartOutcome
        data class Failure(val reason: String) : StartOutcome
        data object Timeout : StartOutcome
    }

    /**
     * Runs [start] (which kicks the daemon) and waits for its verdict broadcast. Registering the
     * receiver before starting is the point: a fast failure must not slip past unheard.
     */
    suspend fun awaitStart(context: Context, timeoutMs: Long, start: () -> Unit): StartOutcome {
        val app = context.applicationContext
        val outcome = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(receiverContext: Context?, intent: Intent?) {
                        val safeIntent = intent ?: return
                        val result = when (safeIntent.getIntExtra("key", 0)) {
                            AppConfig.MSG_STATE_START_SUCCESS,
                            AppConfig.MSG_STATE_RUNNING -> StartOutcome.Success
                            AppConfig.MSG_STATE_START_FAILURE -> StartOutcome.Failure(
                                safeIntent.getStringExtra("content").orEmpty()
                            )
                            else -> null
                        } ?: return
                        runCatching { app.unregisterReceiver(this) }
                        if (continuation.isActive) continuation.resume(result)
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
                }
                start()
            }
        }
        return outcome ?: StartOutcome.Timeout
    }

    /**
     * An HTTP client that goes through the tunnel's local proxy, with its SOCKS credentials when
     * set. Returns null when the local proxy is configured away (VPN mode without it), in which
     * case there is no proxy path to measure and callers must not pretend otherwise.
     */
    fun proxyClient(timeoutMs: Long = 10_000L): OkHttpClient? {
        if (!SettingsManager.isLocalProxyKept()) return null
        val port = SettingsManager.getHttpPort()
        if (port !in 1..65535) return null
        val builder = OkHttpClient.Builder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(AppConfig.LOOPBACK, port)))
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 5_000L, TimeUnit.MILLISECONDS)
        val username = SettingsManager.getSocksUsername()
        val password = SettingsManager.getSocksPassword()
        if (username != null && password != null) {
            builder.proxyAuthenticator { _, response ->
                response.request.newBuilder()
                    .header("Proxy-Authorization", Credentials.basic(username, password))
                    .build()
            }
        }
        return builder.build()
    }

    /** A plain direct client: this app is excluded from its own TUN, so direct means direct. */
    fun directClient(timeoutMs: Long = 10_000L): OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs + 5_000L, TimeUnit.MILLISECONDS)
        .build()

    /**
     * Whether traffic really flows through the local proxy right now: one small request to a
     * generate-204 endpoint through it. A listening port alone proves nothing.
     */
    suspend fun proxyCarriesTraffic(): Boolean = withContext(Dispatchers.IO) {
        val client = proxyClient(timeoutMs = 8_000L) ?: return@withContext false
        runCatching {
            client.newCall(
                Request.Builder().url("https://www.gstatic.com/generate_204").get().build()
            ).execute().use { response -> response.code in 200..399 }
        }.getOrDefault(false)
    }
}
