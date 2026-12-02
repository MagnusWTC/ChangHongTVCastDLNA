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

    private val advertiseTargets = listOf(
        "upnp:rootdevice",
        "uuid:$udn",
        "urn:schemas-upnp-org:device:MediaRenderer:1",
        "urn:schemas-upnp-org:service:AVTransport:1",
        "urn:schemas-upnp-org:service:RenderingControl:1",
        "urn:schemas-upnp-org:service:ConnectionManager:1"
    )

    fun start(scope: CoroutineScope) {
        // 1. 立即同步一次本机局域网 IP，供电视大屏显示 Safari 自测地址
        updateBoundIpDiagnostics()

        // 2. 启动 UDP 1900 组播监听（兼容长虹内置投屏占用 1900 端口场景）
        listenJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val group = InetAddress.getByName(SSDP_ADDR)
                val groupSocketAddr = InetSocketAddress(group, SSDP_PORT)
                val socket = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(SSDP_PORT))
                    timeToLive = 4
                }
                multicastSocket = socket

                // 等待并绑定所有活跃 IPv4 网卡（若开机刚连 Wi-Fi 尚未拿到 IP 则重试几轮）
                val joinedNames = joinAllActiveInterfaces(socket, group, groupSocketAddr)
                val activeIfs = findActiveIpv4Interfaces()
                val primary = activeIfs.firstOrNull()

                PlaybackBridge.updateNetworkDiagnostics(
                    ssdpStatus = "SSDP 1900 监听中（网卡：${joinedNames.joinToString(", ")}）",
                    boundSummary = primary?.let { "${it.name} · ${it.ip}:$httpPort" } ?: "未检测到局域网 IP",
                    localIpForTest = primary?.ip ?: ""
                )
                Log.i(TAG, "SSDP 已绑定网卡: ${joinedNames.joinToString(", ")}")

                val buffer = ByteArray(4096)
                while (isActive && !socket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val message = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    if (message.startsWith("M-SEARCH", ignoreCase = true)) {
                        val stLine = extractStHeader(message)
                        PlaybackBridge.recordMSearchReceived(packet.address.hostAddress ?: "unknown", stLine)
                        handleMSearch(stLine, packet.address, packet.port)
                    }
                }
            }.onFailure {
                if (isActive) {
                    val err = it.message ?: it.javaClass.simpleName
                    Log.e(TAG, "SSDP 1900 监听异常: $err", it)
                    val activeIfs = findActiveIpv4Interfaces()
                    val primary = activeIfs.firstOrNull()
                    PlaybackBridge.updateNetworkDiagnostics(
                        ssdpStatus = "1900 端口受限($err)，已自动启用 3 秒高频主动广播（建议停用长虹自带投屏）",
                        boundSummary = primary?.let { item -> "${item.name} · ${item.ip}:$httpPort" } ?: "未检测到局域网 IP",
                        localIpForTest = primary?.ip ?: ""
                    )
                }
            }
        }

        // 3. 高频主动广播 ssdp:alive（每 3 秒一次，即使 1900 端口被自带投屏占用也能被 iPhone 捕获）
        notifyJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                updateBoundIpDiagnostics()
                sendNotifyAll("ssdp:alive")
                delay(3_000L)
            }
        }
    }

    fun triggerImmediateAnnounce(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            val socket = multicastSocket
            if (socket != null && !socket.isClosed) {
                runCatching {
                    val group = InetAddress.getByName(SSDP_ADDR)
                    joinAllActiveInterfaces(socket, group, InetSocketAddress(group, SSDP_PORT))
                }
            }
            updateBoundIpDiagnostics()
            sendNotifyAll("ssdp:alive")
            delay(250L)
            sendNotifyAll("ssdp:alive")
        }
    }

    fun stop() {
        listenJob?.cancel()
        notifyJob?.cancel()
        runCatching { sendNotifyAll("ssdp:byebye") }
        runCatching { multicastSocket?.close() }
        multicastSocket = null
    }

    private suspend fun joinAllActiveInterfaces(
        socket: MulticastSocket,
        group: InetAddress,
        groupSocketAddr: InetSocketAddress
    ): List<String> {
        var activeIfs = findActiveIpv4Interfaces()
        var attempts = 0
        while (activeIfs.isEmpty() && attempts < 4) {
            delay(1_500L)
            activeIfs = findActiveIpv4Interfaces()
            attempts++
        }

        val joinedNames = mutableListOf<String>()
        for (item in activeIfs) {
            val nif = item.nif ?: continue
            runCatching {
                socket.joinGroup(groupSocketAddr, nif)
                joinedNames += "${item.name}(${item.ip})"
            }.onFailure {
                Log.w(TAG, "网卡 ${item.name} 加入组播失败: ${it.message}")
            }
        }
        if (joinedNames.isEmpty()) {
            runCatching {
                socket.joinGroup(group)
                joinedNames += "default"
            }
        }
        return joinedNames
    }

    private fun updateBoundIpDiagnostics() {
        val activeIfs = findActiveIpv4Interfaces()
        val primary = activeIfs.firstOrNull()
        if (primary != null) {
            PlaybackBridge.updateNetworkDiagnostics(
                boundSummary = "${primary.name} · ${primary.ip}:$httpPort",
                localIpForTest = primary.ip
            )
        }
    }

    private fun extractStHeader(request: String): String {
        return request.lineSequence()
            .firstOrNull { it.trim().startsWith("ST:", ignoreCase = true) }
            ?.substringAfter(":")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "ssdp:all"
    }

    private fun handleMSearch(stLine: String, remoteAddr: InetAddress, remotePort: Int) {
        val activeIfs = findActiveIpv4Interfaces()
        if (activeIfs.isEmpty()) return

        // 优先选择与发起搜索的 iPhone 处于同一 C 类网段的网卡 IP
        val remotePrefix = remoteAddr.hostAddress?.substringBeforeLast('.') ?: ""
        val chosen = activeIfs.firstOrNull { it.ip.startsWith("$remotePrefix.") } ?: activeIfs.first()

        val stLower = stLine.lowercase(Locale.US)
        val matchedTargets = when {
            stLower == "ssdp:all" -> advertiseTargets
            advertiseTargets.any { it.equals(stLine, ignoreCase = true) } -> listOf(
                stLine,
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:service:AVTransport:1",
                "upnp:rootdevice"
            ).distinct()
            stLower.contains("mediarenderer") ||
                stLower.contains("avtransport") ||
                stLower.contains("renderingcontrol") ||
                stLower.contains("connectionmanager") ||
                stLower.contains("rootdevice") -> listOf(
                stLine,
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:service:AVTransport:1",
                "upnp:rootdevice"
            ).distinct()
            else -> emptyList()
        }

        if (matchedTargets.isEmpty()) return
        val rfcDate = formatHttpDate()

        val packets = matchedTargets.map { st ->
            val usn = if (st == "uuid:$udn") st else "uuid:$udn::$st"
            buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("CACHE-CONTROL: max-age=1800\r\n")
                append("DATE: $rfcDate\r\n")
                append("EXT:\r\n")
                append("LOCATION: http://${chosen.ip}:$httpPort/description.xml\r\n")
                append("SERVER: Android/9.0 UPnP/1.0 DLNADOC/1.50 HongCastTV/1.2\r\n")
                append("ST: $st\r\n")
                append("USN: $usn\r\n")
                append("BOOTID.UPNP.ORG: 1\r\n")
                append("CONFIGID.UPNP.ORG: 1\r\n")
                append("\r\n")
            }.toByteArray(Charsets.UTF_8)
        }

        // 先尝试绑定同网段源 IP 回包，失败则降级为默认 DatagramSocket，并发送两轮防 Wi-Fi UDP 丢包
        val sent = runCatching {
            DatagramSocket(InetSocketAddress(chosen.ip, 0)).use { replySocket ->
                sendPacketsTwice(replySocket, packets, remoteAddr, remotePort)
            }
            true
        }.getOrElse {
            runCatching {
                DatagramSocket().use { replySocket ->
                    sendPacketsTwice(replySocket, packets, remoteAddr, remotePort)
                }
                true
            }.getOrElse { fallbackErr ->
                Log.w(TAG, "响应 M-SEARCH 失败: ${fallbackErr.message}")
                false
            }
        }
        if (sent) {
            Log.d(TAG, "已向 ${remoteAddr.hostAddress}:$remotePort 响应 ST=$stLine (IP=${chosen.ip})")
        }
    }

    private fun sendPacketsTwice(
        socket: DatagramSocket,
        packets: List<ByteArray>,
        remoteAddr: InetAddress,
        remotePort: Int
    ) {
        for (payload in packets) {
            socket.send(DatagramPacket(payload, payload.size, remoteAddr, remotePort))
        }
        runCatching { Thread.sleep(50L) }
        for (payload in packets) {
            socket.send(DatagramPacket(payload, payload.size, remoteAddr, remotePort))
        }
    }

    private fun sendNotifyAll(nts: String) {
        val activeIfs = findActiveIpv4Interfaces()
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
                    append("SERVER: Android/9.0 UPnP/1.0 DLNADOC/1.50 HongCastTV/1.2\r\n")
                    append("USN: $usn\r\n")
                    append("BOOTID.UPNP.ORG: 1\r\n")
                    append("CONFIGID.UPNP.ORG: 1\r\n")
                    append("\r\n")
                }.toByteArray(Charsets.UTF_8)
            }

            val ok = runCatching {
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
                }.getOrElse { fallbackErr ->
                    Log.w(TAG, "发送 NOTIFY 失败(${item.ip}): ${fallbackErr.message}")
                    false
                }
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
                // 注意：部分长虹 Android 9 电视 Wi-Fi 驱动 supportsMulticast() 会误返回 false，不可据此过滤！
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

        // 兜底：若 NetworkInterface 枚举受限，直接通过 WifiManager 读取电视 Wi-Fi IPv4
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
