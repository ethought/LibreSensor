package com.libresensor.app.data

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.libresensor.app.protocol.Reading

data class StoredReading(
    val dbId: Long,
    val reading: Reading
)

class ReadingStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    "readings.db",
    null,
    DATABASE_VERSION
) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE readings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                sensor_serial TEXT NOT NULL,
                record_id INTEGER NOT NULL,
                measured_at INTEGER NOT NULL,
                mgdl INTEGER NOT NULL,
                trend_rate REAL NOT NULL DEFAULT 0,
                trend_arrow INTEGER NOT NULL DEFAULT 3,
                quality TEXT NOT NULL,
                is_history INTEGER NOT NULL,
                wear_minutes INTEGER NOT NULL,
                sensor_start INTEGER NOT NULL,
                raw TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                upload_state INTEGER NOT NULL DEFAULT 0,
                attempts INTEGER NOT NULL DEFAULT 0,
                last_error TEXT,
                UNIQUE(sensor_serial, record_id)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_readings_pending ON readings(upload_state, measured_at)")
        db.execSQL("CREATE INDEX idx_readings_measured_at ON readings(measured_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_readings_measured_at ON readings(measured_at)")
        }
    }

    @Synchronized
    fun insert(reading: Reading): Boolean {
        val values = ContentValues().apply {
            put("sensor_serial", reading.sensorSerial)
            put("record_id", reading.recordId)
            put("measured_at", reading.measuredAt)
            put("mgdl", reading.mgdl)
            put("trend_rate", reading.trendRate)
            put("trend_arrow", reading.trendArrow)
            put("quality", reading.quality)
            put("is_history", if (reading.isHistory) 1 else 0)
            put("wear_minutes", reading.wearMinutes)
            put("sensor_start", reading.sensorStartEpoch)
            put("raw", reading.raw)
            put("created_at", System.currentTimeMillis())
            put("upload_state", 0)
            put("attempts", 0)
        }
        return writableDatabase.insertWithOnConflict(
            "readings",
            null,
            values,
            SQLiteDatabase.CONFLICT_IGNORE
        ) != -1L
    }

    @Synchronized
    fun pending(limit: Int = 50): List<StoredReading> {
        val result = ArrayList<StoredReading>()
        readableDatabase.query(
            "readings",
            null,
            "upload_state = 0",
            null,
            null,
            null,
            "measured_at ASC",
            limit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val reading = Reading(
                    sensorSerial = cursor.getString(cursor.getColumnIndexOrThrow("sensor_serial")),
                    recordId = cursor.getInt(cursor.getColumnIndexOrThrow("record_id")),
                    measuredAt = cursor.getLong(cursor.getColumnIndexOrThrow("measured_at")),
                    mgdl = cursor.getInt(cursor.getColumnIndexOrThrow("mgdl")),
                    trendRate = cursor.getDouble(cursor.getColumnIndexOrThrow("trend_rate")),
                    trendArrow = cursor.getInt(cursor.getColumnIndexOrThrow("trend_arrow")),
                    quality = cursor.getString(cursor.getColumnIndexOrThrow("quality")),
                    isHistory = cursor.getInt(cursor.getColumnIndexOrThrow("is_history")) != 0,
                    wearMinutes = cursor.getInt(cursor.getColumnIndexOrThrow("wear_minutes")),
                    sensorStartEpoch = cursor.getLong(cursor.getColumnIndexOrThrow("sensor_start")),
                    raw = cursor.getString(cursor.getColumnIndexOrThrow("raw"))
                )
                result.add(
                    StoredReading(
                        dbId = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                        reading = reading
                    )
                )
            }
        }
        return result
    }

    @Synchronized
    fun pendingCount(): Int {
        return DatabaseUtils.longForQuery(
            readableDatabase,
            "SELECT COUNT(*) FROM readings WHERE upload_state = 0",
            null
        ).toInt()
    }

    @Synchronized
    fun markUploaded(dbIds: List<Long>) {
        if (dbIds.isEmpty()) return
        val placeholders = dbIds.joinToString(",") { "?" }
        writableDatabase.execSQL(
            "UPDATE readings SET upload_state = 1, last_error = NULL WHERE id IN ($placeholders)",
            idsArgs(dbIds)
        )
    }

    @Synchronized
    fun markFailed(dbIds: List<Long>, error: String) {
        if (dbIds.isEmpty()) return
        val placeholders = dbIds.joinToString(",") { "?" }
        val args = (listOf<Any?>(error) + idsArgs(dbIds).toList()).toTypedArray()
        writableDatabase.execSQL(
            "UPDATE readings SET attempts = attempts + 1, last_error = ? WHERE id IN ($placeholders)",
            args
        )
    }

    @Synchronized
    fun quarantine(dbIds: List<Long>, error: String) {
        if (dbIds.isEmpty()) return
        val placeholders = dbIds.joinToString(",") { "?" }
        val args = (listOf<Any?>(error) + idsArgs(dbIds).toList()).toTypedArray()
        writableDatabase.execSQL(
            "UPDATE readings SET upload_state = 2, attempts = attempts + 1, last_error = ? WHERE id IN ($placeholders)",
            args
        )
    }

    @Synchronized
    fun readingsSince(sinceEpochMs: Long, includeWarmup: Boolean = false): List<Reading> {
        val result = ArrayList<Reading>()
        val selection = if (includeWarmup) {
            "measured_at >= ? AND quality IN ('ok', 'warmup') AND mgdl > 0"
        } else {
            "measured_at >= ? AND quality = 'ok' AND mgdl > 0"
        }
        readableDatabase.query(
            "readings",
            null,
            selection,
            arrayOf(sinceEpochMs.toString()),
            null,
            null,
            "measured_at ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(readCursorRow(cursor))
            }
        }
        return result
    }

    @Synchronized
    fun latestReading(includeWarmup: Boolean = true): Reading? {
        val selection = if (includeWarmup) {
            "quality IN ('ok', 'warmup') AND mgdl > 0"
        } else {
            "quality = 'ok' AND mgdl > 0"
        }
        readableDatabase.query(
            "readings",
            null,
            selection,
            null,
            null,
            null,
            "measured_at DESC",
            "1"
        ).use { cursor ->
            return if (cursor.moveToFirst()) readCursorRow(cursor) else null
        }
    }

    @Synchronized
    fun latestWearMinutes(): Int? {
        readableDatabase.query(
            "readings",
            arrayOf("wear_minutes"),
            "quality != 'test'",
            null,
            null,
            null,
            "measured_at DESC",
            "1"
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else null
        }
    }

    private fun readCursorRow(cursor: android.database.Cursor): Reading = Reading(
        sensorSerial = cursor.getString(cursor.getColumnIndexOrThrow("sensor_serial")),
        recordId = cursor.getInt(cursor.getColumnIndexOrThrow("record_id")),
        measuredAt = cursor.getLong(cursor.getColumnIndexOrThrow("measured_at")),
        mgdl = cursor.getInt(cursor.getColumnIndexOrThrow("mgdl")),
        trendRate = cursor.getDouble(cursor.getColumnIndexOrThrow("trend_rate")),
        trendArrow = cursor.getInt(cursor.getColumnIndexOrThrow("trend_arrow")),
        quality = cursor.getString(cursor.getColumnIndexOrThrow("quality")),
        isHistory = cursor.getInt(cursor.getColumnIndexOrThrow("is_history")) != 0,
        wearMinutes = cursor.getInt(cursor.getColumnIndexOrThrow("wear_minutes")),
        sensorStartEpoch = cursor.getLong(cursor.getColumnIndexOrThrow("sensor_start")),
        raw = cursor.getString(cursor.getColumnIndexOrThrow("raw"))
    )

    private fun idsArgs(ids: List<Long>): Array<Any?> = ids.map { it as Any? }.toTypedArray()

    companion object {
        private const val DATABASE_VERSION = 2
    }
}
