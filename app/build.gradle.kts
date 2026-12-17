import java.util.Properties
import java.io.FileInputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.example.geoalarm"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.geoalarm"
        minSdk = 24
        targetSdk = 36
        versionCode = 3
        versionName = "2.2"

        val apiBaseUrl = (project.findProperty("FWT_API_BASE_URL") as? String)
            ?: System.getenv("FWT_API_BASE_URL")
            ?: error("Set FWT_API_BASE_URL, e.g. https://fieldtracker.italianplanters.com/api")
        require(apiBaseUrl.startsWith("https://") && !apiBaseUrl.endsWith("/")) {
            "FWT_API_BASE_URL must be https:// with no trailing slash"
        }
        buildConfigField("String", "API_BASE_URL", "\"$apiBaseUrl\"")

        // --- THE VAULT READER ---
        val keystoreProperties = Properties()
        val keystorePropertiesFile = rootProject.file("local.properties")
        if (keystorePropertiesFile.exists()) {
            keystoreProperties.load(FileInputStream(keystorePropertiesFile))
        }

        // Safely inject the key using priority: project property -> env var -> local.properties
        val mapsKey = (project.findProperty("MAPS_API_KEY") as? String)
            ?: System.getenv("MAPS_API_KEY")
            ?: keystoreProperties.getProperty("MAPS_API_KEY")
            ?: ""
        manifestPlaceholders["MAPS_API_KEY"] = mapsKey
        // ------------------------
    }

    signingConfigs {
        create("release") {
            val releaseKeystoreProps = Properties()
            val releaseKeystoreFile = rootProject.file("keystore.properties")
            if (releaseKeystoreFile.exists()) {
                FileInputStream(releaseKeystoreFile).use { releaseKeystoreProps.load(it) }
                val storePath = releaseKeystoreProps.getProperty("storeFile")?.trim()
                if (!storePath.isNullOrEmpty()) {
                    storeFile = rootProject.file(storePath)
                }
                storePassword = releaseKeystoreProps.getProperty("storePassword")
                keyAlias = releaseKeystoreProps.getProperty("keyAlias")
                keyPassword = releaseKeystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            val releaseKeystoreFile = rootProject.file("keystore.properties")
            if (releaseKeystoreFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    implementation("com.google.android.gms:play-services-maps:18.2.0")
    implementation("com.google.android.gms:play-services-location:21.1.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")

    // Retrofit2 & Networking
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Biometric Authentication (Like GPay)
    implementation("androidx.biometric:biometric:1.1.0")
}