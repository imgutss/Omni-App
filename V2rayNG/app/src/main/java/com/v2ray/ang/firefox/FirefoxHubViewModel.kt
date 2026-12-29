package com.v2ray.ang.firefox

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.core.FirefoxCoreManager
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.firefox.hub.FirefoxLabels
import com.v2ray.ang.firefox.hub.FirefoxNetSettings
import com.v2ray.ang.firefox.shield.Blackbox
import com.v2ray.ang.firefox.shield.FirefoxAutoPilot
import com.v2ray.ang.firefox.shield.FirefoxQuotaGuard
import com.v2ray.ang.firefox.shield.HybridShield
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * The Firefox section's work, rebuilt around three questions: connect, accounts, locations.
 *
 * Nothing an account contains is kept here. The engine holds the tokens in the app's private
 * folder and answers over loopback; this holds only what the screen shows.
 *
 * Two rules shape everything below:
 * - **"Connected" is only said after real traffic is proven.** Starting the service is not
 *   connecting; the phase stays [ConnectPhase.VERIFYING] until the engine's own end-to-end
 *   test comes back through the tunnel with an exit IP.
 * - **Sign-in must work on an ordinary connection.** The first time this screen meets an
 *   engine it applies the rescue defaults (encrypted DNS, ClientHello split, shared relay,
 *   Iran bypass) that the engine ships switched off, and a sign-in that still fails on the
 *   network escalates the split one rung instead of failing the same way forever.
 */
class FirefoxHubViewModel(application: Application) : AndroidViewModel(application) {

    enum class Engine { STARTING, READY, MISSING }

    enum class ConnectPhase {
        /** Tunnel off. */
        OFF,

        /** One-tap connect is testing the edges before starting. */
        PREPARING,

        /** Service asked to start; the engine has not reported running yet. */
        STARTING,

        /** Tunnel reported up; real traffic is being proven before "connected" is said. */
        VERIFYING,

        /** Proven: a real request went through the tunnel and came back with an exit IP. */
        CONNECTED,

        /** Tunnel up but the proof failed; shown as a problem, never as connected. */
        UNVERIFIED,
    }

    data class UiState(
        val engine: Engine = Engine.STARTING,
        val accounts: List<FirefoxEngineApi.Account> = emptyList(),
        val switchThresholdPercent: Double = 95.0,
        val signIn: FirefoxEngineApi.SignIn? = null,
        val showWebSignIn: Boolean = false,
        val busy: Boolean = false,
        val problem: String = "",
        val message: String = "",
        val live: FirefoxEngineApi.LiveStatus? = null,
        val serviceRunning: Boolean = false,
        val connectPhase: ConnectPhase = ConnectPhase.OFF,
        val verifiedExitIp: String = "",
        val verifiedCountry: String = "",
        val verifiedMs: Long = 0L,
        val todayUsageBytes: Long = 0L,
        val locations: List<FirefoxEngineApi.Location> = emptyList(),
        val pinging: Boolean = false,
        val pingedAtMillis: Long = 0L,
        val net: FirefoxNetSettings.Snapshot? = null,
        val routing: FirefoxEngineApi.RoutingStatus? = null,
        val relayTest: FirefoxEngineApi.RelayTestResult? = null,
        val relayTesting: Boolean = false,
        val doctor: FirefoxEngineApi.DoctorReport? = null,
        val doctorRunning: Boolean = false,
        val autoBest: Boolean = false,
        val countryLock: String = "",
        val favorites: Set<String> = emptySet(),
        val quotaAutopilot: Boolean = true,
        val sessionGuardian: Boolean = true,
        val hybridShield: Boolean = true,
        val events: List<String> = emptyList(),
    ) {
        val activeAccount: FirefoxEngineApi.Account? get() = accounts.firstOrNull { it.active }
        val usableAccounts: List<FirefoxEngineApi.Account>
            get() = accounts.filter { it.enabled && !it.needsSignIn && !it.spent }
    }

    private val mutableState = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = mutableState.asStateFlow()

    private var pollJob: Job? = null
    private var signInJob: Job? = null
    private var verifyJob: Job? = null
    private var connectJob: Job? = null
    private var lastQuotaRefreshAt = 0L
    private var lastVerifyFailedAt = 0L
    private val signInWarned = mutableSetOf<String>()

    init {
        refresh()
    }

