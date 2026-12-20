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
            if (batteryTextViewRef?.get() == null) return   // DEĞİŞTİ: view yoksa UI'a post etme
            val pctText = lastBatteryPct?.let { "%$it" } ?: "--%"
            val mvText = lastBatteryMv?.let { "$it mV" } ?: "-- mV"
            mainHandler.po