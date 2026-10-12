package com.example.esp32_ble

import android.content.Context
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val spinnerLimit = findViewById<Spinner>(R.id.spinnerLimit)
        val btnSave = findViewById<Button>(R.id.btnSave)

        // Seçenekler listesi
        val limits = arrayOf("10", "20", "50", "100", "200")
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, limits)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerLimit.adapter = adapter

        // Daha önceden kaydedilmiş bir limit varsa onu seçili getir
        val sharedPrefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        val savedLimit = sharedPrefs.getInt("data_limit", 50)
        val spinnerPosition = limits.indexOf(savedLimit.toString())
        if (spinnerPosition >= 0) {
            spinnerLimit.setSelection(spinnerPosition)
        }

        // Kaydet butonuna basıldığında seçimi hafızaya al ve sayfayı kapat
        btnSave.setOnClickListener {
            val selectedLimit = spinnerLimit.selectedItem.toString().toInt()
            sharedPrefs.edit().putInt("data_limit", selectedLimit).apply()

            Toast.makeText(this, "Ayar kaydedildi: $selectedLimit kayıt", Toast.LENGTH_SHORT).show()
            finish() // Ayarlar sayfasını kapat, ana ekrana dön
        }
    }
}