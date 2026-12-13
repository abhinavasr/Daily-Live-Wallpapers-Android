import java.util.Properties
import java.io.FileInputStream


val releaseSigningProperties = Properties().apply {
    val file = rootProject.file("release-signing.properties")
    if (file.exists()) {
        FileInputStream(file).use { load(it) }
    }
}

// The key the app presents to the wallpaper API, mint it with POST /wallpaper-api/client-keys.
// Kept out of the repository for the same reason as the signing password: it ships in the bundle
// and is extractable from it, but it should not also sit in git history where rotating it later
// cannot take it back. A build with no properties file still compiles and runs -- the server
// answers unkeyed requests until WALLPAPER_CLIENT_KEY_MODE is set to enforce.
val clientApiProperties = Properties().apply {
    val file = rootProject.file("client-api.properties")
    if (file.exists()) {
        FileInputStream(file).use { load(it) }
    }
}
val clientApiKey: String = clientApiProperties.getProperty("clientApiKey", "")

plugins {
    id("com.android.application")
}

android {
    namespace = "xyz.abhinava.depthwallpaper"
    compileSdk = 36

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "xyz.abhinava.depthwallpaper"
        minSdk = 26
        targetSdk = 36
        versionCode = 23
        versionName = "0.3.2"
        buildConfigField("String", "API_BASE_URL", "\"https://ai.abhinava.xyz/agent\"")
        buildConfigField("String", "CLIENT_API_KEY", "\"$clientApiKey\"")
    }

    signingConfigs {
        create("release") {
            if (releaseSigningProperties.isNotEmpty()) {
                storeFile = rootProject.file(releaseSigningProperties.getProperty("storeFile"))
                storePassword = releaseSigningProperties.getProperty("storePassword")
                keyAlias = releaseSigningProperties.getProperty("keyAlias")
                keyPassword = releaseSigningProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("io.coil-kt:coil:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
}
