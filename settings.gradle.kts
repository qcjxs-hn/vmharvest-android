pluginManagement {
    // 国内镜像放最前：插件（AGP / Kotlin）优先从阿里云拉，拉不到的再回落官方源
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        google()
        mavenCentral()
    }
}

rootProject.name = "vmharvest-agent"
include(":app")

// Optional separately installed CPython worker; the Agent APK does not depend on it.
if (providers.gradleProperty("pythonRuntime").isPresent) include(":python-runtime")
