plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.cinedeck.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.prismcine.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 3
        versionName = "1.0.2"

        // 在此处填入你自己的私有 JSON 片源菜单地址，打包后即可实现“开箱即用”
        buildConfigField("String", "DEFAULT_SUBSCRIPTION_URL", "\"\"")
        buildConfigField("String", "DEFAULT_UPDATE_URL", "\"sktk55526-del/PrismCine\"")

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86")
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file("prismcine-release.jks")
            storePassword = "prismcine_release_key"
            keyAlias = "prismcine"
            keyPassword = "prismcine_release_key"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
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
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            // Rust UniFFI 生成的 Kotlin 绑定与交叉编译产出的 .so 库存放目录
            java.srcDir("src/main/uniffi")
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    // Compose UI (手机 + 电视共用)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Android TV 遥控器焦点与大屏组件
    implementation("androidx.tv:tv-foundation:1.0.0-alpha11")
    implementation("androidx.tv:tv-material:1.0.0-alpha10")

    // 异步海报加载
    implementation("io.coil-kt:coil-compose:2.7.0")

    // Rust UniFFI 所需 JNA 运行时
    implementation("net.java.dev.jna:jna:5.14.0@aar")

    // Google 官方 Media3 ExoPlayer（电视盒子原色不偏色、0 卡顿默认主力内核）
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")

    // MPV 预编译库（可选第二播放内核）
    implementation("io.github.abdallahmehiz:mpv-android-lib:0.1.9")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
