package com.example.esp32_ble

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SensorDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(data: SensorData)

    @Delete
    suspend fun delete(data: SensorData)

    @Query("SELECT * FROM sensor_table ORDER BY id DESC")
    fun getAllData(): Flow<List<SensorData>>

    @Query("SELECT * FROM sensor_table ORDER BY id DESC")
    suspend fun getAllDataSync(): List<SensorData>

    @Query("SELECT * FROM sensor_table ORDER BY id DESC LIMIT :limit")
    suspend fun getRecentSensors(limit: Int): List<SensorData>

    @Query("SELECT * FROM sensor_table WHERE timestamp BETWEEN :startTime AND :endTime ORDER BY id DESC")
    suspend fun getSensorsByTimeRange(startTime: String, endTime: String): List<SensorData>

    @Query("SELECT * FROM sensor_table ORDER BY id DESC LIMIT 1")
    suspend fun getLatestData(): SensorData?

    @Query("DELETE FROM sensor_table")
    suspend fun deleteAll()
}
