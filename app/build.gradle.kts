plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hongcast.tv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hongcast.tv"
        minSdk = 28
        // 关键设计（长虹 Android 9 + ADB 关闭场景）：
        // 将 targetSdk 精准锁定为 28（Android 9），可避免 Android 10+ 的后台启动 Activity 限制（BAL），
        // 让 DlnaReceiverService 收到投屏端 SetAVTransportURI 指令时，
        // 无需悬浮窗权限、无需 ADB 授权即可直接从后台拉起全屏硬解播放器。
        targetSdk = 28
        versionCode = 8
        versionName = "1.7.0-ch-android9"

        buildConfigField("String", "DEFAULT_DEVICE_NAME", "\"长虹客厅影院\"")
        buildConfigField("int", "DLNA_HTTP_PORT", "59152")
        buildConfigField("boolean", "LAUNCH_UI_ON_BOOT", "false")
        buildConfigField("boolean", "PREFER_HW_DECODER", "true")
        buildConfigField("boolean", "BILI_HEADER_COMPAT", "true")
        buildConfigField("boolean", "ENABLE_WORK_KEEP_ALIVE", "true")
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
        buildConfig = true
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.leanback:leanback:1.0.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Jetpack Media3 ExoPlayer：硬件解码优先 + HLS/DASH/SS/RTSP + OkHttp 数据源
    val media3Version = "1.5.0"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Version")
    implementation("androidx.media3:media3-exoplayer-smoothstreaming:$media3Version")
    implementation("androidx.media3:media3-exoplayer-rtsp:$media3Version")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")

    // FFmpeg 软解兜底（解决 AC3/EAC3/DTS/FLAC/MP2/ALAC 等芯片不支持格式）
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")

    // OkHttp + Conscrypt：解决 Android 9 老旧 TLS/HTTPS 兼容、HTTP/2、重定向与流嗅探
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.conscrypt:conscrypt-android:2.5.2")

    // WorkManager：免 ADB 周期性后台存活巡检守护
    implementation("androidx.work:work-runtime-ktx:2.9.1")
}
