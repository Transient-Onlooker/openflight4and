package com.example.openflight4and.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.openflight4and.model.FlightSession
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val databaseName = "flight-history-migration-test.db"
    private lateinit var database: AppDatabase

    @Before
    fun createVersionOneDatabase() {
        context.deleteDatabase(databaseName)
        context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL(
                """CREATE TABLE flight_sessions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    flightNumber TEXT NOT NULL,
                    originIata TEXT NOT NULL,
                    originName TEXT NOT NULL,
                    destinationIata TEXT NOT NULL,
                    destinationName TEXT NOT NULL,
                    seatNumber TEXT,
                    focusCategory TEXT,
                    distanceKm INTEGER NOT NULL,
                    durationMinutes INTEGER NOT NULL,
                    startTime INTEGER NOT NULL,
                    endTime INTEGER NOT NULL,
                    isCompleted INTEGER NOT NULL,
                    notes TEXT
                )""".trimIndent()
            )
            db.execSQL(
                """INSERT INTO flight_sessions
                    (id, flightNumber, originIata, originName, destinationIata, destinationName,
                     seatNumber, focusCategory, distanceKm, durationMinutes, startTime, endTime,
                     isCompleted, notes)
                    VALUES (17, 'OF123', 'ICN', 'Seoul', 'NRT', 'Tokyo', NULL, NULL,
                            1150, 120, 1000, 8200, 1, 'legacy row')""".trimIndent()
            )
            db.version = 1
        }
        database = Room.databaseBuilder(context, AppDatabase::class.java, databaseName)
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun closeDatabase() {
        if (::database.isInitialized) database.close()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun migrationPreservesVersionOneRowAndAddsNullFlightId() = runBlocking {
        val rows = database.flightSessionDao().getAllSessions().first()

        assertEquals(1, rows.size)
        assertEquals(17L, rows.single().id)
        assertEquals("OF123", rows.single().flightNumber)
        assertEquals("legacy row", rows.single().notes)
        assertNull(rows.single().flightId)
    }

    @Test
    fun duplicateNonNullFlightIdIsIgnored() = runBlocking {
        val dao = database.flightSessionDao()
        val firstId = dao.insertSession(session(flightId = "123e4567-e89b-12d3-a456-426614174000"))
        val duplicateId = dao.insertSession(
            session(flightId = "123e4567-e89b-12d3-a456-426614174000", flightNumber = "DIFFERENT")
        )

        assertEquals(true, firstId > 0)
        assertEquals(-1L, duplicateId)
        val rows = dao.getAllSessions().first()
        assertEquals(2, rows.size)
        assertEquals("OF123", rows.single { it.flightId != null }.flightNumber)
    }

    private fun session(flightId: String, flightNumber: String = "OF123") = FlightSession(
        flightNumber = flightNumber,
        originIata = "ICN",
        originName = "Seoul",
        destinationIata = "NRT",
        destinationName = "Tokyo",
        seatNumber = null,
        focusCategory = null,
        distanceKm = 1150,
        durationMinutes = 120,
        startTime = 1000,
        endTime = 8200,
        isCompleted = true,
        flightId = flightId
    )
}
