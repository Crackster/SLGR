import java.util.Properties

plugins {
    id("com.android.application")
}

// Signing key for release builds. keystore.properties is private and not on GitHub;
// without it the release APK is built unsigned.
val keyFile = rootProject.file("keystore.properties")
val key = Properties().apply { if (keyFile.exists()) keyFile.inputStream().use { load(it) } }

android {
    namespace = "io.github.crackster.slgr"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.crackster.slgr"
        minSdk = 29      // Android 10
        targetSdk = 36
        versionCode = 13
        versionName = "2.0.1"
    }

    signingConfigs {
        if (keyFile.exists()) create("release") {
            storeFile = rootProject.file(key.getProperty("storeFile"))
            storePassword = key.getProperty("storePassword")
            keyAlias = key.getProperty("keyAlias")
            keyPassword = key.getProperty("keyPassword")
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.findByName("release") }   // null = unsigned
    }
    buildFeatures {
        buildConfig = true   // gives us BuildConfig.VERSION_NAME for session.json
    }
}

dependencies {
    implementation("androidx.core:core:1.17.0")                  // ServiceCompat.startForeground, FileProvider
    implementation("androidx.lifecycle:lifecycle-service:2.9.4") // Service with a lifecycle (CameraX needs one)
    implementation("androidx.camera:camera-camera2:1.5.3")       // CameraX
    implementation("androidx.camera:camera-lifecycle:1.5.3")
    implementation("androidx.media3:media3-muxer:1.9.2")         // MP4 and WebM writer
    implementation("androidx.media3:media3-container:1.9.2")     // its "rotate by N degrees" entry
    implementation("androidx.heifwriter:heifwriter:1.2.0")       // HEIC photos
    implementation("com.google.zxing:core:3.5.3")                // QR codes
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")  // MQTT
    implementation("org.mozilla:rhino-runtime:1.7.15")           // JavaScript of the user's own BLE decoders
}