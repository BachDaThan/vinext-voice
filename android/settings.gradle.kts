// vinext-voice Android System TTS engine — Gradle settings.
// Build: open this directory in Android Studio, or `gradle assemblePlainDebug`
// (see android/README.md; the espeak flavor needs -PwithEspeakNg).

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

rootProject.name = "vinext-voice-android"
include(":app")
