package com.example.esp32_ble

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class AlarmActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }

        setContentView(R.layout.activity_alarm)

        val temp = intent.getDoubleExtra(BleService.EXTRA_ALARM_TEMP, 0.0)
        val tvAlarmTemp = findViewById<TextView>(R.id.tvAlarmTemp)
        val btnDismissAlarm = findViewById<Button>(R.id.btnDismissAlarm)

        tvAlarmTemp.text = String.format("%.2f °C", temp)

        btnDismissAlarm.setOnClickListener {
            BleService.stopAlarmFromActivity(this)
            finish()
        }
    }
}
