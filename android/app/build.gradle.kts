plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.shinsuke.sleipnir"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shinsuke.sleipnir"
        minSdk = 26
        targetSdk = 35
        versionCode = 11
        versionName = "1.0.10"

        ndk {
            val abiProp = project.findProperty("abiFilters") as String?
            abiFilters += if (!abiProp.isNullOrBlank()) {
                abiProp.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            } else {
                listOf("arm64-v8a")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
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

dependencies {
    // Zero AndroidX / Compose / Material dependencies for minimal APK size and fastest cold start
}
