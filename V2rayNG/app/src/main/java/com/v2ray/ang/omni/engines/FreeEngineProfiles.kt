package com.v2ray.ang.omni.engines

import com.google.gson.JsonObject
import com.v2ray.ang.core.QuicCore
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType

/**
 * One-tap profiles for the free engines that bring their own servers:
 * Lantern and Geph bring their servers, ByeDPI desyncs locally. Each is
 * stored as an ordinary profile in its own group; nothing here says
 * "connected" — the screen proves real traffic through the tunnel first,
 * like every other engine.
 */
object FreeEngineProfiles {

    /** Lantern: the official radiance backend brings Lantern's free servers. */
    fun saveLantern(country: String? = null): String {
        val profile = ProfileItem.create(EConfigType.LANTERN)
        profile.remarks = "Lantern"
        profile.server = "lantern.io"
        profile.serverPort = "443"
        country?.takeIf { it.isNotBlank() }?.let {
            profile.engineParameters = JsonObject().apply {
                addProperty("country", it.lowercase())
            }.toString()
        }
        return EngineProfiles.saveProfile("Lantern", profile)
            .ifBlank { throw EngineNet.StageException("Lantern", "profile could not be stored") }
    }

    /**
     * A Geph account code (secret) ready to store, or null when [raw] is
     * not one: spaces/dashes removed, Persian/Arabic digits folded, then
     * 16 to 40 digits. See [QuicCore.normalizeGephSecret].
     */
    fun normalizeGephSecret(raw: String?): String? = QuicCore.normalizeGephSecret(raw)

    /**
     * Geph by account code: the primary route. Geph closed the
     * username/password path server-side for accounts that have a secret,
     * so the code the account page shows is what actually signs in.
     */
    fun saveGephSecret(secret: String, exit: String = "auto"): String {
        val normalized = normalizeGephSecret(secret)
            ?: throw EngineNet.StageException(
                "Geph", "the account code must be 16 to 40 digits",
            )
        val profile = ProfileItem.create(EConfigType.GEPH)
        profile.remarks = "Geph"
        profile.server = "geph.io"
        profile.serverPort = "443"
        profile.username = ""
        profile.password = ""
        profile.engineParameters = JsonObject().apply {
            addProperty("exit", exit)
            addProperty("secret", normalized)
        }.toString()
        return EngineProfiles.saveProfile("Geph", profile)
            .ifBlank { throw EngineNet.StageException("Geph", "profile could not be stored") }
    }

    /**
     * Geph by username/password: the advanced route only. It still works
     * for legacy accounts without a secret, and the screen warns that
     * secret accounts are refused on this path.
     */
    fun saveGeph(username: String, password: String, exit: String = "auto"): String {
        val profile = ProfileItem.create(EConfigType.GEPH)
        profile.remarks = "Geph"
        profile.server = "geph.io"
        profile.serverPort = "443"
        profile.username = username
        profile.password = password
        profile.engineParameters = JsonObject().apply {
            addProperty("exit", exit)
        }.toString()
        return EngineProfiles.saveProfile("Geph", profile)
            .ifBlank { throw EngineNet.StageException("Geph", "profile could not be stored") }
    }

    /** ByeDPI: ciadpi desyncs locally; no server, no account, no root. */
    fun saveByedpi(args: String): String {
        val profile = ProfileItem.create(EConfigType.BYEDPI)
        profile.remarks = "ByeDPI"
        profile.server = "127.0.0.1"
        profile.serverPort = "1080"
        profile.engineParameters = args
        return EngineProfiles.saveProfile("ByeDPI", profile)
            .ifBlank { throw EngineNet.StageException("ByeDPI", "profile could not be stored") }
    }

    /** The desync presets offered on the free-engines screen. */
    val BYEDPI_PRESETS = listOf(
        "ByeDPI: disorder + tlsrec" to "--disorder 1 --auto=torst --tlsrec 1+s",
        "ByeDPI: fake TTL" to "--fake -1 --ttl 8",
        "ByeDPI: split + disorder" to "--split 1 --disorder 3+s --auto=torst --tlsrec 1+s",
        "ByeDPI: OOB" to "--oob 1 --auto=torst --tlsrec 1+s",
        "ByeDPI: auto torst+ssl_err" to "--disorder 1 --auto=torst,ssl_err --tlsrec 1+s",
    )
}
