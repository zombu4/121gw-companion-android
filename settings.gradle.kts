// Gradle settings of the native Android app of the 121GW companion.  The protocol library :meter121kit is a pure
// Kotlin/JVM module (no Android dependency), so its tests run on the JVM; the Android application module :app is added
// by the app part of the project.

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

rootProject.name = "121gw-companion-android"

include(":meter121kit")
include(":app")
