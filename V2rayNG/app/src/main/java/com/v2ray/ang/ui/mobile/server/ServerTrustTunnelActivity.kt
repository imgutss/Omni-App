package com.v2ray.ang.ui.mobile.server

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.ui.mobile.compose.FormTextField
import com.v2ray.ang.ui.mobile.compose.SettingsSwitchItem

class ServerTrustTunnelActivity : BaseServerActivity() {

    override val serverConfigType: EConfigType = EConfigType.TRUSTTUNNEL

    @Composable
    override fun EditorContent() {
        val uiState = rememberSaveable(saver = ServerUiState.Saver) {
            ServerUiState.from(initialConfig = initialConfig)
        }.apply { configType = EConfigType.TRUSTTUNNEL }

        ServerEditorScaffold(title = "TrustTunnel", onSaveClick = { saveServer(uiState) }) {
            CommonBasicFields(uiState)
            FormTextField(stringResource(R.string.server_lab_username), uiState.username, { uiState.username = it })
            FormTextField(stringResource(R.string.server_lab_id3), uiState.password, { uiState.password = it })
            FormTextField(stringResource(R.string.server_lab_sni), uiState.sni, { uiState.sni = it })
            FormTextField(stringResource(R.string.server_lab_alpn), uiState.alpn, { uiState.alpn = it })
            SettingsSwitchItem(
                title = stringResource(R.string.server_lab_allow_insecure),
                checked = uiState.allowInsecure,
                onCheckedChange = { uiState.allowInsecure = it }
            )
            FormTextField(
                stringResource(R.string.server_lab_trusttunnel_parameters),
                uiState.trusttunnelParameters,
                { uiState.trusttunnelParameters = it },
                placeholder = "{\"quic\":true,\"quic_congestion_control\":\"bbr\"}"
            )
            CommonTargetStrategyField(uiState)
        }
    }

    override fun validateProtocolConfig(config: ProfileItem): Boolean {
        if (config.username.isNullOrBlank() || config.password.isNullOrBlank()) return false
        config.security = AppConfig.TLS
        return true
    }
}
