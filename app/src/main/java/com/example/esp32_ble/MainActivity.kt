package com.example.esp32_ble

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var database: AppDatabase
    private lateinit var tvLiveTemp: TextView
    private lateinit var tvLiveBattery: TextView
    private var tvLiveBatteryMv: TextView? = null
    private lateinit var tableLogs: TableLayout
    private lateinit var btnExportCsv: Button
    private lateinit var btnClearLogs: Button

    private var latestLogs: List<SensorData> = emptyList()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val allGranted = results.values.all { it }
            if (allGranted) {
                startBleService()
            } else {
                Toast.makeText(
                    this,
                    "BLE taraması ve alarm bildirimleri için izinler gerekli.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        database = AppDatabase.getDatabase(this)

        tvLiveTemp = findViewById(R.id.tvLiveTemp)
        tvLiveBattery = findViewById(R.id.tvLiveBattery)
        tvLiveBatteryMv = findViewById(R.id.tvLiveBatteryMv)
        tableLogs = findViewById(R.id.tableLogs)
        btnExportCsv = findViewById(R.id.btnExportCsv)
        btnClearLogs = findViewById(R.id.btnClearLogs)

        btnExportCsv.setOnClickListener { exportLogsToCsv() }
        btnClearLogs.setOnClickListener { clearLogs() }

        observeDatabase()
        ensurePermissionsAndStartService()
    }

    override fun onStart() {
        super.onStart()
        BleService.attachBatteryTextView(tvLiveBattery)
        tvLiveBatteryMv?.let { BleService.attachBatteryMvTextView(it) }
    }

    override fun onStop() {
        BleService.detachBatteryTextView()
        BleService.detachBatteryMvTextView()
        super.onStop()
    }

    private fun ensurePermissionsAndStartService() {
        val neededPermissions = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            neededPermissions += Manifest.permission.BLUETOOTH_SCAN
            neededPermissions += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            neededPermissions += Manifest.permission.ACCESS_FINE_LOCATION
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            neededPermissions += Manifest.permission.POST_NOTIFICATIONS
        }

        val missing = neededPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            startBleService()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startBleService() {
        val serviceIntent = Intent(this, BleService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }

    private fun observeDatabase() {
        lifecycleScope.launch {
            database.sensorDao().getAllFlow().collectLatest { logs ->
                latestLogs = logs
                renderTable(logs)

                logs.firstOrNull()?.let { latest ->
                    tvLiveTemp.text = String.format(Locale.getDefault(), "%.2f °C", latest.temperature)
                    latest.battery?.let { pct ->
                        if (tvLiveBatteryMv == null) {
                            tvLiveBattery.text = "pil = $pct%"
                        }
                    }
                }
            }
        }
    }

    private fun renderTable(logs: List<SensorData>) {
        tableLogs.removeAllViews()

        val headerRow = TableRow(this).apply {
            setPadding(8, 8, 8, 8)
            addView(makeCell("Saat", bold = true))
            addView(makeCell("Sıcaklık", bold = true))
            addView(makeCell("Pil %", bold = true))
        }
        tableLogs.addView(headerRow)

        logs.take(100).forEach { item ->
            val timeOnly = if (item.timestamp.length >= 8) item.timestamp.takeLast(8) else item.timestamp
            val row = TableRow(this).apply {
                setPadding(8, 6, 8, 6)
                addView(makeCell(timeOnly))
                addView(makeCell(String.format(Locale.getDefault(), "%.2f °C", item.temperature)))
                addView(makeCell(item.battery?.let { "$it%" } ?: "-"))
            }
            tableLogs.addView(row)
        }
    }

    private fun makeCell(text: String, bold: Boolean = false): TextView {
        return TextView(this).apply {
            this.text = text
            setPadding(12, 4, 12, 4)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
    }

    private fun clearLogs() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                database.sensorDao().deleteAll()
            }
            Toast.makeText(this@MainActivity, "Kayıtlar temizlendi.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun exportLogsToCsv() {
        lifecycleScope.launch {
            val uri: Uri? = withContext(Dispatchers.IO) {
                try {
                    val exportDir = File(cacheDir, "exports").apply { mkdirs() }
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                    val file = File(exportDir, "telemetry_$stamp.csv")

                    val sb = StringBuilder()
                    sb.appendLine("timestamp,temperature_c,battery_pct")
                    latestLogs.forEach { row ->
                        val bat = row.battery?.toString() ?: ""
                        sb.appendLine("\"${row.timestamp}\",${row.temperature},$bat")
                    }
                    file.writeText(sb.toString(), Charsets.UTF_8)

                    FileProvider.getUriForFile(
                        this@MainActivity,
                        "${packageName}.fileprovider",
                        file
                    )
                } catch (_: Exception) {
                    null
                }
            }

            if (uri == null) {
                Toast.makeText(this@MainActivity, "CSV dışa aktarılamadı.", Toast.LENGTH_SHORT).show()
                return@launch
            }

            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "CSV Paylaş"))
        }
    }
}
