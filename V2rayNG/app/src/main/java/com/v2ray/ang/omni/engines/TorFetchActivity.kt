package com.v2ray.ang.omni.engines

import android.net.VpnService
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.v2ray.ang.R
import kotlinx.coroutines.launch

/**
 * Tor for fetching, and Psiphon retried through Tor. Fetching starts the
 * Tor-only Aether profile, proves the local proxy carries traffic and
 * reports the exit, then stops Tor again. The Psiphon button
 * saves and starts the nested profile where Tor carries the tunnel and
 * Psiphon sits inside it.
 */
class TorFetchActivity : EngineActivity() {

    private var pendingFetch: (() -> Unit)? = null

    private val requestVpnForFetch =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) pendingFetch?.invoke()
            pendingFetch = null
        }

    fun withVpnPermission(action: () -> Unit) {
        val intent = VpnService.prepare(this)
        if (intent == null) {
            action()
        } else {
            pendingFetch = action
            requestVpnForFetch.launch(intent)
        }
    }

    @Composable
    override fun ScreenContent() {
        TorFetchScreen(
            onBack = { finish() },
            onConnect = { guid -> connect(guid) },
            withVpnPermission = { action -> withVpnPermission(action) },
        )
    }
}

@Composable
private fun TorFetchScreen(
    onBack: () -> Unit,
    onConnect: (String) -> Unit,
    withVpnPermission: (() -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    EngineScreen(title = stringResource(R.string.title_omni_tor_fetch), onBack = onBack) {
        EngineCard {
            EngineNote(stringResource(R.string.omni_tor_note))
            EngineButton(stringResource(R.string.omni_tor_fetch_exit), enabled = !busy) {
                withVpnPermission {
                    busy = true
                    status = context.getString(R.string.omni_tor_working)
                    scope.launch {
                        try {
                            val client = TorFetchEngine.startTorAndAwaitProxy(context)
                            val proof = TorFetchEngine.exitProof(client)
                            status = context.getString(
                                R.string.omni_tor_done,
                                proof,
                            )
                        } catch (error: Exception) {
                            status = context.getString(
                                R.string.omni_tor_failed,
                                error.message ?: error.javaClass.simpleName,
                            )
                        } finally {
                            TorFetchEngine.stop(context)
                            busy = false
                        }
                    }
                }
            }
            EngineButton(stringResource(R.string.omni_tor_psiphon), enabled = !busy) {
                val guid = TorFetchEngine.savePsiphonThroughTor()
                onConnect(guid)
            }
            EngineOutlinedButton(stringResource(R.string.omni_tor_stop), enabled = !busy) {
                TorFetchEngine.stop(context)
            }
        }
        EngineStatus(status)
    }
}
