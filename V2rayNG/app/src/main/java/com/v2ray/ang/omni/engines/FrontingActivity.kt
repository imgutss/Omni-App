package com.v2ray.ang.omni.engines

import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * MITM domain fronting screen: the CA warning first, the editable rules, the
 * CA export, and connect. The default rules are a commented example, so no
 * fronting happens until the person writes a rule of their own and installs
 * the local CA on the phone.
 */
class FrontingActivity : EngineActivity() {
    @Composable
    override fun ScreenContent() {
        FrontingScreen(
            onBack = { finish() },
            onConnect = { guid -> connect(guid, EngineBridgeService.MODE_FRONTING) },
        )
    }
}

@Composable
private fun FrontingScreen(onBack: () -> Unit, onConnect: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var rules by remember { mutableStateOf(FrontingRules.loadText()) }
    var fingerprint by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    EngineScreen(title = stringResource(R.string.title_omni_fronting), onBack = onBack) {
        EngineCard {
            EngineNote(stringResource(R.string.omni_fronting_warning))
            if (fingerprint.isNotBlank()) {
                EngineNote(stringResource(R.string.omni_fronting_ca_fingerprint, fingerprint))
            }
            EngineOutlinedButton(stringResource(R.string.omni_fronting_export_ca), enabled = !busy) {
                busy = true
                scope.launch {
                    try {
                        val exported = withContext(Dispatchers.IO) {
                            val material = FrontingCa.ensure(context)
                            fingerprint = FrontingCa.fingerprint(context)
                            exportCa(context, material.pem)
                        }
                        status = context.getString(R.string.omni_fronting_exported, exported)
                    } catch (error: Exception) {
                        status = context.getString(
                            R.string.omni_fronting_failed,
                            error.message ?: error.javaClass.simpleName,
                        )
                    } finally {
                        busy = false
                    }
                }
            }
        }
        EngineCard {
            EngineField(
                rules,
                { rules = it },
                stringResource(R.string.omni_fronting_rules),
                singleLine = false,
                minLines = 6,
            )
            EngineOutlinedButton(stringResource(R.string.omni_fronting_save_rules), enabled = !busy) {
                FrontingRules.saveText(rules)
                status = context.getString(R.string.omni_fronting_saved)
            }
            EngineButton(stringResource(R.string.omni_fronting_connect), enabled = !busy) {
                FrontingRules.saveText(rules)
                val profile = ProfileItem(
                    configType = EConfigType.HTTP,
                    remarks = "Fronting (MITM)",
                    description = "Local MITM domain-fronting proxy",
                    server = AppConfig.LOOPBACK,
                    serverPort = EngineProfiles.FRONTING_PORT.toString(),
                )
                val guid = EngineProfiles.saveProfile("Fronting", profile)
                onConnect(guid)
            }
            EngineOutlinedButton(stringResource(R.string.omni_fronting_stop), enabled = !busy) {
                EngineBridgeService.stop(context, EngineBridgeService.MODE_FRONTING)
            }
        }
        EngineStatus(status)
    }
}

/** Saves the public CA certificate to Downloads; the private key never leaves the app. */
private fun exportCa(context: android.content.Context, pem: String): String {
    val name = "omni-fronting-ca.crt"
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/x-x509-ca-cert")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Downloads refused the certificate")
        context.contentResolver.openOutputStream(uri)?.use { it.write(pem.toByteArray()) }
            ?: throw IllegalStateException("Downloads refused the certificate")
        return name
    }
    val directory = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        ?: throw IllegalStateException("no Downloads directory")
    val file = File(directory, name)
    file.writeText(pem)
    return file.absolutePath
}
