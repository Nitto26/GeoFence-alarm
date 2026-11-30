package com.example.geoalarm

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.geoalarm.network.EventReporter
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent

class GeofenceBroadcastReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "GeofenceReceiver"
        private const val CHANNEL_ID = "WORK_TIME_CHANNEL"
        private const val NOTIFICATION_ID_ENTRY = 1001
        private const val NOTIFICATION_ID_EXIT = 1002
        const val ACTION_WORK_STATE_CHANGED = "com.example.geoalarm.ACTION_WORK_STATE_CHANGED"
    }

    /**
     * Inspects the hardware mock flag to verify if a location fix is spoofed.
     */
    fun isLocationSpoofed(location: Location): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            location.isMock
        } else {
            @Suppress("DEPRECATION")
            location.isFromMockProvider
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val userPrefs = context.getSharedPreferences("UserPrefs", Context.MODE_PRIVATE)
        val workerId = userPrefs.getString("WORKER_ID", "")
        if (workerId.isNullOrEmpty()) {
            Log.d(TAG, "No active worker logged in. Ignoring geofence event.")
            return
        }

        val geofencingEvent = GeofencingEvent.fromIntent(intent) ?: return

        if (geofencingEvent.hasError()) {
            Log.e(TAG, "Geofence error code: ${geofencingEvent.errorCode}")
            return
        }

        val transition = geofencingEvent.geofenceTransition
        val triggeringGeofences = geofencingEvent.triggeringGeofences ?: emptyList()
        val triggeringLocation = geofencingEvent.triggeringLocation

        if (triggeringLocation != null && isLocationSpoofed(triggeringLocation)) {
            Log.e(TAG, "🚨 Mock/Spoofed location detected for geofence! Dropping event.")
            WorkNotificationManager.showMockLocationAlertNotification(context)
            EventReporter.reportEvent(
                context = context,
                eventType = "mock_location_detected",
                jobId = triggeringGeofences.firstOrNull()?.requestId,
                latitude = triggeringLocation.latitude,
                longitude = triggeringLocation.longitude
            )
            EventReporter.addLocalLog("Security Violation: Mock GPS spoofing detected (${triggeringLocation.latitude}, ${triggeringLocation.longitude}). Attendance rejected.")
            return
        }

        val geoPrefs = context.getSharedPreferences("GeoPrefs", Context.MODE_PRIVATE)
        val lat = triggeringLocation?.latitude ?: 0.0
        val lng = triggeringLocation?.longitude ?: 0.0

        val sharedPrefs = context.getSharedPreferences("GeoAlarmPrefs", Context.MODE_PRIVATE)
        val isAlreadyClockedIn = sharedPrefs.getBoolean("IS_CLOCKED_IN", false)

        val cachedJobsJson = geoPrefs.getString("CACHED_JOBS_JSON", null)
        val cachedJobs: List<com.example.geoalarm.network.JobItem> = if (cachedJobsJson != null) {
            try {
                val type = object : com.google.gson.reflect.TypeToken<List<com.example.geoalarm.network.JobItem>>() {}.type
                com.google.gson.Gson().fromJson(cachedJobsJson, type) ?: emptyList()
            } catch (_: Exception) { emptyList() }
        } else emptyList()

        for (geofence in triggeringGeofences) {
            val jobId = geofence.requestId

            if (jobId == "GEOFENCE_ACCOMMODATION") {
                val now = System.currentTimeMillis()
                if (transition == Geofence.GEOFENCE_TRANSITION_EXIT) {
                    Log.d(TAG, "🟢 Accommodation EXIT detected by OS Geofence.")
                    sharedPrefs.edit().putBoolean("WAS_INSIDE_STAY", false).apply()
                    EventReporter.reportEvent(context = context, eventType = "accommodation_exit", jobId = "Accommodation", latitude = lat, longitude = lng)
                    EventReporter.addLocalLog("Departed Accommodation (OS Geofence)")

                    if (!isAlreadyClockedIn) {
                        val isOffDay = ShiftScheduleHelper.isTodayOffDay(context)
                        val isWorkTime = !isOffDay && ShiftScheduleHelper.isAnyJobWithinShiftHours(cachedJobs)

                        if (isWorkTime) {
                            val primaryJobId = cachedJobs.firstOrNull { it.siteType != "accommodation" && it.isStartingPoint != true }?.jobId
                                ?: cachedJobs.firstOrNull()?.jobId
                                ?: "Assigned Worksite"

                            ShiftScheduleHelper.startOrResumeDailyWorkTime(sharedPrefs, now)
                            sharedPrefs.edit()
                                .putBoolean("IS_CLOCKED_IN", true)
                                .putBoolean("IS_SYSTEM_ARMED", true)
                                .putString("ACTIVE_JOB_ID", primaryJobId)
                                .apply()

                            WorkNotificationManager.showClockInNotification(context, primaryJobId, isAuto = true)
                            EventReporter.reportEvent(context = context, eventType = "clock_in", jobId = primaryJobId, latitude = lat, longitude = lng)
                            EventReporter.addLocalLog("Shift Auto-Started: Exited accommodation during work hours. Payroll timer active.")

                            val serviceIntent = Intent(context, RadarService::class.java)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                context.startForegroundService(serviceIntent)
                            } else {
                                context.startService(serviceIntent)
                            }

                            val stateIntent = Intent(ACTION_WORK_STATE_CHANGED).apply {
                                putExtra("IS_CLOCKED_IN", true)
                                putExtra("CLOCK_IN_TIMESTAMP", now)
                                putExtra("ACTIVE_JOB_ID", primaryJobId)
                                setPackage(context.packageName)
                            }
                            context.sendBroadcast(stateIntent)
                        } else {
                            Log.d(TAG, "Accommodation exit outside scheduled shift hours. Clock-in skipped.")
                            EventReporter.addLocalLog("Departed accommodation outside shift hours. Clock-in skipped.")
                        }
                    }
                } else if (transition == Geofence.GEOFENCE_TRANSITION_ENTER) {
                    Log.d(TAG, "🔴 Accommodation ENTER detected by OS Geofence.")
                    sharedPrefs.edit().putBoolean("WAS_INSIDE_STAY", true).apply()
                    EventReporter.reportEvent(context = context, eventType = "accommodation_entry", jobId = "Accommodation", latitude = lat, longitude = lng)
                    EventReporter.addLocalLog("Returned to Accommodation (OS Geofence)")

                    if (isAlreadyClockedIn) {
                        val clockInTime = sharedPrefs.getLong("CLOCK_IN_TIMESTAMP", 0L)
                        val dur = if (clockInTime > 0L) now - clockInTime else 0L
                        val formattedDuration = if (dur > 0L) {
                            val h = dur / 3600000
                            val m = (dur % 3600000) / 60000
                            String.format(java.util.Locale.US, "%02dh %02dm", h, m)
                        } else ""

                        val activeJobId = sharedPrefs.getString("ACTIVE_JOB_ID", "Assigned Worksite") ?: "Assigned Worksite"
                        ShiftScheduleHelper.pauseAndAccumulateDailyWorkTime(sharedPrefs)
                        sharedPrefs.edit()
                            .putBoolean("IS_CLOCKED_IN", false)
                            .putBoolean("IS_SYSTEM_ARMED", false)
                            .apply()

                        WorkNotificationManager.showClockOutNotification(context, activeJobId, formattedDuration)
                        EventReporter.reportEvent(context = context, eventType = "clock_out", jobId = activeJobId, latitude = lat, longitude = lng)
                        EventReporter.addLocalLog("Shift Auto-Ended: Returned to accommodation. Payroll paused.")

                        val stateIntent = Intent(ACTION_WORK_STATE_CHANGED).apply {
                            putExtra("IS_CLOCKED_IN", false)
                            putExtra("ACTIVE_JOB_ID", activeJobId)
                            setPackage(context.packageName)
                        }
                        context.sendBroadcast(stateIntent)
                    }
                }
                continue
            }

            if (transition == Geofence.GEOFENCE_TRANSITION_ENTER) {
                Log.d(TAG, "🟢 Worksite ENTER detected for $jobId at ($lat, $lng)")

                val now = System.currentTimeMillis()

                if (!isAlreadyClockedIn) {
                    val matchedJob = cachedJobs.find { it.jobId == jobId }
                    val isWithinSchedule = if (matchedJob != null) {
                        ShiftScheduleHelper.isJobWithinShiftHours(matchedJob)
                    } else if (cachedJobs.isNotEmpty()) {
                        ShiftScheduleHelper.isAnyJobWithinShiftHours(cachedJobs)
                    } else {
                        false
                    }

                    if (!isWithinSchedule) {
                        Log.d(TAG, "Worksite ENTER detected for $jobId, but current time/date is outside shift schedule. Auto clock-in skipped.")
                        continue
                    }

                    // 1. AUTOMATICALLY START WORK & PAYROLL TIME
                    sharedPrefs.edit()
                        .putBoolean("IS_CLOCKED_IN", true)
                        .putBoolean("IS_SYSTEM_ARMED", true)
                        .putLong("CLOCK_IN_TIMESTAMP", now)
                        .putString("ACTIVE_JOB_ID", jobId)
                        .apply()

                    Log.d(TAG, "✓ Work time & Payroll timer automatically started at $now")

                    val eventTime = if (triggeringLocation != null && triggeringLocation.time > 0L) triggeringLocation.time else now

                    // 2. Dispatch events to Backend Telemetry (Cloud & Local SQLite)
                    EventReporter.reportEvent(
                        context = context,
                        eventType = "clock_in",
                        jobId = jobId,
                        latitude = lat,
                        longitude = lng,
                        eventTimestamp = eventTime
                    )
                    EventReporter.reportEvent(
                        context = context,
                        eventType = "entry",
                        jobId = jobId,
                        latitude = lat,
                        longitude = lng,
                        eventTimestamp = eventTime
                    )
                    EventReporter.addLocalLog("✓ Work time started ($jobId). Payroll timer running.")

                    // 3. Post OS-Level Notification to Worker
                    WorkNotificationManager.showClockInNotification(context, jobId, isAuto = true)

                    // 4. Start Foreground Radar Service for continuous tracking
                    val serviceIntent = Intent(context, RadarService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(serviceIntent)
                    } else {
                        context.startService(serviceIntent)
                    }

                    // 5. Broadcast state change to update MainActivity UI in real time
                    val stateIntent = Intent(ACTION_WORK_STATE_CHANGED).apply {
                        putExtra("IS_CLOCKED_IN", true)
                        putExtra("CLOCK_IN_TIMESTAMP", now)
                        putExtra("ACTIVE_JOB_ID", jobId)
                        setPackage(context.packageName)
                    }
                    context.sendBroadcast(stateIntent)

                } else {
                    val eventTime = if (triggeringLocation != null && triggeringLocation.time > 0L) triggeringLocation.time else now
                    // Worker was already clocked in, log entry event
                    EventReporter.reportEvent(
                        context = context,
                        eventType = "entry",
                        jobId = jobId,
                        latitude = lat,
                        longitude = lng,
                        eventTimestamp = eventTime
                    )
                    EventReporter.addLocalLog("Worksite Entry: Inside $jobId.")

                    WorkNotificationManager.showGeofenceEntryNotification(context, jobId)
                }

            } else if (transition == Geofence.GEOFENCE_TRANSITION_EXIT) {
                Log.d(TAG, "🟡 Worksite EXIT detected for $jobId at ($lat, $lng)")
                val eventTime = if (triggeringLocation != null && triggeringLocation.time > 0L) triggeringLocation.time else System.currentTimeMillis()

                val activeJobId = sharedPrefs.getString("ACTIVE_JOB_ID", null)
                if (isAlreadyClockedIn || activeJobId == jobId) {
                    EventReporter.reportEvent(
                        context = context,
                        eventType = "exit",
                        jobId = jobId,
                        latitude = lat,
                        longitude = lng,
                        eventTimestamp = eventTime
                    )
                    EventReporter.addLocalLog("⚠️ Worksite boundary exit ($jobId)")

                    WorkNotificationManager.showGeofenceExitNotification(context, jobId)
                }
            }
        }
    }
}