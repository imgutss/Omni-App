package com.v2ray.ang.vm

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLDecoder

class UrlSchemeViewModel(application: Application) : BaseViewModel(application) {

    sealed interface UrlSchemeViewModelEvent : ViewModelEvent {
        data class ImportFinished(val imported: Boolean) : UrlSchemeViewModelEvent
    }

    // Profile links an app or a browser opens directly; they go through the same batch importer as QR and clipboard.
    private val profileSchemes = setOf(
        "vless", "vmess", "trojan", "ss", "hysteria2", "hy2", "tuic", "wireguard", "aether",
        "masterdns", "cottendns", "soar", "omni", "guts", "shadowquic", "naive+https", "naive",
    )

    // These carry an opaque Base64 payload whose '+' and '/' a URL decoder would change.
    private val opaqueProfileSchemes = setOf("masterdns", "cottendns", "soar", "guts")

    fun importFromIntent(source: Intent) {
        viewModelScope.launch {
            val uri = source.data
            val scheme = uri?.scheme?.lowercase()
            val profileLink = source.action == Intent.ACTION_VIEW && scheme in profileSchemes
            val text = when (source.action) {
                Intent.ACTION_SEND -> source.getStringExtra(Intent.EXTRA_TEXT).takeIf { source.type == "text/plain" }
                Intent.ACTION_VIEW -> when {
                    // The link is the profile itself, so every character of it is kept as it arrived.
                    profileLink -> uri.toString()
                    uri?.host == "install-config" || uri?.host == "install-sub" -> uri.getQueryParameter("url")
                    else -> {
                        toastError(R.string.toast_failure)
                        _viewModelEvent.send(UrlSchemeViewModelEvent.ImportFinished(false))
                        return@launch
                    }
                }

                else -> null
            }
            if (text.isNullOrEmpty()) {
                _viewModelEvent.send(UrlSchemeViewModelEvent.ImportFinished(false))
                return@launch
            }

            val imported = withContext(Dispatchers.IO) {
                val inputScheme = Uri.parse(text).scheme?.lowercase()
                // A form URL decoder turns '+' in a standard Base64 profile into a space.
                val decoded = if (profileLink || inputScheme in opaqueProfileSchemes || inputScheme in profileSchemes) {
                    text
                } else {
                    try {
                        URLDecoder.decode(text, "UTF-8")
                    } catch (e: IllegalArgumentException) {
                        LogUtil.e(AppConfig.TAG, "Malformed encoding in external import", e)
                        return@withContext false
                    }
                }
                val config = if (source.action == Intent.ACTION_VIEW && Uri.parse(decoded).fragment.isNullOrEmpty() && !uri?.fragment.isNullOrEmpty()) {
                    "$decoded#${uri.fragment}"
                } else {
                    decoded
                }
                // Profile links can contain server keys; the payload never reaches the log.
                LogUtil.i(AppConfig.TAG, "Importing ${inputScheme ?: "shared"} configuration")
                val (profiles, subscriptions) = runCatching { AngConfigManager.importBatchConfig(config, "", false) }
                    .getOrElse {
                        LogUtil.e(AppConfig.TAG, "Configuration import failed", it)
                        0 to 0
                    }
                profiles > 0 || subscriptions > 0
            }
            toast(if (imported) R.string.import_subscription_success else R.string.import_subscription_failure)
            _viewModelEvent.send(UrlSchemeViewModelEvent.ImportFinished(imported))
        }
    }
}
