plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.clipsync"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.clipsync"
        minSdk = 28
        targetSdk = 34
        versionCode = 19
        versionName = "1.15"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}
