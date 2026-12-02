package com.hongcast.tv.dlna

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
    private val udn: String,
    private val httpPort: Int
) {
    data class BoundInterface(
        val nif: NetworkInterface,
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
        listenJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val group = InetAddress.getByName(SSDP_ADDR)
                val groupSocketAddr = InetSocketAddress(group, SSDP_PORT)
                val socket = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(SSDP_PORT))
                    timeToLive = 4
                }

                // 关键修复：Android 9 电视通常同时存在 eth0 / wlan0 / p2p0，
                // 必须显式在每一个活跃 IPv4 网卡上 joinGroup，否则默认网卡可能收不到 iPhone 组播包
                val activeIfs = findActiveIpv4Interfaces()
                val joinedNames = mutableListOf<String>()
                for (item in activeIfs) {
                    runCatching {
                        socket.joinGroup(groupSocketAddr, item.nif)
                        joinedNames += "${item.nif.name}(${item.ip})"
                    }.onFailure {
                        Log.w(TAG, "网卡 ${item.nif.name} 加入组播失败: ${it.message}")
                    }
                }
                if (joinedNames.isEmpty()) {
                    runCatching {
                        socket.joinGroup(group)
                        joinedNames += "default"
                    }
                }

                multicastSocket = socket
                PlaybackBridge.updateNetworkDiagnostics(
                    ssdpStatus = "SSDP 1900 监听中（网卡：${joinedNames.joinToString(", ")}）",
                    boundSummary = activeIfs.firstOrNull()?.let { "${it.nif.name} · ${it.ip}:$httpPort" }
                        ?: "未检测到局域网 IP"
                )
                Log.i(TAG, "SSDP 已绑定网卡: ${joinedNames.joinToString(", ")}")

                val buffer = ByteArray(4096)
                while (isActive && !socket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val message = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    if (message.startsWith("M-SEARCH", ignoreCase = true)) {
                        PlaybackBridge.recordMSearchReceived(packet.address.hostAddress ?: "unknown")
                        handleMSearch(message, packet.address, packet.port)
                    }
                }
            }.onFailure {
                if (isActive) {
                    val err = it.message ?: it.javaClass.simpleName
                    Log.e(TAG, "SSDP 监听异常: $err", it)
                    PlaybackBridge.updateNetworkDiagnostics(
                        ssdpStatus = "SSDP 异常: $err（可能 1900 端口被系统自带投屏占用）"
                    )
                }
            }
        }

        // 每 12 秒主动在所有活跃网卡发送 ssdp:alive 心跳（连发 2 遍防 UDP 丢包）
        notifyJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                sendNotifyAll("ssdp:alive")
                delay(300L)
                sendNotifyAll("ssdp:alive")
                delay(12_000L)
            }
        }
    }

    fun triggerImmediateAnnounce(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            val activeIfs = findActiveIpv4Interfaces()
            PlaybackBridge.updateNetworkDiagnostics(
                boundSummary = activeIfs.firstOrNull()?.let { "${it.nif.name} · ${it.ip}:$httpPort" }
                    ?: "未检测到局域网 IP"
            )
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

    private fun handleMSearch(request: String, remoteAddr: InetAddress, remotePort: Int) {
        val activeIfs = findActiveIpv4Interfaces()
        if (activeIfs.isEmpty()) return

        // 优先选择与发起搜索的 iPhone 处于同一 C 类网段的网卡 IP
        val remotePrefix = remoteAddr.hostAddress?.substringBeforeLast('.') ?: ""
        val chosen = activeIfs.firstOrNull { it.ip.startsWith("$remotePrefix.") } ?: activeIfs.first()

        val stLine = request.lineSequence()
            .firstOrNull { it.startsWith("ST:", ignoreCase = true) }
            ?.substringAfter(":")
            ?.trim()
            ?: "ssdp:all"

        // 对 ssdp:all / rootdevice / MediaRenderer / AVTransport 均返回完整关键记录，确保 iOS B 站立刻识别
        val matchedTargets = when {
            stLine.equals("ssdp:all", ignoreCase = true) -> advertiseTargets
            advertiseTargets.any { it.equals(stLine, ignoreCase = true) } -> listOf(
                stLine,
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "upnp:rootdevice"
            ).distinct()
            else -> emptyList()
        }

        if (matchedTargets.isEmpty()) return
        val rfcDate = formatHttpDate()

        runCatching {
            DatagramSocket(InetSocketAddress(chosen.ip, 0)).use { replySocket ->
                for (st in matchedTargets) {
                    val usn = if (st == "uuid:$udn") st else "uuid:$udn::$st"
                    val payload = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("CACHE-CONTROL: max-age=1800\r\n")
                        append("DATE: $rfcDate\r\n")
                        append("EXT:\r\n")
                        append("LOCATION: http://${chosen.ip}:$httpPort/description.xml\r\n")
                        append("SERVER: Android/9.0 UPnP/1.0 DLNADOC/1.50 HongCastTV/1.1\r\n")
                        append("ST: $st\r\n")
                        append("USN: $usn\r\n")
                        append("BOOTID.UPNP.ORG: 1\r\n")
                        append("CONFIGID.UPNP.ORG: 1\r\n")
                        append("\r\n")
                    }.toByteArray(Charsets.UTF_8)

                    replySocket.send(DatagramPacket(payload, payload.size, remoteAddr, remotePort))
                }
            }
        }.onFailure {
            Log.w(TAG, "响应 M-SEARCH 失败: ${it.message}")
        }
    }

    private fun sendNotifyAll(nts: String) {
        val activeIfs = findActiveIpv4Interfaces()
        if (activeIfs.isEmpty()) return
        val group = InetAddress.getByName(SSDP_ADDR)

        for (item in activeIfs) {
            runCatching {
                MulticastSocket().use { socket ->
                    socket.networkInterface = item.nif
                    socket.timeToLive = 4
                    for (nt in advertiseTargets) {
                        val usn = if (nt == "uuid:$udn") nt else "uuid:$udn::$nt"
                        val payload = buildString {
                            append("NOTIFY * HTTP/1.1\r\n")
                            append("HOST: $SSDP_ADDR:$SSDP_PORT\r\n")
                            append("CACHE-CONTROL: max-age=1800\r\n")
                            append("LOCATION: http://${item.ip}:$httpPort/description.xml\r\n")
                            append("NT: $nt\r\n")
                            append("NTS: $nts\r\n")
                            append("SERVER: Android/9.0 UPnP/1.0 DLNADOC/1.50 HongCastTV/1.1\r\n")
                            append("USN: $usn\r\n")
                            append("BOOTID.UPNP.ORG: 1\r\n")
                            append("CONFIGID.UPNP.ORG: 1\r\n")
                            append("\r\n")
                        }.toByteArray(Charsets.UTF_8)

                        socket.send(DatagramPacket(payload, payload.size, group, SSDP_PORT))
                    }
                }
            }
        }
    }

    fun findActiveIpv4Interfaces(): List<BoundInterface> {
        val result = mutableListOf<BoundInterface>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || !nif.supportsMulticast()) continue
                val name = nif.name.lowercase(Locale.US)
                if (name.startsWith("p2p") || name.startsWith("dummy") || name.startsWith("rmnet")) continue

                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) {
                            result += BoundInterface(nif, ip)
                        }
                    }
                }
            }
        }
        return result.sortedByDescending {
            val n = it.nif.name.lowercase(Locale.US)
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
