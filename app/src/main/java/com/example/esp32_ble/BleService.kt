package com.example.esp32_ble

import android.app.*
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.*
import android.os.*
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.*

class BleService : Service() {
    // nRF Connect'ten doğrulanan gerçek nRF51822 adresi (büyük harf olmalı)
    private val targetDeviceAddress = "CD:68:9D:8F:3E:5B"
    private val USE_MAC_FILTER = true      // ekran kapalıyken tarama için filtre şart
    private val KEEP_CPU_AWAKE = true      // servis boyunca CPU'yu uyutma (pil tüketir)
    private val WATCHDOG_INTERVAL = 30_000L
    private val FILTER_FALLBACK_MS = 45_000L   // filtreyle hiç paket gelmezse filtresiz moda dön
    private val NO_PACKET_RESTART_MS = 60_000L // bu süre paket gelmezse taramayı yeniden başlat

    private val ALERT_THRESHOLD = 30.0
    private var lastAlertTime: Long = 0
    var last_temp = 0.0
    private lateinit var database: AppDatabase
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var lastSaveTime = 0L
    private val SAVE_INTERVAL = 10000L // 10 saniye

    private var wakeLock: PowerManager.WakeLock? = null

    // Tarama durumu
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
    private val seenAddresses = HashSet<String>() // sadece callback thread'inde kullanılır (teşhis logu)
    private var lastLoggedAddress = ""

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

        if (KEEP_CPU_AWAKE && wakeLock?.isHeld != true) {
            wakeLock?.acquire()
            Log.d("MY_BLE_TAG", "WakeLock alındı (kalıcı)")
        }

        startBleScan()
        startWatchdog()
        //onDestroyregisterScreenReceiver()

