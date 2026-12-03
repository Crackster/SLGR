// Version of the Android Gradle plugin (AGP). 9.0.x is the newest one that
// Android Studio Panda 1 (2025.3.1) can open. AGP 9 compiles Kotlin by itself,
// so no separate Kotlin plugin is needed.
plugins {
    id("com.android.application") version "9.0.1" apply false
}