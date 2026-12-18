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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

object PlaybackBridge {

    enum class State { NO_MEDIA, STOPPED, BUFFERING, PLAYING, PAUSED }

    data class CastRequest(
        val sessionId: Long,
        val mediaUri: String,
        val title: String,
        val metaData: String,
        val protocolInfo: String = "",
        val mimeTypeHint: String? = null,
        val customHeaders: Map<String, String> = emptyMap()
    )

    data class DebugEvent(
        val time: String,
        val category: String,
        val summary: String,
        val detail: String = ""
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
        val activeSessionId: Long = 0L,
        val currentUri: String = "",
        val currentTitle: String = "",
        val currentMetaData: String = "",
        val currentProtocolInfo: String = "",
        val nextUri: String = "",
        val nextMetaData: String = "",
        val resolvedMimeType: String = "",
        val resolvedHeadersSummary: String = "",
        val state: State = State.NO_MEDIA,
        val transportStatus: String = "OK",
        val currentSpeed: Float = 1.0f,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val lastPlayerError: String = "",
        val genaSubscriberCount: Int = 0
    )

    sealed interface ControlCommand {
        data class Play(val speed: Float = 1.0f) : ControlCommand
        data object Pause : ControlCommand
        data object Stop : ControlCommand
        data class Seek(val positionMs: Long) : ControlCommand
        data object Next : ControlCommand
        data object Previous : ControlCommand
    }

    private const val PREFS_BOOT = "hongcast_boot_prefs"
    private const val KEY_LAST_BOOT = "last_boot_summary"
    private const val MAX_DEBUG_EVENTS = 80

    private var appContext: Context? = null
    private var lastVolumeBeforeMute: Int = 50

    private val sessionCounter = AtomicLong(0L)
    private val stateLock = Any()
    private var attachedPlayerSessionId: Long = 0L
    private var pendingPlaySpeed: Float? = null
    private var pendingSeekMs: Long? = null
    private var pendingNextMedia: CastRequest? = null

    private val debugLock = Any()
    private val debugEvents = ArrayDeque<DebugEvent>(MAX_DEBUG_EVENTS)

    @Volatile
    var onStateChangedListener: ((service: String) -> Unit)? = null

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    private val _castRequests = MutableSharedFlow<CastRequest>(extraBufferCapacity = 8)
    val castRequests: SharedFlow<CastRequest> = _castRequests.asSharedFlow()

    private val _commands = MutableSharedFlow<ControlCommand>(extraBufferCapacity = 32)
    val commands: SharedFlow<ControlCommand> = _commands.asSharedFlow()

    private fun nowShortTime(): String {
        return SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
    }

    private fun nowDetailTime(): String {
        return SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
    }

    fun addDebugEvent(category: String, summary: String, detail: String = "") {
        val evt = DebugEvent(
            time = nowDetailTime(),
            category = category,
            summary = summary,
            detail = detail.take(2048)
        )
        synchronized(debugLock) {
            if (debugEvents.size >= MAX_DEBUG_EVENTS) {
                debugEvents.removeFirst()
            }
            debugEvents.addLast(evt)
        }
    }

