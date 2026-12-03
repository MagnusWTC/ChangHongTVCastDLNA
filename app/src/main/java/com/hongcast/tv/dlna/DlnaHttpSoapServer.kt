package com.hongcast.tv.dlna

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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

class DlnaHttpSoapServer(
    private val preferredPort: Int,
    private val udn: String,
    private val friendlyName: String
) {
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    @Volatile
    var actualPort: Int = preferredPort
        private set

    fun bindExclusivePortAndStart(scope: CoroutineScope): Int {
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
        Log.i(TAG, "DLNA HTTP/SOAP 服务已独占绑定端口 $actualPort")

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
        acceptJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 8_000
            val input = BufferedInputStream(client.getInputStream())
            val headerBytes = readUntilHeaderEnd(input) ?: return
            val headerText = String(headerBytes, Charsets.UTF_8)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return

            val requestParts = lines[0].split(" ")
            if (requestParts.size < 2) return
            val method = requestParts[0].uppercase(Locale.US)
            val rawTarget = requestParts[1].trim()
            val path = runCatching {
                if (rawTarget.startsWith("http://", ignoreCase = true) || rawTarget.startsWith("https://", ignoreCase = true)) {
                    URI(rawTarget).path ?: "/"
                } else {
                    rawTarget.substringBefore("?")
                }
            }.getOrDefault(rawTarget.substringBefore("?"))

            val headers = mutableMapOf<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    val k = lines[i].substring(0, idx).trim().lowercase(Locale.US)
                    val v = lines[i].substring(idx + 1).trim()
                    headers[k] = v
                }
            }

            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 262_144) ?: 0
            val body = if (contentLength > 0) {
                val buf = ByteArray(contentLength)
                var offset = 0
                while (offset < contentLength) {
                    val read = input.read(buf, offset, contentLength - offset)
                    if (read <= 0) break
                    offset += read
                }
                String(buf, 0, offset, Charsets.UTF_8)
            } else {
                ""
            }

            PlaybackBridge.recordHttpRequest("$method $path")
            val hostBase = headers["host"]?.takeIf { it.isNotBlank() }
                ?: "${client.localAddress.hostAddress}:$actualPort"
            val isHead = method == "HEAD"

            when {
                method == "SUBSCRIBE" -> {
                    val sid = headers["sid"] ?: "uuid:${UUID.randomUUID()}"
                    writeHttp(
                        client,
                        status = "200 OK",
                        contentType = "text/plain",
                        body = "",
                        extraHeaders = mapOf(
                            "SID" to sid,
                            "TIMEOUT" to "Second-1800"
                        )
                    )
                }
                method == "UNSUBSCRIBE" -> {
                    writeHttp(client, "200 OK", "text/plain", "")
                }
                (method == "GET" || isHead) && (path == "/description.xml" || path == "/" || path == "/description.xml/") -> {
                    writeHttp(
                        client,
                        "200 OK",
                        "text/xml; charset=\"utf-8\"",
                        buildDeviceDescriptionXml(hostBase),
                        headOnly = isHead
                    )
                }
                (method == "GET" || isHead) && path == "/scpd/avtransport.xml" -> {
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", AVTRANSPORT_SCPD, headOnly = isHead)
                }
                (method == "GET" || isHead) && path == "/scpd/renderingcontrol.xml" -> {
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", RENDERING_SCPD, headOnly = isHead)
                }
                (method == "GET" || isHead) && path == "/scpd/connectionmanager.xml" -> {
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", CONNECTION_SCPD, headOnly = isHead)
                }
                method == "POST" && path == "/ctrl/avtransport" -> {
                    val action = parseSoapAction(headers["soapaction"], body)
                    val responseXml = handleAvTransportAction(action, body)
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", responseXml)
                }
                method == "POST" && path == "/ctrl/renderingcontrol" -> {
                    val action = parseSoapAction(headers["soapaction"], body)
                    val responseXml = handleRenderingAction(action, body)
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", responseXml)
                }
                method == "POST" && path == "/ctrl/connectionmanager" -> {
                    val action = parseSoapAction(headers["soapaction"], body)
                    val responseXml = handleConnectionManagerAction(action)
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", responseXml)
                }
                else -> {
                    writeHttp(client, "404 Not Found", "text/plain", "Not Found", headOnly = isHead)
                }
            }
        }
    }

    private fun handleAvTransportAction(action: String, body: String): String {
        val ns = "urn:schemas-upnp-org:service:AVTransport:1"
        return when (action) {
            "SetAVTransportURI" -> {
                val uri = unescapeXml(extractXmlTag(body, "CurrentURI").orEmpty()).trim()
                val rawMeta = extractXmlTag(body, "CurrentURIMetaData").orEmpty()
                val meta = unescapeXml(rawMeta)
                val title = extractXmlTag(meta, "dc:title")
                    ?.let { unescapeXml(it).trim() }
                    ?.takeIf { it.isNotEmpty() }
                    ?: "哔哩哔哩投屏视频"

                if (uri.isNotEmpty()) {
                    Log.i(TAG, "收到 B 站投屏 URI: $uri ($title)")
                    PlaybackBridge.dispatchNewMedia(uri, title, rawMeta)
                }
                soapEnvelope(ns, "SetAVTransportURIResponse", "")
            }
            "SetNextAVTransportURI" -> soapEnvelope(ns, "SetNextAVTransportURIResponse", "")
            "Play" -> {
                val speed = extractXmlTag(body, "Speed")?.toFloatOrNull()?.coerceIn(0.5f, 2.0f) ?: 1.0f
                PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Play(speed))
                soapEnvelope(ns, "PlayResponse", "")
            }
            "Pause" -> {
                PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Pause)
                soapEnvelope(ns, "PauseResponse", "")
            }
            "Stop" -> {
                PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Stop)
                soapEnvelope(ns, "StopResponse", "")
            }
            "Seek" -> {
                val target = extractXmlTag(body, "Target")
                PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Seek(parseUpnpTimeToMs(target)))
                soapEnvelope(ns, "SeekResponse", "")
            }
            "GetTransportInfo" -> {
                val snap = PlaybackBridge.snapshot.value
                val stateStr = when (snap.state) {
                    PlaybackBridge.State.PLAYING -> "PLAYING"
                    PlaybackBridge.State.PAUSED -> "PAUSED_PLAYBACK"
                    PlaybackBridge.State.BUFFERING -> "TRANSITIONING"
                    PlaybackBridge.State.STOPPED -> "STOPPED"
                }
                soapEnvelope(
                    ns,
                    "GetTransportInfoResponse",
                    "<CurrentTransportState>$stateStr</CurrentTransportState>" +
                        "<CurrentTransportStatus>OK</CurrentTransportStatus>" +
                        "<CurrentSpeed>1</CurrentSpeed>"
                )
            }
            "GetPositionInfo" -> {
                val snap = PlaybackBridge.snapshot.value
                val dur = formatMsToUpnpTime(snap.durationMs)
                val pos = formatMsToUpnpTime(snap.positionMs)
                soapEnvelope(
                    ns,
                    "GetPositionInfoResponse",
                    "<Track>1</Track>" +
                        "<TrackDuration>$dur</TrackDuration>" +
                        "<TrackMetaData>${escapeXml(snap.currentMetaData)}</TrackMetaData>" +
                        "<TrackURI>${escapeXml(snap.currentUri)}</TrackURI>" +
                        "<RelTime>$pos</RelTime>" +
                        "<AbsTime>$pos</AbsTime>" +
                        "<RelCount>2147483647</RelCount>" +
                        "<AbsCount>2147483647</AbsCount>"
                )
            }
            "GetMediaInfo" -> {
                val snap = PlaybackBridge.snapshot.value
                val dur = formatMsToUpnpTime(snap.durationMs)
                soapEnvelope(
                    ns,
                    "GetMediaInfoResponse",
                    "<NrTracks>1</NrTracks>" +
                        "<MediaDuration>$dur</MediaDuration>" +
                        "<CurrentURI>${escapeXml(snap.currentUri)}</CurrentURI>" +
                        "<CurrentURIMetaData>${escapeXml(snap.currentMetaData)}</CurrentURIMetaData>" +
                        "<NextURI></NextURI>" +
                        "<NextURIMetaData></NextURIMetaData>" +
                        "<PlayMedium>NETWORK</PlayMedium>" +
                        "<RecordMedium>NOT_IMPLEMENTED</RecordMedium>" +
                        "<WriteStatus>NOT_IMPLEMENTED</WriteStatus>"
                )
            }
            "GetCurrentTransportActions" -> {
                soapEnvelope(ns, "GetCurrentTransportActionsResponse", "<Actions>Play,Pause,Stop,Seek</Actions>")
            }
            else -> soapEnvelope(ns, "${action}Response", "")
        }
    }

    private fun handleRenderingAction(action: String, body: String): String {
        val ns = "urn:schemas-upnp-org:service:RenderingControl:1"
        return when (action) {
            "GetVolume" -> {
                val vol = PlaybackBridge.getSystemVolumePercent()
                soapEnvelope(ns, "GetVolumeResponse", "<CurrentVolume>$vol</CurrentVolume>")
            }
            "SetVolume" -> {
                val vol = extractXmlTag(body, "DesiredVolume")?.toIntOrNull() ?: 50
                PlaybackBridge.setSystemVolumePercent(vol)
                soapEnvelope(ns, "SetVolumeResponse", "")
            }
            "GetMute" -> {
                val muted = if (PlaybackBridge.getSystemVolumePercent() == 0) "1" else "0"
                soapEnvelope(ns, "GetMuteResponse", "<CurrentMute>$muted</CurrentMute>")
            }
            "SetMute" -> {
                val raw = extractXmlTag(body, "DesiredMute")?.trim()
                val mute = raw == "1" || raw.equals("true", ignoreCase = true)
                PlaybackBridge.setSystemMute(mute)
                soapEnvelope(ns, "SetMuteResponse", "")
            }
            else -> soapEnvelope(ns, "${action}Response", "")
        }
    }

    private fun handleConnectionManagerAction(action: String): String {
        val ns = "urn:schemas-upnp-org:service:ConnectionManager:1"
        return when (action) {
            "GetProtocolInfo" -> {
                val sink = listOf(
                    "http-get:*:video/mp4:*",
                    "http-get:*:video/x-flv:*",
                    "http-get:*:video/MP2T:*",
                    "http-get:*:video/webm:*",
                    "http-get:*:video/x-matroska:*",
                    "http-get:*:application/x-mpegURL:*",
                    "http-get:*:application/vnd.apple.mpegurl:*",
                    "http-get:*:audio/mpeg:*",
                    "http-get:*:audio/aac:*",
                    "http-get:*:*:*"
                ).joinToString(",")
                soapEnvelope(ns, "GetProtocolInfoResponse", "<Source></Source><Sink>$sink</Sink>")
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
    <friendlyName>${escapeXml(friendlyName)}</friendlyName>
    <manufacturer>Changhong</manufacturer>
    <manufacturerURL>https://www.changhong.com</manufacturerURL>
    <modelDescription>Changhong Android 9 DLNA Digital Media Renderer</modelDescription>
    <modelName>HongCast TV DMR</modelName>
    <modelNumber>1.5</modelNumber>
    <modelURL>https://www.changhong.com</modelURL>
    <serialNumber>HC-ANDROID9-001</serialNumber>
    <UDN>uuid:$udn</UDN>
    <dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>
    <presentationURL>/</presentationURL>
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
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val rfcDate = formatHttpDate()
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("DATE: $rfcDate\r\n")
            append("EXT:\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Server: Android/9.0 UPnP/1.0 DLNADOC/1.50 HongCastTV/1.5\r\n")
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

    private fun formatHttpDate(): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date())
    }

    private fun readUntilHeaderEnd(input: BufferedInputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        var state = 0
        while (baos.size() < 32_768) {
            val b = input.read()
            if (b == -1) return null
            baos.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) return baos.toByteArray()
        }
        return null
    }

    private fun parseSoapAction(soapHeader: String?, body: String): String {
        val fromHeader = soapHeader?.trim()?.trim('"')?.substringAfter('#', "")?.trim()
        if (!fromHeader.isNullOrEmpty()) return fromHeader
        val match = Regex("""<(?:[a-zA-Z0-9_-]+:)?([A-Za-z0-9_]+)\s+xmlns""").find(body)
        return match?.groupValues?.getOrNull(1) ?: "Unknown"
    }

    private fun extractXmlTag(xml: String, tagName: String): String? {
        val escaped = Regex.escape(tagName)
        val regex = Regex("<$escaped(?:\\s[^>]*)?>([\\s\\S]*?)</$escaped>", RegexOption.IGNORE_CASE)
        return regex.find(xml)?.groupValues?.getOrNull(1)
    }

    private fun escapeXml(input: String): String =
        input.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")

    private fun unescapeXml(input: String): String =
        input.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")

    private fun parseUpnpTimeToMs(timeStr: String?): Long {
        if (timeStr.isNullOrBlank()) return 0L
        val parts = timeStr.trim().split(":")
        if (parts.size != 3) return 0L
        val hours = parts[0].toLongOrNull() ?: 0L
        val mins = parts[1].toLongOrNull() ?: 0L
        val secs = parts[2].substringBefore('.').toLongOrNull() ?: 0L
        return ((hours * 3600) + (mins * 60) + secs) * 1000L
    }

    private fun formatMsToUpnpTime(ms: Long): String {
        val totalSeconds = ms.coerceAtLeast(0L) / 1000L
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    companion object {
        private const val TAG = "HongCastHttpSoap"

        // 完整符合 UPnP AVTransport:1 规范的 SCPD（含 argumentList 与 stateVariable，供 iOS B 站严格解析）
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
      <name>GetCurrentTransportActions</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Actions</name><direction>out</direction><relatedStateVariable>CurrentTransportActions</relatedStateVariable></argument>
      </argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_SeekMode</name><dataType>string</dataType><allowedValueList><allowedValue>REL_TIME</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_SeekTarget</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>AVTransportURI</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>AVTransportURIMetaData</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>NextAVTransportURI</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>NextAVTransportURIMetaData</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>TransportState</name><dataType>string</dataType><allowedValueList><allowedValue>STOPPED</allowedValue><allowedValue>PLAYING</allowedValue><allowedValue>PAUSED_PLAYBACK</allowedValue><allowedValue>TRANSITIONING</allowedValue><allowedValue>NO_MEDIA_PRESENT</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>TransportStatus</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>TransportPlaySpeed</name><dataType>string</dataType></stateVariable>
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
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Channel</name><dataType>string</dataType><allowedValueList><allowedValue>Master</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>Volume</name><dataType>ui2</dataType><allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></allowedValueRange></stateVariable>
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
