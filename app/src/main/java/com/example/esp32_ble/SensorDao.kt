package com.example.esp32_ble

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SensorDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(data: SensorData)

    @Query("SELECT * FROM sensor_table ORDER BY id DESC")
    fun getAllData(): Flow<List<SensorData>>

    @Query("SELECT * FROM sensor_table ORDER BY id DESC")
    suspend fun getAllDataSync(): List<SensorData>

    @Query("DELETE FROM sensor_table")
    suspend fun deleteAll()
}
