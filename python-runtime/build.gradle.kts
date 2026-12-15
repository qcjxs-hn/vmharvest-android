plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python") version "17.2.0"
}

android {
    namespace = "com.vmharvest.pythonruntime"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.vmharvest.pythonruntime"
        minSdk = providers.gradleProperty("qaMinSdk").orNull?.toInt() ?: 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        ndk { abiFilters += (providers.gradleProperty("targetAbi").orNull?.let { listOf(it) } ?: listOf("arm64-v8a", "x86_64")) }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

chaquopy { defaultConfig { version = "3.12" } }
