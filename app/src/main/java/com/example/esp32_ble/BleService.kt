package com.example.esp32_ble

import android.app.*
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.*
import android.os.*
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.*

class BleService : Service() {
    private val targetDeviceAddress = "18:8B:0E:1E:1A:5A"
    private val NORDIC_COMPANY_ID = 0x0059
    private val ALERT_THRESHOLD = 30.0
    private var lastAlertTime: Long = 0
    var last_temp = 0.0
    private lateinit var database: AppDatabase
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var lastSaveTime = 0L
    private val SAVE_INTERVAL = 10000L // 10 saniye (milisaniye cinsinden)

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        Log.d("MY_BLE_TAG", ">>> BleService onCreate() TETİKLENDİ <<<")

        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ESP32:WakeLock")
            database = AppDatabase.getDatabase(this)

            // Android 8.0+ Bildirimi ilk anda başlat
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

        val notification = createNotification()
        startForeground(1, notification)

        startBleScan()

        return START_STICKY
    }
    private fun saveDataToDatabase(temp: Double, batt: Int) {
        wakeLock?.acquire(2000) // İşlemciyi 2 saniye boyunca uyanık tut

        val newData = SensorData(
            temperature = temp,
            battery = batt,
            timestamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        )

        CoroutineScope(Dispatchers.IO).launch {
            database.sensorDao().insert(newData)
        }
    }
    private fun loadOldData() {
        CoroutineScope(Dispatchers.IO).launch {
            // Veritabanındaki tüm verileri çek
            val oldData = database.sensorDao().getAllData()

            withContext(Dispatchers.Main) {
                // Çekilen verileri listeye/adapter'a ekle
            }
        }
    }

    private fun startBleScan() {
        val scanner = bluetoothAdapter?.bluetoothLeScanner ?: return

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        // MAC adresi yerine filtreyi kaldırıyoruz veya Name filtresi koyuyoruz
        // (Böylece cihaz MAC adresi değişse bile yakalanır)
        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val deviceName = result.device.name ?: result.scanRecord?.deviceName ?: ""

                // Sadece bizim cihazı hedefle
                if (!deviceName.contains("Nordic_HTS") && result.device.address != targetDeviceAddress) {
                    return
                }

                val currentTime = System.currentTimeMillis()
                if (currentTime - lastSaveTime < SAVE_INTERVAL) return

                val scanRecord = result.scanRecord ?: return
                val bytes = scanRecord.bytes // 31 Byte'lık ham veri alanı

                // Logcat'e HAM veriyi dökerek doğrulayalım
                Log.d("MY_BLE_TAG", "Cihaz Bulundu: $deviceName [${result.device.address}]")
                Log.d("MY_BLE_TAG", "RAW Bytes: ${bytes.joinToString(" ") { String.format("%02X", it) }}")

                // 1. Önce Manufacturer Specific Data (Company ID: 0x0059) dene
                val manufacturerData = scanRecord.getManufacturerSpecificData(0x0059)

                var parsedTemp: Double? = null

                if (manufacturerData != null && manufacturerData.size >= 20) {
                    // Major verisi (Index 18 ve 19)
                    val rawMSB = manufacturerData[18].toInt() and 0xFF
                    val rawLSB = manufacturerData[19].toInt() and 0xFF
                    val rawSigned = ((rawMSB shl 8) or rawLSB).toShort()
                    parsedTemp = rawSigned / 100.0
                } else if (bytes.size >= 27) {
                    // 2. Eğer Manufacturer Data ayrı olarak çözülemediyse, RAW paket indexinden (Standard Beacon offsets) çek:
                    // Standart Apple/Nordic Beacon layout: Byte 25=Major MSB, Byte 26=Major LSB
                    val rawMSB = bytes[25].toInt() and 0xFF
                    val rawLSB = bytes[26].toInt() and 0xFF
                    val rawSigned = ((rawMSB shl 8) or rawLSB).toShort()
                    parsedTemp = rawSigned / 100.0
                }

                // Veriyi Doğrula ve Kaydet
                parsedTemp?.let { temp ->
                    // Mantıksız değerleri filtrele
                    if (temp in -40.0..85.0) {
                        lastSaveTime = currentTime
                        last_temp = temp

                        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

                        CoroutineScope(Dispatchers.IO).launch {
                            wakeLock?.acquire(2000)
                            database.sensorDao().insert(
                                SensorData(temperature = temp, battery = result.rssi, timestamp = timeStr)
                            )
                        }

                        Log.i("MY_BLE_TAG", ">>> BAŞARILI OKUMA: $temp °C (RSSI: ${result.rssi})")

                        if (temp >= ALERT_THRESHOLD) {
                            triggerAlert(temp)
                        }
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e("MY_BLE_TAG", "Scan Hatası Kodu: $errorCode")
            }
        }

        try {
            // Filtresiz (null) tarama başlatarak arka plandaki tüm paketleri izliyoruz
            scanner.startScan(null, settings, scanCallback)
        } catch (e: SecurityException) {
            Log.e("MY_BLE_TAG", "İzin Eksik: ${e.message}")
        }
    }
    private fun createNotification(): Notification {
        val channelId = "ble_service_channel"
        val channelName = "Bluetooth Takip Servisi"

        // 1. Bildirim Kanalını Oluştur (Android 8.0+ için zorunlu)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                channelName,
                NotificationManager.IMPORTANCE_LOW // Ses çıkarmaz, rahatsız etmez
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }

        // 2. Bildirime tıklandığında uygulamanın açılmasını sağla
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_IMMUTABLE
        )

        // 3. Bildirimi İnşa Et
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Sıcaklık Takibi Aktif")
            .setContentText("Cihazdan veri bekleniyor...")
            .setSmallIcon(android.R.drawable.stat_notify_sync) // Standart bir ikon
            .setContentIntent(pendingIntent)
            .setOngoing(true) // Kullanıcının bildirimi kaydırarak silmesini engeller
            .build()
    }
    private fun triggerAlert(temp: Double) {
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastAlertTime > 10000) {
            lastAlertTime = currentTime
            val vibrator = getSystemService(Vibrator::class.java)
            vibrator.vibrate(VibrationEffect.createOneShot(500, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel("BLE_CHANNEL", "Sıcaklık Servisi", NotificationManager.IMPORTANCE_LOW)
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?) = null
}