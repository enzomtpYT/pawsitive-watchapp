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
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS $TABLE_BUFFER")
        onCreate(db)
    }

    @Synchronized
    fun enqueue(point: TelemetryPoint) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("heart_rate", point.heartRate)
            if (point.batteryPercent != null) {
                put("battery_percent", point.batteryPercent)
            } else {
                putNull("battery_percent")
            }
            put("measured_at_ms", point.measuredAtMs)
        }
        db.insert(TABLE_BUFFER, null, values)

        // Cap buffer to 2000 samples to bound watch flash memory usage
        db.execSQL(
            """
            DELETE FROM $TABLE_BUFFER
            WHERE id NOT IN (
                SELECT id FROM $TABLE_BUFFER ORDER BY measured_at_ms DESC LIMIT 2000
            )
            """.trimIndent()
        )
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
    fun deleteByIds(ids: List<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        val idList = ids.joinToString(",")
        db.execSQL("DELETE FROM $TABLE_BUFFER WHERE id IN ($idList)")
    }

    @Synchronized
    fun countPending(): Int {
        val db = readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM $TABLE_BUFFER", null).use { cursor ->
            if (cursor.moveToFirst()) {
                return cursor.getInt(0)
            }
        }
        return 0
    }

    companion object {
        private const val DB_NAME = "pawsitive_telemetry_buffer.db"
        private const val DB_VERSION = 1
        private const val TABLE_BUFFER = "telemetry_buffer"
    }
}
