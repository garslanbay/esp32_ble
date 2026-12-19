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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
