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
    private val ALERT_THRESHOLD = 30.0
    private var lastTableUpdateTime = 0L
    private var dataCount = 0f
    private val entries = ArrayList<Entry>()
    private lateinit var tvLiveTemp: TextView
    private lateinit var tvLiveMeta: TextView
    private lateinit var tvLiveBattery: TextView

    // Kullanıcıya nereye kaydedeceğini soran dosya oluşturma penceresi
    private val createCsvFileLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        uri?.let { fileUri ->
            // Kullanıcı yer seçti ve onayladı, şimdi verileri bu URI'ye yazalım
            writeCsvDataToUri(fileUri)
        }
    }
    private fun loadFilteredData(filterPosition: Int) {
        lifecycleScope.launch(Dispatchers.IO) {
            val sharedPrefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)

            // DÜZELTME: "Tüm Zamanlar" seçiliyse kullanıcının limitini uygula,
            // ancak "Son 1 Saat" (1) veya "Son 24 Saat" (2) seçildiyse limitsiz (veya çok yüksek) al.
            val maxLimit = when (filterPosition) {
                1, 2 -> 10000  // Zaman filtrelerinde sınırları kaldırıyoruz
                else -> sharedPrefs.getInt("data_limit", 50)
            }

            val currentTime = System.currentTimeMillis()
            val startTime = when (filterPosition) {
                1 -> currentTime - (1L * 60 * 60 * 1000)      // Son 1 Saat
                2 -> currentTime - (24L * 60 * 60 * 1000)  // Son 24 Saat
                else -> 0L                                   // Tüm Zamanlar
            }

            val dataList = if (startTime == 0L) {
                database.sensorDao().getRecentSensors(maxLimit)
            } else {
                database.sensorDao().getSensorsByTimeRange(startTime, maxLimit)
            }

            withContext(Dispatchers.Main) {
                updateChartWithList(dataList)
                populateFullTable(dataList)
            }
        }
    }

    private fun updateTempColor(temp: Double) {
        val hexColor = when {
            temp < 36.0 -> "#63B3ED"
            temp < 37.5 -> "#4FD1C5"
            temp < 38.0 -> "#F6AD55"
            else -> "#F56565"
        }
        tvLiveTemp.setTextColor(android.graphics.Color.parseColor(hexColor))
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
            clampedPct <= 15 -> "#F56565" // Kritik düşük (Kırmızı)
            clampedPct <= 35 -> "#F6AD55" // Azalıyor (Turuncu)
            else -> "#68D391"             // Normal (Yeşil)
        }
        tvLiveBattery.setTextColor(Color.parseColor(colorHex))
    }
    private fun updateChartWithList(dataList: List<SensorData>) {
        runOnUiThread {
            entries.clear()
            dataCount = 0f

            // Veritabanından gelen liste eskiden yeniye doğruysa ters çevirebilirsin
            // veya olduğu gibi ekleyebilirsin:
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
                    writer.append("Tarih/Zaman,Sicaklik (C),Pil (%)\n")

                    allData.forEach { data: SensorData ->
                        writer.append("${data.timestamp},${data.temperature},$(clampedPct)\n")
                    }
                    writer.flush()
                }

                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Excel dosyası başarıyla kaydedildi!", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Kayıt hatası: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    private lateinit var batteryTextView: TextView
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        database = AppDatabase.getDatabase(this)
        lineChart = findViewById(R.id.tempChart)
        tvLiveTemp = findViewById(R.id.tvLiveTemp)
        tvLiveMeta = findViewById(R.id.tvLiveMeta)
        tvLiveBattery = findViewById(R.id.tvLiveBattery)
        batteryTextView = findViewById(R.id.tvLiveBattery)


        val btnExport = findViewById<Button>(R.id.btnExport)
        btnExport.setOnClickListener {
            exportDataToExcel()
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
                // Doğrudan ortak Download klasörünü hedefliyoruz
                val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                if (!downloadsDir.exists()) {
                    downloadsDir.mkdirs()
                }

                val fileName = "SensorData_${System.currentTimeMillis()}.csv"
                val file = java.io.File(downloadsDir, fileName)

                val writer = java.io.FileWriter(file)
                writer.append("Tarih/Zaman,Sicaklik (C),Pil (%)\n")

                allData.forEach { data: SensorData ->
                    writer.append("${data.timestamp},${data.temperature},${data.battery}\n")
                }
                writer.flush()
                writer.close()

                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Dosya İndirilenler'e kaydedildi:\n${file.name}", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Kayıt hatası: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    private fun setupChart() {
        val yAxis = lineChart.axisLeft // Sol Y eksenini al
        lineChart.apply {
            yAxis.axisMinimum = 15f // Alt sınır 20 derece
            yAxis.axisMaximum = 40f // Üst sınır 50 derece
            description.isEnabled = false
            setNoDataText("Veri bekleniyor...")
            xAxis.setDrawGridLines(false)
            axisRight.isEnabled = false
            // Grafiğin dokunmatik özelliklerini açalım
            setTouchEnabled(true)
            isDragEnabled = true
            setScaleEnabled(true)
        }
    }

    private fun observeDatabase() {
        lifecycleScope.launch {
            database.sensorDao().getAllData().collectLatest { sensorList: List<SensorData> ->
                if (sensorList.isNotEmpty()) {
                    // 1. Grafik ve Tablo önbelleğini temizle
                    entries.clear()
                    dataCount = 0f

                    // 2. Tüm geçmiş verileri grafiğe ekle
                    sensorList.forEach { data ->
                        entries.add(Entry(dataCount, data.temperature.toFloat()))
                        dataCount++
                    }

                    // 3. UI Güncellemeleri
                    runOnUiThread {
                        val latest = sensorList.last()
                        tvLiveTemp.text = String.format("%.2f °C", latest.temperature)
                        tvLiveMeta.text = "Saat: ${latest.timestamp}  |  RSSI: ${latest.battery} dBm"
                        updateTempColor(latest.temperature)
                        //updateBatteryUi(parsedBatteryPct)
                        refreshChartUI() // Grafiği güncelle

                        // 4. Tabloyu geçmiş verilerin TAMAMI ile doldur
                        populateFullTable(sensorList)
                    }
                }
            }
        }
    }

    // Tüm geçmiş verileri ekrana basan yardımcı fonksiyon:
    private fun populateFullTable(sensorList: List<SensorData>) {
        // Varsa tablonuzun (TableLayout/RecyclerView) eski görünümünü temizleyin
        // binding.tableLayout.removeAllViews() // Veya adapter.submitList(sensorList)

        sensorList.forEach { data ->
            updateTableWithHistory(data) // Geçmişteki tüm kayıtları tabloya tek tek ekler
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
    private fun updateChart(newTemp: Double) {
        runOnUiThread {
            entries.add(Entry(dataCount, newTemp.toFloat()))

            val dataSet: LineDataSet
            if (lineChart.data != null && lineChart.data.dataSetCount > 0) {
                dataSet = lineChart.data.getDataSetByIndex(0) as LineDataSet
                dataSet.values = entries
            } else {
                dataSet = LineDataSet(entries, "Sıcaklık (°C)").apply {
                    color = Color.BLUE
                    lineWidth = 2.5f

                    // Noktaları görünür yapan doğru ayarlar:
                    setDrawCircles(true)
                    setCircleColor(Color.RED)
                    circleRadius = 5f             // Noktaları biraz daha büyüttüm (5f)

                    // Hatalı olan satır yerine doğrusu:
                    setDrawCircleHole(true)       // Ortası delik olsun mu? Evet.
                    setCircleHoleColor(Color.WHITE)
                    circleHoleRadius = 2.5f       // Deliğin büyüklüğü

                    setDrawValues(false)
                    mode = LineDataSet.Mode.LINEAR
                }
                lineChart.data = LineData(dataSet)
            }

            lineChart.data.notifyDataChanged()
            lineChart.notifyDataSetChanged()
            lineChart.setVisibleXRangeMaximum(50f)
            lineChart.moveViewToX(dataCount)


            dataCount++
            lineChart.invalidate()
        }
    }
    private fun updateTableWithHistory(data: SensorData) {
        val tableLayout = findViewById<TableLayout>(R.id.historyTable) ?: return

        // Ayarlardan kullanıcının seçtiği limiti alıyoruz (Varsayılan: 50)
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
            newRow.addView(createCell("%%%d".format(data.battery), params))

            // Yeni veriyi en üste ekle
            tableLayout.addView(newRow, 0)

            // Tablo satır sayısını seçilen limit değerine göre sınırla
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
        BleService.attachBatteryTextView(findViewById(R.id.tvLiveBattery))
    }

    override fun onStop() {
        BleService.detachBatteryTextView()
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

    private fun startBleService() {
        val intent = Intent(this, BleService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}