package com.v2ray.ang.omni.lab

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

private const val DEFAULT_PORT = 443

enum class OmniProbeMode { TCP, TLS, HTTP, WEBSOCKET, LAYERED }

data class OmniProbeOptions(
    val mode: OmniProbeMode = OmniProbeMode.TCP,
    val samples: Int = 3,
    val warmup: Int = 1,
    val connectTimeoutMs: Int = 5_000,
    val readTimeoutMs: Int = 5_000,
    val sni: String? = null,
    val httpPath: String = "/",
    val hostHeader: String? = null,
    /** Null keeps port/SNI inference for manual scans; a template sets its actual plain/TLS transport explicitly. */
    val useTls: Boolean? = null,
    /** Layered mode only: also measure real download bytes through the endpoint (capped, port 443). */
    val measureDownload: Boolean = false,
    val downloadBytesCap: Int = 262_144,
) {
    init {
        require(samples in 1..20) { "Samples must be between 1 and 20" }
        require(warmup in 0..5) { "Warm-up must be between 0 and 5" }
        require(connectTimeoutMs > 0 && readTimeoutMs > 0) { "Timeouts must be positive" }
        require(httpPath.length <= 2_048 && httpPath.none { it == '\r' || it == '\n' || it == '\u0000' }) { "Invalid HTTP path" }
        require((sni?.length ?: 0) <= 253 && sni?.none { it == '\r' || it == '\n' || it == '\u0000' } != false) { "Invalid SNI" }
        require((hostHeader?.length ?: 0) <= 2_048 && hostHeader?.none { it == '\r' || it == '\n' || it == '\u0000' } != false) { "Invalid Host header" }
        require(downloadBytesCap in 16_384..4_194_304) { "Download cap out of range" }
    }
}

data class OmniEdgeProbeResult(
    val target: OmniScanTarget,
    val mode: OmniProbeMode,
    val stats: OmniLatencyStats,
    val evidence: String? = null,
    val httpStatus: Int? = null,
    val error: String? = null,
    /** Layers a layered probe actually proved on its best sample; empty for single-mode probes. */
    val layers: Set<OmniProbeLayer> = emptySet(),
    /** Exit country/colo from a real trace response through this endpoint, when it answered one. */
    val exit: OmniExitInfo? = null,
    /** Measured download throughput through this endpoint; null when not measured or it failed. */
    val downloadMbps: Double? = null,
    val downloadBytes: Long = 0L,
) {
    val success: Boolean get() = stats.succeeded > 0
    val verified: Boolean
        get() = stats.attempted > 0 && stats.succeeded == stats.attempted && when (mode) {
            OmniProbeMode.WEBSOCKET -> httpStatus == 101
            OmniProbeMode.LAYERED -> OmniProbeLayer.TCP in layers && OmniProbeLayer.HTTP in layers
            else -> true
        }
    /** 0-100 from measured ping/jitter/loss/layers/download; null when nothing answered. */
    val score: Int? get() = omniEndpointScore(stats, layers, downloadMbps)
}

fun interface OmniEdgeProbe {
    suspend fun probe(target: OmniScanTarget, options: OmniProbeOptions): OmniEdgeProbeResult
}

