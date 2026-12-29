package com.v2ray.ang.omni.panel

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted on-phone store for «پنل من»: the user's own Cloudflare token and
 * the panels they own (with the panel admin password they chose). Android
 * Keystore owns the AES-GCM key, exactly like the Hub store; the token is
 * never logged, never shown back, and leaves the phone only as the
 * Authorization header to api.cloudflare.com.
 */
internal class PanelStore(context: Context) {
    private val preferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val lock = Any()

    fun cloudflareToken(): String = synchronized(lock) {
        read()?.str("cfToken").orEmpty()
    }

    fun saveCloudflareToken(token: String) = synchronized(lock) {
        val root = read() ?: JsonObject()
        root.put("cfToken", token.trim())
        write(root)
    }

    fun forgetCloudflareToken() = synchronized(lock) {
        val root = read() ?: JsonObject()
        root.remove("cfToken")
        write(root)
    }

    fun panels(): List<OwnedPanel> = synchronized(lock) {
        val array = read()?.arr("panels") ?: return@synchronized emptyList()
        buildList {
            for (index in 0 until array.size()) {
                array.objAt(index)?.let { add(OwnedPanel.fromJson(it)) }
            }
        }.filter { it.workerName.isNotBlank() && it.baseUrl.isNotBlank() }
    }

    fun replace(panel: OwnedPanel) = synchronized(lock) {
        val current = panels().filterNot { it.id == panel.id } + panel
        val root = read() ?: JsonObject()
        root.put("panels", JsonArray().apply { current.forEach { add(it.toJson()) } })
        write(root)
    }

    fun remove(panelId: String) = synchronized(lock) {
        val current = panels().filterNot { it.id == panelId }
        val root = read() ?: JsonObject()
        root.put("panels", JsonArray().apply { current.forEach { add(it.toJson()) } })
        write(root)
    }

    private fun read(): JsonObject? {
        val payload = preferences.getString(KEY_PAYLOAD, null) ?: return null
        return try {
            parseJsonObject(decrypt(payload)) ?: JsonObject()
        } catch (error: Exception) {
            throw PanelException("ذخیرهٔ امن پنل خوانده نشد").initCause(error) as PanelException
        }
    }

    private fun write(root: JsonObject) {
        try {
            val encrypted = encrypt(root.toString())
            if (!preferences.edit().putString(KEY_PAYLOAD, encrypted).commit()) {
                throw PanelException("ذخیرهٔ امن پنل به‌روزرسانی را قبول نکرد")
            }
        } catch (error: PanelException) {
            throw error
        } catch (error: Exception) {
            throw PanelException("ذخیرهٔ امن پنل نوشته نشد").initCause(error) as PanelException
        }
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        require(bytes.size > GCM_IV_BYTES) { "Invalid encrypted panel payload" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(GCM_TAG_BITS, bytes, 0, GCM_IV_BYTES),
        )
        val plain = cipher.doFinal(bytes, GCM_IV_BYTES, bytes.size - GCM_IV_BYTES)
        return String(plain, StandardCharsets.UTF_8)
    }

    private companion object {
        const val PREFS = "omni_panel_secure"
        const val KEY_PAYLOAD = "panel_v1"
        const val KEY_ALIAS = "omni.panel.aes.v1"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}
