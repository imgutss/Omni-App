package com.v2ray.ang.omni.engines

import android.content.Context
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

/**
 * MITM domain fronting, as a real local proxy.
 *
 * The person writes editable rules, one per line:
 *
 *     matchSuffix edgeHost[:port] benignSni [realHost]
 *
 * For a CONNECT to a host a rule matches, this proxy terminates the client's TLS
 * itself with a per-host certificate from a local CA (which the person must
 * install and trust on the phone, with the warning the screen shows), then opens
 * TLS to the rule's edge address presenting the benign SNI, fragmenting the
 * ClientHello on the wire, and sends the HTTP request with the real Host inside
 * that tunnel. The network sees a connection to the edge with the benign name;
 * the edge routes by the inner Host. Hosts no rule matches are relayed plainly,
 * so the proxy still works as a proxy, and nothing is silently fronted.
 *
 * The default rule text is an editable example with every line commented out:
 * no fronting happens until the person writes a rule of their own.
 */
object FrontingRules {
    private const val KEY_RULES = "omni_fronting_rules"

    const val DEFAULT_TEXT = """# One rule per line:
# matchSuffix edgeHost[:port] benignSni [realHost]
# Example (remove the # and put your own edge and names):
# example.com edge.example.net benign.example.net real.example.com
"""

    data class Rule(
        val matchSuffix: String,
        val edgeHost: String,
        val edgePort: Int,
        val benignSni: String,
        val realHost: String?,
    ) {
        fun matches(host: String): Boolean {
            val clean = host.lowercase(Locale.ROOT)
            val suffix = matchSuffix.lowercase(Locale.ROOT)
            return clean == suffix || clean.endsWith(".$suffix")
        }
    }

    fun loadText(): String = MmkvManager.decodeSettingsString(KEY_RULES) ?: DEFAULT_TEXT

    fun saveText(text: String) {
        MmkvManager.encodeSettings(KEY_RULES, text)
    }

    fun parse(text: String): List<Rule> = text.lines().mapNotNull { raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@mapNotNull null
        val parts = line.split(Regex("\\s+"))
        if (parts.size < 3) return@mapNotNull null
        val edge = parts[1]
        val edgeHost = edge.substringBefore(':')
        val edgePort = edge.substringAfter(':', "443").toIntOrNull() ?: 443
        Rule(
            matchSuffix = parts[0],
            edgeHost = edgeHost,
            edgePort = edgePort,
            benignSni = parts[2],
            realHost = parts.getOrNull(3),
        )
    }

    fun ruleFor(host: String): Rule? = parse(loadText()).firstOrNull { it.matches(host) }
}

/**
 * The local CA that signs the per-host certificates. Its private key stays in the
 * app's private files; only the public certificate is ever exported, and only
 * when the person asks. Anyone holding this CA could impersonate any site to a
 * phone that trusts it, which is why the screen warns before export.
 */
object FrontingCa {
    private const val DIRECTORY = "omni-fronting-ca"
    private const val CERT_FILE = "ca.crt"
    private const val KEY_FILE = "ca.key"
    const val COMMON_NAME = "Omni Fronting Local CA"

    data class Material(val certificate: X509Certificate, val privateKey: PrivateKey, val pem: String)

    @Volatile
    private var cached: Material? = null

