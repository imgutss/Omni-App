package com.v2ray.ang.vm

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import android.net.VpnService
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.omni.engines.EngineProfiles
import com.v2ray.ang.omni.panel.PanelConnect
import com.v2ray.ang.omni.panel.PanelLogic
import com.v2ray.ang.omni.panel.PanelOmniLink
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
        "masterdns", "stormdns", "cottendns", "soar", "slipnet", "dnstt", "omni", "guts",
        "shadowquic", "naive+https", "naive",
    )

    // These carry an opaque Base64 payload whose '+' and '/' a URL decoder would change.
    private val opaqueProfileSchemes = setOf("masterdns", "stormdns", "cottendns", "soar", "slipnet", "guts")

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

            // «اتصال داخل Omni» from the panel in an external browser.
            // A sub link (omni://connect?sub=…) only imports the
            // subscription: no select, no connect, no VpnService.
            // An old config link (omni://connect?config=…) becomes a
            // profile and connects through the normal service. No
            // «connected» claim is made here; the in-app panel path
            // proves traffic before saying so.
            val omniLink = if (source.action == Intent.ACTION_VIEW && scheme == "omni") {
                PanelLogic.parseOmniLink(uri.toString())
            } else {
                null
            }
            if (omniLink is PanelOmniLink.Subscription) {
                val imported = withContext(Dispatchers.IO) {
                    runCatching {
                        AngConfigManager.importSubscriptionUrl(
                            omniLink.link.url, omniLink.link.label,
                        ).success
                    }.getOrElse {
                        LogUtil.e(AppConfig.TAG, "Subscription import failed", it)
                        false
                    }
                }
                SettingsChangeManager.makeSetupGroupTab()
                MessageHelper.sendMsg2UI(getApplication(), AppConfig.MSG_SERVERS_CHANGED, "")
                toast(
                    if (imported) R.string.import_subscription_success
                    else R.string.import_subscription_failure
                )
                _viewModelEvent.send(UrlSchemeViewModelEvent.ImportFinished(imported))
                return@launch
            }
            if (omniLink is PanelOmniLink.Config) {
                val connected = withContext(Dispatchers.IO) {
                    runCatching {
                        val guid = PanelConnect.saveLink(omniLink.link)
                        EngineProfiles.select(guid)
                        if (VpnService.prepare(getApplication()) == null) {
                            LauncherManager.restartServiceOrStart(getApplication()) {
                                LauncherManager.startService(getApplication())
                            }
                        }
                        true
                    }.getOrDefault(false)
                }
                toast(
                    if (connected) R.string.import_subscription_success
                    else R.string.import_subscription_failure
                )
                _viewModelEvent.send(UrlSchemeViewModelEvent.ImportFinished(connected))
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
