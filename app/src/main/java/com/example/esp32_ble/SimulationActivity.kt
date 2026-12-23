package com.example.esp32_ble

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

// BLE cihazı olmadan sahte ölçüm göndererek alarm/kayıt akışını test eden ekran
class SimulationActivity : AppCompatActivity() {

    private lateinit var tvSimThreshold: TextView
    private lateinit var etSimTemp: EditText
    private lateinit var etSimBatteryPct: EditText
    private lateinit var etSimBatteryMv: EditText
    private lateinit var btnSimAuto: Button

    private val handler = Handler(Looper.getMainLooper())
    private var autoRunning = false
    private var autoStep = 0

    // Eşik etrafında dalgalanan test deseni (normal -> eşik üstü -> normal)
    private val autoOffsets = doubleArrayOf(-3.0, -1.5, 0.0, 2.0, 1.0, -2.0)
    private val autoRunnable = object : Runnable {
        override fun run() {
            if (!autoRunning) return
            val threshold = AppPrefs.getAlarmThreshold(this@SimulationActivity)
            val temp = threshold + autoOffsets[autoStep % autoOffsets.size]
            autoStep++
            val pct = (95 - (autoStep % 20)).coerceIn(0, 100)
            val mv = 3800 + (autoStep % 5) * 40
            sendSample(temp, pct, mv, SIMULATED_RSSI)
            handler.postDelayed(this, AUTO_INTERVAL)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_simulation)

        tvSimThreshold = findViewById(R.id.tvSimThreshold)
        etSimTemp = findViewById(R.id.etSimTemp)
        etSimBatteryPct = findViewById(R.id.etSimBatteryPct)
        etSimBatteryMv = findViewById(R.id.etSimBatteryMv)
        btnSimAuto = findViewById(R.id.btnSimAuto)

        // YENİ: son girilen değerleri geri yükle (sayfadan çıkıp girinince korunur)
        etSimTemp.setText(String.format(Locale.getDefault(), "%.1f", AppPrefs.getSimTemp(this)))
        etSimBatteryPct.setText(AppPrefs.getSimBatteryPct(this).toString())
        etSimBatteryMv.setText(AppPrefs.getSimBatteryMv(this).toString())

        findViewById<Button>(R.id.btnSimSend).setOnClickListener {
            val temp = etSimTemp.text.toString().trim().replace(',', '.').toDoubleOrNull()
            if (temp == null) {
                Toast.makeText(this, "Geçerli bir sıcaklık girin!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val pct = readBatteryPct()
            val mv = readBatteryMv()
            sendSample(temp, pct, mv, SIMULATED_RSSI)
            Toast.makeText(this, "Gönderildi: $temp °C", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnSimAlarmTest).setOnClickListener {
            val threshold = AppPrefs.getAlarmThreshold(this)
            val temp = threshold + 2.0
            // Önceki erteleme (snooze) kilidi varsa kaldır ki alarm yeniden tetiklensin
            sendServiceAction(BleService.ACTION_RESET_ALARM)
            sendSample(temp, readBatteryPct(), readBatteryMv(), SIMULATED_RSSI)
            Toast.makeText(
                this,
                String.format(Locale.getDefault(), "Alarm testi gönderildi: %.2f °C", temp),
                Toast.LENGTH_SHORT
            ).show()
        }

        findViewById<Button>(R.id.btnSimNormal).setOnClickListener {
            val threshold = AppPrefs.getAlarmThreshold(this)
            val temp = threshold - 3.0
            sendSample(temp, readBatteryPct(), readBatteryMv(), SIMULATED_RSSI)
            Toast.makeText(
                this,
                String.format(Locale.getDefault(), "Normal değer gönderildi: %.2f °C", temp),
                Toast.LENGTH_SHORT
            ).show()
        }

        btnSimAuto.setOnClickListener {
            if (autoRunning) {
                stopAutoSimulation()
            } else {
                autoRunning = true
                autoStep = 0
                btnSimAuto.text = "OTOMATİK SİMÜLASYONU DURDUR"
                Toast.makeText(this, "Otomatik simülasyon başladı (3 sn)", Toast.LENGTH_SHORT).show()
                handler.post(autoRunnable)
            }
        }

        findViewById<Button>(R.id.btnSimStopAlarm).setOnClickListener {
            sendServiceAction(BleService.ACTION_RESET_ALARM)
            Toast.makeText(this, "Alarm susturuldu, erteleme kilidi sıfırlandı", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshThresholdText()
    }

    override fun onPause() {
        saveInputs()
        super.onPause()
    }

    private fun readBatteryPct(): Int? =
        etSimBatteryPct.text.toString().trim().toIntOrNull()?.coerceIn(0, 100)

    private fun readBatteryMv(): Int? =
        etSimBatteryMv.text.toString().trim().toIntOrNull()?.takeIf { it in 1500..4500 }

    // Girilen değerleri hafızaya al (geçerli olanları)
    private fun saveInputs() {
        etSimTemp.text.toString().trim().replace(',', '.').toDoubleOrNull()?.let {
            AppPrefs.setSimTemp(this, it)
        }
        readBatteryPct()?.let { AppPrefs.setSimBatteryPct(this, it) }
        readBatteryMv()?.let { AppPrefs.setSimBatteryMv(this, it) }
    }

    override fun onStop() {
        stopAutoSimulation()
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacks(autoRunnable)
        super.onDestroy()
    }

    private fun refreshThresholdText() {
        val threshold = AppPrefs.getAlarmThreshold(this)
        tvSimThreshold.text = String.format(
            Locale.getDefault(),
            "Aktif alarm eşiği: %.1f °C (Ayarlar ekranından değiştirilebilir)",
            threshold
        )
    }

    private fun stopAutoSimulation() {
        if (!autoRunning) return
        autoRunning = false
        handler.removeCallbacks(autoRunnable)
        btnSimAuto.text = "OTOMATİK SİMÜLASYONU BAŞLAT"
    }

    // Sahte ölçümü BleService'e gönderir (gerçek BLE paketiyle aynı işleme girer)
    private fun sendSample(temp: Double, pct: Int?, mv: Int?, rssi: Int) {
        val intent = Intent(this, BleService::class.java).apply {
            action = BleService.ACTION_SIMULATE
            putExtra(BleService.EXTRA_TEMP, temp)
            pct?.let { putExtra(BleService.EXTRA_BATTERY_PCT, it) }
            mv?.let { putExtra(BleService.EXTRA_BATTERY_MV, it) }
            putExtra(BleService.EXTRA_RSSI, rssi)
        }
        startServiceIntent(intent)
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, BleService::class.java).apply { this.action = action }
        startServiceIntent(intent)
    }

    private fun startServiceIntent(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    companion object {
        private const val AUTO_INTERVAL = 3_000L
        private const val SIMULATED_RSSI = -60   // sabit sahte RSSI (dBm)
    }
}
