package com.example.geoalarm

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.geoalarm.network.AccommodationItem
import com.example.geoalarm.network.EventReporter
import com.example.geoalarm.network.JobItem
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

class RadarService : Service() {

    private val locationStateReceiver = LocationStateReceiver()
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private var lastPingTimestamp = 0L
    private var lastInsideJobId: String? = null
    private var consecutiveExitCount = 0
    private var currentPollingIntervalMs = 0L

    private fun pauseAndAccumulateDailyWorkTime(sharedPrefs: SharedPreferences) {
        ShiftScheduleHelper.pauseAndAccumulateDailyWorkTime(sharedPrefs)
    }

    private fun startOrResumeDailyWorkTime(sharedPrefs: SharedPreferences, now: Long) {
        ShiftScheduleHelper.startOrResumeDailyWorkTime(sharedPrefs, now)
    }

    companion object {
        private const val TAG = "RadarService"
        private const val CHANNEL_ID = "RADAR_CHANNEL"
        private const val NOTIFICATION_ID = 1
    }

    override fun onCreate() {
        super.onCreate()
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

        try {
            val filter = IntentFilter().apply {
                addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
                addAction("android.location.MODE_CHANGED")
            }
            ContextCompat.registerReceiver(
                this,
                locationStateReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            Log.d(TAG, "LocationStateReceiver registered in Foreground Service")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register receiver: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val userPrefs = getSharedPreferences("UserPrefs", Context.MODE_PRIVATE)
        val workerId = userPrefs.getString("WORKER_ID", "")

        if (workerId.isNullOrEmpty()) {
            Log.w(TAG, "No active worker session. Stopping RadarService.")
            stopSelf()
            return START_NOT_STICKY
        }

        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

        if (!hasFine && !hasCoarse) {
            Log.w(TAG, "Location permissions not granted yet. Stopping RadarService.")
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            updateForegroundNotification()
            startActiveRadar()
            if (intent?.action == "com.example.geoalarm.ACTION_LOCATION_RESTORED") {
                sampleLocationImmediately()
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException starting foreground service: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        return START_STICKY
    }

    private fun updateForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val existing = manager.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "GeoAlarm Tracking Service",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Continuous background location radar and worksite arrival detection"
                }
                manager.createNotificationChannel(channel)
            }
        }

        val sharedPrefs = getSharedPreferences("GeoAlarmPrefs", Context.MODE_PRIVATE)
        val isClockedIn = sharedPrefs.getBoolean("IS_CLOCKED_IN", false)
        val activeJobId = sharedPrefs.getString("ACTIVE_JOB_ID", "Assigned Worksite") ?: "Assigned Worksite"
        val siteName = WorkNotificationManager.resolveSiteName(this, activeJobId)

        val title = if (isClockedIn) "Shift Active • $siteName" else "Travel Radar Active"
        val text = if (isClockedIn) "Attendance & payroll tracking active at $siteName" else "Monitoring departure and worksite arrival..."

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startActiveRadar() {
        if (::locationCallback.isInitialized) {
            try {
                fusedLocationClient.removeLocationUpdates(locationCallback)
            } catch (_: Exception) {}
        }
        currentPollingIntervalMs = 0L

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(locationResult: LocationResult) {
                val sharedPrefs = getSharedPreferences("GeoAlarmPrefs", Context.MODE_PRIVATE)
                val isClockedIn = sharedPrefs.getBoolean("IS_CLOCKED_IN", false)
                val currentJobId = sharedPrefs.getString("ACTIVE_JOB_ID", "") ?: ""

                val jobs = loadCachedJobs()
                val accommodation = loadCachedAccommodation()

                val geoPrefs = getSharedPreferences("GeoPrefs", Context.MODE_PRIVATE)
                val confirmPollingSec = geoPrefs.getInt("CONFIRM_POLLING_S", 300)
                val pingIntervalMillis = confirmPollingSec * 1000L

                for (location in locationResult.locations) {
                    val fixUtc = EventReporter.getIsoTimestamp(Date(location.time))
                    if (GeofenceHelper.isLocationSpoofed(location)) {
                        Log.e(TAG, "🚨 Mock location detected in RadarService! Reporting mock location event.")
                        WorkNotificationManager.showMockLocationAlertNotification(this@RadarService)
                        EventReporter.reportEvent(
                            context = this@RadarService,
                            eventType = "mock_location_detected",
                            jobId = currentJobId,
                            latitude = location.latitude,
                            longitude = location.longitude,
                            accuracyMeters = location.accuracy,
                            locationCapturedAtUtc = fixUtc,
                            isMockLocation = true
                        )
                        EventReporter.addLocalLog("Security Violation: Mock GPS fix reported (lat=${location.latitude}, lng=${location.longitude}).")
                        continue
                    }

                    if (!GeofenceHelper.isLocationAccurate(location)) {
                        Log.d(TAG, "RadarService: Skipping inaccurate GPS ping (${location.accuracy}m)")
                        continue
                    }

                    val now = System.currentTimeMillis()

                    // 1. Process Background Worksite Arrival and Stay Departure Radar
                    processLocationAgainstJobsAndStay(location, jobs, accommodation)

                    // 2. Adaptive GPS polling: adjust interval if inside worksite vs traveling/approaching
                    adjustAdaptivePollingInterval()

                    // 3. Periodic Silent Ping Dispatching every SETTINGS.confirmation_polling_interval_s (default 300s = 5m)
                    if (isClockedIn && (now - lastPingTimestamp >= pingIntervalMillis)) {
                        lastPingTimestamp = now
                        EventReporter.reportEvent(
                            context = this@RadarService,
                            eventType = "ping",
                            jobId = currentJobId,
                            latitude = location.latitude,
                            longitude = location.longitude,
                            accuracyMeters = location.accuracy,
                            locationCapturedAtUtc = fixUtc,
                            isMockLocation = false
                        )
                    }
                }
            }
        }

        // Start with adaptive interval (approaching/traveling vs confirmed inside site)
        adjustAdaptivePollingInterval()
        sampleLocationImmediately()
    }

