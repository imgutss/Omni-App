package com.v2ray.ang.firefox.hub

/**
 * The Firefox Hub's words, in Persian. The engine reports stable ids and codes (a doctor step id, a
 * failure code, an account status); this object turns each into the sentence the person reads. Keeping
 * the mapping in one place means the UI never shows a raw English stack trace or an unknown code.
 */
object FirefoxLabels {

    // ---- Connection Doctor steps ----

    fun doctorStepTitle(id: String): String = when (id) {
        "engine" -> "موتور فایرفاکس"
        "account" -> "ورود به حساب"
        "entitlement" -> "فعال‌سازی Guardian"
        "quota" -> "سهمیهٔ ماهانه"
        "pass" -> "گذر اتصال (ProxyPass)"
        "serverlist" -> "فهرست کشورها"
        "dns" -> "DNS و نشت آن"
        "tunnel" -> "تونل H2 CONNECT"
        "exit" -> "IP خروجی"
        "country" -> "کشور خروجی"
        "transport" -> "ترنسپورت"
        else -> id
    }

    fun doctorStatusWord(status: String): String = when (status) {
        "ok" -> "سالم"
        "fail" -> "ناموفق"
        "warn" -> "هشدار"
        "pending" -> "در انتظار"
        "skip" -> "رد شد"
        else -> status
    }

    fun doctorRecommendation(code: String): String = when (code) {
        "connect_network" -> "اینترنت گوشی وصل نیست؛ اول شبکه را وصل کن."
        "turn_on" -> "اتصال خاموش است؛ دکمهٔ اتصال را بزن."
        "sign_in" -> "با حساب Firefox خودت وارد شو."
        "account_unusable" -> "حسابی که الان قابل استفاده باشد نیست؛ سهمیه یا ورود را بررسی کن."
        "restart_engine" -> "موتور بالا نیامده؛ یک‌بار تلاش دوباره را بزن."
        "quota_exhausted" -> "سهمیهٔ این حساب تمام شده؛ حساب دیگری را فعال کن یا تا ریست صبر کن."
        "diagnose_network" -> "تونل ترافیک را عبور نداد؛ پزشک اتصال را با تست زنده اجرا کن."
        "dns_filtered" -> "شبکه DNS را دستکاری می‌کند؛ مسیر رمزنگاری‌شده و DNS اپراتور استفاده می‌شود."
        "exit_mismatch" -> "کشور خروجی با انتخابت فرق دارد؛ کشور دیگری را انتخاب کن."
        else -> ""
    }

    // ---- Account health ----

    enum class HealthTone { OK, WARN, ERROR }

    data class AccountHealth(val label: String, val tone: HealthTone)

    fun accountHealth(
        status: String,
        reasonCode: String,
        active: Boolean,
        unlimited: Boolean,
        limitBytes: Long,
        remainingBytes: Long,
    ): AccountHealth {
        // A spent or nearly-spent allowance is the first thing to say.
        if (!unlimited && limitBytes > 0 && remainingBytes in 0..0) {
            return AccountHealth("سهمیه تمام شده", HealthTone.ERROR)
        }
        return when {
            reasonCode == "quota_exhausted" -> AccountHealth("سهمیه تمام شده", HealthTone.ERROR)
            reasonCode == "quota_threshold" -> AccountHealth("نزدیک پایان سهمیه", HealthTone.WARN)
            status == "reauth_required" || reasonCode == "signin_required" ->
                AccountHealth("نیاز به ورود دوباره", HealthTone.ERROR)
            status == "unavailable" -> AccountHealth("موقتاً در دسترس نیست", HealthTone.WARN)
            status == "reserved" -> AccountHealth("رزرو برای بعد از ریست", HealthTone.WARN)
            active && status == "ready" -> AccountHealth("وارد شده و فعال", HealthTone.OK)
            status == "ready" -> AccountHealth("وارد شده، آماده", HealthTone.OK)
            else -> AccountHealth("نامشخص", HealthTone.WARN)
        }
    }

    // ---- Failure codes (proxy.Failure) ----

