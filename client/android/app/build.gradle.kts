import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val mapsKey = providers.environmentVariable("MAPS_API_KEY").orNull?.trim()?.takeIf { it.isNotEmpty() }
    ?: rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { input ->
        Properties().apply { load(input) }.getProperty("MAPS_API_KEY")?.trim()
    }.orEmpty()

android {
    namespace = "dev.miao.locus"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "dev.miao.locus"
        minSdk = 37
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        manifestPlaceholders["MAPS_API_KEY"] = mapsKey
        buildConfigField("boolean", "GOOGLE_MAPS_CONFIGURED", mapsKey.isNotEmpty().toString())
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    androidResources { noCompress += "pmtiles" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("org.maplibre.gl:android-sdk-opengl:13.7.1")
    implementation("com.google.android.gms:play-services-maps:20.1.0")
    implementation("com.google.geometry:s2-geometry:2.0.0")
    constraints {
        implementation("com.google.guava:guava:33.8.0-android") {
            because("S2 requests an old JRE Guava that duplicates AndroidX's ListenableFuture")
        }
    }
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("no.nordicsemi.android:ble:2.11.0")
    implementation("com.github.mik3y:usb-serial-for-android:3.12.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.work:work-runtime:2.12.0")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
