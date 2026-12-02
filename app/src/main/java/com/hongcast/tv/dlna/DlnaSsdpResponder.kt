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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket

class DlnaSsdpResponder(
    private val udn: String,
    private val httpPort: Int,
    private val ipProvider: () -> String
) {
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
                val socket = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(SSDP_PORT))
                    timeToLive = 4
                    joinGroup(group)
                }
                multicastSocket = socket
                val buffer = ByteArray(2048)
                Log.i(TAG, "SSDP 组播监听已上线 (239.255.255.250:1900)")

                while (isActive && !socket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val message = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    if (message.startsWith("M-SEARCH", ignoreCase = true)) {
                        handleMSearch(message, packet.address, packet.port)
                    }
                }
            }.onFailure {
                if (isActive) Log.w(TAG, "SSDP 监听循环结束: ${it.message}")
            }
        }

        // 每 25 秒主动发送一次 ssdp:alive 心跳，保证 iPhone B 站秒级刷新列表
        notifyJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                sendNotifyAll("ssdp:alive")
                delay(25_000L)
            }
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
        val localIp = ipProvider()
        if (localIp.isBlank() || localIp == "127.0.0.1") return

        val stLine = request.lineSequence()
            .firstOrNull { it.startsWith("ST:", ignoreCase = true) }
            ?.substringAfter(":")
            ?.trim()
            ?: "ssdp:all"

        val matchedTargets = when {
            stLine.equals("ssdp:all", ignoreCase = true) -> advertiseTargets
            advertiseTargets.any { it.equals(stLine, ignoreCase = true) } -> listOf(stLine)
            else -> emptyList()
        }

        if (matchedTargets.isEmpty()) return

        runCatching {
            DatagramSocket().use { replySocket ->
                for (st in matchedTargets) {
                    val usn = if (st == "uuid:$udn") st else "uuid:$udn::$st"
                    val payload = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("CACHE-CONTROL: max-age=1800\r\n")
                        append("EXT:\r\n")
                        append("LOCATION: http://$localIp:$httpPort/description.xml\r\n")
                        append("SERVER: Android/9 UPnP/1.0 HongCastTV/1.0\r\n")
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
        val localIp = ipProvider()
        if (localIp.isBlank() || localIp == "127.0.0.1") return
        val group = InetAddress.getByName(SSDP_ADDR)

        runCatching {
            DatagramSocket().use { socket ->
                for (nt in advertiseTargets) {
                    val usn = if (nt == "uuid:$udn") nt else "uuid:$udn::$nt"
                    val payload = buildString {
                        append("NOTIFY * HTTP/1.1\r\n")
                        append("HOST: $SSDP_ADDR:$SSDP_PORT\r\n")
                        append("CACHE-CONTROL: max-age=1800\r\n")
                        append("LOCATION: http://$localIp:$httpPort/description.xml\r\n")
                        append("NT: $nt\r\n")
                        append("NTS: $nts\r\n")
                        append("SERVER: Android/9 UPnP/1.0 HongCastTV/1.0\r\n")
                        append("USN: $usn\r\n")
                        append("\r\n")
                    }.toByteArray(Charsets.UTF_8)

                    socket.send(DatagramPacket(payload, payload.size, group, SSDP_PORT))
                }
            }
        }
    }

    companion object {
        private const val SSDP_ADDR = "239.255.255.250"
        private const val SSDP_PORT = 1900
        private const val TAG = "HongCastSSDP"
    }
}
