package party.enzomtp.pawsitive.watch.data.local

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

data class MoodCheckInPayload(
    val id: String,
    val score: Int,
    val timestampMs: Long,
    val tags: List<String> = emptyList(),
    val note: String = "",
)

/**
 * Local WAL-backed SQLite queue persisting wrist quick mood check-ins when the companion phone
 * is temporarily out of Bluetooth range, draining them chronologically upon reconnect.
 */
class PendingMoodQueue(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        try {
            db.enableWriteAheadLogging()
        } catch (_: Exception) {
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(CREATE_TABLE_SQL)
        db.execSQL("CREATE INDEX IF NOT EXISTS $IDX_TIMESTAMP ON $TABLE_PENDING_MOODS(timestamp_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Initial v1 schema
    }

    @Synchronized
    fun enqueue(payload: MoodCheckInPayload): Int {
        if (payload.id.isBlank() || payload.score !in 1..5) return countPending()
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val values = ContentValues(5).apply {
                put("id", payload.id.trim())
                put("score", payload.score)
                put("timestamp_ms", payload.timestampMs)
                put("tags_json", encodeTagsJson(payload.tags))
                put("note", payload.note.trim().take(MAX_NOTE_LENGTH))
            }
            db.insertWithOnConflict(TABLE_PENDING_MOODS, null, values, SQLiteDatabase.CONFLICT_REPLACE)

            // Cap offline mood queue to avoid unbounded storage
            db.execSQL(
                """
                DELETE FROM $TABLE_PENDING_MOODS
                WHERE id NOT IN (
                    SELECT id FROM $TABLE_PENDING_MOODS
                    ORDER BY timestamp_ms DESC
                    LIMIT ?
                )
                """.trimIndent(),
                arrayOf(MAX_QUEUED_MOODS),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return countPendingLocked(db)
    }

    @Synchronized
    fun peekOldest(limit: Int = 50): List<MoodCheckInPayload> {
        val list = mutableListOf<MoodCheckInPayload>()
        val db = readableDatabase
        db.query(
            TABLE_PENDING_MOODS,
            arrayOf("id", "score", "timestamp_ms", "tags_json", "note"),
            null,
            null,
            null,
            null,
            "timestamp_ms ASC",
            limit.coerceAtLeast(1).toString(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val score = cursor.getInt(1)
                val ts = cursor.getLong(2)
                val tags = decodeTagsJson(cursor.getString(3))
                val note = cursor.getString(4) ?: ""
                if (id.isNotBlank() && score in 1..5) {
                    list.add(
                        MoodCheckInPayload(
                            id = id,
                            score = score,
                            timestampMs = ts,
                            tags = tags,
                            note = note,
                        )
                    )
                }
            }
        }
        return list
    }

    @Synchronized
    fun deleteByIds(ids: List<String>): Int {
        if (ids.isEmpty()) return countPending()
        val db = writableDatabase
        val batches = buildDeleteBatchPlan(ids)
        db.beginTransactionNonExclusive()
        try {
            for ((whereClause, whereArgs) in batches) {
                db.delete(TABLE_PENDING_MOODS, whereClause, whereArgs)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return countPendingLocked(db)
    }

    @Synchronized
    fun clearAll(): Int {
        val db = writableDatabase
        db.delete(TABLE_PENDING_MOODS, null, null)
        return countPendingLocked(db)
    }

    @Synchronized
    fun countPending(): Int = countPendingLocked(readableDatabase)

    private fun countPendingLocked(db: SQLiteDatabase): Int {
        db.rawQuery("SELECT COUNT(*) FROM $TABLE_PENDING_MOODS", null).use { cursor ->
            if (cursor.moveToFirst()) return cursor.getInt(0)
        }
        return 0
    }

    data class MoodDrainOutcome(
        val sentCount: Int,
        val remainingCount: Int,
    )

    companion object {
        private const val DB_NAME = "pawsitive_pending_moods.db"
        const val DB_VERSION = 1
        const val TABLE_PENDING_MOODS = "pending_moods"
        private const val IDX_TIMESTAMP = "idx_pending_moods_ts"
        private const val MAX_QUEUED_MOODS = 200
        const val MAX_NOTE_LENGTH = 500
        const val DELETE_CHUNK_SIZE = 200

        val CREATE_TABLE_SQL = """
            CREATE TABLE $TABLE_PENDING_MOODS (
                id TEXT PRIMARY KEY,
                score INTEGER NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                tags_json TEXT NOT NULL,
                note TEXT NOT NULL
            )
        """.trimIndent()

        fun encodeTagsJson(tags: List<String>): String {
            val arr = JSONArray()
            for (tag in tags.map { it.trim().take(48) }.filter { it.isNotEmpty() }.distinct().take(20)) {
                arr.put(tag)
            }
            return arr.toString()
        }

        fun decodeTagsJson(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                val out = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty() && v !in out) out.add(v)
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun buildDeleteBatchPlan(
            ids: List<String>,
            chunkSize: Int = DELETE_CHUNK_SIZE,
        ): List<Pair<String, Array<String>>> {
            val clean = ids.map { it.trim() }.filter { it.isNotEmpty() }
            if (clean.isEmpty()) return emptyList()
            val safeChunk = chunkSize.coerceIn(1, 500)
            return clean.chunked(safeChunk).map { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                "id IN ($placeholders)" to chunk.toTypedArray()
            }
        }

        /**
         * Pure testable helper draining queued wrist mood check-ins in FIFO order, deleting ONLY
         * rows confirmed sent to a connected phone node.
         */
        suspend fun drainMoodQueue(
            peekOldest: suspend (Int) -> List<MoodCheckInPayload>,
            sendToPhone: suspend (MoodCheckInPayload) -> Boolean,
            deleteIds: suspend (List<String>) -> Int,
            countPending: suspend () -> Int,
            batchSize: Int = 50,
            maxBatches: Int = 5,
        ): MoodDrainOutcome {
            var totalSent = 0
            var remaining = countPending()
            var batches = 0

            while (batches < maxBatches) {
                val items = peekOldest(batchSize)
                if (items.isEmpty()) {
                    remaining = 0
                    break
                }
                val deliveredIds = mutableListOf<String>()
                var stopped = false
                for (item in items) {
                    if (sendToPhone(item)) {
                        deliveredIds.add(item.id)
                        totalSent++
                    } else {
                        stopped = true
                        break
                    }
                }
                if (deliveredIds.isNotEmpty()) {
                    remaining = deleteIds(deliveredIds)
                }
                batches++
                if (stopped) break
            }

            return MoodDrainOutcome(sentCount = totalSent, remainingCount = remaining)
        }
    }
}