    /**
     * Dynamically adjusts GPS polling frequency based on worker state and server SETTINGS:
     * - Inside worksite (lastInsideJobId != null): confirmation_polling_interval_s (default 300s)
     * - Traveling / approaching (lastInsideJobId == null): approach_polling_interval_s (default 60s)
     */
    private fun adjustAdaptivePollingInterval() {
        val geoPrefs = getSharedPreferences("GeoPrefs", Context.MODE_PRIVATE)
        val approachSec = geoPrefs.getInt("APPROACH_POLLING_S", 60).coerceAtLeast(15)
        val confirmSec = geoPrefs.getInt("CONFIRM_POLLING_S", 300).coerceAtLeast(30)

        val isInsideSite = lastInsideJobId != null
        val targetIntervalMs = if (isInsideSite) confirmSec * 1000L else approachSec * 1000L

        if (targetIntervalMs != currentPollingIntervalMs) {
            requestLocationUpdatesWithInterval(targetIntervalMs, isInsideSite)
        }
    }

    private fun requestLocationUpdatesWithInterval(intervalMs: Long, isInsideSite: Boolean) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        if (!::locationCallback.isInitialized) return

        try {
            if (currentPollingIntervalMs != 0L) {
                fusedLocationClient.removeLocationUpdates(locationCallback)
            }

            val minUpdateMs = (intervalMs / 2).coerceAtLeast(10_000L)
            val minDistanceMeters = if (isInsideSite) 10f else 5f

            val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, intervalMs)
                .setMinUpdateIntervalMillis(minUpdateMs)
                .setMinUpdateDistanceMeters(minDistanceMeters)
                .setMaxUpdateDelayMillis(intervalMs)
                .build()

