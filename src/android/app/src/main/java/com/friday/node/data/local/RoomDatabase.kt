package com.friday.node.data.local

import com.friday.node.ml.MlRepository
import com.friday.node.ml.SqliteMlRepository
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.friday.node.utils.CryptoUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

class RoomDatabase private constructor(private val context: Context) : SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    // Single-threaded serialized DB dispatcher guarantees ordered Welford persistence under rapid sensor updates.
    private val dbScope = CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor().asCoroutineDispatcher())

    companion object {
        private const val DATABASE_NAME = "friday_local.db"
        private const val DATABASE_VERSION = 5
        private const val TABLE_EVENTS = "events"
        private const val TABLE_PERSONAL_BASELINE = "personal_baseline"
        private const val TABLE_APP_ITEMS = "app_items"

        private const val KEY_MESSAGE_ID = "message_id"
        private const val KEY_TYPE = "type"
        private const val KEY_PAYLOAD = "payload"
        private const val KEY_TIMESTAMP = "timestamp"

        private const val KEY_METRIC_NAME = "metric_name"
        private const val KEY_ROLLING_MEAN = "rolling_mean"
        private const val KEY_ROLLING_M2 = "rolling_m2"
        private const val KEY_ROLLING_STD = "rolling_std"
        private const val KEY_SAMPLE_COUNT = "sample_count"
        private const val KEY_LAST_UPDATED = "last_updated"

        private const val KEY_ITEM_ID = "id"
        private const val KEY_ITEM_CATEGORY = "category"
        private const val KEY_ITEM_TITLE = "title"
        private const val KEY_ITEM_STATUS = "status"
        private const val KEY_ITEM_CREATED_AT = "created_at"

        @Volatile
        private var instance: RoomDatabase? = null

        fun getInstance(context: Context): RoomDatabase {
            return instance ?: synchronized(this) {
                instance ?: RoomDatabase(context.applicationContext).also { instance = it }
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        val createEventsTableQuery = """
            CREATE TABLE IF NOT EXISTS $TABLE_EVENTS (
                $KEY_MESSAGE_ID TEXT PRIMARY KEY,
                $KEY_TYPE TEXT,
                $KEY_PAYLOAD TEXT,
                $KEY_TIMESTAMP INTEGER
            )
        """.trimIndent()
        db.execSQL(createEventsTableQuery)

        val createBaselineTableQuery = """
            CREATE TABLE IF NOT EXISTS $TABLE_PERSONAL_BASELINE (
                $KEY_METRIC_NAME TEXT PRIMARY KEY,
                $KEY_ROLLING_MEAN REAL,
                $KEY_ROLLING_M2 REAL,
                $KEY_ROLLING_STD REAL,
                $KEY_SAMPLE_COUNT INTEGER,
                $KEY_LAST_UPDATED INTEGER
            )
        """.trimIndent()
        db.execSQL(createBaselineTableQuery)

        val createItemsTableQuery = """
            CREATE TABLE IF NOT EXISTS $TABLE_APP_ITEMS (
                $KEY_ITEM_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $KEY_ITEM_CATEGORY TEXT,
                $KEY_ITEM_TITLE TEXT,
                $KEY_ITEM_STATUS TEXT,
                $KEY_ITEM_CREATED_AT INTEGER
            )
        """.trimIndent()
        db.execSQL(createItemsTableQuery)
        db.execSQL(SqliteMlRepository.CREATE_SAMPLES)
        db.execSQL(SqliteMlRepository.CREATE_MODELS)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val createBaselineTableQuery = """
                CREATE TABLE IF NOT EXISTS $TABLE_PERSONAL_BASELINE (
                    $KEY_METRIC_NAME TEXT PRIMARY KEY,
                    $KEY_ROLLING_MEAN REAL,
                    $KEY_ROLLING_M2 REAL,
                    $KEY_ROLLING_STD REAL,
                    $KEY_SAMPLE_COUNT INTEGER,
                    $KEY_LAST_UPDATED INTEGER
                )
            """.trimIndent()
            db.execSQL(createBaselineTableQuery)
        }
        if (oldVersion < 3) {
            val createItemsTableQuery = """
                CREATE TABLE IF NOT EXISTS $TABLE_APP_ITEMS (
                    $KEY_ITEM_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                    $KEY_ITEM_CATEGORY TEXT,
                    $KEY_ITEM_TITLE TEXT,
                    $KEY_ITEM_STATUS TEXT,
                    $KEY_ITEM_CREATED_AT INTEGER
                )
            """.trimIndent()
            db.execSQL(createItemsTableQuery)
        }
        if (oldVersion < 4) {
            db.execSQL(SqliteMlRepository.CREATE_SAMPLES)
            db.execSQL(SqliteMlRepository.CREATE_MODELS)
        }
        if (oldVersion < 5) {
            // Deactivate spec v1 linear weights on upgrade to spec v2 MLP+LoRA so v1 version names never mix with v2 weights.
            db.execSQL("UPDATE ml_models SET active = 0 WHERE spec_version != 2")
        }
    }

    val mlRepository: MlRepository by lazy { SqliteMlRepository { writableDatabase } }

    private fun getSettingsPrefs(): android.content.SharedPreferences {
        val settings = context.getSharedPreferences("friday_settings", Context.MODE_PRIVATE)
        if (!settings.getBoolean("_migrated_from_friday_prefs", false)) {
            val legacy = context.getSharedPreferences("friday_prefs", Context.MODE_PRIVATE)
            if (legacy.contains("data_encryption")) {
                settings.edit()
                    .putBoolean("data_encryption", legacy.getBoolean("data_encryption", true))
                    .putBoolean("_migrated_from_friday_prefs", true)
                    .apply()
            } else {
                settings.edit().putBoolean("_migrated_from_friday_prefs", true).apply()
            }
        }
        return settings
    }

    @Synchronized
    fun insertEvent(event: EventEntity): Boolean {
        val db = writableDatabase
        val sharedPrefs = getSettingsPrefs()
        val isEncryptionEnabled = sharedPrefs.getBoolean("data_encryption", true)
        val finalPayload = if (isEncryptionEnabled) {
            try {
                CryptoUtils.encrypt(event.payload)
            } catch (e: Exception) {
                android.util.Log.e("RoomDatabase", "Encryption failed; refusing plaintext cache", e)
                return false
            }
        } else {
            event.payload
        }

        val values = ContentValues().apply {
            put(KEY_MESSAGE_ID, event.messageId)
            put(KEY_TYPE, event.type)
            put(KEY_PAYLOAD, finalPayload)
            put(KEY_TIMESTAMP, event.timestamp)
        }
        val result = db.insertWithOnConflict(TABLE_EVENTS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        return result != -1L
    }

    @Synchronized
    fun getAllEvents(): List<EventEntity> {
        val events = mutableListOf<EventEntity>()
        val db = readableDatabase
        val selectQuery = "SELECT * FROM $TABLE_EVENTS ORDER BY $KEY_TIMESTAMP ASC"
        val cursor = db.rawQuery(selectQuery, null)

        if (cursor.moveToFirst()) {
            val idIndex = cursor.getColumnIndexOrThrow(KEY_MESSAGE_ID)
            val typeIndex = cursor.getColumnIndexOrThrow(KEY_TYPE)
            val payloadIndex = cursor.getColumnIndexOrThrow(KEY_PAYLOAD)
            val timestampIndex = cursor.getColumnIndexOrThrow(KEY_TIMESTAMP)

            do {
                val rawPayload = cursor.getString(payloadIndex)
                val decryptedPayload = CryptoUtils.decryptOrNull(rawPayload)
                if (decryptedPayload == null) {
                    android.util.Log.w("RoomDatabase", "Skipping unreadable encrypted event ${cursor.getString(idIndex)}")
                    continue
                }
                events.add(
                    EventEntity(
                        messageId = cursor.getString(idIndex),
                        type = cursor.getString(typeIndex),
                        payload = decryptedPayload,
                        timestamp = cursor.getLong(timestampIndex)
                    )
                )
            } while (cursor.moveToNext())
        }
        cursor.close()
        return events
    }

    @Synchronized
    fun deleteEvents(messageIds: List<String>) {
        if (messageIds.isEmpty()) return
        val db = writableDatabase
        // SQLite caps bind parameters at 999 per statement; delete in chunks.
        for (chunk in messageIds.chunked(500)) {
            val placeholders = chunk.joinToString(",") { "?" }
            db.delete(TABLE_EVENTS, "$KEY_MESSAGE_ID IN ($placeholders)", chunk.toTypedArray())
        }
    }

    @Synchronized
    fun getEventCount(): Int {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT COUNT(*) FROM $TABLE_EVENTS", null)
        var count = 0
        if (cursor.moveToFirst()) {
            count = cursor.getInt(0)
        }
        cursor.close()
        return count
    }

    private val baselineCache = java.util.concurrent.ConcurrentHashMap<String, PersonalBaseline>()
    @Volatile
    private var isCacheInitialized = false

    @Synchronized
    private fun ensureBaselineCacheLoaded() {
        if (isCacheInitialized) return
        try {
            val db = readableDatabase
            val cursor = db.rawQuery(
                "SELECT $KEY_METRIC_NAME, $KEY_ROLLING_MEAN, $KEY_ROLLING_M2, $KEY_ROLLING_STD, $KEY_SAMPLE_COUNT, $KEY_LAST_UPDATED FROM $TABLE_PERSONAL_BASELINE",
                null
            )
            cursor.use {
                if (it.moveToFirst()) {
                    do {
                        val name = it.getString(0)
                        baselineCache[name] = PersonalBaseline(
                            metricName = name,
                            rollingMean = it.getDouble(1),
                            rollingM2 = it.getDouble(2),
                            rollingStd = it.getDouble(3),
                            sampleCount = it.getLong(4),
                            lastUpdated = it.getLong(5)
                        )
                    } while (it.moveToNext())
                }
            }
            isCacheInitialized = true
        } catch (e: Exception) {
            android.util.Log.w("RoomDatabase", "Failed to warm baseline cache: ${e.message}")
        }
    }

    @Synchronized
    fun recordMetricSample(metricName: String, value: Double): PersonalBaseline {
        ensureBaselineCacheLoaded()

        val current = baselineCache[metricName]
        val count = (current?.sampleCount ?: 0L) + 1L
        val oldMean = current?.rollingMean ?: 0.0
        val delta = value - oldMean
        val newMean = oldMean + (delta / count)
        val delta2 = value - newMean
        val newM2 = (current?.rollingM2 ?: 0.0) + (delta * delta2)
        val newStd = if (count > 1) kotlin.math.sqrt(newM2 / (count - 1)) else 0.0
        val now = System.currentTimeMillis()

        val updated = PersonalBaseline(metricName, newMean, newM2, newStd, count, now)
        baselineCache[metricName] = updated

        dbScope.launch {
            persistBaselineRow(updated)
        }

        return updated
    }

    @Synchronized
    private fun persistBaselineRow(baseline: PersonalBaseline) {
        try {
            val db = writableDatabase
            val values = ContentValues().apply {
                put(KEY_METRIC_NAME, baseline.metricName)
                put(KEY_ROLLING_MEAN, baseline.rollingMean)
                put(KEY_ROLLING_M2, baseline.rollingM2)
                put(KEY_ROLLING_STD, baseline.rollingStd)
                put(KEY_SAMPLE_COUNT, baseline.sampleCount)
                put(KEY_LAST_UPDATED, baseline.lastUpdated)
            }
            db.insertWithOnConflict(TABLE_PERSONAL_BASELINE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (e: Exception) {
            android.util.Log.w("RoomDatabase", "Async baseline persist error: ${e.message}")
        }
    }

    fun getPersonalBaseline(metricName: String): PersonalBaseline? {
        ensureBaselineCacheLoaded()
        return baselineCache[metricName]
    }

    fun calculateZScore(metricName: String, value: Double): Double {
        ensureBaselineCacheLoaded()
        val baseline = baselineCache[metricName] ?: return 0.0
        if (baseline.sampleCount < 5 || baseline.rollingStd <= 0.0001) {
            return 0.0
        }
        return (value - baseline.rollingMean) / baseline.rollingStd
    }

    @Synchronized
    fun getSavedItems(category: String): List<Pair<String, String>> {
        val items = mutableListOf<Pair<String, String>>()
        val db = readableDatabase
        db.rawQuery(
            "SELECT $KEY_ITEM_TITLE, $KEY_ITEM_STATUS FROM $TABLE_APP_ITEMS WHERE $KEY_ITEM_CATEGORY = ? ORDER BY $KEY_ITEM_ID ASC",
            arrayOf(category)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                items.add(cursor.getString(0) to (cursor.getString(1) ?: "ACTIVE"))
            }
        }
        return items
    }

    @Synchronized
    fun addSavedItem(category: String, title: String, status: String = "ACTIVE") {
        val values = ContentValues().apply {
            put(KEY_ITEM_CATEGORY, category)
            put(KEY_ITEM_TITLE, title)
            put(KEY_ITEM_STATUS, status)
            put(KEY_ITEM_CREATED_AT, System.currentTimeMillis())
        }
        writableDatabase.insert(TABLE_APP_ITEMS, null, values)
    }

    @Synchronized
    fun removeSavedItem(category: String, title: String) {
        writableDatabase.delete(
            TABLE_APP_ITEMS,
            "$KEY_ITEM_CATEGORY = ? AND $KEY_ITEM_TITLE = ?",
            arrayOf(category, title)
        )
    }

    @Synchronized
    fun clearSavedItems(category: String) {
        writableDatabase.delete(TABLE_APP_ITEMS, "$KEY_ITEM_CATEGORY = ?", arrayOf(category))
    }
}

data class PersonalBaseline(
    val metricName: String,
    val rollingMean: Double,
    val rollingM2: Double,
    val rollingStd: Double,
    val sampleCount: Long,
    val lastUpdated: Long
)
