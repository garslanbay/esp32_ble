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
import android.content.pm.ServiceInfo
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
import androidx.core.app.ServiceCompat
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
    private val KEEP_CPU_AWAKE = false                    // DEĞİŞTİ: kalıcı WakeLock kapalı
    private val WATCHDOG_INTERVAL = 60_000L               // DEĞİŞTİ: 30 sn -> 60 sn
    private val NO_PACKET_RESTART_MS = 5 * 60_000L        // DEĞİŞTİ: 60 sn -> 5 dk
    private val MIN_PROCESS_INTERVAL = 2_000L             // YENİ: paket işleme sınırı
    private val UI_UPDATE_INTERVAL = 5_000L               // YENİ: UI güncelleme sınırı
    // Kullanıcı tanımlı alarm eşiği (Ayarlar ekranından değiştirilir)
    private val alarmThreshold: Double
        get() = AppPrefs.getAlarmThreshold(this)

private val ALARM_SNOOZE_MS = 5 * 60_000L      // 5 dk sonra tekrar alarm
private val ALARM_RESET_HYST = 1.0             // eşiğin 1 °C altına inince sıfırla
private val ALARM_TREND_RISE = 0.2             // YENİ: susturulan sıcaklığa göre yükselme eşiği (°C)
@Volatile private var alarmMutedUntil = 0L
@Volatile private var alarmMutedAtTemp: Double? = null   // YENİ: alarmın susturulduğu andaki sıcaklık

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
    @Volatile private var lastPacketTime = 0L
    @Volatile private var lastProcessTime = 0L            // YENİ
    @Volatile private var lastUiUpdate = 0L               // YENİ
    private var scanStartTime = 0L
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdogJob: Job? = null
    private var screenReceiver: BroadcastReceiver? = null
    private val scanMutex = Mutex()
    private var lastLoggedAddress = ""

    companion object {
        const val ACTION_STOP_ALARM = "com.example.esp32_ble.ACTION_STOP_ALARM"
        const val ACTION_RESET_ALARM = "com.example.esp32_ble.ACTION_RESET_ALARM"   // YENİ: alarm + erteleme sıfırla
        const val ACTION_SIMULATE = "com.example.esp32_ble.ACTION_SIMULATE"         // YENİ: sahte ölçüm
        const val EXTRA_TEMP = "EXTRA_TEMP"
        const val EXTRA_BATTERY_PCT = "EXTRA_BATTERY_PCT"
        const val EXTRA_BATTERY_MV = "EXTRA_BATTERY_MV"
        const val EXTRA_RSSI = "EXTRA_RSSI"
        private const val ALARM_NOTIFICATION_ID = 2

        private var batteryTextViewRef: WeakReference<TextView>? = null
        private var metaTextViewRef: WeakReference<TextView>? = null
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile private var lastBatteryPct: Int? = null
        @Volatile private var lastBatteryMv: Int? = null
        @Volatile private var lastRssi: Int? = null
        @Volatile private var lastSampleTime: String? = null

        fun attachBatteryTextView(textView: TextView) {
            batteryTextViewRef = WeakReference(textView)
            renderBatteryText()
        }

        fun detachBatteryTextView() {
            batteryTextViewRef?.clear()
            batteryTextViewRef = null
        }

        fun attachMetaTextView(textView: TextView) {
            metaTextViewRef = WeakReference(textView)
            renderMetaText()
        }

        fun detachMetaTextView() {
            metaTextViewRef?.clear()
            metaTextViewRef = null
        }

        // DB'den gelen son kaydı canlı meta satırına başlangıç değeri olarak besler
        fun updateLiveMeta(timestamp: String?, batteryPct: Int?, batteryMv: Int?) {
            timestamp?.let { lastSampleTime = it }
            batteryPct?.let { lastBatteryPct = it }
            batteryMv?.let { lastBatteryMv = it }
            renderMetaText()
        }

        private fun renderBatteryText() {
            if (batteryTextViewRef?.get() == null) return   // DEĞİŞTİ: view yoksa UI'a post etme
            val pctText = lastBatteryPct?.let { "%$it" } ?: "--%"
            val mvText = lastBatteryMv?.let { "$it mV" } ?: "-- mV"
            mainHandler.post {
                batteryTextViewRef?.get()?.text = "Pil: $pctText ($mvText)"
            }
        }

        private fun renderMetaText() {
            if (metaTextViewRef?.get() == null) return
            val timeText = lastSampleTime ?: "--:--:--"
            val pctText = lastBatteryPct?.let { "%$it" } ?: "--%"
            val mvText = lastBatteryMv?.let { "$it mV" } ?: "-- mV"
            val rssiText = lastRssi?.let { "$it dBm" } ?: "-- dBm"
            mainHandler.post {
                metaTextViewRef?.get()?.text =
                    "Saat: $timeText  |  Pil: $pctText ($mvText)  |  RSSI: $rssiText"
            }
        }
    }

    // YENİ: foreground service tipi ile başlatma
    private fun startFg(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, 1, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(1, notification)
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
            startFg(notification)                          // DEĞİŞTİ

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

        // DEĞİŞTİ: startForegroundService ile gelen her niyette önce foreground bildirimi şart
        try {
            val notification = createNotification()
            startFg(notification)                          // DEĞİŞTİ
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "startForeground HATA: ${e.message}", e)
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP_ALARM -> stopAlarm()
            ACTION_RESET_ALARM -> resetAlarmState()          // YENİ: alarm + erteleme sıfırla
            ACTION_SIMULATE -> handleSimulatedSample(intent) // YENİ: sahte ölçüm
        }

        if (KEEP_CPU_AWAKE && wakeLock?.isHeld != true) {
            wakeLock?.acquire()
            Log.d("MY_BLE_TAG", "WakeLock alındı (kalıcı)")
        }

        startBleScan()
        startWatchdog()

        return START_STICKY
    }

    private fun triggerAlarm(temp: Double) {
        if (alarmActive || alarmMutedForCurrentHighTemp) return
        alarmActive = true
        alarmMutedAtTemp = null
        Log.w("MY_BLE_TAG", "SICAKLIK ALARMI: $temp °C")

        try {                                              // YENİ: alarm için kısa WakeLock
            wakeLock?.acquire(10_000L)
        } catch (_: Exception) {
        }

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
        alarmMutedUntil = System.currentTimeMillis() + ALARM_SNOOZE_MS
        alarmMutedAtTemp = last_temp     // YENİ: yükselme eğilimi bu sıcaklığa göre ölçülür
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
        Log.i("MY_BLE_TAG", "Alarm durduruldu.")
    }

    // YENİ: alarmı durdurup erteleme (snooze) kilidini de kaldırır (simülasyon testleri için)
    private fun resetAlarmState() {
        stopAlarm()
        alarmMutedForCurrentHighTemp = false
        alarmMutedUntil = 0L
        alarmMutedAtTemp = null
        Log.i("MY_BLE_TAG", "Alarm durumu sıfırlandı (erteleme kilidi kaldırıldı).")
    }

    // YENİ: Simülasyon ekranından gelen sahte ölçümü gerçek veri akışına sokar
    private fun handleSimulatedSample(intent: Intent) {
        val temp = intent.getDoubleExtra(EXTRA_TEMP, Double.NaN)
        if (temp.isNaN()) {
            Log.w("MY_BLE_TAG", "Simülasyon: sıcaklık verisi yok, atlandı")
            return
        }
        val batteryPct = intent.getIntExtra(EXTRA_BATTERY_PCT, -1).takeIf { it in 0..100 }
        val batteryMv = intent.getIntExtra(EXTRA_BATTERY_MV, -1).takeIf { it in 1500..4500 }
        val rssi = intent.getIntExtra(EXTRA_RSSI, 0).takeIf { it != 0 }

        rssi?.let { lastRssi = it }
        Log.i(
            "MY_BLE_TAG",
            "SİMÜLASYON VERİSİ: $temp °C, pil=${batteryPct ?: "--"}% " +
                "(${batteryMv ?: "--"} mV) - DB'ye kaydedilmez"
        )
        handleSample(temp, batteryPct, batteryMv, simulated = true)
    }

    // YENİ: BLE paketlerinden ve simülasyondan gelen örnekleri ortak işler
    private fun handleSample(
        temp: Double,
        batteryPct: Int?,
        batteryMv: Int?,
        simulated: Boolean
    ) {
        if (temp < -40.0 || temp > 85.0) {
            Log.w("MY_BLE_TAG", "Geçersiz sıcaklık atlandı: $temp")
            return
        }

        val nowMs = System.currentTimeMillis()
        val threshold = alarmThreshold                 // kullanıcı tanımlı eşik

        batteryPct?.let { lastBatteryPct = it }
        batteryMv?.let { lastBatteryMv = it }

        last_temp = temp
        val saveDue = !simulated && nowMs - lastSaveTime >= SAVE_INTERVAL
        if (temp >= threshold) {
            if (alarmMutedForCurrentHighTemp && nowMs >= alarmMutedUntil) {
                alarmMutedForCurrentHighTemp = false      // erteleme süresi doldu
                alarmMutedAtTemp = null
            }
            // YENİ: susturulduğu sıcaklığa göre en az 0.2 °C yükselme varsa 5 dk ertelemeyi
            // beklemeden, gerçek veride bir sonraki DB kaydı anında alarmı tekrar çal
            val mutedAt = alarmMutedAtTemp
            if (alarmMutedForCurrentHighTemp &&
                (simulated || saveDue) &&
                mutedAt != null &&
                temp >= mutedAt + ALARM_TREND_RISE
            ) {
                Log.w(
                    "MY_BLE_TAG",
                    "SICAKLIK YÜKSELİYOR: $mutedAt °C -> $temp °C, erteleme beklemeden alarm tekrar çalınıyor"
                )
                alarmMutedForCurrentHighTemp = false
                alarmMutedUntil = 0L
                alarmMutedAtTemp = null
            }
            triggerAlarm(temp)
        } else if (temp < threshold - ALARM_RESET_HYST) {
            alarmMutedForCurrentHighTemp = false
            alarmMutedAtTemp = null
        }

        val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(nowMs))
        lastSampleTime = timeStr

        // DEĞİŞTİ: simülasyon verileri veritabanına kaydedilmez, gerçek veri SAVE_INTERVAL ile kaydedilir
        if (saveDue) {
            lastSaveTime = nowMs
            serviceScope.launch {
                try {
                    database.sensorDao().insert(
                        SensorData(
                            temperature = temp,
                            battery = batteryPct,
                            batteryMv = batteryMv,
                            timestamp = timeStr
                        )
                    )
                    Log.i("MY_BLE_TAG", "DB KAYIT: $temp °C, mV=$batteryMv, tarihSaat=$timeStr")
                } catch (e: Exception) {
                    Log.e("MY_BLE_TAG", "DB kayıt hatası: ${e.message}", e)
                }
            }
        }

        if (simulated) {                               // simülasyonda UI anında yenilensin
            lastUiUpdate = nowMs
            renderBatteryText()
            renderMetaText()
        }
    }

    private fun showAlarmFullScreenNotification(temp: Double) {
        val channelId = "ble_alarm_channel"
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val threshold = alarmThreshold                 // DEĞİŞTİ: sabit 38.0 yerine kullanıcı eşiği

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Yüksek Sıcaklık Alarmı",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = String.format(
                    Locale.getDefault(),
                    "%.1f °C üzeri sıcaklık alarmı",
                    threshold
                )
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
            .setContentText(
                String.format(Locale.getDefault(), "%.2f °C (Eşik: %.1f °C)", temp, threshold)
            )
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
                val msd = result.scanRecord?.getManufacturerSpecificData(0x0059)
                val hasNordicBeaconData = (msd?.size ?: 0) >= 20

                val deviceName = result.scanRecord?.deviceName ?: ""

                if (!hasNordicBeaconData &&
                    !deviceName.contains("Nordic_HTS") &&
                    result.device.address != targetDeviceAddress &&
                    result.scanRecord?.getManufacturerSpecificData(0xFFFF) == null
                ) {
                    return
                }

                val nowMs = System.currentTimeMillis()
                lastPacketTime = nowMs
                lastRssi = result.rssi

                // YENİ: paket işleme throttle
                if (nowMs - lastProcessTime < MIN_PROCESS_INTERVAL) return
                lastProcessTime = nowMs

                if (result.device.address != lastLoggedAddress) {
                    lastLoggedAddress = result.device.address
                    Log.i(
                        "MY_BLE_TAG",
                        "YENİ CİHAZ KABUL EDİLDİ: [${result.device.address}] ad='$deviceName' msd0059=${msd?.size}"
                    )
                }

                val scanRecord = result.scanRecord ?: return
                val bytes = scanRecord.bytes

                val manufacturerData: ByteArray? = scanRecord.getManufacturerSpecificData(0x0059)
                    ?: scanRecord.getManufacturerSpecificData(0xFFFF)

                var parsedTemp: Double? = null
                var parsedBatteryPct: Int? = null
                var parsedBatteryMv: Int? = null
                val uiDue = nowMs - lastUiUpdate >= UI_UPDATE_INTERVAL

                if (manufacturerData != null && manufacturerData.size >= 2) {
                    val rawLSB = manufacturerData[0].toInt() and 0xFF
                    val rawMSB = manufacturerData[1].toInt() and 0xFF
                    val rawSigned: Short = (((rawMSB shl 8) or rawLSB)).toShort()
                    parsedTemp = rawSigned.toDouble() / 100.0

                    if (manufacturerData.size >= 3) {
                        parsedBatteryPct = (manufacturerData[2].toInt() and 0xFF).coerceIn(0, 100)
                        lastBatteryPct = parsedBatteryPct
                    }

                    if (manufacturerData.size >= 5) {
                        val mvLsb = manufacturerData[3].toInt() and 0xFF
                        val mvMsb = manufacturerData[4].toInt() and 0xFF
                        val mvRaw = ((mvMsb shl 8) or mvLsb) and 0xFFFF
                        parsedBatteryMv = if (mvRaw in 1500..4500) mvRaw else null
                        parsedBatteryMv?.let { lastBatteryMv = it }
                    }

                } else if (bytes.size >= 27) {
                    val rawMSB = bytes[25].toInt() and 0xFF
                    val rawLSB = bytes[26].toInt() and 0xFF
                    val rawSigned: Short = (((rawMSB shl 8) or rawLSB)).toShort()
                    parsedTemp = rawSigned.toDouble() / 100.0
                }

                val temp: Double? = parsedTemp
                if (temp != null) {
                    // DEĞİŞTİ: doğrulama, alarm ve DB kaydı handleSample() içinde (simülasyonla ortak)
                    handleSample(temp, parsedBatteryPct, parsedBatteryMv, simulated = false)
                }

                if (uiDue) {                               // UI'ı seyrek güncelle (pil + RSSI)
                    lastUiUpdate = nowMs
                    renderBatteryText()
                    renderMetaText()
                }
            }

            override fun onScanFailed(errorCode: Int) {
                isScanning = false
                scanCallbackObj = null
                Log.e("MY_BLE_TAG", "Scan Hatası Kodu: $errorCode")
            }
        }

        // DEĞİŞTİ: her zaman filtreli (ekran kapalıyken taramanın sürmesi için), MAC yerine üretici verisi
        val scanFilters: List<ScanFilter> = buildFilters()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)   // DEĞİŞTİ
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        try {
            scanner.startScan(scanFilters, settings, scanCallback)
            scanCallbackObj = scanCallback
            isScanning = true
            val now = System.currentTimeMillis()
            scanStartTime = now
            lastPacketTime = now
            Log.d("MY_BLE_TAG", "BLE taraması BAŞLATILDI (Low power, üretici verisi filtresi)")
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

    // DEĞİŞTİ: buildMacFilter yerine
    private fun buildFilters(): List<ScanFilter> = listOf(
        ScanFilter.Builder().setManufacturerData(0x0059, byteArrayOf()).build(),
        ScanFilter.Builder().setManufacturerData(0xFFFF, byteArrayOf()).build()
    )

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
                    "HEARTBEAT: servis canlı, tarama=$isScanning, son paket $sincePacketSec sn önce"
                )

                // DEĞİŞTİ: filtresiz fallback kaldırıldı
                if (!isScanning) {
                    startBleScan()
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

    override fun onDestroy() {
        stopAlarm()
        try {
            scanCallbackObj?.let { bluetoothAdapter?.bluetoothLeScanner?.stopScan(it) }
        } catch (e: SecurityException) {
            Log.e("MY_BLE_TAG", "stopScan izin hatası: ${e.message}")
        }
        isScanning = false
        scanCallbackObj = null
        screenReceiver = null
        serviceScope.cancel()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        Log.d("MY_BLE_TAG", ">>> BleService onDestroy() <<<")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}