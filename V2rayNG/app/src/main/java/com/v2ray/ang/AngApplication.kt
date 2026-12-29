package com.v2ray.ang

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import com.v2ray.ang.AppConfig.ANG_PACKAGE
import com.v2ray.ang.core.AetherCoreManager
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.omni.engines.RemovedEngineMigration
import com.v2ray.ang.ui.mobile.compose.ThemeManager
import com.v2ray.ang.util.CrashGuard

class AngApplication : Application() {
    companion object {
        lateinit var application: AngApplication
    }

    /**
     * Attaches the base context to the application.
     * @param base The base context.
     */
    override fun attachBaseContext(base: Context?) {
        // AppCompat reads the system locale from this context on Android 12 and earlier.
        super.attachBaseContext(base)
        application = this
    }

    private val workManagerConfiguration: Configuration = Configuration.Builder()
        .setDefaultProcessName("${ANG_PACKAGE}:bg")
        .build()

    /**
     * Initializes the application.
     */
    override fun onCreate() {
        super.onCreate()

        // Installed before anything else this process does: a failure in any of it is then recorded
        // instead of taking the app, and the tunnel it may be carrying, off the screen.
        CrashGuard.install(this)

        MmkvManager.initialize(this)

        // First run after an engine was removed: clear its keys, group and
        // profiles once (see RemovedEngineMigration).
        RemovedEngineMigration.runOnce(this)

        AppLocaleManager.initialize(this)

        // Initialize WorkManager with the custom configuration
        WorkManager.initialize(this, workManagerConfiguration)

        // Ensure critical preference defaults are present in MMKV early
        SettingsManager.initApp(this)

        // PattNG: the Aether cores of this process listen on the port of the settings.
        AetherCoreManager.listenPortSource = SettingsManager::getAetherListenPort

        // Initialize theme state from MMKV
        ThemeManager.refresh()
    }
}
