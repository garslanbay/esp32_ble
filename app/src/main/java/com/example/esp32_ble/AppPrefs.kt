package com.example.esp32_ble

import android.content.Context

// Uygulama genelindeki kullanıcı ayarlarını ("AppPrefs" SharedPreferences) yönetir
object AppPrefs {
    const val PREFS_NAME = "AppPrefs"
    const val KEY_DATA_LIMIT = "data_limit"
    const val KEY_ALARM_THRESHOLD = "alarm_threshold"
    const val KEY_SIM_TEMP = "sim_temp"
    const val KEY_SIM_BATTERY_PCT = "sim_battery_pct"
    const val KEY_SIM_BATTERY_MV = "sim_battery_mv"

    const val DEFAULT_DATA_LIMIT = 50
    const val DEFAULT_ALARM_THRESHOLD = 38.0
    const val MIN_ALARM_THRESHOLD = 0.0
    const val MAX_ALARM_THRESHOLD = 85.0   // sensörden kabul edilen üst sınır

    // Simülasyon ekranındaki son girilen değerler (sayfadan çıkıp girinince korunur)
    const val DEFAULT_SIM_TEMP = 38.5
    const val DEFAULT_SIM_BATTERY_PCT = 90
    const val DEFAULT_SIM_BATTERY_MV = 4100

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getAlarmThreshold(context: Context): Double =
        prefs(context).getFloat(KEY_ALARM_THRESHOLD, DEFAULT_ALARM_THRESHOLD.toFloat()).toDouble()

    fun setAlarmThreshold(context: Context, value: Double) {
        val clamped = value.coerceIn(MIN_ALARM_THRESHOLD, MAX_ALARM_THRESHOLD)
        prefs(context).edit().putFloat(KEY_ALARM_THRESHOLD, clamped.toFloat()).apply()
    }

    fun getDataLimit(context: Context): Int =
        prefs(context).getInt(KEY_DATA_LIMIT, DEFAULT_DATA_LIMIT)

    fun getSimTemp(context: Context): Double =
        prefs(context).getFloat(KEY_SIM_TEMP, DEFAULT_SIM_TEMP.toFloat()).toDouble()

    fun setSimTemp(context: Context, value: Double) {
        prefs(context).edit().putFloat(KEY_SIM_TEMP, value.toFloat()).apply()
    }

    fun getSimBatteryPct(context: Context): Int =
        prefs(context).getInt(KEY_SIM_BATTERY_PCT, DEFAULT_SIM_BATTERY_PCT)

    fun setSimBatteryPct(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_SIM_BATTERY_PCT, value).apply()
    }

    fun getSimBatteryMv(context: Context): Int =
        prefs(context).getInt(KEY_SIM_BATTERY_MV, DEFAULT_SIM_BATTERY_MV)

    fun setSimBatteryMv(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_SIM_BATTERY_MV, value).apply()
    }
}
