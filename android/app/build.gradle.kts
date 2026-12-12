import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val keystoreProps = Properties().apply {
    val propsFile = rootProject.file("keystore.properties")
    if (propsFile.exists()) {
        propsFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.cinedeck.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.prismcine.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 24
        versionName = "1.0.23"

        // 在此处填入你自己的私有 JSON 片源菜单地址，打包后即可实现“开箱即用”
        buildConfigField("String", "DEFAULT_SUBSCRIPTION_URL", "\"\"")
        buildConfigField("String", "DEFAULT_UPDATE_URL", "\"sktk55526-del/PrismCine\"")

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86")
        }
    }

    signingConfigs {
        create("release") {
            val sf = keystoreProps.getProperty("storeFile")
                ?: System.getenv("PRISMCINE_STORE_FILE")
                ?: "prismcine-release.jks"
            storeFile = file(sf)
            storePassword = keystoreProps.getProperty("storePassword")
                ?: System.getenv("PRISMCINE_STORE_PASSWORD")
                ?: ""
            keyAlias = keystoreProps.getProperty("keyAlias")
                ?: System.getenv("PRISMCINE_KEY_ALIAS")
                ?: "prismcine"
            keyPassword = keystoreProps.getProperty("keyPassword")
                ?: System.getenv("PRISMCINE_KEY_PASSWORD")
                ?: ""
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

    // Google 官方 Media3 ExoPlayer 1.5.0 + Jellyfin FFmpeg 音频软解扩展（硬件视频流畅 + 全广电/港澳台音轨原生直解）
    implementation("androidx.media3:media3-exoplayer:1.5.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.0")
    implementation("androidx.media3:media3-ui:1.5.0")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")

    // 轻量 IJKPlayer 第二备用内核（专治国内非标直播源/老格式，相比 MPV 体积骤减 ~75MB）
    implementation("xyz.doikki.android.dkplayer:player-ijk:3.3.7")

    // 极轻量二维码生成（用于电视屏幕展示手机扫码搜片/无线遥控二维码）
    implementation("com.google.zxing:core:3.5.3")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
