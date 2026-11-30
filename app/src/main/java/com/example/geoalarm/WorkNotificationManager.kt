package com.example.geoalarm

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.RingtoneManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat

object WorkNotificationManager {

    private const val TAG = "WorkNotificationMgr"
    const val CHANNEL_ID = "WORK_ATTENDANCE_CHANNEL"
    const val NOTIF_ID_CLOCK_IN = 2001
    const val NOTIF_ID_CLOCK_OUT = 2002
    const val NOTIF_ID_GEOFENCE_ENTRY = 2003
    const val NOTIF_ID_GEOFENCE_EXIT = 2004
    const val NOTIF_ID_SHIFT_SCHEDULE = 2005
    const val NOTIF_ID_MOCK_LOCATION = 2006

    // Deduplication tracker: prevents repeating identical notifications on periodic pings
    @Volatile
    private var lastNotifiedStateKey: String = ""

    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Work & Attendance Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Real-time notifications for Clock In, Clock Out, and Worksite Geofences"
                    enableLights(true)
                    lightColor = Color.GREEN
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 300, 200, 300)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    fun resolveSiteName(context: Context, jobId: String?): String {
        if (jobId.isNullOrBlank()) return "Worksite"
        val trimmed = jobId.trim()
        if (trimmed.equals("ACCOMMODATION", ignoreCase = true) || trimmed.equals("CAMP", ignoreCase = true)) {
            return "Accommodation Camp"
        }

        try {
            val geoPrefs = context.getSharedPreferences("GeoPrefs", Context.MODE_PRIVATE)

            // 1. Match in cached jobs
            val jobsJson = geoPrefs.getString("CACHED_JOBS_JSON", null)
            if (!jobsJson.isNullOrBlank()) {
                val type = object : com.google.gson.reflect.TypeToken<List<com.example.geoalarm.network.JobItem>>() {}.type
                val jobs: List<com.example.geoalarm.network.JobItem> = com.google.gson.Gson().fromJson(jobsJson, type)
                val match = jobs.find { it.jobId.equals(trimmed, ignoreCase = true) }
                if (match != null) {
                    val title = match.jobTitle?.trim()
                    if (!title.isNullOrBlank()) return title
                    val addr = match.address?.trim()
                    if (!addr.isNullOrBlank()) return addr
                }
            }

            // 2. Match in cached accommodation
            val accJson = geoPrefs.getString("CACHED_ACCOMMODATION_JSON", null)
            if (!accJson.isNullOrBlank()) {
                val acc = com.google.gson.Gson().fromJson(accJson, com.example.geoalarm.network.AccommodationItem::class.java)
                if (acc != null && (acc.id.equals(trimmed, ignoreCase = true) || acc.code?.equals(trimmed, ignoreCase = true) == true)) {
                    val name = acc.name?.trim()
                    if (!name.isNullOrBlank()) return name
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed resolving site name for $jobId: ${e.message}")
        }

        // 3. Fallback: If it's a UUID, never show the raw UUID string in user-facing notification
        return if (trimmed.length >= 32 && trimmed.contains("-")) {
            "Assigned Worksite"
        } else {
            trimmed
        }
    }

    @Synchronized
    fun showClockInNotification(context: Context, jobId: String, isAuto: Boolean = false) {
        val key = "CLOCK_IN"
        if (lastNotifiedStateKey == key) {
            Log.d(TAG, "Suppressed duplicate Clock In notification")
            return
        }
        lastNotifiedStateKey = key

        val siteName = resolveSiteName(context, jobId)
        val title = if (isAuto) "Work Time Auto-Started" else "Work Time Started"
        val message = "Shift tracking active for $siteName. Attendance & payroll running."
        showNotification(context, NOTIF_ID_CLOCK_IN, title, message)
    }

    @Synchronized
    fun showClockOutNotification(context: Context, jobId: String, durationStr: String = "") {
        val key = "CLOCK_OUT"
        lastNotifiedStateKey = key

        val siteName = resolveSiteName(context, jobId)
        val title = "Work Time Ended — Shift Ended"
        val message = if (durationStr.isNotEmpty()) {
            "Shift ended for $siteName. Worked: $durationStr. Attendance recorded."
        } else {
            "Shift ended for $siteName. Attendance recorded."
        }
        showNotification(context, NOTIF_ID_CLOCK_OUT, title, message)
    }

    @Synchronized
    fun showGeofenceEntryNotification(context: Context, jobId: String) {
        val key = "ENTRY_$jobId"
        if (lastNotifiedStateKey == key) {
            Log.d(TAG, "Suppressed duplicate Entry notification for $jobId")
            return
        }
        lastNotifiedStateKey = key

        val siteName = resolveSiteName(context, jobId)
        val title = "Entered Worksite"
        val message = "You have arrived inside $siteName perimeter."
        showNotification(context, NOTIF_ID_GEOFENCE_ENTRY, title, message)
    }

    @Synchronized
    fun showGeofenceExitNotification(context: Context, jobId: String) {
        val key = "EXIT_$jobId"
        if (lastNotifiedStateKey == key) {
            Log.d(TAG, "Suppressed duplicate Exit notification for $jobId")
            return
        }
        lastNotifiedStateKey = key

        val siteName = resolveSiteName(context, jobId)
        val title = "Left Worksite Perimeter"
        val message = "You have exited $siteName boundary."
        showNotification(context, NOTIF_ID_GEOFENCE_EXIT, title, message)
    }

    @Synchronized
    fun showShiftScheduleNotification(context: Context, jobName: String, timeText: String) {
        val siteName = resolveSiteName(context, jobName)
        val title = "Shift Started: $siteName"
        showNotification(context, NOTIF_ID_SHIFT_SCHEDULE, title, timeText)
    }

    @Synchronized
    fun showMockLocationAlertNotification(context: Context) {
        val key = "MOCK_LOCATION"
        if (lastNotifiedStateKey == key) return
        lastNotifiedStateKey = key

        val title = "⚠️ Fake GPS / Mock Location Detected"
        val message = "Mock GPS providers are strictly prohibited. Location attendance rejected."
        showNotification(context, NOTIF_ID_MOCK_LOCATION, title, message)
    }

    fun resetNotificationState() {
        lastNotifiedStateKey = ""
    }

    private fun showNotification(context: Context, notificationId: Int, title: String, message: String) {
        try {
            createNotificationChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                notificationId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setSound(soundUri)
                .setVibrate(longArrayOf(0, 300, 200, 300))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

            nm.notify(notificationId, notification)
            Log.d(TAG, "Posted notification [$notificationId]: $title")
        } catch (e: Exception) {
            Log.e(TAG, "Error posting notification: ${e.message}")
        }
    }
}