    fun ensure(context: Context): Material {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val directory = File(context.applicationContext.filesDir, DIRECTORY)
            val certFile = File(directory, CERT_FILE)
            val keyFile = File(directory, KEY_FILE)
            val material = if (certFile.isFile && keyFile.isFile) {
                val pem = certFile.readText()
                val certificate = parseCertificate(pem)
                val privateKey = KeyFactory.getInstance("RSA")
                    .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(keyFile.readText().trim())))
                Material(certificate, privateKey, pem)
            } else {
                directory.mkdirs()
                val keyPair = rsaKeyPair()
                val der = X509Der.certificate(
                    subjectCn = COMMON_NAME,
                    issuerCn = COMMON_NAME,
                    subjectPublicKey = keyPair.public.encoded,
                    issuerPrivateKey = keyPair.private,
                    isCa = true,
                    sanHost = null,
                    validityDays = 3650,
                )
                val certificate = parseCertificate(der)
                val pem = toPem(der)
                certFile.writeText(pem)
                keyFile.writeText(Base64.getEncoder().encodeToString(keyPair.private.encoded))
                Material(certificate, keyPair.private, pem)
            }
            cached = material
            return material
        }
    }

    fun fingerprint(context: Context): String {
        val encoded = ensure(context).certificate.encoded
        return MessageDigest.getInstance("SHA-256").digest(encoded)
            .joinToString(":") { "%02X".format(it.toInt() and 0xff) }
    }

    internal fun rsaKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }.generateKeyPair()

    internal fun parseCertificate(pemOrDer: Any): X509Certificate {
        val bytes = when (pemOrDer) {
            is ByteArray -> pemOrDer
            is String -> Base64.getMimeDecoder().decode(
                pemOrDer.replace("-----BEGIN CERTIFICATE-----", "")
                    .replace("-----END CERTIFICATE-----", ""),
            )
            else -> throw IllegalArgumentException("certificate material")
        }
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(bytes)) as X509Certificate
    }

    internal fun toPem(der: ByteArray): String {
        val encoded = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        return "-----BEGIN CERTIFICATE-----\n$encoded\n-----END CERTIFICATE-----\n"
    }
}

/** Minimal DER writer for the CA and leaf certificates, signed SHA256withRSA. */
internal object X509Der {
    fun certificate(
        subjectCn: String,
        issuerCn: String,
        subjectPublicKey: ByteArray,
        issuerPrivateKey: PrivateKey,
        isCa: Boolean,
        sanHost: String?,
        validityDays: Int,
    ): ByteArray {
        val serial = ByteArray(16).also { SecureRandom().nextBytes(it) }
        serial[0] = (serial[0].toInt() and 0x7f).toByte()
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 86_400_000L)
        val notAfter = Date(now + validityDays.toLong() * 86_400_000L)
        val extensions = ArrayList<ByteArray>()
        extensions.add(
            extension(
                oid = intArrayOf(2, 5, 29, 19),
                critical = true,
                value = if (isCa) sequence(boolean(true)) else sequence(),
            ),
        )
        extensions.add(
            extension(
                oid = intArrayOf(2, 5, 29, 15),
                critical = true,
                value = if (isCa) {
                    bitString(byteArrayOf(0x06), unusedBits = 1)
                } else {
                    bitString(byteArrayOf(0xa0.toByte()), unusedBits = 5)
                },
            ),
        )
        if (!isCa) {
            extensions.add(
                extension(
                    oid = intArrayOf(2, 5, 29, 37),
                    critical = false,
                    value = sequence(oid(intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1))),
                ),
            )
        }
        if (sanHost != null) {
            extensions.add(
                extension(
                    oid = intArrayOf(2, 5, 29, 17),
                    critical = false,
                    value = sequence(der(0x82, sanHost.toByteArray(Charsets.US_ASCII))),
                ),
            )
        }
        val tbs = sequence(
            der(0xa0, integer(BigInteger.valueOf(2))),
            integer(BigInteger(1, serial)),
            signatureAlgorithm(),
            name(issuerCn),
            sequence(utcTime(notBefore), utcTime(notAfter)),
            name(subjectCn),
            subjectPublicKey,
            der(0xa3, sequence(*extensions.toTypedArray())),
        )
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(issuerPrivateKey)
            update(tbs)
        }.sign()
        return sequence(tbs, signatureAlgorithm(), bitString(signature, unusedBits = 0))
    }

    private fun signatureAlgorithm(): ByteArray =
        sequence(oid(intArrayOf(1, 2, 840, 113549, 1, 1, 11)), der(0x05, ByteArray(0)))

    private fun name(commonName: String): ByteArray = sequence(
        der(0x31, sequence(oid(intArrayOf(2, 5, 4, 3)), der(0x0c, commonName.toByteArray(Charsets.UTF_8)))),
    )

    private fun extension(oid: IntArray, critical: Boolean, value: ByteArray): ByteArray =
        if (critical) {
            sequence(oid(oid), boolean(true), der(0x04, value))
        } else {
            sequence(oid(oid), der(0x04, value))
        }

    private fun boolean(value: Boolean): ByteArray =
        der(0x01, byteArrayOf(if (value) 0xff.toByte() else 0))

    private fun integer(value: BigInteger): ByteArray = der(0x02, value.toByteArray())

    private fun bitString(bytes: ByteArray, unusedBits: Int): ByteArray =
        der(0x03, byteArrayOf(unusedBits.toByte()) + bytes)

    private fun utcTime(date: Date): ByteArray {
        val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return der(0x17, format.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun oid(parts: IntArray): ByteArray {
        val out = ArrayList<Byte>()
        out.add((parts[0] * 40 + parts[1]).toByte())
        for (index in 2 until parts.size) {
            var value = parts[index]
            val encoded = ArrayList<Byte>()
            encoded.add((value and 0x7f).toByte())
            value = value shr 7
            while (value > 0) {
                encoded.add(((value and 0x7f) or 0x80).toByte())
                value = value shr 7
            }
            out.addAll(encoded.reversed())
        }
        return der(0x06, ByteArray(out.size) { out[it] })
    }

    private fun sequence(vararg parts: ByteArray): ByteArray =
        der(0x30, parts.fold(ByteArray(0)) { acc, part -> acc + part })

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val length = when {
            content.size < 128 -> byteArrayOf(content.size.toByte())
            content.size < 256 -> byteArrayOf(0x81.toByte(), content.size.toByte())
            content.size < 65536 -> byteArrayOf(
                0x82.toByte(),
                (content.size shr 8).toByte(),
                content.size.toByte(),
            )
            else -> byteArrayOf(
                0x83.toByte(),
                (content.size shr 16).toByte(),
                (content.size shr 8).toByte(),
                content.size.toByte(),
            )
        }
        return byteArrayOf(tag.toByte()) + length + content
    }
}

