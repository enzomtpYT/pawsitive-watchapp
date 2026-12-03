package party.enzomtp.pawsitive.watch.data.local

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import party.enzomtp.pawsitive.watch.model.HrvCalculator
import party.enzomtp.pawsitive.watch.model.TelemetryPoint

/**
 * Local SQLite buffer on the watch to store heart rate, battery, and optional HRV/RR-interval
 * measurements during temporary Wi-Fi / LTE disconnects and flush them in chronological order
 * once connectivity is restored.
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
        db.execSQL(CREATE_TABLE_V3_SQL)
        db.execSQL("CREATE INDEX IF NOT EXISTS $IDX_MEASURED_AT ON $TABLE_BUFFER(measured_at_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE INDEX IF NOT EXISTS $IDX_MEASURED_AT ON $TABLE_BUFFER(measured_at_ms)")
        }
        if (oldVersion < 3) {
            for (stmt in V2_TO_V3_MIGRATION_STATEMENTS) {
                try {
                    db.execSQL(stmt)
                } catch (_: Exception) {
                }
            }
        }
    }

    @Synchronized
    fun enqueue(point: TelemetryPoint): Int {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val rrJson = encodeRrIntervalsJson(point.rrIntervalsMs)
            val safeRmssd = HrvCalculator.sanitizeRmssdForWire(point.hrvRmssd)
            val values = ContentValues(5).apply {
                put("heart_rate", point.heartRate)
                if (point.batteryPercent != null) {
                    put("battery_percent", point.batteryPercent)
                } else {
                    putNull("battery_percent")
                }
                put("measured_at_ms", point.measuredAtMs)
                if (rrJson != null) {
                    put("rr_intervals_json", rrJson)
                } else {
                    putNull("rr_intervals_json")
                }
                if (safeRmssd != null) {
                    put("hrv_rmssd", safeRmssd)
                } else {
                    putNull("hrv_rmssd")
                }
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
                        LIMIT 1 OFFSET ?
                    )
                    """.trimIndent(),
                    arrayOf(MAX_BUFFERED_SAMPLES),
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
            arrayOf(
                "id",
                "heart_rate",
                "battery_percent",
                "measured_at_ms",
                "rr_intervals_json",
                "hrv_rmssd",
            ),
            null,
            null,
            null,
            null,
            "measured_at_ms ASC",
            limit.coerceAtLeast(1).toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val hr = cursor.getInt(1)
                val bat = if (cursor.isNull(2)) null else cursor.getInt(2)
                val ts = cursor.getLong(3)
                val rrJson = if (cursor.isNull(4)) null else cursor.getString(4)
                val rmssd = if (cursor.isNull(5)) null else cursor.getDouble(5)
                list.add(
                    TelemetryPoint(
                        id = id,
                        heartRate = hr,
                        batteryPercent = bat,
                        measuredAtMs = ts,
                        rrIntervalsMs = decodeRrIntervalsJson(rrJson),
                        hrvRmssd = rmssd,
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun deleteByIds(ids: List<Long>): Int {
        if (ids.isEmpty()) return countPending()
        val db = writableDatabase
        val batches = buildDeleteBatchPlan(ids, DELETE_CHUNK_SIZE)
        db.beginTransactionNonExclusive()
        try {
            for ((whereClause, whereArgs) in batches) {
                db.delete(TABLE_BUFFER, whereClause, whereArgs)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return countPendingLocked(db)
    }

    @Synchronized
    fun deleteUpToMeasuredAt(maxMeasuredAtMs: Long): Int {
        if (maxMeasuredAtMs <= 0L) return countPending()
        val db = writableDatabase
        db.delete(TABLE_BUFFER, "measured_at_ms <= ?", arrayOf(maxMeasuredAtMs.toString()))
        return countPendingLocked(db)
    }

    @Synchronized
    fun clearAll(): Int {
        val db = writableDatabase
        db.delete(TABLE_BUFFER, null, null)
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
        const val DB_VERSION = 3
        const val TABLE_BUFFER = "telemetry_buffer"
        private const val IDX_MEASURED_AT = "idx_telemetry_buffer_measured_at"
        private const val MAX_BUFFERED_SAMPLES = 2000
        private const val TRIM_BATCH_INTERVAL = 50
        const val DELETE_CHUNK_SIZE = 500

        val CREATE_TABLE_V3_SQL = """
            CREATE TABLE $TABLE_BUFFER (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                heart_rate INTEGER NOT NULL,
                battery_percent INTEGER,
                measured_at_ms INTEGER NOT NULL,
                rr_intervals_json TEXT,
                hrv_rmssd REAL
            )
        """.trimIndent()

        val V2_TO_V3_MIGRATION_STATEMENTS: List<String> = listOf(
            "ALTER TABLE $TABLE_BUFFER ADD COLUMN rr_intervals_json TEXT",
            "ALTER TABLE $TABLE_BUFFER ADD COLUMN hrv_rmssd REAL",
        )

        fun encodeRrIntervalsJson(intervalsMs: List<Double>?): String? {
            if (intervalsMs.isNullOrEmpty()) return null
            val valid = HrvCalculator.filterValidIntervals(intervalsMs)
            if (valid.isEmpty()) return null
            val arr = JSONArray()
            for (v in valid) {
                arr.put(v)
            }
            return arr.toString()
        }

        fun decodeRrIntervalsJson(rawJson: String?): List<Double>? {
            if (rawJson.isNullOrBlank()) return null
            return try {
                val arr = JSONArray(rawJson)
                val parsed = ArrayList<Double>(arr.length())
                for (i in 0 until arr.length()) {
                    val v = arr.optDouble(i, Double.NaN)
                    if (v.isFinite()) parsed.add(v)
                }
                HrvCalculator.filterValidIntervals(parsed).takeIf { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Builds chunked parameterized `WHERE` clauses (`id IN (?,?,...)`) + bind arguments so
         * deletions never interpolate raw SQL and stay well below SQLite's 999-parameter ceiling.
         */
        fun buildDeleteBatchPlan(
            ids: List<Long>,
            chunkSize: Int = DELETE_CHUNK_SIZE,
        ): List<Pair<String, Array<String>>> {
            if (ids.isEmpty()) return emptyList()
            val safeChunk = chunkSize.coerceIn(1, 900)
            return ids.chunked(safeChunk).map { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                val args = chunk.map { it.toString() }.toTypedArray()
                "id IN ($placeholders)" to args
            }
        }
    }
}
