plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hongcast.tv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.hongcast.tv"
        minSdk = 28
        // 关键设计（长虹 Android 9 + ADB 关闭场景）：
        // 将 targetSdk 精准锁定为 28（Android 9），可避免 Android 10+ 的后台启动 Activity 限制（BAL），
        // 让 DlnaReceiverService 收到 iPhone 哔哩哔哩的 SetAVTransportURI 指令时，
        // 无需悬浮窗权限、无需 ADB 授权即可直接从后台拉起全屏硬解播放器。
        targetSdk = 28
        versionCode = 1
        versionName = "1.0.0-ch-android9"

        buildConfigField("String", "DEFAULT_DEVICE_NAME", "\"长虹客厅影院\"")
        buildConfigField("int", "DLNA_HTTP_PORT", "49152")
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

    packaging {
        resources {
            excludes += setOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/beans.xml"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.leanback:leanback:1.0.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Jetpack Media3 ExoPlayer：硬件解码 + HLS/DASH（B 站核心流格式）
    val media3Version = "1.4.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")

    // jUPnP DLNA DMR 协议栈（替代已停更的 Cling）
    implementation("org.jupnp:org.jupnp:2.7.1")
    implementation("org.jupnp:org.jupnp.support:2.7.1")
    implementation("org.jupnp:org.jupnp.android:2.7.1")

    // Jetty 轻量嵌入式 HTTP/SOAP 容器（适配 Android 9 jUPnP）
    implementation("org.eclipse.jetty:jetty-server:9.4.54.v20240208")
    implementation("org.eclipse.jetty:jetty-servlet:9.4.54.v20240208")
    implementation("org.eclipse.jetty:jetty-client:9.4.54.v20240208")

    // WorkManager：免 ADB 周期性后台存活巡检守护
    implementation("androidx.work:work-runtime-ktx:2.9.1")
}
