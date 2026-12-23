package com.example.esp32_ble

import android.content.Context
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val spinnerLimit = findViewById<Spinner>(R.id.spinnerLimit)
        val etAlarmThreshold = findViewById<EditText>(R.id.etAlarmThreshold)
        val btnSave = findViewById<Button>(R.id.btnSave)

        // Seçenekler listesi
        val limits = arrayOf("10", "20", "50", "100", "200")
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, limits)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerLimit.adapter = adapter

        // Daha önceden kaydedilmiş bir limit varsa onu seçili getir
        val sharedPrefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        val savedLimit = sharedPrefs.getInt("data_limit", AppPrefs.DEFAULT_DATA_LIMIT)
        val spinnerPosition = limits.indexOf(savedLimit.toString())
        if (spinnerPosition >= 0) {
            spinnerLimit.setSelection(spinnerPosition)
        }

        // YENİ: kayıtlı alarm eşiğini göster
        etAlarmThreshold.setText(
            String.format(Locale.getDefault(), "%.1f", AppPrefs.getAlarmThreshold(this))
        )

        // Kaydet butonuna basıldığında seçimi hafızaya al ve sayfayı kapat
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

            val selectedLimit = spinnerLimit.selectedItem.toString().toInt()
            sharedPrefs.edit().putInt("data_limit", selectedLimit).apply()
            AppPrefs.setAlarmThreshold(this, threshold)   // YENİ

            Toast.makeText(
                this,
                String.format(
                    Locale.getDefault(),
                    "Ayar kaydedildi: %d kayıt, alarm eşiği %.1f °C",
                    selectedLimit,
                    threshold
                ),
                Toast.LENGTH_SHORT
            ).show()
            finish() // Ayarlar sayfasını kapat, ana ekrana dön
        }
    }
}