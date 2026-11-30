# Google Maps SDK – API key setup for the mobile app

Nov 30, 2026 · @SG Solutions

## Summary

**Yes, the app needs a Google Maps API key.** The Maps SDK for Android is a library you add with Gradle, but every map it shows checks a key against a Google Cloud project before Google sends the tiles. Without a valid key the map stays blank.

**It costs nothing for how our app uses maps**, as long as the app follows the rules in this document (most importantly: no Map ID). Google bills mobile maps without a Map ID at USD 0.00, with no usage limit.

**What we need from you, the mobile team:**

- the app's **package name** (applicationId);
- the **SHA-1** fingerprint of the **release** signing certificate, and of the **debug** certificate if you want maps in debug builds;
- your confirmation that the app reads the key from a build variable and puts it in `AndroidManifest.xml` (section 5).

The key itself comes from the **client's** Google Cloud project, not from yours. We create it, restrict it to your app, and send it to you privately. You never commit it to the repository.

## 1. Why a key is needed even though the SDK is a library

The Gradle dependency (`com.google.android.gms:play-services-maps`) is only the map engine. The map tiles, labels and satellite imagery come from Google's servers, and Google only serves them to a request that carries a valid key from a project with billing enabled. Google's Android setup guide says so directly: before using the Maps SDK for Android you need a project with a billing account and the Maps SDK for Android enabled, and the key goes into `AndroidManifest.xml` under `com.google.android.geo.API_KEY`.

If the app works for you today without you having added a key, check the manifest and the build files: a key is almost certainly there, perhaps from a sample project or a developer's own Google account. That key must be replaced before go-live (section 3).

## 2. Cost

Google bills the Android SDK by **map load**: one load each time the app creates a map object (a `GoogleMap` in a `MapView`, `SupportMapFragment` or Compose `GoogleMap`). Panning, zooming and switching map type on a map that's already shown don't add loads.

| What the app does | Google's SKU | Price |
| --- | --- | --- |
| Shows a map **without** a Map ID | Mobile Native Dynamic Maps | **USD 0.00, unlimited** |
| Shows a map **with** a Map ID (cloud styling) | Dynamic Maps (same as web) | billed per 1,000 loads after the monthly free amount |
| Street View panorama | Dynamic Street View | billed; **not used** in this app |
| Places, Geocoding, Directions from the app | separate APIs | billed; **not used** in this app |

Google's Android usage and billing page describes Mobile Native Dynamic Maps as a Google map object not loaded with a Map ID, priced at USD 0.00 per load, and states that all mobile usage of the Maps SDK for Android is unlimited.

So the app costs nothing as long as it never sets a Map ID and never calls Street View, Places, Geocoding or Directions. The web dashboard does use a Map ID, but that's a separate key and doesn't affect the app.

Google changes pricing from time to time. We'll recheck this page at go-live: <https://developers.google.com/maps/documentation/android-sdk/usage-and-billing>

## 3. Who does what

| Who | Does |
| --- | --- |
| **Client** | Owns the Google Cloud project and its billing account. The production key lives there, so the app keeps working after handover and any bill goes to the right company. |
| **Mobile team** | Sends the package name and SHA-1 fingerprints (section 7). Adds the key to the build as described in section 5. Follows the rules in section 6. |
| **Backend team (us)** | Creates the Android key in the client's project, restricts it to your app and to the Maps SDK for Android, sets a quota alert, and sends you the key privately. |

**Why a key from your own Google account won't do.** If the app ships with a key from a developer's or the mobile team's own project, the app stops showing maps the day that project is closed, its billing lapses or the person leaves. Use your own key only for local development until the client's key arrives, and make sure it's never the one in the release build.

**Why we need the package name and SHA-1.** The key is built into the APK, and anyone can extract it. Google lets us lock the key to one app: the package name plus the SHA-1 fingerprint of the certificate the app is signed with. Google then accepts the key only from the genuinely signed app. A copied key is useless anywhere else.

## 4. Creating and restricting the key (done by us, in the client's project)

This section is here so both teams know what's set up. You don't need to do these steps yourselves.

1. **Project and billing.** In Google Cloud Console, open the client's project (the same one as the web key) and check that a billing account is linked. Google requires billing even though these map loads are free.
2. **Enable the API.** APIs & Services → Library → **Maps SDK for Android** → Enable.
3. **Create the key.** Google Maps Platform → Credentials → Create credentials → API key. Name it, for example, `fwt-android-prod`. Create a separate key, never the web key: each key gets its own restrictions.
4. **Application restriction.** Under Key restrictions, choose **Android apps**, click **Add**, and enter the package name and the **release** SHA-1. Add the **debug** SHA-1 as a second entry if debug builds should show maps, or create a separate `fwt-android-dev` key for them.
5. **API restriction.** Choose **Restrict key** and select only **Maps SDK for Android**.
6. **Quota alert.** Google Maps Platform → Quotas → Maps SDK for Android: set an alert, so any unexpected use of this key (for example Street View added by mistake) is noticed.
7. **Send the key** to the mobile team privately: a password manager or a direct message, never email in plain text, a ticket or the repository.

