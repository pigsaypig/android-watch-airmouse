plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.pigsaypig.airmouse"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.pigsaypig.airmouse"
        minSdk = 30
        targetSdk = 35
        versionCode = 4
        versionName = "0.3.1"
    }

    // Fixed throwaway debug key, committed on purpose so every CI build has the
    // same signature and can be installed over the previous one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
}
