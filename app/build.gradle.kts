plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.cvfollow.android"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2 // Compose 1.13 needs at least 37.1
        }
    }

    defaultConfig {
        applicationId = "com.cvfollow.android"
        minSdk = 28 // Android 9: first version with per-lens camera info and factory lens calibration
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"

        ndk {
            // All test phones (A32 5G, S24, Honor 50) are 64-bit ARM; skipping other ABIs keeps
            // native build time and APK size down.
            abiFilters += "arm64-v8a"
        }
    }

    ndkVersion = "30.0.16248370"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
        }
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

    buildFeatures {
        compose = true
    }

    packaging {
        // The QNN delegate hands the NPU (DSP) a file path to its skeleton libraries, so native
        // libraries must be extracted on install rather than loaded from inside the APK.
        jniLibs { useLegacyPackaging = true }
    }

    androidResources {
        // Keep models uncompressed so they can be memory-mapped straight from the APK.
        noCompress += "tflite"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    implementation(libs.usb.serial)

    // Pose model on the Qualcomm NPU: LiteRT interpreter + Qualcomm AI Engine Direct (QNN) delegate.
    implementation(libs.litert)
    implementation(libs.qnn.litert.delegate)
    implementation(libs.qnn.runtime)

    testImplementation(libs.junit)
}
