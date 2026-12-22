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
    private lateinit var nowPlayingView: TextView
    private lateinit var logView: TextView
    private lateinit var buttons: LinearLayout
    private lateinit var musicPanel: LinearLayout
    private lateinit var backBtn: Button

    private fun compactButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        textSize = 12f
        minHeight = 0
        minimumHeight = 0
        setPadding(8, 4, 8, 4)
        setOnClickListener { action() }
    }

    /** 0 — главный экран, 1 — журнал, 2 — музыка. Прокрутка на часах не нужна: каждый экран короткий. */
    private fun show(mode: Int) {
        buttons.visibility = if (mode == 0) View.VISIBLE else View.GONE
        logView.visibility = if (mode == 1) View.VISIBLE else View.GONE
        musicPanel.visibility = if (mode == 2) View.VISIBLE else View.GONE
        backBtn.visibility = if (mode == 0) View.GONE else View.VISIBLE
    }

    private fun nowPlayingText(s: String) = if (s.isEmpty()) "Музыка: не играет" else s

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

        nowPlayingView = TextView(this).apply {
            textSize = 12f
            text = nowPlayingText(WatchService.nowPlaying)
        }
        root.addView(nowPlayingView)

        logView = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            visibility = View.GONE
        }

        backBtn = compactButton("Назад") { show(0) }
        backBtn.visibility = View.GONE
        root.addView(backBtn)

        // Главный экран
        buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        buttons.addView(compactButton("Музыка") { show(2) })
        buttons.addView(compactButton("Журнал") { show(1) })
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

        // Экран музыки
        musicPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        fun music(label: String, cmd: Int) =
            musicPanel.addView(compactButton(label) { WatchService.instance?.mediaCommand(cmd) })
        music("Пуск / Пауза", WatchService.CMD_PLAY_PAUSE)
        music("Следующий", WatchService.CMD_NEXT)
        music("Предыдущий", WatchService.CMD_PREV)
        music("Громче", WatchService.CMD_VOL_UP)
        music("Тише", WatchService.CMD_VOL_DOWN)
        root.addView(musicPanel)

        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })

        WatchService.listener = { s, l ->
            runOnUiThread {
                statusView.text = s
                logView.text = l
            }
        }
        WatchService.mediaListener = { s ->
            runOnUiThread { nowPlayingView.text = nowPlayingText(s) }
        }
    }

    override fun onResume() {
        super.onResume()
        statusView.text = WatchService.status
        logView.text = WatchService.logText()
        nowPlayingView.text = nowPlayingText(WatchService.nowPlaying)
    }

    override fun onDestroy() {
        WatchService.listener = null
        WatchService.mediaListener = null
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
