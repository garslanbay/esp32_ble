package com.example.esp32_ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class BleService : Service() {
    private val targetDeviceAddress = "E6:7C:75:5F:5D:C1"
    private val USE_MAC_FILTER = true
    private val SCAN_WINDOW_MS = 15_000L
    private val SCAN_PAUSE_MS = 45_000L
    private val WAKELOCK_TIMEOUT_MS = 16_000L
    private val WATCHDOG_INTERVAL = 30_000L
    private val FILTER_FALLBACK_MS = 45_000L
    private val NO_PACKET_RESTART_MS = 90_000L
    private val ALARM_THRESHOLD = 30.0

    var last_temp = 0.0
    private lateinit var database: AppDatabase
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var lastSaveTime = 0L
    private val SAVE_INTERVAL = 60000L

    private var wakeLock: PowerManager.WakeLock? = null
    private var ringtone: Ringtone? = null
    @Volatile private var alarmActive = false
    @Volatile private var alarmMutedForCurrentHighTemp = false

    private var scanCallbackObj: ScanCallback? = null
    @Volatile private var isScanning = false
    @Volatile private var filterEnabled = USE_MAC_FILTER
    @Volatile private var gotPacketWithFilter = false
    @Volatile private var lastPacketTime = 0L
    private var scanStartTime = 0L
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdogJob: Job? = null
    private var dutyCycleJob: Job? = null
    private var screenReceiver: BroadcastReceiver? = null
    private val scanMutex = Mutex()
    private val seenAddresses = HashSet<String>()
    private var lastLoggedAddress = ""

    companion object {
        const val ACTION_STOP_ALARM = "com.example.esp32_ble.ACTION_STOP_ALARM"
        const val EXTRA_TEMP = "EXTRA_TEMP"
        private const val ALARM_NOTIFICATION_ID = 2

        private var batteryTextViewRef: WeakReference<TextView>? = null
        private val mainHandler = Handler(Looper.getMainLooper())

        private var lastBatteryPct: Int? = null
        private var lastBatteryMv: Int? = null

        fun attachBatteryTextView(textView: TextView) {
            batteryTextViewRef = WeakReference(textView)
            renderBatteryText()
        }

        fun detachBatteryTextView() {
            batteryTextViewRef?.clear()
            batteryTextViewRef = null
        }

        private fun renderBatteryText() {
            val pctText = lastBatteryPct?.let { "%$it" } ?: "--%"
            val mvText = lastBatteryMv?.let { "$it mV" } ?: "-- mV"
            mainHandler.post {
                batteryTextViewRef?.get()?.text = "Pil: $pctText ($mvText)"
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.d("MY_BLE_TAG", ">>> BleService onCreate() TETİKLENDİ <<<")

        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ESP32:WakeLock").apply {
                setReferenceCounted(false)
            }
            database = AppDatabase.getDatabase(this)

            val notification = createNotification()
            startForeground(1, notification)

            val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            bluetoothAdapter = bluetoothManager.adapter

            if (bluetoothAdapter == null) {
                Log.e("MY_BLE_TAG", "HATA: Cihazda Bluetooth adaptörü bulunamadı!")
            } else if (!bluetoothAdapter!!.isEnabled) {
                Log.w("MY_BLE_TAG", "UYARI: Bluetooth kapalı! Taramalar çalışmayabilir.")
            }
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "onCreate sırasında HATA oluştu: ${e.message}", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d("MY_BLE_TAG", ">>> BleService onStartCommand() TETİKLENDİ <<<")

        if (intent?.action == ACTION_STOP_ALARM) {
            stopAlarm()
            return START_STICKY
        }

        try {
            val notification = createNotification()
            startForeground(1, notification)
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "startForeground HATA: ${e.message}", e)
            stopSelf()
            return START_NOT_STICKY
        }

        startDutyCycle()
        startWatchdog()

        return START_STICKY
    }

    private fun acquireShortWakeLock(durationMs: Long = WAKELOCK_TIMEOUT_MS) {
        try {
            wakeLock?.acquire(durationMs)
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "WakeLock acquire HATA: ${e.message}")
        }
    }

    private fun releaseWakeLockIfHeld() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "WakeLock release HATA: ${e.message}")
        }
    }

    private fun startDutyCycle() {
        if (dutyCycleJob?.isActive == true) return
        dutyCycleJob = serviceScope.launch {
            while (isActive) {
                acquireShortWakeLock(WAKELOCK_TIMEOUT_MS)
                startBleScan()
                delay(SCAN_WINDOW_MS)
                stopBleScanLocked()
                if (!alarmActive) {
                    releaseWakeLockIfHeld()
                }
                delay(SCAN_PAUSE_MS)
            }
        }
    }

    private fun triggerAlarm(temp: Double) {
        if (alarmActive || alarmMutedForCurrentHighTemp) return
        alarmActive = true
        acquireShortWakeLock(60_000L)
        Log.w("MY_BLE_TAG", "SICAKLIK ALARMI: $temp °C")

        showAlarmFullScreenNotification(temp)

        try {
            val alarmIntent = Intent(this, AlarmActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(EXTRA_TEMP, temp)
            }
            startActivity(alarmIntent)
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "AlarmActivity doğrudan açılamadı: ${e.message}")
        }

        try {
            val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ringtone = RingtoneManager.getRingtone(applicationContext, alarmUri)?.apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    isLooping = true
                }
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                play()
            }
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "Alarm sesi başlatılamadı: ${e.message}")
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 700, 400), 0))
            } else {
                @Suppress("DEPRECATION")
                val vib = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                @Suppress("DEPRECATION")
                vib.vibrate(longArrayOf(0, 700, 400), 0)
            }
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "Titreşim hatası: ${e.message}")
        }
    }

    private fun stopAlarm() {
        alarmActive = false
        alarmMutedForCurrentHighTemp = true

        try {
            ringtone?.stop()
        } catch (_: Exception) {
        }
        ringtone = null

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.cancel()
            } else {
                @Suppress("DEPRECATION")
                val vib = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                @Suppress("DEPRECATION")
                vib.cancel()
            }
        } catch (_: Exception) {
        }

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(ALARM_NOTIFICATION_ID)
        if (!isScanning) {
            releaseWakeLockIfHeld()
        }
        Log.i("MY_BLE_TAG", "Alarm durduruldu.")
    }

    private fun showAlarmFullScreenNotification(temp: Double) {
        val channelId = "ble_alarm_channel"
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Yüksek Sıcaklık Alarmı",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "38.0 °C üzeri sıcaklık alarmı"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            manager.createNotificationChannel(channel)
        }

        val alarmIntent = Intent(this, AlarmActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            putExtra(EXTRA_TEMP, temp)
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            this,
            200,
            alarmIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, BleService::class.java).apply {
            action = ACTION_STOP_ALARM
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            201,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("YÜKSEK SICAKLIK ALARMI")
            .setContentText(String.format(Locale.getDefault(), "%.2f °C", temp))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .addAction(android.R.drawable.ic_lock_silent_mode, "Alarmı Sustur", stopPendingIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .build()

        manager.notify(ALARM_NOTIFICATION_ID, notification)
    }

    private fun startBleScan() {
        if (isScanning) {
            Log.d("MY_BLE_TAG", "Tarama zaten aktif, tekrar başlatılmadı")
            return
        }

        if (bluetoothAdapter?.isEnabled != true) {
            Log.w("MY_BLE_TAG", "Bluetooth kapalı veya hazır değil")
            return
        }

        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            Log.e("MY_BLE_TAG", "BluetoothLeScanner alınamadı!")
            return
        }

        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val deviceName = result.scanRecord?.deviceName ?: try {
                    result.device.name
                } catch (_: SecurityException) {
                    null
                } ?: ""

                val msd = result.scanRecord?.getManufacturerSpecificData(0x0059)
                val hasNordicBeaconData = (msd?.size ?: 0) >= 20

                if (!filterEnabled && seenAddresses.size < 60 && seenAddresses.add(result.device.address)) {
                    Log.d(
                        "MY_BLE_TAG",
                        "TARAMA: [${result.device.address}] ad='$deviceName' RSSI=${result.rssi} msd0059=${msd?.size}"
                    )
                }

                if (!hasNordicBeaconData &&
                    !deviceName.contains("Nordic_HTS") &&
                    result.device.address != targetDeviceAddress
                ) {
                    return
                }

                if (result.device.address != lastLoggedAddress) {
                    lastLoggedAddress = result.device.address
                    Log.i(
                        "MY_BLE_TAG",
                        "YENİ CİHAZ KABUL EDİLDİ: [${result.device.address}] ad='$deviceName' msd0059=${msd?.size}"
                    )
                }

                lastPacketTime = System.currentTimeMillis()
                if (filterEnabled) gotPacketWithFilter = true

                val scanRecord = result.scanRecord ?: return
                val bytes = scanRecord.bytes

                val manufacturerData: ByteArray? = scanRecord.getManufacturerSpecificData(0x0059)
                    ?: scanRecord.getManufacturerSpecificData(0xFFFF)

                var parsedTemp: Double? = null
                var parsedBatteryPct: Int? = null
                var parsedBatteryMv: Int? = null

                if (manufacturerData != null && manufacturerData.size >= 2) {
                    val rawLSB = manufacturerData[0].toInt() and 0xFF
                    val rawMSB = manufacturerData[1].toInt() and 0xFF
                    val rawSigned: Short = (((rawMSB shl 8) or rawLSB)).toShort()
                    parsedTemp = rawSigned.toDouble() / 100.0

                    if (manufacturerData.size >= 3) {
                        parsedBatteryPct = (manufacturerData[2].toInt() and 0xFF).coerceIn(0, 100)
                        lastBatteryPct = parsedBatteryPct
                        renderBatteryText()
                    }

                    if (manufacturerData.size >= 5) {
                        val mvLsb = manufacturerData[3].toInt() and 0xFF
                        val mvMsb = manufacturerData[4].toInt() and 0xFF
                        val mvRaw = ((mvMsb shl 8) or mvLsb) and 0xFFFF
                        parsedBatteryMv = if (mvRaw in 1500..4500) mvRaw else null
                        parsedBatteryMv?.let {
                            lastBatteryMv = it
                            renderBatteryText()
                        }
                    }
                } else if (bytes.size >= 27) {
                    val rawMSB = bytes[25].toInt() and 0xFF
                    val rawLSB = bytes[26].toInt() and 0xFF
                    val rawSigned: Short = (((rawMSB shl 8) or rawLSB)).toShort()
                    parsedTemp = rawSigned.toDouble() / 100.0
                }

                val temp: Double? = parsedTemp
                if (temp != null && temp >= -40.0 && temp <= 85.0) {
                    last_temp = temp
                    if (temp >= ALARM_THRESHOLD) {
                        triggerAlarm(temp)
                    } else {
                        alarmMutedForCurrentHighTemp = false
                    }

                    val currentTime = System.currentTimeMillis()
                    if (currentTime - lastSaveTime < SAVE_INTERVAL) return
                    lastSaveTime = currentTime

                    val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

                    serviceScope.launch {
                        try {
                            database.sensorDao().insert(
                                SensorData(temperature = temp, battery = parsedBatteryPct, timestamp = timeStr)
                            )
                            Log.i("MY_BLE_TAG", "DB KAYIT: $temp °C, mV=$parsedBatteryMv, tarihSaat=$timeStr")
                        } catch (e: Exception) {
                            Log.e("MY_BLE_TAG", "DB kayıt hatası: ${e.message}", e)
                        }
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                isScanning = false
                scanCallbackObj = null
                Log.e("MY_BLE_TAG", "Scan Hatası Kodu: $errorCode")
            }
        }

        val scanFilters: List<ScanFilter>? = if (filterEnabled) {
            listOf(buildMacFilter())
        } else {
            null
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        try {
            scanner.startScan(scanFilters, settings, scanCallback)
            scanCallbackObj = scanCallback
            isScanning = true
            val now = System.currentTimeMillis()
            scanStartTime = now
            if (lastPacketTime == 0L) lastPacketTime = now
            Log.d("MY_BLE_TAG", "BLE taraması BAŞLATILDI (15s pencere, Balanced, MAC filtresi: $filterEnabled)")
        } catch (e: SecurityException) {
            isScanning = false
            scanCallbackObj = null
            Log.e("MY_BLE_TAG", "İzin Eksik: ${e.message}")
        } catch (e: Exception) {
            isScanning = false
            scanCallbackObj = null
            Log.e("MY_BLE_TAG", "startScan HATA: ${e.message}", e)
        }
    }

    private fun buildMacFilter(): ScanFilter {
        return ScanFilter.Builder()
            .setDeviceAddress(targetDeviceAddress)
            .build()
    }

    private suspend fun stopBleScanLocked() {
        scanMutex.withLock {
            try {
                scanCallbackObj?.let { bluetoothAdapter?.bluetoothLeScanner?.stopScan(it) }
            } catch (e: Exception) {
                Log.e("MY_BLE_TAG", "stopScan HATA: ${e.message}")
            } finally {
                scanCallbackObj = null
                isScanning = false
            }
        }
    }

    private suspend fun restartBleScan() {
        stopBleScanLocked()
        delay(500)
        acquireShortWakeLock(WAKELOCK_TIMEOUT_MS)
        startBleScan()
    }

    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = serviceScope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL)
                val now = System.currentTimeMillis()
                val sincePacketSec = (now - lastPacketTime) / 1000
                Log.d(
                    "MY_BLE_TAG",
                    "HEARTBEAT: servis canlı, tarama=$isScanning, MAC filtresi=$filterEnabled, son paket $sincePacketSec sn önce"
                )

                if (filterEnabled && !gotPacketWithFilter && (now - scanStartTime) > FILTER_FALLBACK_MS) {
                    filterEnabled = false
                    restartBleScan()
                } else if (lastPacketTime > 0L && (now - lastPacketTime) > NO_PACKET_RESTART_MS) {
                    restartBleScan()
                }
            }
        }
    }

    private fun createNotification(): Notification {
        val channelId = "ble_service_channel"
        val channelName = "Bluetooth Takip Servisi"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                channelName,
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }

        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Sıcaklık Takibi Aktif")
            .setContentText("Cihazdan veri bekleniyor...")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopAlarm()
        dutyCycleJob?.cancel()
        try {
            scanCallbackObj?.let { bluetoothAdapter?.bluetoothLeScanner?.stopScan(it) }
        } catch (e: SecurityException) {
            Log.e("MY_BLE_TAG", "stopScan izin hatası: ${e.message}")
        }
        isScanning = false
        scanCallbackObj = null
        screenReceiver = null
        serviceScope.cancel()
        releaseWakeLockIfHeld()
        Log.d("MY_BLE_TAG", ">>> BleService onDestroy() <<<")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
