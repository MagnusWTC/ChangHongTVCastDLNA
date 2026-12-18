package com.hongcast.tv.dlna

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.util.Locale

object DlnaXmlParser {

    data class SoapPayload(
        val actionName: String?,
        val args: Map<String, String>
    ) {
        fun arg(name: String): String? {
            val direct = args[name]
            if (direct != null) return direct
            return args.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        }
    }

    data class DidlMeta(
        val title: String?,
        val protocolInfo: String?,
        val mimeType: String?,
        val customHeaders: Map<String, String>
    )

    fun parseSoapBody(body: String): SoapPayload {
        if (body.isBlank()) return SoapPayload(null, emptyMap())

        val parsed = runCatching { parseSoapWithPullParser(body) }.getOrNull()
        if (parsed != null && (parsed.actionName != null || parsed.args.isNotEmpty())) {
            return parsed
        }
        return parseSoapFallbackRegex(body)
    }

    private fun parseSoapWithPullParser(body: String): SoapPayload {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(body.trim()))

        var inBody = false
        var actionName: String? = null
        var actionDepth = -1
        val args = LinkedHashMap<String, String>()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val localName = parser.name ?: ""
                    val depth = parser.depth
                    if (!inBody && localName.equals("Body", ignoreCase = true)) {
                        inBody = true
                    } else if (inBody && actionName == null) {
                        actionName = localName
                        actionDepth = depth
                    } else if (inBody && actionName != null && depth == actionDepth + 1) {
                        val text = readElementTextSafely(parser)
                        args[localName] = text
                    }
                }
                XmlPullParser.END_TAG -> {
                    val localName = parser.name ?: ""
                    if (inBody && localName.equals("Body", ignoreCase = true)) {
                        break
                    }
                }
            }
            eventType = parser.next()
        }
        return SoapPayload(actionName, args)
    }

    private fun readElementTextSafely(parser: XmlPullParser): String {
        val sb = StringBuilder()
        val startDepth = parser.depth
        while (true) {
            val next = parser.next()
            when (next) {
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> sb.append(parser.text.orEmpty())
                XmlPullParser.END_TAG -> if (parser.depth == startDepth) return sb.toString()
                XmlPullParser.END_DOCUMENT -> return sb.toString()
                else -> Unit
            }
        }
    }

    private fun parseSoapFallbackRegex(body: String): SoapPayload {
        val actionMatch = Regex("""<(?:[a-zA-Z0-9_-]+:)?([A-Za-z0-9_]+)(?:\s+[^>]*xmlns[^>]*|\s*>)""")
            .findAll(body)
            .map { it.groupValues[1] }
            .firstOrNull {
                !it.equals("Envelope", ignoreCase = true) &&
                    !it.equals("Header", ignoreCase = true) &&
                    !it.equals("Body", ignoreCase = true)
            }

        val knownTags = listOf(
            "InstanceID",
            "CurrentURI",
            "CurrentURIMetaData",
            "NextURI",
            "NextURIMetaData",
            "Speed",
            "Unit",
            "Target",
            "Channel",
            "DesiredVolume",
            "DesiredMute",
            "NewPlayMode",
            "PresetName"
        )
        val args = LinkedHashMap<String, String>()
        for (tag in knownTags) {
            extractTagFallback(body, tag)?.let { args[tag] = unescapeXmlEntities(it) }
        }
        return SoapPayload(actionMatch, args)
    }

    fun parseDidlMeta(rawMeta: String?): DidlMeta {
        if (rawMeta.isNullOrBlank()) {
            return DidlMeta(null, null, null, emptyMap())
        }
        // PullParser on SOAP already unescaped one level; handle clients that double-escaped DIDL-Lite
        val normalized = if (rawMeta.trimStart().startsWith("&lt;")) {
            unescapeXmlEntities(rawMeta)
        } else {
            rawMeta
        }.trim()

        val parsed = runCatching { parseDidlWithPullParser(normalized) }.getOrNull()
        if (parsed != null) return parsed

        val title = extractTagFallback(normalized, "title")?.let { unescapeXmlEntities(it).trim() }
            ?.takeIf { it.isNotEmpty() }
        val protocolInfo = Regex("""protocolInfo\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(normalized)?.groupValues?.getOrNull(1)?.let { unescapeXmlEntities(it) }
        val mime = extractMimeFromProtocolInfo(protocolInfo)
        return DidlMeta(title, protocolInfo, mime, emptyMap())
    }

    private fun parseDidlWithPullParser(didlXml: String): DidlMeta {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(didlXml))

        var title: String? = null
        var protocolInfo: String? = null
        var upnpClass: String? = null
        val customHeaders = LinkedHashMap<String, String>()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG) {
                val localName = (parser.name ?: "").lowercase(Locale.US)
                when (localName) {
                    "title" -> {
                        val value = readElementTextSafely(parser).trim()
                        if (value.isNotEmpty() && title == null) {
                            title = value
                        }
                    }
                    "class" -> {
                        val value = readElementTextSafely(parser).trim()
                        if (value.isNotEmpty() && upnpClass == null) {
                            upnpClass = value
                        }
                    }
                    "res" -> {
                        for (i in 0 until parser.attributeCount) {
                            val attrName = parser.getAttributeName(i) ?: continue
                            val attrVal = parser.getAttributeValue(i)?.trim().orEmpty()
                            when {
                                attrName.equals("protocolInfo", ignoreCase = true) && attrVal.isNotEmpty() -> {
                                    if (protocolInfo == null) protocolInfo = attrVal
                                }
                                attrName.equals("referer", ignoreCase = true) && attrVal.isNotEmpty() -> {
                                    customHeaders["Referer"] = attrVal
                                }
                                attrName.equals("userAgent", ignoreCase = true) && attrVal.isNotEmpty() -> {
                                    customHeaders["User-Agent"] = attrVal
                                }
                                attrName.equals("cookie", ignoreCase = true) && attrVal.isNotEmpty() -> {
                                    customHeaders["Cookie"] = attrVal
                                }
                            }
                        }
                    }
                    "header", "httpheader" -> {
                        val raw = readElementTextSafely(parser).trim()
                        val idx = raw.indexOf(':')
                        if (idx > 0) {
                            val k = raw.substring(0, idx).trim()
                            val v = raw.substring(idx + 1).trim()
                            if (k.isNotEmpty() && v.isNotEmpty()) {
                                customHeaders[k] = v
                            }
                        }
                    }
                }
            }
            eventType = parser.next()
        }

        var mime = extractMimeFromProtocolInfo(protocolInfo)
        if (mime == null && upnpClass != null) {
            mime = when {
                upnpClass.contains("imageItem", ignoreCase = true) -> "image/*"
                upnpClass.contains("audioItem", ignoreCase = true) -> "audio/*"
                else -> null
            }
        }
        return DidlMeta(title, protocolInfo, mime, customHeaders)
    }

    fun extractMimeFromProtocolInfo(protocolInfo: String?): String? {
        if (protocolInfo.isNullOrBlank()) return null
        val parts = protocolInfo.split(':')
        if (parts.size < 3) return null
        val candidate = parts[2].trim().substringBefore(';').trim()
        if (candidate.isEmpty() || candidate == "*" || candidate == "*/*") return null
        return candidate
    }

    private fun extractTagFallback(xml: String, localTagName: String): String? {
        val escaped = Regex.escape(localTagName)
        val regex = Regex(
            """<(?:[a-zA-Z0-9_-]+:)?$escaped(?:\s[^>]*)?>(?:<!\[CDATA\[([\s\S]*?)]]>|([\s\S]*?))</(?:[a-zA-Z0-9_-]+:)?$escaped>""",
            RegexOption.IGNORE_CASE
        )
        val match = regex.find(xml) ?: return null
        return match.groupValues[1].ifEmpty { match.groupValues[2] }
    }

    fun escapeXml(input: String): String =
        input.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

    fun unescapeXmlEntities(input: String): String {
        if (!input.contains('&')) return input
        // Decode numeric entities first (e.g., &#38; or &#x26;)
        var result = Regex("""&#x([0-9a-fA-F]+);""").replace(input) { match ->
            val code = match.groupValues[1].toIntOrNull(16)
            if (code != null && code in 1..0xFFFF) code.toChar().toString() else match.value
        }
        result = Regex("""&#(\d+);""").replace(result) { match ->
            val code = match.groupValues[1].toIntOrNull()
            if (code != null && code in 1..0xFFFF) code.toChar().toString() else match.value
        }
        return result
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }
}
