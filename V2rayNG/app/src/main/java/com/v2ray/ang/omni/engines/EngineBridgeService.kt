package com.v2ray.ang.omni.engines

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.v2ray.ang.R
import com.v2ray.ang.util.LogUtil

/**
 * Keeps the engines' loopback proxies alive while their profile carries traffic:
 * the Opera bridge and the fronting proxy. Each is started by
 * name from its screen, reads its upstream from the stored bridge configuration,
 * and can be stopped from the same screen. It runs in the main process so it
 * shares the app's MMKV settings with the screens that configure it.
 */
class EngineBridgeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val mode = intent?.getStringExtra(EXTRA_MODE).orEmpty()
        val stop = intent?.getBooleanExtra(EXTRA_STOP, false) == true
        try {
            if (stop) {
                stopMode(mode)
            } else {
                startForegroundWithNotification()
                startMode(mode)
            }
        } catch (error: Exception) {
            LogUtil.e(TAG, "engine bridge $mode failed: ${error.message}")
        }
        if (bridges.values.none { it.isRunning } && fronting?.isRunning != true) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        bridges.values.forEach { it.stop() }
        bridges.clear()
        fronting?.stop()
        fronting = null
        super.onDestroy()
    }

    private fun startMode(mode: String) {
        when (mode) {
            MODE_OPERA -> bridge(mode, EngineProfiles.OPERA_BRIDGE_PORT).start()
            MODE_FRONTING -> {
                if (fronting == null) fronting = FrontingProxy(applicationContext)
                fronting?.start()
            }
        }
    }

    private fun stopMode(mode: String) {
        when (mode) {
            MODE_FRONTING -> {
                fronting?.stop()
                fronting = null
            }
            else -> bridges.remove(mode)?.stop()
        }
    }

    private fun bridge(mode: String, port: Int): UpstreamProxyBridge =
        bridges.getOrPut(mode) {
            UpstreamProxyBridge(port) { EngineBridgeConfig.load(mode) }
        }

    private fun startForegroundWithNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.omni_engines_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(getString(R.string.omni_engines_running))
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "OmniEngineBridge"
        private const val CHANNEL_ID = "omni_engines"
        private const val NOTIFICATION_ID = 18081
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_STOP = "stop"

        const val MODE_OPERA = "opera"
        const val MODE_FRONTING = "fronting"

        private val bridges = HashMap<String, UpstreamProxyBridge>()
        private var fronting: FrontingProxy? = null

        fun start(context: Context, mode: String) {
            val intent = Intent(context, EngineBridgeService::class.java)
                .putExtra(EXTRA_MODE, mode)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context, mode: String) {
            val intent = Intent(context, EngineBridgeService::class.java)
                .putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_STOP, true)
            context.startService(intent)
        }

        fun isRunning(mode: String): Boolean = when (mode) {
            MODE_FRONTING -> fronting?.isRunning == true
            else -> bridges[mode]?.isRunning == true
        }
    }
}