/**
 * The fronting proxy itself. One instance serves the loopback port; the bridge
 * service owns its lifetime.
 */
class FrontingProxy(
    private val context: Context,
    private val listenPort: Int = EngineProfiles.FRONTING_PORT,
) {
    @Volatile
    private var serverSocket: ServerSocket? = null
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "omni-fronting").apply { isDaemon = true }
    }
    private val leafContexts = ConcurrentHashMap<String, SSLContext>()

    val isRunning: Boolean get() = serverSocket?.isClosed == false

    fun start() {
        if (isRunning) return
        FrontingCa.ensure(context)
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), listenPort))
        serverSocket = socket
        workers.execute {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (error: IOException) {
                    break
                }
                workers.execute { handle(client) }
            }
        }
        LogUtil.i(TAG, "fronting proxy listening on 127.0.0.1:$listenPort")
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()
            val requestLine = UpstreamProxyBridge.readLine(input) ?: run { client.close(); return }
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                reply(output, 400, "Bad Request")
                client.close()
                return
            }
            val method = parts[0].uppercase(Locale.ROOT)
            val target = parts[1]
            val headers = readHeaders(input)
            if (method == "CONNECT") {
                val host = target.substringBefore(':')
                val port = target.substringAfter(':', "443").toIntOrNull() ?: 443
                val rule = FrontingRules.ruleFor(host)
                if (rule == null) {
                    relayPlain(client, input, output, host, port, null)
                } else {
                    output.write(
                        "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII),
                    )
                    output.flush()
                    mitm(client, host, rule)
                }
            } else {
                val host = target.substringAfter("://", "").substringBefore('/').substringBefore(':')
                val rule = FrontingRules.ruleFor(host)
                if (rule == null) {
                    val port = target.substringAfter("://", "").substringBefore('/')
                        .substringAfter(':', "80").toIntOrNull() ?: 80
                    relayPlain(client, input, output, host, port, requestLine to headers)
                } else {
                    frontHttp(client, input, output, requestLine, headers, host, rule)
                }
            }
        } catch (error: Exception) {
            LogUtil.w(TAG, "fronting request failed: ${error.javaClass.simpleName}")
            runCatching { client.close() }
        }
    }

    /** Terminates the client's TLS with a leaf for [host], then fronts the request inside. */
    private fun mitm(client: Socket, host: String, rule: FrontingRules.Rule) {
        val context = leafContext(host)
        val tls = context.socketFactory.createSocket(client, null, client.port, true) as SSLSocket
        tls.useClientMode = false
        val parameters = tls.sslParameters
        parameters.applicationProtocols = arrayOf("http/1.1")
        tls.sslParameters = parameters
        tls.soTimeout = TIMEOUT_MS
        tls.startHandshake()
        val input = BufferedInputStream(tls.getInputStream())
        val output = tls.getOutputStream()
        val requestLine = UpstreamProxyBridge.readLine(input) ?: run { tls.close(); return }
        val headers = readHeaders(input)
        val realHost = rule.realHost ?: host
        val upstream = TlsUpstream.connect(rule.edgeHost, rule.edgePort, rule.benignSni)
        try {
            upstream.write(requestBytes(requestLine, headers, realHost))
            relayStreams(input, output, upstream)
        } finally {
            upstream.close()
            runCatching { tls.close() }
        }
    }

    /** Absolute-form HTTP for a matched host, carried inside the fronted TLS tunnel. */
    private fun frontHttp(
        client: Socket,
        input: BufferedInputStream,
        output: OutputStream,
        requestLine: String,
        headers: List<String>,
        host: String,
        rule: FrontingRules.Rule,
    ) {
        val parts = requestLine.split(" ")
        val path = parts.getOrNull(1)
            ?.substringAfter("://", "")
            ?.substringAfter('/', "")
            ?.let { "/$it" } ?: "/"
        val originLine = "${parts[0]} $path ${parts.getOrNull(2) ?: "HTTP/1.1"}"
        val upstream = TlsUpstream.connect(rule.edgeHost, rule.edgePort, rule.benignSni)
        try {
            upstream.write(requestBytes(originLine, headers, rule.realHost ?: host))
            relayStreams(input, output, upstream)
        } finally {
            upstream.close()
            runCatching { client.close() }
        }
    }

    /** No rule matched: an ordinary proxy relay, so the port still works as a proxy. */
    private fun relayPlain(
        client: Socket,
        input: BufferedInputStream,
        output: OutputStream,
        host: String,
        port: Int,
        firstRequest: Pair<String, List<String>>?,
    ) {
        val remote = Socket()
        remote.connect(InetSocketAddress(host, port), TIMEOUT_MS)
        remote.soTimeout = TIMEOUT_MS
        try {
            if (firstRequest == null) {
                output.write(
                    "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII),
                )
                output.flush()
            } else {
                val (line, headers) = firstRequest
                val text = buildString {
                    append(line).append("\r\n")
                    headers.forEach { append(it).append("\r\n") }
                    append("\r\n")
                }
                remote.getOutputStream().write(text.toByteArray(Charsets.US_ASCII))
                remote.getOutputStream().flush()
            }
            val up = workers.submit { runCatching { copy(input, remote.getOutputStream()) } }
            runCatching { copy(BufferedInputStream(remote.getInputStream()), output) }
            up.cancel(true)
        } finally {
            runCatching { remote.close() }
            runCatching { client.close() }
        }
    }

    private fun relayStreams(clientIn: InputStream, clientOut: OutputStream, upstream: TlsUpstream) {
        val up = workers.submit {
            runCatching {
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = clientIn.read(buffer)
                    if (read < 0) break
                    upstream.write(buffer.copyOf(read))
                }
            }
        }
        runCatching {
            while (true) {
                val chunk = upstream.read() ?: break
                clientOut.write(chunk)
                clientOut.flush()
            }
        }
        up.cancel(true)
    }

    private fun requestBytes(requestLine: String, headers: List<String>, realHost: String): ByteArray {
        val text = buildString {
            append(requestLine).append("\r\n")
            append("Host: ").append(realHost).append("\r\n")
            for (header in headers) {
                if (header.startsWith("Host:", ignoreCase = true)) continue
                if (header.startsWith("Proxy-", ignoreCase = true)) continue
                append(header).append("\r\n")
            }
            append("\r\n")
        }
        return text.toByteArray(Charsets.US_ASCII)
    }

    private fun readHeaders(input: InputStream): List<String> {
        val headers = ArrayList<String>()
        while (true) {
            val line = UpstreamProxyBridge.readLine(input) ?: break
            if (line.isEmpty()) break
            headers.add(line)
            if (headers.size > 128) throw IOException("too many headers")
        }
        return headers
    }

    private fun leafContext(host: String): SSLContext = leafContexts.getOrPut(host.lowercase(Locale.ROOT)) {
        val ca = FrontingCa.ensure(context)
        val keyPair = FrontingCa.rsaKeyPair()
        val der = X509Der.certificate(
            subjectCn = host,
            issuerCn = FrontingCa.COMMON_NAME,
            subjectPublicKey = keyPair.public.encoded,
            issuerPrivateKey = ca.privateKey,
            isCa = false,
            sanHost = host,
            validityDays = 825,
        )
        val leaf = FrontingCa.parseCertificate(der)
        val password = "omni-fronting".toCharArray()
        val keyStore = KeyStore.getInstance("PKCS12").apply { load(null, password) }
        keyStore.setKeyEntry("leaf", keyPair.private, password, arrayOf(leaf, ca.certificate))
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keyStore, password) }
        SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, SecureRandom()) }
    }

    private fun copy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    private fun reply(output: OutputStream, code: Int, text: String) {
        val body = text.toByteArray(Charsets.UTF_8)
        output.write(
            "HTTP/1.1 $code $text\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.US_ASCII),
        )
        output.write(body)
        output.flush()
    }

    companion object {
        private const val TAG = "OmniFronting"
        private const val TIMEOUT_MS = 30_000
    }
}

