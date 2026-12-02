plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "uz.aitarjimon.youtube"
    compileSdk = 35

    defaultConfig {
        applicationId = "uz.aitarjimon.youtube"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "3.3.0"
    }

    signingConfigs {
        create("release") {
            val ksFile = file("release-key.jks")
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = System.getenv("KS_PASS") ?: "uztarjimon2026"
                keyAlias = "youtubeuz"
                keyPassword = System.getenv("KS_PASS") ?: "uztarjimon2026"
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isDebuggable = false
            signingConfig = signingConfigs.getByName("release")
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

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
}