After saving restrictions, Google can take up to a few minutes to apply them. A map that stays grey right after a change usually just needs a short wait.

## 5. Putting the key in the app

The key goes into `AndroidManifest.xml` as metadata inside `<application>`, filled from a build variable so the real value is never in the repository:

```xml
<application ...>
    <meta-data
        android:name="com.google.android.geo.API_KEY"
        android:value="${MAPS_API_KEY}" />
</application>
```

One simple way to set the variable, in the app module's `build.gradle.kts`:

```kotlin
import java.util.Properties

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    defaultConfig {
        manifestPlaceholders["MAPS_API_KEY"] =
            localProps.getProperty("MAPS_API_KEY")
                ?: System.getenv("MAPS_API_KEY")
                ?: ""
    }
}
```

- **On a developer's machine:** add `MAPS_API_KEY=...` to `local.properties`. That file is git-ignored by default in Android projects; check it is in yours.
- **On the build server or CI:** set `MAPS_API_KEY` as a secret environment variable.
- **Debug and release:** if you use separate dev and prod keys, set the placeholder per build type (`buildTypes { debug { ... } release { ... } }`) or per flavour.
- Google's Secrets Gradle Plugin does the same job, if you prefer it.

**Never** commit the key, hard-code it in Kotlin, or put it in `strings.xml`.

Use the name `com.google.android.geo.API_KEY`, not the older `com.google.android.maps.v2.API_KEY`. Only one of the two may be in the manifest.

## 6. Rules for the app

1. **No Map ID.** Don't set `mapId` in `GoogleMapOptions`, the XML `map:mapId` attribute or Compose `MapProperties`. A Map ID moves every map load from free to billed. For a custom look, use JSON map styling (`MapStyleOptions`), which stays free.
2. **One map per screen, created once.** Keep the map in the screen's fragment or composable, and update markers and polygons on it rather than recreating it. Recreating it costs nothing today, but it's slower and would cost money if a Map ID were ever added.
3. **No other Google APIs from the app.** No Street View, Places, Geocoding or Directions calls. The app gets everything it needs from our backend.
4. **Boundaries:** the backend sends each worksite boundary as a **GeoJSON Polygon**, as described in the mobile handover document (`mobile-handover-v1.md`). GeoJSON lists coordinates as **\[longitude, latitude\]**, while Google's `LatLng` takes **(latitude, longitude)**, so swap them when converting:

```kotlin
// ring = polygon.coordinates[0], e.g. [[55.2708, 25.2048], ...]  (lng, lat)
val points = ring.map { (lng, lat) -> LatLng(lat, lng) }
map.addPolygon(
    PolygonOptions()
        .addAll(points)
        .strokeWidth(4f)
)
```

If the shapes land in the sea or in another country, the order is the wrong way round. Dubai is about latitude 25, longitude 55.

5. **Map type:** the normal road map is fine (`MAP_TYPE_NORMAL`). Satellite (`MAP_TYPE_SATELLITE` or `HYBRID`) is also free, if the team wants to offer it.
6. **No key, no crash.** If the key is missing or rejected, the map shows grey with an error in Logcat (`Authorization failure`). The rest of the app, including location tracking and sync, must keep working; the map is display only.

## 7. What to send us, and the checklist

**Send us:**

| Item | How to get it |
| --- | --- |
| Package name | `applicationId` in the app module's `build.gradle.kts` |
| Release SHA-1 | From the release keystore: `keytool -list -v -keystore <release.jks> -alias <alias>`. If the app is signed by **Google Play App Signing**, use the SHA-1 under Play Console → your app → Setup → App signing → *App signing key certificate*. That is the certificate users' phones actually see. |
| Debug SHA-1 | `keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android -keypass android`, or run Gradle's `signingReport` task in Android Studio |
| Any other signing keys | for example an internal test build signed differently |

The SHA-1 is a public fingerprint, not a secret, so it's fine to send by normal message. Never send the keystore file or its passwords.

**Checklist before release:**

- [ ] The manifest has `com.google.android.geo.API_KEY` filled from `MAPS_API_KEY`
- [ ] The key isn't anywhere in the repository (search for `AIza`, which every Google key starts with)
- [ ] The release build uses the client's production key, not a developer key
- [ ] No Map ID is set anywhere
- [ ] No Street View, Places, Geocoding or Directions calls in the app
- [ ] Boundaries convert \[lng, lat\] → `LatLng(lat, lng)` and show in the right place on the demo worksites
- [ ] With the key removed, the map shows grey and the rest of the app still works

Questions: ask the backend team. The full list of backend changes for the app is in the mobile handover document (`mobile-handover-v1.md`).
