package com.example.esp32_ble

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import com.github.mikephil.charting.charts.LineChart
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var database: AppDatabase
    private lateinit var lineChart: LineChart
    private var dataCount = 0f
    private val entries = ArrayList<Entry>()
    private lateinit var tvLiveTemp: TextView
    private lateinit var tvLiveMeta: TextView
    private lateinit var tvLiveBattery: TextView
    private lateinit var batteryTextView: TextView

    private val createCsvFileLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        uri?.let { fileUri ->
            writeCsvDataToUri(fileUri)
        }
    }

    private fun loadFilteredData(filterPosition: Int) {
        lifecycleScope.launch(Dispatchers.IO) {
            val sharedPrefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)

            val maxLimit = when (filterPosition) {
                1, 2 -> 10000
                else -> sharedPrefs.getInt("data_limit", 50)
            }

            val currentTime = System.currentTimeMillis()
            val startTime = when (filterPosition) {
                1 -> currentTime - (1L * 60 * 60 * 1000)
                2 -> currentTime - (24L * 60 * 60 * 1000)
                else -> 0L
            }

            val dataList = if (startTime == 0L) {
                database.sensorDao().getRecentSensors(maxLimit)
            } else {
                val startTimestamp = java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss",
                    java.util.Locale.getDefault()
                ).format(java.util.Date(startTime))
                database.sensorDao().getSensorsByTimeRange(startTimestamp, maxLimit)
            }

            withContext(Dispatchers.Main) {
                updateChartWithList(dataList)
                populateFullTable(dataList)
            }
        }
    }

    private fun updateTempColor(temp: Double) {
        val threshold = AppPrefs.getAlarmThreshold(this)   // DEĞİŞTİ: sabit yerine kullanıcı eşiği
        val hexColor = when {
            temp >= threshold -> "#F56565"
            temp >= threshold - 0.5 -> "#F6AD55"
            temp >= threshold - 2.0 -> "#4FD1C5"
            else -> "#63B3ED"
        }
        tvLiveTemp.setTextColor(Color.parseColor(hexColor))
    }

    private fun updateBatteryUi(pct: Int?) {
        if (pct == null || pct < 0) {
            tvLiveBattery.text = "Pil: --%"
            tvLiveBattery.setTextColor(Color.parseColor("#CBD5E0"))
            return
        }

        val clampedPct = pct.coerceIn(0, 100)
        tvLiveBattery.text = "Pil: %$clampedPct"

        val colorHex = when {
            clampedPct <= 15 -> "#F56565"
            clampedPct <= 35 -> "#F6AD55"
            else -> "#68D391"
        }
        tvLiveBattery.setTextColor(Color.parseColor(colorHex))
    }

    private fun updateChartWithList(dataList: List<SensorData>) {
        runOnUiThread {
            entries.clear()
            dataCount = 0f

            dataList.reversed().forEach { sensor ->
                entries.add(Entry(dataCount, sensor.temperature.toFloat()))
                dataCount++
            }

            val dataSet: LineDataSet
            if (lineChart.data != null && lineChart.data.dataSetCount > 0) {
                dataSet = lineChart.data.getDataSetByIndex(0) as LineDataSet
                dataSet.values = entries
            } else {
                dataSet = LineDataSet(entries, "Sıcaklık (°C)").apply {
                    color = Color.BLUE
                    lineWidth = 2.5f
                    setDrawCircles(true)
                    setCircleColor(Color.RED)
                    circleRadius = 5f
                    setDrawCircleHole(true)
                    setCircleHoleColor(Color.WHITE)
                    circleHoleRadius = 2.5f
                    setDrawValues(false)
                    mode = LineDataSet.Mode.LINEAR
                }
                lineChart.data = LineData(dataSet)
            }

            lineChart.data.notifyDataChanged()
            lineChart.notifyDataSetChanged()
            lineChart.setVisibleXRangeMaximum(50f)
            if (entries.isNotEmpty()) {
                lineChart.moveViewToX(entries.last().x)
            }
            lineChart.invalidate()
        }
    }

    private fun writeCsvDataToUri(uri: android.net.Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val allData = database.sensorDao().getRecentSensors(1000)

            if (allData.isEmpty()) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Dışa aktarılacak veri bulunamadı!", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            try {
                contentResolver.openOutputStream(uri)?.use { outputStream ->
                    val writer = java.io.OutputStreamWriter(outputStream)
                    writer.append("Tarih/Zaman,Sicaklik (C),Pil (%),Pil (mV)\n")

                    allData.forEach { data: SensorData ->
                        val bat = data.battery?.toString() ?: ""
                        val batteryMv = data.batteryMv?.toString() ?: ""
                        writer.append("${data.timestamp},${data.temperature},$bat,$batteryMv\n")
                    }
                    writer.flush()
                }

                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "CSV dosyası başarıyla kaydedildi!", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Kayıt hatası: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        database = AppDatabase.getDatabase(this)
        lineChart = findViewById(R.id.tempChart)
        tvLiveTemp = findViewById(R.id.tvLiveTemp)
        tvLiveMeta = findViewById(R.id.tvLiveMeta)
        tvLiveBattery = findViewById(R.id.tvLiveBattery)
        batteryTextView = tvLiveBattery

        val btnExport = findViewById<Button>(R.id.btnExport)
        btnExport.setOnClickListener {
            exportDataToExcel()
        }

        // YENİ: Ayarlar ve Simülasyon sayfalarına geçiş
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnSimulation).setOnClickListener {
            startActivity(Intent(this, SimulationActivity::class.java))
        }

        setupChart()
        observeDatabase()
        checkPermissions()
    }

    private fun exportDataToExcel() {
        lifecycleScope.launch(Dispatchers.IO) {
            val allData = database.sensorDao().getRecentSensors(1000)

            if (allData.isEmpty()) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Dışa aktarılacak veri bulunamadı!", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            try {
                val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                )
                if (!downloadsDir.exists()) {
                    downloadsDir.mkdirs()
                }

                val fileName = "SensorData_${System.currentTimeMillis()}.csv"
                val file = java.io.File(downloadsDir, fileName)

                val writer = java.io.FileWriter(file)
                writer.append("Tarih/Zaman,Sicaklik (C),Pil (%),Pil (mV)\n")

                allData.forEach { data: SensorData ->
                    writer.append(
                        "${data.timestamp},${data.temperature},${data.battery ?: ""},${data.batteryMv ?: ""}\n"
                    )
                }
                writer.flush()
                writer.close()

                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        "Dosya İndirilenler'e kaydedildi:\n${file.name}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Kayıt hatası: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun setupChart() {
        val yAxis = lineChart.axisLeft
        val threshold = AppPrefs.getAlarmThreshold(this)
        lineChart.apply {
            yAxis.axisMinimum = 15f
            // DEĞİŞTİ: kullanıcı eşiği 40 °C üzerindeyse grafik ekseni de genişlesin
            yAxis.axisMaximum = maxOf(40f, threshold.toFloat() + 2f)
            description.isEnabled = false
            setNoDataText("Veri bekleniyor...")
            xAxis.setDrawGridLines(false)
            axisRight.isEnabled = false
            setTouchEnabled(true)
            isDragEnabled = true
            setScaleEnabled(true)
        }
    }

    private fun observeDatabase() {
        lifecycleScope.launch {
            database.sensorDao().getAllData().collectLatest { sensorList: List<SensorData> ->
                if (sensorList.isNotEmpty()) {
                    entries.clear()
                    dataCount = 0f

                    sensorList.forEach { data ->
                        entries.add(Entry(dataCount, data.temperature.toFloat()))
                        dataCount++
                    }

                    runOnUiThread {
                        val latest = sensorList.last()
                        tvLiveTemp.text = String.format("%.2f °C", latest.temperature)
                        BleService.updateLiveMeta(latest.timestamp, latest.battery, latest.batteryMv)
                        updateTempColor(latest.temperature)
                        updateBatteryUi(latest.battery)
                        refreshChartUI()
                        populateFullTable(sensorList)
                    }
                }
            }
        }
    }

    private fun populateFullTable(sensorList: List<SensorData>) {
        val tableLayout = findViewById<TableLayout>(R.id.historyTable) ?: return
        runOnUiThread {
            tableLayout.removeAllViews()
        }
        sensorList.forEach { data ->
            updateTableWithHistory(data)
        }
    }

    private fun refreshChartUI() {
        if (entries.isEmpty()) return

        val dataSet = LineDataSet(entries, "Sıcaklık (°C)").apply {
            color = Color.BLUE
            setDrawCircles(true)
            setCircleColor(Color.RED)
            setDrawCircleHole(true)
            setDrawValues(false)
            lineWidth = 2f
            circleRadius = 4f
            mode = LineDataSet.Mode.LINEAR
        }

        lineChart.data = LineData(dataSet)
        lineChart.setVisibleXRangeMaximum(50f)
        lineChart.moveViewToX(dataCount)
        lineChart.invalidate()
    }

    private fun updateTableWithHistory(data: SensorData) {
        val tableLayout = findViewById<TableLayout>(R.id.historyTable) ?: return
        val sharedPrefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        val maxLimit = sharedPrefs.getInt("data_limit", 50)

        runOnUiThread {
            val newRow = TableRow(this).apply {
                setPadding(0, 16, 0, 16)
                setBackgroundColor(if (tableLayout.childCount % 2 == 0) Color.parseColor("#F5F5F5") else Color.WHITE)
            }

            val params = TableRow.LayoutParams(0, TableRow.LayoutParams.WRAP_CONTENT, 1f)

            newRow.addView(createCell(data.timestamp, params))
            newRow.addView(createCell("%.2f°C".format(data.temperature), params, true))
            newRow.addView(createCell(data.battery?.let { "%$it" } ?: "--%", params))
            newRow.addView(createCell(data.batteryMv?.let { "$it mV" } ?: "-- mV", params))

            tableLayout.addView(newRow, 0)

            while (tableLayout.childCount > maxLimit) {
                tableLayout.removeViewAt(tableLayout.childCount - 1)
            }
        }
    }

    private fun createCell(text: String, params: TableRow.LayoutParams, isBold: Boolean = false): TextView {
        return TextView(this).apply {
            this.text = text
            this.layoutParams = params
            this.gravity = Gravity.CENTER
            this.setTextColor(Color.BLACK)
            this.textSize = 14f
            if (isBold) setTypeface(null, Typeface.BOLD)
        }
    }

    override fun onStart() {
        super.onStart()
        BleService.attachBatteryTextView(tvLiveBattery)
        BleService.attachMetaTextView(tvLiveMeta)
    }

    override fun onResume() {
        super.onResume()
        setupChart()   // Ayarlar'dan dönünce değişen alarm eşiği grafik eksenine yansısın
    }

    override fun onStop() {
        BleService.detachBatteryTextView()
        BleService.detachMetaTextView()
        super.onStop()
    }

    private fun checkPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_FINE_LOCATION
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missing = permissions.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1)
        } else {
            startBleService()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            val allGranted = grantResults.isNotEmpty() &&
                grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            if (allGranted) {
                startBleService()
            } else {
                Toast.makeText(
                    this,
                    "Bluetooth izni verilmedi. Takip başlatılamadı.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun startBleService() {
        val intent = Intent(this, BleService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}
