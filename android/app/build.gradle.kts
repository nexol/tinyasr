plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.nexol.tinyasr"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.nexol.tinyasr"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            val ks = rootProject.file("tinyasr-release.jks")
            if (ks.exists()) {
                storeFile = ks
                storePassword = System.getenv("TINYASR_STORE_PASS") ?: "tinyasr1234"
                keyAlias = "tinyasr"
                keyPassword = System.getenv("TINYASR_KEY_PASS") ?: "tinyasr1234"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            val relSigning = signingConfigs.findByName("release")
            signingConfig = if (relSigning?.storeFile != null) relSigning else signingConfigs.getByName("debug")
        }
    }

    androidResources {
        noCompress += listOf("gz", "tzf", "onnx", "bin", "tpar")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.google.mlkit:translate:17.0.3")
}
