package com.hongcast.tv.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.hongcast.tv.BuildConfig
import com.hongcast.tv.R
import com.hongcast.tv.dlna.PlaybackBridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
class CastPlayerActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var tvOverlayTitle: TextView
    private var exoPlayer: ExoPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_cast_player)

        playerView = findViewById(R.id.cinema_player_view)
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
        // 1. B 站 CDN 兼容请求头（解决部分清晰度 403 拒播）
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(12_000)

        if (BuildConfig.BILI_HEADER_COMPAT) {
            httpFactory.setUserAgent("Bilibili Freedoooooom/MarkII")
            httpFactory.setDefaultRequestProperties(
                mapOf("Referer" to "https://www.bilibili.com/")
            )
        }

        // 2. 秒级起播低延迟缓冲策略（600ms 即出画面）
        val fastStartLoadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000, // minBufferMs
                45_000, // maxBufferMs
                600,    // bufferForPlaybackMs（秒级起播核心）
                1_500   // bufferForPlaybackAfterRebufferMs
            )
            .build()

        // 3. Android TV 硬件 MediaCodec 解码优先
        val renderersFactory = DefaultRenderersFactory(this).apply {
            setExtensionRendererMode(
                if (BuildConfig.PREFER_HW_DECODER) {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                } else {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                }
            )
            setEnableDecoderFallback(true)
        }

        exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(fastStartLoadControl)
            .build()
            .also { player ->
                playerView.player = player
                player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        syncCurrentStateToBridge()
                        if (playbackState == Player.STATE_ENDED) {
                            finish()
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        syncCurrentStateToBridge()
                    }
                })
            }
    }

    private fun handleCastIntent(intent: Intent?) {
        val uri = intent?.getStringExtra(EXTRA_MEDIA_URI) ?: return
        val title = intent.getStringExtra(EXTRA_MEDIA_TITLE) ?: "哔哩哔哩投屏"
        tvOverlayTitle.text = title
        tvOverlayTitle.visibility = View.VISIBLE

        exoPlayer?.apply {
            setMediaItem(MediaItem.fromUri(uri))
            prepare()
            playWhenReady = true
        }

        // 标题浮层 4 秒后自动淡出，保持纯粹影院观感
        tvOverlayTitle.postDelayed({
            tvOverlayTitle.visibility = View.GONE
        }, 4_000)
    }

    private fun observeRemoteDlnaCommands() {
        lifecycleScope.launch {
            PlaybackBridge.commands.collect { cmd ->
                val player = exoPlayer ?: return@collect
                when (cmd) {
                    is PlaybackBridge.ControlCommand.Play -> {
                        player.playbackParameters = PlaybackParameters(cmd.speed)
                        player.play()
                    }
                    PlaybackBridge.ControlCommand.Pause -> player.pause()
                    PlaybackBridge.ControlCommand.Stop -> {
                        player.stop()
                        finish()
                    }
                    is PlaybackBridge.ControlCommand.Seek -> {
                        player.seekTo(cmd.positionMs)
                    }
                }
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
        val player = exoPlayer ?: return
        val state = when {
            player.playbackState == Player.STATE_BUFFERING -> PlaybackBridge.State.BUFFERING
            player.playbackState == Player.STATE_IDLE ||
                player.playbackState == Player.STATE_ENDED -> PlaybackBridge.State.STOPPED
            player.isPlaying -> PlaybackBridge.State.PLAYING
            else -> PlaybackBridge.State.PAUSED
        }
        PlaybackBridge.updatePlaybackProgress(
            state = state,
            positionMs = player.currentPosition,
            durationMs = player.duration.coerceAtLeast(0L)
        )
    }

    // 长虹遥控器方向键快捷键支持
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val player = exoPlayer
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (player != null) {
                        if (player.isPlaying) player.pause() else player.play()
                        playerView.showController()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    player?.seekTo((player.currentPosition - 15_000L).coerceAtLeast(0L))
                    playerView.showController()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    player?.seekTo(player.currentPosition + 15_000L)
                    playerView.showController()
                    return true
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
        PlaybackBridge.updatePlaybackProgress(PlaybackBridge.State.STOPPED, 0L, 0L)
        exoPlayer?.release()
        exoPlayer = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_MEDIA_URI = "extra_media_uri"
        const val EXTRA_MEDIA_TITLE = "extra_media_title"
    }
}
