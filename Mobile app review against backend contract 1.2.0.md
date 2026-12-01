# Mobile app review against backend contract 1.2.0

Nov 30, 2026 · @SG Solutions

## Summary

**What was reviewed:** the app repository `Nitto26/GeoFence-alarm` at commit `701c1e1` (30 Nov 2026, app version 2.2), compared with the backend's mobile contract revision 1.2.0, the mobile handover document and the Google Maps key setup guide.

**Verdict:** the app's API layer is in good shape. All 14 mobile endpoints match the backend exactly. It already sends the contract header and handles the new lockout and error format. It also reads GeoJSON boundaries correctly and keeps the Maps key out of the code.

The problems are in **how location events are produced**. Three of them let the server record attendance for a worker who isn't on site, or hide the signals the server uses to catch that. They must be fixed before the app is used for real attendance (section 1). Five smaller items should be fixed before release (section 2).

File and line references are to that commit.

## 1. Must fix

### 1.1 Manual Clock In sends an ENTRY with a made-up location

**Where:** `MainActivity.kt` `handleClockToggle()` (about lines 1505–1560), and `EventReporter.kt` line 62, which maps `clock_in` to `ENTRY` and `clock_out` to `EXIT`.

**What happens:** tapping Clock In reports an `ENTRY`. If the phone has no current GPS fix, the coordinates fall back to the site's centre, then to the first point of its boundary, and finally to `0, 0`. The server checks the coordinates against the site polygon, and the site's own centre is inside it. So a worker can tap Clock In from home and be recorded as arriving on site. Clock Out likewise sends an `EXIT` wherever the worker is.

**Why it matters:** the contract's key rule is that the app never fabricates or changes location events. The server's spatial check is the only thing that decides attendance, and it can only check what the phone really measured.

**Fix:**

- `ENTRY` and `EXIT` come **only** from a real GPS fix that is inside (or outside) the boundary, as the geofence and radar code already does.
- A Clock In/Out button, if you keep one, may only start and stop tracking on the phone. It must not send `ENTRY` or `EXIT` itself, and it must never use a site's centre or boundary point as the worker's position.
- If there's no fix, send nothing and show "Waiting for GPS".

### 1.2 Every event claims 5 m accuracy

**Where:** `SyncEngine.kt` line 240: `accuracyMeters = 5.0f` for every event; line 236 sets `location_captured_at_utc` to the event time instead of the fix time.

**What happens:** the server flags `LOW_ACCURACY` fixes (for example 80 m in a building or with poor GPS) so a supervisor can review them. With every event claiming 5 m, that check never fires.

**Fix:** store and send the real `Location.accuracy` of the fix used for each event, and the real time of that fix in `location_captured_at_utc`. Keep the existing rule that skips very inaccurate pings, but send the true value on the events you do send.

### 1.3 Mock locations must be reported as mock

**Where:** `RadarService.kt` lines 193–197, `GeofenceBroadcastReceiver.kt` line 63 and `MainActivity.kt` line 3026 report `mock_location_detected`, which `EventReporter.kt` line 64 turns into an ordinary `PING`.

**Fix:** when the fix is a mock location, send the event with its real coordinates and `is_mock_location: true`. The server then flags it as `MOCK_LOCATION` for review. Please confirm the flag is set on these events (the `isMock` value in `SyncEngine.kt` line 241 must come from the fix itself), and add a test that a mock fix reaches the server with the flag set.

## 2. Should fix before release

### 2.1 Ping interval is hard-coded to 30 seconds

**Where:** `RadarService.kt` line 219. **Contract:** while inside a site, send a `PING` every `SETTINGS.confirmation_polling_interval_s` (default 300 s), and poll at `approach_polling_interval_s` (default 60 s) when approaching. Both come in the `SETTINGS` sync entity, and the client can change them. **Fix:** read both from `SETTINGS` and use them. Thirty seconds sends ten times the events, data and battery use the client agreed to.

### 2.2 The app runs its own login lockout

