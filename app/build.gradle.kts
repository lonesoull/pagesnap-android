plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val appVersionName = project.findProperty("APP_VERSION_NAME")?.toString() ?: "1.0.0"
val appVersionCode = project.findProperty("APP_VERSION_CODE")?.toString()?.toIntOrNull() ?: 1

android {
    namespace = "com.pagesnap.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.pagesnap.agent"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        // Optional defaults; can also be configured inside the app UI
        buildConfigField("String", "DEFAULT_GITHUB_REPO", "\"${System.getenv("GITHUB_REPOSITORY") ?: ""}\"")
    }

    signingConfigs {
        val ksPath = System.getenv("KEYSTORE_PATH")
        if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("KEY_ALIAS") ?: "pagesnap"
                keyPassword = System.getenv("KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
