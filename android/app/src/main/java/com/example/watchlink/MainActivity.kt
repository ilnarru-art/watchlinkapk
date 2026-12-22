package com.example.watchlink

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var buttons: LinearLayout

    private fun compactButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        textSize = 12f
        minHeight = 0
        minimumHeight = 0
        setPadding(8, 4, 8, 4)
        setOnClickListener { action() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
        }

        statusView = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            text = WatchService.status
        }
        root.addView(statusView)

        logView = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            visibility = View.GONE
        }

        buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val toggle = compactButton("Журнал") {}
        toggle.setOnClickListener {
            val showLog = logView.visibility == View.GONE
            logView.visibility = if (showLog) View.VISIBLE else View.GONE
            buttons.visibility = if (showLog) View.GONE else View.VISIBLE
            toggle.text = if (showLog) "Назад" else "Журнал"
        }
        root.addView(toggle)

        buttons.addView(compactButton("Запустить") { startLink() })
        buttons.addView(compactButton("Остановить") { stopLink() })
        buttons.addView(compactButton("Забыть iPhone") {
            getSharedPreferences("watchlink", Context.MODE_PRIVATE).edit().remove("addr").apply()
            WatchService.instance?.forgetAndRescan()
        })
        buttons.addView(compactButton("Найти iPhone") { WatchService.instance?.sendLine("FIND") })
        buttons.addView(compactButton("Тест на iPhone") { WatchService.instance?.sendLine("MSG:Привет с часов!") })
        buttons.addView(compactButton("Тест показа на часах") { WatchService.instance?.testNotification() })
        root.addView(buttons)
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })

        WatchService.listener = { s, l ->
            runOnUiThread {
                statusView.text = s
                logView.text = l
            }
        }
    }

    override fun onResume() {
        super.onResume()
        statusView.text = WatchService.status
        logView.text = WatchService.logText()
    }

    override fun onDestroy() {
        WatchService.listener = null
        super.onDestroy()
    }

    private fun startLink() {
        val needed = arrayOf(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION
        ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), 1)
            return
        }
        getSharedPreferences("watchlink", Context.MODE_PRIVATE).edit().putBoolean("enabled", true).apply()
        startForegroundService(Intent(this, WatchService::class.java))
    }

    private fun stopLink() {
        getSharedPreferences("watchlink", Context.MODE_PRIVATE).edit().putBoolean("enabled", false).apply()
        stopService(Intent(this, WatchService::class.java))
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) startLink()
    }
}
