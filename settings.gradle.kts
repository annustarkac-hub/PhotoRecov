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
    }
}

rootProject.name = "PhoenixRecovery"

// :core       pure Kotlin/JVM: models, confidence policy, classifiers (no Android dependency)
// :engine     Android library: C++ recovery engine (NDK/CMake) + JNI + Kotlin wrapper
// :app        the Android application (Compose UI, Room, WorkManager, scanners)
// :benchmark  JVM tool: applies the app's ConfidencePolicy to host benchmark runs
include(":core", ":engine", ":app", ":benchmark")
