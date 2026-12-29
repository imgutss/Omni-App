package com.v2ray.ang.omni.engines

import android.net.VpnService
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.OmniButton
import com.v2ray.ang.ui.mobile.compose.OmniCard
import com.v2ray.ang.ui.mobile.compose.OmniOutlinedButton

/**
 * Base for the engine screens: connecting means starting the engine's loopback
 * bridge (when it has one), selecting its profile and starting the normal
 * service, asking Android for the VPN permission first when needed, exactly as
 * the Firefox screen does.
 */
abstract class EngineActivity : BaseComponentActivity() {

    private var pendingGuid: String = ""
    private var pendingBridgeMode: String? = null

    private val requestVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) startPending()
        }

    fun connect(guid: String, bridgeMode: String? = null) {
        if (guid.isBlank()) return
        // The profile just stored shows on the main screen at once, not
        // after an app restart.
        SettingsChangeManager.makeSetupGroupTab()
        MessageHelper.sendMsg2UI(this, AppConfig.MSG_SERVERS_CHANGED, "")
        pendingGuid = guid
        pendingBridgeMode = bridgeMode
        val intent = VpnService.prepare(this)
        if (intent == null) startPending() else requestVpnPermission.launch(intent)
    }

    private fun startPending() {
        pendingBridgeMode?.let { EngineBridgeService.start(this, it) }
        EngineProfiles.select(pendingGuid)
        // Replacing the running engine, not starting beside it: a plain
        // start intent to an already-running VPN service was ignored by
        // its start lock, so the newly chosen engine never started and
        // the traffic proof judged the old tunnel. The daemon restarts
        // in place when it is up; only a stopped daemon takes a cold
        // start. The selected profile above is what the restart reads.
        LauncherManager.restartServiceOrStart(this) {
            LauncherManager.startService(this)
        }
    }
}

@Composable
fun EngineScreen(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    Scaffold(topBar = { AppTopBar(title = title, onBackClick = onBack) }) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    content()
                }
            }
        }
    }
}

@Composable
fun EngineCard(content: @Composable () -> Unit) {
    OmniCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            content()
        }
    }
}

@Composable
fun EngineField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    password: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = singleLine,
        minLines = minLines,
        visualTransformation = if (password) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
fun EngineButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    OmniButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(text)
    }
}

@Composable
fun EngineOutlinedButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    OmniOutlinedButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(text)
    }
}

@Composable
fun EngineNote(text: String) {
    Text(text = text, style = MaterialTheme.typography.bodyMedium)
}

@Composable
fun EngineStatus(text: String) {
    if (text.isNotBlank()) {
        Text(text = text, style = MaterialTheme.typography.bodyMedium)
    }
}
