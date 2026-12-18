package com.hongcast.tv.ui

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.ui.PlayerView
import com.hongcast.tv.R
import com.hongcast.tv.dlna.PlaybackBridge
import com.hongcast.tv.player.CastMediaNetwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI

@OptIn(UnstableApi::class)
class CastPlayerActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var ivCastImage: ImageView
    private lateinit var layoutAudioInfo: LinearLayout
    private lateinit var tvAudioTitle: TextView
    private lateinit var layoutLoading: LinearLayout
    private lateinit var tvLoadingStatus: TextView
    private lateinit var layoutError: LinearLayout
    private lateinit var tvErrorDetail: TextView
    private lateinit var tvErrorHint: TextView
    private lateinit var tvOverlayTitle: TextView

    private var exoPlayer: ExoPlayer? = null
    private var dataSourceFactory: OkHttpDataSource.Factory? = null

    private var activeSessionId: Long = 0L
    private var currentRequest: PlaybackBridge.CastRequest? = null
    private var currentEffectiveUri: String = ""
    private var currentResolvedMime: String? = null
    private var currentMediaKind: CastMediaNetwork.MediaKind = CastMediaNetwork.MediaKind.VIDEO
    private var headerProfiles: List<CastMediaNetwork.HeaderProfile> = emptyList()
    private var activeProfileIndex: Int = 0
    private var triedHlsFallback: Boolean = false
    private var imageDisplayed: Boolean = false

    private var loadJob: Job? = null
    private var delayedStopFinishJob: Job? = null
    private var hideTitleJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_cast_player)

        playerView = findViewById(R.id.cinema_player_view)
        ivCastImage = findViewById(R.id.iv_cast_image)
        layoutAudioInfo = findViewById(R.id.layout_audio_info)
        tvAudioTitle = findViewById(R.id.tv_audio_title)
        layoutLoading = findViewById(R.id.layout_loading)
        tvLoadingStatus = findViewById(R.id.tv_loading_status)
        layoutError = findViewById(R.id.layout_error)
        tvErrorDetail = findViewById(R.id.tv_error_detail)
        tvErrorHint = findViewById(R.id.tv_error_hint)
        tvOverlayTitle = findViewById(R.id.tv_cast_title)

        initMedia3Player()
        handleCastIntent(intent)
        observeRemoteDlnaCommands()
        startProgressSyncLoop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCastIntent(intent)
    }

    private fun initMedia3Player() {
        val okHttpFactory = OkHttpDataSource.Factory(CastMediaNetwork.client)
        dataSourceFactory = okHttpFactory

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000,
                50_000,
                800,
                2_000
            )
            .build()

        // 硬件解码优先，遇长虹芯片不支持的音视频编码时自动回退至 Jellyfin FFmpeg 软解扩展
        val renderersFactory = DefaultRenderersFactory(this).apply {
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            setEnableDecoderFallback(true)
        }

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(this).setDataSourceFactory(okHttpFactory)
            )
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also { player ->
                playerView.player = player
                player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        when (playbackState) {
                            Player.STATE_BUFFERING -> {
                                if (!imageDisplayed && layoutError.visibility != View.VISIBLE) {
                                    showLoading("正在缓冲视频流...")
                                }
                            }
                            Player.STATE_READY -> {
                                hideLoading()
                                hideError()
                            }
                            Player.STATE_ENDED -> {
                                hideLoading()
                                val next = PlaybackBridge.consumeNextMedia(activeSessionId)
                                if (next != null) {
                                    startCastRequest(next)
                                    return
                                }
                                syncCurrentStateToBridge()
                                scheduleDelayedFinish()
                            }
                            else -> Unit
                        }
                        syncCurrentStateToBridge()
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying) {
                            hideLoading()
                            hideError()
                        }
                        syncCurrentStateToBridge()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        handlePlaybackError(error)
                    }
                })
            }
    }

    private fun handleCastIntent(intent: Intent?) {
        val sessionIdFromIntent = intent?.getLongExtra(EXTRA_SESSION_ID, 0L) ?: 0L
        val latest = PlaybackBridge.getCurrentCastRequest()

        val request = if (latest != null && (sessionIdFromIntent == 0L || latest.sessionId >= sessionIdFromIntent)) {
            latest
        } else {
            val uri = intent?.getStringExtra(EXTRA_MEDIA_URI) ?: return
            val title = intent.getStringExtra(EXTRA_MEDIA_TITLE) ?: "投屏媒体"
            val protocolInfo = intent.getStringExtra(EXTRA_PROTOCOL_INFO).orEmpty()
            val mimeHint = intent.getStringExtra(EXTRA_MIME_HINT)
            PlaybackBridge.CastRequest(
                sessionId = if (sessionIdFromIntent > 0L) sessionIdFromIntent else PlaybackBridge.snapshot.value.activeSessionId,
                mediaUri = uri,
                title = title,
                metaData = "",
                protocolInfo = protocolInfo,
                mimeTypeHint = mimeHint
            )
        }

        startCastRequest(request)
    }

    private fun startCastRequest(request: PlaybackBridge.CastRequest) {
        // 收到新投屏请求时，立即取消此前 Stop 触发的延迟退出
        delayedStopFinishJob?.cancel()
        loadJob?.cancel()

        activeSessionId = request.sessionId
        currentRequest = request
        currentEffectiveUri = request.mediaUri
        currentResolvedMime = request.mimeTypeHint
        currentMediaKind = CastMediaNetwork.MediaKind.VIDEO
        headerProfiles = CastMediaNetwork.buildHeaderProfiles(request.mediaUri, request.customHeaders)
        activeProfileIndex = 0
        triedHlsFallback = false
        imageDisplayed = false

        showTitleBanner(request.title)
        hideError()
        ivCastImage.visibility = View.GONE
        ivCastImage.setImageDrawable(null)
        layoutAudioInfo.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        showLoading("正在解析投屏地址...")

        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()

        val sessionForJob = request.sessionId
        loadJob = lifecycleScope.launch {
            val primaryProfile = headerProfiles.first()
            val probe = withContext(Dispatchers.IO) {
                CastMediaNetwork.probeMedia(
                    uri = request.mediaUri,
                    protocolInfo = request.protocolInfo,
                    mimeHint = request.mimeTypeHint,
                    profile = primaryProfile
                )
            }
            if (!isActive || activeSessionId != sessionForJob) return@launch

            currentEffectiveUri = probe.effectiveUri
            currentResolvedMime = probe.mimeType
            currentMediaKind = probe.mediaKind

            PlaybackBridge.addDebugEvent(
                "PROBE",
                "会话#$sessionForJob 探测完成: ${probe.mediaKind} / ${probe.mimeType ?: "auto"}",
                "note=${probe.probeNote}\neffectiveUri=${probe.effectiveUri}\nheader=${primaryProfile.summary()}"
            )
            PlaybackBridge.updateResolvedMediaInfo(
                sessionId = sessionForJob,
                mimeType = probe.mimeType ?: "auto(${probe.mediaKind})",
                headersSummary = primaryProfile.summary()
            )

            when (probe.mediaKind) {
                CastMediaNetwork.MediaKind.IMAGE -> loadImageMode(sessionForJob, probe.effectiveUri, primaryProfile)
                CastMediaNetwork.MediaKind.AUDIO -> {
                    tvAudioTitle.text = request.title
                    layoutAudioInfo.visibility = View.VISIBLE
                    prepareAndPlayCurrentProfile(sessionForJob)
                }
                CastMediaNetwork.MediaKind.VIDEO -> {
                    layoutAudioInfo.visibility = View.GONE
                    prepareAndPlayCurrentProfile(sessionForJob)
                }
            }
        }
    }

    private suspend fun loadImageMode(
        sessionId: Long,
        uri: String,
        profile: CastMediaNetwork.HeaderProfile
    ) {
        showLoading("正在加载投屏图片...")
        val bitmap = withContext(Dispatchers.IO) {
            CastMediaNetwork.fetchImageBitmap(uri, profile)
        }
        if (activeSessionId != sessionId) return

        hideLoading()
        if (bitmap != null) {
            imageDisplayed = true
            playerView.visibility = View.GONE
            layoutAudioInfo.visibility = View.GONE
            ivCastImage.setImageBitmap(bitmap)
            ivCastImage.visibility = View.VISIBLE
            PlaybackBridge.attachPlayerSession(sessionId)
            PlaybackBridge.updatePlaybackProgress(
                sessionId = sessionId,
                state = PlaybackBridge.State.PLAYING,
                positionMs = 0L,
                durationMs = 0L
            )
            PlaybackBridge.addDebugEvent("PLAYER", "图片投屏显示成功", "${bitmap.width}x${bitmap.height}")
        } else {
            showErrorOverlay(sessionId, "图片下载或解码失败", uri)
        }
    }

    private fun prepareAndPlayCurrentProfile(sessionId: Long) {
        if (activeSessionId != sessionId) return
        val player = exoPlayer ?: return
        val factory = dataSourceFactory ?: return
        val profile = headerProfiles.getOrNull(activeProfileIndex) ?: return

        applyHeaderProfile(factory, profile)
        PlaybackBridge.updateResolvedMediaInfo(
            sessionId = sessionId,
            mimeType = currentResolvedMime ?: "auto",
            headersSummary = profile.summary()
        )
        PlaybackBridge.addDebugEvent(
            "PLAYER",
            "开始加载会话#$sessionId [${profile.label}]",
            "URI=$currentEffectiveUri\nmime=${currentResolvedMime ?: "auto"}\n${profile.summary()}"
        )

        val itemBuilder = MediaItem.Builder().setUri(currentEffectiveUri)
        // 仅对自适应流/协议流显式指定 MIME，渐进式容器交给 Media3 自动嗅探，避免服务端错误 Content-Type 误导
        if (isAdaptiveOrProtocolMime(currentResolvedMime)) {
            itemBuilder.setMimeType(currentResolvedMime)
        }

        val (pendingSpeed, pendingSeekMs) = PlaybackBridge.attachPlayerSession(sessionId)
        showLoading("正在缓冲媒体流...")

        player.stop()
        player.setMediaItem(itemBuilder.build())
        if (pendingSpeed != null) {
            player.playbackParameters = PlaybackParameters(pendingSpeed)
        }
        if (pendingSeekMs != null && pendingSeekMs > 0L) {
            player.seekTo(pendingSeekMs)
        }
        player.prepare()
        player.playWhenReady = true
    }

    private fun applyHeaderProfile(
        factory: OkHttpDataSource.Factory,
        profile: CastMediaNetwork.HeaderProfile
    ) {
        factory.setUserAgent(profile.userAgent)
        val merged = LinkedHashMap<String, String>()
        merged["Accept"] = "*/*"
        merged.putAll(profile.headers)
        // 必须显式重建 map，覆盖上一会话残留的 Referer 等请求头
        factory.setDefaultRequestProperties(merged)
    }

    private fun handlePlaybackError(error: PlaybackException) {
        val cause = error.cause
        val httpCode = (cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        val errorName = error.errorCodeName
        val rootMsg = cause?.message ?: error.message ?: "未知错误"
        Log.e(TAG, "播放异常 [$errorName, HTTP=$httpCode]: $rootMsg", error)

        PlaybackBridge.addDebugEvent(
            "ERROR",
            "播放器异常 #$activeSessionId ($errorName${if (httpCode != null) " HTTP $httpCode" else ""})",
            "cause=${cause?.javaClass?.simpleName}: $rootMsg\nprofile=${headerProfiles.getOrNull(activeProfileIndex)?.summary()}\nURI=$currentEffectiveUri"
        )

        // 1. 遇到 HTTP 403/401/400 或 HTTP 拒绝时，自动切换下一个 Header 策略重试
        val isHttpRejection = httpCode in listOf(400, 401, 403, 404, 405, 451) ||
            (cause is HttpDataSource.HttpDataSourceException && activeProfileIndex == 0 && headerProfiles.size > 1)
        if (isHttpRejection && activeProfileIndex + 1 < headerProfiles.size) {
            activeProfileIndex++
            val nextProfile = headerProfiles[activeProfileIndex]
            showLoading("切换兼容请求头重试（${nextProfile.label}）...")
            prepareAndPlayCurrentProfile(activeSessionId)
            return
        }

        // 2. 无后缀动态流若按 Progressive 失败，兜底尝试一次 HLS（m3u8）模式
        val isUnrecognizedFormat = cause is UnrecognizedInputFormatException ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
        if (isUnrecognizedFormat && !triedHlsFallback && currentResolvedMime != MimeTypes.APPLICATION_M3U8) {
            triedHlsFallback = true
            currentResolvedMime = MimeTypes.APPLICATION_M3U8
            showLoading("尝试 HLS 流模式重试...")
            prepareAndPlayCurrentProfile(activeSessionId)
            return
        }

        // 3. 终态报错：清晰展示原因，并向手机端回报 ERROR_OCCURRED 避免手机死等
        val readable = buildString {
            if (httpCode != null) {
                append("视频源拒绝访问（HTTP $httpCode）")
            } else {
                append("播放异常（$errorName）")
            }
            append("\n")
            append(rootMsg.take(180))
        }
        showErrorOverlay(activeSessionId, readable, currentEffectiveUri)
    }

    private fun showErrorOverlay(sessionId: Long, message: String, uri: String) {
        hideLoading()
        val host = runCatching { URI(uri).host }.getOrNull() ?: "-"
        val snap = PlaybackBridge.snapshot.value
        val debugUrl = if (snap.localIpForTest.isNotBlank()) {
            "http://${snap.localIpForTest}:${snap.activeHttpPort}/debug"
        } else {
            "电视IP:${snap.activeHttpPort}/debug"
        }
        tvErrorDetail.text = "$message\n源域名：$host"
        tvErrorHint.text = "按遥控器返回键退出 · 手机浏览器访问 $debugUrl 查看完整抓包日志"
        layoutError.visibility = View.VISIBLE

        PlaybackBridge.updatePlaybackProgress(
            sessionId = sessionId,
            state = PlaybackBridge.State.STOPPED,
            positionMs = 0L,
            durationMs = 0L,
            transportStatus = "ERROR_OCCURRED",
            errorMessage = message
        )
    }

    private fun observeRemoteDlnaCommands() {
        lifecycleScope.launch {
            PlaybackBridge.commands.collect { cmd ->
                val player = exoPlayer ?: return@collect
                when (cmd) {
                    is PlaybackBridge.ControlCommand.Play -> {
                        delayedStopFinishJob?.cancel()
                        if (!imageDisplayed) {
                            player.playbackParameters = PlaybackParameters(cmd.speed)
                            if (player.playbackState == Player.STATE_IDLE && currentEffectiveUri.isNotBlank()) {
                                prepareAndPlayCurrentProfile(activeSessionId)
                            } else {
                                player.play()
                            }
                        }
                    }
                    PlaybackBridge.ControlCommand.Pause -> {
                        if (!imageDisplayed) player.pause()
                    }
                    PlaybackBridge.ControlCommand.Stop -> {
                        loadJob?.cancel()
                        imageDisplayed = false
                        ivCastImage.visibility = View.GONE
                        layoutAudioInfo.visibility = View.GONE
                        player.stop()
                        PlaybackBridge.updatePlaybackProgress(
                            sessionId = activeSessionId,
                            state = PlaybackBridge.State.STOPPED,
                            positionMs = 0L,
                            durationMs = 0L
                        )
                        // 延迟 1.8 秒退出：若手机紧接着发送 Stop -> SetAVTransportURI 切集/重投，可直接复用页面避免竞态！
                        scheduleDelayedFinish()
                    }
                    is PlaybackBridge.ControlCommand.Seek -> {
                        if (!imageDisplayed) {
                            player.seekTo(cmd.positionMs.coerceAtLeast(0L))
                        }
                    }
                    PlaybackBridge.ControlCommand.Next -> {
                        val next = PlaybackBridge.consumeNextMedia(activeSessionId)
                        if (next != null) {
                            startCastRequest(next)
                        }
                    }
                    PlaybackBridge.ControlCommand.Previous -> {
                        if (!imageDisplayed) player.seekTo(0L)
                    }
                }
            }
        }
    }

    private fun scheduleDelayedFinish() {
        delayedStopFinishJob?.cancel()
        val sessionAtStop = activeSessionId
        delayedStopFinishJob = lifecycleScope.launch {
            delay(1_800L)
            if (activeSessionId == sessionAtStop) {
                finish()
            }
        }
    }

    private fun startProgressSyncLoop() {
        lifecycleScope.launch {
            while (isActive) {
                syncCurrentStateToBridge()
                delay(1_000)
            }
        }
    }

    private fun syncCurrentStateToBridge() {
        if (activeSessionId == 0L) return
        if (imageDisplayed) {
            PlaybackBridge.updatePlaybackProgress(
                sessionId = activeSessionId,
                state = PlaybackBridge.State.PLAYING,
                positionMs = 0L,
                durationMs = 0L
            )
            return
        }
        val player = exoPlayer ?: return
        if (layoutError.visibility == View.VISIBLE) return

        val state = when {
            player.playbackState == Player.STATE_BUFFERING -> PlaybackBridge.State.BUFFERING
            player.playbackState == Player.STATE_IDLE ||
                player.playbackState == Player.STATE_ENDED -> PlaybackBridge.State.STOPPED
            player.isPlaying -> PlaybackBridge.State.PLAYING
            else -> PlaybackBridge.State.PAUSED
        }
        val duration = if (player.duration == C.TIME_UNSET) 0L else player.duration.coerceAtLeast(0L)
        PlaybackBridge.updatePlaybackProgress(
            sessionId = activeSessionId,
            state = state,
            positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = duration,
            speed = player.playbackParameters.speed
        )
    }

    private fun showTitleBanner(title: String) {
        tvOverlayTitle.text = title
        tvOverlayTitle.visibility = View.VISIBLE
        hideTitleJob?.cancel()
        hideTitleJob = lifecycleScope.launch {
            delay(4_000L)
            tvOverlayTitle.visibility = View.GONE
        }
    }

    private fun showLoading(text: String) {
        tvLoadingStatus.text = text
        layoutLoading.visibility = View.VISIBLE
    }

    private fun hideLoading() {
        layoutLoading.visibility = View.GONE
    }

    private fun hideError() {
        layoutError.visibility = View.GONE
    }

    private fun isAdaptiveOrProtocolMime(mime: String?): Boolean = when (mime) {
        MimeTypes.APPLICATION_M3U8,
        MimeTypes.APPLICATION_MPD,
        MimeTypes.APPLICATION_SS,
        MimeTypes.APPLICATION_RTSP -> true
        else -> false
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val player = exoPlayer
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (player != null && !imageDisplayed) {
                        if (player.isPlaying) player.pause() else player.play()
                        playerView.showController()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (player != null && !imageDisplayed) {
                        player.seekTo((player.currentPosition - 15_000L).coerceAtLeast(0L))
                        playerView.showController()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (player != null && !imageDisplayed) {
                        player.seekTo(player.currentPosition + 15_000L)
                        playerView.showController()
                        return true
                    }
                }
                KeyEvent.KEYCODE_BACK -> {
                    finish()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        loadJob?.cancel()
        delayedStopFinishJob?.cancel()
        hideTitleJob?.cancel()
        PlaybackBridge.detachPlayerSession(activeSessionId)
        exoPlayer?.release()
        exoPlayer = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "HongCastPlayer"
        const val EXTRA_SESSION_ID = "extra_session_id"
        const val EXTRA_MEDIA_URI = "extra_media_uri"
        const val EXTRA_MEDIA_TITLE = "extra_media_title"
        const val EXTRA_PROTOCOL_INFO = "extra_protocol_info"
        const val EXTRA_MIME_HINT = "extra_mime_hint"
    }
}
