# 虹影投屏（HongCast TV v1.1）— 长虹 Android 9 免 ADB 极速投屏源码

## v1.1 实机专项修复
1. **修复 iPhone 哔哩哔哩搜不到电视**：升级多网卡显式 `MulticastSocket.joinGroup(group, networkInterface)`、补充 RFC 1123 `DATE` 响应头、补全 `dlna:X_DLNADOC (DMR-1.50)` 与标准 UPnP SCPD `argumentList`，并在电视首页新增实时 `M-SEARCH` 与 `HTTP` 抓包计数。
2. **修复遥控器点击电池优化无反应**：新增高对比白色焦点外框选择器、启动自动聚焦、长虹精简系统多级设置页兜底与屏幕即时文字回显。
3. **自动发布 GitHub Release**：每次推送自动编译并发布可直接下载的 `HongCastTV-Android9.apk` 到仓库右侧 **Releases**。

## 当前定制参数
- **电视广播名称**：长虹客厅影院
- **应用包名**：`com.hongcast.tv`
- **DLNA 本地端口**：`49152`
- **目标系统兼容**：`minSdk = 28` / `targetSdk = 28`
