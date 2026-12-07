import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
// This opt-in build can be installed next to the released app. It has no push
// registration until its distinct application ID has its own Firebase client.
val sideBySidePreview = providers.gradleProperty("zetchatSideBySidePreview")
    .map { it == "true" }.orElse(false).get()
val releaseId = if (sideBySidePreview) "ru.zetchat.app.preview" else "ru.zetchat.app"
val firebaseConfig = file("google-services.json")
val previewFirebase = sideBySidePreview && firebaseConfig.isFile && run {
    val parsed = JsonSlurper().parse(firebaseConfig) as? Map<*, *>
    val clients = parsed?.get("client") as? List<*>
    clients?.any { client ->
        val info = (client as? Map<*, *>)?.get("client_info") as? Map<*, *>
        val android = info?.get("android_client_info") as? Map<*, *>
        android?.get("package_name") == releaseId
    } == true
}
if (sideBySidePreview) {
    check(!file("src/release/google-services.json").exists() && !file("src/debug/google-services.json").exists()) {
        "For a side-by-side APK, use app/google-services.json with the preview app package only."
    }
    check(!providers.gradleProperty("zetchatRequirePreviewFirebase").isPresent || previewFirebase) {
        "No Firebase Android client for ru.zetchat.app.preview in app/google-services.json."
    }
}
if (previewFirebase || (!sideBySidePreview && firebaseConfig.isFile)) {
    apply(plugin = "com.google.gms.google-services")
}

// Independent keystores prevent accidental release signing across application IDs.
val signingPrefix = if (sideBySidePreview) "ZETCHAT_PREVIEW_" else "ZETCHAT_"
val signPath = providers.environmentVariable(signingPrefix + "KEYSTORE").orNull
android {
    namespace = "ru.zetchat.app"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = releaseId
        minSdk = 24
        targetSdk = 35
        versionCode = if (sideBySidePreview) 7 else 5
        versionName = if (sideBySidePreview) "0.1.6-preview" else "0.1.4"
        manifestPlaceholders["zetchatAppLabel"] = if (sideBySidePreview) "ZETchat Preview" else "@string/app_name"
    }
    if (signPath != null) {
        signingConfigs.create("distribution") {
            storeFile = file(signPath)
            storePassword = providers.environmentVariable(signingPrefix + "KEYSTORE_PASSWORD").get()
            keyAlias = providers.environmentVariable(signingPrefix + "KEY_ALIAS").orElse(if (sideBySidePreview) "zetchat-preview" else "zetchat").get()
            keyPassword = providers.environmentVariable(signingPrefix + "KEY_PASSWORD").get()
        }
        buildTypes.getByName("release") { signingConfig = signingConfigs.getByName("distribution") }
    }
    buildFeatures { buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.webkit:webkit:1.13.0")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-video:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation(platform("com.google.firebase:firebase-bom:34.0.0"))
    implementation("com.google.firebase:firebase-messaging")
}
