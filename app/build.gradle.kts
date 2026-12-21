plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.example.voiceprice"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.example.voiceprice"
        minSdk = 24; targetSdk = 34; versionCode = (System.currentTimeMillis() / 60000).toInt(); versionName = "1.0"
    }
    signingConfigs {
        create("fixed") {
            storeFile = file("app.p12"); storeType = "PKCS12"
            storePassword = "voiceprice"; keyAlias = "app"; keyPassword = "voiceprice"
        }
    }
    buildTypes { getByName("debug") { signingConfig = signingConfigs.getByName("fixed") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
