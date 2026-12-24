package com.example.watchlink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.graphics.drawable.Icon
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Часы = BLE-центр.
 *  - находят iPhone по ANCS-solicitation в рекламе, сопрягаются;
 *  - читают уведомления/звонки iOS через ANCS и показывают их как обычные уведомления Android;
 *  - обмениваются строками с приложением WatchLink на iPhone (UART-подобный сервис).
 */
class WatchService : Service() {

    companion object {
        val ANCS: UUID = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0")
        val ANCS_NS: UUID = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD") // Notification Source
        val ANCS_CP: UUID = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9") // Control Point
        val ANCS_DS: UUID = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB") // Data Source

        val UART: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val UART_WATCH_TO_PHONE: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
        val UART_PHONE_TO_WATCH: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Apple Media Service: управление музыкой на iPhone
        val AMS: UUID = UUID.fromString("89D3502B-0F36-433A-8EF4-C502AD55F8DC")
        val AMS_RC: UUID = UUID.fromString("9B3C81D8-57B1-4A8A-B8DF-0E56F7CA51C2") // Remote Command
        val AMS_EU: UUID = UUID.fromString("2F7CABCE-808D-411F-9A0C-BB92BA96C102") // Entity Update

        // Команды AMS
        const val CMD_PLAY_PAUSE = 2
        const val CMD_NEXT = 3
        const val CMD_PREV = 4
        const val CMD_VOL_UP = 5
        const val CMD_VOL_DOWN = 6
        const val CMD_LIKE = 11
        const val CMD_DISLIKE = 12

        private const val ACT_PREV = "com.example.watchlink.MEDIA_PREV"
        private const val ACT_PLAY = "com.example.watchlink.MEDIA_PLAY"
        private const val ACT_NEXT = "com.example.watchlink.MEDIA_NEXT"

        private const val CH_FG = "watchlink_fg"
        private const val CH_IOS = "watchlink_ios"

        @Volatile var status: String = "Остановлено"
        @Volatile var instance: WatchService? = null
        var listener: ((String, String) -> Unit)? = null

        @Volatile var nowPlaying: String = ""

        /** Поддерживает ли текущий плеер «лайк» через iOS: -1 неизвестно, 0 нет, 1 да. */
        @Volatile var likeState: Int = -1
        var mediaListener: ((String) -> Unit)? = null

        fun updateNowPlaying(s: String) {
            nowPlaying = s
            mediaListener?.invoke(s)
        }

        private val logLines = java.util.ArrayDeque<String>()

        fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }

        fun addLog(line: String) {
            synchronized(logLines) {
                logLines.addFirst(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + " " + line)
                while (logLines.size > 60) logLines.removeLast()
            }
            push()
        }

        fun updateStatus(s: String) {
            status = s
            push()
        }

