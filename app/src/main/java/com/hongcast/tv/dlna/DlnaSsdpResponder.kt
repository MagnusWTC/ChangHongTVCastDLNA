package com.hongcast.tv.dlna

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class DlnaSsdpResponder(
    private val context: Context,
    private val udn: String,
    private val httpPort: Int
) {
    data class BoundInterface(
        val nif: NetworkInterface?,
        val name: String,
        val ip: String
    )

    private var multicastSocket: MulticastSocket? = null
    private var listenJob: Job? = null
    private var notifyJob: Job? = null
    private val sendLock = Any()
    private val joinLock = Any()
    private val joinedIpSet = mutableSetOf<String>()

    @Volatile
    private var cachedInterfaces: List<BoundInterface> = emptyList()

    private val advertiseTargets = listOf(
        "upnp:rootdevice",
        "uuid:$udn",
        "urn:schemas-upnp-org:device:MediaRenderer:1",
        "urn:schemas-upnp-org:service:AVTransport:1",
        "urn:schemas-upnp-org:service:RenderingControl:1",
        "urn:schemas-upnp-org:service:ConnectionManager:1"
    )

    fun start(scope: CoroutineScope) {
        updateBoundIpDiagnostics()
        startMulticastListener(scope)

        // 启动阶段每 3 秒快速巡检网卡（保障开机 Wi-Fi DHCP 慢连 10~25 秒内自动补加入 239.255.255.250 组播组），
        // 稳定上线并完成首轮连发后降频至 20 秒一次 ssdp:alive，避免触发路由器或 iOS/Android 组播限流。
        notifyJob = scope.launch(Dispatchers.IO) {
            delay(800L)
            var stableAliveCount = 0
            while (isActive) {
                val sock = multicastSocket
                val joinedNow = if (sock == null || sock.isClosed) {
                    if (listenJob?.isActive != true) {
                        startMulticastListener(scope)
                    }
                    false
                } else {
                    ensureMulticastJoined(sock, forceRejoin = false).isNotEmpty()
                }
                updateBoundIpDiagnostics()
                val hasIp = joinedNow || cachedInterfaces.isNotEmpty()
                if (hasIp) {
                    sendNotifyAll("ssdp:alive")
                    stableAliveCount++
                }
                val nextDelay = if (!hasIp || stableAliveCount < 2) 3_000L else 20_000L
                delay(nextDelay)
            }
        }

        // 启动 2 秒后主动探测同机（长虹自带投屏）的 SSDP 响应报文，展示在屏幕用于对照
        scope.launch(Dispatchers.IO) {
            delay(2_000L)
            probeOtherLocalDlna()
        }
    }

    private fun startMulticastListener(scope: CoroutineScope) {
        if (listenJob?.isActive == true) return
        synchronized(joinLock) { joinedIpSet.clear() }

        listenJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val group = InetAddress.getByName(SSDP_ADDR)
                val groupSocketAddr = InetSocketAddress(group, SSDP_PORT)
                val socket = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(SSDP_PORT))
                    timeToLive = 4
                    receiveBufferSize = 65_536
                }
                multicastSocket = socket

                val joinedNames = joinAllActiveInterfaces(socket, group, groupSocketAddr)
                val primary = cachedInterfaces.firstOrNull()

                PlaybackBridge.updateNetworkDiagnostics(
                    ssdpStatus = if (joinedNames.isNotEmpty()) {
                        "SSDP 1900 监听中（原口 1900 回包 · 网卡：${joinedNames.joinToString(", ")}）"
                    } else {
                        "SSDP 1900 已就绪（等待电视 Wi-Fi 分配 IP 后自动接入组播）"
                    },
                    boundSummary = primary?.let { "${it.name} · ${it.ip}:$httpPort" } ?: "等待电视 Wi-Fi 连接...",
                    localIpForTest = primary?.ip ?: ""
                )
                Log.i(TAG, "SSDP 已绑定网卡: ${joinedNames.joinToString(", ")}")

                val buffer = ByteArray(4096)
                while (isActive && !socket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val message = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val remoteAddr = packet.address
                    val remoteIp = remoteAddr.hostAddress ?: "unknown"
                    val remotePort = packet.port

                    if (message.startsWith("M-SEARCH", ignoreCase = true)) {
                        val stLine = extractHeader(message, "ST") ?: "ssdp:all"
                        val localIps = cachedInterfaces.map { it.ip }
                        if (remoteIp in localIps || remoteIp == "127.0.0.1") {
                            PlaybackBridge.recordSelfSearch()
                            continue
                        }

                        PlaybackBridge.recordExternalMSearch(remoteIp, remotePort, stLine)
                        scope.launch(Dispatchers.IO) {
                            handleMSearchAsync(stLine, remoteAddr, remotePort)
                        }
                    } else if (message.startsWith("NOTIFY", ignoreCase = true) && !message.contains(udn, ignoreCase = true)) {
                        val loc = extractHeader(message, "LOCATION")
                        val nt = extractHeader(message, "NT")
                        val srv = extractHeader(message, "SERVER")
                        if (!loc.isNullOrBlank()) {
                            PlaybackBridge.updatePeerDlnaSummary(
                                "同网其他广播($remoteIp)：$loc | NT=${nt ?: "-"} | ${srv?.take(32) ?: "-"}"
                            )
                        }
                    }
                }
            }.onFailure {
                if (isActive) {
                    val err = it.message ?: it.javaClass.simpleName
                    Log.e(TAG, "SSDP 1900 监听异常: $err", it)
                    val primary = cachedInterfaces.firstOrNull()
                    PlaybackBridge.updateNetworkDiagnostics(
                        ssdpStatus = "1900 端口受限($err)，已自动启用 3 秒高频主动广播",
                        boundSummary = primary?.let { item -> "${item.name} · ${item.ip}:$httpPort" } ?: "未检测到局域网 IP",
                        localIpForTest = primary?.ip ?: ""
                    )
                }
            }
        }
    }

    fun onNetworkChanged(scope: CoroutineScope, reason: String) {
        scope.launch(Dispatchers.IO) {
            Log.i(TAG, "收到网络/唤醒变更事件($reason)，自动重绑 SSDP 组播并补发上线广播")
            // Wi-Fi 刚连接时略等 500ms 确保路由与 IPv4 彻底生效
            delay(500L)
            val socket = multicastSocket
            if (socket == null || socket.isClosed) {
                startMulticastListener(scope)
                delay(400L)
            } else {
                ensureMulticastJoined(socket, forceRejoin = true)
            }
            updateBoundIpDiagnostics()
            sendNotifyAll("ssdp:alive")
            delay(300L)
            sendNotifyAll("ssdp:alive")
        }
    }

    fun triggerImmediateAnnounce(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            val socket = multicastSocket
            if (socket == null || socket.isClosed) {
                startMulticastListener(scope)
                delay(400L)
            } else {
                ensureMulticastJoined(socket, forceRejoin = true)
            }
            updateBoundIpDiagnostics()
            sendNotifyAll("ssdp:alive")
            delay(250L)
            sendNotifyAll("ssdp:alive")
            probeOtherLocalDlna()
        }
    }

    fun stop() {
        listenJob?.cancel()
        notifyJob?.cancel()
        runCatching { sendNotifyAll("ssdp:byebye") }
        runCatching { multicastSocket?.close() }
        multicastSocket = null
        synchronized(joinLock) { joinedIpSet.clear() }
    }

    private fun probeOtherLocalDlna() {
        runCatching {
            val group = InetAddress.getByName(SSDP_ADDR)
            val probePayload = (
                "M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: $SSDP_ADDR:$SSDP_PORT\r\n" +
                    "MAN: \"ssdp:discover\"\r\n" +
                    "MX: 1\r\n" +
                    "ST: upnp:rootdevice\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)

            DatagramSocket().use { sock ->
                sock.soTimeout = 1_500
                sock.send(DatagramPacket(probePayload, probePayload.size, group, SSDP_PORT))
                val buf = ByteArray(4096)
                val deadline = System.currentTimeMillis() + 1_600L
                val foundPeers = mutableListOf<String>()
                while (System.currentTimeMillis() < deadline) {
                    val p = DatagramPacket(buf, buf.size)
                    val got = runCatching { sock.receive(p); true }.getOrDefault(false)
                    if (!got) break
                    val text = String(p.data, 0, p.length, Charsets.UTF_8)
                    if (text.contains(udn, ignoreCase = true)) continue
                    val loc = extractHeader(text, "LOCATION") ?: continue
                    val st = extractHeader(text, "ST") ?: "-"
                    val srv = extractHeader(text, "SERVER")?.take(28) ?: "-"
                    val entry = "$loc (ST=$st, $srv)"
                    if (entry !in foundPeers) foundPeers += entry
                }
                if (foundPeers.isNotEmpty()) {
                    PlaybackBridge.updatePeerDlnaSummary("同网其他DLNA应答：${foundPeers.first()}")
                }
            }
        }
    }

    private suspend fun joinAllActiveInterfaces(
        socket: MulticastSocket,
        group: InetAddress,
        groupSocketAddr: InetSocketAddress
    ): List<String> {
        var activeIfs = refreshInterfaces()
        var attempts = 0
        while (activeIfs.isEmpty() && attempts < 4) {
            delay(1_500L)
            activeIfs = refreshInterfaces()
            attempts++
        }

        val joinedNames = ensureMulticastJoined(socket, forceRejoin = true)
        if (joinedNames.isEmpty()) {
            runCatching {
                socket.joinGroup(group)
            }
        }
        return joinedNames
    }

    private fun ensureMulticastJoined(socket: MulticastSocket, forceRejoin: Boolean): List<String> {
        if (socket.isClosed) return emptyList()
        val activeIfs = refreshInterfaces()
        if (activeIfs.isEmpty()) return emptyList()

        val group = InetAddress.getByName(SSDP_ADDR)
        val groupSocketAddr = InetSocketAddress(group, SSDP_PORT)
        var newlyJoined = false
        val joinedNames = mutableListOf<String>()

        synchronized(joinLock) {
            if (forceRejoin) {
                joinedIpSet.clear()
            }
            for (item in activeIfs) {
                val nif = item.nif
                if (nif != null) {
                    if (item.ip !in joinedIpSet) {
                        runCatching {
                            socket.joinGroup(groupSocketAddr, nif)
                            joinedIpSet.add(item.ip)
                            newlyJoined = true
                            Log.i(TAG, "网卡 ${item.name}(${item.ip}) 已加入 239.255.255.250 组播组")
                        }.onFailure {
                            Log.w(TAG, "网卡 ${item.name} 加入组播失败: ${it.message}")
                        }
                    }
                    if (item.ip in joinedIpSet) {
                        joinedNames += "${item.name}(${item.ip})"
                    }
                }
            }
        }

        if (newlyJoined && joinedNames.isNotEmpty()) {
            val primary = activeIfs.firstOrNull()
            PlaybackBridge.updateNetworkDiagnostics(
                ssdpStatus = "SSDP 1900 监听中（原口 1900 回包 · 网卡：${joinedNames.joinToString(", ")}）",
                boundSummary = primary?.let { "${it.name} · ${it.ip}:$httpPort" } ?: "未检测到局域网 IP",
                localIpForTest = primary?.ip ?: ""
            )
        }
        return joinedNames
    }

    private fun refreshInterfaces(): List<BoundInterface> {
        val list = findActiveIpv4Interfaces()
        if (list.isNotEmpty()) {
            cachedInterfaces = list
        }
        return cachedInterfaces
    }

    private fun updateBoundIpDiagnostics() {
        val activeIfs = refreshInterfaces()
        val primary = activeIfs.firstOrNull()
        if (primary != null) {
            PlaybackBridge.updateNetworkDiagnostics(
                boundSummary = "${primary.name} · ${primary.ip}:$httpPort",
                localIpForTest = primary.ip
            )
        }
    }

    private fun extractHeader(message: String, headerName: String): String? {
        for (rawLine in message.lineSequence()) {
            val line = rawLine.trim()
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0) {
                val key = line.substring(0, colonIdx).trim()
                if (key.equals(headerName, ignoreCase = true)) {
                    val value = line.substring(colonIdx + 1).trim().trim('"')
                    if (value.isNotEmpty()) return value
                }
            }
        }
        return null
    }

    private suspend fun handleMSearchAsync(stLine: String, remoteAddr: InetAddress, remotePort: Int) {
        val activeIfs = cachedInterfaces.ifEmpty { refreshInterfaces() }
        if (activeIfs.isEmpty()) {
            PlaybackBridge.recordReplyOutcome(false, "未找到本机局域网IP")
            return
        }

        val remoteIp = remoteAddr.hostAddress ?: ""
        val remotePrefix = remoteIp.substringBeforeLast('.')
        val chosen = activeIfs.firstOrNull { it.ip.startsWith("$remotePrefix.") } ?: activeIfs.first()

        val stLower = stLine.lowercase(Locale.US)
        if (stLower.contains("internetgatewaydevice") ||
            stLower.contains("wanipconnection") ||
            stLower.contains("wanpppconnection") ||
            stLower.contains("wancommoninterface") ||
            stLower.contains("mediaserver") ||
            stLower.contains("contentdirectory") ||
            stLower.contains("dial-multiscreen")
        ) {
            return
        }

        // 兼容 iOS/Android 各类投屏 SDK（CLUPnP / Cling / CyberLink / 乐播 / 字节投屏）：
        // 对 upnp:rootdevice 同时回复全部核心记录，并分别发送大写 LOCATION 与首字母大写 Location 两套头。
        val matchedTargets = when {
            stLower == "ssdp:all" -> advertiseTargets
            stLower == "upnp:rootdevice" -> listOf(
                "upnp:rootdevice",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:service:AVTransport:1",
                "urn:schemas-upnp-org:service:RenderingControl:1",
                "urn:schemas-upnp-org:service:ConnectionManager:1"
            )
            advertiseTargets.any { it.equals(stLine, ignoreCase = true) } -> listOf(
                stLine,
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:service:AVTransport:1"
            ).distinct()
            stLower.contains("mediarenderer") ||
                stLower.contains("avtransport") ||
                stLower.contains("renderingcontrol") ||
                stLower.contains("connectionmanager") ||
                stLower.contains("dlna") -> listOf(
                stLine,
                "upnp:rootdevice",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:service:AVTransport:1"
            ).distinct()
            else -> return
        }

        val rfcDate = formatHttpDate()
        val upperPackets = buildReplyPackets(chosen.ip, matchedTargets, rfcDate, titleCase = false)
        val titlePackets = buildReplyPackets(chosen.ip, matchedTargets, rfcDate, titleCase = true)

        var lastError = ""
        val r1 = sendViaPort1900(upperPackets, remoteAddr, remotePort) { lastError = it }
        delay(35L)
        val r2 = sendViaPort1900(titlePackets, remoteAddr, remotePort) { if (lastError.isEmpty()) lastError = it }
        val r3 = sendViaEphemeral(titlePackets, remoteAddr, remotePort) { if (lastError.isEmpty()) lastError = it }

        if (r1 || r2 || r3) {
            val mode = if (r1 || r2) "1900双格式OK" else "临时口双格式OK"
            PlaybackBridge.recordReplyOutcome(true, "$mode(${matchedTargets.size}x2条)")
        } else {
            PlaybackBridge.recordReplyOutcome(false, lastError.ifEmpty { "UDP发送失败" })
        }
    }

    private fun buildReplyPackets(
        ip: String,
        targets: List<String>,
        rfcDate: String,
        titleCase: Boolean
    ): List<ByteArray> = targets.map { st ->
        val usn = if (st.equals("uuid:$udn", ignoreCase = true)) "uuid:$udn" else "uuid:$udn::$st"
        buildString {
            append("HTTP/1.1 200 OK\r\n")
            if (titleCase) {
                append("Cache-Control: max-age=1800\r\n")
                append("Date: $rfcDate\r\n")
                append("Ext:\r\n")
                append("Location: http://$ip:$httpPort/description.xml\r\n")
                append("Server: Linux/4.9 UPnP/1.0 DLNADOC/1.50 HongCastTV/1.7\r\n")
                append("ST: $st\r\n")
                append("USN: $usn\r\n")
            } else {
                append("CACHE-CONTROL: max-age=1800\r\n")
                append("DATE: $rfcDate\r\n")
                append("EXT:\r\n")
                append("LOCATION: http://$ip:$httpPort/description.xml\r\n")
                append("SERVER: Linux/4.9 UPnP/1.0 DLNADOC/1.50 HongCastTV/1.7\r\n")
                append("ST: $st\r\n")
                append("USN: $usn\r\n")
            }
            append("\r\n")
        }.toByteArray(Charsets.UTF_8)
    }

    private fun sendViaPort1900(
        packets: List<ByteArray>,
        remoteAddr: InetAddress,
        remotePort: Int,
        onError: (String) -> Unit
    ): Boolean {
        val sock = multicastSocket ?: return false
        if (sock.isClosed) return false
        return runCatching {
            synchronized(sendLock) {
                for (payload in packets) {
                    sock.send(DatagramPacket(payload, payload.size, remoteAddr, remotePort))
                }
            }
            true
        }.getOrElse {
            onError("1900:${it.message ?: it.javaClass.simpleName}")
            false
        }
    }

    private fun sendViaEphemeral(
        packets: List<ByteArray>,
        remoteAddr: InetAddress,
        remotePort: Int,
        onError: (String) -> Unit
    ): Boolean {
        return runCatching {
            DatagramSocket().use { replySocket ->
                for (payload in packets) {
                    replySocket.send(DatagramPacket(payload, payload.size, remoteAddr, remotePort))
                }
            }
            true
        }.getOrElse {
            onError("ephemeral:${it.message ?: it.javaClass.simpleName}")
            false
        }
    }

    private fun sendNotifyAll(nts: String) {
        val activeIfs = cachedInterfaces.ifEmpty { refreshInterfaces() }
        if (activeIfs.isEmpty()) return
        val group = InetAddress.getByName(SSDP_ADDR)
        val rfcDate = formatHttpDate()
        var anySent = false

        for (item in activeIfs) {
            val payloads = advertiseTargets.map { nt ->
                val usn = if (nt == "uuid:$udn") nt else "uuid:$udn::$nt"
                buildString {
                    append("NOTIFY * HTTP/1.1\r\n")
                    append("HOST: $SSDP_ADDR:$SSDP_PORT\r\n")
                    append("CACHE-CONTROL: max-age=1800\r\n")
                    append("DATE: $rfcDate\r\n")
                    append("LOCATION: http://${item.ip}:$httpPort/description.xml\r\n")
                    append("NT: $nt\r\n")
                    append("NTS: $nts\r\n")
                    append("SERVER: Linux/4.9 UPnP/1.0 DLNADOC/1.50 HongCastTV/1.7\r\n")
                    append("USN: $usn\r\n")
                    append("\r\n")
                }.toByteArray(Charsets.UTF_8)
            }

            val ok = sendViaPort1900(payloads, group, SSDP_PORT) {} || runCatching {
                MulticastSocket(InetSocketAddress(item.ip, 0)).use { socket ->
                    item.nif?.let { nif -> runCatching { socket.networkInterface = nif } }
                    socket.timeToLive = 4
                    for (payload in payloads) {
                        socket.send(DatagramPacket(payload, payload.size, group, SSDP_PORT))
                    }
                }
                true
            }.getOrElse {
                runCatching {
                    DatagramSocket().use { socket ->
                        for (payload in payloads) {
                            socket.send(DatagramPacket(payload, payload.size, group, SSDP_PORT))
                        }
                    }
                    true
                }.getOrDefault(false)
            }
            if (ok) anySent = true
        }

        if (anySent && nts == "ssdp:alive") {
            PlaybackBridge.recordNotifySent()
        }
    }

    fun findActiveIpv4Interfaces(): List<BoundInterface> {
        val result = mutableListOf<BoundInterface>()
        val seenIps = mutableSetOf<String>()

        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                val isUp = runCatching { nif.isUp }.getOrDefault(false)
                val isLoopback = runCatching { nif.isLoopback }.getOrDefault(true)
                if (!isUp || isLoopback) continue

                val name = nif.name.lowercase(Locale.US)
                if (name.startsWith("p2p") || name.startsWith("dummy") || name.startsWith("rmnet")) continue

                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank() && seenIps.add(ip)) {
                            result += BoundInterface(nif, nif.name, ip)
                        }
                    }
                }
            }
        }

        if (result.isEmpty()) {
            runCatching {
                val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val ipInt = wifi?.connectionInfo?.ipAddress ?: 0
                if (ipInt != 0) {
                    val ip = String.format(
                        Locale.US,
                        "%d.%d.%d.%d",
                        ipInt and 0xff,
                        (ipInt shr 8) and 0xff,
                        (ipInt shr 16) and 0xff,
                        (ipInt shr 24) and 0xff
                    )
                    if (ip != "0.0.0.0" && seenIps.add(ip)) {
                        result += BoundInterface(null, "wifi", ip)
                    }
                }
            }
        }

        return result.sortedByDescending {
            val n = it.name.lowercase(Locale.US)
            when {
                n.startsWith("wlan") || n.startsWith("eth") -> 2
                else -> 1
            }
        }
    }

    private fun formatHttpDate(): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date())
    }

    companion object {
        private const val SSDP_ADDR = "239.255.255.250"
        private const val SSDP_PORT = 1900
        private const val TAG = "HongCastSSDP"
    }
}
