import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

fun prop(key: String): String? = findProperty(key) as? String ?: localProps.getProperty(key) ?: System.getenv(key)

// The head unit is arm64; -PabiFilters=x86_64 builds for the emulator.
val abis = prop("abiFilters")?.split(',') ?: listOf("arm64-v8a")

android {
    namespace = "com.carlosrpg.whatsappauto"
    // GeckoView 159's metadata asks for API 37 minor 2.
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "com.carlosrpg.whatsappauto"
        minSdk = 30
        // The head unit's own version (Android Automotive 11), as QuickSettings: Bluetooth needs no prompt there.
        targetSdk = 30
        val version = prop("appVersionName") ?: "0.1.0"
        val (major, minor, patch) = version.substringBefore('-').split('.').map(String::toInt)
        versionCode = major * 1_000_000 + minor * 1_000 + patch
        versionName = version
        ndk { abiFilters += abis }
        buildConfigField("String", "WHATSAPP_URL", "\"https://web.whatsapp.com/\"")
    }
    signingConfigs {
        // The same key as QuickSettings: each app only answers the other when the signatures match.
        create("release") {
            storeFile = rootProject.file(prop("RELEASE_STORE_FILE") ?: "release.keystore")
            storePassword = prop("RELEASE_STORE_PASSWORD")
            keyAlias = prop("RELEASE_KEY_ALIAS")
            keyPassword = prop("RELEASE_KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            // A stand-in page (tools/fake-whatsapp) instead of the real site: no account needed.
            prop("waUrl")?.let { buildConfigField("String", "WHATSAPP_URL", "\"$it\"") }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // Gecko's libraries compressed in the APK: a third of the size to carry to the car on a stick.
    packaging { jniLibs.useLegacyPackaging = true }
    lint { disable += listOf("ExpiredTargetSdkVersion", "OldTargetApi") }
}

dependencies {
    implementation(libs.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.coroutines.android)
    implementation(libs.geckoview)
    // What GeckoView pulls in, at the versions AABrowser-Motion resolves to as well: one set to keep in the cache.
    constraints {
        implementation("com.google.android.gms:play-services-base:18.8.0")
        implementation("com.google.android.gms:play-services-tasks:18.4.0")
        implementation("androidx.fragment:fragment:1.5.4")
        implementation("androidx.customview:customview:1.2.0")
        implementation("androidx.core:core:1.19.1")
        implementation("androidx.lifecycle:lifecycle-runtime:2.11.0")
        implementation("androidx.savedstate:savedstate:1.4.0")
    }
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
