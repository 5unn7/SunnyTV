plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    lint {
        textReport = true
        textOutput = file("stdout")
    }
    namespace = "com.sunnytv.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.sunnytv.app"
        minSdk = 29          // Android 10: needed for audio playback capture
        targetSdk = 35
        versionCode = 18
        versionName = "0.6.2"
        // Google Maps on the car home. CI passes the MAPS_API_KEY secret; without it the
        // car home falls back to the CARTO map. The key is restricted to this app's signature.
        val mapsKey = System.getenv("MAPS_API_KEY") ?: (project.findProperty("MAPS_API_KEY") as String?) ?: ""
        manifestPlaceholders["mapsApiKey"] = mapsKey
        buildConfigField("boolean", "GOOGLE_MAPS", if (mapsKey.isNotBlank()) "true" else "false")
    }

    buildTypes {
        release {
            // Off until R8 rules are tested on a device; sideloaded size is fine.
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging {
        resources { excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES") }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.car.app:app:1.4.0")
    implementation("com.google.android.gms:play-services-maps:19.2.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5") // Play services pulls an old Fragment; Activity Result needs 1.3+
    implementation("androidx.media3:media3-exoplayer:1.5.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.0")
    implementation("androidx.media3:media3-exoplayer-dash:1.5.0")
    implementation("androidx.media3:media3-ui:1.5.0")
    // Built-in Wireless debugging client, to install SunnyTV with the Play mark Android Auto needs
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("com.github.MuntashirAkon:sun-security-android:1.1")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
}
