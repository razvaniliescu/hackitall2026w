plugins {
    id("com.android.application")
}

// Same property as the watch app:  gradlew :bank:assembleDebug -PhumankeyBackend=http://192.168.1.50:8000
// It can also be changed in the app: More > Demo settings.
val backendUrl = (project.findProperty("humankeyBackend") as String?) ?: "http://192.168.1.100:8000"

android {
    namespace = "com.razvan.bankdemo"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "com.razvan.bankdemo"
        minSdk = 28          // BiometricPrompt
        targetSdk = 34       // 35+ forces edge-to-edge layouts; not worth it for a demo
        versionCode = 1
        versionName = "0.1"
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
