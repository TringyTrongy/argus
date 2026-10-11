// AGP 9 compiles Kotlin itself ("built-in Kotlin"). Declaring the Compose compiler plugin at
// the root with Kotlin 2.4.x also lifts the Kotlin compiler above AGP's bundled 2.2.x, which
// LiteRT-LM 0.18 needs (it is compiled against Kotlin 2.4 metadata).
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