class OmniDefaultEdgeProbe : OmniEdgeProbe {
    override suspend fun probe(target: OmniScanTarget, options: OmniProbeOptions): OmniEdgeProbeResult = withContext(Dispatchers.IO) {
        val samples = ArrayList<Long?>(options.samples)
        var lastError: String? = null
        var evidence: String? = null
        var status: Int? = null
        var bestLayers: Set<OmniProbeLayer> = emptySet()
        repeat(options.warmup + options.samples) { iteration ->
            val started = System.nanoTime()
            try {
                val observation = observe(target, options)
                val elapsed = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
                if (iteration >= options.warmup) {
                    samples += elapsed
                    evidence = observation.evidence
                    status = observation.status
                    if (observation.layers.size >= bestLayers.size) bestLayers = observation.layers
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (iteration >= options.warmup) samples += null
                lastError = error.message ?: error.javaClass.simpleName
                (error as? LayeredProbeException)?.let { partial ->
                    if (partial.layers.size > bestLayers.size) bestLayers = partial.layers
                }
            }
        }
        val stats = OmniLatencyStats.from(samples, options.samples)
        var exit: OmniExitInfo? = null
        var downloadMbps: Double? = null
        var downloadBytes = 0L
        // Real proof, once, only after the layered stages passed: ask the
        // endpoint itself who it is (Cloudflare trace) and, when asked,
        // pull capped real bytes through it. Failures stay null, never faked.
        if (options.mode == OmniProbeMode.LAYERED && stats.succeeded > 0 &&
            OmniProbeLayer.HTTP in bestLayers && options.useTls != false
        ) {
            exit = runCatching { traceThrough(target, options) }.getOrNull()
            if (exit != null) bestLayers = bestLayers + OmniProbeLayer.PROOF
            if (options.measureDownload && target.port == DEFAULT_PORT) {
                runCatching { downloadThrough(target, options) }.getOrNull()?.let { measured ->
                    downloadBytes = measured.first
                    downloadMbps = measured.second
                }
            }
        }
        OmniEdgeProbeResult(
            target = target,
            mode = options.mode,
            stats = stats,
            evidence = evidence,
            httpStatus = status,
            error = if (stats.succeeded == options.samples) null else lastError ?: "No response",
            layers = bestLayers,
            exit = exit,
            downloadMbps = downloadMbps,
            downloadBytes = downloadBytes,
        )
    }

    private data class Observation(
        val evidence: String,
        val status: Int? = null,
        val layers: Set<OmniProbeLayer> = emptySet(),
    )

    /** Carries the layers that passed before the stage that failed. */
    private class LayeredProbeException(val layers: Set<OmniProbeLayer>, cause: Exception) :
        Exception(cause.message ?: cause.javaClass.simpleName, cause)

    private fun observe(target: OmniScanTarget, options: OmniProbeOptions): Observation {
        return when (options.mode) {
            OmniProbeMode.TCP -> Socket().use { socket ->
                socket.connect(InetSocketAddress(target.host, target.port), options.connectTimeoutMs)
                Observation("TCP connect")
            }
            OmniProbeMode.TLS -> tlsSocket(target, options).use { socket ->
                socket.startHandshake()
                Observation("TLS ${socket.session.protocol}")
            }
            OmniProbeMode.HTTP, OmniProbeMode.WEBSOCKET -> httpObservation(target, options)
            OmniProbeMode.LAYERED -> layeredObservation(target, options)
        }
    }

    private fun httpObservation(target: OmniScanTarget, options: OmniProbeOptions): Observation {
        return Socket().use { raw ->
            raw.connect(InetSocketAddress(target.host, target.port), options.connectTimeoutMs)
            raw.soTimeout = options.readTimeoutMs
            val isTls = options.useTls ?: (options.sni != null || target.port == DEFAULT_PORT)
            val ioSocket = if (isTls) {
                val tls = tlsSocket(raw, target, options)
                tls.startHandshake()
                tls
            } else raw
            ioSocket.use { stream ->
                val path = options.httpPath.ifBlank { "/" }.let { if (it.startsWith("/")) it else "/$it" }
                val host = options.hostHeader?.takeIf { it.isNotBlank() } ?: target.host
                val key = if (options.mode == OmniProbeMode.WEBSOCKET) {
                    Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest("${target.endpointId}:${System.nanoTime()}".toByteArray()).copyOf(16))
                } else null
                val request = buildString {
                    append("GET ").append(path).append(" HTTP/1.1\r\n")
                    append("Host: ").append(host).append("\r\n")
                    if (key == null) {
                        append("Connection: close\r\n")
                    } else {
                        append("Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: ").append(key).append("\r\n")
                    }
                    append("\r\n")
                }
                stream.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))
                stream.getOutputStream().flush()
                val reader = BufferedReader(InputStreamReader(stream.getInputStream(), StandardCharsets.ISO_8859_1))
                val statusLine = reader.readLine() ?: throw java.io.IOException("Empty HTTP response")
                val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: throw java.io.IOException("Invalid HTTP response")
                val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.associate { line ->
                    val colon = line.indexOf(':')
                    if (colon < 0) "" to "" else line.substring(0, colon).lowercase() to line.substring(colon + 1).trim()
                }
                if (options.mode == OmniProbeMode.WEBSOCKET) {
                    require(status == 101) { "WebSocket upgrade returned HTTP $status" }
                    val expected = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + WEBSOCKET_GUID).toByteArray()))
                    require(headers["sec-websocket-accept"] == expected) { "Invalid WebSocket accept" }
                }
                Observation("HTTP $status", status)
            }
        }
    }


    /**
     * TCP, then TLS (unless the template transport is plain), then a real
     * HTTP request on the same connection. Each stage that completes is
     * recorded; the first failure aborts the sample with the layers proven
     * so far, so a middlebox that accepts TCP but kills TLS is visible as
     * exactly that instead of a generic failure.
     */
    private fun layeredObservation(target: OmniScanTarget, options: OmniProbeOptions): Observation {
        val layers = LinkedHashSet<OmniProbeLayer>()
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(target.host, target.port), options.connectTimeoutMs)
            raw.soTimeout = options.readTimeoutMs
            layers += OmniProbeLayer.TCP
            val isTls = options.useTls ?: (options.sni != null || target.port == DEFAULT_PORT)
            val stream: Socket = if (isTls) {
                val tls = tlsSocket(raw, target, options)
                tls.startHandshake()
                layers += OmniProbeLayer.TLS
                tls
            } else raw
            val status = stream.use { socket ->
                val path = options.httpPath.ifBlank { "/" }.let { if (it.startsWith("/")) it else "/$it" }
                val host = options.hostHeader?.takeIf { it.isNotBlank() }
                    ?: options.sni?.takeIf { it.isNotBlank() } ?: target.host
                val request = "GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))
                socket.getOutputStream().flush()
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))
                val statusLine = reader.readLine() ?: throw java.io.IOException("Empty HTTP response")
                statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                    ?: throw java.io.IOException("Invalid HTTP response")
            }
            layers += OmniProbeLayer.HTTP
            return Observation("HTTP $status", status, layers)
        } catch (error: Exception) {
            runCatching { raw.close() }
            throw LayeredProbeException(layers, error)
        }
    }

    /** GET /cdn-cgi/trace through the candidate endpoint; only a real trace body counts as proof. */
    private fun traceThrough(target: OmniScanTarget, options: OmniProbeOptions): OmniExitInfo? {
        val body = httpsGetThrough(target, options, TRACE_HOST, "/cdn-cgi/trace", 16_384) ?: return null
        return parseOmniTrace(body.second)
    }

    /** Capped real download through the candidate endpoint; returns bytes to Mbps, both measured. */
    private fun downloadThrough(target: OmniScanTarget, options: OmniProbeOptions): Pair<Long, Double>? {
        val measured = httpsGetThrough(
            target, options, SPEED_HOST,
            "/__down?bytes=${options.downloadBytesCap}", options.downloadBytesCap + 65_536,
        ) ?: return null
        val (bytes, _, durationMs) = measured
        if (bytes <= 0L || durationMs <= 0L) return null
        return bytes to (bytes * 8.0 / durationMs / 1_000.0)
    }

    /**
     * One HTTPS GET pinned to the candidate IP:port with [host] as SNI and
     * Host, so the bytes really travel through the scanned endpoint.
     * Returns (body bytes counted, body text, elapsed ms) or null on failure.
     */
    private fun httpsGetThrough(
        target: OmniScanTarget,
        options: OmniProbeOptions,
        host: String,
        path: String,
        capBytes: Int,
    ): Triple<Long, String, Long>? {
        val raw = Socket()
        return try {
            raw.connect(InetSocketAddress(target.host, target.port), options.connectTimeoutMs)
            raw.soTimeout = options.readTimeoutMs
            val tls = tlsSocket(raw, target, options, sniOverride = host)
            tls.startHandshake()
            tls.use { socket ->
                val started = System.nanoTime()
                val request = "GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))
                socket.getOutputStream().flush()
                val input = socket.getInputStream()
                val buffer = ByteArray(16_384)
                val collected = java.io.ByteArrayOutputStream()
                var total = 0L
                while (total < capBytes) {
                    val read = input.read(buffer, 0, minOf(buffer.size, (capBytes - total).toInt()))
                    if (read < 0) break
                    total += read
                    if (collected.size() < 65_536) collected.write(buffer, 0, read)
                }
                val durationMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
                val text = collected.toString(StandardCharsets.ISO_8859_1.name())
                val status = text.lineSequence().firstOrNull()
                    ?.split(' ')?.getOrNull(1)?.toIntOrNull()
                if (status == null || status !in 200..399) return null
                val bodyStart = text.indexOf("\r\n\r\n")
                val body = if (bodyStart >= 0) text.substring(bodyStart + 4) else text
                val headerBytes = if (bodyStart >= 0) bodyStart + 4 else 0
                Triple((total - headerBytes).coerceAtLeast(0L), body, durationMs)
            }
        } catch (_: Exception) {
            runCatching { raw.close() }
            null
        }
    }

    private fun tlsSocket(target: OmniScanTarget, options: OmniProbeOptions): SSLSocket {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(target.host, target.port), options.connectTimeoutMs)
            tlsSocket(socket, target, options)
        } catch (error: Exception) {
            runCatching { socket.close() }
            throw error
        }
    }

    private fun tlsSocket(
        raw: Socket,
        target: OmniScanTarget,
        options: OmniProbeOptions,
        sniOverride: String? = null,
    ): SSLSocket {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val host = sniOverride ?: options.sni?.takeIf { it.isNotBlank() } ?: target.host
        return (factory.createSocket(raw, host, target.port, true) as SSLSocket).apply {
            soTimeout = options.readTimeoutMs
            val parameters: SSLParameters = sslParameters
            parameters.endpointIdentificationAlgorithm = "HTTPS"
            sslParameters = parameters
        }
    }

    private companion object {
        const val WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val TRACE_HOST = "www.cloudflare.com"
        const val SPEED_HOST = "speed.cloudflare.com"
    }
}
