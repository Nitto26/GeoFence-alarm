package com.example.geoalarm.network

import android.content.Context
import android.util.Log
import com.example.geoalarm.storage.LocalEventDatabaseHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList

object EventReporter {

    private const val TAG = "EventReporter"

    // Thread-safe repository for live system logs shown on Notification Dialog click
    val liveSystemLogs = CopyOnWriteArrayList<String>()

    init {
        addLocalLog("System initialized. Monitoring active.")
    }

    // Deduplication tracker for non-ping state change events
    private val lastReportedEvents = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Volatile
    var currentInsideJobId: String? = null
        private set

    @Volatile
    var lastNonPingEventType: String? = null
        private set

    fun addLocalLog(message: String) {
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        liveSystemLogs.add(0, "[$timeStr] $message")
        if (liveSystemLogs.size > 50) {
            liveSystemLogs.removeAt(liveSystemLogs.size - 1)
        }
    }

    fun reportEvent(
        context: Context,
        eventType: String,
        jobId: String? = null,
        latitude: Double = 0.0,
        longitude: Double = 0.0,
        eventTimestamp: Long? = null,
        accuracyMeters: Float = 0.0f,
        locationCapturedAtUtc: String? = null,
        isMockLocation: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        val normalizedJobId = jobId?.trim()?.ifEmpty { null }
        val sharedPrefs = context.getSharedPreferences("GeoAlarmPrefs", Context.MODE_PRIVATE)

        val persistedInsideJobId = sharedPrefs.getString("CURRENT_INSIDE_JOB_ID", null) ?: sharedPrefs.getString("ACTIVE_JOB_ID", null)
        val effectiveInsideJobId = currentInsideJobId ?: persistedInsideJobId
        val effectiveLastEventType = lastNonPingEventType ?: sharedPrefs.getString("LAST_NON_PING_EVENT_TYPE", null)

        val isAccom = eventType.lowercase().contains("accommodation") || eventType.lowercase().contains("camp")
        val effectiveJobId = if (isAccom && normalizedJobId == null) "ACCOMMODATION" else normalizedJobId
        val effectiveIsMock = isMockLocation || eventType.lowercase().contains("mock")

        val normalizedEventType = when (eventType.lowercase().trim()) {
            "entry", "accommodation_entry", "camp_entry" -> "ENTRY"
            "exit", "accommodation_exit", "camp_exit" -> "EXIT"
            "ping", "mock_location_detected" -> "PING"
            "location_service_off", "gps_off", "location_disabled" -> "LOCATION_DISABLED"
            "location_service_on", "gps_on", "location_enabled" -> "LOCATION_ENABLED"
            else -> {
                val upper = eventType.uppercase().trim()
                if (upper in listOf("ENTRY", "EXIT", "PING", "LOCATION_DISABLED", "LOCATION_ENABLED")) upper else "PING"
            }
        }

        // STRICT STATE TRANSITION VALIDATION & DEDUPLICATION:
        if (normalizedEventType != "PING") {
            // Rule 1: Cannot EXIT if already outside worksite AND last event was already exit
            if (normalizedEventType == "EXIT") {
                if (effectiveInsideJobId == null && effectiveLastEventType == "EXIT") {
                    Log.d(TAG, "Suppressed redundant EXIT event: already outside worksite.")
                    return
                }
            }

            // Rule 2: Cannot ENTRY if already recorded inside this exact worksite
            if (normalizedEventType == "ENTRY") {
                if (effectiveInsideJobId == normalizedJobId && effectiveLastEventType == "ENTRY") {
                    Log.d(TAG, "Suppressed redundant ENTRY event: already inside $normalizedJobId.")
                    return
                }
            }

            // Rule 3: Debounce identical non-ping events within 15 seconds
            val eventKey = "$normalizedEventType-${normalizedJobId ?: ""}"
            val lastTime = lastReportedEvents[eventKey] ?: 0L
            if (now - lastTime < 15_000L) {
                Log.d(TAG, "Suppressed rapid duplicate event: $eventKey within 15s")
                return
            }
            lastReportedEvents[eventKey] = now
        }

        // Update state tracking in memory and persist across process kills
        if (normalizedEventType != "PING") {
            lastNonPingEventType = normalizedEventType
            when (normalizedEventType) {
                "ENTRY" -> currentInsideJobId = normalizedJobId
                "EXIT" -> currentInsideJobId = null
            }

            sharedPrefs.edit()
                .putString("CURRENT_INSIDE_JOB_ID", currentInsideJobId)
                .putString("LAST_NON_PING_EVENT_TYPE", lastNonPingEventType)
                .apply()
        }

        val eventDate = if (eventTimestamp != null && eventTimestamp > 0L) Date(eventTimestamp) else Date()
        val isoTimestamp = getIsoTimestamp(eventDate)
        val displayJob = normalizedJobId ?: "Device"
        val mockTag = if (effectiveIsMock) " [MOCK]" else ""
        addLocalLog("Event recorded: $normalizedEventType ($displayJob)$mockTag")

        try {
            // 1. ALWAYS persist event to 3-day local SQLite database first
            val isCurrentlyOffline = !SyncEngine.isOnlineNow(context)
            val db = LocalEventDatabaseHelper.getInstance(context)
            val recordId = db.insertEvent(
                eventType = normalizedEventType,
                jobId = effectiveJobId,
                latitude = latitude,
                longitude = longitude,
                timestamp = isoTimestamp,
                isSynced = false,
                isOffline = isCurrentlyOffline,
                accuracyMeters = accuracyMeters,
                locationCapturedAtUtc = locationCapturedAtUtc ?: (if (latitude != 0.0 || longitude != 0.0) isoTimestamp else null),
                isMockLocation = effectiveIsMock
            )
            Log.d(TAG, "Persisted event $recordId locally ($normalizedEventType, offline=$isCurrentlyOffline, ts=$isoTimestamp, acc=$accuracyMeters, mock=$effectiveIsMock). Triggering auto-sync...")

            // 2. Trigger auto-sync engine (flushes immediately if online, holds safely if offline)
            SyncEngine.triggerSync(context)

        } catch (e: Exception) {
            Log.e(TAG, "Error recording local event: ${e.message}", e)
        }
    }

    fun getIsoTimestamp(date: Date = Date()): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(date)
    }
}
