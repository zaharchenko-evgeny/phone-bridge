plugins {
    id("com.android.application") version "9.1.0"
    id("org.jetbrains.kotlin.android") version "2.4.0" apply false
}
android {
    namespace = "bridge.phone"
    compileSdk = 36
    defaultConfig {
        applicationId = "bridge.phone"
        minSdk = 28
        targetSdk = 36
        // CI passes the release tag (v1.2.3 -> 1.2.3) and the run number. Local builds keep these defaults.
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 9
        versionName = System.getenv("VERSION_NAME") ?: "0.9"
    }
    // Release signing comes only from environment variables (GitHub Actions secrets).
    // Without them, assembleRelease produces an unsigned APK. Never commit a keystore.
    val keystore = System.getenv("SIGNING_KEYSTORE_PATH")
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("SIGNING_STORE_PASSWORD")
            keyAlias = System.getenv("SIGNING_KEY_ALIAS")
            keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            if (keystore != null) signingConfig = signingConfigs.getByName("release")
        }
    }
}
dependencies {
    implementation("com.google.android.material:material:1.14.0")
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.20.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    implementation("com.google.mlkit:genai-prompt:1.0.0")
    implementation("com.google.mlkit:genai-schema:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.yaml:snakeyaml:2.4")
    testImplementation("junit:junit:4.13.2")
    // android.jar only has stubs of org.json. LiveDriver tests need the real classes and a local server.
    testImplementation("org.json:json:20250517")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
