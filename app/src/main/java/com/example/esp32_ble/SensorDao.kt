package com.example.esp32_ble

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow // Bunu ekledik

@Dao
interface SensorDao {
    @Insert
    suspend fun insert(data: SensorData)

    // ORDER BY id ASC yaptık: Grafik için veriler 1,2,3... diye gitmeli
    @Query("SELECT * FROM sensor_table ORDER BY id ASC")
    fun getAllData(): Flow<List<SensorData>>

    // Dışa aktarma ve limitli gösterim için BU METOT ŞARTTIR:
    @Query("SELECT * FROM sensor_table ORDER BY id DESC LIMIT :limit")
    suspend fun getRecentSensors(limit: Int): List<SensorData>
    @Query("SELECT * FROM sensor_table WHERE timestamp >= :startTimestamp ORDER BY id DESC LIMIT :limit")
    suspend fun getSensorsByTimeRange(startTimestamp: String, limit: Int): List<SensorData>

}