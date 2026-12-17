plugins { id("com.android.application") version "9.1.0" }
android {
    namespace = "bridge.lab.laya"
    compileSdk = 36
    defaultConfig {
        applicationId = "bridge.lab.laya"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += "arm64-v8a" }
    }
}
dependencies { implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0") }

// Explicit file list keeps local credentials, caches and full-precision weights out of the APK.
val probeAssets = tasks.register<Sync>("prepareProbeAssets") {
    from(rootProject.file("../../../.private/laya")) { include("policy.onnx", "probes.json") }
    into(layout.buildDirectory.dir("probeAssets"))
    doFirst { check(source.files.size == 2) { "Run export_probe.py before building the probe" } }
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("probeAssets").get().asFile)
tasks.named("preBuild") { dependsOn(probeAssets) }
android.androidResources.noCompress += "onnx"
