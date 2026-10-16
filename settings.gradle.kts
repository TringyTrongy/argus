pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Local repo for AARs that are only published as GitHub release assets (see scripts/fetch-deps.ps1).
        maven { url = uri("third_party/maven") }
    }
}

rootProject.name = "Sago"
include(":core", ":bench", ":app", ":realsense")
