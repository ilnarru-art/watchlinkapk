package com.example.watchlink

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        statusView = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            text = WatchService.status
        }
        root.addView(statusView)

        fun button(label: String, action: () -> Unit) {
            root.addView(Button(this).apply {
                text = label
                setOnClickListener { action() }
            })
        }

        button("Запустить") { startLink() }
        button("Остановить") { stopLink() }
        button("Забыть iPhone") {
            getSharedPreferences("watchlink", Context.MODE_PRIVATE).edit().remove("addr").apply()
            WatchService.instance?.forgetAndRescan()
        }
        button("Найти iPhone") { WatchService.instance?.sendLine("FIND") }
        button("Тест: сообщение на iPhone") { WatchService.instance?.sendLine("MSG:Привет с часов!") }

        logView = TextView(this).apply { textSize = 11f; typeface = Typeface.MONOSPACE }
        root.addView(ScrollView(this).apply { addView(logView) },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)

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
