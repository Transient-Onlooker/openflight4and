package com.example.openflight4and.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.openflight4and.model.FlightSession
import kotlinx.coroutines.flow.Flow

@Dao
interface FlightSessionDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSession(session: FlightSession): Long

    @Query("DELETE FROM flight_sessions")
    suspend fun deleteAllSessions()

    @Query("SELECT * FROM flight_sessions ORDER BY startTime DESC")
    fun getAllSessions(): Flow<List<FlightSession>>

    @Query("SELECT * FROM flight_sessions WHERE isCompleted = 1 ORDER BY startTime DESC LIMIT 5")
    fun getRecentCompletedSessions(): Flow<List<FlightSession>>

    @Query("SELECT COUNT(*) FROM flight_sessions WHERE isCompleted = 1")
    fun getTotalFlightsCount(): Flow<Int>

    @Query("SELECT SUM(distanceKm) FROM flight_sessions WHERE isCompleted = 1")
    fun getTotalDistance(): Flow<Int?> // Can be null if empty

    @Query("SELECT SUM(durationMinutes) FROM flight_sessions WHERE isCompleted = 1")
    fun getTotalFocusMinutes(): Flow<Int?>
}

@Database(entities = [FlightSession::class], version = 2, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun flightSessionDao(): FlightSessionDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE flight_sessions ADD COLUMN flightId TEXT")
                db.execSQL("CREATE UNIQUE INDEX index_flight_sessions_flightId ON flight_sessions(flightId)")
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "openflight_db"
                ).addMigrations(MIGRATION_1_2).build()
                INSTANCE = instance
                instance
            }
        }
    }
}
