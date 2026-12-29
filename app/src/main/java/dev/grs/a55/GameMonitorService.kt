package dev.grs.a55

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class GameMonitorService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val eventTracker = ForegroundEventTracker()
    private val tuningEngine = RootTuningEngine()
    private val telemetryExecutor = Executors.newSingleThreadScheduledExecutor()
    private val poll = object : Runnable {
        override fun run() {
            readForegroundApp()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, notification("正在辨識前景應用程式"))
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("monitor_running", true).apply()
        handler.post(poll)
        telemetryExecutor.scheduleAtFixedRate({
            val snapshot = SystemTelemetry.read()
            val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val enabled = prefs.getBoolean("tuning_enabled", false)
            val isGame = prefs.getBoolean("foreground_is_game", false)
            val result = if (enabled && isGame) tuningEngine.apply(snapshot) else tuningEngine.restore()
            val edit = prefs.edit()
                .putString("telemetry_text", snapshot.display())
                .putLong("telemetry_updated", System.currentTimeMillis())
                .putString("tuning_status", when {
                    !enabled -> "動態調度關閉"
                    !isGame -> "等待前景遊戲"
                    else -> result.message
                })
            if (enabled && isGame && !result.success) edit.putBoolean("tuning_enabled", false)
            edit.apply()
        }, 0, 2, TimeUnit.SECONDS)
    }

    private fun readForegroundApp() {
        val now = System.currentTimeMillis()
        val start = if (eventTracker.lastEventTimestamp == 0L) now - 10 * 60_000L else (eventTracker.lastEventTimestamp - 1000L).coerceAtLeast(now - 60_000L)
        val manager = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val events = manager.queryEvents(start, now)
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.timeStamp < eventTracker.lastEventTimestamp) continue
            when (event.eventType) {
                UsageEvents.Event.MOVE_TO_FOREGROUND,
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    eventTracker.onForeground(event.packageName, event.timeStamp)
                }
                UsageEvents.Event.MOVE_TO_BACKGROUND -> {
                    eventTracker.onBackground(event.packageName, event.timeStamp)
                }
            }
        }
        val pkg = eventTracker.activePackage
        val game = pkg?.let { packageName ->
            try {
                @Suppress("DEPRECATION")
                val info = packageManager.getApplicationInfo(packageName, 0)
                if (Build.VERSION.SDK_INT >= 26) GameCategory.isGame(info.category)
                else false
            } catch (_: Exception) { false }
        } ?: false

        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("foreground_package", pkg)
            .putBoolean("foreground_is_game", game)
            .putLong("last_event_time", eventTracker.lastEventTimestamp)
            .apply()
        val label = when {
            pkg == null -> "未偵測到前景應用程式"
            game -> "遊戲：$pkg"
            else -> "應用程式：$pkg"
        }
        val managerNotification = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        managerNotification.notify(NOTIFICATION_ID, notification(label))
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "GRS 前景監控", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun notification(message: String): Notification {
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
                      else Notification.Builder(this)
        return builder.setContentTitle("A55 Game Resource Scheduler")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        telemetryExecutor.execute { tuningEngine.restore() }
        telemetryExecutor.shutdown()
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("monitor_running", false).putBoolean("tuning_enabled", false).apply()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val PREFS = "grs_state"
        private const val CHANNEL_ID = "grs_monitor"
        private const val NOTIFICATION_ID = 5501
    }
}