    fun getDebugEvents(): List<DebugEvent> = synchronized(debugLock) {
        debugEvents.toList().asReversed()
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

    fun updateGenaSubscriberCount(count: Int) {
        _snapshot.update { it.copy(genaSubscriberCount = count) }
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

    fun dispatchNewMedia(
        uri: String,
        title: String,
        metaData: String,
        protocolInfo: String = "",
        mimeTypeHint: String? = null,
        customHeaders: Map<String, String> = emptyMap()
    ): Long {
        val sessionId = sessionCounter.incrementAndGet()
        synchronized(stateLock) {
            pendingPlaySpeed = null
            pendingSeekMs = null
            pendingNextMedia = null
        }

        _snapshot.update {
            it.copy(
                activeSessionId = sessionId,
                currentUri = uri,
                currentTitle = title,
                currentMetaData = metaData,
                currentProtocolInfo = protocolInfo,
                nextUri = "",
                nextMetaData = "",
                resolvedMimeType = mimeTypeHint.orEmpty(),
                resolvedHeadersSummary = "",
                state = State.BUFFERING,
                transportStatus = "OK",
                currentSpeed = 1.0f,
                positionMs = 0L,
                durationMs = 0L,
                lastPlayerError = ""
            )
        }

        val request = CastRequest(
            sessionId = sessionId,
            mediaUri = uri,
            title = title,
            metaData = metaData,
            protocolInfo = protocolInfo,
            mimeTypeHint = mimeTypeHint,
            customHeaders = customHeaders
        )
        addDebugEvent(
            "SOAP",
            "SetAVTransportURI #$sessionId ($title)",
            "URI=$uri\nprotocolInfo=$protocolInfo\nmimeHint=${mimeTypeHint ?: "-"}"
        )
        _castRequests.tryEmit(request)
        onStateChangedListener?.invoke("AVTransport")
        return sessionId
    }

    fun setNextMedia(
        uri: String,
        title: String,
        metaData: String,
        protocolInfo: String = "",
        mimeTypeHint: String? = null,
        customHeaders: Map<String, String> = emptyMap()
    ) {
        synchronized(stateLock) {
            pendingNextMedia = if (uri.isBlank()) {
                null
            } else {
                CastRequest(
                    sessionId = 0L,
                    mediaUri = uri,
                    title = title,
                    metaData = metaData,
                    protocolInfo = protocolInfo,
                    mimeTypeHint = mimeTypeHint,
                    customHeaders = customHeaders
                )
            }
        }
        _snapshot.update {
            it.copy(
                nextUri = uri,
                nextMetaData = metaData
            )
        }
        addDebugEvent("SOAP", "SetNextAVTransportURI ($title)", "URI=$uri")
        onStateChangedListener?.invoke("AVTransport")
    }

    fun consumeNextMedia(currentSessionId: Long): CastRequest? {
        val next = synchronized(stateLock) {
            if (currentSessionId != _snapshot.value.activeSessionId) return null
            val item = pendingNextMedia
            pendingNextMedia = null
            item
        } ?: return null

        val newSessionId = sessionCounter.incrementAndGet()
        _snapshot.update {
            it.copy(
                activeSessionId = newSessionId,
                currentUri = next.mediaUri,
                currentTitle = next.title,
                currentMetaData = next.metaData,
                currentProtocolInfo = next.protocolInfo,
                nextUri = "",
                nextMetaData = "",
                resolvedMimeType = next.mimeTypeHint.orEmpty(),
                state = State.BUFFERING,
                transportStatus = "OK",
                positionMs = 0L,
                durationMs = 0L,
                lastPlayerError = ""
            )
        }
        onStateChangedListener?.invoke("AVTransport")
        return next.copy(sessionId = newSessionId)
    }

    fun getCurrentCastRequest(): CastRequest? {
        val snap = _snapshot.value
        if (snap.activeSessionId == 0L || snap.currentUri.isBlank()) return null
        return CastRequest(
            sessionId = snap.activeSessionId,
            mediaUri = snap.currentUri,
            title = snap.currentTitle,
            metaData = snap.currentMetaData,
            protocolInfo = snap.currentProtocolInfo,
            mimeTypeHint = snap.resolvedMimeType.takeIf { it.isNotBlank() }
        )
    }

    fun attachPlayerSession(sessionId: Long): Pair<Float?, Long?> {
        synchronized(stateLock) {
            attachedPlayerSessionId = sessionId
            val speed = pendingPlaySpeed
            val seek = pendingSeekMs
            pendingPlaySpeed = null
            pendingSeekMs = null
            return speed to seek
        }
    }

    fun detachPlayerSession(sessionId: Long) {
        val shouldMarkStopped = synchronized(stateLock) {
            if (attachedPlayerSessionId == sessionId) {
                attachedPlayerSessionId = 0L
            }
            sessionId == _snapshot.value.activeSessionId
        }
        if (shouldMarkStopped) {
            val prev = _snapshot.value
            if (prev.state != State.STOPPED && prev.state != State.NO_MEDIA) {
                _snapshot.update {
                    if (it.activeSessionId == sessionId) {
                        it.copy(state = State.STOPPED, positionMs = 0L)
                    } else {
                        it
                    }
                }
                onStateChangedListener?.invoke("AVTransport")
            }
        }
    }

    fun sendCommand(command: ControlCommand) {
        val activeId = _snapshot.value.activeSessionId
        synchronized(stateLock) {
            val playerReady = attachedPlayerSessionId == activeId && activeId != 0L
            if (!playerReady) {
                when (command) {
                    is ControlCommand.Play -> pendingPlaySpeed = command.speed
                    is ControlCommand.Seek -> pendingSeekMs = command.positionMs
                    ControlCommand.Stop -> {
                        pendingPlaySpeed = null
                        pendingSeekMs = null
                    }
                    else -> Unit
                }
            }
        }

        if (command == ControlCommand.Stop) {
            val prev = _snapshot.value
            val hadAttached = synchronized(stateLock) { attachedPlayerSessionId != 0L }
            if (!hadAttached && prev.state != State.STOPPED && prev.state != State.NO_MEDIA) {
                _snapshot.update { it.copy(state = State.STOPPED, positionMs = 0L) }
                onStateChangedListener?.invoke("AVTransport")
            }
        }

        _commands.tryEmit(command)
    }

    fun updateResolvedMediaInfo(sessionId: Long, mimeType: String, headersSummary: String) {
        _snapshot.update {
            if (it.activeSessionId == sessionId) {
                it.copy(
                    resolvedMimeType = mimeType,
                    resolvedHeadersSummary = headersSummary
                )
            } else {
                it
            }
        }
    }

    fun updatePlaybackProgress(
        sessionId: Long,
        state: State,
        positionMs: Long,
        durationMs: Long,
        speed: Float = 1.0f,
        transportStatus: String = "OK",
        errorMessage: String? = null
    ) {
        val prev = _snapshot.value
        if (sessionId != prev.activeSessionId) return

        val clampedPos = positionMs.coerceAtLeast(0L)
        val clampedDur = durationMs.coerceAtLeast(0L)
        val stateChanged = prev.state != state ||
            prev.transportStatus != transportStatus ||
            (prev.durationMs == 0L && clampedDur > 0L)

        _snapshot.update {
            if (it.activeSessionId != sessionId) {
                it
            } else {
                it.copy(
                    state = state,
                    transportStatus = transportStatus,
                    currentSpeed = speed,
                    positionMs = clampedPos,
                    durationMs = clampedDur,
                    lastPlayerError = errorMessage ?: if (transportStatus == "OK") "" else it.lastPlayerError
                )
            }
        }

        if (stateChanged) {
            onStateChangedListener?.invoke("AVTransport")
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
        onStateChangedListener?.invoke("RenderingControl")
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
