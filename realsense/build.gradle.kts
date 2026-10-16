plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.sago.realsense"
    compileSdk = 37
    // r28 links native libraries for 16 KB pages by default.
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 33
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                // librealsense's source, from scripts/fetch-deps.ps1. The static C++ runtime keeps
                // this library clear of the other native libraries' copies.
                arguments += listOf(
                    "-DLIBREALSENSE_DIR=${rootDir.invariantSeparatorsPath}/third_party/librealsense",
                    "-DANDROID_STL=c++_static",
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
}