    fun failure(code: String): String = when (code) {
        "no_network" -> "اینترنت گوشی وصل نیست."
        "unreachable" -> "سرورهای موزیلا از این شبکه در دسترس نیستند."
        "inside_vpn" -> "ترافیک موتور دوباره به خود تونل برگشت؛ محافظت سوکت را بررسی کن."
        "upstream_proxy" -> "پراکسی بالادستی پاسخ نداد."
        "refused" -> "سرور اتصال را رد کرد."
        "location_refused" -> "این کشور برای این حساب رد شد؛ کشور دیگری را انتخاب کن."
        "sign_in" -> "ورود لازم است؛ دوباره با حساب Firefox وارد شو."
        "quota" -> "سهمیهٔ ماهانه تمام شده."
        "not_entitled" -> "این حساب سرویس VPN را فعال ندارد."
        "region" -> "موزیلا این منطقه را رد کرد؛ مسیر رله استفاده می‌شود."
        "server" -> "خطای سرور موزیلا."
        "no_account", "no_accounts" -> "حسابی وارد نشده است."
        "test_site" -> "سایت آزمایشی پاسخ نداد."
        "" -> ""
        else -> "خطای ناشناخته ($code)."
    }

    // ---- Network DNA ----

    fun networkDna(code: String): String = when (code) {
        "healthy" -> "شبکه سالم است؛ نام‌های موزیلا درست resolve می‌شوند."
        "dns_filtered" -> "این شبکه DNS را دستکاری می‌کند؛ مسیر رمزنگاری‌شده و DNS خود اپراتور جایگزین شده‌اند."
        "encrypted_dns_blocked_use_carrier" -> "DNS رمزنگاری‌شده روی این شبکه بسته است؛ از DNS خود اپراتور استفاده می‌شود."
        "bootstrap_blocked_use_relay" -> "هیچ مسیر DNS نام‌های موزیلا را resolve نکرد؛ رلهٔ پشتیبان وارد مدار می‌شود."
        else -> ""
    }

    // ---- Sign-in steps and failures ----

    /** What Mozilla is asking for right now, in words. */
    fun signInStep(step: String): String = when (step) {
        "working" -> "در حال ورود…"
        "need_email_code" -> "کد تأییدی که موزیلا به ایمیلت فرستاد را وارد کن."
        "need_totp" -> "کد برنامهٔ احراز هویت (2FA) را وارد کن."
        "need_unblock_code" -> "کد رفع مسدودی که به ایمیلت آمده را وارد کن."
        "need_captcha" -> "حروف تصویر را وارد کن."
        "need_email_link" -> "لینک تأییدی که موزیلا به ایمیلت فرستاد را باز کن، بعد «باز کردم» را بزن."
        "done" -> "حساب اضافه شد."
        "cancelled" -> "ورود لغو شد."
        else -> "در حال ورود…"
    }

    /** Why a sign-in failed, from the engine's stable code; falls back to its own message. */
    fun signInFailure(errorCode: String, fallback: String): String = when (errorCode) {
        "no_account" -> "حساب Firefox با این ایمیل وجود ندارد."
        "wrong_password" -> "رمز اشتباه است."
        "no_password" ->
            "این حساب رمز ندارد (با گوگل یا اپل ساخته شده)؛ از «ورود از صفحهٔ موزیلا» استفاده کن."
        "too_many_attempts" -> "تلاش‌ها زیاد شده؛ موزیلا موقتاً نگه داشته. چند دقیقه صبر کن."
        "unblock_code_rejected" -> "کد رفع مسدودی قبول نشد؛ دوباره تلاش کن."
        "wrong_code" -> "کد ایمیل اشتباه است."
        "wrong_totp" -> "کد احراز هویت اشتباه است."
        "too_many_codes" -> "کدهای اشتباه زیاد شد؛ ورود را از اول شروع کن."
        "timed_out" -> "ورود طول کشید و تمام شد؛ دوباره تلاش کن."
        "network" ->
            "موزیلا از این شبکه در دسترس نیست. مسیر نجات (DNS رمزنگاری‌شده و تکه‌تکه‌کردن) " +
                "قوی‌تر شد؛ دوباره تلاش کن. اگر باز نشد، رلهٔ شخصی را تنظیم کن."
        "blocked", "token_blocked" ->
            "موزیلا این ورود را رد کرد (محدودیت منطقه/بات). رلهٔ شخصی این مسیر را باز می‌کند؛ " +
                "در بخش اتصال تنظیمش کن یا دوباره تلاش کن."
        else -> fallback
    }

    // ---- Auto Best / misc ----

    fun selectionName(selection: String, name: String): String = when (selection) {
        "" -> "پیشنهادی (نزدیک‌ترین)"
        "fastest" -> "سریع‌ترین (انتخاب خودکار)"
        else -> name.ifBlank { selection.uppercase() }
    }
}
