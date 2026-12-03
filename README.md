# 虹影投屏（HongCast TV v1.4）— 长虹 Android 9 免 ADB 极速投屏源码

## v1.4 实机抓包精准修复（针对 ST=upnp:rootdevice）
1. **针对 `ST=upnp:rootdevice` 同时回传 4 条核心记录**：包含 `upnp:rootdevice`、`MediaRenderer:1`、`AVTransport:1`、`RenderingControl:1`，解决 iOS 客户端只过滤含 `AVTransport`/`MediaRenderer` 报文的问题。
2. **双大小写头兼容（`LOCATION:` + `Location:`）**：1900 原口同时发出标准大写头与首字母大写头，通吃所有大小写敏感的 iOS DLNA SDK（CLUPnP/乐播/Platinum）。
3. **新增同网/同机自带投屏报文探测**：电视首页自动显示长虹自带投屏的 SSDP 应答地址与所有收到过的 `ST` 种类。

## 当前定制参数
- **电视广播名称**：长虹客厅影院
- **应用包名**：`com.hongcast.tv`
- **DLNA 本地端口**：`49152`
- **目标系统兼容**：`minSdk = 28` / `targetSdk = 28`
