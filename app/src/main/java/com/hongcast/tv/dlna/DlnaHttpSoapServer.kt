package com.hongcast.tv.dlna

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID

class DlnaHttpSoapServer(
    private val port: Int,
    private val udn: String,
    private val friendlyName: String
) {
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    fun start(scope: CoroutineScope) {
        acceptJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val ss = ServerSocket(port)
                serverSocket = ss
                Log.i(TAG, "DLNA HTTP/SOAP 服务已监听端口 $port")

                while (isActive && !ss.isClosed) {
                    val client = ss.accept()
                    launch(Dispatchers.IO) { runCatching { handleClient(client) } }
                }
            }.onFailure {
                if (isActive) Log.e(TAG, "HTTP 服务监听异常: ${it.message}")
            }
        }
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
            val path = requestParts[1].substringBefore("?")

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
                method == "GET" && path == "/description.xml" -> {
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", buildDeviceDescriptionXml())
                }
                method == "GET" && path == "/scpd/avtransport.xml" -> {
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", AVTRANSPORT_SCPD)
                }
                method == "GET" && path == "/scpd/renderingcontrol.xml" -> {
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", RENDERING_SCPD)
                }
                method == "GET" && path == "/scpd/connectionmanager.xml" -> {
                    writeHttp(client, "200 OK", "text/xml; charset=\"utf-8\"", CONNECTION_SCPD)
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
                    writeHttp(client, "404 Not Found", "text/plain", "Not Found")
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
            else -> soapEnvelope(ns, "${action}Response", "")
        }
    }

    private fun buildDeviceDescriptionXml(): String = """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
    <friendlyName>${escapeXml(friendlyName)}</friendlyName>
    <manufacturer>Changhong HongCast</manufacturer>
    <modelName>HongCast Android9 DMR</modelName>
    <modelNumber>1.0</modelNumber>
    <UDN>uuid:$udn</UDN>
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
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Server: Android/9 UPnP/1.0 HongCastTV/1.0\r\n")
            append("Connection: close\r\n")
            for ((k, v) in extraHeaders) {
                append("$k: $v\r\n")
            }
            append("\r\n")
        }.toByteArray(Charsets.UTF_8)

        val out = socket.getOutputStream()
        out.write(header)
        if (bodyBytes.isNotEmpty()) out.write(bodyBytes)
        out.flush()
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

        private val AVTRANSPORT_SCPD = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>SetAVTransportURI</name></action>
    <action><name>Play</name></action>
    <action><name>Pause</name></action>
    <action><name>Stop</name></action>
    <action><name>Seek</name></action>
    <action><name>GetTransportInfo</name></action>
    <action><name>GetPositionInfo</name></action>
    <action><name>GetMediaInfo</name></action>
    <action><name>GetCurrentTransportActions</name></action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>TransportState</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

        private val RENDERING_SCPD = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>GetVolume</name></action>
    <action><name>SetVolume</name></action>
    <action><name>GetMute</name></action>
    <action><name>SetMute</name></action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>Volume</name><dataType>ui2</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

        private val CONNECTION_SCPD = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>GetProtocolInfo</name></action>
    <action><name>GetCurrentConnectionIDs</name></action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""
    }
}
