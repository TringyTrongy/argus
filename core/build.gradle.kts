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
}

dependencies {
    api(libs.litertlm.android)
    api(libs.kotlinx.coroutines.android)
    api(libs.moonshine.voice)
    api(libs.sherpa.onnx)
    implementation(libs.gson)
    implementation(libs.androidx.core.ktx)
}
