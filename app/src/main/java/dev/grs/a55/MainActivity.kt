package dev.grs.a55

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
                !hasUsageAccess() -> "尚未授予「使用情況存取權」"
                !prefs.getBoolean("monitor_running", false) -> "監控尚未啟動"
                pkg == null -> "目前沒有偵測到前景應用程式"
                isGame -> "前景遊戲：$pkg"
                else -> "前景應用程式：$pkg\nAndroid 未將它分類為 GAME"
            }
            val telemetry = prefs.getString("telemetry_text", "等待第一次讀取…") ?: "等待第一次讀取…"
            status.text = "GRS 0.3.1\n\n$detail\n\nRoot 唯讀硬體監控（需在 KernelSU/Magisk 授權）\n$telemetry\n調頻控制：尚未啟用"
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
            text = "授予使用情況存取權"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
        })
        root.addView(Button(this).apply {
            text = "啟動監控"
            setOnClickListener { startMonitor() }
        })
        root.addView(Button(this).apply {
            text = "停止監控"
            setOnClickListener { stopService(Intent(this@MainActivity, GameMonitorService::class.java)) }
        })
        root.addView(Button(this).apply {
            text = "重新檢查權限"
            setOnClickListener { refresh.run() }
        })
        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 20)
        }
    }

    private fun hasUsageAccess(): Boolean {
        val ops = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun startMonitor() {
        if (!hasUsageAccess()) {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            return
        }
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
