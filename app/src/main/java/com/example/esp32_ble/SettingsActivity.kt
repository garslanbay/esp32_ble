package com.example.esp32_ble

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val etAlarmThreshold = findViewById<EditText>(R.id.etAlarmThreshold)
        val btnSave = findViewById<Button>(R.id.btnSave)

        // Kayıtlı alarm eşiğini göster
        etAlarmThreshold.setText(
            String.format(Locale.getDefault(), "%.1f", AppPrefs.getAlarmThreshold(this))
        )

        // Kaydet butonuna basıldığında eşiği hafızaya al ve sayfayı kapat
        btnSave.setOnClickListener {
            val thresholdText = etAlarmThreshold.text.toString()
                .trim()
                .replace(',', '.')
            val threshold = thresholdText.toDoubleOrNull()

            if (threshold == null ||
                threshold < AppPrefs.MIN_ALARM_THRESHOLD ||
                threshold > AppPrefs.MAX_ALARM_THRESHOLD
            ) {
                Toast.makeText(
                    this,
                    "Alarm eşiği ${AppPrefs.MIN_ALARM_THRESHOLD.toInt()}-" +
                        "${AppPrefs.MAX_ALARM_THRESHOLD.toInt()} °C arasında olmalı!",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }

            AppPrefs.setAlarmThreshold(this, threshold)

            Toast.makeText(
                this,
                String.format(Locale.getDefault(), "Alarm eşiği kaydedildi: %.1f °C", threshold),
                Toast.LENGTH_SHORT
            ).show()
            finish() // Ayarlar sayfasını kapat, ana ekrana dön
        }
    }
}