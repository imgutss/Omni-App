package com.v2ray.ang.omni.panel

import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.TimeUnit

/**
 * The panel release source, deliberately separate from the app.
 *
 * Root cause of the old coupling: the only copy of a new panel lived
 * inside the app bundle, so every panel change forced a new app build
 * just to carry the panel. Now panel releases are published to this
 * signed source; «آپدیت به آخرین نسخه» downloads the newest panel,
 * verifies its signature and hash, and publishes it onto the user's
 * own Worker. The panel then opens directly from the Worker, child
 * panels follow the central panel's release bundle, and a panel
 * change never needs a new app version again. The bundled panel is
 * only an offline fallback and can never downgrade a live panel
 * (see [PanelLogic.downgradeBlockReason]).
 */
internal object PanelRelease {

    const val RELEASE_BASE_URL =
        "https://omni-panel-release-dorisroberts7021-2932.vercel.app"

    // ECDSA P-256 public key (X.509 DER, base64). The matching private
    // key signs every published manifest; a manifest that does not
    // verify is refused before anything is downloaded or deployed.
    private const val PUBLIC_KEY_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEK65PMt22vxi7Yt7JcQrYLUgu18jwOcfHvX7pPV3xyt+aJ01EEFn4u6JyFwGu0GR4DNpYLCvEEcUTJH+6ZEwj9A=="

    data class LatestPanel(
        val script: String,
        val build: PanelLogic.PanelBuild,
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** SHA-256 hex of [bytes]. */
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** True when [signatureB64] is a valid release signature of [manifestBytes]. */
    fun verifyManifestSignature(manifestBytes: ByteArray, signatureB64: String): Boolean =
        runCatching {
            val keyBytes = Base64.getDecoder().decode(PUBLIC_KEY_B64)
            val key = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(keyBytes))
            val signature = Signature.getInstance("SHA256withECDSA")
            signature.initVerify(key)
            signature.update(manifestBytes)
            signature.verify(Base64.getDecoder().decode(signatureB64.trim()))
        }.getOrDefault(false)

    /**
     * Pure check of a downloaded release: signature, hash, size and the
     * bundle's own OMNI_BUILD stamp must all agree with the manifest.
     * Returns the verified panel, or null with nothing trusted.
     */
    fun verifyRelease(
        manifestBytes: ByteArray,
        signatureB64: String,
        workerBytes: ByteArray,
    ): LatestPanel? {
        if (!verifyManifestSignature(manifestBytes, signatureB64)) return null
        val manifest = parseJsonObject(manifestBytes.toString(Charsets.UTF_8)) ?: return null
        if (manifest.str("name") != "Omni Panel") return null
        if (workerBytes.size.toLong() != manifest.long("workerBytes", -1L)) return null
        if (sha256Hex(workerBytes) != manifest.str("workerSha256")) return null
        val script = workerBytes.toString(Charsets.UTF_8)
        if (script.length <= 100_000 || !script.contains("cloudflare:sockets")) return null
        val build = PanelLogic.parsePanelBuild(script) ?: return null
        if (build.version != manifest.str("version") ||
            build.revision != manifest.int("revision")
        ) {
            return null
        }
        return LatestPanel(script, build)
    }

    private fun getBytes(url: String): ByteArray {
        val request = Request.Builder().url(url)
            .header("Cache-Control", "no-store")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw PanelException("منبع انتشار پنل پاسخ HTTP ${response.code} داد")
            }
            return response.body?.bytes()
                ?: throw PanelException("منبع انتشار پنل پاسخ خالی داد")
        }
    }

    /**
     * Newest published panel, signature-verified. Throws [PanelException]
     * with a Persian reason when the source is unreachable or untrusted;
     * callers fall back to the bundled panel only through the
     * anti-downgrade guard.
     */
    suspend fun fetchLatest(): LatestPanel = withContext(Dispatchers.IO) {
        val manifestBytes = getBytes("$RELEASE_BASE_URL/manifest.json")
        val signatureB64 = getBytes("$RELEASE_BASE_URL/manifest.sig")
            .toString(Charsets.UTF_8)
        val manifest = parseJsonObject(manifestBytes.toString(Charsets.UTF_8))
            ?: throw PanelException("مانیفست انتشار پنل خوانا نیست؛ آپدیت متوقف شد")
        val workerFile = manifest.str("workerFile")
        if (workerFile.isBlank() || workerFile.contains('/') || workerFile.contains('\\')) {
            throw PanelException("مانیفست انتشار پنل معتبر نیست؛ آپدیت متوقف شد")
        }
        val workerBytes = getBytes("$RELEASE_BASE_URL/$workerFile")
        verifyRelease(manifestBytes, signatureB64, workerBytes)
            ?: throw PanelException(
                "امضا یا هش نسخهٔ منتشرشدهٔ پنل تأیید نشد؛ آپدیت متوقف شد و هیچ چیزی تغییر نکرد"
            )
    }
}
