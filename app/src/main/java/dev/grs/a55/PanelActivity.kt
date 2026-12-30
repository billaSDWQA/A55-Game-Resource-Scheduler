package dev.grs.a55

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Compact launcher entry intended to be added to Samsung Game Booster's
 * customizable quick-access app row. It uses the same root-backed service
 * as the main GRS app; it does not impersonate a Samsung system component.
 */
class PanelActivity : Activity() {
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val refreshTask = object : Runnable {
        override fun run() {
            val prefs = getSharedPreferences(GameMonitorService.PREFS, Context.MODE_PRIVATE)
            val running = prefs.getBoolean("monitor_running", false)
            val enabled = prefs.getBoolean("tuning_enabled", false)
            val telemetry = prefs.getString("telemetry_text", "等待硬體監控資料…")
                ?: "等待硬體監控資料…"
            val tuning = prefs.getString("tuning_status", "尚未啟動")
                ?: "尚未啟動"
            status.text = "A55 遊戲資源控制\n\n" +
                "全域監控：${if (running) "運作中" else "未啟動"}\n" +
                "CPU/GPU 動態供給：${if (enabled) "已啟用" else "已關閉"}\n\n" +
                "硬體狀態\n$telemetry\n\n調度狀態\n$tuning"
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(22, 24, 22, 20)
        }
        status = TextView(this).apply { textSize = 16f }
        root.addView(status)

        root.addView(Button(this).apply {
            text = "啟動全域監控"
            setOnClickListener { startMonitor() }
        })
        root.addView(Button(this).apply {
            text = "啟用／停用 CPU/GPU 動態供給"
            setOnClickListener {
                val prefs = getSharedPreferences(GameMonitorService.PREFS, Context.MODE_PRIVATE)
                val next = !prefs.getBoolean("tuning_enabled", false)
                prefs.edit().putBoolean("tuning_enabled", next)
                    .putString("tuning_status", if (next) "等待 Root 調度初始化" else "正在還原基準頻率")
                    .apply()
                if (next && !prefs.getBoolean("monitor_running", false)) startMonitor()
            }
        })
        root.addView(Button(this).apply {
            text = "停止並還原頻率"
            setOnClickListener {
                stopService(Intent(this@PanelActivity, GameMonitorService::class.java))
            }
        })

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    private fun startMonitor() {
        val intent = Intent(this, GameMonitorService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(refreshTask)
        handler.post(refreshTask)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshTask)
        super.onPause()
    }
}