/**
 * TLS to the edge, driven through an [SSLEngine] so the ClientHello can be
 * fragmented on the wire: the first handshake flight is written in small pieces
 * with flushes between them, so a middlebox reading one packet never sees the
 * whole hello (or the benign SNI) at once. The certificate is verified against
 * the benign name, which is the name the edge is expected to present.
 */
internal class TlsUpstream private constructor(
    private val socket: Socket,
    private val engine: SSLEngine,
) {
    private val input = BufferedInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()
    private var pendingPlain: ByteBuffer = ByteBuffer.allocate(0)
    private var leftover: ByteArray = ByteArray(0)

    fun write(bytes: ByteArray) {
        var source = ByteBuffer.wrap(bytes)
        val packet = ByteBuffer.allocate(engine.session.packetBufferSize)
        while (source.hasRemaining()) {
            packet.clear()
            val result = engine.wrap(source, packet)
            packet.flip()
            val chunk = ByteArray(packet.remaining()).also { packet.get(it) }
            output.write(chunk)
            output.flush()
            if (result.status == SSLEngineResult.Status.CLOSED) break
        }
    }

    /** The next plaintext chunk, or null when the edge closed the tunnel. */
    fun read(): ByteArray? {
        if (pendingPlain.hasRemaining()) {
            val chunk = ByteArray(pendingPlain.remaining()).also { pendingPlain.get(it) }
            return chunk
        }
        val plain = ByteBuffer.allocate(engine.session.applicationBufferSize)
        while (true) {
            if (leftover.isEmpty()) {
                val raw = ByteArray(16 * 1024)
                val read = input.read(raw)
                if (read < 0) return null
                leftover = raw.copyOf(read)
            }
            val packet = ByteBuffer.wrap(leftover)
            plain.clear()
            var result = engine.unwrap(packet, plain)
            while (result.status == SSLEngineResult.Status.OK && packet.hasRemaining()) {
                val before = plain.position()
                val consumedBefore = packet.position()
                result = engine.unwrap(packet, plain)
                if (plain.position() == before && packet.position() == consumedBefore) break
            }
            leftover = ByteArray(packet.remaining()).also { packet.get(it) }
            plain.flip()
            if (plain.hasRemaining()) {
                val chunk = ByteArray(plain.remaining()).also { plain.get(it) }
                return chunk
            }
            if (result.status == SSLEngineResult.Status.CLOSED) return null
            if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                val raw = ByteArray(16 * 1024)
                val read = input.read(raw)
                if (read < 0) return null
                leftover += raw.copyOf(read)
            }
        }
    }

    fun close() {
        runCatching { engine.closeOutbound() }
        runCatching { socket.close() }
    }

    companion object {
        fun connect(edgeHost: String, edgePort: Int, benignSni: String): TlsUpstream {
            val socket = Socket()
            socket.connect(InetSocketAddress(edgeHost, edgePort), 20_000)
            socket.soTimeout = 30_000
            val trustManagers = TrustManagerFactory
                .getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(null as KeyStore?) }
            val sslContext = SSLContext.getInstance("TLS")
                .apply { init(null, trustManagers.trustManagers, SecureRandom()) }
            val engine = sslContext.createSSLEngine(benignSni, edgePort)
            engine.useClientMode = true
            val parameters = SSLParameters()
            parameters.serverNames = listOf(SNIHostName(benignSni))
            parameters.applicationProtocols = arrayOf("http/1.1")
            engine.sslParameters = parameters
            val upstream = TlsUpstream(socket, engine)
            upstream.handshake()
            val session = engine.session
            val verified = HttpsURLConnection.getDefaultHostnameVerifier().verify(benignSni, session)
            if (!verified) {
                upstream.close()
                throw IOException("edge certificate does not match the benign name $benignSni")
            }
            return upstream
        }
    }

    private fun handshake() {
        engine.beginHandshake()
        val packet = ByteBuffer.allocate(engine.session.packetBufferSize)
        val plain = ByteBuffer.allocate(engine.session.applicationBufferSize)
        var firstFlight = true
        while (true) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    packet.clear()
                    engine.wrap(ByteBuffer.allocate(0), packet)
                    packet.flip()
                    val flight = ByteArray(packet.remaining()).also { packet.get(it) }
                    if (firstFlight) {
                        writeFragmented(flight)
                        firstFlight = false
                    } else {
                        output.write(flight)
                        output.flush()
                    }
                }
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    var underflow = leftover.isEmpty()
                    while (true) {
                        if (underflow) {
                            val raw = ByteArray(16 * 1024)
                            val read = input.read(raw)
                            if (read < 0) throw IOException("edge closed during TLS handshake")
                            leftover += raw.copyOf(read)
                        }
                        val source = ByteBuffer.wrap(leftover)
                        underflow = false
                        while (source.hasRemaining()) {
                            plain.clear()
                            val result = engine.unwrap(source, plain)
                            if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                                underflow = true
                                break
                            }
                            if (result.bytesConsumed() == 0) break
                        }
                        leftover = ByteArray(source.remaining()).also { source.get(it) }
                        if (!underflow) break
                    }
                }
                SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    var task = engine.delegatedTask
                    while (task != null) {
                        task.run()
                        task = engine.delegatedTask
                    }
                }
                SSLEngineResult.HandshakeStatus.FINISHED,
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                -> return
            }
        }
    }

    /** The ClientHello in small pieces, flushed one by one. */
    private fun writeFragmented(flight: ByteArray) {
        var offset = 0
        val fragmentEnd = minOf(flight.size, 512)
        while (offset < fragmentEnd) {
            val size = minOf(8, fragmentEnd - offset)
            output.write(flight, offset, size)
            output.flush()
            offset += size
            runCatching { Thread.sleep(1L) }
        }
        if (offset < flight.size) {
            output.write(flight, offset, flight.size - offset)
            output.flush()
        }
    }
}
