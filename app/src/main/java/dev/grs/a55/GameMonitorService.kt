package dev.grs.a55

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class GameMonitorService : Service() {
    private val tuningEngine = RootTuningEngine()
    private val telemetryExecutor = Executors.newSingleThreadScheduledExecutor()

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, notification("全域 CPU/GPU 動態供給運作中"))
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("monitor_running", true)
            .apply()

        telemetryExecutor.scheduleAtFixedRate({
            val snapshot = SystemTelemetry.read()
            val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val enabled = prefs.getBoolean("tuning_enabled", false)
            // Global mode: no foreground or game detection is performed.
            val result = if (enabled) tuningEngine.apply(snapshot) else tuningEngine.restore()
            val edit = prefs.edit()
                .putString("telemetry_text", snapshot.display())
                .putLong("telemetry_updated", System.currentTimeMillis())
                .putString("tuning_status", if (!enabled) "全域動態供給已關閉" else result.message)
            if (enabled && !result.success) edit.putBoolean("tuning_enabled", false)
            edit.apply()
        }, 0, 2, TimeUnit.SECONDS)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "GRS 全域資源監控", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun notification(message: String): Notification {
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setContentTitle("A55 Resource Scheduler")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        telemetryExecutor.execute { tuningEngine.restore() }
        telemetryExecutor.shutdown()
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("monitor_running", false)
            .putBoolean("tuning_enabled", false)
            .apply()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val PREFS = "grs_state"
        private const val CHANNEL_ID = "grs_monitor"
        private const val NOTIFICATION_ID = 5501
    }
}