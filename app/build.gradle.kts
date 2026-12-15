plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.vmharvest.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = providers.gradleProperty("qaPackage").orNull ?: "com.vmharvest.agent"
        minSdk = providers.gradleProperty("qaMinSdk").orNull?.toInt() ?: 30          // takeScreenshot 需要 API 30+
        targetSdk = 35
        versionCode = 103
        versionName = "0.6.0"

        // uinput 注入通道要进原生层：Java 发不了 ioctl，
        // 而 /dev/uinput 的权限位里没有 app 的 gid。
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=none"
                cFlags += "-O2"
            }
        }
        ndk {
            // 只打包真机/模拟器都用的两个 ABI：armeabi-v7a 已不在支持范围
            // （脚本依赖的是 arm64 与 x86_64 设备）。
            abiFilters += (providers.gradleProperty("targetAbi").orNull?.let { listOf(it) } ?: listOf("arm64-v8a", "x86_64"))
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    ndkVersion = "27.2.12479018"

    sourceSets.getByName("main").jniLibs.srcDir(rootProject.file("build/android-ai/jniLibs"))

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
        jniLibs.useLegacyPackaging = true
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
