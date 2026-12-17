plugins {
    id("com.android.application") version "9.1.0"
    id("org.jetbrains.kotlin.android") version "2.4.0" apply false
}
android {
    namespace = "bridge.lab"
    compileSdk = 36
    defaultConfig {
        applicationId = "bridge.lab"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += "arm64-v8a" }
    }
}
dependencies { implementation("com.google.ai.edge.litertlm:litertlm-android:0.20.1") }