        private fun push() {
            listener?.invoke(status, logText())
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var adapter: BluetoothAdapter? = null
    private var gatt: BluetoothGatt? = null
    private var ancsService: BluetoothGattService? = null
    private var toPhoneChar: BluetoothGattCharacteristic? = null
    private var scanning = false
    private var stopped = false
    private var ready = false
    private var linkUp = false      // соединение на уровне GATT установлено
    private var attemptId = 0       // номер попытки подключения (для таймеров)
    private var failStreak = 0      // сколько попыток подряд не дали соединения
    private var readyAt = 0L        // когда связь стала «Готово»
    private var quickDrops = 0      // сколько раз подряд связь рвалась сразу после настройки
    private var mtuPayload = 20
    private var phoneBattery = ""
    private var nsCount = 0   // событий от ANCS (Notification Source)
    private var dsCount = 0   // получено текстов уведомлений (Data Source)

    private val ops = java.util.LinkedList<() -> Boolean>()
    private var busy = false

    private val dsBuffer = ByteArrayOutputStream()
    private val uartIn = StringBuilder()
    private val uidCategory = HashMap<Int, Int>()
    private val pendingText = HashSet<Int>()

    private var amsRc: BluetoothGattCharacteristic? = null
    private var amsEu: BluetoothGattCharacteristic? = null
    private var trackArtist = ""
    private var trackTitle = ""
    private var playing = false

    private val prefs by lazy { getSharedPreferences("watchlink", Context.MODE_PRIVATE) }

    private val ancsLe: ByteArray by lazy {
        val bb = ByteBuffer.allocate(16)
        bb.putLong(ANCS.mostSignificantBits)
        bb.putLong(ANCS.leastSignificantBits)
        bb.array().reversedArray()
    }

    // ---------------------------------------------------------------- жизненный цикл

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH_FG, "Связь с iPhone", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(
            NotificationChannel(CH_IOS, "Уведомления iPhone", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
            })
        registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        val mediaFilter = IntentFilter()
        mediaFilter.addAction(ACT_PREV)
        mediaFilter.addAction(ACT_PLAY)
        mediaFilter.addAction(ACT_NEXT)
        registerReceiver(mediaReceiver, mediaFilter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopped = false
        addLog("Версия приложения: v9 (пара создаётся при подключении)")
        startForeground(1, fgNotification())
        adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        begin()
        return START_STICKY
    }

    override fun onDestroy() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        stopScan()
        closeGatt()
        try { unregisterReceiver(bondReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(mediaReceiver) } catch (_: Exception) {}
        instance = null
        updateStatus("Остановлено")
        super.onDestroy()
    }

    // ---------------------------------------------------------------- подключение

    private fun begin() {
        if (stopped) return
        val ad = adapter
        if (ad == null || !ad.isEnabled) {
            updateStatus("Bluetooth выключен")
            handler.postDelayed({ begin() }, 5000)
            return
        }
        val addr = prefs.getString("addr", null)
        if (addr != null) {
            updateStatus("Подключаюсь к iPhone…")
            val myAttempt = ++attemptId
            connect(ad.getRemoteDevice(addr), false)
            // iPhone периодически меняет свой Bluetooth-адрес, и сохранённый может устареть.
            // Если за 10 секунд связи нет — не ждём вечно, а ищем iPhone по рекламе заново.
            handler.postDelayed({
                if (!stopped && myAttempt == attemptId && !linkUp && !scanning) {
                    addLog("Сохранённый адрес не отвечает — ищу iPhone заново")
                    closeGatt("адрес не отвечает")
                    startScan()
                }
            }, 10_000)
        } else {
            startScan()
        }
    }

    /** Пара «сломана»: забываем её на часах. На iPhone её надо забыть вручную. */
    private fun resetPair(addr: String) {
        addLog("Связь рвётся сразу после настройки — сбрасываю пару на часах")
        try {
            val dev = adapter?.getRemoteDevice(addr)
            dev?.javaClass?.getMethod("removeBond")?.invoke(dev)
        } catch (_: Exception) {}
        prefs.edit().remove("addr").apply()
        updateStatus("Сброшена пара. На iPhone: Настройки → Bluetooth → WatchLink → Забыть, потом подтвердите пару")
        handler.postDelayed({ if (!stopped) begin() }, 8000)
    }

    /** Несколько неудач подряд — на дешёвых часах застревает Bluetooth: выключаем и включаем его сами. */
    private fun resetBluetooth() {
        failStreak = 0
        addLog("Перезапускаю Bluetooth на часах")
        updateStatus("Перезапускаю Bluetooth…")
        stopScan()
        closeGatt()
        try { adapter?.disable() } catch (_: Exception) {}
        handler.postDelayed({
            try { adapter?.enable() } catch (_: Exception) {}
            handler.postDelayed({ begin() }, 6000)
        }, 3000)
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            handler.postDelayed({ begin() }, 3000)
            return
        }
        if (scanning) return
        scanning = true
        scanCount = 0
        seenDevices.clear()
        updateStatus("Ищу iPhone… (откройте WatchLink на iPhone)")
        scanner.startScan(null, ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
        // Не сканируем бесконечно (это быстро садит батарею): через 40 с пауза и новая попытка
        val myAttempt = ++attemptId
        handler.postDelayed({
            if (!stopped && scanning && myAttempt == attemptId) {
                stopScan()
                updateStatus("iPhone не найден. Откройте WatchLink на iPhone — повторяю…")
                handler.postDelayed({ begin() }, 8000)
            }
        }, 40_000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
    }

    private var scanCount = 0
    private val seenDevices = HashSet<String>()

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            scanCount++
            val name = result.scanRecord?.deviceName ?: result.device.name
            if (seenDevices.size < 40 && seenDevices.add(result.device.address)) {
                addLog("Вижу: ${name ?: "без имени"} ${result.device.address}")
                updateStatus("Ищу iPhone… устройств рядом: ${seenDevices.size}")
            }
            if (isAncsSolicitation(result.scanRecord?.bytes) || name == "WatchLink") {
                handler.post {
                    // Реклама приходит много раз подряд — подключаемся только по первому результату,
                    // иначе второе подключение обрывает первое и всё заканчивается ошибкой 133.
                    if (!scanning) return@post
                    stopScan()
                    prefs.edit().putString("addr", result.device.address).apply()
                    addLog("Найден iPhone ${result.device.address}")
                    val myAttempt = ++attemptId
                    // небольшая пауза после остановки поиска — так надёжнее на этой прошивке
                    handler.postDelayed({
                        if (stopped || myAttempt != attemptId) return@postDelayed
                        // каждая вторая попытка — в режиме «ждать iPhone в фоне» (autoConnect):
                        // на некоторых часах прямое подключение к iPhone не проходит, а такое проходит
                        val auto = failStreak % 2 == 1
                        if (auto) addLog("Пробую режим ожидания (autoConnect)")
                        connect(result.device, auto)
                        // если за 20 секунд связи нет — не ждём системный таймаут, ищем заново
                        handler.postDelayed({
                            if (!stopped && myAttempt == attemptId && !linkUp && !scanning) {
                                failStreak++
                                addLog("Нет соединения за 20 с — ищу заново ($failStreak)")
                                closeGatt("нет соединения")
                                if (failStreak >= 4) resetBluetooth() else startScan()
                            }
                        }, 20_000)
                    }, 400)
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            addLog("Ошибка сканирования: $errorCode")
            handler.postDelayed({ begin() }, 5000)
        }
    }

    /** В рекламе iPhone есть AD-тип 0x15 (List of 128-bit Service Solicitation UUIDs) с UUID ANCS. */
    private fun isAncsSolicitation(rec: ByteArray?): Boolean {
        if (rec == null) return false
        var i = 0
        while (i < rec.size - 1) {
            val len = rec[i].toInt() and 0xff
            if (len == 0) break
            val type = rec[i + 1].toInt() and 0xff
            if (type == 0x15) {
                var p = i + 2
                while (p + 16 <= i + 1 + len && p + 16 <= rec.size) {
                    if (rec.copyOfRange(p, p + 16).contentEquals(ancsLe)) return true
                    p += 16
                }
            }
            i += len + 1
        }
        return false
    }

    private fun connect(device: BluetoothDevice, auto: Boolean) {
        closeGatt("новое подключение")
        synchronized(ops) { ops.clear(); busy = false }
        ready = false
        // Новое подключение — не раньше чем через ~1,2 с после закрытия старого: иначе Bluetooth
        // «склеивает» их, и связь через секунду рвётся с кодом 22.
        val token = ++connectToken
        val wait = (1200 - (System.currentTimeMillis() - lastCloseAt)).coerceIn(0L, 1200L)
        handler.postDelayed({
            if (stopped || token != connectToken) return@postDelayed
            gatt = device.connectGatt(this, auto, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }, wait)
    }

    private var connectToken = 0
    private var lastCloseAt = 0L

    private fun closeGatt(why: String = "") {
        if (why.isNotEmpty() && gatt != null) addLog("Закрываю связь: $why")
        ready = false
        discoveryStarted = false
        ancsRetried = false
        cpRetried = false
        linkUp = false
        amsRc = null
        amsEu = null
        connectToken++ // отменяет отложенное подключение, если оно ещё не началось
        gatt?.let { old ->
            try { old.disconnect() } catch (_: Exception) {}
            // close() сразу после disconnect() оставляет связь «в подвешенном состоянии» — закрываем чуть позже
            handler.postDelayed({ try { old.close() } catch (_: Exception) {} }, 700)
            lastCloseAt = System.currentTimeMillis()
        }
        gatt = null
        ancsService = null
        toPhoneChar = null
    }

    fun forgetAndRescan() {
        handler.post {
            val addr = prefs.getString("addr", null)
            stopScan()
            closeGatt()
            if (addr != null) {
                try {
                    val dev = adapter?.getRemoteDevice(addr)
                    dev?.javaClass?.getMethod("removeBond")?.invoke(dev)
                } catch (_: Exception) {}
            }
            prefs.edit().remove("addr").apply()
            addLog("iPhone забыт")
            begin()
        }
    }

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            // iPhone меняет адрес, а после сопряжения система сообщает «настоящий» адрес — узнаём наш iPhone
            // и по сохранённому адресу, и по текущему соединению, и по имени
            val mine = dev.address == prefs.getString("addr", null) ||
                dev.address == gatt?.device?.address || dev.name == "WatchLink"
            addLog("Пара: ${bondText(state)} ${dev.address}" + (if (mine) "" else " (другое устройство)"))
            if (!mine) return
            when (state) {
                BluetoothDevice.BOND_BONDED -> {
                    addLog("Сопряжение выполнено")
                    // после сопряжения запоминаем постоянный адрес iPhone — он не меняется
                    prefs.edit().putString("addr", dev.address).apply()
                    handler.postDelayed({ closeGatt("после сопряжения"); begin() }, 800)
                }
                BluetoothDevice.BOND_NONE -> updateStatus("Сопряжение отклонено")
            }
        }
    }

    private fun bondText(st: Int) = when (st) {
        BluetoothDevice.BOND_BONDED -> "готова"
        BluetoothDevice.BOND_BONDING -> "создаётся"
        BluetoothDevice.BOND_NONE -> "нет"
        else -> "?"
    }

    // ---------------------------------------------------------------- GATT

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            addLog(if (newState == BluetoothProfile.STATE_CONNECTED) "Соединение: статус $st"
                   else "Разрыв: статус $st (8=таймаут, 19=iPhone, 22=часы, 133=ошибка)")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                handler.post { if (gatt === g) { linkUp = true; failStreak = 0 } }
                updateStatus("Подключено, настраиваю…")
                val bs = g.device.bondState
                handler.post { if (gatt === g) addLog("Пара: ${bondText(bs)}") }
                if (bs == BluetoothDevice.BOND_NONE) {
                    // Пары нет — создаём её сами, не дожидаясь ошибки доступа. На iPhone появится окно «Сопрячь».
                    handler.postDelayed({
                        if (gatt === g) {
                            updateStatus("Подтвердите сопряжение на iPhone (кнопка «Сопрячь»)")
                            addLog("Создаю пару — подтвердите на iPhone")
                            g.device.createBond()
                        }
                    }, 500)
                    // если пара так и не создалась — всё равно пробуем читать службы
                    handler.postDelayed({
                        if (gatt === g && !discoveryStarted) startDiscovery(g)
                    }, 20_000)
                } else {
                    handler.postDelayed({
                        if (gatt === g) {
                            discoveryStarted = false
                            if (g.requestMtu(185)) {
                                // некоторые прошивки не отвечают на requestMtu — не ждём вечно
                                handler.postDelayed({ startDiscovery(g) }, 2500)
                            } else {
                                startDiscovery(g)
                            }
                        }
                    }, 600)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                handler.post {
                    if (gatt === g) {
                        linkUp = false
                        // Связь рвётся почти сразу после настройки — признак «сломанной пары»
                        // (одна сторона забыла ключи). Два раза подряд — сбрасываем пару на часах.
                        if (readyAt > 0) {
                            if (System.currentTimeMillis() - readyAt < 10_000) quickDrops++ else quickDrops = 0
                        }
                        readyAt = 0
                        val addrNow = g.device.address
                        closeGatt()
                        if (quickDrops >= 2) {
                            quickDrops = 0
                            resetPair(addrNow)
                            return@post
                        }
                        updateStatus("Связь потеряна, переподключаюсь…")
                        if (!stopped) handler.postDelayed({ begin() }, 3000)
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, st: Int) {
            mtuPayload = (mtu - 3).coerceAtLeast(20)
            handler.post { startDiscovery(g) }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            synchronized(ops) { ops.clear(); busy = false }
            val ancs = g.getService(ANCS)
            val uart = g.getService(UART)
            ancsService = ancs
            toPhoneChar = uart?.getCharacteristic(UART_WATCH_TO_PHONE)
            addLog("ANCS: ${if (ancs != null) "есть" else "нет"}, UART: ${if (uart != null) "есть" else "нет"}, bond=${g.device.bondState}")

            // Сопряжены, но ANCS не виден — скорее всего, устаревший кэш сервисов: повторяем один раз
            if (ancs == null && g.device.bondState == BluetoothDevice.BOND_BONDED && !ancsRetried) {
                ancsRetried = true
                discoveryStarted = false
                handler.postDelayed({ startDiscovery(g) }, 500)
                return
            }

            if (ancs != null) {
                addLog("ANCS хар-ки: " + ancs.characteristics.joinToString(" ") {
                    it.uuid.toString().take(4) + "@" + it.instanceId
                })
                if (ancs.getCharacteristic(ANCS_CP) == null) {
                    // 1) возможно, неполный кэш: читаем службы заново
                    if (!cpRetried) {
                        cpRetried = true
                        discoveryStarted = false
                        handler.postDelayed({ startDiscovery(g) }, 500)
                        return
                    }
                    // 2) один раз полностью переподключаемся
                    if (cpReconnects < 1) {
                        cpReconnects++
                        addLog("Нет Control Point — переподключаюсь")
                        handler.post {
                            closeGatt("нет Control Point")
                            handler.postDelayed({ begin() }, 1500)
                        }
                        return
                    }
                    // 3) запасной путь: вычисляем канал вручную
                    attachFakeCp(ancs)
                    cpInfo = "CP: вручную"
                } else {
                    cpInfo = "CP: есть"
                }
            }

            if (ancs == null && g.device.bondState == BluetoothDevice.BOND_NONE) {
                updateStatus("Подтвердите сопряжение на iPhone и на часах")
                g.device.createBond()
                return
            }
            if (ancs == null && uart == null) {
                updateStatus("На iPhone нет нужных сервисов")
                return
            }

            ancs?.getCharacteristic(ANCS_DS)?.let { subscribe(g, it) }
            ancs?.getCharacteristic(ANCS_NS)?.let { subscribe(g, it) }
            uart?.getCharacteristic(UART_PHONE_TO_WATCH)?.let { subscribe(g, it) }

            // Управление музыкой (AMS): подписка на изменения трека и состояния плеера
            val ams = g.getService(AMS)
            amsRc = ams?.getCharacteristic(AMS_RC)
            amsEu = ams?.getCharacteristic(AMS_EU)
            addLog("AMS (музыка): ${if (ams != null) "есть" else "нет"}")
            amsRc?.let { subscribe(g, it) } // список поддерживаемых плеером команд
            amsEu?.let { eu ->
                subscribe(g, eu)
                enqueue { // трек: исполнитель(0), альбом(1), название(2)
                    eu.value = byteArrayOf(2, 0, 1, 2)
                    eu.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    g.writeCharacteristic(eu)
                }
                enqueue { // плеер: состояние воспроизведения(1)
                    eu.value = byteArrayOf(0, 1)
                    eu.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    g.writeCharacteristic(eu)
                }
            }

            enqueue {
                handler.post { onReady() }
                false
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) {
            if (st == 5 || st == 15) { // недостаточно аутентификации/шифрования
                synchronized(ops) { ops.clear(); busy = false }
                if (g.device.bondState == BluetoothDevice.BOND_NONE) {
                    updateStatus("Подтвердите сопряжение на iPhone и на часах")
                    g.device.createBond()
                }
                return
            }
            addLog("Подписка ${d.characteristic.uuid.toString().take(8)}: $st")
            next()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            if (st != 0) addLog("Ошибка записи: $st" +
                (if (c.uuid == AMS_RC) " (плеер не принял команду)" else ""))
            else if (c.uuid == ANCS_CP) addLog("Запрос текста принят iPhone")
            next()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value ?: return
            when (c.uuid) {
                ANCS_NS -> handler.post { onNotificationSource(v) }
                ANCS_DS -> handler.post {
                    addLog("ANCS: пришли данные ${v.size} байт")
                    onDataSource(v)
                }
                AMS_EU -> handler.post { onAmsUpdate(v) }
                AMS_RC -> handler.post { onAmsCommands(v) }
                UART_PHONE_TO_WATCH -> handler.post { onUart(v) }
            }
        }
    }

    private var discoveryStarted = false

    private var ancsRetried = false
    private var cpRetried = false
    private var cpReconnects = 0
    private var cpInfo = ""

    /** Сбрасывает кэш сервисов Android: ANCS появляется у iPhone только после сопряжения. */
    private fun refreshCache(g: BluetoothGatt) {
        try { g.javaClass.getMethod("refresh").invoke(g) } catch (e: Exception) {}
    }

    private fun startDiscovery(g: BluetoothGatt) {
        if (gatt !== g || discoveryStarted) return
        discoveryStarted = true
        addLog("Ищу сервисы iPhone…")
        refreshCache(g)
        if (!g.discoverServices()) addLog("discoverServices отклонён")
    }

    private fun subscribe(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        enqueue {
            g.setCharacteristicNotification(c, true)
            val d = c.getDescriptor(CCCD) ?: return@enqueue false
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(d)
        }
    }

    private var lastOpTime = 0L

    private fun enqueue(op: () -> Boolean) {
        synchronized(ops) {
            ops.add(op)
            // страховка: если предыдущая операция «зависла» без ответа дольше 4 с — идём дальше
            if (!busy || System.currentTimeMillis() - lastOpTime > 4000) next()
        }
    }

    private fun next() {
        synchronized(ops) {
            val op = ops.poll()
            if (op == null) {
                busy = false
                return
            }
            busy = true
            lastOpTime = System.currentTimeMillis()
            val started = try { op() } catch (e: Exception) { false }
            if (!started) next()
        }
    }

    private fun onReady() {
        ready = true
        readyAt = System.currentTimeMillis()
        refreshStatus()
        addLog("Готово")
        batteryTick()
    }

    private fun refreshStatus() {
        updateStatus("Связь установлена" +
            (if (phoneBattery.isNotEmpty()) " · iPhone $phoneBattery%" else "") +
            " · ANCS: событий $nsCount, текстов $dsCount" +
            (if (cpInfo.isNotEmpty()) " · $cpInfo" else ""))
    }

    private fun batteryTick() {
        if (!ready || stopped) return
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (pct in 0..100) sendLine("BAT:$pct")
        handler.postDelayed({ batteryTick() }, 60_000)
    }

    // ---------------------------------------------------------------- канал «часы ↔ приложение на iPhone»

    fun sendLine(text: String) {
        val g = gatt
        val c = toPhoneChar
        if (g == null || c == null || !ready) {
            addLog("Нет связи с iPhone")
            return
        }
        val bytes = (text + "\n").toByteArray(Charsets.UTF_8)
        var off = 0
        while (off < bytes.size) {
            val chunk = bytes.copyOfRange(off, minOf(off + mtuPayload, bytes.size))
            off += chunk.size
            enqueue {
                c.value = chunk
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                g.writeCharacteristic(c)
            }
        }
        if (!text.startsWith("BAT:")) addLog("→ $text")
    }

    private fun onUart(v: ByteArray) {
        uartIn.append(String(v, Charsets.UTF_8))
        while (true) {
            val idx = uartIn.indexOf("\n")
            if (idx < 0) break
            val line = uartIn.substring(0, idx).trim()
            uartIn.delete(0, idx + 1)
            if (line.isEmpty()) continue
            if (!line.startsWith("BAT:")) addLog("← $line")
            when {
                line.startsWith("MSG:") -> postNotification(1, "Сообщение с iPhone", line.substring(4), "")
                line.startsWith("BAT:") -> { phoneBattery = line.substring(4); refreshStatus() }
            }
        }
    }

    // ---------------------------------------------------------------- ANCS

    /** Notification Source: EventID, EventFlags, CategoryID, CategoryCount, UID (LE, 4 байта). */
    private fun onNotificationSource(v: ByteArray) {
        if (v.size < 8) return
        val event = v[0].toInt() and 0xff
        val flags = v[1].toInt() and 0xff
        val category = v[2].toInt() and 0xff
        val uid = le32(v, 4)
        addLog("ANCS: событие=$event флаги=$flags тип=$category")
        nsCount++
        refreshStatus()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        when (event) {
            0 -> { // added
                if (flags and 0x04 != 0) return // уже существовавшие до подключения не показываем
                uidCategory[uid] = category
                pendingText.add(uid)
                requestAttributes(uid)
                // запасной вариант: если iPhone не прислал текст, показываем хотя бы факт уведомления
                handler.postDelayed({
                    if (pendingText.remove(uid)) {
                        addLog("Текст не пришёл за 3 с — показываю без него")
                        postNotification(uid, "Уведомление iPhone", categoryName(category), "")
                    }
                }, 3000)
            }
            2 -> { // removed
                uidCategory.remove(uid)
                nm.cancel(uid)
            }
        }
    }

    /** Control Point: GetNotificationAttributes(0), UID, AppIdentifier, Title(64), Message(128). */
    private fun categoryName(c: Int): String = when (c) {
        1 -> "Входящий звонок"
        2 -> "Пропущенный звонок"
        3 -> "Голосовая почта"
        4 -> "Сообщение (соцсети)"
        5 -> "Календарь"
        6 -> "Почта"
        7 -> "Новости"
        8 -> "Здоровье"
        9 -> "Бизнес"
        10 -> "Геолокация"
        11 -> "Развлечения"
        else -> "Уведомление"
    }

    /**
     * В службе ANCS порядок по спецификации Apple: Notification Source (v), его дескриптор (v+1),
     * Control Point (объявление v+2, значение v+3), Data Source (v+5). Если стек часов не показал
     * Control Point, создаём его сами по номеру v+3 и добавляем в службу.
     */
    private fun attachFakeCp(ancs: BluetoothGattService) {
        val ns = ancs.getCharacteristic(ANCS_NS)
        val ds = ancs.getCharacteristic(ANCS_DS)
        if (ns == null || ds == null) {
            addLog("ANCS: нет NS/DS — Control Point не вычислить")
            return
        }
        val handle = ns.instanceId + 3
        try {
            val fake = BluetoothGattCharacteristic(
                ANCS_CP,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE)
            val m = BluetoothGattCharacteristic::class.java.getDeclaredMethod(
                "setInstanceId", Int::class.javaPrimitiveType)
            m.isAccessible = true
            m.invoke(fake, handle)
            ancs.addCharacteristic(fake)
            addLog("CP вычислен: handle=$handle (NS=${ns.instanceId}, DS=${ds.instanceId})")
        } catch (e: Exception) {
            addLog("Не вышло создать CP: ${e.javaClass.simpleName}")
        }
    }

    /** Ищет характеристику по всем службам: не зависит от сохранённой ссылки на службу. */
    private fun findChar(g: BluetoothGatt?, uuid: UUID): BluetoothGattCharacteristic? {
        if (g == null) return null
        for (s in g.services) {
            val c = s.getCharacteristic(uuid)
            if (c != null) return c
        }
        return null
    }

    private fun requestAttributes(uid: Int, attempt: Int = 1) {
        val g = gatt
        val cp = findChar(g, ANCS_CP)
        if (g == null || cp == null) {
            addLog("Нет ANCS Control Point (gatt=${g != null}, служба=${ancsService != null})")
            return
        }
        val cmd = byteArrayOf(
            0,
            (uid and 0xff).toByte(), ((uid shr 8) and 0xff).toByte(),
            ((uid shr 16) and 0xff).toByte(), ((uid shr 24) and 0xff).toByte(),
            0,
            1, 0x40, 0,
            3, 0x80.toByte(), 0
        )
        enqueue {
            cp.value = cmd
            cp.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            val ok = g.writeCharacteristic(cp)
            if (!ok) {
                handler.post {
                    addLog("Запись запроса не стартовала (попытка $attempt)")
                    if (attempt < 3) handler.postDelayed({ requestAttributes(uid, attempt + 1) }, 400)
                }
            }
            ok
        }
    }

    /** Data Source: 0, UID(4), затем атрибуты: ID(1), длина(2, LE), данные. Может приходить кусками. */
    private fun onDataSource(v: ByteArray) {
        dsBuffer.write(v, 0, v.size)
        val buf = dsBuffer.toByteArray()
        if (buf.size > 4000 || (buf.isNotEmpty() && buf[0].toInt() != 0)) {
            dsBuffer.reset()
            return
        }
        if (buf.size < 5) return
        val uid = le32(buf, 1)
        var pos = 5
        val attrs = HashMap<Int, String>()
        while (attrs.size < 3) {
            if (pos + 3 > buf.size) return
            val id = buf[pos].toInt() and 0xff
            val len = (buf[pos + 1].toInt() and 0xff) or ((buf[pos + 2].toInt() and 0xff) shl 8)
            if (pos + 3 + len > buf.size) return
            attrs[id] = String(buf, pos + 3, len, Charsets.UTF_8)
            pos += 3 + len
        }
        dsBuffer.reset()

        pendingText.remove(uid)
        dsCount++
        refreshStatus()
        val isCall = uidCategory[uid] == 1 // CategoryIDIncomingCall
        val title = (attrs[1] ?: "").let { if (isCall) "📞 $it" else it }
        postNotification(uid, title.ifEmpty { "iPhone" }, attrs[3] ?: "", attrs[0] ?: "")
        addLog("iOS: ${attrs[0]} — ${attrs[1]}")
    }

    private fun postNotification(id: Int, title: String, text: String, app: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val n = Notification.Builder(this, CH_IOS)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSubText(app)
            .setAutoCancel(true)
            .build()
        nm.notify(id, n)
    }

    // ---------------------------------------------------------------- музыка (AMS)

    /** Команда плееру iPhone: CMD_PLAY_PAUSE, CMD_NEXT, CMD_PREV, CMD_VOL_UP, CMD_VOL_DOWN. */
    fun mediaCommand(cmd: Int) {
        val g = gatt
        val rc = amsRc
        if (g == null || rc == null || !ready) {
            addLog("Музыка: нет связи или у iPhone нет AMS")
            return
        }
        enqueue {
            rc.value = byteArrayOf(cmd.toByte())
            rc.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            g.writeCharacteristic(rc)
        }
        addLog("Музыка: команда $cmd")
    }

    /** Remote Command (notify): перечень команд, которые плеер поддерживает прямо сейчас. */
    private fun onAmsCommands(v: ByteArray) {
        val cmds = v.map { it.toInt() and 0xff }
        likeState = if (cmds.contains(CMD_LIKE)) 1 else 0
        addLog("Музыка: плеер поддерживает команды " + cmds.joinToString(","))
        mediaListener?.invoke(nowPlaying) // обновить экран
    }

    /** Entity Update: [сущность, атрибут, флаги, значение…]. Сущность 0 — плеер, 2 — трек. */
    private fun onAmsUpdate(v: ByteArray) {
        if (v.size < 3) return
        val entity = v[0].toInt() and 0xff
        val attr = v[1].toInt() and 0xff
        val value = String(v, 3, v.size - 3, Charsets.UTF_8)
        if (entity == 2) {
            if (attr == 0) trackArtist = value
            if (attr == 2) trackTitle = value
        } else if (entity == 0 && attr == 1) {
            playing = value.substringBefore(",") == "1" // "состояние,скорость,позиция"
        }
        val title = if (trackArtist.isNotEmpty() && trackTitle.isNotEmpty()) "$trackArtist — $trackTitle" else trackTitle
        updateNowPlaying(if (title.isEmpty()) "" else (if (playing) "Играет: " else "Пауза: ") + title)
        if (!stopped) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(1, fgNotification())
        }
    }

    private val mediaReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACT_PREV -> mediaCommand(CMD_PREV)
                ACT_PLAY -> mediaCommand(CMD_PLAY_PAUSE)
                ACT_NEXT -> mediaCommand(CMD_NEXT)
            }
        }
    }

    /** Постоянное уведомление службы: заодно кнопки управления музыкой. */
    private fun fgNotification(): Notification {
        fun action(name: String, label: String, icon: Int, code: Int): Notification.Action {
            val pi = PendingIntent.getBroadcast(
                this, code, Intent(name).setPackage(packageName), PendingIntent.FLAG_UPDATE_CURRENT)
            return Notification.Action.Builder(Icon.createWithResource(this, icon), label, pi).build()
        }
        val text = if (nowPlaying.isNotEmpty()) nowPlaying else "Связь с iPhone активна"
        return Notification.Builder(this, CH_FG)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("WatchLink")
            .setContentText(text)
            .addAction(action(ACT_PREV, "Пред", android.R.drawable.ic_media_previous, 1))
            .addAction(action(ACT_PLAY, if (playing) "Пауза" else "Пуск", android.R.drawable.ic_media_play, 2))
            .addAction(action(ACT_NEXT, "След", android.R.drawable.ic_media_next, 3))
            .build()
    }

    /** Проверка: показывает ли прошивка часов обычные уведомления Android. */
    fun testNotification() {
        postNotification(999, "Тест WatchLink", "Если вы это видите, часы показывают уведомления", "test")
        addLog("Тестовое уведомление отправлено")
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or
            ((b[o + 1].toInt() and 0xff) shl 8) or
            ((b[o + 2].toInt() and 0xff) shl 16) or
            ((b[o + 3].toInt() and 0xff) shl 24)
}
