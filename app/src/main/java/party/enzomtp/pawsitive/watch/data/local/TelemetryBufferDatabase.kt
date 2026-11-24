package party.enzomtp.pawsitive.watch.data.local

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import party.enzomtp.pawsitive.watch.model.TelemetryPoint

/**
 * Local SQLite buffer on the watch to store heart rate & battery measurements during temporary
 * Wi-Fi / LTE disconnects and flush them in chronological order once connectivity is restored.
 */
class TelemetryBufferDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private var insertsSinceTrim = 0

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        try {
            db.enableWriteAheadLogging()
        } catch (_: Exception) {
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_BUFFER (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                heart_rate INTEGER NOT NULL,
                battery_percent INTEGER,
                measured_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS $IDX_MEASURED_AT ON $TABLE_BUFFER(measured_at_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE INDEX IF NOT EXISTS $IDX_MEASURED_AT ON $TABLE_BUFFER(measured_at_ms)")
        }
    }

    @Synchronized
    fun enqueue(point: TelemetryPoint): Int {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val values = ContentValues(3).apply {
                put("heart_rate", point.heartRate)
                if (point.batteryPercent != null) {
                    put("battery_percent", point.batteryPercent)
                } else {
                    putNull("battery_percent")
                }
                put("measured_at_ms", point.measuredAtMs)
            }
            db.insert(TABLE_BUFFER, null, values)

            // Periodically trim excess rows (every 50 inserts) instead of sorting the full table on every sample
            insertsSinceTrim++
            if (insertsSinceTrim >= TRIM_BATCH_INTERVAL) {
                insertsSinceTrim = 0
                db.execSQL(
                    """
                    DELETE FROM $TABLE_BUFFER
                    WHERE id <= (
                        SELECT id FROM $TABLE_BUFFER
                        ORDER BY id DESC
                        LIMIT 1 OFFSET $MAX_BUFFERED_SAMPLES
                    )
                    """.trimIndent()
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return countPendingLocked(db)
    }

    @Synchronized
    fun peekOldest(limit: Int = 50): List<TelemetryPoint> {
        val list = mutableListOf<TelemetryPoint>()
        val db = readableDatabase
        db.query(
            TABLE_BUFFER,
            arrayOf("id", "heart_rate", "battery_percent", "measured_at_ms"),
            null,
            null,
            null,
            null,
            "measured_at_ms ASC",
            limit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val hr = cursor.getInt(1)
                val bat = if (cursor.isNull(2)) null else cursor.getInt(2)
                val ts = cursor.getLong(3)
                list.add(TelemetryPoint(id = id, heartRate = hr, batteryPercent = bat, measuredAtMs = ts))
            }
        }
        return list
    }

    @Synchronized
    fun deleteByIds(ids: List<Long>): Int {
        if (ids.isEmpty()) return countPending()
        val db = writableDatabase
        val idList = ids.joinToString(",")
        db.execSQL("DELETE FROM $TABLE_BUFFER WHERE id IN ($idList)")
        return countPendingLocked(db)
    }

    @Synchronized
    fun countPending(): Int = countPendingLocked(readableDatabase)

    private fun countPendingLocked(db: SQLiteDatabase): Int {
        db.rawQuery("SELECT COUNT(*) FROM $TABLE_BUFFER", null).use { cursor ->
            if (cursor.moveToFirst()) {
                return cursor.getInt(0)
            }
        }
        return 0
    }

    companion object {
        private const val DB_NAME = "pawsitive_telemetry_buffer.db"
        private const val DB_VERSION = 2
        private const val TABLE_BUFFER = "telemetry_buffer"
        private const val IDX_MEASURED_AT = "idx_telemetry_buffer_measured_at"
        private const val MAX_BUFFERED_SAMPLES = 2000
        private const val TRIM_BATCH_INTERVAL = 50
    }
}
