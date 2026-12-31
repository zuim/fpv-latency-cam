plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.fpvlatency.cam"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.fpvlatency.cam"
        minSdk = 28
        targetSdk = 35
        versionCode = 11
        versionName = "0.6.2"
    }

    signingConfigs {
        // The key of every APK handed out so far; another one would make the phone refuse the update. It is not in the
        // repository. Without it the build uses the computer's own debug key.
        val key = rootProject.file("../signing/debug.keystore")
        if (key.exists()) getByName("debug") {
            storeFile = key
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        // The one to hand out: Android runs it faster than a debug build. Same key, so either replaces the other.
        release {
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(project(":core"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
