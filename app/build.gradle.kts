plugins {
    id("com.android.application")
}

// Backend address baked into the build. Override without editing this file:
//   gradlew assembleDebug -PhumankeyBackend=http://192.168.1.50:8000
// It can also be changed on the watch in Settings.
val backendUrl = (project.findProperty("humankeyBackend") as String?) ?: "http://192.168.1.100:8000"

android {
    namespace = "com.razvan.humankey"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "com.razvan.humankey"
        // Runs on the Pixel Watch 3 (Wear OS 5/6) and still on the old D41 (Android 8.1).
        minSdk = 23
        targetSdk = 35
        versionCode = 2
        versionName = "0.2"
        buildConfigField("String", "BACKEND_URL", "\"$backendUrl\"")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}
