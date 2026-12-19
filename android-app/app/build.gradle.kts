plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.webdroid.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.webdroid.app"
        minSdk = 26 // HEVC hardware encoding and advanced Camera2/CameraX features
        targetSdk = 35
        val githubRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
        versionCode = githubRunNumber ?: 1
        versionName = if (githubRunNumber != null) "1.0.$githubRunNumber" else "1.0"
        buildConfigField("String", "GITHUB_REPO", "\"RicDM/WebDroid\"")
        val readToken = (System.getenv("WEBDROID_READ_TOKEN") ?: "").replace("\"", "")
        buildConfigField("String", "GITHUB_TOKEN", "\"$readToken\"")
    }

    signingConfigs {
        create("sharedDebug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("sharedDebug")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("sharedDebug")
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
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.10.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // CameraX core library using the camera2 implementation
    val camerax_version = "1.4.1"
    implementation("androidx.camera:camera-core:${camerax_version}")
    implementation("androidx.camera:camera-camera2:${camerax_version}")
    implementation("androidx.camera:camera-lifecycle:${camerax_version}")
    implementation("androidx.camera:camera-view:${camerax_version}")
    
    // CameraX Extensions (for Portrait/Bokeh mode on supported devices)
    implementation("androidx.camera:camera-extensions:${camerax_version}")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Lifecycle Service (for CameraService foreground service)
    implementation("androidx.lifecycle:lifecycle-service:2.7.0")
}
