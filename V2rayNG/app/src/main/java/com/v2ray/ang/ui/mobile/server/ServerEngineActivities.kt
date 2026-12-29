package com.v2ray.ang.ui.mobile.server

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.R
import com.v2ray.ang.core.QuicCore
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.omni.engines.FreeEngineProfiles
import com.v2ray.ang.ui.mobile.compose.FormDropdownField
import com.v2ray.ang.ui.mobile.compose.FormTextField

/**
 * Editors for the sidecar-engine profiles. Human fields first — exit
 * country, account, desync method — and the raw JSON/arguments only under
 * an Advanced section, so nobody has to write `{"exit":"auto"}` by hand.
 * The stored profile is unchanged: the same engineParameters the engines
 * already read, with unknown keys preserved. Each editor validates
 * through the same [QuicCore.normalize] the service start uses, so a
 * profile that saves here is a profile the engine can actually dial.
 */

/** One string key of an engineParameters JSON object, or "" when absent. */
private fun engineParam(raw: String, key: String): String = runCatching {
    JsonParser.parseString(raw).asJsonObject.get(key)
        ?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
}.getOrDefault("")

/** [raw] with [key] set to [value] (removed when blank), other keys kept. */
private fun withEngineParam(raw: String, key: String, value: String): String {
    val obj = runCatching { JsonParser.parseString(raw).asJsonObject }
        .getOrDefault(JsonObject())
    if (value.isBlank()) obj.remove(key) else obj.addProperty(key, value)
    return if (obj.size() == 0) "" else obj.toString()
}

/** The collapsed-by-default raw section every editor shares. */
@Composable
private fun AdvancedSection(content: @Composable () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) {
        Text(stringResource(R.string.omni_editor_advanced) + if (open) " ▾" else " ▸")
    }
    if (open) content()
}