**Where:** `LoginActivity.kt` lines 36 and 217–221: after 5 failed attempts the app blocks login for 30 seconds on the phone. **Contract:** the server locks the account after 5 wrong passwords for 15 minutes (both are settings), and replies `403` with `code: ACCOUNT_LOCKED`, `reason` and `locked_until`. The app already reads that correctly (lines 244–258). **Fix:** remove the local counter, and rely on the server's reply and `locked_until` to show the wait. Two different lock rules will confuse workers and supervisors.

### 2.3 An old Google Maps key is in the public repository's history

**Where:** `app/src/main/AndroidManifest.xml` in commits `37e874c` and `5997345` (3–4 May 2026). The current code is clean: the key now comes from `MAPS_API_KEY`. **Fix:** whoever owns that key should **delete it** in their Google Cloud project, or at least restrict it to the app's package and SHA-1. Removing it from the code doesn't help, because anyone can read old commits of a public repository.

### 2.4 Package name `com.example.geoalarm`

**Where:** `app/build.gradle.kts`, `applicationId`. **Why:** Google Play doesn't accept `com.example` package names, and the client's Maps key will be locked to the package name. Choose the final name now, for example `com.<client>.fieldtracker`. Changing it later means a new key restriction and a reinstall on every phone.

### 2.5 Old copies of our documents in the repository root

**Where:** `09-mobile-sync-contract.md`, `18-mobile-integration-guide.md`, `mobile-team-notes-2026-11-19.md` and `openapi-mobile.json` at the root are the older versions (before revision 1.2.0). `mobile.zip` holds the current pack. **Fix:** delete the loose copies and keep only the current pack, so nobody builds against an outdated contract.

## 3. Already correct

- **Endpoints:** the 14 calls in `ApiService.kt` match the backend's 14 mobile endpoints exactly. Nothing calls the removed scorecard, and there's no push or Firebase setup.
- **Headers and tokens:** every request sends `X-Contract-Version: 1`. Token refresh and retry are handled in `ApiClient.kt`.
- **Errors:** the app branches on `code` and shows `detail` (RFC 7807). It handles `ACCOUNT_LOCKED` with `reason` and `locked_until`, plus `DEVICE_MISMATCH`, `ACCOUNT_DISABLED` and `DEVICE_NOT_ACTIVE`.
- **Logging:** headers only in debug builds, nothing in release, and `Authorization` redacted.
- **Maps key:** read from `MAPS_API_KEY` (Gradle property, environment variable or `local.properties`) into `com.google.android.geo.API_KEY`. No Map ID anywhere, so map loads stay free.
- **Boundaries:** `GeofenceHelper.ringToLatLng` swaps GeoJSON `[lng, lat]` to `LatLng(lat, lng)` correctly. Holes are excluded, and a 25 m edge buffer allows for GPS drift.
- **Sync:** `DELETE` changes are applied. Template-generated schedule items need no app change (they arrive as normal `SCHEDULE_ITEM` rows).
- **Device safety:** `allowBackup="false"`, cleartext traffic off, a stable device identifier, and biometric app lock.

## 4. Next steps and how to test

1. Fix 1.1 to 1.3 first. Those three decide whether attendance can be trusted.
2. Then fix 2.1 to 2.5. Item 2.3 needs whoever owns the old key to act today, whatever else happens.
3. Test against the Render backend (`https://field-worker-tracker-2.onrender.com/`) with the demo workers, and check the results on the web dashboard:
   - **No fix, Clock In:** with location off or indoors with no fix, tap Clock In. No `ENTRY` should reach the server, and Attendance should show nothing for that worker.
   - **Walk in and out:** at a demo site, `ENTRY` on arrival, a `PING` every 300 s (or whatever Settings says), `EXIT` on leaving. In Attendance, the day's timeline shows the real arrival and departure times.
   - **Accuracy:** indoors, the event detail on the web shows the real accuracy (often 20–80 m), and poor fixes are flagged `LOW_ACCURACY`.
   - **Mock location:** with a mock-location app enabled, events arrive flagged `MOCK_LOCATION`.
   - **Lockout:** 5 wrong passwords, then the 6th attempt shows the server's message and unlock time. After an Admin unlocks on the web, login works at once.
   - **Settings change:** an Admin changes `confirmation_polling_interval_s` on the web; after the next sync the app pings at the new interval.
4. Send back the version you tested and a short note per item (fixed, or why not). The backend team will check the server side of each test.
