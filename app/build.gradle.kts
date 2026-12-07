import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.smslook.tracker"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.smslook.tracker"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        val gpsApiUrl = providers.gradleProperty("gpsApiUrl").getOrElse("https://api-gps-desa.duckdns.org")
        val apiUri = URI(gpsApiUrl)
        require(apiUri.scheme == "https" && apiUri.host != null && apiUri.userInfo == null &&
            apiUri.rawQuery == null && apiUri.rawFragment == null && '"' !in gpsApiUrl && '\\' !in gpsApiUrl) {
            "gpsApiUrl debe indicar una URL HTTPS base de api-gps"
        }
        buildConfigField("String", "GPS_API_URL", "\"$gpsApiUrl\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
}
