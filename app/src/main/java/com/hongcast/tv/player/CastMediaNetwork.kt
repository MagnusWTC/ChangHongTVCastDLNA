package com.hongcast.tv.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.media3.common.MimeTypes
import com.hongcast.tv.BuildConfig
import okhttp3.ConnectionSpec
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.conscrypt.Conscrypt
import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.Security
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object CastMediaNetwork {

    enum class MediaKind { VIDEO, AUDIO, IMAGE }

    data class HeaderProfile(
        val label: String,
        val userAgent: String,
        val headers: Map<String, String>
    ) {
        fun summary(): String {
            val ref = headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value ?: "无"
            return "$label (UA=${userAgent.take(28)}, Referer=$ref)"
        }
    }

    data class ProbeResult(
        val effectiveUri: String,
        val mimeType: String?,
        val mediaKind: MediaKind,
        val probeNote: String
    )

    private const val TAG = "HongCastMediaNet"
    private const val CHROME_MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 9; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    private const val EXO_NEUTRAL_UA = "ExoPlayer/1.5.0 (Linux; Android 9)"
    private const val LAVF_UA = "Lavf/60.16.100"
    private const val BILI_UA = "Bilibili Freedoooooom/MarkII"

    private val tlsInitialized = AtomicBoolean(false)

    private val memoryCookieJar = object : CookieJar {
        private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val host = url.host
            val now = System.currentTimeMillis()
            val list = store.computeIfAbsent(host) { mutableListOf() }
            synchronized(list) {
                list.removeAll { existing ->
                    existing.expiresAt < now || cookies.any { it.name == existing.name && it.path == existing.path }
                }
                list.addAll(cookies.filter { it.expiresAt >= now })
                if (list.size > 32) {
                    list.subList(0, list.size - 32).clear()
                }
            }
            if (store.size > 64) {
                store.keys.take(16).forEach { store.remove(it) }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val list = store[url.host] ?: return emptyList()
            val now = System.currentTimeMillis()
            synchronized(list) {
                list.removeAll { it.expiresAt < now }
                return list.filter { it.matches(url) }
            }
        }
    }

    val client: OkHttpClient by lazy {
        ensureModernTlsProvider()
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .cookieJar(memoryCookieJar)
            .connectionSpecs(
                listOf(
                    ConnectionSpec.MODERN_TLS,
                    ConnectionSpec.COMPATIBLE_TLS,
                    ConnectionSpec.CLEARTEXT
                )
            )
            .build()
    }

    private val probeClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    fun ensureModernTlsProvider() {
        if (!tlsInitialized.compareAndSet(false, true)) return
        runCatching {
            if (Security.getProvider("Conscrypt") == null) {
                Security.insertProviderAt(Conscrypt.newProvider(), 1)
                Log.i(TAG, "Conscrypt TLS 1.3 Provider 已注册")
            }
        }.onFailure {
            Log.w(TAG, "注册 Conscrypt 失败，回退系统 TLS: ${it.message}")
        }
    }

    fun buildHeaderProfiles(uri: String, customHeaders: Map<String, String>): List<HeaderProfile> {
        val parsed = runCatching { URI(uri) }.getOrNull()
        val host = parsed?.host?.lowercase(Locale.US).orEmpty()
        val path = parsed?.path?.lowercase(Locale.US).orEmpty()
        val scheme = parsed?.scheme?.lowercase(Locale.US).orEmpty()

        val isBili = isBilibiliUrl(host, path)
        val isLocal = isLocalNetworkHost(host)

        val profiles = mutableListOf<HeaderProfile>()

        // 策略 0：按域名/DIDL 精确匹配
        val primaryHeaders = LinkedHashMap<String, String>()
        var primaryUa = CHROME_MOBILE_UA
        var primaryLabel = if (isLocal) "局域网代理默认" else "通用无Referer"

        if (isBili && BuildConfig.BILI_HEADER_COMPAT) {
            primaryLabel = "B站专配"
            primaryUa = BILI_UA
            primaryHeaders["Referer"] = "https://www.bilibili.com/"
        }

        // 透传 DIDL-Lite 自定义 Header（若有）
        for ((k, v) in customHeaders) {
            if (k.equals("User-Agent", ignoreCase = true)) {
                primaryUa = v
            } else {
                primaryHeaders[k] = v
            }
        }
        profiles += HeaderProfile(primaryLabel, primaryUa, primaryHeaders)

        // 策略 1：中性 ExoPlayer UA，无 Referer
        profiles += HeaderProfile("降级1-中性ExoPlayer", EXO_NEUTRAL_UA, emptyMap())

        // 策略 2：FFmpeg/Lavf UA，无 Referer（很多视频站与网盘 CDN 放行）
        profiles += HeaderProfile("降级2-Lavf通用", LAVF_UA, emptyMap())

        // 策略 3：同源 Referer（仅外网 HTTP/HTTPS 且首策略未带 Referer 时）
        if (!isLocal && (scheme == "http" || scheme == "https") && host.isNotEmpty() && !isBili) {
            profiles += HeaderProfile(
                label = "降级3-同源Referer",
                userAgent = CHROME_MOBILE_UA,
                headers = mapOf("Referer" to "$scheme://$host/")
            )
        }

        return profiles
    }

    fun probeMedia(
        uri: String,
        protocolInfo: String,
        mimeHint: String?,
        profile: HeaderProfile
    ): ProbeResult {
        val lower = uri.lowercase(Locale.US)
        if (lower.startsWith("rtsp://") || lower.startsWith("rtsps://")) {
            return ProbeResult(uri, MimeTypes.APPLICATION_RTSP, MediaKind.VIDEO, "rtsp_scheme")
        }

        val extMime = inferMimeFromUrlPath(uri)
        val normHint = normalizeMime(mimeHint)

        // 图片直判，不走音视频流探测
        if (isImageMime(normHint) || isImageMime(extMime) || protocolInfo.contains(":image/", ignoreCase = true)) {
            return ProbeResult(uri, normHint ?: extMime ?: "image/jpeg", MediaKind.IMAGE, "hint_or_ext_image")
        }

        // 明确的自适应流或音频扩展名，可直接播放免去一次往返耗时
        if (extMime == MimeTypes.APPLICATION_M3U8 ||
            extMime == MimeTypes.APPLICATION_MPD ||
            extMime == MimeTypes.APPLICATION_SS
        ) {
            return ProbeResult(uri, extMime, MediaKind.VIDEO, "ext_adaptive:$extMime")
        }

        if (normHint == MimeTypes.APPLICATION_M3U8 ||
            normHint == MimeTypes.APPLICATION_MPD ||
            normHint == MimeTypes.APPLICATION_SS
        ) {
            return ProbeResult(uri, normHint, MediaKind.VIDEO, "didl_adaptive:$normHint")
        }

        // 非 HTTP(S) 直接交由 ExoPlayer
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            val fallbackMime = extMime ?: normHint
            return ProbeResult(uri, fallbackMime, inferKind(fallbackMime), "non_http")
        }

        // 若是标准 mp4/flv/mkv/webm/ts 且明确有扩展名，无需额外探测；
        // 但对于今日头条/西瓜/腾讯/优酷/网盘等「无扩展名动态链接」或模糊 MIME，发一次 Range 0-1023 嗅探！
        val hasClearProgressiveExt = extMime != null && !isAmbiguousMime(extMime)
        if (hasClearProgressiveExt) {
            return ProbeResult(uri, extMime, inferKind(extMime), "ext_clear:$extMime")
        }

        return runRangeOrHeadProbe(uri, normHint, profile)
    }

    private fun runRangeOrHeadProbe(
        uri: String,
        normHint: String?,
        profile: HeaderProfile
    ): ProbeResult {
        // 优先用 Range GET 探测前 1KB（同时拿重定向后真实 URL、Content-Type 与文件头魔数）
        val rangeReq = buildRequest(uri, profile, useRange = true)
        val rangeAttempt = runCatching {
            probeClient.newCall(rangeReq).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                val code = resp.code
                val contentType = normalizeMime(resp.header("Content-Type"))

                if (code in 200..299 || code == 206) {
                    val sample = readUpToBytes(resp.body?.byteStream(), 1024)
                    val sniffedMime = sniffMimeFromBytes(sample)
                    val resolvedMime = sniffedMime ?: normalizeStreamingContentType(contentType) ?: inferMimeFromUrlPath(finalUrl) ?: normHint
                    val kind = inferKind(resolvedMime)
                    ProbeResult(
                        effectiveUri = finalUrl,
                        mimeType = resolvedMime,
                        mediaKind = kind,
                        probeNote = "range_ok(HTTP $code, ct=${contentType ?: "-"}, sniff=${sniffedMime ?: "-"})"
                    )
                } else {
                    ProbeResult(
                        effectiveUri = uri,
                        mimeType = normHint,
                        mediaKind = inferKind(normHint),
                        probeNote = "range_http_$code"
                    )
                }
            }
        }

        val res = rangeAttempt.getOrNull()
        if (res != null && !res.probeNote.startsWith("range_http_405") && !res.probeNote.startsWith("range_http_416")) {
            return res
        }

        // Range 不被支持时退化到 HEAD 拿 Content-Type
        val headReq = buildRequest(uri, profile, useRange = false, headOnly = true)
        return runCatching {
            probeClient.newCall(headReq).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                val contentType = normalizeStreamingContentType(normalizeMime(resp.header("Content-Type")))
                val resolved = contentType ?: inferMimeFromUrlPath(finalUrl) ?: normHint
                ProbeResult(
                    effectiveUri = finalUrl,
                    mimeType = resolved,
                    mediaKind = inferKind(resolved),
                    probeNote = "head_fallback(HTTP ${resp.code}, ct=${contentType ?: "-"})"
                )
            }
        }.getOrElse { err ->
            ProbeResult(
                effectiveUri = uri,
                mimeType = normHint,
                mediaKind = inferKind(normHint),
                probeNote = "probe_error:${err.javaClass.simpleName}:${err.message}"
            )
        }
    }

    fun fetchImageBitmap(uri: String, profile: HeaderProfile, maxDim: Int = 1920): Bitmap? {
        val req = buildRequest(uri, profile, useRange = false)
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = readUpToBytes(resp.body?.byteStream(), 16 * 1024 * 1024)
                if (bytes.isEmpty()) return null

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
                    sample *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
            }
        }.getOrNull()
    }

    private fun buildRequest(
        uri: String,
        profile: HeaderProfile,
        useRange: Boolean,
        headOnly: Boolean = false
    ): Request {
        val builder = Request.Builder()
            .url(uri)
            .header("User-Agent", profile.userAgent)
            .header("Accept", "*/*")
        for ((k, v) in profile.headers) {
            builder.header(k, v)
        }
        if (useRange) {
            builder.header("Range", "bytes=0-1023")
        }
        if (headOnly) {
            builder.head()
        } else {
            builder.get()
        }
        return builder.build()
    }

    private fun readUpToBytes(input: java.io.InputStream?, limit: Int): ByteArray {
        if (input == null) return ByteArray(0)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (total < limit) {
            val n = input.read(buf, 0, minOf(buf.size, limit - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun sniffMimeFromBytes(bytes: ByteArray): String? {
        if (bytes.size < 4) return null
        // JPEG: FF D8 FF
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
            return "image/jpeg"
        }
        // PNG: 89 50 4E 47
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) {
            return "image/png"
        }
        // GIF8
        if (bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte()) {
            return "image/gif"
        }
        // WebP: RIFF....WEBP
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() && bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }
        // FLV
        if (bytes[0] == 'F'.code.toByte() && bytes[1] == 'L'.code.toByte() && bytes[2] == 'V'.code.toByte() && bytes[3] == 0x01.toByte()) {
            return MimeTypes.VIDEO_FLV
        }

        // Text-based manifests (HLS / DASH / SmoothStreaming)
        val headText = String(bytes, 0, minOf(bytes.size, 512), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return when {
            headText.startsWith("#EXTM3U", ignoreCase = true) -> MimeTypes.APPLICATION_M3U8
            headText.contains("<MPD", ignoreCase = true) -> MimeTypes.APPLICATION_MPD
            headText.contains("<SmoothStreamingMedia", ignoreCase = true) -> MimeTypes.APPLICATION_SS
            else -> null
        }
    }

    private fun inferMimeFromUrlPath(uri: String): String? {
        val path = runCatching { URI(uri).path }.getOrNull()?.lowercase(Locale.US)
            ?: uri.substringBefore('?').lowercase(Locale.US)
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            path.endsWith(".ism") || path.endsWith(".isml") || path.contains(".ism/manifest") -> MimeTypes.APPLICATION_SS
            path.endsWith(".mp4") || path.endsWith(".m4v") -> MimeTypes.VIDEO_MP4
            path.endsWith(".flv") -> MimeTypes.VIDEO_FLV
            path.endsWith(".mkv") -> MimeTypes.VIDEO_MATROSKA
            path.endsWith(".webm") -> MimeTypes.VIDEO_WEBM
            path.endsWith(".ts") -> MimeTypes.VIDEO_MP2T
            path.endsWith(".mov") -> MimeTypes.VIDEO_MP4
            path.endsWith(".mp3") -> MimeTypes.AUDIO_MPEG
            path.endsWith(".flac") -> MimeTypes.AUDIO_FLAC
            path.endsWith(".aac") -> MimeTypes.AUDIO_AAC
            path.endsWith(".m4a") -> MimeTypes.AUDIO_MP4
            path.endsWith(".wav") -> MimeTypes.AUDIO_WAV
            path.endsWith(".ogg") -> MimeTypes.AUDIO_OGG
            path.endsWith(".opus") -> MimeTypes.AUDIO_OPUS
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            path.endsWith(".png") -> "image/png"
            path.endsWith(".webp") -> "image/webp"
            path.endsWith(".gif") -> "image/gif"
            else -> null
        }
    }

    private fun normalizeMime(raw: String?): String? {
        val clean = raw?.trim()?.substringBefore(';')?.trim()?.lowercase(Locale.US)
        if (clean.isNullOrEmpty() || clean == "*" || clean == "*/*") return null
        return when (clean) {
            "application/x-mpegurl", "application/vnd.apple.mpegurl", "audio/mpegurl", "audio/x-mpegurl" ->
                MimeTypes.APPLICATION_M3U8
            "application/dash+xml" -> MimeTypes.APPLICATION_MPD
            "application/vnd.ms-sstr+xml" -> MimeTypes.APPLICATION_SS
            else -> clean
        }
    }

    private fun normalizeStreamingContentType(ct: String?): String? {
        if (ct == null || isAmbiguousMime(ct)) return null
        return ct
    }

    private fun isAmbiguousMime(mime: String): Boolean {
        val m = mime.lowercase(Locale.US)
        return m == "application/octet-stream" ||
            m == "binary/octet-stream" ||
            m == "text/plain" ||
            m == "video/*" ||
            m == "audio/*"
    }

    private fun isImageMime(mime: String?): Boolean =
        mime?.startsWith("image/", ignoreCase = true) == true

    private fun inferKind(mime: String?): MediaKind = when {
        mime == null -> MediaKind.VIDEO
        mime.startsWith("image/", ignoreCase = true) -> MediaKind.IMAGE
        mime.startsWith("audio/", ignoreCase = true) -> MediaKind.AUDIO
        else -> MediaKind.VIDEO
    }

    private fun isBilibiliUrl(host: String, path: String): Boolean {
        if (host.endsWith("bilivideo.com") ||
            host.endsWith("bilivideo.cn") ||
            host.endsWith("hdslb.com") ||
            host.endsWith("bilibili.com") ||
            host.endsWith("biliapi.net") ||
            host.contains("mcdn.bilivideo")
        ) {
            return true
        }
        if (host.endsWith("akamaized.net") && (path.contains("upgcxcode") || path.contains("bilivideo"))) {
            return true
        }
        return false
    }

    private fun isLocalNetworkHost(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1") return true
        if (host.startsWith("192.168.") || host.startsWith("10.")) return true
        if (host.startsWith("172.")) {
            val second = host.removePrefix("172.").substringBefore('.').toIntOrNull()
            if (second != null && second in 16..31) return true
        }
        return false
    }
}
