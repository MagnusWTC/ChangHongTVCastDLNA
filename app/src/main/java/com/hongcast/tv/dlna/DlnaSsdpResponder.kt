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
                    ssdpStatus = "SSDP 1900 监听中（原口 1900 回包 · 网卡：${joinedNames.joinToString(", ")}）",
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
                        val remoteAddr = packet.address
                        val remoteIp = remoteAddr.hostAddress ?: "unknown"
                        val remotePort = packet.port
                        val stLine = extractStHeader(message)

                        // 忽略电视本机自己发出的搜索包，避免自环干扰诊断显示
                        val localIps = cachedInterfaces.map { it.ip }
                        if (remoteIp in localIps || remoteIp == "127.0.0.1") {
                            PlaybackBridge.recordSelfSearch()
                            continue
                        }

                        PlaybackBridge.recordExternalMSearch(remoteIp, remotePort, stLine)
                        // 异步非阻塞回包，绝不阻塞 UDP 1900 接收循环
                        scope.launch(Dispatchers.IO) {
                            handleMSearchAsync(stLine, remoteAddr, remotePort)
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

        // 每 3 秒主动发送 ssdp:alive，同时刷新缓存网卡列表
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
        var activeIfs = refreshInterfaces()
        var attempts = 0
        while (activeIfs.isEmpty() && attempts < 4) {
            delay(1_500L)
            activeIfs = refreshInterfaces()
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

    private fun extractStHeader(request: String): String {
        for (rawLine in request.lineSequence()) {
            val line = rawLine.trim()
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0) {
                val key = line.substring(0, colonIdx).trim()
                if (key.equals("ST", ignoreCase = true)) {
                    val value = line.substring(colonIdx + 1).trim().trim('"')
                    if (value.isNotEmpty()) return value
                }
            }
        }
        return "ssdp:all"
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
        // 忽略明显的路由器/网关探测，其余搜索一律给出标准 UPnP 1.0 回包
        if (stLower.contains("internetgatewaydevice") ||
            stLower.contains("wanipconnection") ||
            stLower.contains("wanpppconnection") ||
            stLower.contains("wancommoninterface")
        ) {
            return
        }

        // 严格遵守 UPnP 1.0 第 1.3.3 节：
        // 若手机搜指定 ST（如 AVTransport:1 或 MediaRenderer:1），首包返回精确一致的 ST；
        // 若搜 ssdp:all，则返回全量服务列表。
        val matchedTargets = when {
            stLower == "ssdp:all" -> advertiseTargets
            advertiseTargets.any { it.equals(stLine, ignoreCase = true) } -> listOf(stLine)
            stLower.contains("mediarenderer") ||
                stLower.contains("avtransport") ||
                stLower.contains("renderingcontrol") ||
                stLower.contains("connectionmanager") ||
                stLower.contains("rootdevice") -> listOf(
                stLine,
                "urn:schemas-upnp-org:service:AVTransport:1",
                "urn:schemas-upnp-org:device:MediaRenderer:1"
            ).distinct()
            else -> listOf(
                "urn:schemas-upnp-org:service:AVTransport:1",
                "urn:schemas-upnp-org:device:MediaRenderer:1"
            )
        }

        val rfcDate = formatHttpDate()
        val packets = matchedTargets.map { st ->
            val usn = if (st.equals("uuid:$udn", ignoreCase = true)) "uuid:$udn" else "uuid:$udn::$st"
            buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("CACHE-CONTROL: max-age=1800\r\n")
                append("DATE: $rfcDate\r\n")
                append("EXT:\r\n")
                append("LOCATION: http://${chosen.ip}:$httpPort/description.xml\r\n")
                append("SERVER: Linux/4.9 UPnP/1.0 DLNADOC/1.50 HongCastTV/1.3\r\n")
                append("ST: $st\r\n")
                append("USN: $usn\r\n")
                append("\r\n")
            }.toByteArray(Charsets.UTF_8)
        }

        // 关键修复：优先直接从 UDP 1900 监听套接字（multicastSocket）原口单播回包（对齐 Macast / 标准电视），
        // 50ms 后再通过 1900 端口与临时端口各补发一轮防 Wi-Fi 丢包
        var lastError = ""
        val firstOk = sendViaPort1900(packets, remoteAddr, remotePort) { lastError = it }
        delay(50L)
        val secondOk = sendViaPort1900(packets, remoteAddr, remotePort) { if (lastError.isEmpty()) lastError = it }
        val backupOk = sendViaEphemeral(packets, remoteAddr, remotePort) { if (lastError.isEmpty()) lastError = it }

        if (firstOk || secondOk || backupOk) {
            val mode = if (firstOk || secondOk) "1900原口OK" else "临时口OK"
            PlaybackBridge.recordReplyOutcome(true, "$mode(${matchedTargets.size}条)")
        } else {
            PlaybackBridge.recordReplyOutcome(false, lastError.ifEmpty { "UDP发送失败" })
        }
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
                    append("SERVER: Linux/4.9 UPnP/1.0 DLNADOC/1.50 HongCastTV/1.3\r\n")
                    append("USN: $usn\r\n")
                    append("\r\n")
                }.toByteArray(Charsets.UTF_8)
            }

            // 先用 1900 原口发 NOTIFY，若失败则降级为网卡绑定临时组播套接字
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
