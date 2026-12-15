plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.cameratouchguard.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.cameratouchguard.app"
        minSdk = 36
        targetSdk = 36
        versionCode = 30
        versionName = "0.2.5"
    }

    buildTypes {
        release {
            // 个人使用：release 直接复用 debug 签名，保证 CI 产出的 APK 可直接安装
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        // AGP 8 默认关闭 AIDL 编译，UserService 接口需要它
        aidl = true
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    // 液态玻璃控件库（View 体系，MIT）：LiquidGlassTabBar/View 等
    implementation("com.github.QWEA0:liquidglass:2.0.11")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // Root 能力（策略链最高级）
    implementation("com.github.topjohnwu.libsu:core:6.0.0")

    // Shizuku 能力（策略链次高级）
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
