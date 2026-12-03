# 虹影投屏（HongCast TV v1.6）— 长虹 Android 9 免 ADB 极速投屏源码

## v1.6 开机真·静默自启全面加固（无需重启后再手动点开 App）
1. **解决开机 Wi-Fi 慢连导致组播漏绑（核心根因）**：长虹重启后 Wi-Fi DHCP 通常需要 10~25 秒。v1.6 新增 `ConnectivityManager.NetworkCallback` 实时监听与 3 秒组播自愈机制——开机瞬间没网没关系，一旦 `wlan0` 拿到 IP 会自动补加入 `239.255.255.250:1900` 并立即广播上线。
2. **新增系统级持久化 `BootWatchdogJobService`**：通过 `JobScheduler.setPersisted(true)` 注册到系统内核，即使长虹 ROM 延迟或拦截了普通 `BOOT_COMPLETED` 广播，电视联网后仍会被系统自动唤醒启动。
3. **支持长虹 STR 待机亮屏唤醒 + 多重开机广播**：新增 `ACTION_SCREEN_ON` 监听应对遥控器待机唤醒，精简并扩展 `BootCompletedReceiver`（`BOOT_COMPLETED` / `QUICKBOOT_POWERON` / `USER_PRESENT` / `MEDIA_MOUNTED`）。
4. **首页新增「自启守护」诊断行**：直观显示当前服务启动来源（如 `boot:BOOT_COMPLETED` 或 `job_scheduler_boot`）与上次开机广播时间。

## 当前定制参数
- **电视广播名称**：长虹客厅影院
- **应用包名**：`com.hongcast.tv`
- **DLNA 本地端口**：`59152`
- **目标系统兼容**：`minSdk = 28` / `targetSdk = 28`
