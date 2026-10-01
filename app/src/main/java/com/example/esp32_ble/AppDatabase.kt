package com.example.esp32_ble

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import android.content.Context
@Database(entities = [SensorData::class], version = 2) // Versiyonu 1'den 2'ye çıkardık
abstract class AppDatabase : RoomDatabase() {
    abstract fun sensorDao(): SensorDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "sensor_database"
                )
                    .fallbackToDestructiveMigration() // Yapı değiştiyse eskiyi sil, yeniyi kur
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}