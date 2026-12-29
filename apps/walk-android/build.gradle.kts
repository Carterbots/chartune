// chartune Walk (Android) - Kotlin / Jetpack Compose, no XML layouts.
// Native code is the pure-C JNI bridge in src/main/cpp, which links the
// shared libctune core (core/libctune) with the Oboe Android backend.
//
// Dependency notes against the locked stack in SPEC.md section 2:
//  - AMap 3D map SDK (mainland China) and MapLibre Android SDK (global,
//    OSM) are the locked map providers, both hidden behind MapAdapter.
//  - OkHttp is the single minimal addition outside the locked stack:
//    Android has no built-in WebSocket client API, and the sync protocol
//    (SPEC 5.2) requires wss:// peer_state exchange. It serves
//    SyncClient and the authenticated Echo/UGC HTTP clients
//    (EchoClient.kt); weather/catalogue HTTP stays on
//    HttpURLConnection. No other third-party library is used:
//    recording is platform AudioRecord, playback MediaPlayer.
plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.0.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
}

fun deploymentProperty(name: String, fallback: String): String =
    providers.gradleProperty(name).orNull ?: fallback

android {
    namespace = "com.chartune.walk"
    compileSdk = 35
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.chartune.walk"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        // Backend endpoints (own Go server only; no third-party weather
        // keys on the client). Override via gradle properties.
        buildConfigField(
            "String", "API_BASE_URL",
            "\"${deploymentProperty("chartune.apiBaseUrl", "https://api.chartune.example")}\""
        )
        buildConfigField(
            "String", "SYNC_WS_URL",
            "\"${deploymentProperty("chartune.syncWsUrl", "wss://api.chartune.example/ws/sync")}\""
        )
        // AMap SDK key, injected at build time; empty in source control.
        manifestPlaceholders["AMAP_API_KEY"] =
            deploymentProperty("chartune.amapApiKey", "")

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        compose = true
        buildConfig = true
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Locked map providers (SPEC section 2), accessed only via MapAdapter.
    implementation("com.amap.api:3dmap:10.0.600")
    implementation("org.maplibre.gl:android-sdk:11.5.1")

    // Minimal non-locked dependency, WebSocket client only (see header).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
