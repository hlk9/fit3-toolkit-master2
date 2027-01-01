package dev.fit3.koreader

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class KoReaderBridgeService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val httpExecutor = Executors.newSingleThreadExecutor()
    private val parser = BleProtocol.FrameParser()
    private val directScanner = BleProtocol.DirectCommandScanner()
    private val scanning = AtomicBoolean(false)

    @Volatile
    private var lastAutoScanMs: Long = 0L
    @Volatile
    private var autoScanMisses: Int = 0
    @Volatile
    private var stopping = false

    private var gatt: BluetoothGatt? = null
    private var targetAddress: String = ""
    private var reconnectAttempt = 0
    private var receiverRegistered = false
    private var wakeLock: PowerManager.WakeLock? = null

    private val reconnectRunnable = Runnable {
        if (!stopping && targetAddress.isNotBlank()) {
            val passive = reconnectAttempt >= PASSIVE_AUTOCONNECT_AFTER
            connectToWatch(targetAddress, autoConnect = passive)
        }
    }

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    handler.removeCallbacks(reconnectRunnable)
                    closeGatt()
                    parser.reset()
                    directScanner.reset()
                    BridgeState.setBleStatus("Bluetooth đang tắt (chờ bật lại)", false)
                    BridgeState.log("Bluetooth tắt — tạm dừng kết nối lại")
                    updateNotification("Bluetooth tắt, đang chờ bật lại")
                    KoReaderTileService.requestRefresh(this@KoReaderBridgeService)
                }
                BluetoothAdapter.STATE_ON -> {
                    if (!stopping && targetAddress.isNotBlank()) {
                        reconnectAttempt = 0
                        BridgeState.log("Bluetooth bật lại — kết nối Fit3")
                        connectToWatch(targetAddress, autoConnect = false)
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        registerBtStateReceiver()
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fit3koreader:cmd")?.apply {
            setReferenceCounted(false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBridge()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val cfg = AppPrefs.load(this)
                val addr = intent?.getStringExtra(EXTRA_ADDRESS)?.takeIf { it.isNotBlank() } ?: cfg.deviceAddress
                if (addr.isBlank()) {
                    BridgeState.log("Chưa chọn Galaxy Fit3")
                    stopSelf()
                    return START_NOT_STICKY
                }
                stopping = false
                targetAddress = addr
                reconnectAttempt = 0
                autoScanMisses = 0
                startAsForeground("Đang kết nối Fit3 ($addr)...")
                BridgeState.setServiceRunning(true)
                BridgeState.setBleStatus("Đang kết nối...", false)
                BridgeState.log("Bắt đầu dịch vụ cho $addr")
                KoReaderTileService.requestRefresh(this)
                connectToWatch(addr, autoConnect = false)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterBtStateReceiver()
        stopBridge()
        releaseWakeLock()
        httpExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun acquireWakeLock(timeoutMs: Long) {
        try {
            wakeLock?.acquire(timeoutMs)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) wl.release()
        } catch (_: Exception) {
        }
    }

    private fun registerBtStateReceiver() {
        if (receiverRegistered) return
        try {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            ContextCompat.registerReceiver(this, btStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterBtStateReceiver() {
        if (!receiverRegistered) return
        try {
            unregisterReceiver(btStateReceiver)
        } catch (_: Exception) {
        }
        receiverRegistered = false
    }

    private fun stopBridge() {
        stopping = true
        handler.removeCallbacks(reconnectRunnable)
        closeGatt()
        parser.reset()
        directScanner.reset()
        BridgeState.setServiceRunning(false)
        BridgeState.setBleStatus("Đã dừng", false)
        BridgeState.log("Đã dừng dịch vụ")
        KoReaderTileService.requestRefresh(this)
    }

    private fun startAsForeground(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, KoReaderBridgeService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Fit3 KOReader")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng", stopIntent)
            .build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(CHANNEL_ID, "Kết nối Fit3 KOReader", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    @SuppressLint("MissingPermission")
    private fun connectToWatch(address: String, autoConnect: Boolean) {
        closeGatt()
        parser.reset()
        directScanner.reset()
        val adapter: BluetoothAdapter? = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            BridgeState.setBleStatus("Bluetooth đang tắt (chờ bật lại)", false)
            BridgeState.log("Bluetooth đang tắt — chờ ACTION_STATE_CHANGED")
            KoReaderTileService.requestRefresh(this)
            return
        }
        try {
            val device: BluetoothDevice = adapter.getRemoteDevice(address)
            if (autoConnect) {
                BridgeState.setBleStatus("Đang chờ Fit3 (tiết kiệm pin)...", false)
                BridgeState.log("Chuyển sang autoConnect thụ động để tiết kiệm pin")
            } else {
                BridgeState.setBleStatus("Đang kết nối BLE...", false)
            }
            gatt = device.connectGatt(this, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            BridgeState.setBleStatus("Thiếu quyền Bluetooth", false)
            BridgeState.log("Lỗi quyền BLE: ${e.message}")
            stopSelf()
        } catch (e: IllegalArgumentException) {
            BridgeState.setBleStatus("Địa chỉ MAC không hợp lệ", false)
            BridgeState.log("Địa chỉ MAC sai: $address")
            stopSelf()
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        val old = gatt
        gatt = null
        if (old != null) {
            try {
                old.disconnect()
            } catch (_: Exception) {
            }
            try {
                old.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun scheduleReconnect() {
        if (stopping) return
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            // Do not poll while Bluetooth is off; btStateReceiver will resume when it turns ON.
            BridgeState.setBleStatus("Bluetooth đang tắt (chờ bật lại)", false)
            KoReaderTileService.requestRefresh(this)
            return
        }

        val delay = if (reconnectAttempt < PASSIVE_AUTOCONNECT_AFTER) {
            RECONNECT_DELAYS_MS[reconnectAttempt.coerceAtMost(RECONNECT_DELAYS_MS.lastIndex)]
        } else {
            // Wait passively via autoConnect=true (with a small gap if an active link just dropped).
            PASSIVE_RETRY_DELAY_MS
        }
        reconnectAttempt++
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delay)
        if (reconnectAttempt <= PASSIVE_AUTOCONNECT_AFTER) {
            BridgeState.log("Thử kết nối lại sau ${delay / 1000}s...")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (stopping) {
                gatt.close()
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                reconnectAttempt = 0
                BridgeState.setBleStatus("Đã kết nối, đang tìm service...", false)
                BridgeState.log("BLE đã kết nối (status=0), đang discoverServices")
                updateNotification("Đã kết nối BLE, đang dò service...")
                // Note: do NOT request MTU and do NOT write to the watch TX characteristic (docs/ble.md).
                try {
                    gatt.discoverServices()
                } catch (e: SecurityException) {
                    BridgeState.log("discoverServices lỗi quyền: ${e.message}")
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                BridgeState.setBleStatus("Mất kết nối (status=$status)", false)
                BridgeState.log("BLE ngắt kết nối (status=$status)")
                updateNotification("Mất kết nối Fit3, đang chờ...")
                KoReaderTileService.requestRefresh(this@KoReaderBridgeService)
                closeGatt()
                scheduleReconnect()
            } else if (status != BluetoothGatt.GATT_SUCCESS) {
                BridgeState.setBleStatus("Lỗi kết nối ($status)", false)
                BridgeState.log("BLE connection error status=$status state=$newState")
                KoReaderTileService.requestRefresh(this@KoReaderBridgeService)
                closeGatt()
                scheduleReconnect()
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (stopping) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                BridgeState.setBleStatus("Lỗi dò service ($status)", false)
                BridgeState.log("onServicesDiscovered lỗi status=$status")
                closeGatt()
                scheduleReconnect()
                return
            }
            val service = gatt.getService(BleProtocol.SERVICE_UUID)
            val notifyChar = service?.getCharacteristic(BleProtocol.NOTIFY_CHAR_UUID)
            if (service == null || notifyChar == null) {
                BridgeState.setBleStatus("Không thấy service Fit3 (0x1A1A)", false)
                BridgeState.log("Không tìm thấy service 0x1A1A hoặc notify characteristic")
                closeGatt()
                scheduleReconnect()
                return
            }
            try {
                val props = notifyChar.properties
                val hasNotify = (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                val hasIndicate = (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                if (BridgeState.state.value.rawLogEnabled) {
                    val descs = notifyChar.descriptors.joinToString(",") { it.uuid.toString().take(8) }
                    BridgeState.log("Char props=0x${props.toString(16)} (N=$hasNotify,I=$hasIndicate) descs=[$descs]")
                }

                val ok = gatt.setCharacteristicNotification(notifyChar, true)
                val cccd = notifyChar.getDescriptor(BleProtocol.CCCD_UUID)
                if (!ok || cccd == null) {
                    BridgeState.setBleStatus("Không bật được notify", false)
                    BridgeState.log("setCharacteristicNotification=$ok, cccd=${cccd != null}")
                    closeGatt()
                    scheduleReconnect()
                    return
                }
                val cccdValue = if (hasNotify || !hasIndicate) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                }
                enableCccd(gatt, cccd, cccdValue)
            } catch (e: SecurityException) {
                BridgeState.log("Lỗi quyền khi đăng ký notify: ${e.message}")
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != BleProtocol.CCCD_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                BridgeState.setBleStatus("Đang lắng nghe Fit3", true)
                BridgeState.log("Đã bật notify (read-only) thành công")
                updateNotification("Đang lắng nghe lệnh từ Fit3")
                KoReaderTileService.requestRefresh(this@KoReaderBridgeService)
            } else {
                BridgeState.setBleStatus("Lỗi bật notify ($status)", false)
                BridgeState.log("onDescriptorWrite lỗi status=$status")
                scheduleReconnect()
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            if (characteristic.uuid != BleProtocol.NOTIFY_CHAR_UUID) return
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            handleNotifyBytes(value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (characteristic.uuid != BleProtocol.NOTIFY_CHAR_UUID) return
            handleNotifyBytes(value)
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableCccd(gatt: BluetoothGatt, cccd: BluetoothGattDescriptor, value: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val res = gatt.writeDescriptor(cccd, value)
            if (res != BluetoothGatt.GATT_SUCCESS) {
                BridgeState.log("writeDescriptor(API33) trả về $res")
                scheduleReconnect()
            }
        } else {
            @Suppress("DEPRECATION")
            cccd.value = value
            @Suppress("DEPRECATION")
            val ok = gatt.writeDescriptor(cccd)
            if (!ok) {
                BridgeState.log("writeDescriptor trả về false")
                scheduleReconnect()
            }
        }
    }

    private fun handleNotifyBytes(chunk: ByteArray) {
        val rawLog = BridgeState.state.value.rawLogEnabled
        // Battery saver: avoid hex formatting, SimpleDateFormat, and StateFlow churn for unrelated Wearable traffic.
        if (rawLog) {
            val hexShort = BleProtocol.toHex(chunk, 36)
            BridgeState.recordRx("${chunk.size}B: $hexShort")
            BridgeState.log("RX(${chunk.size}B): $hexShort")
        }

        val now = System.currentTimeMillis()
        val frames = parser.feed(chunk, now)
        var matchedByFrame = false
        for (body in frames) {
            if (rawLog || BridgeState.hasUiObservers()) {
                BridgeState.recordFrame()
            }
            val cmd = BleProtocol.extractReplyCommand(body)
            if (cmd == null) {
                if (rawLog) {
                    BridgeState.log("Frame bỏ qua: ${BleProtocol.describeBody(body)}")
                }
                continue
            }
            matchedByFrame = true
            handleCommand(cmd, "Fit3")
        }

        if (matchedByFrame) {
            directScanner.reset()
        } else {
            val fallbackCmds = directScanner.feed(chunk, now)
            for (cmd in fallbackCmds) {
                if (rawLog) {
                    BridgeState.log("Fallback bắt được $cmd (frame parser lệch)")
                }
                handleCommand(cmd, "Fit3-raw")
            }
        }
    }

    private fun handleCommand(cmd: String, source: String) {
        BridgeState.recordCommand(cmd)
        when (cmd) {
            BleProtocol.CMD_NEXT -> dispatchAction(isLight = false, isNext = true, source = source)
            BleProtocol.CMD_PREV -> dispatchAction(isLight = false, isNext = false, source = source)
            BleProtocol.CMD_LIGHT -> dispatchAction(isLight = true, isNext = false, source = source)
            else -> BridgeState.log("Lệnh lạ từ Fit3: $cmd")
        }
    }

    private fun autoScanCooldownMs(): Long = when (autoScanMisses) {
        0 -> 60_000L
        1 -> 120_000L
        else -> 300_000L
    }

    private fun dispatchAction(isLight: Boolean, isNext: Boolean, source: String) {
        val cfg = AppPrefs.load(this)
        val url = urlFor(cfg, isLight, isNext)
        val label = when {
            isLight -> "Đèn nền (Toggle)"
            isNext -> "Trang sau (+1)"
            else -> "Trang trước (-1)"
        }
        httpExecutor.execute {
            if (stopping) return@execute
            // Hold a short timed wake lock only while dispatching this command so Doze cannot stall the HTTP call.
            acquireWakeLock(COMMAND_WAKELOCK_MS)
            try {
                val res = KoReaderClient.sendGet(url)
                if (res.ok) {
                    autoScanMisses = 0
                } else if (res.code == -1 && !stopping) {
                    val now = System.currentTimeMillis()
                    val cooldown = autoScanCooldownMs()
                    if (now - lastAutoScanMs >= cooldown && scanning.compareAndSet(false, true)) {
                        lastAutoScanMs = now
                        try {
                            // Skip LAN scanning completely when there is no local Wi-Fi / hotspot subnet.
                            if (KoReaderDiscovery.getLocalSubnets(this).isEmpty()) {
                                autoScanMisses++
                                BridgeState.log("Không có mạng Wi-Fi/Hotspot nội bộ — bỏ qua tự dò IP.")
                            } else {
                                acquireWakeLock(SCAN_WAKELOCK_MS)
                                BridgeState.log("Không tới được ${cfg.host}:${cfg.port}, đang tự dò IP mới...")
                                val scan = KoReaderDiscovery.discover(
                                    context = this,
                                    port = cfg.port,
                                    excludeIp = cfg.host,
                                    stopAtFirstStrong = true,
                                    isCancelled = { stopping },
                                )
                                val match = scan.found.firstOrNull()
                                if (match != null && !stopping) {
                                    autoScanMisses = 0
                                    AppPrefs.saveServer(this, match.ip, cfg.port, cfg.nextPath, cfg.prevPath, cfg.lightPath)
                                    BridgeState.setDiscoveredHost(match.ip)
                                    BridgeState.log("Tự tìm thấy KOReader: ${match.ip}:${cfg.port}")
                                    val updatedCfg = AppPrefs.load(this)
                                    val retryUrl = urlFor(updatedCfg, isLight, isNext)
                                    val retryRes = KoReaderClient.sendGet(retryUrl)
                                    BridgeState.recordHttp(retryRes)
                                    BridgeState.log("[$source-retry] $label → ${retryRes.message} ($retryUrl)")
                                    return@execute
                                } else if (!stopping) {
                                    autoScanMisses++
                                    BridgeState.log(scan.error ?: "Không tìm thấy KOReader trên cổng ${cfg.port} (thử lại sau ${autoScanCooldownMs() / 1000}s)")
                                }
                            }
                        } finally {
                            scanning.set(false)
                        }
                    }
                }
                BridgeState.recordHttp(res)
                BridgeState.log("[$source] $label → ${res.message} ($url)")
            } finally {
                releaseWakeLock()
            }
        }
    }

    private fun urlFor(cfg: KoReaderConfig, isLight: Boolean, isNext: Boolean): String = when {
        isLight -> cfg.lightUrl()
        isNext -> cfg.nextUrl()
        else -> cfg.prevUrl()
    }

    companion object {
        private val RECONNECT_DELAYS_MS = longArrayOf(2_000L, 5_000L, 15_000L)
        private const val PASSIVE_AUTOCONNECT_AFTER = 3
        private const val PASSIVE_RETRY_DELAY_MS = 15_000L
        private const val COMMAND_WAKELOCK_MS = 5_000L
        private const val SCAN_WAKELOCK_MS = 15_000L

        private const val CHANNEL_ID = "fit3_koreader_channel"
        private const val NOTIF_ID = 1001
        const val ACTION_START = "dev.fit3.koreader.START"
        const val ACTION_STOP = "dev.fit3.koreader.STOP"
        const val EXTRA_ADDRESS = "address"

        fun start(context: Context, address: String) {
            val intent = Intent(context, KoReaderBridgeService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ADDRESS, address)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, KoReaderBridgeService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
