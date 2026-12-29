package com.v2ray.ang.omni.panel

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.delay
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Panel operations, run only from the app against the user's own
 * Cloudflare account: create, list, guardian health/repair (1101),
 * update, rollback, temporary password, database backup and delete.
 * The app and the panel are the whole path.
 *
 * Safety rules, per Ali's order that the live panel must not be harmed:
 *  - creation only ever makes a NEW worker/database; an existing worker name
 *    is refused, never overwritten;
 *  - repair/update/delete act only on the panel the user picked and
 *    confirmed in the app, and repair/update take a backup first and stop
 *    before deleting anything when the backup cannot be verified;
 *  - listing, health and direct sign-in are read-only and change no
 *    binding or deployment anywhere.
 */
internal class PanelProvisioner(
    private val context: Context,
    private val cf: CloudflareApi,
) {

    /** The bundled panel worker script (repo imgutss/omni), verified by hash. */
    fun bundledScript(): String {
        val manifest = parseJsonObject(
            context.assets.open("omni-panel/manifest.json").bufferedReader().readText()
        )
        // Plain asset: the APK itself compresses it. (A .gz asset would be
        // decompressed and renamed by the Android asset packager.)
        val script = context.assets.open("omni-panel/worker.js").readBytes()
            .toString(Charsets.UTF_8)
        val sha = MessageDigest.getInstance("SHA-256").digest(script.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        check(sha == PanelLogic.manifestWorkerSha256(manifest)) {
            "بستهٔ پنل داخل اپ با هش ثبت‌شده نمی‌خواند؛ ساخت متوقف شد"
        }
        check(script.length > 100_000 && script.contains("cloudflare:sockets")) {
            "بستهٔ پنل داخل اپ کامل نیست؛ ساخت متوقف شد"
        }
        // The bundle's own OMNI_BUILD stamp must agree with the manifest.
        // Asset/manifest drift is exactly how an old bundle once shipped
        // inside a newer app and downgraded the live panel on update.
        val build = PanelLogic.parsePanelBuild(script)
        check(
            build != null &&
                build.version == manifest.str("version") &&
                build.revision == manifest.int("revision"),
        ) {
            "نسخهٔ بستهٔ پنل داخل اپ با مانیفستش نمی‌خواند؛ عملیات متوقف شد تا پنل دانگرید نشود"
        }
        return script
    }

    /** Build identity of the bundled panel, verified against its manifest. */
    fun bundledBuild(): PanelLogic.PanelBuild =
        PanelLogic.parsePanelBuild(bundledScript())
            ?: throw PanelException(
                "نسخهٔ بستهٔ پنل داخل اپ معلوم نیست؛ عملیات متوقف شد تا پنل دانگرید نشود"
            )

    fun bundledVersion(): String = runCatching {
        val manifest = parseJsonObject(
            context.assets.open("omni-panel/manifest.json").bufferedReader().readText()
        )
        "${manifest.str("version")} (rev ${manifest.int("revision")})"
    }.getOrDefault("")


    /**
     * Newest panel to publish: the signed release source first, so a
     * panel change reaches every installed panel from the Worker
     * without a new app version. The bundled panel is only an offline
     * fallback, and only when it is not older than the published one;
     * the anti-downgrade guard still protects the live panel either way.
     */
    suspend fun latestPanel(onStage: (String) -> Unit): PanelRelease.LatestPanel {
        onStage("آخرین نسخهٔ پنل از منبع انتشار گرفته می‌شود…")
        val fetched = runCatching { PanelRelease.fetchLatest() }
        val latest = fetched.getOrNull()
        // The bundled panel is only an offline fallback. It is read
        // lazily and tolerantly: a broken bundle must never block an
        // update that the signed release source can serve. (Reading it
        // eagerly is exactly how the manifest-hash bug once blocked
        // every update, release source included.)
        val bundled = runCatching {
            PanelRelease.LatestPanel(bundledScript(), bundledBuild())
        }.getOrNull()
        if (latest == null) {
            if (bundled == null) {
                throw PanelException(
                    "منبع انتشار پنل در دسترس نبود (${fetched.exceptionOrNull()?.message}) " +
                        "و بستهٔ داخل اپ هم سالم نیست؛ عملیات متوقف شد و هیچ چیزی تغییر نکرد."
                )
            }
            onStage(
                "منبع انتشار پنل در دسترس نبود (${fetched.exceptionOrNull()?.message})؛ " +
                    "از بستهٔ داخل اپ (${bundled.build.label()}) استفاده می‌شود."
            )
            return bundled
        }
        if (bundled != null &&
            PanelLogic.comparePanelBuilds(latest.build, bundled.build) < 0
        ) {
            onStage(
                "نسخهٔ منتشرشده (${latest.build.label()}) از بستهٔ داخل اپ " +
                    "(${bundled.build.label()}) قدیمی‌تر است؛ بستهٔ داخل اپ منتشر می‌شود."
            )
            return bundled
        }
        onStage("آخرین نسخهٔ پنل ${latest.build.label()} گرفته و امضایش تأیید شد.")
        return latest
    }

    /**
     * Creates a brand-new panel on the user's account: D1 and the bundled
     * worker, in exactly the central panel installer's proven shape
     * (deployOmniToAccount), then first-run setup
     * with the admin credentials the user chose. Every stage reports in
     * Persian; on failure whatever was created for this attempt is removed
     * again so no half-panel is left behind.
     */
    suspend fun createPanel(
        workerName: String,
        adminUsername: String,
        adminPassword: String,
        onStage: (String) -> Unit,
    ): OwnedPanel {
        require(PanelLogic.validWorkerName(workerName)) {
            "نام ورکر باید انگلیسی کوچک، عدد یا خط تیره و حداکثر ۶۳ کاراکتر باشد"
        }
        require(PanelLogic.validNewAdminPassword(adminPassword)) {
            "رمز مدیر باید حداقل ${PanelLogic.MIN_ADMIN_PASSWORD_LENGTH} کاراکتر باشد"
        }
        // Creation only ever makes a NEW worker (an existing name is
        // refused below), so it can never overwrite a live panel. The
        // script itself comes from latestPanel(): the signed release
        // source first, the verified bundle only as offline fallback.

        onStage("۱ از ۷ — بررسی توکن Cloudflare…")
        cf.verifyToken()
        onStage("۲ از ۷ — پیدا کردن حساب Cloudflare…")
        val accounts = cf.accounts()
        if (accounts.isEmpty()) {
            throw PanelException("هیچ اکانت Cloudflare در دسترس این توکن نیست")
        }
        val account = accounts.first()
        onStage("۳ از ۷ — بررسی نام ورکر روی حساب «${account.name}»…")
        if (cf.workerSettings(account.id, workerName) != null) {
            throw PanelException(
                "ورکری با این نام از قبل روی حساب شما هست؛ برای اینکه چیزی بازنویسی نشود " +
                    "یک نام تازه انتخاب کنید"
            )
        }
        var subdomain = runCatching { cf.workersSubdomain(account.id) }.getOrDefault("")
        if (subdomain.isBlank()) {
            onStage("• ساب‌دامین workers.dev ساخته می‌شود…")
            val slugBase = workerName.lowercase()
                .replace(Regex("[^a-z0-9-]"), "-").trim('-').take(22).ifBlank { "omni" }
            val candidates = listOf(
                slugBase,
                "$slugBase-${randomSuffix(4)}",
                "svc-${randomSuffix(6)}",
            )
            for (candidate in candidates) {
                subdomain = runCatching {
                    cf.createWorkersSubdomain(account.id, candidate)
                }.getOrDefault("")
                if (subdomain.isNotBlank()) break
            }
            if (subdomain.isBlank()) {
                throw PanelException(
                    "ساب‌دامین workers.dev روی حساب شما آماده نشد؛ " +
                        "یک بار در داشبورد Cloudflare بخش Workers را باز کنید و دوباره تلاش کنید"
                )
            }
        }
        val publicHost = "$workerName.$subdomain.workers.dev"
        val panelUrl = "https://$publicHost"

        var databaseId = ""
        var workerCreated = false
        try {
            onStage("۴ از ۷ — ساخت دیتابیس D1…")
            databaseId = cf.createD1(account.id, "omni-$workerName-db")

            onStage("۵ از ۷ — آماده‌سازی آخرین نسخهٔ پنل…")
            val script = latestPanel(onStage).script
            // Exactly the central panel installer's bindings
            // (deployOmniToAccount in the panel source): D1 plus the
            // panel's own vars/secrets. No KV, no RELEASES, no Durable
            // Object binding and no bot binding is invented here — the
            // EGRESS/exports pair the app used to add, on top of a
            // version body whose module was never attached, is what
            // Cloudflare rejected with 10021 and then 10061.
            val bindings = JsonArray()
                .put(JsonObject().put("type", "d1").put("name", "DB").put("id", databaseId))
                .put(plainText("PANEL_NAME", "Omni"))
                .put(plainText("PUBLIC_HOST", publicHost))
                .put(secretText("OMNI_DATA_KEY", randomSuffix(32)))
            val metadata = JsonObject()
                .put("main_module", "worker.js")
                .put("compatibility_date", "2025-01-01")
                .put(
                    "compatibility_flags",
                    jsonArrayOfStrings(listOf("nodejs_compat", "global_fetch_strictly_public")),
                )
                .put("bindings", bindings)

            onStage("۶ از ۷ — انتشار ورکر و اتصال دیتابیس…")
            val workerId = cf.createWorker(account.id, workerName)
            workerCreated = true
            cf.deployVersion(account.id, workerId, script, metadata)
            cf.setWorkerSubdomain(account.id, workerName, enabled = true)
            runCatching {
                cf.setWorkerSchedules(account.id, workerName, listOf("0-59/5 * * * *"))
            }

            onStage("۷ از ۷ — راه‌اندازی مدیر پنل و بررسی پاسخ…")
            val health = waitHealthy(panelUrl)
            val api = PanelApi(panelUrl)
            if (!health.installed) {
                api.setup(adminUsername, adminPassword)
            }
            val finalHealth = PanelApi.health(panelUrl)
            return OwnedPanel(
                workerName = workerName,
                accountId = account.id,
                baseUrl = panelUrl,
                databaseId = databaseId,
                adminUsername = adminUsername,
                adminPassword = adminPassword,
                createdByApp = true,
                lastHealth = finalHealth.state,
                lastCheckedAt = System.currentTimeMillis(),
            )
        } catch (error: Exception) {
            // Roll this attempt back: nothing half-built stays on the account.
            if (workerCreated) {
                runCatching { cf.deleteWorker(account.id, workerName) }
            }
            if (databaseId.isNotBlank()) {
                runCatching { cf.deleteD1(account.id, databaseId) }
            }
            throw error
        }
    }

    /** Panels already on the account, matched to workers that look like Omni. */
    suspend fun discoverPanels(): List<OwnedPanel> {
        cf.verifyToken()
        val found = mutableListOf<OwnedPanel>()
        for (account in cf.accounts()) {
            val subdomain = runCatching { cf.workersSubdomain(account.id) }
                .getOrDefault("")
            if (subdomain.isBlank()) continue
            for (worker in cf.listWorkers(account.id)) {
                val settings = runCatching {
                    cf.workerSettings(account.id, worker.name)
                }.getOrNull() ?: continue
                val bindings = settings.arr("bindings") ?: JsonArray()
                var databaseId = ""
                var isPanel = false
                for (index in 0 until bindings.size()) {
                    val binding = bindings.objAt(index) ?: continue
                    if (binding.str("type") == "d1" &&
                        binding.str("name") == "DB"
                    ) {
                        databaseId = binding.str("id")
                            .ifBlank { binding.str("database_id") }
                        isPanel = true
                    }
                    if (binding.str("name") == "PUBLIC_HOST") isPanel = true
                }
                if (!isPanel) continue
                found += OwnedPanel(
                    workerName = worker.name,
                    accountId = account.id,
                    baseUrl = "https://${worker.name}.$subdomain.workers.dev",
                    databaseId = databaseId,
                )
            }
        }
        return found
    }

    /**
     * Repair / anti-1101 from the app only, with the user's own
     * Cloudflare token. First the captured script is redeployed in
     * place with `keep_bindings`, so every secret survives untouched;
     * only when
     * that does not bring the panel back is the worker deleted and
     * recreated on the SAME D1 database so users and subscription links
     * survive. Secret values cannot be read back through the API, so on
     * that last path they are dropped and named in the result.
     */
    suspend fun repairPanel(
        panel: OwnedPanel,
        onStage: (String) -> Unit,
    ): String {
        onStage("بکاپ قبل از ترمیم گرفته می‌شود…")
        val capture = capture(panel)
        // Anti-downgrade guard: repair republishes the panel's OWN
        // captured script, never the app bundle, so it cannot downgrade
        // the panel. The one unsafe case is a captured script older
        // than the build the live panel reports — refuse that.
        val capturedBuild = PanelLogic.parsePanelBuild(capture.script)
        val liveHealth = PanelApi.health(panel.baseUrl)
        if (capturedBuild != null && liveHealth.revision > 0) {
            PanelLogic.downgradeBlockReason(
                capturedBuild,
                PanelLogic.PanelBuild(
                    liveHealth.version, liveHealth.revision, liveHealth.buildMd5,
                ),
                "نسخهٔ زندهٔ پنل",
            )?.let { throw PanelException(it) }
        }
        val backupFile = saveBackupFile(panel, capture)

        onStage("بکاپ ذخیره و بررسی شد (${backupFile.name}). اول بازنشر درجا با حفظ همهٔ سکرت‌ها…")
        val inPlaceBindings = JsonArray()
        val capturedBindings = capture.settings.arr("bindings") ?: JsonArray()
        for (index in 0 until capturedBindings.size()) {
            val binding = capturedBindings.objAt(index) ?: continue
            if (PanelLogic.isLegacyBinding(binding.str("name"))) continue
            if (binding.str("type") == "secret_text") continue // kept, not resent
            inPlaceBindings.put(uploadBinding(binding))
        }
        if ((0 until capturedBindings.size()).none {
                capturedBindings.objAt(it)?.str("name") == "OMNI_DATA_KEY"
            }
        ) {
            inPlaceBindings.put(secretText("OMNI_DATA_KEY", randomSuffix(32)))
        }
        val inPlaceMetadata = JsonObject()
            .put("exports", capture.exports)
            .put("main_module", "worker.js")
            .put(
                "compatibility_date",
                capture.settings.str("compatibility_date", "2024-09-23"),
            )
            .put(
                "compatibility_flags",
                capture.settings.arr("compatibility_flags") ?: JsonArray(),
            )
            .put("bindings", inPlaceBindings)
            .put("keep_bindings", jsonArrayOfStrings(listOf("secret_text", "secret_key")))
        val inPlaceHealth = runCatching {
            cf.uploadScript(panel.accountId, panel.workerName, capture.script, inPlaceMetadata)
            waitHealthy(panel.baseUrl)
        }.getOrNull()
        if (inPlaceHealth != null && (inPlaceHealth.healthy || inPlaceHealth.state == "setup")) {
            deleteLegacySecrets(panel, capturedBindings)
            return "ترمیم انجام شد؛ ورکر درجا بازنشر شد و دیتابیس، کاربران و " +
                "لینک‌ها سر جایشان ماندند. سلامت: ${inPlaceHealth.persian()}"
        }

        onStage("بازنشر درجا پنل را برنگرداند؛ ورکر حذف و روی همان دیتابیس ساخته می‌شود…")

        val droppedSecrets = mutableListOf<String>()
        val bindings = JsonArray()
        val oldBindings = capture.settings.arr("bindings") ?: JsonArray()
        for (index in 0 until oldBindings.size()) {
            val binding = oldBindings.objAt(index) ?: continue
            when {
                PanelLogic.isLegacyBinding(binding.str("name")) -> Unit // gone for good
                binding.str("type") == "secret_text" -> {
                    if (binding.str("name") != "OMNI_DATA_KEY") {
                        droppedSecrets += binding.str("name")
                    }
                }
                binding.str("type") == "d1" -> bindings.put(
                    JsonObject().put("type", "d1").put("name", binding.str("name"))
                        .put(
                            "id",
                            binding.str("id").ifBlank { binding.str("database_id") },
                        )
                )
                binding.str("type") == "kv_namespace" -> bindings.put(
                    JsonObject().put("type", "kv_namespace")
                        .put("name", binding.str("name"))
                        .put(
                            "namespace_id",
                            binding.str("namespace_id").ifBlank { binding.str("id") },
                        )
                )
                binding.str("type") == "durable_object_namespace" -> bindings.put(
                    JsonObject().put("type", "durable_object_namespace")
                        .put("name", binding.str("name"))
                        .put("class_name", binding.str("class_name"))
                )
                binding.str("type") == "plain_text" -> bindings.put(uploadBinding(binding))
                else -> bindings.put(parseJsonObject(binding.toString()) ?: JsonObject())
            }
        }
        // The old OMNI_DATA_KEY value cannot be read back; a fresh one
        // keeps panel encryption working from here on.
        bindings.put(secretText("OMNI_DATA_KEY", randomSuffix(32)))
        val metadata = JsonObject()
            .put("main_module", "worker.js")
            .put(
                "compatibility_date",
                capture.settings.str("compatibility_date", "2024-09-23"),
            )
            .put(
                "compatibility_flags",
                capture.settings.arr("compatibility_flags") ?: JsonArray(),
            )
            .put("bindings", bindings)
        // Carry the active version's own exports declarations through;
        // inventing an exports block (or dropping it while keeping a
        // Durable Object binding) is what Cloudflare rejects with 10061.
        if (capture.exports.size() > 0) {
            metadata.put("exports", capture.exports)
        }

        cf.deleteWorker(panel.accountId, panel.workerName)
        var uploaded = false
        var lastError: Exception? = null
        for (attempt in 0 until 3) {
            try {
                cf.uploadScript(panel.accountId, panel.workerName, capture.script, metadata)
                uploaded = true
                break
            } catch (error: Exception) {
                lastError = error
                delay(800)
            }
        }
        if (!uploaded) {
            throw PanelException(
                "بازسازی ورکر کامل نشد؛ دیتابیس دست نخورده و بکاپ روی گوشی محفوظ است " +
                    "(${backupFile.absolutePath}). خطا: ${lastError?.message}"
            )
        }
        runCatching {
            cf.setWorkerSubdomain(
                panel.accountId, panel.workerName,
                enabled = capture.subdomain?.bool("enabled", true) ?: true,
            )
        }
        val crons = buildList {
            for (index in 0 until capture.schedules.size()) {
                capture.schedules.objAt(index)?.str("cron")
                    ?.takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }
        if (crons.isNotEmpty()) {
            runCatching { cf.setWorkerSchedules(panel.accountId, panel.workerName, crons) }
        }
        onStage("سلامت پنل بعد از ترمیم بررسی می‌شود…")
        val health = waitHealthy(panel.baseUrl)
        return buildString {
            append("ترمیم انجام شد؛ ورکر روی همان دیتابیس ساخته شد و کاربران و لینک‌ها ماندند. ")
            append("سلامت: ${health.persian()}")
            if (droppedSecrets.isNotEmpty()) {
                append(
                    " توجه: مقدار این سکرت‌ها از API خوانده نمی‌شود و دوباره وارد نشدند، " +
                        "پس حذف شدند: ${droppedSecrets.joinToString()}. " +
                        "اگر پنل لازمشان دارد، از داشبورد Cloudflare دوباره بگذارید."
                )
            }
        }
    }

    /**
     * Update to the newest published panel version, keeping every existing binding
     * (secrets included, via keep_bindings) and the same database.
     */
    suspend fun updatePanel(panel: OwnedPanel, onStage: (String) -> Unit): String {
        onStage("نسخهٔ زندهٔ پنل و بستهٔ انتشار بررسی می‌شود تا دانگرید نشود…")
        val capture = capture(panel)
        val latest = latestPanel(onStage)
        val script = latest.script
        val candidate = latest.build
        val bindings = JsonArray()
        val oldBindings = capture.settings.arr("bindings") ?: JsonArray()
        var releasesNamespaceId = ""
        for (index in 0 until oldBindings.size()) {
            val binding = oldBindings.objAt(index) ?: continue
            if (binding.str("name") == "RELEASES" &&
                binding.str("type") == "kv_namespace"
            ) {
                releasesNamespaceId = binding.str("namespace_id")
                    .ifBlank { binding.str("id") }
            }
            if (PanelLogic.isLegacyBinding(binding.str("name"))) continue
            if (binding.str("type") == "secret_text") continue // kept, not resent
            bindings.put(uploadBinding(binding))
        }
        if ((0 until oldBindings.size()).none {
                oldBindings.objAt(it)?.str("name") == "OMNI_DATA_KEY"
            }
        ) {
            bindings.put(secretText("OMNI_DATA_KEY", randomSuffix(32)))
        }
        // Anti-downgrade guard, BEFORE any write (no KV sync, no upload):
        // the bundled panel must not be older than the live panel, nor
        // older than the central panel's releases/current bundle that
        // child panels upgrade from. This is the exact failure that
        // once rolled the central panel and every child back to
        // rev 165 and removed the «اتصال داخل Omni» button.
        val liveBuild = PanelLogic.parsePanelBuild(capture.script)
        if (liveBuild == null) {
            val health = PanelApi.health(panel.baseUrl)
            if (health.revision <= 0 && health.version.isBlank()) {
                throw PanelException(
                    "نسخهٔ زندهٔ این پنل معلوم نشد؛ برای جلوگیری از دانگرید آپدیت " +
                        "متوقف شد و هیچ چیزی تغییر نکرد."
                )
            }
            PanelLogic.downgradeBlockReason(
                candidate,
                PanelLogic.PanelBuild(health.version, health.revision, health.buildMd5),
                "نسخهٔ زندهٔ پنل",
            )?.let { throw PanelException(it) }
        } else {
            PanelLogic.downgradeBlockReason(candidate, liveBuild, "نسخهٔ زندهٔ پنل")
                ?.let { throw PanelException(it) }
            // The running panel may report a newer build than the
            // captured script (e.g. a just-finished deploy); honour both.
            val health = PanelApi.health(panel.baseUrl)
            if (health.revision > 0) {
                PanelLogic.downgradeBlockReason(
                    candidate,
                    PanelLogic.PanelBuild(
                        health.version, health.revision, health.buildMd5,
                    ),
                    "نسخهٔ زندهٔ پنل",
                )?.let { throw PanelException(it) }
            }
        }
        if (releasesNamespaceId.isNotBlank()) {
            val releaseBundle = cf.getKvValue(
                panel.accountId, releasesNamespaceId, "releases/current",
            )
            if (!releaseBundle.isNullOrBlank()) {
                val releaseBuild = PanelLogic.parsePanelBuild(releaseBundle)
                if (releaseBuild == null) {
                    throw PanelException(
                        "نسخهٔ بستهٔ انتشار پنل اصلی معلوم نشد؛ برای جلوگیری از " +
                            "دانگرید آپدیت متوقف شد و هیچ چیزی تغییر نکرد."
                    )
                }
                PanelLogic.downgradeBlockReason(
                    candidate, releaseBuild, "بستهٔ انتشار پنل اصلی",
                )?.let { throw PanelException(it) }
            }
        }
        onStage("بکاپ قبل از آپدیت گرفته می‌شود…")
        saveBackupFile(panel, capture)
        onStage("نسخهٔ ${candidate.label()} با حفظ همهٔ بایندینگ‌ها روی ورکر منتشر می‌شود…")
        if (releasesNamespaceId.isNotBlank()) {
            // Central panel: sync releases/current with the bundle being
            // uploaded BEFORE the upload, exactly like the panel's own
            // deploy tool. The panels created from this panel upgrade
            // from that bundle and refuse it when it does not match the
            // central panel, so updating the worker alone would strand
            // every child panel on the old version.
            onStage("بستهٔ انتشار پنل اصلی همگام می‌شود تا پنل‌های ساخته‌شده هم به‌روز شوند…")
            cf.putKvValue(
                panel.accountId, releasesNamespaceId, "releases/current", script,
            )
        }
        val metadata = JsonObject()
            .put("exports", capture.exports)
            .put("main_module", "worker.js")
            .put(
                "compatibility_date",
                capture.settings.str("compatibility_date", "2024-09-23"),
            )
            .put(
                "compatibility_flags",
                capture.settings.arr("compatibility_flags") ?: JsonArray(),
            )
            .put("bindings", bindings)
            .put("keep_bindings", jsonArrayOfStrings(listOf("secret_text", "secret_key")))
        cf.uploadScript(panel.accountId, panel.workerName, script, metadata)
        onStage("سلامت پنل بعد از آپدیت بررسی می‌شود…")
        val health = waitHealthy(panel.baseUrl)
        if (health.healthy || health.state == "setup") {
            deleteLegacySecrets(panel, oldBindings)
        }
        return "آپدیت به آخرین نسخهٔ پنل (${candidate.label()}) روی ورکر انجام شد؛ " +
            "دیتابیس و کاربران ماندند. سلامت: ${health.persian()}"
    }

    /**
     * «پنل نگهبان» from the app: live health first; when the panel is not
     * healthy, one-click repair (backup first, inside [repairPanel])
     * with the user's own Cloudflare token. A healthy panel is left
     * completely untouched.
     */
    suspend fun guardian(
        panel: OwnedPanel,
        repairIfNeeded: Boolean,
        onStage: (String) -> Unit,
    ): String {
        onStage("سلامت‌سنجی زندهٔ پنل…")
        val health = PanelApi.health(panel.baseUrl)
        if (health.healthy || health.state == "setup") {
            return "نگهبان: پنل سالم است و دست نخورد. سلامت: ${health.persian()}" +
                if (health.version.isNotBlank()) " — نسخه ${health.version}" else ""
        }
        if (!repairIfNeeded) {
            return "نگهبان: پنل سالم نیست (${health.persian()}" +
                (if (health.detail.isNotBlank()) " — ${health.detail}" else "") +
                "). برای ترمیم خودکار با بکاپ، «نگهبان: ترمیم و رفع 1101» را بزنید."
        }
        onStage("پنل سالم نیست (${health.persian()})؛ ترمیم با بکاپ قبلش شروع می‌شود…")
        return repairPanel(panel, onStage)
    }

    /**
     * One binding as it must be re-uploaded: sensitive plain_text values
     * (legacy secret names included, so existing panels keep decrypting
     * their stored tokens) become secret_text with the same value, and a
     * D1 binding is normalised to `id`. Mirrors the panel's own
     * panelCfBindings / deploy tool mapping.
     */
    private fun uploadBinding(binding: JsonObject): JsonObject {
        val type = binding.str("type")
        val name = binding.str("name")
        return when {
            type == "plain_text" && name in SENSITIVE_BINDINGS ->
                secretText(name, binding.str("text"))
            type == "d1" -> JsonObject()
                .put("type", "d1").put("name", name)
                .put("id", binding.str("id").ifBlank { binding.str("database_id") })
            else -> parseJsonObject(binding.toString()) ?: JsonObject()
        }
    }

    /** Rollback to the previous deployed version. */
    suspend fun rollbackPanel(panel: OwnedPanel): String {
        val versions = cf.listVersions(panel.accountId, panel.workerName)
        if (versions.size < 2) {
            throw PanelException("نسخهٔ قبلی برای بازگشت پیدا نشد")
        }
        val previous = versions[1]
        cf.deployExistingVersion(panel.accountId, panel.workerName, previous.id)
        val health = waitHealthy(panel.baseUrl)
        return "بازگشت به نسخهٔ قبلی (شماره ${previous.number}) انجام شد. " +
            "سلامت: ${health.persian()}"
    }

    /**
     * Temporary admin password: a fresh password written
     * straight into the panel's D1 with the panel's own PBKDF2 format, so it
     * works even when the old password is forgotten. Returns the password
     * once, for the user to copy; it is not stored by the app.
     */
    suspend fun temporaryPassword(panel: OwnedPanel): String {
        if (panel.databaseId.isBlank()) {
            throw PanelException("شناسهٔ دیتابیس این پنل معلوم نیست؛ اول «فهرست پنل‌ها» را تازه کنید")
        }
        val password = "Omni-" + randomSuffix(10)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val hash = pbkdf2Hex(password, salt, iterations = 100_000)
        val saltHex = salt.joinToString("") { "%02x".format(it) }
        val rows = cf.d1Query(
            panel.accountId, panel.databaseId,
            "SELECT username FROM accounts ORDER BY id LIMIT 1",
        )
        val username = rows.objAt(0)?.str("username").orEmpty()
            .ifBlank { panel.adminUsername }
        cf.d1Query(
            panel.accountId, panel.databaseId,
            "UPDATE accounts SET pass_hash = ?, pass_salt = ? WHERE username = ?",
            listOf(hash, saltHex, username),
        )
        cf.d1Query(
            panel.accountId, panel.databaseId,
            "DELETE FROM sessions",
        )
        return password
    }

    /** Delete the worker (and optionally its D1) — only on explicit confirm. */
    suspend fun deletePanel(panel: OwnedPanel, deleteDatabase: Boolean): String {
        cf.deleteWorker(panel.accountId, panel.workerName)
        var note = "ورکر پنل حذف شد."
        if (deleteDatabase && panel.databaseId.isNotBlank()) {
            cf.deleteD1(panel.accountId, panel.databaseId)
            note += " دیتابیس D1 هم حذف شد؛ کاربران و لینک‌ها دیگر برنمی‌گردند."
        } else {
            note += " دیتابیس D1 نگه داشته شد."
        }
        return note
    }

    private data class Capture(
        val settings: JsonObject,
        val script: String,
        val schedules: JsonArray,
        val subdomain: JsonObject?,
        /** Active version's Durable Object exports; carried through repair/update. */
        val exports: JsonObject,
    )

    private suspend fun capture(panel: OwnedPanel): Capture {
        val settings = cf.workerSettings(panel.accountId, panel.workerName)
            ?: throw PanelException("این ورکر روی حساب شما پیدا نشد؛ چیزی حذف نشد")
        val script = cf.downloadScript(panel.accountId, panel.workerName)
        if (script.length < 10_000 || !script.contains("cloudflare:sockets")) {
            throw PanelException("سورس فعلی ورکر قابل تأیید نیست؛ چیزی حذف نشد")
        }
        val schedules = runCatching {
            cf.workerSchedules(panel.accountId, panel.workerName)
        }.getOrDefault(JsonArray())
        val subdomain = runCatching {
            cf.workerSubdomain(panel.accountId, panel.workerName)
        }.getOrNull()
        val exports = runCatching {
            cf.workerExports(panel.accountId, panel.workerName)
        }.getOrDefault(JsonObject())
        return Capture(settings, script, schedules, subdomain, exports)
    }

    private fun saveBackupFile(panel: OwnedPanel, capture: Capture): File {
        val dir = File(context.filesDir, "omni-panel-backups").apply { mkdirs() }
        val file = File(
            dir,
            "${panel.workerName}-${System.currentTimeMillis()}.json",
        )
        val payload = JsonObject()
            .put("workerName", panel.workerName)
            .put("accountId", panel.accountId)
            .put("baseUrl", panel.baseUrl)
            .put("databaseId", panel.databaseId)
            .put("at", System.currentTimeMillis())
            .put("settings", capture.settings)
            .put("schedules", capture.schedules)
            .put("subdomain", capture.subdomain ?: JsonObject())
            .put(
                "scriptBase64",
                Base64.encodeToString(
                    capture.script.toByteArray(Charsets.UTF_8), Base64.NO_WRAP,
                ),
            )
        file.writeText(payload.toString())
        check(file.length() > 10_000) { "بکاپ روی گوشی کامل نوشته نشد؛ عملیات متوقف شد" }
        return file
    }

    private suspend fun waitHealthy(baseUrl: String): PanelHealth {
        var health = PanelApi.health(baseUrl)
        for (wait in listOf(600L, 1_200L, 2_300L, 4_000L)) {
            if (health.healthy || health.state == "setup") return health
            delay(wait)
            health = PanelApi.health(baseUrl)
        }
        return health
    }

    /**
     * Delete chat-bot-era secrets from the Worker after a successful
     * update/repair. Best-effort: the panel is already healthy on the
     * new version, and a failed delete is retried on the next update.
     */
    private suspend fun deleteLegacySecrets(panel: OwnedPanel, bindings: JsonArray) {
        for (index in 0 until bindings.size()) {
            val binding = bindings.objAt(index) ?: continue
            val name = binding.str("name")
            if (!PanelLogic.isLegacyBinding(name)) continue
            if (binding.str("type") != "secret_text" &&
                binding.str("type") != "secret_key"
            ) continue
            runCatching { cf.deleteSecret(panel.accountId, panel.workerName, name) }
        }
    }

    private fun plainText(name: String, text: String): JsonObject =
        JsonObject().put("type", "plain_text").put("name", name).put("text", text)

    private fun secretText(name: String, text: String): JsonObject =
        JsonObject().put("type", "secret_text").put("name", name).put("text", text)

    companion object {
        /** Binding names whose values must never ride as plain_text. */
        private val SENSITIVE_BINDINGS =
            setOf("OMNI_DATA_KEY")

        private const val ALPHABET =
            "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789"

        fun randomSuffix(length: Int): String {
            val random = SecureRandom()
            return buildString {
                repeat(length) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
            }
        }

        /** The panel's password hash: PBKDF2-HMAC-SHA256, hex, 256-bit. */
        fun pbkdf2Hex(password: String, salt: ByteArray, iterations: Int): String {
            val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
            val bits = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            return bits.joinToString("") { "%02x".format(it) }
        }
    }
}
