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
import android.media.MediaPlayer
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
    // nRF Connect'ten doğrulanan gerçek nRF51822 adresi (büyük harf olmalı)
    private val targetDeviceAddress = "E6:7C:75:5F:5D:C1"
    private val USE_MAC_FILTER = true
    private val KEEP_CPU_AWAKE = true
    private val WATCHDOG_INTERVAL = 30_000L
    private val FILTER_FALLBACK_MS = 45_000L
    private val NO_PACKET_RESTART_MS = 60_000L

    private val ALERT_THRESHOLD = 38.0
    private var alarmMediaPlayer: MediaPlayer? = null
    private var alarmVibrator: Vibrator? = null
    @Volatile private var isAlarmActive = false
    var last_temp = 0.0
    private lateinit var database: AppDatabase
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var lastSaveTime = 0L
    private val SAVE_INTERVAL = 60000L

    private var wakeLock: PowerManager.WakeLock? = null

    private var scanCallbackObj: ScanCallback? = null
    @Volatile private var isScanning = false
    @Volatile private var filterEnabled = USE_MAC_FILTER
    @Volatile private var gotPacketWithFilter = false
    @Volatile private var lastPacketTime = 0L
    private var scanStartTime = 0L
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdogJob: Job? = null
    private var screenReceiver: BroadcastReceiver? = null
    private val scanMutex = Mutex()
    private val seenAddresses = HashSet<String>()
    private var lastLoggedAddress = ""

    companion object {
        const val ACTION_STOP_ALARM = "com.example.esp32_ble.ACTION_STOP_ALARM"

        private var batteryTextViewRef: WeakReference<TextView>? = null
        private var batteryMvTextViewRef: WeakReference<TextView>? = null
        private val mainHandler = Handler(Looper.getMainLooper())

        fun attachBatteryTextView(textView: TextView) {
            batteryTextViewRef = WeakReference(textView)
        }

        fun detachBatteryTextView() {
            batteryTextViewRef?.clear()
            batteryTextViewRef = null
        }

        fun attachBatteryMvTextView(textView: TextView) {
            batteryMvTextViewRef = WeakReference(textView)
        }

        fun detachBatteryMvTextView() {
            batteryMvTextViewRef?.clear()
            batteryMvTextViewRef = null
        }
    }

    private fun showBatteryInTextView(parsedBatteryPct: Int) {
        mainHandler.post {
            batteryTextViewRef?.get()?.text = "pil = $parsedBatteryPct%"
        }
    }

    private fun showBatteryMvInTextView(parsedBatteryMv: Int) {
        mainHandler.post {
            batteryMvTextViewRef?.get()?.text = "$parsedBatteryMv mV"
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

        try {
            val notification = createNotification()
            startForeground(1, notification)
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "startForeground HATA: ${e.message}", e)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP_ALARM) {
            stopAlarm()
            return START_STICKY
        }

        if (KEEP_CPU_AWAKE && wakeLock?.isHeld != true) {
            wakeLock?.acquire()
            Log.d("MY_BLE_TAG", "WakeLock alındı (kalıcı)")
        }

        startBleScan()
        startWatchdog()

        return START_STICKY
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

                val currentTime = System.currentTimeMillis()
                if (currentTime - lastSaveTime < SAVE_INTERVAL) return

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
                        showBatteryInTextView(parsedBatteryPct)
                    }

                    if (manufacturerData.size >= 5) {
                        val mvLsb = manufacturerData[3].toInt() and 0xFF
                        val mvMsb = manufacturerData[4].toInt() and 0xFF
                        val mvRaw = ((mvMsb shl 8) or mvLsb) and 0xFFFF
                        parsedBatteryMv = if (mvRaw in 1500..4500) mvRaw else null
                        parsedBatteryMv?.let { showBatteryMvInTextView(it) }
                    }
                } else if (bytes.size >= 27) {
                    val rawMSB = bytes[25].toInt() and 0xFF
                    val rawLSB = bytes[26].toInt() and 0xFF
                    val rawSigned: Short = (((rawMSB shl 8) or rawLSB)).toShort()
                    parsedTemp = rawSigned.toDouble() / 100.0
                }

                val temp: Double? = parsedTemp
                if (temp != null && temp >= -40.0 && temp <= 85.0) {
                    lastSaveTime = currentTime
                    last_temp = temp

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

                    if (temp > ALERT_THRESHOLD) {
                        triggerAlert(temp)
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
            lastPacketTime = now
            Log.d("MY_BLE_TAG", "BLE taraması BAŞLATILDI (Balanced, MAC filtresi: $filterEnabled)")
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

    private suspend fun restartBleScan() {
        scanMutex.withLock {
            Log.w("MY_BLE_TAG", "Tarama yeniden başlatılıyor")
            try {
                scanCallbackObj?.let { bluetoothAdapter?.bluetoothLeScanner?.stopScan(it) }
            } catch (e: Exception) {
                Log.e("MY_BLE_TAG", "stopScan HATA: ${e.message}")
            } finally {
                scanCallbackObj = null
                isScanning = false
            }
            delay(500)
            startBleScan()
        }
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

                if (!isScanning) {
                    startBleScan()
                } else if (filterEnabled && !gotPacketWithFilter && (now - scanStartTime) > FILTER_FALLBACK_MS) {
                    filterEnabled = false
                    restartBleScan()
                } else if ((now - lastPacketTime) > NO_PACKET_RESTART_MS) {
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

    private fun triggerAlert(temp: Double) {
        if (isAlarmActive) return
        isAlarmActive = true

        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Vibrator::class.java)
        }
        alarmVibrator = vibrator
        val pattern = longArrayOf(0, 700, 500)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(pattern, 0)
        }

        try {
            val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            stopAlarmMediaOnly()
            alarmMediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(applicationContext, alarmUri)
                isLooping = true
                prepare()
                start()
            }
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "Sürekli alarm sesi başlatılamadı: ${e.message}", e)
        }

        showHighTempNotification(temp)
    }

    private fun stopAlarmMediaOnly() {
        try {
            alarmMediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            alarmMediaPlayer?.release()
        } catch (_: Exception) {
        }
        alarmMediaPlayer = null
    }

    fun stopAlarm() {
        isAlarmActive = false
        stopAlarmMediaOnly()
        try {
            alarmVibrator?.cancel()
        } catch (_: Exception) {
        }
        alarmVibrator = null
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(2)
    }

    private fun showHighTempNotification(temp: Double) {
        val channelId = "ble_temp_alarm_channel"
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Yüksek Sıcaklık Alarmı",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Sıcaklık 38°C üzerine çıktığında uyarır"
                enableVibration(true)
            }
            manager.createNotificationChannel(channel)
        }

        val fullScreenIntent = Intent(this, AlarmActivity::class.java).apply {
            putExtra("EXTRA_TEMP", temp)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            this, 102, fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("YÜKSEK SICAKLIK ALARMI!")
            .setContentText(String.format(Locale.getDefault(), "Sıcaklık %.2f °C (Eşik: 38.0 °C)", temp))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setContentIntent(fullScreenPendingIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .build()

        manager.notify(2, notification)
    }

    override fun onDestroy() {
        try {
            scanCallbackObj?.let { bluetoothAdapter?.bluetoothLeScanner?.stopScan(it) }
        } catch (e: SecurityException) {
            Log.e("MY_BLE_TAG", "stopScan izin hatası: ${e.message}")
        }
        isScanning = false
        scanCallbackObj = null
        screenReceiver = null
        stopAlarm()
        serviceScope.cancel()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        Log.d("MY_BLE_TAG", ">>> BleService onDestroy() <<<")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
