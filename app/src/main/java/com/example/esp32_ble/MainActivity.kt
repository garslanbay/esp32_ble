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
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import com.github.mikephil.charting.charts.LineChart
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.ArrayList

class MainActivity : AppCompatActivity() {

    private lateinit var database: AppDatabase
    private lateinit var lineChart: LineChart
    private val ALERT_THRESHOLD = 30.0
    private var lastTableUpdateTime = 0L
    private var dataCount = 0f
    private val entries = ArrayList<Entry>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        database = AppDatabase.getDatabase(this)
        lineChart = findViewById(R.id.tempChart)

        setupChart()
        observeDatabase()
        checkPermissions()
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
                    // 1. Önce grafiği tamamen temizleyip baştan dolduralım (Açılış verileri için)
                    entries.clear()
                    dataCount = 0f

                    // 2. Tüm geçmiş verileri grafiğe ekle
                    sensorList.forEach { data ->
                        entries.add(Entry(dataCount, data.temperature.toFloat()))
                        dataCount++
                    }

                    // 3. UI Güncellemesi (Main Thread'de olduğumuzdan emin olalım)
                    runOnUiThread {
                        refreshChartUI() // Grafiği tazeleyen yardımcı fonksiyon

                        // 4. Tabloya sadece en son gelen veriyi ekle (Sadece 10 saniyede bir)
                        val sonVeri = sensorList.last() // ASC çektiğimiz için en yeni veri 'last()' oldu
                        val currentTime = System.currentTimeMillis()
                        if (currentTime - lastTableUpdateTime > 10000) {
                            updateTableWithHistory(sonVeri)
                            lastTableUpdateTime = currentTime
                        }
                    }
                }
            }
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
        lineChart.setVisibleXRangeMaximum(100f)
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
            lineChart.setVisibleXRangeMaximum(100f)
            lineChart.moveViewToX(dataCount)


            dataCount++
            lineChart.invalidate()
        }
    }
    private fun updateTableWithHistory(data: SensorData) {
        val tableLayout = findViewById<TableLayout>(R.id.historyTable) ?: return
        runOnUiThread {
            val newRow = TableRow(this).apply {
                setPadding(0, 16, 0, 16)
                // Zebra deseni: Satırları ayırmak için
                setBackgroundColor(if (tableLayout.childCount % 2 == 0) Color.parseColor("#F5F5F5") else Color.WHITE)
            }

            val params = TableRow.LayoutParams(0, TableRow.LayoutParams.WRAP_CONTENT, 1f)

            newRow.addView(createCell(data.timestamp, params))
            newRow.addView(createCell("%.1f°C".format(data.temperature), params, true))
            newRow.addView(createCell("%%%d".format(data.battery), params))

            // Yeni veriyi en üste ekle
            tableLayout.addView(newRow, 0)

            // Tabloyu 15 satırla sınırla
            if (tableLayout.childCount > 15) {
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