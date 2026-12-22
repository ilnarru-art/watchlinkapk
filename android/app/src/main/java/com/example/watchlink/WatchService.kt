package com.example.watchlink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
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
        val ANCS_CP: UUID = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAA6C47") // Control Point
        val ANCS_DS: UUID = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB") // Data Source

        val UART: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val UART_WATCH_TO_PHONE: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
        val UART_PHONE_TO_WATCH: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val CH_FG = "watchlink_fg"
        private const val CH_IOS = "watchlink_ios"

        @Volatile var status: String = "Остановлено"
        @Volatile var instance: WatchService? = null
        var listener: ((String, String) -> Unit)? = null

        private val logLines = java.util.ArrayDeque<String>()

        fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }

        fun addLog(line: String) {
            synchronized(logLines) {
                logLines.addFirst(line)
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
    private var mtuPayload = 20
    private var phoneBattery = ""
    private var nsCount = 0   // событий от ANCS (Notification Source)
    private var dsCount = 0   // получено текстов уведомлений (Data Source)

    private val ops = java.util.LinkedList<() -> Boolean>()
    private var busy = false

    private val dsBuffer = ByteArrayOutputStream()
    private val uartIn = StringBuilder()
    private val uidCategory = HashMap<Int, Int>()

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
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopped = false
        startForeground(1, Notification.Builder(this, CH_FG)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("WatchLink")
            .setContentText("Связь с iPhone активна")
            .build())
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
            connect(ad.getRemoteDevice(addr), true)
        } else {
            startScan()
        }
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
                    stopScan()
                    prefs.edit().putString("addr", result.device.address).apply()
                    addLog("Найден iPhone ${result.device.address}")
                    connect(result.device, false)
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
        closeGatt()
        synchronized(ops) { ops.clear(); busy = false }
        ready = false
        gatt = device.connectGatt(this, auto, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun closeGatt() {
        ready = false
        discoveryStarted = false
        ancsRetried = false
        gatt?.let {
            try { it.disconnect() } catch (_: Exception) {}
            try { it.close() } catch (_: Exception) {}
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
            if (dev.address != prefs.getString("addr", null)) return
            when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                BluetoothDevice.BOND_BONDED -> {
                    addLog("Сопряжение выполнено")
                    handler.postDelayed({ closeGatt(); begin() }, 800)
                }
                BluetoothDevice.BOND_NONE -> updateStatus("Сопряжение отклонено")
            }
        }
    }

    // ---------------------------------------------------------------- GATT

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                updateStatus("Подключено, настраиваю…")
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
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                handler.post {
                    if (gatt === g) {
                        closeGatt()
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
            if (st != 0) addLog("Ошибка записи: $st")
            next()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value ?: return
            when (c.uuid) {
                ANCS_NS -> handler.post { onNotificationSource(v) }
                ANCS_DS -> handler.post { onDataSource(v) }
                UART_PHONE_TO_WATCH -> handler.post { onUart(v) }
            }
        }
    }

    private var discoveryStarted = false

    private var ancsRetried = false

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

    private fun enqueue(op: () -> Boolean) {
        synchronized(ops) {
            ops.add(op)
            if (!busy) next()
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
            val started = try { op() } catch (e: Exception) { false }
            if (!started) next()
        }
    }

    private fun onReady() {
        ready = true
        refreshStatus()
        addLog("Готово")
        batteryTick()
    }

    private fun refreshStatus() {
        updateStatus("Связь установлена" +
            (if (phoneBattery.isNotEmpty()) " · iPhone $phoneBattery%" else "") +
            " · ANCS: событий $nsCount, текстов $dsCount")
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
                requestAttributes(uid)
            }
            2 -> { // removed
                uidCategory.remove(uid)
                nm.cancel(uid)
            }
        }
    }

    /** Control Point: GetNotificationAttributes(0), UID, AppIdentifier, Title(64), Message(128). */
    private fun requestAttributes(uid: Int) {
        val g = gatt ?: return
        val cp = ancsService?.getCharacteristic(ANCS_CP) ?: return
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
            g.writeCharacteristic(cp)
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
