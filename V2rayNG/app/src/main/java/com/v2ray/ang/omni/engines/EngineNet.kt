package com.v2ray.ang.omni.engines

import com.v2ray.ang.omni.OmniServiceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Shared network discipline for the free/account engines: every operation
 * has a deadline, every failure names the stage that died (DNS, TCP, TLS,
 * HTTP, certificate, tunnel handshake, traffic proof) instead of a bare
 * "timeout", and candidates race with a stagger instead of queueing behind
 * one dead server for half a minute each.
 */
object EngineNet {

    /** A failure with the stage that produced it, for honest status lines. */
    class StageException(val stage: String, message: String, cause: Throwable? = null) :
        IOException("$stage stage: $message", cause)

    /** Names the stage an arbitrary network failure died at. */
    fun describe(error: Throwable): String = when {
        // A refused loopback proxy is its own stage, in Persian, and must
        // never masquerade as the provider's failure: the tunnel simply is
        // not up, so discovery has to judge the direct route alone.
        error is ConnectException &&
            (error.message?.contains("127.0.0.1") == true) ->
            "مرحله پروکسی محلی: تونل روشن نیست (${error.message})"
        else -> describeStage(error)
    }

    private fun describeStage(error: Throwable): String = when (error) {
        is StageException -> error.message.orEmpty()
        is UnknownHostException -> "DNS stage: ${error.message ?: "name did not resolve"}"
        is SocketTimeoutException -> "TCP/TLS stage: timed out (${error.message ?: "no answer"})"
        is SSLException -> "TLS stage: ${error.message ?: error.javaClass.simpleName}"
        is ConnectException -> "TCP stage: ${error.message ?: "connection refused"}"
        is IOException -> error.message ?: error.javaClass.simpleName
        else -> error.message ?: error.javaClass.simpleName
    }

    /** Wraps [error] with [stage] unless it already carries one. */
    fun staged(stage: String, error: Throwable): StageException =
        if (error is StageException) error
        else StageException(stage, describe(error).substringAfter(" stage: ", describe(error)), error)

    /**
     * A client routed through the tunnel's local proxy when one is kept in
     * settings — the active engine's, Tor's included — so an API request
     * that cannot go direct can still leave through a route that already
     * works. Null when no local proxy is configured or none is listening:
     * a stopped tunnel is not a route and must not mask the direct error.
     */
    fun activeProxyClient(timeoutMs: Long = 20_000L): OkHttpClient? {
        val client = OmniServiceState.proxyClient(timeoutMs = timeoutMs) ?: return null
        // Configured is not listening. Returning a client for a stopped
        // tunnel made every discovery fallback die on 127.0.0.1:10808 and
        // buried the real direct-route error under it (the Calyx report).
        // Only a proxy that accepts a connection right now is a route.
        val port = com.v2ray.ang.handler.SettingsManager.getHttpPort()
        val listening = runCatching {
            java.net.Socket().use { socket ->
                socket.connect(
                    java.net.InetSocketAddress(com.v2ray.ang.AppConfig.LOOPBACK, port), 400,
                )
                true
            }
        }.getOrDefault(false)
        return if (listening) client else null
    }

    /** Direct client resolving through the racing DoH resolver. */
    fun directDohClient(timeoutMs: Long = 15_000L): OkHttpClient =
        OmniServiceState.directClient(timeoutMs = timeoutMs).newBuilder().dns(DohDns).build()

    /**
     * Races [attempts] with [staggerMs] between starts; the first success
     * wins and the rest are cancelled. Bounded by [deadlineMs] overall.
     * Throws the last failure, staged, when every attempt dies.
     */
    suspend fun <T> race(
        attempts: List<suspend () -> T>,
        staggerMs: Long = 350L,
        deadlineMs: Long = 30_000L,
        stage: String = "request",
    ): T = coroutineScope {
        require(attempts.isNotEmpty()) { "no attempts to race" }
        val results = Channel<Result<T>>(attempts.size)
        val jobs = attempts.mapIndexed { index, attempt ->
            async(Dispatchers.IO) {
                if (index > 0) delay(index * staggerMs)
                val result = runCatching { attempt() }
                if (result.exceptionOrNull() is CancellationException) return@async
                results.trySend(result)
            }
        }
        val deadline = System.currentTimeMillis() + deadlineMs
        var failures = 0
        var lastError: Throwable? = null
        try {
            while (failures < attempts.size) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                val result = kotlinx.coroutines.withTimeoutOrNull(remaining) { results.receive() }
                    ?: break
                result.getOrNull()?.let { return@coroutineScope it }
                lastError = result.exceptionOrNull()
                failures++
            }
        } finally {
            jobs.forEach { it.cancel() }
        }
        throw staged(
            stage,
            lastError ?: StageException(stage, "no attempt answered inside ${deadlineMs}ms"),
        )
    }
}
