# 虹影投屏（HongCast TV）— 长虹 Android 9 免 ADB 极速投屏源码

## 当前定制参数
- **电视广播名称**：长虹客厅影院
- **应用包名**：`com.hongcast.tv`
- **DLNA 本地端口**：`49152`
- **协议栈架构**：纯 Kotlin 内置 DLNA 1.5（SSDP + HTTP/SOAP）+ Jetpack Media3 ExoPlayer 硬件解码（零第三方 DLNA 库依赖，编译快速、体积轻量）
- **目标系统兼容**：`minSdk = 28` / `targetSdk = 28`（专攻长虹 Android 9 无 ADB 后台秒拉播放页）
- **开机运行模式**：开机后台静默运行，投屏时秒拉全屏播放
- **WorkManager 周期防杀守护**：已开启（15 分钟巡检）

## 一、获取可直接安装的 APK（两种方式任选）

### 方式 1：免装软件，GitHub 云端 2 分钟自动编译 APK（最省事）
1. 将本压缩包解压后的全部文件替换上传到您的 GitHub 仓库根目录（确保包含 `.github/workflows/build-apk.yml`）。
2. 点击仓库顶部的 **Actions** 选项卡，等待 **Build Changhong Android 9 APK** 自动运行完成（约 2 分钟）。
3. 进入该次运行记录页面，在底部 **Artifacts** 区域点击 **HongCastTV-Android9-APK** 即可直接下载 `app-debug.apk`！

### 方式 2：电脑本地使用 Android Studio 编译
1. 安装并打开 **Android Studio**（推荐 Koala / Ladybug 或以上版本，内置 JDK 17）。
2. 选择 **Open** 打开本解压目录，等待 Gradle 同步依赖完成。
3. 点击顶部菜单 **Build → Build Bundle(s) / APK(s) → Build APK(s)**，在 `app/build/outputs/apk/debug/app-debug.apk` 获取安装包。

## 二、长虹 Android 9 免 ADB 安装步骤（U 盘法）
1. 准备一个 **FAT32 格式**的 U 盘，将 `app-debug.apk` 重命名为 `HongCastTV.apk` 并拷贝至 U 盘根目录。
2. 插入长虹电视背部 USB 接口，在电视弹出提示或「媒体中心 / 欢视助手 / 文件管理」中点击安装。
   - *如长虹自带文件管理屏蔽 APK 安装*：先在长虹自带应用商店下载「小白文件管理器」或「欢视助手」，再通过该工具读取 U 盘安装。

## 三、免 ADB 开机自启 3 步必做操作
1. **首次必须手动打开一次 App**：解除 Android 9 的 Stopped State 停止态，否则系统不会分发 `BOOT_COMPLETED` 开机广播。
2. **授权免电池优化**：在虹影投屏首页按遥控器确认键点击「一键申请电池白名单」。
3. **长虹「电视管家」放行**：返回电视桌面，进入自带「电视管家」→「自启动管理 / 内存清理白名单」，将 **长虹客厅影院** 勾选为允许自启与防清理。
   - *若您的长虹固件仍强行拦截普通第三方自启*：可 U 盘安装轻量第三方桌面（如当贝桌面 / 极速桌面）并在其设置中勾选开机自启「长虹客厅影院」，全程无需开启 ADB。
