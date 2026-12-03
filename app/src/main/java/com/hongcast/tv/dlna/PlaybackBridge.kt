package com.hongcast.tv.dlna

import android.content.Context
import android.media.AudioManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

object PlaybackBridge {

    enum class State { STOPPED, BUFFERING, PLAYING, PAUSED }

    data class CastRequest(
        val mediaUri: String,
        val title: String,
        val metaData: String
    )

    data class Snapshot(
        val serviceReady: Boolean = false,
        val deviceName: String = "",
        val serviceStartSource: String = "未记录",
        val serviceStartTime: String = "",
        val lastBootBroadcastSummary: String = "暂无开机广播记录",
        val ssdpStatus: String = "正在初始化 SSDP 组播...",
        val boundSummary: String = "检测局域网网卡中...",
        val localIpForTest: String = "",
        val activeHttpPort: Int = 59152,
        val notifySentCount: Int = 0,
        val mSearchCount: Int = 0,
        val selfSearchCount: Int = 0,
        val replySentCount: Int = 0,
        val lastReplyStatus: String = "待回包",
        val lastSearcherIp: String = "",
        val lastSearcherPort: Int = 0,
        val lastSearchSt: String = "",
        val seenSearchTargets: List<String> = emptyList(),
        val peerDlnaSummary: String = "同网其他DLNA探测中...",
        val httpRequestCount: Int = 0,
        val lastHttpPath: String = "",
        val currentUri: String = "",
        val currentTitle: String = "",
        val currentMetaData: String = "",
        val state: State = State.STOPPED,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L
    )

    sealed interface ControlCommand {
        data class Play(val speed: Float = 1.0f) : ControlCommand
        data object Pause : ControlCommand
        data object Stop : ControlCommand
        data class Seek(val positionMs: Long) : ControlCommand
    }

    private const val PREFS_BOOT = "hongcast_boot_prefs"
    private const val KEY_LAST_BOOT = "last_boot_summary"

    private var appContext: Context? = null
    private var lastVolumeBeforeMute: Int = 50

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    private val _castRequests = MutableSharedFlow<CastRequest>(extraBufferCapacity = 4)
    val castRequests: SharedFlow<CastRequest> = _castRequests.asSharedFlow()

    private val _commands = MutableSharedFlow<ControlCommand>(extraBufferCapacity = 16)
    val commands: SharedFlow<ControlCommand> = _commands.asSharedFlow()

    private fun nowShortTime(): String {
        return SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
    }

    fun attachContext(context: Context) {
        val app = context.applicationContext
        appContext = app
        val saved = runCatching {
            app.getSharedPreferences(PREFS_BOOT, Context.MODE_PRIVATE)
                .getString(KEY_LAST_BOOT, null)
        }.getOrNull()
        if (!saved.isNullOrBlank()) {
            _snapshot.update { it.copy(lastBootBroadcastSummary = saved) }
        }
    }

    fun recordBootBroadcast(context: Context, source: String) {
        val summary = "$source @ ${nowShortTime()}"
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_BOOT, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_BOOT, summary)
                .apply()
        }
        _snapshot.update { it.copy(lastBootBroadcastSummary = summary) }
    }

    fun recordServiceStarted(source: String) {
        _snapshot.update {
            it.copy(
                serviceStartSource = source,
                serviceStartTime = nowShortTime()
            )
        }
    }

    fun setServiceReady(ready: Boolean, deviceName: String) {
        _snapshot.update { it.copy(serviceReady = ready, deviceName = deviceName) }
    }

    fun updateNetworkDiagnostics(
        ssdpStatus: String? = null,
        boundSummary: String? = null,
        localIpForTest: String? = null
    ) {
        _snapshot.update {
            it.copy(
                ssdpStatus = ssdpStatus ?: it.ssdpStatus,
                boundSummary = boundSummary ?: it.boundSummary,
                localIpForTest = localIpForTest ?: it.localIpForTest
            )
        }
    }

    fun updateActiveHttpPort(port: Int) {
        _snapshot.update { it.copy(activeHttpPort = port) }
    }

    fun recordNotifySent() {
        _snapshot.update { it.copy(notifySentCount = it.notifySentCount + 1) }
    }

    fun recordSelfSearch() {
        _snapshot.update { it.copy(selfSearchCount = it.selfSearchCount + 1) }
    }

    fun recordExternalMSearch(remoteIp: String, remotePort: Int, st: String) {
        _snapshot.update {
            val nextTargets = if (st in it.seenSearchTargets || it.seenSearchTargets.size >= 6) {
                it.seenSearchTargets
            } else {
                it.seenSearchTargets + st
            }
            it.copy(
                mSearchCount = it.mSearchCount + 1,
                lastSearcherIp = remoteIp,
                lastSearcherPort = remotePort,
                lastSearchSt = st,
                seenSearchTargets = nextTargets
            )
        }
    }

    fun updatePeerDlnaSummary(summary: String) {
        _snapshot.update { it.copy(peerDlnaSummary = summary) }
    }

    fun recordReplyOutcome(success: Boolean, status: String) {
        _snapshot.update {
            it.copy(
                replySentCount = if (success) it.replySentCount + 1 else it.replySentCount,
                lastReplyStatus = status
            )
        }
    }

    fun recordHttpRequest(endpoint: String) {
        _snapshot.update {
            it.copy(
                httpRequestCount = it.httpRequestCount + 1,
                lastHttpPath = endpoint
            )
        }
    }

    fun dispatchNewMedia(uri: String, title: String, metaData: String) {
        _snapshot.update {
            it.copy(
                currentUri = uri,
                currentTitle = title,
                currentMetaData = metaData,
                state = State.BUFFERING,
                positionMs = 0L
            )
        }
        _castRequests.tryEmit(CastRequest(uri, title, metaData))
    }

    fun sendCommand(command: ControlCommand) {
        _commands.tryEmit(command)
    }

    fun updatePlaybackProgress(state: State, positionMs: Long, durationMs: Long) {
        _snapshot.update {
            it.copy(
                state = state,
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L)
            )
        }
    }

    fun getSystemVolumePercent(): Int {
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 50
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return ((cur.toFloat() / max.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
    }

    fun setSystemVolumePercent(percent: Int) {
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val clamped = percent.coerceIn(0, 100)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = ((clamped / 100f) * max).roundToInt()
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
    }

    fun setSystemMute(mute: Boolean) {
        if (mute) {
            val current = getSystemVolumePercent()
            if (current > 0) lastVolumeBeforeMute = current
            setSystemVolumePercent(0)
        } else {
            setSystemVolumePercent(lastVolumeBeforeMute.coerceAtLeast(20))
        }
    }
}
