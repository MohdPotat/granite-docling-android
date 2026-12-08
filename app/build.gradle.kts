plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// ABIs to build. arm64-v8a is the phone; x86_64 lets the app run in the Android emulator (CPU only).
// Override with: ./gradlew assembleDebug -Pabis=arm64-v8a
val abiList = (project.findProperty("abis") as String? ?: "arm64-v8a,x86_64").split(",").map { it.trim() }

android {
    namespace = "io.github.mohdpotat.gdv2"
    compileSdk = 36
    ndkVersion = "29.0.13113456"

    defaultConfig {
        applicationId = "io.github.mohdpotat.gdv2"
        minSdk = 31          // Android 12: needed for <uses-native-library> (the phone's libOpenCL.so)
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        ndk { abiFilters += abiList }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_shared")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    buildTypes {
        debug {
            // Native code is always built Release (see CMAKE_BUILD_TYPE above); a Debug ggml is ~10x slower.
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            // v0.x: signed with the local debug key so the release APK installs without extra setup.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { jvmToolchain(17) }

    packaging {
        jniLibs {
            // ggml loads its backends (CPU variants, OpenCL) with dlopen from nativeLibraryDir,
            // so the .so files must be extracted at install time.
            useLegacyPackaging = true
            // Built only to link against; the phone's own Adreno driver provides libOpenCL.so at run time.
            excludes += "**/libOpenCL.so"
        }
    }

    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.material)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
}