        return START_STICKY
    }

    private fun startBleScan() {
        if (isScanning) {
            Log.d("MY_BLE_TAG", "Tarama zaten aktif, tekrar başlatılmadı")
            return
        }

        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            Log.e("MY_BLE_TAG", "BluetoothLeScanner alınamadı!")
            return
        }

        // 1. ÖNCE scanCallback NESNESİNİ TANIMLIYORUZ (ESKİ KOD, MANTIK DEĞİŞMEDİ)
        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val deviceName = result.scanRecord?.deviceName ?: try {
                    result.device.name
                } catch (e: SecurityException) {
                    null
                } ?: ""

                // Cihazın paket imzası: Nordic üretici verisi (0x0059), en az 20 bayt
                val msd = result.scanRecord?.getManufacturerSpecificData(0x0059)
                val hasNordicBeaconData = (msd?.size ?: 0) >= 20

                // TEŞHİS: filtresiz modda etraftaki cihazları bir kez logla (gerçek MAC'i bulmak için)
                if (!filterEnabled && seenAddresses.size < 60 && seenAddresses.add(result.device.address)) {
                    Log.d(
                        "MY_BLE_TAG",
                        "TARAMA: [${result.device.address}] ad='$deviceName' RSSI=${result.rssi} msd0059=${msd?.size}"
                    )
                }

                // Filtreleme kontrolü: paket imzası, isim veya MAC'ten biri uyuyorsa kabul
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

                // Cihazdan paket geliyor (watchdog için)
                lastPacketTime = System.currentTimeMillis()
                if (filterEnabled) gotPacketWithFilter = true

                val currentTime = System.currentTimeMillis()
                if (currentTime - lastSaveTime < SAVE_INTERVAL) return

                val scanRecord = result.scanRecord ?: return
                val bytes = scanRecord.bytes

                Log.d("MY_BLE_TAG", "Cihaz Bulundu: $deviceName [${result.device.address}]")

                // Manufacturer Specific Data (Company ID: 0x0059 - Nordic)
                val manufacturerData = scanRecord.getManufacturerSpecificData(0x0059)
                var parsedTemp: Double? = null

                if (manufacturerData != null && manufacturerData.size >= 20) {
                    val rawMSB = manufacturerData[18].toInt() and 0xFF
                    val rawLSB = manufacturerData[19].toInt() and 0xFF
                    val rawSigned = ((rawMSB shl 8) or rawLSB).toShort()
                    parsedTemp = rawSigned / 100.0
                } else if (bytes.size >= 27) {
                    val rawMSB = bytes[25].toInt() and 0xFF
                    val rawLSB = bytes[26].toInt() and 0xFF
                    val rawSigned = ((rawMSB shl 8) or rawLSB).toShort()
                    parsedTemp = rawSigned / 100.0
                }

                parsedTemp?.let { temp ->
                    if (temp in -40.0..85.0) {
                        lastSaveTime = currentTime
                        last_temp = temp

                        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

                        serviceScope.launch {
                            try {
                                // battery alanı şimdilik eski haliyle (RSSI)
                                database.sensorDao().insert(
                                    SensorData(temperature = temp, battery = result.rssi, timestamp = timeStr)
                                )
                                Log.i("MY_BLE_TAG", "DB KAYIT: $temp °C, saat=$timeStr")
                            } catch (e: Exception) {
                                Log.e("MY_BLE_TAG", "DB kayıt hatası: ${e.message}", e)
                            }
                        }

                        Log.i("MY_BLE_TAG", ">>> BAŞARILI OKUMA: $temp °C (RSSI: ${result.rssi})")

                        if (temp >= ALERT_THRESHOLD) {
                            triggerAlert(temp)
                        }
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                isScanning = false
                Log.e("MY_BLE_TAG", "Scan Hatası Kodu: $errorCode")
            }
        }

        // 2. FİLTRE: ekran kapalıyken çalışması için MAC filtresi (açıksa)
        val scanFilters: List<ScanFilter>? = if (filterEnabled) {
            listOf(
                ScanFilter.Builder()
                    .setManufacturerData(0x0059, byteArrayOf()) // MAC'ten bağımsız: cihazın paket imzası
                    .build(),
                buildMacFilter()
            )
        } else {
            null
        }

        // 3. TARAMA AYARI
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        // 4. TARAMAYI BAŞLAT
        try {
            scanner.startScan(scanFilters, settings, scanCallback)
            scanCallbackObj = scanCallback
            isScanning = true
            scanStartTime = System.currentTimeMillis()
            lastPacketTime = scanStartTime
            Log.d("MY_BLE_TAG", "BLE taraması BAŞLATILDI (Low Power, MAC filtresi: $filterEnabled)")
        } catch (e: SecurityException) {
            Log.e("MY_BLE_TAG", "İzin Eksik: ${e.message}")
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "startScan HATA: ${e.message}", e)
        }
    }

    // CD:68:... adresi "random static" tipinde. Android 14+ bu tipi filtrede belirtmeyi destekliyor;
    // tip belirtilmezse bazı telefonlar rastgele adresleri eşleştirmez.
    private fun buildMacFilter(): ScanFilter {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ScanFilter.Builder()
                .setDeviceAddress(targetDeviceAddress)
                .build()
        } else {
            ScanFilter.Builder()
                .setDeviceAddress(targetDeviceAddress)
                .build()
        }
    }

    private suspend fun restartBleScan() {
        scanMutex.withLock {
            Log.w("MY_BLE_TAG", "Tarama yeniden başlatılıyor")
            try {
                scanCallbackObj?.let { bluetoothAdapter?.bluetoothLeScanner?.stopScan(it) }
            } catch (e: Exception) {
                Log.e("MY_BLE_TAG", "stopScan HATA: ${e.message}")
            }
            scanCallbackObj = null
            isScanning = false
            delay(500) // durdurma ile başlatma arasında kısa bekleme
            startBleScan()
        }
    }

    // Ekran açılıp kapanınca taramayı yeniden kurar (üretici arayüzleri taramayı sessizce durdurabiliyor)
    private fun registerScreenReceiver() {
        if (screenReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        Log.d("MY_BLE_TAG", ">>> EKRAN KAPANDI: tarama yeniden kuruluyor")
                        serviceScope.launch { restartBleScan() }
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        Log.d("MY_BLE_TAG", ">>> EKRAN AÇILDI: tarama yeniden kuruluyor")
                        serviceScope.launch { restartBleScan() }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        screenReceiver = receiver
        Log.d("MY_BLE_TAG", "Ekran açık/kapalı alıcısı kaydedildi")
    }

    // Ekran kapalıyken de log yazar; tarama paket getirmiyorsa müdahale eder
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
                    // MAC filtresiyle HİÇ paket gelmedi: adres yanlış olabilir. Okuma kopmasın diye filtresiz moda dön.
                    Log.w(
                        "MY_BLE_TAG",
                        "Filtreyle (0x0059 / MAC) hiç paket gelmedi, filtresiz moda geçiliyor. Logcat'teki 'TARAMA:' satırlarından cihazı bul."
                    )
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
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastAlertTime > 10000) {
            lastAlertTime = currentTime
            val vibrator = getSystemService(Vibrator::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(500, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(500)
            }
        }
    }

    override fun onDestroy() {
        try {
            scanCallbackObj?.let { bluetoothAdapter?.bluetoothLeScanner?.stopScan(it) }
        } catch (e: SecurityException) {
            Log.e("MY_BLE_TAG", "stopScan izin hatası: ${e.message}")
        }
        isScanning = false
        scanCallbackObj = null
        /*
        try {
            screenReceiver?.let { unregisterReceiver(it) }
        } catch (e: Exception) {
            Log.e("MY_BLE_TAG", "unregisterReceiver HATA: ${e.message}")
        }*/
                screenReceiver = null
        serviceScope.cancel()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        Log.d("MY_BLE_TAG", ">>> BleService onDestroy() <<<")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null
}