    /** Starts the engine if this build has one, applies the rescue defaults, reads the picture. */
    fun refresh() {
        viewModelScope.launch {
            mutableState.update { it.copy(busy = true, problem = "") }
            val app = getApplication<Application>()
            val supported = FirefoxCoreManager.isSupported(app)
            val up = supported && FirefoxEngineApi.ensureEngine(app)
            if (up) {
                runCatching { FirefoxBridge.ensureGroup() }
                    .onFailure { LogUtil.w(TAG, "the Firefox group could not be created", it) }
            }
            mutableState.update {
                it.copy(
                    engine = if (up) Engine.READY else Engine.MISSING,
                    busy = false,
                    problem = if (up) "" else FirefoxCoreManager.lastFailure(app),
                )
            }
            readPreferences()
            if (up) {
                readNetSettings()
                applyRescueDefaultsOnce()
                readAccounts()
                readLocations()
                readRouting()
                tick()
            }
        }
    }

    /** Polls while the screen is visible: quickly while a tunnel is up, slowly when it is not. */
    fun startPolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (isActive) {
                tick()
                val running = mutableState.value.serviceRunning
                delay(if (running) POLL_RUNNING_MS else POLL_IDLE_MS)
            }
        }
    }

    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private suspend fun tick() {
        val app = getApplication<Application>()
        if (mutableState.value.engine != Engine.READY) return
        val live = FirefoxEngineApi.liveStatus(app)
        val running = CoreServiceManager.isServiceRunning() && FirefoxBridge.isSelected()
        mutableState.update { current ->
            val phase = when {
                !running -> ConnectPhase.OFF
                current.connectPhase == ConnectPhase.CONNECTED -> ConnectPhase.CONNECTED
                current.connectPhase == ConnectPhase.UNVERIFIED -> ConnectPhase.UNVERIFIED
                current.connectPhase == ConnectPhase.PREPARING -> ConnectPhase.PREPARING
                live?.phase == PHASE_RUNNING -> ConnectPhase.VERIFYING
                else -> ConnectPhase.STARTING
            }
            current.copy(
                live = live ?: current.live,
                serviceRunning = running,
                connectPhase = phase,
                verifiedExitIp = if (running) current.verifiedExitIp else "",
                verifiedCountry = if (running) current.verifiedCountry else "",
                events = Blackbox.entries().takeLast(EVENT_TAIL),
            )
        }
        if (live != null) accumulateToday(live.upBytes + live.downBytes)
        // The tunnel claims to be up: prove real traffic before the screen says "connected".
        val phaseNow = mutableState.value.connectPhase
        if (running && live?.phase == PHASE_RUNNING && verifyJob?.isActive != true &&
            (phaseNow == ConnectPhase.VERIFYING ||
                (phaseNow == ConnectPhase.UNVERIFIED &&
                    System.currentTimeMillis() - lastVerifyFailedAt > VERIFY_RETRY_MS))
        ) {
            verifyConnection()
        }
        sessionGuardianTick()
    }

    /**
     * Session guardian, screen side: while the section is open, keep the active account's
     * allowance fresh and say once — not every poll — when an account's session has died and
     * needs a sign-in again. Token/pass renewal itself is the engine's job; this is the part
     * that notices and tells the person.
     */
    private suspend fun sessionGuardianTick() {
        val current = mutableState.value
        if (!current.sessionGuardian || current.accounts.isEmpty()) return
        val dead = current.accounts.filter { it.enabled && it.needsSignIn }
        val fresh = dead.filter { signInWarned.add(it.id) }
        if (fresh.isNotEmpty()) {
            mutableState.update {
                it.copy(
                    problem = "نشست حساب ${fresh.first().email} تمام شده؛ " +
                        "در بخش حساب‌ها «ورود دوباره» را بزن تا بدون قطع بقیه برگردد.",
                )
            }
            Blackbox.record("session_dead", "count=${fresh.size}")
        }
        val now = System.currentTimeMillis()
        if (current.serviceRunning && now - lastQuotaRefreshAt > QUOTA_REFRESH_MS) {
            lastQuotaRefreshAt = now
            current.activeAccount?.let { FirefoxEngineApi.refreshQuota(getApplication(), it.id) }
            readAccounts()
        }
    }

    /** Today's usage, kept across engine restarts (the engine's counters are per-process). */
    private fun accumulateToday(total: Long) {
        if (total < 0) return
        val today = todayKey()
        val storedDay = MmkvManager.decodeSettingsString(AppConfig.PREF_FIREFOX_USAGE_DAY).orEmpty()
        var counted = MmkvManager.decodeSettingsString(AppConfig.PREF_FIREFOX_USAGE_BYTES)?.toLongOrNull() ?: 0L
        var last = MmkvManager.decodeSettingsString(AppConfig.PREF_FIREFOX_USAGE_LAST_TOTAL)?.toLongOrNull() ?: 0L
        if (storedDay != today) {
            counted = 0L
            last = total
            MmkvManager.encodeSettings(AppConfig.PREF_FIREFOX_USAGE_DAY, today)
        } else if (total < last) {
            counted += total
            last = total
        } else {
            counted += total - last
            last = total
        }
        MmkvManager.encodeSettings(AppConfig.PREF_FIREFOX_USAGE_BYTES, counted)
        MmkvManager.encodeSettings(AppConfig.PREF_FIREFOX_USAGE_LAST_TOTAL, last)
        mutableState.update { it.copy(todayUsageBytes = counted) }
    }

    private fun todayKey(): String {
        val c = Calendar.getInstance()
        return "${c.get(Calendar.YEAR)}-${c.get(Calendar.MONTH) + 1}-${c.get(Calendar.DAY_OF_MONTH)}"
    }

    // ---- connect ----

    /**
     * One-tap connect: test every edge first, move off a dead chosen country, then hand over to
     * [start] (the Activity's VPN-permission + service start). The proof of real traffic happens
     * in [verifyConnection] once the tunnel reports up; until then nothing says "connected".
     */
    fun oneTapConnect(start: () -> Unit) {
        if (mutableState.value.connectPhase == ConnectPhase.PREPARING) return
        connectJob = viewModelScope.launch {
            val app = getApplication<Application>()
            if (mutableState.value.engine != Engine.READY) {
                mutableState.update { it.copy(problem = "موتور فایرفاکس روی این گوشی بالا نیامده است.") }
                return@launch
            }
            if (mutableState.value.usableAccounts.isEmpty()) {
                mutableState.update {
                    it.copy(problem = "حساب قابل استفاده‌ای نیست؛ اول در بخش حساب‌ها وارد شو.")
                }
                return@launch
            }
            mutableState.update {
                it.copy(connectPhase = ConnectPhase.PREPARING, problem = "", message = "")
            }
            // Edge test: race every location. Best effort — a failed race never blocks connect,
            // the engine's recommended location is the fallback.
            val ping = FirefoxEngineApi.pingLocations(app)
            if (ping != null) {
                val merged = mergeLocations(ping.locations)
                mutableState.update {
                    it.copy(locations = merged, pingedAtMillis = ping.pingedAtMillis)
                }
                val selection = mutableState.value.live?.selection.orEmpty()
                val chosen = merged.firstOrNull { it.code.equals(selection, true) }
                val best = merged.filter { it.ok }.minByOrNull { it.pingMs }
                if (selection.isNotBlank() && selection != "fastest" &&
                    chosen != null && !chosen.ok && best != null
                ) {
                    val problem = FirefoxEngineApi.setLocation(app, best.code)
                    if (problem == null) {
                        mutableState.update {
                            it.copy(message = "کشور انتخابی پاسخ نداد؛ سریع‌ترین لبه (${best.name}) انتخاب شد.")
                        }
                        Blackbox.record("edge_fallback", "to=${best.code}")
                    }
                }
            }
            val guid = prepareConnect()
            if (guid == null) {
                mutableState.update { it.copy(connectPhase = ConnectPhase.OFF) }
                return@launch
            }
            mutableState.update { it.copy(connectPhase = ConnectPhase.STARTING) }
            start()
        }
    }

    /**
     * Selects the Firefox row so the service starts on it, and returns its guid. The Activity
     * then asks Android for the VPN permission and starts the ordinary service.
     */
    fun prepareConnect(): String? {
        val app = getApplication<Application>()
        if (mutableState.value.engine != Engine.READY) {
            mutableState.update { it.copy(problem = "موتور فایرفاکس روی این گوشی بالا نیامده است.") }
            return null
        }
        if (!FirefoxCoreManager.hasAccount(app)) {
            mutableState.update { it.copy(problem = "اول با حساب Firefox خودت وارد شو.") }
            return null
        }
        val guid = runCatching { FirefoxBridge.ensureGroup() }.getOrNull()
        if (guid.isNullOrBlank()) {
            mutableState.update { it.copy(problem = "ردیف فایرفاکس ساخته نشد؛ دوباره تلاش کن.") }
            return null
        }
        MmkvManager.setSelectServer(guid)
        Blackbox.record("connect_requested", "guid=$guid")
        return guid
    }

    fun disconnect() {
        LauncherManager.stopService(getApplication())
        connectJob?.cancel()
        verifyJob?.cancel()
        mutableState.update {
            it.copy(
                connectPhase = ConnectPhase.OFF,
                verifiedExitIp = "",
                verifiedCountry = "",
                message = "",
            )
        }
        Blackbox.record("disconnect_requested")
    }

    /** Proves real traffic through the tunnel; only a passing test may say "connected". */
    fun verifyConnection() {
        if (verifyJob?.isActive == true) return
        verifyJob = viewModelScope.launch {
            mutableState.update { it.copy(connectPhase = ConnectPhase.VERIFYING) }
            val result = FirefoxEngineApi.connectionTest(getApplication())
            when {
                result != null && result.ok -> {
                    mutableState.update {
                        it.copy(
                            connectPhase = ConnectPhase.CONNECTED,
                            verifiedExitIp = result.exitIpv4,
                            verifiedCountry = result.exitCountry,
                            verifiedMs = result.totalMs,
                            problem = "",
                        )
                    }
                    Blackbox.record("traffic_proven", "exit=${result.exitCountry} ms=${result.totalMs}")
                }
                else -> {
                    lastVerifyFailedAt = System.currentTimeMillis()
                    val reason = result?.let {
                        FirefoxLabels.failure(it.error).ifBlank { it.error }
                    } ?: "موتور به تست پاسخ نداد."
                    mutableState.update {
                        it.copy(
                            connectPhase = ConnectPhase.UNVERIFIED,
                            problem = "تونل بالا آمده ولی ترافیک واقعی ثابت نشد: $reason",
                        )
                    }
                    Blackbox.record("traffic_unproven", result?.error.orEmpty())
                }
            }
        }
    }

    /** Restarts the engine's proxy in place, without dropping the phone's tunnel. */
    fun restartProxy() = act("پراکسی از نو راه‌اندازی شد؛ دوباره ثابت می‌کنم.") {
        val problem = FirefoxEngineApi.restartProxy(getApplication())
        if (problem == null && mutableState.value.serviceRunning) {
            mutableState.update { it.copy(connectPhase = ConnectPhase.VERIFYING, verifiedExitIp = "") }
        }
        problem
    }

    // ---- network rescue settings ----

    private suspend fun readNetSettings() {
        val settings = FirefoxEngineApi.settings(getApplication()) ?: return
        mutableState.update { it.copy(net = parseNetSettings(settings)) }
    }

    private fun parseNetSettings(settings: JSONObject): FirefoxNetSettings.Snapshot {
        val network = settings.optJSONObject("network") ?: JSONObject()
        val dns = settings.optJSONObject("dns") ?: JSONObject()
        val routing = settings.optJSONObject("routing") ?: JSONObject()
        val accounts = settings.optJSONObject("accounts") ?: JSONObject()
        val proxy = settings.optJSONObject("proxy") ?: JSONObject()
        val servers = buildList {
            dns.optJSONArray("servers")?.let { array ->
                for (i in 0 until array.length()) array.optString(i).takeIf { it.isNotBlank() }?.let(::add)
            }
        }
        return FirefoxNetSettings.Snapshot(
            relayUrl = network.optString("api_relay"),
            relayEnabled = network.optBoolean("api_relay_enabled", true),
            sharedRelayEnabled = network.optBoolean("shared_relay_enabled", true),
            helloSplit = network.optString("hello_split").ifBlank { FirefoxNetSettings.HELLO_OFF },
            dnsServers = servers,
            fallbackToSystem = dns.optBoolean("fallback_to_system", true),
            routingEnabled = routing.optBoolean("enabled"),
            routingRegion = routing.optString("region"),
            switchThresholdPercent = accounts.optDouble("switch_threshold_percent", 95.0),
            transport = proxy.optString("transport", "h2"),
        )
    }

    /** Merges a settings patch into the engine's live config and writes it back. */
    private suspend fun applyPatch(patch: Map<String, Map<String, Any>>): String? {
        if (patch.isEmpty()) return null
        val app = getApplication<Application>()
        val settings = FirefoxEngineApi.settings(app) ?: return "تنظیمات موتور خوانده نشد."
        for ((section, fields) in patch) {
            val target = settings.optJSONObject(section) ?: JSONObject()
            for ((key, value) in fields) {
                if (value is List<*>) {
                    target.put(key, JSONArray().apply { value.forEach { put(it) } })
                } else {
                    target.put(key, value)
                }
            }
            settings.put(section, target)
        }
        val problem = FirefoxEngineApi.updateSettings(app, settings)
        if (problem == null) readNetSettings()
        return problem
    }

    /**
     * The one-time rescue: the engine ships with the ClientHello split and the Iran bypass off,
     * which is why sign-in hung on an ordinary connection. Applied once, only over shipped
     * defaults, and remembered so a person who turns something off later is not fought.
     */
    private suspend fun applyRescueDefaultsOnce() {
        if (MmkvManager.decodeSettingsBool(PREF_RESCUE_APPLIED, false)) return
        val snapshot = mutableState.value.net ?: return
        val patch = FirefoxNetSettings.rescuePatch(snapshot)
        val problem = applyPatch(patch)
        if (problem == null) {
            MmkvManager.encodeSettings(PREF_RESCUE_APPLIED, true)
            if (patch.isNotEmpty()) {
                Blackbox.record("rescue_defaults", patch.keys.joinToString(","))
                mutableState.update {
                    it.copy(
                        message = "مسیر نجات شبکه فعال شد: DNS رمزنگاری‌شده، تکه‌تکه‌کردن TLS، " +
                            "رلهٔ پشتیبان و عبور مستقیم سایت‌های .ir و شبکهٔ محلی.",
                    )
                }
            }
            ensureRoutingLists()
        }
    }

    /** The bypass is only real once its geo lists are on the phone; fetch them if missing. */
    private fun ensureRoutingLists() {
        viewModelScope.launch {
            val status = FirefoxEngineApi.routingStatus(getApplication()) ?: return@launch
            mutableState.update { it.copy(routing = status) }
            if (status.enabled && !status.active && !status.updating) {
                val updated = FirefoxEngineApi.updateRoutingLists(getApplication())
                if (updated != null) mutableState.update { it.copy(routing = updated) }
            }
        }
    }

    private suspend fun readRouting() {
        val status = FirefoxEngineApi.routingStatus(getApplication()) ?: return
        mutableState.update { it.copy(routing = status) }
    }

    fun setHelloSplit(enabled: Boolean) {
        viewModelScope.launch {
            val mode = if (enabled) FirefoxNetSettings.HELLO_SNI else FirefoxNetSettings.HELLO_OFF
            val problem = applyPatch(FirefoxNetSettings.helloSplitPatch(mode))
            mutableState.update {
                it.copy(
                    problem = problem.orEmpty(),
                    message = if (problem == null) {
                        if (enabled) "تکه‌تکه‌کردن TLS روشن شد." else "تکه‌تکه‌کردن TLS خاموش شد."
                    } else "",
                )
            }
        }
    }

    fun setSharedRelay(enabled: Boolean) {
        viewModelScope.launch {
            val problem = applyPatch(
                FirefoxNetSettings.togglePatch("network", "shared_relay_enabled", enabled),
            )
            mutableState.update { it.copy(problem = problem.orEmpty()) }
        }
    }

    fun setRoutingBypass(enabled: Boolean) {
        viewModelScope.launch {
            val region = mutableState.value.net?.routingRegion.orEmpty()
            val problem = applyPatch(FirefoxNetSettings.routingPatch(enabled, region))
            mutableState.update {
                it.copy(
                    problem = problem.orEmpty(),
                    message = when {
                        problem != null -> ""
                        enabled -> "عبور مستقیم .ir و شبکهٔ محلی روشن شد؛ فهرست‌ها بررسی می‌شوند."
                        else -> "عبور مستقیم خاموش شد؛ همه‌چیز از تونل می‌رود."
                    },
                )
            }
            if (problem == null) {
                readRouting()
                if (enabled) ensureRoutingLists()
            }
        }
    }

    /** Saves the personal relay (Cloudflare Worker / PHP) and optionally tests it right away. */
    fun saveRelay(rawUrl: String, enabled: Boolean, testAfter: Boolean) {
        val url = FirefoxNetSettings.normalizeRelayUrl(rawUrl)
        if (url == null) {
            mutableState.update {
                it.copy(problem = "آدرس رله باید یک نشانی https کامل باشد، مثل https://relay.example.workers.dev")
            }
            return
        }
        viewModelScope.launch {
            val problem = applyPatch(FirefoxNetSettings.relayPatch(url, enabled))
            mutableState.update {
                it.copy(
                    problem = problem.orEmpty(),
                    message = when {
                        problem != null -> ""
                        url.isEmpty() -> "رلهٔ شخصی پاک شد."
                        enabled -> "رلهٔ شخصی ذخیره و فعال شد؛ ورود و مجوز از رله می‌روند، ترافیک از تونل."
                        else -> "رلهٔ شخصی ذخیره شد ولی خاموش است."
                    },
                )
            }
            if (problem == null && testAfter && url.isNotEmpty()) testRelay(url)
        }
    }

    fun testRelay(url: String) {
        val normalized = FirefoxNetSettings.normalizeRelayUrl(url)
        if (normalized.isNullOrEmpty()) {
            mutableState.update { it.copy(problem = "اول آدرس https رله را وارد کن.") }
            return
        }
        viewModelScope.launch {
            mutableState.update { it.copy(relayTesting = true, problem = "") }
            val result = FirefoxEngineApi.testRelay(getApplication(), normalized)
            mutableState.update {
                it.copy(
                    relayTesting = false,
                    relayTest = result ?: it.relayTest,
                    problem = if (result == null) "موتور به تست رله پاسخ نداد." else "",
                    message = if (result?.ok == true) {
                        "رله سالم است (${result.host}، ${result.totalMs} میلی‌ثانیه)."
                    } else "",
                )
            }
            result?.let { Blackbox.record("relay_test", "ok=${it.ok} host=${it.host}") }
        }
    }

    fun runDoctor(live: Boolean) {
        viewModelScope.launch {
            mutableState.update { it.copy(doctorRunning = true, problem = "") }
            val app = getApplication<Application>()
            val report = FirefoxEngineApi.doctor(app, live)
            report?.let { Blackbox.record("doctor", "ok=${it.ok} rec=${it.recommendation}") }
            mutableState.update {
                it.copy(
                    doctorRunning = false,
                    doctor = report ?: it.doctor,
                    problem = if (report == null) "بررسی اتصال پاسخ نداد؛ موتور را بررسی کن." else "",
                )
            }
            readRouting()
        }
    }

    // ---- locations ----

    private suspend fun readLocations() {
        val locations = FirefoxEngineApi.locations(getApplication()) ?: return
        mutableState.update { it.copy(locations = locations) }
    }

    fun pingAll() {
        viewModelScope.launch {
            mutableState.update { it.copy(pinging = true, problem = "") }
            val result = FirefoxEngineApi.pingLocations(getApplication())
            mutableState.update {
                it.copy(
                    pinging = false,
                    locations = mergeLocations(result?.locations.orEmpty()),
                    pingedAtMillis = result?.pingedAtMillis ?: it.pingedAtMillis,
                    problem = if (result == null) "سنجش تأخیر پاسخ نداد." else "",
                )
            }
        }
    }

    private fun mergeLocations(measured: List<FirefoxEngineApi.Location>): List<FirefoxEngineApi.Location> {
        if (measured.isEmpty()) return mutableState.value.locations
        val byCode = measured.associateBy { it.code.uppercase() }
        val existing = mutableState.value.locations
        if (existing.isEmpty()) return measured
        return existing.map { byCode[it.code.uppercase()] ?: it } +
            measured.filter { m -> existing.none { it.code.equals(m.code, true) } }
    }

    fun selectLocation(code: String) = act("کشور خروجی تغییر کرد.") {
        FirefoxEngineApi.setLocation(getApplication(), code)
    }

    fun toggleFavorite(code: String) {
        FirefoxAutoPilot.toggleFavorite(code)
        readPreferences()
    }

    fun setCountryLock(code: String) {
        FirefoxAutoPilot.setCountryLock(code)
        readPreferences()
    }

    fun setAutoBest(value: Boolean) {
        FirefoxAutoPilot.setAutoBestEnabled(value)
        readPreferences()
    }

    // ---- accounts ----

    private suspend fun readAccounts() {
        val pool = FirefoxEngineApi.accounts(getApplication()) ?: return
        mutableState.update {
            it.copy(accounts = pool.accounts, switchThresholdPercent = pool.switchThresholdPercent)
        }
    }

    fun signIn(email: String, password: String) {
        val address = email.trim()
        if (address.isBlank() || password.isBlank()) return
        viewModelScope.launch {
            mutableState.update { it.copy(busy = true, problem = "", message = "") }
            val started = FirefoxEngineApi.startSignIn(getApplication(), address, password)
            beginFollowing(started)
        }
    }

    /** Rebuilds a dead session with the stored password; at most a code is asked. */
    fun reSignIn(account: FirefoxEngineApi.Account) {
        if (!account.hasPassword) {
            mutableState.update {
                it.copy(
                    problem = "رمز این حساب ذخیره نشده؛ یک‌بار با ایمیل و رمز یا از صفحهٔ موزیلا وارد شو.",
                )
            }
            return
        }
        signInWarned.remove(account.id)
        viewModelScope.launch {
            mutableState.update { it.copy(busy = true, problem = "", message = "") }
            val started = FirefoxEngineApi.startReSignIn(getApplication(), account.id)
            beginFollowing(started)
        }
    }

    fun openWebSignIn() = mutableState.update { it.copy(showWebSignIn = true, problem = "") }

    fun closeWebSignIn() = mutableState.update { it.copy(showWebSignIn = false) }

    /** The Mozilla page handed over a session; the engine finishes the sign-in from here. */
    fun onWebSignInCaptured(email: String, sessionToken: String) {
        mutableState.update { it.copy(showWebSignIn = false, busy = true, problem = "") }
        viewModelScope.launch {
            val started = FirefoxEngineApi.startBrowserSignIn(getApplication(), email, sessionToken)
            beginFollowing(started)
        }
    }

    private fun beginFollowing(started: FirefoxEngineApi.SignIn?) {
        if (started == null || started.id.isBlank()) {
            mutableState.update {
                it.copy(
                    busy = false,
                    problem = started?.let { s ->
                        FirefoxLabels.signInFailure(s.errorCode, s.error)
                    }?.ifBlank { "موتور حساب پاسخ نداد." } ?: "موتور حساب پاسخ نداد.",
                )
            }
            return
        }
        mutableState.update { it.copy(busy = false, signIn = started) }
        follow(started.id)
    }

    fun answer(value: String) {
        val id = mutableState.value.signIn?.id ?: return
        if (value.isBlank()) return
        viewModelScope.launch {
            mutableState.update { it.copy(busy = true, problem = "") }
            val next = FirefoxEngineApi.answer(getApplication(), id, value.trim())
            if (next == null) {
                mutableState.update { it.copy(busy = false, problem = "موتور حساب پاسخ نداد.") }
                return@launch
            }
            mutableState.update { it.copy(busy = false, signIn = next) }
            if (!next.finished && !next.failed) follow(id) else finishSignIn(next)
        }
    }

    fun cancelSignIn() {
        val id = mutableState.value.signIn?.id ?: return
        signInJob?.cancel()
        viewModelScope.launch {
            FirefoxEngineApi.cancel(getApplication(), id)
            mutableState.update { it.copy(signIn = null, problem = "", busy = false) }
        }
    }

    private fun follow(id: String) {
        signInJob?.cancel()
        signInJob = viewModelScope.launch {
            val deadline = System.currentTimeMillis() + SIGN_IN_BUDGET_MS
            var last: FirefoxEngineApi.SignIn? = null
            while (System.currentTimeMillis() < deadline) {
                delay(SIGN_IN_POLL_MS)
                val next = FirefoxEngineApi.signIn(getApplication(), id) ?: continue
                last = next
                mutableState.update { it.copy(signIn = next) }
                if (next.finished || next.failed || next.needsAnswer) break
            }
            last?.let { finishSignIn(it) }
        }
    }

    private fun finishSignIn(session: FirefoxEngineApi.SignIn) {
        viewModelScope.launch {
            when {
                session.finished -> {
                    readAccounts()
                    Blackbox.record("account_signed_in")
                    mutableState.update {
                        it.copy(signIn = null, problem = "", message = "حساب اضافه شد و آمادهٔ اتصال است.")
                    }
                }
                session.failed -> {
                    // A network/filter failure escalates the ClientHello split one rung, so the
                    // retry goes out differently instead of hitting the same wall.
                    if (FirefoxNetSettings.isNetworkFailure(session.errorCode)) {
                        val current = mutableState.value.net?.helloSplit.orEmpty()
                        val nextMode = FirefoxNetSettings.escalateHelloSplit(current)
                        if (nextMode != null) {
                            if (applyPatch(FirefoxNetSettings.helloSplitPatch(nextMode)) == null) {
                                Blackbox.record("hello_split_escalated", nextMode)
                            }
                        }
                    }
                    mutableState.update {
                        it.copy(
                            signIn = null,
                            problem = FirefoxLabels.signInFailure(session.errorCode, session.error)
                                .ifBlank { "ورود انجام نشد." },
                        )
                    }
                }
                session.needsAnswer && session.error.isNotBlank() -> {
                    mutableState.update {
                        it.copy(
                            problem = FirefoxLabels.signInFailure(session.errorCode, session.error),
                        )
                    }
                }
            }
        }
    }

    fun activate(id: String) = accountAct { FirefoxEngineApi.activate(getApplication(), id) }
    fun refreshQuota(id: String) = accountAct { FirefoxEngineApi.refreshQuota(getApplication(), id) }
    fun remove(id: String) = accountAct { FirefoxEngineApi.remove(getApplication(), id) }
    fun setAccountEnabled(id: String, enabled: Boolean) = accountAct {
        FirefoxEngineApi.setAccountEnabled(getApplication(), id, enabled)
    }

    /** Moves an account one place in the rotation priority. */
    fun moveAccount(id: String, delta: Int) {
        val ids = mutableState.value.accounts.map { it.id }.toMutableList()
        val from = ids.indexOf(id)
        val to = from + delta
        if (from < 0 || to !in ids.indices) return
        ids.removeAt(from)
        ids.add(to, id)
        accountAct { FirefoxEngineApi.setAccountOrder(getApplication(), ids) }
    }

    /** At what share of its allowance an account hands over to the next one. */
    fun setSwitchThreshold(percent: Double) {
        viewModelScope.launch {
            val problem = applyPatch(FirefoxNetSettings.switchThresholdPatch(percent))
            mutableState.update {
                it.copy(
                    problem = problem.orEmpty(),
                    switchThresholdPercent = if (problem == null) {
                        percent.coerceIn(50.0, 99.0)
                    } else {
                        it.switchThresholdPercent
                    },
                    message = if (problem == null) {
                        "چرخش خودکار روی ${percent.toInt()}٪ سهمیه تنظیم شد."
                    } else "",
                )
            }
        }
    }

    private fun accountAct(call: suspend () -> String?) {
        viewModelScope.launch {
            mutableState.update { it.copy(busy = true, problem = "") }
            val problem = call()
            readAccounts()
            mutableState.update { it.copy(busy = false, problem = problem.orEmpty()) }
        }
    }

    // ---- backup ----

    /** The backup zip for the file picker; null when the engine could not make one. */
    suspend fun exportBackupBytes(): ByteArray? {
        val bytes = FirefoxEngineApi.exportBackup(getApplication())
        if (bytes == null) {
            mutableState.update { it.copy(problem = "بکاپ ساخته نشد؛ موتور را بررسی کن.") }
        } else {
            Blackbox.record("backup_exported", "bytes=${bytes.size}")
        }
        return bytes
    }

    /** Imports a backup file's accounts after telling the person what was inside. */
    fun importBackup(bytes: ByteArray) {
        if (bytes.size > MAX_BACKUP_BYTES) {
            mutableState.update { it.copy(problem = "فایل بکاپ بیش از حد بزرگ است.") }
            return
        }
        viewModelScope.launch {
            mutableState.update { it.copy(busy = true, problem = "", message = "") }
            val app = getApplication<Application>()
            val contents = FirefoxEngineApi.inspectBackup(app, bytes)
            if (contents == null || contents.emails.isEmpty()) {
                mutableState.update {
                    it.copy(busy = false, problem = "این فایل بکاپ حساب فایرفاکس نیست یا حسابی ندارد.")
                }
                return@launch
            }
            val result = FirefoxEngineApi.importBackup(app, bytes)
            readAccounts()
            mutableState.update {
                it.copy(
                    busy = false,
                    problem = if (result == null) "واردکردن بکاپ انجام نشد." else "",
                    message = if (result != null) {
                        "بکاپ وارد شد: ${result.first} حساب جدید، ${result.second} حساب به‌روز " +
                            "(${contents.emails.joinToString("، ")})."
                    } else "",
                )
            }
            if (result != null) Blackbox.record("backup_imported", "added=${result.first}")
        }
    }

    // ---- guards ----

    fun setQuotaAutopilot(value: Boolean) {
        FirefoxQuotaGuard.setEnabled(value)
        readPreferences()
    }

    fun setSessionGuardian(value: Boolean) {
        FirefoxAutoPilot.setSessionGuardianEnabled(value)
        readPreferences()
    }

    fun setHybridShield(value: Boolean) {
        HybridShield.setEnabled(value)
        readPreferences()
    }

    fun clearEvents() {
        Blackbox.clear()
        mutableState.update { it.copy(events = emptyList(), message = "ثبت رویدادها پاک شد.") }
    }

    /** The recorder's text, for sharing when something went wrong. */
    fun exportEvents(): String = Blackbox.export()

    fun clearMessage() = mutableState.update { it.copy(message = "", problem = "") }

    private fun readPreferences() {
        mutableState.update {
            it.copy(
                autoBest = FirefoxAutoPilot.autoBestEnabled(),
                countryLock = FirefoxAutoPilot.countryLock(),
                favorites = FirefoxAutoPilot.favorites(),
                quotaAutopilot = FirefoxQuotaGuard.enabled(),
                sessionGuardian = FirefoxAutoPilot.sessionGuardianEnabled(),
                hybridShield = HybridShield.enabled(),
                todayUsageBytes = MmkvManager.decodeSettingsString(AppConfig.PREF_FIREFOX_USAGE_BYTES)
                    ?.toLongOrNull() ?: it.todayUsageBytes,
                events = Blackbox.entries().takeLast(EVENT_TAIL),
            )
        }
    }

    private fun act(success: String, call: suspend () -> String?) {
        viewModelScope.launch {
            mutableState.update { it.copy(busy = true, problem = "", message = "") }
            val problem = call()
            mutableState.update {
                it.copy(busy = false, problem = problem.orEmpty(), message = if (problem == null) success else "")
            }
            tick()
        }
    }

    override fun onCleared() {
        pollJob?.cancel()
        signInJob?.cancel()
        verifyJob?.cancel()
        super.onCleared()
    }

    companion object {
        private const val TAG = "FirefoxHub"
        private const val PHASE_RUNNING = "running"
        private const val POLL_RUNNING_MS = 2_000L
        private const val POLL_IDLE_MS = 5_000L
        private const val SIGN_IN_POLL_MS = 1_500L
        private const val SIGN_IN_BUDGET_MS = 6 * 60 * 1_000L
        private const val VERIFY_RETRY_MS = 30_000L
        private const val QUOTA_REFRESH_MS = 5 * 60 * 1_000L
        private const val EVENT_TAIL = 8

        /** One-time rescue-defaults marker; local to this section, not an app-wide setting. */
        private const val PREF_RESCUE_APPLIED = "pref_firefox_rescue_v2"
        private const val MAX_BACKUP_BYTES = 16 * 1024 * 1024
    }
}
