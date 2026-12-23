import com.android.build.gradle.internal.api.BaseVariantOutputImpl

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.localasr.subtitle"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.localasr.subtitle"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    applicationVariants.all {
        val variant = this
        val apkName = "浮盈字幕-需要pc服务端.apk"
        variant.outputs.all {
            val outImpl = this as? BaseVariantOutputImpl
            outImpl?.outputFileName = apkName
        }
        val repoRootDir = rootProject.projectDir.parentFile
        variant.assembleProvider.configure {
            doLast {
                variant.outputs.forEach { out ->
                    val src = out.outputFile
                    if (src.exists()) {
                        src.copyTo(File(repoRootDir, apkName), overwrite = true)
                    }
                }
            }
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