@Composable
private fun EditorHint(text: String) {
    Text(text, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
}

class ServerByedpiActivity : BaseServerActivity() {
    override fun validateBasicConfig(state: ServerUiState): Boolean {
        if (state.address.isBlank()) state.address = "127.0.0.1"
        if (state.port.toIntOrNull() == null) state.port = "1080"
        return super.validateBasicConfig(state)
    }

    override val serverConfigType: EConfigType = EConfigType.BYEDPI

    @Composable
    override fun EditorContent() {
        val uiState = rememberSaveable(saver = ServerUiState.Saver) {
            ServerUiState.from(initialConfig = initialConfig)
        }.apply { configType = EConfigType.BYEDPI }

        ServerEditorScaffold(title = "ByeDPI", onSaveClick = { saveServer(uiState) }) {
            FormTextField(
                stringResource(R.string.server_lab_remarks),
                uiState.remarks,
                { uiState.remarks = it },
            )
            EditorHint(stringResource(R.string.omni_byedpi_preset_hint))
            val presets = FreeEngineProfiles.BYEDPI_PRESETS
            val currentLabel = presets.firstOrNull { it.second == uiState.engineParameters.trim() }
                ?.first ?: stringResource(R.string.omni_byedpi_custom)
            FormDropdownField(
                stringResource(R.string.omni_byedpi_preset),
                currentLabel,
                presets.map { it.first },
                { label ->
                    presets.firstOrNull { it.first == label }?.let {
                        uiState.engineParameters = it.second
                    }
                },
            )
            AdvancedSection {
                FormTextField(
                    stringResource(R.string.server_lab_byedpi_args),
                    uiState.engineParameters,
                    { uiState.engineParameters = it },
                    placeholder = "--disorder 1 --auto=torst --tlsrec 1+s",
                )
            }
            CommonTargetStrategyField(uiState)
        }
    }

    override fun validateProtocolConfig(config: ProfileItem): Boolean {
        if (config.server.isNullOrBlank()) config.server = "127.0.0.1"
        if (config.serverPort.isNullOrBlank()) config.serverPort = "1080"
        return QuicCore.normalize(config) == null
    }
}

class ServerOpenVpnActivity : BaseServerActivity() {
    override val serverConfigType: EConfigType = EConfigType.OPENVPN

    @Composable
    override fun EditorContent() {
        val uiState = rememberSaveable(saver = ServerUiState.Saver) {
            ServerUiState.from(initialConfig = initialConfig)
        }.apply { configType = EConfigType.OPENVPN }

        ServerEditorScaffold(title = "OpenVPN", onSaveClick = { saveServer(uiState) }) {
            FormTextField(
                stringResource(R.string.server_lab_remarks),
                uiState.remarks,
                { uiState.remarks = it },
            )
            EditorHint(stringResource(R.string.omni_openvpn_paste_hint))
            // The .ovpn text is the profile; server/port/protocol are read
            // from it, so the basic address fields only mirror what it says.
            val remote = com.v2ray.ang.fmt.OpenVpnFmt.parse(uiState.openvpnConfig, uiState.remarks)
            if (remote != null) {
                EditorHint(
                    "${remote.server}:${remote.serverPort} · ${remote.network ?: "udp"}",
                )
            }
            FormTextField(
                stringResource(R.string.omni_openvpn_raw),
                uiState.openvpnConfig,
                { text ->
                    uiState.openvpnConfig = text
                    com.v2ray.ang.fmt.OpenVpnFmt.parse(text, uiState.remarks)?.let { parsed ->
                        uiState.address = parsed.server.orEmpty()
                        uiState.port = parsed.serverPort.orEmpty()
                        uiState.network = parsed.network ?: "udp"
                    }
                },
                placeholder = "client\ndev tun\nproto udp\nremote host 1194\n<ca>…</ca>",
                maxLines = 12,
            )
            FormTextField(stringResource(R.string.server_lab_username), uiState.username, { uiState.username = it })
            FormTextField(
                stringResource(R.string.server_lab_id3), uiState.password,
                { uiState.password = it }, password = true,
            )
            CommonTargetStrategyField(uiState)
        }
    }

    override fun validateProtocolConfig(config: ProfileItem): Boolean =
        QuicCore.normalize(config) == null
}

class ServerGephActivity : BaseServerActivity() {
    override fun validateBasicConfig(state: ServerUiState): Boolean {
        if (state.address.isBlank()) state.address = "geph.io"
        if (state.port.toIntOrNull() == null) state.port = "443"
        return super.validateBasicConfig(state)
    }

    override val serverConfigType: EConfigType = EConfigType.GEPH

    @Composable
    override fun EditorContent() {
        val uiState = rememberSaveable(saver = ServerUiState.Saver) {
            ServerUiState.from(initialConfig = initialConfig)
        }.apply { configType = EConfigType.GEPH }

        ServerEditorScaffold(title = "Geph", onSaveClick = { saveServer(uiState) }) {
            FormTextField(
                stringResource(R.string.server_lab_remarks),
                uiState.remarks,
                { uiState.remarks = it },
            )
            FormTextField(stringResource(R.string.omni_geph_username), uiState.username, { uiState.username = it })
            FormTextField(
                stringResource(R.string.omni_geph_password), uiState.password,
                { uiState.password = it }, password = true,
            )
            val exit = engineParam(uiState.engineParameters, "exit")
            FormTextField(
                stringResource(R.string.omni_geph_exit),
                if (exit == "auto") "" else exit,
                {
                    uiState.engineParameters = withEngineParam(
                        uiState.engineParameters, "exit",
                        it.trim().uppercase().ifBlank { "auto" },
                    )
                },
                placeholder = stringResource(R.string.omni_editor_country_auto),
                supportingText = stringResource(R.string.omni_geph_exit_hint),
            )
            AdvancedSection {
                FormTextField(
                    stringResource(R.string.omni_geph_secret),
                    engineParam(uiState.engineParameters, "secret"),
                    {
                        uiState.engineParameters =
                            withEngineParam(uiState.engineParameters, "secret", it.trim())
                    },
                    supportingText = stringResource(R.string.omni_geph_secret_hint),
                    password = true,
                )
            }
            CommonTargetStrategyField(uiState)
        }
    }

    override fun validateProtocolConfig(config: ProfileItem): Boolean {
        if (config.server.isNullOrBlank()) config.server = "geph.io"
        if (config.serverPort.isNullOrBlank()) config.serverPort = "443"
        return QuicCore.normalize(config) == null
    }
}

class ServerLanternActivity : BaseServerActivity() {
    override fun validateBasicConfig(state: ServerUiState): Boolean {
        if (state.address.isBlank()) state.address = "lantern.io"
        if (state.port.toIntOrNull() == null) state.port = "443"
        return super.validateBasicConfig(state)
    }

    override val serverConfigType: EConfigType = EConfigType.LANTERN

    @Composable
    override fun EditorContent() {
        val uiState = rememberSaveable(saver = ServerUiState.Saver) {
            ServerUiState.from(initialConfig = initialConfig)
        }.apply { configType = EConfigType.LANTERN }

        ServerEditorScaffold(title = "Lantern", onSaveClick = { saveServer(uiState) }) {
            FormTextField(
                stringResource(R.string.server_lab_remarks),
                uiState.remarks,
                { uiState.remarks = it },
            )
            EditorHint(stringResource(R.string.omni_lantern_country_hint))
            FormTextField(
                stringResource(R.string.omni_lantern_country),
                engineParam(uiState.engineParameters, "country").uppercase(),
                {
                    uiState.engineParameters = withEngineParam(
                        uiState.engineParameters, "country",
                        it.trim().lowercase(),
                    )
                },
                placeholder = stringResource(R.string.omni_editor_country_auto),
            )
            CommonTargetStrategyField(uiState)
        }
    }

    override fun validateProtocolConfig(config: ProfileItem): Boolean {
        if (config.server.isNullOrBlank()) config.server = "lantern.io"
        if (config.serverPort.isNullOrBlank()) config.serverPort = "443"
        return QuicCore.normalize(config) == null
    }
}
