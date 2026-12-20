package com.example.esp32_ble

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "sensor_table")
data class SensorData(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val temperature: Double,
    val battery: Int?,
    @ColumnInfo(name = "battery_mv") val batteryMv: Int? = null,
    val timestamp: String
)
