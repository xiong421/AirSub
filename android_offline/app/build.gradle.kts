import com.android.build.gradle.internal.api.BaseVariantOutputImpl

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.airsub.offline"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.airsub.offline"
        minSdk = 29
        targetSdk = 36
        versionCode = 2
        versionName = "1.0.1"

        ndk {
            // 覆盖 99%+ Android 10~16 64 位设备（含一加 13 骁龙 8 Elite），大幅精简 APK 体积
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 使用调试签名方便免配置直接侧载安装（正式上架时可替换为正式 keystore）
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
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
        viewBinding = true
    }

    packaging {
        jniLibs {
            // Android 15/16 (API 35/36) 强制 16KB 内存页对齐必需：.so 在 APK 中不压缩且按 16KB 边界存储
            useLegacyPackaging = false
        }
    }

    applicationVariants.all {
        val ver = versionName
        outputs.all {
            val outImpl = this as? BaseVariantOutputImpl
            outImpl?.outputFileName = "浮影字幕-离线版-v${ver}-arm64.apk"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
