package com.example.esp32_ble

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class AlarmActivity : AppCompatActivity() {

    private var alarmDismissed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContentView(R.layout.activity_alarm)

        val temp = intent.getDoubleExtra("EXTRA_TEMP", 0.0)
        val tvTitle = findViewById<TextView>(R.id.tvAlarmTitle)
        val tvTemp = findViewById<TextView>(R.id.tvAlarmTemp)
        val btnDismiss = findViewById<Button>(R.id.btnDismissAlarm)
        val rootView = findViewById<View>(android.R.id.content)

        tvTitle.text = "YÜKSEK SICAKLIK ALARMI"
        tvTemp.text = String.format(Locale.getDefault(), "%.2f °C", temp)

        btnDismiss.setOnClickListener {
            dismissAlarm()
        }

        rootView.setOnClickListener {
            dismissAlarm()
        }
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        if (event?.action == MotionEvent.ACTION_DOWN) {
            dismissAlarm()
            return true
        }
        return super.onTouchEvent(event)
    }

    private fun dismissAlarm() {
        if (alarmDismissed) return
        alarmDismissed = true

        val stopIntent = Intent(this, BleService::class.java).apply {
            action = "com.example.esp32_ble.ACTION_STOP_ALARM"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(stopIntent)
        } else {
            startService(stopIntent)
        }
        finish()
    }
}
