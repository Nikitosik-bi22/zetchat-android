plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
if (file("google-services.json").isFile) apply(plugin = "com.google.gms.google-services")

val signPath = providers.environmentVariable("ZETCHAT_KEYSTORE").orNull
android {
    namespace = "ru.zetchat.app"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "ru.zetchat.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 4
        versionName = "0.1.3"
    }
    if (signPath != null) {
        signingConfigs.create("distribution") {
            storeFile = file(signPath)
            storePassword = providers.environmentVariable("ZETCHAT_KEYSTORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("ZETCHAT_KEY_ALIAS").orElse("zetchat").get()
            keyPassword = providers.environmentVariable("ZETCHAT_KEY_PASSWORD").get()
        }
        buildTypes.getByName("release") { signingConfig = signingConfigs.getByName("distribution") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.webkit:webkit:1.13.0")
    implementation(platform("com.google.firebase:firebase-bom:34.0.0"))
    implementation("com.google.firebase:firebase-messaging")
}
