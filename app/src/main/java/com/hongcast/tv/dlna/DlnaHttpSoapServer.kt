package com.hongcast.tv.dlna

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class DlnaHttpSoapServer(
    private val preferredPort: Int,
    private val udn: String,
    private val friendlyName: String
) {
    private data class GenaSubscription(
        val sid: String,
        val service: String,
        val callbackUrls: List<String>,
        var seq: Long = 0L,
        @Volatile var expiresAtMs: Long,
        @Volatile var consecutiveFailures: Int = 0,
        val mutex: Mutex = Mutex()
    )

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var serverScope: CoroutineScope? = null
    private val subscriptions = ConcurrentHashMap<String, GenaSubscription>()

    private val iconPngBytes: ByteArray by lazy { generateDeviceIconPng() }

    @Volatile
    var actualPort: Int = preferredPort
        private set

    fun bindExclusivePortAndStart(scope: CoroutineScope): Int {
        serverScope = scope
        // 关键修复 v1.5：
        // 长虹 Android 9 内置投屏（libupnp）默认占用 192.168.x.x:49152。
        // 若我们用 reuseAddress=true 绑定 0.0.0.0:49152，Linux 内核虽不报错但会把所有请求路由给自带投屏！
        // 因此主动避开 49152，并逐一探测端口是否已被占用，确保独占一个完全空闲的 HTTP 端口。
        val candidates = buildList {
            if (preferredPort != 49152) add(preferredPort)
            for (p in 59152..59170) {
                if (p != preferredPort) add(p)
            }
            add(0) // 终极兜底：由系统分配绝对空闲端口
        }

        val localIps = collectLocalIpv4Addresses()
        var boundSocket: ServerSocket? = null

        for (candidate in candidates) {
            if (candidate != 0 && isPortAlreadyAccepting(localIps, candidate)) {
                Log.w(TAG, "端口 $candidate 已被电视其他投屏服务占用，自动跳过")
                continue
            }
            val ss = runCatching {
                ServerSocket().apply {
                    reuseAddress = false
                    bind(InetSocketAddress(candidate))
                }
            }.getOrNull()

            if (ss != null) {
                boundSocket = ss
                break
            }
        }

        val ss = boundSocket ?: run {
            PlaybackBridge.updateNetworkDiagnostics(
                ssdpStatus = "HTTP 服务无法分配空闲端口"
            )
            return preferredPort
        }

        serverSocket = ss
        actualPort = ss.localPort
        PlaybackBridge.updateActiveHttpPort(actualPort)
        PlaybackBridge.onStateChangedListener = { service ->
            notifyGenaSubscribers(service)
        }
        Log.i(TAG, "DLNA HTTP/SOAP/GENA 服务已独占绑定端口 $actualPort")

        acceptJob = scope.launch(Dispatchers.IO) {
            runCatching {
                while (isActive && !ss.isClosed) {
                    val client = ss.accept()
                    launch(Dispatchers.IO) { runCatching { handleClient(client) } }
                }
            }.onFailure {
                if (isActive) {
                    Log.e(TAG, "HTTP 服务监听异常: ${it.message}")
                    PlaybackBridge.updateNetworkDiagnostics(
                        ssdpStatus = "HTTP 端口 $actualPort 异常: ${it.message}"
                    )
                }
            }
        }
        return actualPort
    }

    private fun collectLocalIpv4Addresses(): List<String> {
        val ips = mutableListOf("127.0.0.1")
        runCatching {
            val ifs = NetworkInterface.getNetworkInterfaces()
            while (ifs != null && ifs.hasMoreElements()) {
                val nif = ifs.nextElement()
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { ips += it }
                    }
                }
            }
        }
        return ips.distinct()
    }

    private fun isPortAlreadyAccepting(ips: List<String>, portToCheck: Int): Boolean {
        for (ip in ips) {
            val occupied = runCatching {
                Socket().use { probe ->
                    probe.connect(InetSocketAddress(ip, portToCheck), 120)
                }
                true
            }.getOrDefault(false)
            if (occupied) return true
        }
        return false
    }

    fun stop() {
        PlaybackBridge.onStateChangedListener = null
        subscriptions.clear()
        PlaybackBridge.updateGenaSubscriberCount(0)
        acceptJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
        serverScope = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 10_000
            val input = BufferedInputStream(client.getInputStream())
            val headerBytes = readUntilHeaderEnd(input) ?: return
            val headerText = String(headerBytes, Charsets.UTF_8)
            val lines = headerText.replace("\r\n", "\n").split("\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return

            val requestParts = lines[0].trim().split(Regex("\\s+"))
            if (requestParts.size < 2) return
            val method = requestParts[0].uppercase(Locale.US)
            val rawTarget = requestParts[1].trim()
            val rawPath = runCatching {
                if (rawTarget.startsWith("http://", ignoreCase = true) || rawTarget.startsWith("https://", ignoreCase = true)) {
                    URI(rawTarget).path ?: "/"
                } else {
                    rawTarget.substringBefore("?")
                }
            }.getOrDefault(rawTarget.substringBefore("?"))
            val path = normalizePath(rawPath)
            val pathLower = path.lowercase(Locale.US)

            val headers = mutableMapOf<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    val k = lines[i].substring(0, idx).trim().lowercase(Locale.US)
                    val v = lines[i].substring(idx + 1).trim()
                    headers[k] = v
                }
            }

            // 兼容 Expect: 100-continue（部分 iOS/Android 客户端发大 SOAP 包前会等待 100 Continue）
            if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
                runCatching {
                    val out = client.getOutputStream()
                    out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                }
            }

            // 完整支持 Transfer-Encoding: chunked 与 Content-Length
            val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
            val body = if (isChunked) {
                readChunkedBody(input, MAX_BODY_BYTES)
            } else {
                val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
                if (contentLength > 0) readFixedBody(input, contentLength) else ""
            }

            PlaybackBridge.recordHttpRequest("$method $path")
            val hostBase = headers["host"]?.takeIf { it.isNotBlank() }
                ?: "${client.localAddress.hostAddress}:$actualPort"
            val isHead = method == "HEAD"

            when {
                method == "SUBSCRIBE" -> handleSubscribe(client, pathLower, headers)
                method == "UNSUBSCRIBE" -> handleUnsubscribe(client, headers)

                (method == "GET" || isHead) && (pathLower == "/description.xml" || pathLower == "/") -> {
                    writeHttp(
                        client,
                        "200 OK",
                        "text/xml; charset=\"utf-8\"",
                        buildDeviceDescriptionXml(hostBase),
                        headOnly = isHead
                    )
                }
                (method == "GET" || isHead) && pathLower == "/icon.png" -> {
                    writeHttpBytes(client, "200 OK", "image/png", iconPngBytes, headOnly = isHead)
                }
                (method == "GET" || isHead) && pathLower == "/scpd/avtransport.xml" -> {
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", AVTRANSPORT_SCPD, headOnly = isHead)
                }
                (method == "GET" || isHead) && pathLower == "/scpd/renderingcontrol.xml" -> {
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", RENDERING_SCPD, headOnly = isHead)
                }
                (method == "GET" || isHead) && pathLower == "/scpd/connectionmanager.xml" -> {
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", CONNECTION_SCPD, headOnly = isHead)
                }
                (method == "GET" || isHead) && pathLower == "/debug" -> {
                    writeHttp(
                        client,
                        "200 OK",
                        "text/html; charset=utf-8",
                        buildDebugHtml(hostBase),
                        headOnly = isHead
                    )
                }
                (method == "GET" || isHead) && pathLower == "/debug.json" -> {
                    writeHttp(
                        client,
                        "200 OK",
                        "application/json; charset=utf-8",
                        buildDebugJson(),
                        headOnly = isHead
                    )
                }
                method == "POST" && pathLower == "/ctrl/avtransport" -> {
                    val soap = DlnaXmlParser.parseSoapBody(body)
                    val action = resolveSoapAction(headers["soapaction"], soap.actionName)
                    val responseXml = handleAvTransportAction(action, soap, body)
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", responseXml)
                }
                method == "POST" && pathLower == "/ctrl/renderingcontrol" -> {
                    val soap = DlnaXmlParser.parseSoapBody(body)
                    val action = resolveSoapAction(headers["soapaction"], soap.actionName)
                    val responseXml = handleRenderingAction(action, soap)
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", responseXml)
                }
                method == "POST" && pathLower == "/ctrl/connectionmanager" -> {
                    val soap = DlnaXmlParser.parseSoapBody(body)
                    val action = resolveSoapAction(headers["soapaction"], soap.actionName)
                    val responseXml = handleConnectionManagerAction(action)
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", responseXml)
                }
                else -> {
                    writeHttp(client, "404 Not Found", "text/plain", "Not Found", headOnly = isHead)
                }
            }
        }
    }

    private fun handleSubscribe(client: Socket, pathLower: String, headers: Map<String, String>) {
        val service = when {
            pathLower.contains("avtransport") -> "AVTransport"
            pathLower.contains("renderingcontrol") -> "RenderingControl"
            pathLower.contains("connectionmanager") -> "ConnectionManager"
            else -> "AVTransport"
        }

        val timeoutSec = parseSubscribeTimeoutSeconds(headers["timeout"])
        val expiresAt = System.currentTimeMillis() + timeoutSec * 1000L
        val callbackHeader = headers["callback"]
        val existingSid = headers["sid"]?.trim()

        if (!callbackHeader.isNullOrBlank()) {
            val callbackUrls = Regex("""<(https?://[^>]+)>""", RegexOption.IGNORE_CASE)
                .findAll(callbackHeader)
                .map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() }
                .toList()

            if (callbackUrls.isEmpty()) {
                writeHttp(client, "412 Precondition Failed", "text/plain", "")
                return
            }

            pruneExpiredSubscriptions()
            val sid = "uuid:${UUID.randomUUID()}"
            val sub = GenaSubscription(
                sid = sid,
                service = service,
                callbackUrls = callbackUrls,
                seq = 0L,
                expiresAtMs = expiresAt
            )
            subscriptions[sid] = sub
            PlaybackBridge.updateGenaSubscriberCount(subscriptions.size)
            PlaybackBridge.addDebugEvent(
                "GENA",
                "SUBSCRIBE $service ($sid)",
                "CALLBACK=${callbackUrls.joinToString(", ")} | TIMEOUT=Second-$timeoutSec"
            )

            writeHttp(
                client,
                status = "200 OK",
                contentType = "text/plain",
                body = "",
                extraHeaders = mapOf(
                    "SID" to sid,
                    "TIMEOUT" to "Second-$timeoutSec"
                )
            )

            // UPnP GENA 规范：回复 200 OK 后必须立即发送 SEQ=0 的初始 NOTIFY 事件
            serverScope?.launch(Dispatchers.IO) {
                delay(30L)
                sendGenaNotify(sub)
            }
        } else if (!existingSid.isNullOrBlank()) {
            val sub = subscriptions[existingSid]
            if (sub != null) {
                sub.expiresAtMs = expiresAt
                sub.consecutiveFailures = 0
            }
            writeHttp(
                client,
                status = "200 OK",
                contentType = "text/plain",
                body = "",
                extraHeaders = mapOf(
                    "SID" to existingSid,
                    "TIMEOUT" to "Second-$timeoutSec"
                )
            )
        } else {
            writeHttp(client, "412 Precondition Failed", "text/plain", "")
        }
    }

    private fun handleUnsubscribe(client: Socket, headers: Map<String, String>) {
        val sid = headers["sid"]?.trim()
        if (!sid.isNullOrBlank()) {
            subscriptions.remove(sid)
            PlaybackBridge.updateGenaSubscriberCount(subscriptions.size)
            PlaybackBridge.addDebugEvent("GENA", "UNSUBSCRIBE $sid")
        }
        writeHttp(client, "200 OK", "text/plain", "")
    }

    private fun notifyGenaSubscribers(service: String) {
        val scope = serverScope ?: return
        pruneExpiredSubscriptions()
        val matching = subscriptions.values.filter { it.service == service }
        if (matching.isEmpty()) return

        for (sub in matching) {
            scope.launch(Dispatchers.IO) {
                sendGenaNotify(sub)
            }
        }
    }

    private suspend fun sendGenaNotify(sub: GenaSubscription) {
        sub.mutex.withLock {
            if (!subscriptions.containsKey(sub.sid)) return
            if (System.currentTimeMillis() > sub.expiresAtMs) {
                subscriptions.remove(sub.sid)
                PlaybackBridge.updateGenaSubscriberCount(subscriptions.size)
                return
            }

            val payloadXml = buildGenaEventBody(sub.service)
            val payloadBytes = payloadXml.toByteArray(Charsets.UTF_8)
            val seqToSend = sub.seq

            var delivered = false
            var lastErr = ""
            for (cbUrl in sub.callbackUrls) {
                val ok = runCatching {
                    val uri = URI(cbUrl)
                    val host = uri.host ?: error("invalid callback host")
                    val port = if (uri.port > 0) uri.port else 80
                    val path = buildString {
                        append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                        if (!uri.rawQuery.isNullOrEmpty()) {
                            append("?").append(uri.rawQuery)
                        }
                    }

                    Socket().use { sock ->
                        sock.connect(InetSocketAddress(host, port), 2_500)
                        sock.soTimeout = 2_500
                        val reqHeader = buildString {
                            append("NOTIFY $path HTTP/1.1\r\n")
                            append("HOST: $host:$port\r\n")
                            append("CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n")
                            append("CONTENT-LENGTH: ${payloadBytes.size}\r\n")
                            append("NT: upnp:event\r\n")
                            append("NTS: upnp:propchange\r\n")
                            append("SID: ${sub.sid}\r\n")
                            append("SEQ: $seqToSend\r\n")
                            append("CONNECTION: close\r\n")
                            append("\r\n")
                        }.toByteArray(Charsets.UTF_8)

                        val out = sock.getOutputStream()
                        out.write(reqHeader)
                        out.write(payloadBytes)
                        out.flush()

                        // 简单读取响应头，确保对端完整收包
                        val buf = ByteArray(256)
                        runCatching { sock.getInputStream().read(buf) }
                    }
                    true
                }.getOrElse {
                    lastErr = it.message ?: it.javaClass.simpleName
                    false
                }

                if (ok) {
                    delivered = true
                    break
                }
            }

            if (delivered) {
                sub.consecutiveFailures = 0
                sub.seq = if (sub.seq >= 4_294_967_295L) 1L else sub.seq + 1L
                PlaybackBridge.addDebugEvent(
                    "GENA",
                    "NOTIFY ${sub.service} SEQ=$seqToSend OK",
                    "SID=${sub.sid} -> ${sub.callbackUrls.firstOrNull()}"
                )
            } else {
                sub.consecutiveFailures++
                PlaybackBridge.addDebugEvent(
                    "GENA",
                    "NOTIFY ${sub.service} SEQ=$seqToSend 失败(${sub.consecutiveFailures}/3)",
                    "SID=${sub.sid} | $lastErr"
                )
                if (sub.consecutiveFailures >= 3) {
                    subscriptions.remove(sub.sid)
                    PlaybackBridge.updateGenaSubscriberCount(subscriptions.size)
                }
            }
        }
    }

    private fun buildGenaEventBody(service: String): String {
        val snap = PlaybackBridge.snapshot.value
        return when (service) {
            "AVTransport" -> {
                val stateStr = mapStateToUpnp(snap.state)
                val dur = formatMsToUpnpTime(snap.durationMs)
                val speedStr = formatSpeed(snap.currentSpeed)
                val actions = computeTransportActions(snap.state)
                val innerEvent = """<Event xmlns="urn:schemas-upnp-org:metadata-1-0/AVT/">""" +
                    """<InstanceID val="0">""" +
                    """<TransportState val="$stateStr"/>""" +
                    """<TransportStatus val="${DlnaXmlParser.escapeXml(snap.transportStatus)}"/>""" +
                    """<CurrentPlayMode val="NORMAL"/>""" +
                    """<TransportPlaySpeed val="$speedStr"/>""" +
                    """<NumberOfTracks val="${if (snap.currentUri.isNotEmpty()) 1 else 0}"/>""" +
                    """<CurrentTrack val="${if (snap.currentUri.isNotEmpty()) 1 else 0}"/>""" +
                    """<CurrentTrackDuration val="$dur"/>""" +
                    """<CurrentMediaDuration val="$dur"/>""" +
                    """<AVTransportURI val="${DlnaXmlParser.escapeXml(snap.currentUri)}"/>""" +
                    """<CurrentTrackURI val="${DlnaXmlParser.escapeXml(snap.currentUri)}"/>""" +
                    """<AVTransportURIMetaData val="${DlnaXmlParser.escapeXml(snap.currentMetaData)}"/>""" +
                    """<CurrentTrackMetaData val="${DlnaXmlParser.escapeXml(snap.currentMetaData)}"/>""" +
                    """<NextAVTransportURI val="${DlnaXmlParser.escapeXml(snap.nextUri)}"/>""" +
                    """<CurrentTransportActions val="$actions"/>""" +
                    """</InstanceID></Event>"""

                """<?xml version="1.0" encoding="utf-8"?>
<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0">
  <e:property>
    <LastChange>${DlnaXmlParser.escapeXml(innerEvent)}</LastChange>
  </e:property>
</e:propertyset>"""
            }
            "RenderingControl" -> {
                val vol = PlaybackBridge.getSystemVolumePercent()
                val mute = if (vol == 0) "1" else "0"
                val innerEvent = """<Event xmlns="urn:schemas-upnp-org:metadata-1-0/RCS/">""" +
                    """<InstanceID val="0">""" +
                    """<Mute channel="Master" val="$mute"/>""" +
                    """<Volume channel="Master" val="$vol"/>""" +
                    """</InstanceID></Event>"""

                """<?xml version="1.0" encoding="utf-8"?>
<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0">
  <e:property>
    <LastChange>${DlnaXmlParser.escapeXml(innerEvent)}</LastChange>
  </e:property>
</e:propertyset>"""
            }
            else -> {
                """<?xml version="1.0" encoding="utf-8"?>
<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0">
  <e:property><SourceProtocolInfo></SourceProtocolInfo></e:property>
  <e:property><SinkProtocolInfo>${DlnaXmlParser.escapeXml(SINK_PROTOCOL_INFO)}</SinkProtocolInfo></e:property>
  <e:property><CurrentConnectionIDs>0</CurrentConnectionIDs></e:property>
</e:propertyset>"""
            }
        }
    }

    private fun pruneExpiredSubscriptions() {
        val now = System.currentTimeMillis()
        var removed = false
        for ((sid, sub) in subscriptions) {
            if (now > sub.expiresAtMs) {
                subscriptions.remove(sid)
                removed = true
            }
        }
        if (removed) {
            PlaybackBridge.updateGenaSubscriberCount(subscriptions.size)
        }
    }

    private fun handleAvTransportAction(
        action: String,
        soap: DlnaXmlParser.SoapPayload,
        rawBody: String
    ): String {
        val ns = "urn:schemas-upnp-org:service:AVTransport:1"
        return when (action) {
            "SetAVTransportURI" -> {
                val uri = normalizeCastUri(soap.arg("CurrentURI").orEmpty())
                val rawMeta = soap.arg("CurrentURIMetaData").orEmpty()
                val decodedMeta = if (rawMeta.trimStart().startsWith("&lt;")) {
                    DlnaXmlParser.unescapeXmlEntities(rawMeta)
                } else {
                    rawMeta
                }
                val didl = DlnaXmlParser.parseDidlMeta(decodedMeta)
                val title = didl.title?.takeIf { it.isNotBlank() } ?: "投屏媒体"

                if (uri.isNotEmpty()) {
                    Log.i(TAG, "收到投屏 URI: $uri ($title, mime=${didl.mimeType})")
                    PlaybackBridge.dispatchNewMedia(
                        uri = uri,
                        title = title,
                        metaData = decodedMeta,
                        protocolInfo = didl.protocolInfo.orEmpty(),
                        mimeTypeHint = didl.mimeType,
                        customHeaders = didl.customHeaders
                    )
                } else {
                    PlaybackBridge.addDebugEvent(
                        "ERROR",
                        "SetAVTransportURI 收到空 URI",
                        rawBody.take(1024)
                    )
                }
                soapEnvelope(ns, "SetAVTransportURIResponse", "")
            }
            "SetNextAVTransportURI" -> {
                val uri = normalizeCastUri(soap.arg("NextURI").orEmpty())
                val rawMeta = soap.arg("NextURIMetaData").orEmpty()
                val decodedMeta = if (rawMeta.trimStart().startsWith("&lt;")) {
                    DlnaXmlParser.unescapeXmlEntities(rawMeta)
                } else {
                    rawMeta
                }
                val didl = DlnaXmlParser.parseDidlMeta(decodedMeta)
                val title = didl.title?.takeIf { it.isNotBlank() } ?: "下一集投屏媒体"
                PlaybackBridge.setNextMedia(
                    uri = uri,
                    title = title,
                    metaData = decodedMeta,
                    protocolInfo = didl.protocolInfo.orEmpty(),
                    mimeTypeHint = didl.mimeType,
                    customHeaders = didl.customHeaders
                )
                soapEnvelope(ns, "SetNextAVTransportURIResponse", "")
            }
            "Play" -> {
                val speed = soap.arg("Speed")?.toFloatOrNull()?.coerceIn(0.25f, 3.0f) ?: 1.0f
                PlaybackBridge.addDebugEvent("SOAP", "Play (speed=$speed)")
                PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Play(speed))
                soapEnvelope(ns, "PlayResponse", "")
            }
            "Pause" -> {
                PlaybackBridge.addDebugEvent("SOAP", "Pause")
                PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Pause)
                soapEnvelope(ns, "PauseResponse", "")
            }
            "Stop" -> {
                PlaybackBridge.addDebugEvent("SOAP", "Stop")
                PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Stop)
                soapEnvelope(ns, "StopResponse", "")
            }
            "Seek" -> {
                val unit = soap.arg("Unit").orEmpty()
                val target = soap.arg("Target")
                val targetMs = parseUpnpTimeToMs(target)
                PlaybackBridge.addDebugEvent("SOAP", "Seek ($unit=$target -> ${targetMs}ms)")
                PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Seek(targetMs))
                soapEnvelope(ns, "SeekResponse", "")
            }
            "Next" -> {
                PlaybackBridge.addDebugEvent("SOAP", "Next")
                PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Next)
                soapEnvelope(ns, "NextResponse", "")
            }
            "Previous" -> {
                PlaybackBridge.addDebugEvent("SOAP", "Previous")
                PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Previous)
                soapEnvelope(ns, "PreviousResponse", "")
            }
            "SetPlayMode" -> {
                soapEnvelope(ns, "SetPlayModeResponse", "")
            }
            "GetTransportInfo" -> {
                val snap = PlaybackBridge.snapshot.value
                val stateStr = mapStateToUpnp(snap.state)
                soapEnvelope(
                    ns,
                    "GetTransportInfoResponse",
                    "<CurrentTransportState>$stateStr</CurrentTransportState>" +
                        "<CurrentTransportStatus>${DlnaXmlParser.escapeXml(snap.transportStatus)}</CurrentTransportStatus>" +
                        "<CurrentSpeed>${formatSpeed(snap.currentSpeed)}</CurrentSpeed>"
                )
            }
            "GetPositionInfo" -> {
                val snap = PlaybackBridge.snapshot.value
                val dur = formatMsToUpnpTime(snap.durationMs)
                val pos = formatMsToUpnpTime(snap.positionMs)
                val track = if (snap.currentUri.isNotEmpty()) 1 else 0
                soapEnvelope(
                    ns,
                    "GetPositionInfoResponse",
                    "<Track>$track</Track>" +
                        "<TrackDuration>$dur</TrackDuration>" +
                        "<TrackMetaData>${DlnaXmlParser.escapeXml(snap.currentMetaData)}</TrackMetaData>" +
                        "<TrackURI>${DlnaXmlParser.escapeXml(snap.currentUri)}</TrackURI>" +
                        "<RelTime>$pos</RelTime>" +
                        "<AbsTime>$pos</AbsTime>" +
                        "<RelCount>2147483647</RelCount>" +
                        "<AbsCount>2147483647</AbsCount>"
                )
            }
            "GetMediaInfo" -> {
                val snap = PlaybackBridge.snapshot.value
                val dur = formatMsToUpnpTime(snap.durationMs)
                val nrTracks = if (snap.currentUri.isNotEmpty()) 1 else 0
                soapEnvelope(
                    ns,
                    "GetMediaInfoResponse",
                    "<NrTracks>$nrTracks</NrTracks>" +
                        "<MediaDuration>$dur</MediaDuration>" +
                        "<CurrentURI>${DlnaXmlParser.escapeXml(snap.currentUri)}</CurrentURI>" +
                        "<CurrentURIMetaData>${DlnaXmlParser.escapeXml(snap.currentMetaData)}</CurrentURIMetaData>" +
                        "<NextURI>${DlnaXmlParser.escapeXml(snap.nextUri)}</NextURI>" +
                        "<NextURIMetaData>${DlnaXmlParser.escapeXml(snap.nextMetaData)}</NextURIMetaData>" +
                        "<PlayMedium>NETWORK</PlayMedium>" +
                        "<RecordMedium>NOT_IMPLEMENTED</RecordMedium>" +
                        "<WriteStatus>NOT_IMPLEMENTED</WriteStatus>"
                )
            }
            "GetDeviceCapabilities" -> {
                soapEnvelope(
                    ns,
                    "GetDeviceCapabilitiesResponse",
                    "<PlayMedia>NETWORK</PlayMedia>" +
                        "<RecMedia>NOT_IMPLEMENTED</RecMedia>" +
                        "<RecQualityModes>NOT_IMPLEMENTED</RecQualityModes>"
                )
            }
            "GetTransportSettings" -> {
                soapEnvelope(
                    ns,
                    "GetTransportSettingsResponse",
                    "<PlayMode>NORMAL</PlayMode><RecQualityMode>NOT_IMPLEMENTED</RecQualityMode>"
                )
            }
            "GetCurrentTransportActions" -> {
                val actions = computeTransportActions(PlaybackBridge.snapshot.value.state)
                soapEnvelope(ns, "GetCurrentTransportActionsResponse", "<Actions>$actions</Actions>")
            }
            else -> {
                PlaybackBridge.addDebugEvent("SOAP", "未识别 AVTransport Action: $action")
                soapEnvelope(ns, "${action}Response", "")
            }
        }
    }

    private fun handleRenderingAction(action: String, soap: DlnaXmlParser.SoapPayload): String {
        val ns = "urn:schemas-upnp-org:service:RenderingControl:1"
        return when (action) {
            "GetVolume" -> {
                val vol = PlaybackBridge.getSystemVolumePercent()
                soapEnvelope(ns, "GetVolumeResponse", "<CurrentVolume>$vol</CurrentVolume>")
            }
            "SetVolume" -> {
                val vol = soap.arg("DesiredVolume")?.toIntOrNull() ?: 50
                PlaybackBridge.setSystemVolumePercent(vol)
                soapEnvelope(ns, "SetVolumeResponse", "")
            }
            "GetMute" -> {
                val muted = if (PlaybackBridge.getSystemVolumePercent() == 0) "1" else "0"
                soapEnvelope(ns, "GetMuteResponse", "<CurrentMute>$muted</CurrentMute>")
            }
            "SetMute" -> {
                val raw = soap.arg("DesiredMute")?.trim()
                val mute = raw == "1" || raw.equals("true", ignoreCase = true)
                PlaybackBridge.setSystemMute(mute)
                soapEnvelope(ns, "SetMuteResponse", "")
            }
            "ListPresets" -> {
                soapEnvelope(ns, "ListPresetsResponse", "<CurrentPresetNameList>FactoryDefaults</CurrentPresetNameList>")
            }
            "SelectPreset" -> {
                soapEnvelope(ns, "SelectPresetResponse", "")
            }
            "GetVolumeDB" -> {
                val vol = PlaybackBridge.getSystemVolumePercent()
                val db = ((vol - 100) * 60).coerceIn(-6000, 0)
                soapEnvelope(ns, "GetVolumeDBResponse", "<CurrentVolume>$db</CurrentVolume>")
            }
            "GetVolumeDBRange" -> {
                soapEnvelope(ns, "GetVolumeDBRangeResponse", "<MinValue>-6000</MinValue><MaxValue>0</MaxValue>")
            }
            else -> soapEnvelope(ns, "${action}Response", "")
        }
    }

    private fun handleConnectionManagerAction(action: String): String {
        val ns = "urn:schemas-upnp-org:service:ConnectionManager:1"
        return when (action) {
            "GetProtocolInfo" -> {
                soapEnvelope(
                    ns,
                    "GetProtocolInfoResponse",
                    "<Source></Source><Sink>${DlnaXmlParser.escapeXml(SINK_PROTOCOL_INFO)}</Sink>"
                )
            }
            "GetCurrentConnectionIDs" -> {
                soapEnvelope(ns, "GetCurrentConnectionIDsResponse", "<ConnectionIDs>0</ConnectionIDs>")
            }
            "GetCurrentConnectionInfo" -> {
                soapEnvelope(
                    ns,
                    "GetCurrentConnectionInfoResponse",
                    "<RcsID>0</RcsID><AVTransportID>0</AVTransportID><ProtocolInfo></ProtocolInfo>" +
                        "<PeerConnectionManager></PeerConnectionManager><PeerConnectionID>-1</PeerConnectionID>" +
                        "<Direction>Input</Direction><Status>OK</Status>"
                )
            }
            "PrepareForConnection" -> {
                soapEnvelope(
                    ns,
                    "PrepareForConnectionResponse",
                    "<ConnectionID>0</ConnectionID><AVTransportID>0</AVTransportID><RcsID>0</RcsID>"
                )
            }
            "ConnectionComplete" -> {
                soapEnvelope(ns, "ConnectionCompleteResponse", "")
            }
            else -> soapEnvelope(ns, "${action}Response", "")
        }
    }

    private fun buildDeviceDescriptionXml(hostBase: String): String = """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0">
  <specVersion>
    <major>1</major>
    <minor>0</minor>
  </specVersion>
  <URLBase>http://$hostBase/</URLBase>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
    <friendlyName>${DlnaXmlParser.escapeXml(friendlyName)}</friendlyName>
    <manufacturer>Changhong</manufacturer>
    <manufacturerURL>https://www.changhong.com</manufacturerURL>
    <modelDescription>Changhong Universal DLNA Digital Media Renderer</modelDescription>
    <modelName>HongCast TV DMR</modelName>
    <modelNumber>1.7</modelNumber>
    <modelURL>https://www.changhong.com</modelURL>
    <serialNumber>HC-ANDROID9-001</serialNumber>
    <UDN>uuid:$udn</UDN>
    <dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>
    <presentationURL>/debug</presentationURL>
    <iconList>
      <icon>
        <mimetype>image/png</mimetype>
        <width>48</width>
        <height>48</height>
        <depth>32</depth>
        <url>/icon.png</url>
      </icon>
    </iconList>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
        <SCPDURL>/scpd/avtransport.xml</SCPDURL>
        <controlURL>/ctrl/avtransport</controlURL>
        <eventSubURL>/evt/avtransport</eventSubURL>
      </service>
      <service>
        <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
        <SCPDURL>/scpd/renderingcontrol.xml</SCPDURL>
        <controlURL>/ctrl/renderingcontrol</controlURL>
        <eventSubURL>/evt/renderingcontrol</eventSubURL>
      </service>
      <service>
        <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
        <SCPDURL>/scpd/connectionmanager.xml</SCPDURL>
        <controlURL>/ctrl/connectionmanager</controlURL>
        <eventSubURL>/evt/connectionmanager</eventSubURL>
      </service>
    </serviceList>
  </device>
</root>"""

    private fun buildDebugHtml(hostBase: String): String {
        val snap = PlaybackBridge.snapshot.value
        val events = PlaybackBridge.getDebugEvents()
        val subsText = subscriptions.values.joinToString("\n") { sub ->
            "${sub.service} | ${sub.sid} | SEQ=${sub.seq} | ${sub.callbackUrls.joinToString(",")}"
        }.ifBlank { "暂无活跃 GENA 订阅" }

        val eventRows = buildString {
            for (e in events) {
                val badgeColor = when (e.category) {
                    "ERROR" -> "#ef4444"
                    "PLAYER" -> "#22c55e"
                    "PROBE" -> "#38bdf8"
                    "GENA" -> "#a855f7"
                    else -> "#eab308"
                }
                append("<div class=\"evt\">")
                append("<span class=\"t\">${escapeHtml(e.time)}</span> ")
                append("<span class=\"b\" style=\"background:$badgeColor\">${escapeHtml(e.category)}</span> ")
                append("<b>${escapeHtml(e.summary)}</b>")
                if (e.detail.isNotBlank()) {
                    append("<pre>${escapeHtml(e.detail)}</pre>")
                }
                append("</div>")
            }
        }.ifBlank { "<div class=\"evt\">暂无投屏诊断日志，请在手机 App 中发起一次投屏后刷新本页。</div>" }

        return """<!DOCTYPE html>
<html lang="zh-CN"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>虹影投屏 · 实时诊断面板</title>
<style>
body{background:#0b0f17;color:#e2e8f0;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,monospace;margin:0;padding:16px;font-size:13px;line-height:1.5}
h1{font-size:18px;margin:0 0 12px;color:#f8fafc}
.card{background:#131b2b;border:1px solid #1e293b;border-radius:10px;padding:12px;margin-bottom:12px}
.kv{display:grid;grid-template-columns:130px 1fr;gap:4px 8px;word-break:break-all}
.k{color:#94a3b8}.v{color:#f1f5f9}.err{color:#f87171;font-weight:bold}
.evt{border-bottom:1px solid #1e293b;padding:8px 0}
.t{color:#64748b}.b{color:#0b0f17;font-weight:bold;padding:1px 6px;border-radius:4px;font-size:11px}
pre{background:#090d14;color:#cbd5e1;padding:8px;border-radius:6px;overflow-x:auto;margin:6px 0 0;white-space:pre-wrap;word-break:break-all}
.bar{display:flex;gap:8px;margin-bottom:12px}
a.btn{background:#e5a93c;color:#0b0f17;text-decoration:none;padding:6px 12px;border-radius:6px;font-weight:bold}
a.btn2{background:#1e293b;color:#e2e8f0;text-decoration:none;padding:6px 12px;border-radius:6px}
</style>
</head><body>
<h1>虹影投屏 · 通用 DLNA 诊断面板</h1>
<div class="bar">
  <a class="btn" href="/debug">立即刷新</a>
  <a class="btn2" href="/debug.json">JSON 原始数据</a>
  <a class="btn2" href="/description.xml">description.xml</a>
</div>
<div class="card"><div class="kv">
  <div class="k">服务地址</div><div class="v">http://${escapeHtml(hostBase)}/</div>
  <div class="k">SSDP 状态</div><div class="v">${escapeHtml(snap.ssdpStatus)}</div>
  <div class="k">抓包统计</div><div class="v">NOTIFY ${snap.notifySentCount} · M-SEARCH ${snap.mSearchCount} · HTTP ${snap.httpRequestCount} · GENA订阅 ${snap.genaSubscriberCount}</div>
  <div class="k">当前会话</div><div class="v">#${snap.activeSessionId} · ${escapeHtml(mapStateToUpnp(snap.state))} (${escapeHtml(snap.transportStatus)}) · ${formatMsToUpnpTime(snap.positionMs)} / ${formatMsToUpnpTime(snap.durationMs)}</div>
  <div class="k">当前标题</div><div class="v">${escapeHtml(snap.currentTitle.ifBlank { "-" })}</div>
  <div class="k">当前 URI</div><div class="v">${escapeHtml(snap.currentUri.ifBlank { "-" })}</div>
  <div class="k">识别 MIME</div><div class="v">${escapeHtml(snap.resolvedMimeType.ifBlank { "-" })}</div>
  <div class="k">请求头策略</div><div class="v">${escapeHtml(snap.resolvedHeadersSummary.ifBlank { "-" })}</div>
  <div class="k">最近错误</div><div class="v err">${escapeHtml(snap.lastPlayerError.ifBlank { "无" })}</div>
</div></div>
<div class="card"><b>活跃 GENA 订阅</b><pre>${escapeHtml(subsText)}</pre></div>
<div class="card"><b>最近事件流（最新在上）</b>$eventRows</div>
</body></html>"""
    }

    private fun buildDebugJson(): String {
        val snap = PlaybackBridge.snapshot.value
        val eventsJson = PlaybackBridge.getDebugEvents().joinToString(",") { e ->
            """{"time":"${escapeJson(e.time)}","category":"${escapeJson(e.category)}","summary":"${escapeJson(e.summary)}","detail":"${escapeJson(e.detail)}"}"""
        }
        return """{
  "deviceName": "${escapeJson(snap.deviceName)}",
  "activeHttpPort": ${snap.activeHttpPort},
  "sessionId": ${snap.activeSessionId},
  "state": "${mapStateToUpnp(snap.state)}",
  "transportStatus": "${escapeJson(snap.transportStatus)}",
  "positionMs": ${snap.positionMs},
  "durationMs": ${snap.durationMs},
  "currentTitle": "${escapeJson(snap.currentTitle)}",
  "currentUri": "${escapeJson(snap.currentUri)}",
  "protocolInfo": "${escapeJson(snap.currentProtocolInfo)}",
  "resolvedMimeType": "${escapeJson(snap.resolvedMimeType)}",
  "resolvedHeadersSummary": "${escapeJson(snap.resolvedHeadersSummary)}",
  "lastPlayerError": "${escapeJson(snap.lastPlayerError)}",
  "genaSubscriberCount": ${snap.genaSubscriberCount},
  "events": [$eventsJson]
}"""
    }

    private fun soapEnvelope(ns: String, responseTag: String, innerXml: String): String =
        """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:$responseTag xmlns:u="$ns">$innerXml</u:$responseTag>
  </s:Body>
</s:Envelope>"""

    private fun writeHttp(
        socket: Socket,
        status: String,
        contentType: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
        headOnly: Boolean = false
    ) {
        writeHttpBytes(socket, status, contentType, body.toByteArray(Charsets.UTF_8), extraHeaders, headOnly)
    }

    private fun writeHttpBytes(
        socket: Socket,
        status: String,
        contentType: String,
        bodyBytes: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
        headOnly: Boolean = false
    ) {
        val rfcDate = formatHttpDate()
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("DATE: $rfcDate\r\n")
            append("EXT:\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Server: Android/9.0 UPnP/1.0 DLNADOC/1.50 HongCastTV/1.7\r\n")
            append("Connection: close\r\n")
            for ((k, v) in extraHeaders) {
                append("$k: $v\r\n")
            }
            append("\r\n")
        }.toByteArray(Charsets.UTF_8)

        val out = socket.getOutputStream()
        out.write(header)
        if (!headOnly && bodyBytes.isNotEmpty()) out.write(bodyBytes)
        out.flush()
    }

    private fun readUntilHeaderEnd(input: BufferedInputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        var prev1 = 0
        var prev2 = 0
        var prev3 = 0
        while (baos.size() < 32_768) {
            val b = input.read()
            if (b == -1) return null
            baos.write(b)
            if ((prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) ||
                (prev1 == '\n'.code && b == '\n'.code)
            ) {
                return baos.toByteArray()
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        return null
    }

    private fun readFixedBody(input: BufferedInputStream, length: Int): String {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read <= 0) break
            offset += read
        }
        return String(buf, 0, offset, Charsets.UTF_8)
    }

    private fun readChunkedBody(input: BufferedInputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        while (out.size() < maxBytes) {
            val sizeLine = readAsciiLine(input) ?: break
            val hex = sizeLine.substringBefore(';').trim()
            if (hex.isEmpty()) continue
            val chunkSize = hex.toIntOrNull(16) ?: break
            if (chunkSize <= 0) {
                // Consume trailing headers until empty line
                while (true) {
                    val trailer = readAsciiLine(input)
                    if (trailer.isNullOrEmpty()) break
                }
                break
            }
            val toRead = chunkSize.coerceAtMost(maxBytes - out.size())
            var remaining = chunkSize
            val buf = ByteArray(4096)
            var saved = 0
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) return String(out.toByteArray(), Charsets.UTF_8)
                val keep = minOf(n, toRead - saved).coerceAtLeast(0)
                if (keep > 0) {
                    out.write(buf, 0, keep)
                    saved += keep
                }
                remaining -= n
            }
            // Consume CRLF after chunk data
            readAsciiLine(input)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 4096) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun normalizePath(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        return trimmed.trimEnd('/')
    }

    private fun normalizeCastUri(raw: String): String {
        var uri = raw.trim()
        if (uri.isEmpty()) return ""
        // 兼容部分客户端双重转义查询参数（如 &amp;sign=）
        if (uri.startsWith("http://", ignoreCase = true) || uri.startsWith("https://", ignoreCase = true)) {
            while (uri.contains("&amp;")) {
                uri = uri.replace("&amp;", "&")
            }
        }
        return uri
    }

    private fun resolveSoapAction(soapHeader: String?, actionFromBody: String?): String {
        val fromHeader = soapHeader?.trim()?.trim('"')?.substringAfter('#', "")?.trim()
        if (!fromHeader.isNullOrEmpty()) return fromHeader
        return actionFromBody?.takeIf { it.isNotBlank() } ?: "Unknown"
    }

    private fun parseSubscribeTimeoutSeconds(headerVal: String?): Int {
        if (headerVal.isNullOrBlank()) return 1800
        val num = headerVal.substringAfter('-', headerVal).trim().toIntOrNull() ?: 1800
        return num.coerceIn(60, 3600)
    }

    private fun mapStateToUpnp(state: PlaybackBridge.State): String = when (state) {
        PlaybackBridge.State.NO_MEDIA -> "NO_MEDIA_PRESENT"
        PlaybackBridge.State.STOPPED -> "STOPPED"
        PlaybackBridge.State.BUFFERING -> "TRANSITIONING"
        PlaybackBridge.State.PLAYING -> "PLAYING"
        PlaybackBridge.State.PAUSED -> "PAUSED_PLAYBACK"
    }

    private fun computeTransportActions(state: PlaybackBridge.State): String = when (state) {
        PlaybackBridge.State.PLAYING -> "Pause,Stop,Seek,Next,Previous"
        PlaybackBridge.State.PAUSED -> "Play,Stop,Seek,Next,Previous"
        PlaybackBridge.State.BUFFERING -> "Play,Pause,Stop,Seek"
        PlaybackBridge.State.STOPPED -> "Play,Stop,Seek"
        PlaybackBridge.State.NO_MEDIA -> "Play"
    }

    private fun formatSpeed(speed: Float): String {
        val rounded = speed.toInt()
        return if (speed == rounded.toFloat()) rounded.toString() else String.format(Locale.US, "%.2f", speed)
    }

    private fun parseUpnpTimeToMs(timeStr: String?): Long {
        if (timeStr.isNullOrBlank()) return 0L
        val clean = timeStr.trim()
        val parts = clean.split(":")
        if (parts.size == 3) {
            val hours = parts[0].toLongOrNull() ?: 0L
            val mins = parts[1].toLongOrNull() ?: 0L
            val secParts = parts[2].split(".")
            val secs = secParts[0].toLongOrNull() ?: 0L
            val fracMs = secParts.getOrNull(1)?.padEnd(3, '0')?.take(3)?.toLongOrNull() ?: 0L
            return (((hours * 3600) + (mins * 60) + secs) * 1000L + fracMs).coerceAtLeast(0L)
        }
        // 部分 App 可能直接传秒数
        val rawSec = clean.toDoubleOrNull() ?: return 0L
        return (rawSec * 1000.0).toLong().coerceAtLeast(0L)
    }

    private fun formatMsToUpnpTime(ms: Long): String {
        val totalSeconds = ms.coerceAtLeast(0L) / 1000L
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    private fun formatHttpDate(): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date())
    }

    private fun generateDeviceIconPng(): ByteArray {
        val bmp = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.parseColor("#0B0F17"))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E5A93C")
            style = Paint.Style.FILL
        }
        canvas.drawCircle(24f, 24f, 16f, paint)
        val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0B0F17")
            style = Paint.Style.FILL
        }
        canvas.drawCircle(24f, 24f, 7f, inner)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")

    private fun escapeJson(s: String): String = buildString(s.length + 8) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append(' ') else append(ch)
            }
        }
    }

    companion object {
        private const val TAG = "HongCastHttpSoap"
        private const val MAX_BODY_BYTES = 524_288

        private val SINK_PROTOCOL_INFO = listOf(
            "http-get:*:video/mp4:DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000",
            "http-get:*:video/mp4:*",
            "http-get:*:video/x-m4v:*",
            "http-get:*:video/quicktime:*",
            "http-get:*:video/x-flv:*",
            "http-get:*:video/MP2T:*",
            "http-get:*:video/mpeg:*",
            "http-get:*:video/webm:*",
            "http-get:*:video/x-matroska:*",
            "http-get:*:video/3gpp:*",
            "http-get:*:video/x-msvideo:*",
            "http-get:*:application/x-mpegURL:*",
            "http-get:*:application/vnd.apple.mpegurl:*",
            "http-get:*:application/dash+xml:*",
            "http-get:*:application/vnd.ms-sstr+xml:*",
            "http-get:*:audio/mpeg:*",
            "http-get:*:audio/mp4:*",
            "http-get:*:audio/aac:*",
            "http-get:*:audio/flac:*",
            "http-get:*:audio/wav:*",
            "http-get:*:audio/ogg:*",
            "http-get:*:audio/opus:*",
            "http-get:*:image/jpeg:*",
            "http-get:*:image/png:*",
            "http-get:*:image/webp:*",
            "http-get:*:image/gif:*",
            "rtsp-rtp-udp:*:*:*",
            "http-get:*:*:*"
        ).joinToString(",")

        private val AVTRANSPORT_SCPD = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action>
      <name>SetAVTransportURI</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>CurrentURI</name><direction>in</direction><relatedStateVariable>AVTransportURI</relatedStateVariable></argument>
        <argument><name>CurrentURIMetaData</name><direction>in</direction><relatedStateVariable>AVTransportURIMetaData</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>SetNextAVTransportURI</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>NextURI</name><direction>in</direction><relatedStateVariable>NextAVTransportURI</relatedStateVariable></argument>
        <argument><name>NextURIMetaData</name><direction>in</direction><relatedStateVariable>NextAVTransportURIMetaData</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Play</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Speed</name><direction>in</direction><relatedStateVariable>TransportPlaySpeed</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Pause</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Stop</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Seek</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Unit</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SeekMode</relatedStateVariable></argument>
        <argument><name>Target</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SeekTarget</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Next</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Previous</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>SetPlayMode</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>NewPlayMode</name><direction>in</direction><relatedStateVariable>CurrentPlayMode</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetTransportInfo</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>CurrentTransportState</name><direction>out</direction><relatedStateVariable>TransportState</relatedStateVariable></argument>
        <argument><name>CurrentTransportStatus</name><direction>out</direction><relatedStateVariable>TransportStatus</relatedStateVariable></argument>
        <argument><name>CurrentSpeed</name><direction>out</direction><relatedStateVariable>TransportPlaySpeed</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetPositionInfo</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Track</name><direction>out</direction><relatedStateVariable>CurrentTrack</relatedStateVariable></argument>
        <argument><name>TrackDuration</name><direction>out</direction><relatedStateVariable>CurrentTrackDuration</relatedStateVariable></argument>
        <argument><name>TrackMetaData</name><direction>out</direction><relatedStateVariable>CurrentTrackMetaData</relatedStateVariable></argument>
        <argument><name>TrackURI</name><direction>out</direction><relatedStateVariable>CurrentTrackURI</relatedStateVariable></argument>
        <argument><name>RelTime</name><direction>out</direction><relatedStateVariable>RelativeTimePosition</relatedStateVariable></argument>
        <argument><name>AbsTime</name><direction>out</direction><relatedStateVariable>AbsoluteTimePosition</relatedStateVariable></argument>
        <argument><name>RelCount</name><direction>out</direction><relatedStateVariable>RelativeCounterPosition</relatedStateVariable></argument>
        <argument><name>AbsCount</name><direction>out</direction><relatedStateVariable>AbsoluteCounterPosition</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetMediaInfo</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>NrTracks</name><direction>out</direction><relatedStateVariable>NumberOfTracks</relatedStateVariable></argument>
        <argument><name>MediaDuration</name><direction>out</direction><relatedStateVariable>CurrentMediaDuration</relatedStateVariable></argument>
        <argument><name>CurrentURI</name><direction>out</direction><relatedStateVariable>AVTransportURI</relatedStateVariable></argument>
        <argument><name>CurrentURIMetaData</name><direction>out</direction><relatedStateVariable>AVTransportURIMetaData</relatedStateVariable></argument>
        <argument><name>NextURI</name><direction>out</direction><relatedStateVariable>NextAVTransportURI</relatedStateVariable></argument>
        <argument><name>NextURIMetaData</name><direction>out</direction><relatedStateVariable>NextAVTransportURIMetaData</relatedStateVariable></argument>
        <argument><name>PlayMedium</name><direction>out</direction><relatedStateVariable>PlaybackStorageMedium</relatedStateVariable></argument>
        <argument><name>RecordMedium</name><direction>out</direction><relatedStateVariable>RecordStorageMedium</relatedStateVariable></argument>
        <argument><name>WriteStatus</name><direction>out</direction><relatedStateVariable>RecordMediumWriteStatus</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetDeviceCapabilities</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>PlayMedia</name><direction>out</direction><relatedStateVariable>PossiblePlaybackStorageMedia</relatedStateVariable></argument>
        <argument><name>RecMedia</name><direction>out</direction><relatedStateVariable>PossibleRecordStorageMedia</relatedStateVariable></argument>
        <argument><name>RecQualityModes</name><direction>out</direction><relatedStateVariable>PossibleRecordQualityModes</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetTransportSettings</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>PlayMode</name><direction>out</direction><relatedStateVariable>CurrentPlayMode</relatedStateVariable></argument>
        <argument><name>RecQualityMode</name><direction>out</direction><relatedStateVariable>CurrentRecordQualityMode</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetCurrentTransportActions</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Actions</name><direction>out</direction><relatedStateVariable>CurrentTransportActions</relatedStateVariable></argument>
      </argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_SeekMode</name><dataType>string</dataType><allowedValueList><allowedValue>REL_TIME</allowedValue><allowedValue>ABS_TIME</allowedValue><allowedValue>TRACK_NR</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_SeekTarget</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>AVTransportURI</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>AVTransportURIMetaData</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>NextAVTransportURI</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>NextAVTransportURIMetaData</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>TransportState</name><dataType>string</dataType><allowedValueList><allowedValue>STOPPED</allowedValue><allowedValue>PLAYING</allowedValue><allowedValue>PAUSED_PLAYBACK</allowedValue><allowedValue>TRANSITIONING</allowedValue><allowedValue>NO_MEDIA_PRESENT</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>TransportStatus</name><dataType>string</dataType><allowedValueList><allowedValue>OK</allowedValue><allowedValue>ERROR_OCCURRED</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>TransportPlaySpeed</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentPlayMode</name><dataType>string</dataType><defaultValue>NORMAL</defaultValue></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentRecordQualityMode</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>PossiblePlaybackStorageMedia</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>PossibleRecordStorageMedia</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>PossibleRecordQualityModes</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>NumberOfTracks</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentTrack</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentTrackDuration</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentMediaDuration</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentTrackMetaData</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentTrackURI</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>RelativeTimePosition</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>AbsoluteTimePosition</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>RelativeCounterPosition</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>AbsoluteCounterPosition</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>PlaybackStorageMedium</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>RecordStorageMedium</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>RecordMediumWriteStatus</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentTransportActions</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>LastChange</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

        private val RENDERING_SCPD = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action>
      <name>ListPresets</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>CurrentPresetNameList</name><direction>out</direction><relatedStateVariable>PresetNameList</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>SelectPreset</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>PresetName</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_PresetName</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetVolume</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>
        <argument><name>CurrentVolume</name><direction>out</direction><relatedStateVariable>Volume</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>SetVolume</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>
        <argument><name>DesiredVolume</name><direction>in</direction><relatedStateVariable>Volume</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetMute</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>
        <argument><name>CurrentMute</name><direction>out</direction><relatedStateVariable>Mute</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>SetMute</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>
        <argument><name>DesiredMute</name><direction>in</direction><relatedStateVariable>Mute</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetVolumeDB</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>
        <argument><name>CurrentVolume</name><direction>out</direction><relatedStateVariable>VolumeDB</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetVolumeDBRange</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>
        <argument><name>MinValue</name><direction>out</direction><relatedStateVariable>VolumeDB</relatedStateVariable></argument>
        <argument><name>MaxValue</name><direction>out</direction><relatedStateVariable>VolumeDB</relatedStateVariable></argument>
      </argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Channel</name><dataType>string</dataType><allowedValueList><allowedValue>Master</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_PresetName</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>PresetNameList</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>Volume</name><dataType>ui2</dataType><allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></allowedValueRange></stateVariable>
    <stateVariable sendEvents="no"><name>VolumeDB</name><dataType>i2</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>Mute</name><dataType>boolean</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>LastChange</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

        private val CONNECTION_SCPD = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action>
      <name>GetProtocolInfo</name>
      <argumentList>
        <argument><name>Source</name><direction>out</direction><relatedStateVariable>SourceProtocolInfo</relatedStateVariable></argument>
        <argument><name>Sink</name><direction>out</direction><relatedStateVariable>SinkProtocolInfo</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetCurrentConnectionIDs</name>
      <argumentList>
        <argument><name>ConnectionIDs</name><direction>out</direction><relatedStateVariable>CurrentConnectionIDs</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetCurrentConnectionInfo</name>
      <argumentList>
        <argument><name>ConnectionID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>
        <argument><name>RcsID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_RcsID</relatedStateVariable></argument>
        <argument><name>AVTransportID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_AVTransportID</relatedStateVariable></argument>
        <argument><name>ProtocolInfo</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ProtocolInfo</relatedStateVariable></argument>
        <argument><name>PeerConnectionManager</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionManager</relatedStateVariable></argument>
        <argument><name>PeerConnectionID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>
        <argument><name>Direction</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Direction</relatedStateVariable></argument>
        <argument><name>Status</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionStatus</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>PrepareForConnection</name>
      <argumentList>
        <argument><name>RemoteProtocolInfo</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ProtocolInfo</relatedStateVariable></argument>
        <argument><name>PeerConnectionManager</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ConnectionManager</relatedStateVariable></argument>
        <argument><name>PeerConnectionID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>
        <argument><name>Direction</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Direction</relatedStateVariable></argument>
        <argument><name>ConnectionID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>
        <argument><name>AVTransportID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_AVTransportID</relatedStateVariable></argument>
        <argument><name>RcsID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_RcsID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>ConnectionComplete</name>
      <argumentList>
        <argument><name>ConnectionID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>
      </argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="yes"><name>SourceProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>CurrentConnectionIDs</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionStatus</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionManager</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Direction</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionID</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_AVTransportID</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_RcsID</name><dataType>i4</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""
    }
}
