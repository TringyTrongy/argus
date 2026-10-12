plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.argus.core"
    compileSdk = 37

    defaultConfig {
        minSdk = 33
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // ONNX Runtime 1.28.0 for Moonshine, replacing the 1.23.2 it bundles (scripts/fetch-deps.ps1 explains).
    sourceSets {
        getByName("main") { jniLibs.directories.add("../third_party/onnxruntime/jniLibs") }
    }
}

dependencies {
    api(libs.litertlm.android)
    api(libs.kotlinx.coroutines.android)
    api(libs.moonshine.voice)
    api(libs.sherpa.onnx)
    implementation(libs.gson)
    implementation(libs.androidx.core.ktx)
}
