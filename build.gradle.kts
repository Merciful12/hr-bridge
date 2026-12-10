plugins {
    id("com.android.application") version "9.5.3" apply false
    // AGP 9 compiles Kotlin itself; this plugin's version also selects the Kotlin Gradle plugin version.
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}
