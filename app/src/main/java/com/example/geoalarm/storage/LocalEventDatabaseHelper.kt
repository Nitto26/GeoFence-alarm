package com.example.geoalarm.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LocalEventRecord(
    val id: Long,
    val eventUuid: String = java.util.UUID.randomUUID().toString(),
    val jobId: String?,
    val eventType: String,
    val latitude: Double,
    val longitude: Double,
    val timestamp: String,
    val createdAtEpoch: Long,
    val isSynced: Boolean,
    val syncedAt: String?,
    val isOffline: Boolean = false,
    val accuracyMeters: Float = 0.0f,
    val locationCapturedAtUtc: String? = null,
    val isMockLocation: Boolean = false
)

class LocalEventDatabaseHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        private const val TAG = "LocalEventDb"
        private const val DATABASE_NAME = "GeoAlarmLocalCache.db"
        private const val DATABASE_VERSION = 4

        const val TABLE_EVENTS = "local_events"
        const val COL_ID = "id"
        const val COL_EVENT_UUID = "event_uuid"
        const val COL_JOB_ID = "job_id"
        const val COL_EVENT_TYPE = "event_type"
        const val COL_LATITUDE = "latitude"
        const val COL_LONGITUDE = "longitude"
        const val COL_TIMESTAMP = "timestamp"
        const val COL_CREATED_AT_EPOCH = "created_at_epoch"
        const val COL_IS_SYNCED = "is_synced"
        const val COL_SYNCED_AT = "synced_at"
        const val COL_IS_OFFLINE = "is_offline"
        const val COL_ACCURACY = "accuracy_meters"
        const val COL_LOCATION_CAPTURED_AT = "location_captured_at_utc"
        const val COL_IS_MOCK = "is_mock_location"

        // 3 Days in milliseconds: 3 * 24 * 60 * 60 * 1000 = 259,200,000 ms
        const val THREE_DAYS_MILLIS = 3 * 24 * 60 * 60 * 1000L

        @Volatile
        private var instance: LocalEventDatabaseHelper? = null

        fun getInstance(context: Context): LocalEventDatabaseHelper {
            return instance ?: synchronized(this) {
                instance ?: LocalEventDatabaseHelper(context).also { instance = it }
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        val createTableQuery = """
            CREATE TABLE $TABLE_EVENTS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_EVENT_UUID TEXT,
                $COL_JOB_ID TEXT,
                $COL_EVENT_TYPE TEXT NOT NULL,
                $COL_LATITUDE REAL NOT NULL,
                $COL_LONGITUDE REAL NOT NULL,
                $COL_TIMESTAMP TEXT NOT NULL,
                $COL_CREATED_AT_EPOCH INTEGER NOT NULL,
                $COL_IS_SYNCED INTEGER NOT NULL DEFAULT 0,
                $COL_SYNCED_AT TEXT,
                $COL_IS_OFFLINE INTEGER NOT NULL DEFAULT 0,
                $COL_ACCURACY REAL DEFAULT 0.0,
                $COL_LOCATION_CAPTURED_AT TEXT,
                $COL_IS_MOCK INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent()
        db.execSQL(createTableQuery)
        db.execSQL("CREATE INDEX idx_is_synced ON $TABLE_EVENTS ($COL_IS_SYNCED)")
        db.execSQL("CREATE INDEX idx_created_at ON $TABLE_EVENTS ($COL_CREATED_AT_EPOCH)")
        Log.d(TAG, "Initialized Local SQLite Event Database table.")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        try {
            db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN $COL_EVENT_UUID TEXT")
        } catch (_: Exception) {}
        try {
            db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN $COL_IS_OFFLINE INTEGER DEFAULT 0")
        } catch (_: Exception) {}
        try {
            db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN $COL_ACCURACY REAL DEFAULT 0.0")
        } catch (_: Exception) {}
        try {
            db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN $COL_LOCATION_CAPTURED_AT TEXT")
        } catch (_: Exception) {}
        try {
            db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN $COL_IS_MOCK INTEGER DEFAULT 0")
        } catch (_: Exception) {}
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        try {
            db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN $COL_EVENT_UUID TEXT")
        } catch (_: Exception) {}
        try {
            db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN $COL_IS_OFFLINE INTEGER DEFAULT 0")
        } catch (_: Exception) {}
        try {
            db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN $COL_ACCURACY REAL DEFAULT 0.0")
        } catch (_: Exception) {}
        try {
            db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN $COL_LOCATION_CAPTURED_AT TEXT")
        } catch (_: Exception) {}
        try {
            db.execSQL("ALTER TABLE $TABLE_EVENTS ADD COLUMN $COL_IS_MOCK INTEGER DEFAULT 0")
        } catch (_: Exception) {}
    }

    /**
     * Inserts an event record and automatically purges events older than 3 days.
     */
    fun insertEvent(
        eventType: String,
        jobId: String? = null,
        latitude: Double = 0.0,
        longitude: Double = 0.0,
        timestamp: String,
        isSynced: Boolean = false,
        isOffline: Boolean = false,
        eventUuid: String = java.util.UUID.randomUUID().toString(),
        accuracyMeters: Float = 0.0f,
        locationCapturedAtUtc: String? = null,
        isMockLocation: Boolean = false
    ): Long {
        val db = writableDatabase
        val now = System.currentTimeMillis()

        // 1. Auto-purge records older than 3 days
        purgeExpiredRecords(db, now)

        // 2. Insert new record
        val values = ContentValues().apply {
            put(COL_EVENT_UUID, eventUuid)
            put(COL_JOB_ID, jobId)
            put(COL_EVENT_TYPE, eventType)
            put(COL_LATITUDE, latitude)
            put(COL_LONGITUDE, longitude)
            put(COL_TIMESTAMP, timestamp)
            put(COL_CREATED_AT_EPOCH, now)
            put(COL_IS_SYNCED, if (isSynced) 1 else 0)
            put(COL_SYNCED_AT, if (isSynced) getFormattedDate(now) else null)
            put(COL_IS_OFFLINE, if (isOffline) 1 else 0)
            put(COL_ACCURACY, accuracyMeters)
            put(COL_LOCATION_CAPTURED_AT, locationCapturedAtUtc)
            put(COL_IS_MOCK, if (isMockLocation) 1 else 0)
        }

        val id = db.insert(TABLE_EVENTS, null, values)
        Log.d(TAG, "Stored local event id=$id ($eventType, synced=$isSynced, isOffline=$isOffline, acc=$accuracyMeters, mock=$isMockLocation, uuid=$eventUuid)")
        return id
    }

    /**
     * Retrieves up to [limit] unsynced events (is_synced = 0)
     */
    fun getUnsyncedEvents(limit: Int = 100): List<LocalEventRecord> {
        val list = mutableListOf<LocalEventRecord>()
        val db = readableDatabase
        val query = """
            SELECT * FROM $TABLE_EVENTS 
            WHERE $COL_IS_SYNCED = 0 
            ORDER BY $COL_ID ASC 
            LIMIT $limit
        """.trimIndent()

        val cursor = db.rawQuery(query, null)
        cursor.use {
            while (it.moveToNext()) {
                list.add(cursorToRecord(it))
            }
        }
        return list
    }

    /**
     * Marks a list of record IDs as successfully synced
     */
    fun markEventsAsSynced(ids: List<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        val nowStr = getFormattedDate(System.currentTimeMillis())

        val placeholders = ids.joinToString(",") { "?" }
        val query = "UPDATE $TABLE_EVENTS SET $COL_IS_SYNCED = 1, $COL_SYNCED_AT = ? WHERE $COL_ID IN ($placeholders)"
        val bindArgs = ArrayList<Any>().apply {
            add(nowStr)
            addAll(ids)
        }.toTypedArray()

        db.execSQL(query, bindArgs)
        Log.d(TAG, "Marked ${ids.size} events as synced in local DB.")
    }

    /**
     * Returns statistics: Triple(Total Records, Synced Count, Unsynced/Pending Count)
     */
    fun getStats(): Triple<Int, Int, Int> {
        val db = readableDatabase
        var total = 0
        var synced = 0
        var unsynced = 0

        val cursor = db.rawQuery("SELECT $COL_IS_SYNCED, COUNT(*) FROM $TABLE_EVENTS GROUP BY $COL_IS_SYNCED", null)
        cursor.use {
            while (it.moveToNext()) {
                val isSyn = it.getInt(0)
                val count = it.getInt(1)
                total += count
                if (isSyn == 1) synced += count else unsynced += count
            }
        }
        return Triple(total, synced, unsynced)
    }

    /**
     * Retrieves all events from the past 3 days for the secret audit log dialog
     */
    fun getAllRecordsForAudit(limit: Int = 150): List<LocalEventRecord> {
        val list = mutableListOf<LocalEventRecord>()
        val db = readableDatabase
        val query = """
            SELECT * FROM $TABLE_EVENTS 
            ORDER BY $COL_ID DESC 
            LIMIT $limit
        """.trimIndent()

        val cursor = db.rawQuery(query, null)
        cursor.use {
            while (it.moveToNext()) {
                list.add(cursorToRecord(it))
            }
        }
        return list
    }

    /**
     * Deletes records older than 3 days
     */
    fun purgeExpiredRecords(db: SQLiteDatabase = writableDatabase, now: Long = System.currentTimeMillis()): Int {
        val cutoff = now - THREE_DAYS_MILLIS
        val deletedRows = db.delete(TABLE_EVENTS, "$COL_CREATED_AT_EPOCH < ?", arrayOf(cutoff.toString()))
        if (deletedRows > 0) {
            Log.d(TAG, "Auto-purged $deletedRows expired event records (> 3 days old).")
        }
        return deletedRows
    }

    private fun cursorToRecord(c: android.database.Cursor): LocalEventRecord {
        val offlineIndex = c.getColumnIndex(COL_IS_OFFLINE)
        val isOff = if (offlineIndex >= 0) c.getInt(offlineIndex) == 1 else false
        val uuidIndex = c.getColumnIndex(COL_EVENT_UUID)
        val uuid = if (uuidIndex >= 0 && !c.isNull(uuidIndex)) c.getString(uuidIndex) else java.util.UUID.randomUUID().toString()

        val accIndex = c.getColumnIndex(COL_ACCURACY)
        val accuracy = if (accIndex >= 0 && !c.isNull(accIndex)) c.getFloat(accIndex) else 0.0f
        val capIndex = c.getColumnIndex(COL_LOCATION_CAPTURED_AT)
        val capturedAt = if (capIndex >= 0 && !c.isNull(capIndex)) c.getString(capIndex) else null
        val mockIndex = c.getColumnIndex(COL_IS_MOCK)
        val isMock = if (mockIndex >= 0) c.getInt(mockIndex) == 1 else false

        return LocalEventRecord(
            id = c.getLong(c.getColumnIndexOrThrow(COL_ID)),
            eventUuid = uuid,
            jobId = c.getString(c.getColumnIndexOrThrow(COL_JOB_ID)),
            eventType = c.getString(c.getColumnIndexOrThrow(COL_EVENT_TYPE)),
            latitude = c.getDouble(c.getColumnIndexOrThrow(COL_LATITUDE)),
            longitude = c.getDouble(c.getColumnIndexOrThrow(COL_LONGITUDE)),
            timestamp = c.getString(c.getColumnIndexOrThrow(COL_TIMESTAMP)),
            createdAtEpoch = c.getLong(c.getColumnIndexOrThrow(COL_CREATED_AT_EPOCH)),
            isSynced = c.getInt(c.getColumnIndexOrThrow(COL_IS_SYNCED)) == 1,
            syncedAt = c.getString(c.getColumnIndexOrThrow(COL_SYNCED_AT)),
            isOffline = isOff,
            accuracyMeters = accuracy,
            locationCapturedAtUtc = capturedAt,
            isMockLocation = isMock
        )
    }

    private fun getFormattedDate(epoch: Long): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(epoch))
    }
}
