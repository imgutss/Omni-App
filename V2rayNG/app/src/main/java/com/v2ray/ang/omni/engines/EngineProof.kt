package com.v2ray.ang.omni.engines

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.omni.OmniServiceState
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.concurrent.atomic.AtomicReference

/**
 * The one honest "connected" test the engine screens share: the daemon is up
 * AND a real request leaves through its local proxy. A running service, a
 * listening port or a core log line alone never counts as connected here.
 *
 * The proof belongs to the session the caller just started, never to the
 * tunnel that was already up: while an engine switch is still stopping the
 * old session, its traffic must not prove the new one. Traffic is accepted
 * only after this wait has seen the old session end or the new one report
 * running, after a cold start (nothing running at entry), or after a short
 * grace when no transition ever came (re-proving a live session). A start
 * failure ends the wait at once with its reason in [lastFailure], instead
 * of polling a dead proxy for the whole timeout.
 */
object EngineProof {

    sealed interface Result {
        /** Traffic really flowed; [exit] is what the far end saw, when it answered. */
        data class Proven(val exit: Exit?) : Result

        /** The service runs but the local proxy is configured away, so traffic cannot be proven. */
        data object Unprovable : Result

        /** Nothing carried traffic inside the wait, or the start failed (see [lastFailure]). */
        data object TimedOut : Result
    }

    data class Exit(val ip: String, val country: String)

    /** The daemon's own start-failure reason from the last wait, when it gave one. */
    @Volatile
    var lastFailure: String? = null
        private set

    /**
     * Whether traffic may be accepted as this session's proof yet: a seen
     * stop or start report opens the gate, a cold entry (nothing running)
     * opens it, and the grace covers re-proving a session that never
     * transitioned. Pure, so the switch race is unit-tested.
     */
    internal fun gateOpen(
        sawTransition: Boolean,
        runningAtEntry: Boolean?,
        elapsedMs: Long,
    ): Boolean = sawTransition || runningAtEntry == false || elapsedMs >= GATE_GRACE_MS

    private const val GATE_GRACE_MS = 4_000L

    /**
     * Waits up to [timeoutMs] for the local proxy to carry a real request,
     * calling [onWaiting] with the seconds left as the wait goes on,
     * polled every second. The
     * caller starts the service first; this only watches and proves.
     */
    suspend fun awaitTraffic(
        context: Context,
        timeoutMs: Long,
        onWaiting: (secondsLeft: Long) -> Unit = {},
    ): Result {
        lastFailure = null
        val app = context.applicationContext
        val failure = AtomicReference<String?>(null)
        val transition = AtomicReference(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                when (intent?.getIntExtra("key", 0)) {
                    AppConfig.MSG_STATE_START_FAILURE -> {
                        failure.set(intent.getStringExtra("content").orEmpty())
                        transition.set(true)
                    }
                    // Not MSG_STATE_RUNNING: the daemon answers every
                    // isRunning query with it, old session included, so
                    // it proves no transition at all.
                    AppConfig.MSG_STATE_STOP_SUCCESS,
                    AppConfig.MSG_STATE_START_SUCCESS,
                    AppConfig.MSG_STATE_CONNECTING -> transition.set(true)
                }
            }
        }
        ContextCompat.registerReceiver(
            app, receiver, IntentFilter(AppConfig.BROADCAST_ACTION_ACTIVITY), Utils.receiverFlags(),
        )
        try {
            val startedAt = System.currentTimeMillis()
            val deadline = startedAt + timeoutMs
            var sawRunningWithoutProxy = false
            var runningAtEntry: Boolean? = null
            while (System.currentTimeMillis() < deadline) {
                failure.get()?.let { reason ->
                    lastFailure = reason.ifBlank { null }
                    return Result.TimedOut
                }
                val running = OmniServiceState.isRunning(context)
                if (runningAtEntry == null) runningAtEntry = running
                if (running && gateOpen(
                        transition.get(), runningAtEntry,
                        System.currentTimeMillis() - startedAt,
                    )
                ) {
                    if (OmniServiceState.proxyClient() == null) {
                        sawRunningWithoutProxy = true
                    } else if (OmniServiceState.proxyCarriesTraffic()) {
                        return Result.Proven(exit())
                    }
                }
                onWaiting(((deadline - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L))
                delay(1_000L)
            }
            return if (sawRunningWithoutProxy) Result.Unprovable else Result.TimedOut
        } finally {
            runCatching { app.unregisterReceiver(receiver) }
        }
    }

    /** Whether traffic flows right now, for a status line that claims nothing more. */
    suspend fun carriesNow(context: Context): Boolean =
        OmniServiceState.isRunning(context) && OmniServiceState.proxyCarriesTraffic()

    /**
     * The exit address and country as Cloudflare's trace endpoint sees them
     * through the local proxy; null when it does not answer, which does not
     * undo a traffic proof already made.
     */
    suspend fun exit(): Exit? = withContext(Dispatchers.IO) {
        val client = OmniServiceState.proxyClient(timeoutMs = 15_000L) ?: return@withContext null
        runCatching {
            client.newCall(
                Request.Builder().url("https://www.cloudflare.com/cdn-cgi/trace").get().build()
            ).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val fields = response.body?.string().orEmpty().lines()
                    .mapNotNull { line ->
                        val at = line.indexOf('=')
                        if (at <= 0) null else line.substring(0, at) to line.substring(at + 1).trim()
                    }
                    .toMap()
                val ip = fields["ip"].orEmpty()
                if (ip.isEmpty()) null else Exit(ip = ip, country = fields["loc"].orEmpty())
            }
        }.getOrNull()
    }
}
