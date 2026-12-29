package dev.grs.a55

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.ScrollView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            val prefs = getSharedPreferences(GameMonitorService.PREFS, Context.MODE_PRIVATE)
            val pkg = prefs.getString("foreground_package", null)
            val isGame = prefs.getBoolean("foreground_is_game", false)
            val detail = when {
                !prefs.getBoolean("monitor_running", false) -> "監控尚未啟動"
                pkg == null -> "前景資訊未取得（不影響全域調度）"
                isGame -> "目前前景（僅供顯示）：遊戲 $pkg"
                else -> "目前前景（僅供顯示）：$pkg"
            }
            val telemetry = prefs.getString("telemetry_text", "等待第一次讀取…") ?: "等待第一次讀取…"
            val tuning = prefs.getString("tuning_status", "全域動態供給已關閉") ?: "全域動態供給已關閉"
            val enabled = prefs.getBoolean("tuning_enabled", false)
            status.text = "GRS 0.5.0\n\n模式：全域 CPU/GPU 動態供給\n$detail\n\nRoot 硬體監控\n$telemetry\n\n全域動態供給：${if (enabled) "已啟用" else "已關閉"}\n$tuning"
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 36, 28, 24)
        }
        status = TextView(this).apply { textSize = 18f }
        root.addView(status)
        root.addView(Button(this).apply {
            text = "啟動監控（不需要使用情況權限）"
            setOnClickListener { startMonitor() }
        })
        root.addView(Button(this).apply {
            text = "啟用／停用全域 Root 動態供給"
            setOnClickListener {
                val prefs = getSharedPreferences(GameMonitorService.PREFS, Context.MODE_PRIVATE)
                val next = !prefs.getBoolean("tuning_enabled", false)
                prefs.edit().putBoolean("tuning_enabled", next)
                    .putString("tuning_status", if (next) "等待 Root 全域調度初始化" else "正在還原基準頻率").apply()
                if (!prefs.getBoolean("monitor_running", false) && next) startMonitor()
            }
        })
        root.addView(Button(this).apply {
            text = "停止監控並還原頻率"
            setOnClickListener { stopService(Intent(this@MainActivity, GameMonitorService::class.java)) }
        })
        root.addView(Button(this).apply {
            text = "重新整理狀態"
            setOnClickListener { refresh.run() }
        })
        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun startMonitor() {
        val intent = Intent(this, GameMonitorService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }
}