            fusedLocationClient.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
            currentPollingIntervalMs = intervalMs
            val modeLabel = if (isInsideSite) "ON-SITE CONFIRMATION" else "APPROACH / TRANSIT"
            Log.d(TAG, "Adaptive GPS Polling switched to $modeLabel (${intervalMs / 1000}s interval, ${minDistanceMeters}m min displacement)")
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException requesting adaptive location updates: ${e.message}")
        }
    }

    private fun sampleLocationImmediately() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        try {
            fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null).addOnSuccessListener { location ->
                if (location != null && !GeofenceHelper.isLocationSpoofed(location) && GeofenceHelper.isLocationAccurate(location)) {
                    Log.d(TAG, "Sampled immediate location in RadarService: (${location.latitude}, ${location.longitude})")
                    val jobs = loadCachedJobs()
                    val accommodation = loadCachedAccommodation()
                    processLocationAgainstJobsAndStay(location, jobs, accommodation)
                    adjustAdaptivePollingInterval()
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Error sampling immediate location: ${e.message}")
        }
    }


    private fun processLocationAgainstJobsAndStay(
        location: Location,
        jobs: List<JobItem>,
        accommodation: AccommodationItem?
    ) {
        val lat = location.latitude
        val lng = location.longitude
        val accuracy = location.accuracy
        val fixUtc = EventReporter.getIsoTimestamp(Date(location.time))

        val sharedPrefs = getSharedPreferences("GeoAlarmPrefs", Context.MODE_PRIVATE)
        val isClockedIn = sharedPrefs.getBoolean("IS_CLOCKED_IN", false)
        val wasInsideStay = sharedPrefs.getBoolean("WAS_INSIDE_STAY", false)

        // 1. EVALUATE ASSIGNED WORKSITES FIRST (Worksite Priority)
        val matchedJob = GeofenceHelper.findMatchingJob(lat, lng, jobs)

        if (matchedJob != null) {
            val jobId = matchedJob.jobId
            consecutiveExitCount = 0 // Reset exit debounce immediately

            // When worker is at a worksite, they are definitely NOT at accommodation
            if (wasInsideStay) {
                sharedPrefs.edit().putBoolean("WAS_INSIDE_STAY", false).apply()
            }

            if (lastInsideJobId != jobId) {
                lastInsideJobId = jobId

                if (!isClockedIn) {
                    // Auto Clock In upon arrival at worksite ONLY if current time & date is within shift hours
                    if (ShiftScheduleHelper.isJobWithinShiftHours(matchedJob)) {
                        val now = System.currentTimeMillis()
                        startOrResumeDailyWorkTime(sharedPrefs, now)
                        sharedPrefs.edit()
                            .putBoolean("IS_CLOCKED_IN", true)
                            .putBoolean("IS_SYSTEM_ARMED", true)
                            .putString("ACTIVE_JOB_ID", jobId)
                            .apply()

                        updateForegroundNotification()
                        WorkNotificationManager.showClockInNotification(this, jobId, isAuto = true)

                        EventReporter.reportEvent(
                            context = this,
                            eventType = "entry",
                            jobId = jobId,
                            latitude = lat,
                            longitude = lng,
                            accuracyMeters = accuracy,
                            locationCapturedAtUtc = fixUtc
                        )
                        EventReporter.addLocalLog("Background Arrival: Work time started at $jobId.")

                        val stateIntent = Intent(GeofenceBroadcastReceiver.ACTION_WORK_STATE_CHANGED).apply {
                            putExtra("IS_CLOCKED_IN", true)
                            putExtra("CLOCK_IN_TIMESTAMP", now)
                            putExtra("ACTIVE_JOB_ID", jobId)
                            setPackage(packageName)
                        }
                        sendBroadcast(stateIntent)
                    } else {
                        Log.d(TAG, "Worksite arrival detected at $jobId, but outside shift schedule. Auto clock-in skipped.")
                    }
                } else {
                    // Already clocked in, newly crossed into this worksite
                    WorkNotificationManager.showGeofenceEntryNotification(this, jobId)
                    EventReporter.reportEvent(
                        context = this,
                        eventType = "entry",
                        jobId = jobId,
                        latitude = lat,
                        longitude = lng,
                        accuracyMeters = accuracy,
                        locationCapturedAtUtc = fixUtc
                    )
                    EventReporter.addLocalLog("Worksite Entry: Inside $jobId.")
                }
            }
            // CRITICAL: Worker is inside worksite -> Do NOT evaluate accommodation or clock out!
            return
        }

        // 2. WORKER IS OUTSIDE ALL WORKSITES (matchedJob == null)
        if (lastInsideJobId != null) {
            consecutiveExitCount++
            if (consecutiveExitCount < 3) {
                Log.d(TAG, "RadarService exit pending debounce: reading $consecutiveExitCount/3 outside $lastInsideJobId")
                return
            }
            consecutiveExitCount = 0
            val exitedJobId = lastInsideJobId ?: "Worksite"
            lastInsideJobId = null

            if (isClockedIn) {
                WorkNotificationManager.showGeofenceExitNotification(this, exitedJobId)
                EventReporter.reportEvent(
                    context = this,
                    eventType = "exit",
                    jobId = exitedJobId,
                    latitude = lat,
                    longitude = lng,
                    accuracyMeters = accuracy,
                    locationCapturedAtUtc = fixUtc
                )
                EventReporter.addLocalLog("Worksite boundary exit ($exitedJobId)")
            }
        }

        // 3. EVALUATE STAY / ACCOMMODATION (Only when outside all worksites)
        if (accommodation != null && accommodation.location.isNotEmpty()) {
            val isInsideStay = GeofenceHelper.isCoordinateInsideAccommodation(lat, lng, accommodation)
            val distToStay = GeofenceHelper.getDistanceToAccommodation(lat, lng, accommodation)

            if (isInsideStay) {
                if (!wasInsideStay) {
                    sharedPrefs.edit().putBoolean("WAS_INSIDE_STAY", true).apply()
                    val accId = accommodation.name?.takeIf { it.isNotBlank() } ?: "Accommodation"
                    EventReporter.reportEvent(
                        context = this,
                        eventType = "accommodation_entry",
                        jobId = accId,
                        latitude = lat,
                        longitude = lng,
                        accuracyMeters = accuracy,
                        locationCapturedAtUtc = fixUtc
                    )
                    EventReporter.addLocalLog("Arrived at Accommodation: $accId")
                }

                // Returning to Accommodation after shift -> AUTO CLOCK OUT
                // Guard: Must be clocked in for at least 60 seconds to avoid instant clock out loop
                if (isClockedIn) {
                    val clockInTime = sharedPrefs.getLong("CLOCK_IN_TIMESTAMP", 0L)
                    val elapsed = System.currentTimeMillis() - clockInTime
                    if (clockInTime > 0L && elapsed < 60_000L) {
                        Log.d(TAG, "Inside stay but clocked in recently (${elapsed / 1000}s ago). Grace period active.")
                        return
                    }

                    val activeJobId = sharedPrefs.getString("ACTIVE_JOB_ID", jobs.firstOrNull()?.jobId ?: "Assigned Worksite") ?: "Assigned Worksite"
                    val dur = if (clockInTime > 0L) System.currentTimeMillis() - clockInTime else 0L
                    val formattedDuration = if (dur > 0L) {
                        val h = dur / 3600000
                        val m = (dur % 3600000) / 60000
                        String.format(Locale.US, "%02dh %02dm", h, m)
                    } else ""

                    pauseAndAccumulateDailyWorkTime(sharedPrefs)
                    lastInsideJobId = null
                    sharedPrefs.edit()
                        .putBoolean("IS_CLOCKED_IN", false)
                        .putBoolean("IS_SYSTEM_ARMED", false)
                        .apply()

                    updateForegroundNotification()
                    WorkNotificationManager.showClockOutNotification(this, activeJobId, formattedDuration)
                    EventReporter.addLocalLog("Shift Auto-Ended: Returned to accommodation. Payroll paused.")

                    val stateIntent = Intent(GeofenceBroadcastReceiver.ACTION_WORK_STATE_CHANGED).apply {
                        putExtra("IS_CLOCKED_IN", false)
                        putExtra("ACTIVE_JOB_ID", activeJobId)
                        setPackage(packageName)
                    }
                    sendBroadcast(stateIntent)
                }
                return
            }

            // Outside Stay Departure: Must be > 60m away from accommodation before triggering Stay Departure
            if (wasInsideStay && distToStay > 60f) {
                sharedPrefs.edit().putBoolean("WAS_INSIDE_STAY", false).apply()
                val accId = accommodation.name?.takeIf { it.isNotBlank() } ?: "Accommodation"
                EventReporter.reportEvent(
                    context = this,
                    eventType = "accommodation_exit",
                    jobId = accId,
                    latitude = lat,
                    longitude = lng,
                    accuracyMeters = accuracy,
                    locationCapturedAtUtc = fixUtc
                )
                EventReporter.addLocalLog("Departed Accommodation: $accId")

                // Clock in when user exits accommodation ONLY during assigned work shift hours
                if (!isClockedIn) {
                    val isOffDay = ShiftScheduleHelper.isTodayOffDay(this)
                    val isWorkTime = !isOffDay && ShiftScheduleHelper.isAnyJobWithinShiftHours(jobs)

                    if (isWorkTime) {
                        val now = System.currentTimeMillis()
                        val primaryJobId = jobs.firstOrNull { it.siteType != "accommodation" && it.isStartingPoint != true }?.jobId
                            ?: jobs.firstOrNull()?.jobId
                            ?: "Assigned Worksite"
                        startOrResumeDailyWorkTime(sharedPrefs, now)
                        sharedPrefs.edit()
                            .putBoolean("IS_CLOCKED_IN", true)
                            .putBoolean("IS_SYSTEM_ARMED", true)
                            .putString("ACTIVE_JOB_ID", primaryJobId)
                            .apply()

                        updateForegroundNotification()
                        WorkNotificationManager.showClockInNotification(this, primaryJobId, isAuto = true)
                        EventReporter.addLocalLog("Shift Auto-Started: Exited accommodation during work hours. Payroll timer active.")

                        val stateIntent = Intent(GeofenceBroadcastReceiver.ACTION_WORK_STATE_CHANGED).apply {
                            putExtra("IS_CLOCKED_IN", true)
                            putExtra("CLOCK_IN_TIMESTAMP", now)
                            putExtra("ACTIVE_JOB_ID", primaryJobId)
                            setPackage(packageName)
                        }
                        sendBroadcast(stateIntent)
                        return
                    } else {
                        Log.d(TAG, "Accommodation departure detected, but outside scheduled shift hours. Clock-in skipped.")
                        EventReporter.addLocalLog("Departed accommodation outside shift hours. Clock-in skipped.")
                    }
                }
            }
        }
    }

    private fun loadCachedJobs(): List<JobItem> {
        val geoPrefs = getSharedPreferences("GeoPrefs", Context.MODE_PRIVATE)
        val json = geoPrefs.getString("CACHED_JOBS_JSON", null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<JobItem>>() {}.type
            Gson().fromJson(json, type) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun loadCachedAccommodation(): AccommodationItem? {
        return GeofenceHelper.getOrResolveAccommodation(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        if (::locationCallback.isInitialized) {
            try {
                fusedLocationClient.removeLocationUpdates(locationCallback)
            } catch (_: Exception) {}
        }
        try {
            unregisterReceiver(locationStateReceiver)
        } catch (_: Exception) {}
    }
}
