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
    private val ALERT_THRESHOLD = 30.0
    private var lastAlertTime: Long = 0
    var last_temp = 0.0
    private lateinit var database: AppDatabase
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var lastSaveTime = 0L
    private val SAVE_INTERVAL = 10000L // 10 saniye

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        Log.d("MY_BLE_TAG", ">>> BleService onCreate() TETİKLENDİ <<<")

        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ESP32:WakeLock")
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

        val notification = createNotification()
        startForeground(1, notification)

        startBleScan()

        return START_STICKY
    }

    private fun startBleScan() {
        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            Log.e("MY_BLE_TAG", "BluetoothLeScanner alınamadı!")
            return
        }

        // 1. ÖNCE scanCallback NESNESİNİ TANIMLIYORUZ
        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val deviceName = result.device.name ?: result.scanRecord?.deviceName ?: ""

                // Filtreleme kontrolü
                if (!deviceName.contains("Nordic_HTS") && result.device.address != targetDeviceAddress) {
                    return
                }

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

        // 2. EKRAN KAPALIYKEN ÇALIŞMASI İÇİN TARGET MAC ADRESİ FİLTRESİ
        val scanFilters = listOf(
            ScanFilter.Builder()
                .setDeviceAddress(targetDeviceAddress) // Gerçek hedef MAC adresi
                .build()
        )

        // 3. ARKA PLAN PİL VE TARAMA AYARI
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER) // Low Power ekran kapalıyken şarttır
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        // 4. TARAMAYI TEK BİR YERDEN VE FİLTRELİ OLARAK BAŞLATIN
        try {
            scanner.startScan(null, settings, scanCallback)
            Log.d("MY_BLE_TAG", "Arka plan BLE Taraması BAŞLATILDI (Low Power & Filtered)")
        } catch (e: SecurityException) {
            Log.e("MY_BLE_TAG", "İzin Eksik: ${e.message}")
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
            vibrator?.vibrate(VibrationEffect.createOneShot(500, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    override fun onBind(intent: Intent?) = null
}