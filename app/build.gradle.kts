plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.vmharvest.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.vmharvest.agent"
        minSdk = 30          // takeScreenshot 需要 API 30+
        targetSdk = 35
        versionCode = 4
        versionName = "0.4.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
}

dependencies {
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    implementation("androidx.core:core-ktx:1.15.0")
    // Material 3 组件库（View 版，不是 Compose）：
    // MaterialButton / MaterialCardView / TextInputLayout / MaterialToolbar 都在这里
    implementation("com.google.android.material:material:1.12.0")
    // 内置 OCR：ONNX Runtime（与远程服务同款 PP-OCRv6 small 模型）
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
}
