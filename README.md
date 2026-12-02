# 虹影投屏（HongCast TV v1.2）— 长虹 Android 9 免 ADB 极速投屏源码

## v1.2 实机发现专项修复
1. **修复长虹电视网卡误过滤**：移除 Android TV 驱动容易误报的 `supportsMulticast()` 过滤，并增加 `WifiManager` IPv4 兜底，确保始终识别电视局域网 IP。
2. **解决 UDP 1900 端口被系统自带投屏占用问题**：监听冲突时自动切换 **3 秒高频主动 `NOTIFY ssdp:alive`**（附 RFC 1123 `DATE` 头与双发防丢包）。
3. **补全严格 UPnP/DLNA 协议头**：支持 `HEAD` 探测、动态 `<URLBase>`、`DATE`/`EXT` HTTP 响应头及完整 `ConnectionManager` SCPD。
4. **电视大屏新增 Safari 连通自测地址**：直接显示 `http://<电视IP>:49152/description.xml`，5 秒区分路由器隔离与协议问题。

## 当前定制参数
- **电视广播名称**：长虹客厅影院
- **应用包名**：`com.hongcast.tv`
- **DLNA 本地端口**：`49152`
- **目标系统兼容**：`minSdk = 28` / `targetSdk = 28`
