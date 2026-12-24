package com.example.watchlink

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    // Палитра: тёмная тема, спокойные акценты
    private val cBg = Color.parseColor("#0B0F14")
    private val cCard = Color.parseColor("#161C24")
    private val cAccent = Color.parseColor("#3B82F6")
    private val cOk = Color.parseColor("#22C55E")
    private val cWarn = Color.parseColor("#F59E0B")
    private val cBad = Color.parseColor("#EF4444")
    private val cNeutral = Color.parseColor("#1F2937")
    private val cMuted = Color.parseColor("#94A3B8")
    private val cPink = Color.parseColor("#EC4899")

    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private lateinit var dot: View
    private lateinit var statusMain: TextView
    private lateinit var statusInfo: TextView
    private lateinit var toggleBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var npLabel: TextView
    private lateinit var npTitle: TextView
    private lateinit var musicState: TextView
    private lateinit var musicTitle: TextView
    private lateinit var playBtn: ImageButton
    private lateinit var likeHint: TextView
    private lateinit var likeBtn: Button
    private var likedTrack: String? = null
    private lateinit var logView: TextView
    private lateinit var screens: List<LinearLayout>
    private var mode = 0
    private var stopArmed = false

    // ------------------------------------------------------------ помощники для оформления

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun ripple(color: Int, radiusDp: Int) = RippleDrawable(
        ColorStateList.valueOf(0x44FFFFFF), rounded(color, radiusDp), rounded(Color.WHITE, radiusDp))

    private fun lp(w: Int, h: Int, weight: Float = 0f) =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

    private fun btn(label: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 14f
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        transformationMethod = null          // без ЗАГЛАВНЫХ БУКВ
        stateListAnimator = null
        background = ripple(color, 14)
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        setOnClickListener { onClick() }
    }

    private fun iconBtn(res: Int, color: Int, onClick: () -> Unit) = ImageButton(this).apply {
        setImageResource(res)
        setColorFilter(Color.WHITE)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        background = ripple(color, 18)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        setOnClickListener { onClick() }
    }

    private fun backBtn() = btn("‹  Назад", cNeutral) { show(0) }.apply {
        minHeight = dp(40)
        minimumHeight = dp(40)
    }

    private fun text(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    // ------------------------------------------------------------ экран

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.setBackgroundColor(cBg)

        val root = column().apply {
            setBackgroundColor(cBg)
            setPadding(dp(10), dp(8), dp(10), dp(12))
        }

        // Шапка: цветная точка + статус
        val header = row().apply { gravity = Gravity.CENTER_VERTICAL }
        dot = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(cWarn) }
        }
        header.addView(dot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { rightMargin = dp(8) })
        statusMain = text(15f, Color.WHITE, true)
        header.addView(statusMain, LinearLayout.LayoutParams(0, WRAP, 1f))
        root.addView(header)
        statusInfo = text(11f, cMuted).apply { setPadding(dp(20), dp(2), 0, dp(6)) }
        root.addView(statusInfo)

        // ---- Главный экран
        val main = column()
        // на главном экране только «Запустить» (виден, пока связь выключена)
        toggleBtn = btn("Запустить", cOk) {
            if (WatchService.instance == null) startLink()
            refreshToggle()
        }
        main.addView(toggleBtn, lp(MATCH, WRAP))

        val np = column().apply {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = ripple(cCard, 14)
            isClickable = true
            setOnClickListener { show(2) }
        }
        npLabel = text(10f, cMuted)
        npTitle = text(14f, Color.WHITE).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        np.addView(npLabel)
        np.addView(npTitle)
        main.addView(np, lp(MATCH, WRAP))

        main.addView(btn("Найти iPhone", cNeutral) { WatchService.instance?.sendLine("FIND") }, lp(MATCH, WRAP))
        val tiles = row()
        tiles.addView(btn("Журнал", cNeutral) { show(1) }, lp(0, WRAP, 1f))
        tiles.addView(btn("Сервис", cNeutral) { show(3) }, lp(0, WRAP, 1f))
        main.addView(tiles)

        // ---- Журнал
        val log = column()
        log.addView(backBtn(), lp(MATCH, WRAP))
        logView = text(10f, Color.parseColor("#CBD5E1")).apply { typeface = Typeface.MONOSPACE }
        val logCard = column().apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = rounded(cCard, 12)
        }
        logCard.addView(logView)
        log.addView(logCard, lp(MATCH, WRAP))

        // ---- Музыка
        val music = column()
        music.addView(backBtn(), lp(MATCH, WRAP))
        val trackCard = column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(cCard, 16)
        }
        musicState = text(11f, cMuted).apply { gravity = Gravity.CENTER }
        musicTitle = text(16f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        trackCard.addView(musicState)
        trackCard.addView(musicTitle)
        music.addView(trackCard, lp(MATCH, WRAP))

        val controls = row()
        controls.addView(
            iconBtn(android.R.drawable.ic_media_previous, cNeutral) {
                WatchService.instance?.mediaCommand(WatchService.CMD_PREV)
            }, lp(0, dp(64), 1f))
        playBtn = iconBtn(android.R.drawable.ic_media_play, cAccent) {
            WatchService.instance?.mediaCommand(WatchService.CMD_PLAY_PAUSE)
        }
        controls.addView(playBtn, lp(0, dp(64), 1.4f))
        controls.addView(
            iconBtn(android.R.drawable.ic_media_next, cNeutral) {
                WatchService.instance?.mediaCommand(WatchService.CMD_NEXT)
            }, lp(0, dp(64), 1f))
        music.addView(controls)

        likeBtn = btn("♥  Лайк", cPink) {
            val cur = WatchService.nowPlaying
            // на этом треке лайк уже отправляли — повторное нажатие могло бы его снять
            if (cur.isNotEmpty() && likedTrack == cur) return@btn
            WatchService.instance?.mediaCommand(WatchService.CMD_LIKE)
            likedTrack = WatchService.nowPlaying
            try {
                @Suppress("DEPRECATION")
                (getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator)?.vibrate(80)
            } catch (e: Exception) { }
            renderLike()
        }
        music.addView(likeBtn, lp(MATCH, WRAP))
        likeHint = text(11f, cMuted).apply {
            gravity = Gravity.CENTER
            text = "Это приложение не поддерживает лайк через iOS"
            visibility = View.GONE
        }
        music.addView(likeHint)

        val volume = row()
        volume.addView(btn("−  Тише", cNeutral) {
            WatchService.instance?.mediaCommand(WatchService.CMD_VOL_DOWN)
        }, lp(0, WRAP, 1f))
        volume.addView(btn("Громче  +", cNeutral) {
            WatchService.instance?.mediaCommand(WatchService.CMD_VOL_UP)
        }, lp(0, WRAP, 1f))
        music.addView(volume)

        // ---- Сервис (редко нужные кнопки)
        val service = column()
        service.addView(backBtn(), lp(MATCH, WRAP))
        service.addView(btn("Тест: сообщение на iPhone", cNeutral) {
            WatchService.instance?.sendLine("MSG:Привет с часов!")
        }, lp(MATCH, WRAP))
        service.addView(btn("Тест показа на часах", cNeutral) {
            WatchService.instance?.testNotification()
        }, lp(MATCH, WRAP))
        stopBtn = btn("Остановить связь", cBad) {
            if (stopArmed) {
                // второе нажатие подряд — действительно останавливаем
                stopArmed = false
                stopLink()
                refreshToggle()
            } else {
                stopArmed = true
                refreshToggle()
                stopBtn.postDelayed({
                    stopArmed = false
                    refreshToggle()
                }, 3000)
            }
        }
        service.addView(stopBtn, lp(MATCH, WRAP))
        service.addView(btn("Забыть iPhone", cBad) {
            getSharedPreferences("watchlink", Context.MODE_PRIVATE).edit().remove("addr").apply()
            WatchService.instance?.forgetAndRescan()
        }, lp(MATCH, WRAP))

        screens = listOf(main, log, music, service)
        screens.forEach { root.addView(it) }

        setContentView(ScrollView(this).apply {
            setBackgroundColor(cBg)
            isFillViewport = true
            addView(root)
        })

        WatchService.listener = { s, l ->
            runOnUiThread {
                renderStatus(s)
                logView.text = l
                refreshToggle()
            }
        }
        WatchService.mediaListener = { s -> runOnUiThread { renderNowPlaying(s); renderLike() } }

        refreshAll()
        show(0)
    }

    private fun show(m: Int) {
        mode = m
        screens.forEachIndexed { i, v -> v.visibility = if (i == m) View.VISIBLE else View.GONE }
    }

    override fun onBackPressed() {
        if (mode != 0) show(0) else super.onBackPressed()
    }

    private fun refreshAll() {
        renderStatus(WatchService.status)
        logView.text = WatchService.logText()
        renderNowPlaying(WatchService.nowPlaying)
        renderLike()
        refreshToggle()
    }

    /** Подсказка показывается, только если плеер явно сообщил, что лайк не поддерживает. */
    private fun renderLike() {
        // iOS не сообщает, стоит ли лайк, поэтому помним только, что отправили для этого трека
        likeBtn.text =
            if (likedTrack != null && likedTrack == WatchService.nowPlaying) "♥  Лайк отправлен" else "♥  Лайк"
        likeHint.visibility =
            if (WatchService.likeState == 0 && WatchService.nowPlaying.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun statusColor(s: String) = when {
        s.startsWith("Связь установлена") -> cOk
        s.startsWith("Остановлено") || s.contains("выключен") ||
            s.contains("отклонено") || s.contains("нет нужных") -> cBad
        else -> cWarn
    }

    private fun renderStatus(s: String) {
        val parts = s.split(" · ")
        statusMain.text = parts[0]
        statusInfo.text = parts.drop(1).joinToString("  ·  ")
        statusInfo.visibility = if (parts.size > 1) View.VISIBLE else View.GONE
        (dot.background as GradientDrawable).setColor(statusColor(s))
    }

    private fun refreshToggle() {
        val running = WatchService.instance != null
        toggleBtn.visibility = if (running) View.GONE else View.VISIBLE
        stopBtn.visibility = if (running) View.VISIBLE else View.GONE
        stopBtn.text = if (stopArmed) "Нажмите ещё раз — остановить" else "Остановить связь"
    }

    /** Строка от службы вида «Играет: исполнитель — трек» или пустая. */
    private fun renderNowPlaying(s: String) {
        if (s.isEmpty()) {
            npLabel.text = "МУЗЫКА  ›"
            npTitle.text = "Не играет"
            musicState.text = "Не играет"
            musicTitle.text = "Включите музыку на iPhone"
            playBtn.setImageResource(android.R.drawable.ic_media_play)
            return
        }
        val idx = s.indexOf(": ")
        val state = if (idx > 0) s.substring(0, idx) else ""
        val title = if (idx > 0) s.substring(idx + 2) else s
        npLabel.text = (if (state.isEmpty()) "МУЗЫКА" else state.uppercase()) + "  ›"
        npTitle.text = title
        musicState.text = state
        musicTitle.text = title
        playBtn.setImageResource(
            if (state == "Играет") android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    override fun onDestroy() {
        WatchService.listener = null
        WatchService.mediaListener = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ запуск и остановка службы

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
