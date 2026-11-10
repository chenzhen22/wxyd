plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.cyz.wxyd"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.cyz.wxyd"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "0.3.0"
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file("wxyd-release.jks")
            storePassword = "wxyd2026"
            keyAlias = "wxyd"
            keyPassword = "wxyd2026"
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

// 纯 WebView 外壳：不依赖任何 AndroidX / Compose / 网络 / 序列化库
dependencies {
    implementation(libs.core.ktx)
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
}
