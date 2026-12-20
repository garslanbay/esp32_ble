package com.example.esp32_ble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BleService : Service() {

    companion object {
        private const val TAG = "BleService"
        private const val CHANNEL_ID = "esp32_ble_adv_channel"
        private const val NOTIFICATION_ID = 1001

        // Hedef bileklik / sensör MAC adresi
        const val TARGET_MAC = "E6:7C:75:5F:5D:C1"

        // Reklam paketindeki sıcaklık alanını kendi yayın formatınıza göre ayarlayın:
        // - Manufacturer Specific Data kullanan cihazlarda Company ID (ör. 0xFFFF)
        // - Service Data kullanan cihazlarda null bırakıp parseAdvertisement'ta ilgili UUID'yi okuyun
        private val MANUFACTURER_ID: Int? = null

        // Duty-cycle tarama penceresi (ms)
        private const val SCAN_WINDOW_MS = 15_000L      // 15 sn tarama
        private const val SCAN_PAUSE_MS = 45_000L       // 45 sn bekleme
        private const val WAKELOCK_TIMEOUT_MS = 16_000L // Pencere üst sınırını geçmeyen kısa kilit

        // Yüksek sıcaklık alarm eşiği (°C)
        private const val HIGH_TEMP_ALARM_C = 38.0

        const val ACTION_STATUS = "com.example.esp32_ble.ACTION_STATUS"
        const val EXTRA_STATE = "state"
        const val EXTRA_TEMP = "temp"
        const val EXTRA_RSSI = "rssi"

        @Volatile
        private var batteryTextRef: WeakReference<TextView>? = null

        @Volatile
        private var latestBatteryPct: Int? = null

        fun attachBatteryTextView(textView: TextView?) {
            batteryTextRef = textView?.let { WeakReference(it) }
            val pct = latestBatteryPct ?: return
            textView?.post { textView.text = "$pct%" }
        }

        fun detachBatteryTextView() {
            batteryTextRef?.clear()
            batteryTextRef = null
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var bluetoothManager: BluetoothManager? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var scanner: BluetoothLeScanner? = null

    private var powerManager: PowerManager? = null
    private var shortWakeLock: PowerManager.WakeLock? = null

    private var isDestroyed = false
    private var isScanning = false

    private var latestTempC: Double? = null
    private var latestRssi: Int? = null
    private var lastAdvTimestampMs: Long = 0L

    private val scanStopRunnable = Runnable {
        stopBleScanInternal()
        if (!isDestroyed) {
            scheduleNextScanCycle(SCAN_PAUSE_MS)
        }
    }

    private val scanStartRunnable = Runnable {
        if (!isDestroyed) {
            startBleScanWindow()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Reklam dinleme başlatılıyor..."))

        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager?.adapter
        scanner = bluetoothAdapter?.bluetoothLeScanner

        startBleScanWindow()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isScanning) {
            mainHandler.removeCallbacks(scanStartRunnable)
            startBleScanWindow()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        stopBleScanInternal()
        releaseShortWakeLock()
        detachBatteryTextView()
        super.onDestroy()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireShortWakeLock(tagSuffix: String) {
        try {
            val pm = powerManager ?: return
            if (shortWakeLock == null) {
                shortWakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "ESP32:AdvLock:$tagSuffix"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            shortWakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock acquire hatası: ${e.message}")
        }
    }

    private fun releaseShortWakeLock() {
        try {
            shortWakeLock?.let {
                if (it.isHeld) {
                    it.release()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock release hatası: ${e.message}")
        }
    }

    private fun scheduleNextScanCycle(delayMs: Long) {
        mainHandler.removeCallbacks(scanStartRunnable)
        if (!isDestroyed) {
            mainHandler.postDelayed(scanStartRunnable, delayMs)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScanWindow() {
        if (isDestroyed) return

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            updateNotification("Bluetooth kapalı — bekleniyor")
            scheduleNextScanCycle(SCAN_PAUSE_MS)
            return
        }

        val leScanner = adapter.bluetoothLeScanner ?: return
        stopBleScanInternal()

        val filters = listOf(
            ScanFilter.Builder()
                .setDeviceAddress(TARGET_MAC)
                .build()
        )

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_STICKY)
            .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
            .setReportDelay(0L)
            .build()

        acquireShortWakeLock("scan")
        try {
            leScanner.startScan(filters, settings, scanCallback)
            isScanning = true
            updateNotification(formatStatusText("Taranıyor (15 sn)"))
            mainHandler.removeCallbacks(scanStopRunnable)
            mainHandler.postDelayed(scanStopRunnable, SCAN_WINDOW_MS)
        } catch (e: Exception) {
            isScanning = false
            releaseShortWakeLock()
            Log.e(TAG, "startScan hatası: ${e.message}")
            scheduleNextScanCycle(SCAN_PAUSE_MS)
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScanInternal() {
        mainHandler.removeCallbacks(scanStopRunnable)
        if (!isScanning) return
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            Log.w(TAG, "stopScan hatası: ${e.message}")
        } finally {
            isScanning = false
            releaseShortWakeLock()
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            if (!device.address.equals(TARGET_MAC, ignoreCase = true)) return

            latestRssi = result.rssi
            lastAdvTimestampMs = System.currentTimeMillis()

            val parsedTemp = extractTempFromScanRecord(result)
            if (parsedTemp != null) {
                latestTempC = parsedTemp
                handleTemperature(parsedTemp)
            } else {
                updateNotification(formatStatusText("Reklam alındı"))
                publishStatus("ADV")
            }
        }

        override fun onBatchScanResults(results: List<ScanResult>) {
            for (res in results) {
                onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, res)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "onScanFailed: $errorCode")
            isScanning = false
            releaseShortWakeLock()
            scheduleNextScanCycle(SCAN_PAUSE_MS)
        }
    }

    private fun extractTempFromScanRecord(result: ScanResult): Double? {
        val record = result.scanRecord ?: return null

        MANUFACTURER_ID?.let { companyId ->
            val mfgData = record.getManufacturerSpecificData(companyId)
            if (mfgData != null && mfgData.size >= 2) {
                return parseInt16CentiCelsius(mfgData, 0)
            }
        }

        val serviceDataMap = record.serviceData
        if (serviceDataMap != null && serviceDataMap.isNotEmpty()) {
            val firstBytes = serviceDataMap.values.firstOrNull()
            if (firstBytes != null && firstBytes.size >= 2) {
                return parseInt16CentiCelsius(firstBytes, 0)
            }
        }

        return null
    }

    private fun parseInt16CentiCelsius(bytes: ByteArray, offset: Int): Double {
        val raw = ByteBuffer.wrap(bytes, offset, 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .short
            .toInt()
        return raw / 100.0
    }

    private fun handleTemperature(tempC: Double) {
        if (tempC >= HIGH_TEMP_ALARM_C) {
            acquireShortWakeLock("alarm")
            updateNotification("ALARM: %.2f °C (RSSI %d)".format(tempC, latestRssi ?: 0))
            mainHandler.postDelayed({ releaseShortWakeLock() }, WAKELOCK_TIMEOUT_MS)
        } else {
            updateNotification(formatStatusText("%.2f °C".format(tempC)))
        }
        publishStatus("TEMP")
    }

    private fun formatStatusText(prefix: String): String {
        val rssiPart = latestRssi?.let { " | RSSI $it" } ?: ""
        return "$prefix$rssiPart"
    }

    private fun publishStatus(state: String) {
        val intent = Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            latestTempC?.let { putExtra(EXTRA_TEMP, it) }
            latestRssi?.let { putExtra(EXTRA_RSSI, it) }
            putExtra("last_adv_ms", lastAdvTimestampMs)
        }
        sendBroadcast(intent)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ESP32 BLE Reklam Takibi",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("esp32_ble")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
