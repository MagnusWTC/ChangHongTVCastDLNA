package com.hongcast.tv.dlna

import org.jupnp.model.types.UnsignedIntegerFourBytes
import org.jupnp.support.avtransport.AbstractAVTransportService
import org.jupnp.support.model.DeviceCapabilities
import org.jupnp.support.model.MediaInfo
import org.jupnp.support.model.PositionInfo
import org.jupnp.support.model.StorageMedium
import org.jupnp.support.model.TransportAction
import org.jupnp.support.model.TransportInfo
import org.jupnp.support.model.TransportSettings
import org.jupnp.support.model.TransportState
import java.util.Locale

class HongCastAVTransportService : AbstractAVTransportService() {

    override fun setAVTransportURI(
        instanceId: UnsignedIntegerFourBytes,
        currentURI: String,
        currentURIMetaData: String?
    ) {
        val title = extractDidlTitle(currentURIMetaData) ?: "哔哩哔哩投屏视频"
        PlaybackBridge.dispatchNewMedia(currentURI, title, currentURIMetaData.orEmpty())
    }

    override fun setNextAVTransportURI(
        instanceId: UnsignedIntegerFourBytes,
        nextURI: String,
        nextURIMetaData: String?
    ) {
        // 预留分 P 自动连播扩展
    }

    override fun play(instanceId: UnsignedIntegerFourBytes, speed: String?) {
        val playbackSpeed = speed?.toFloatOrNull()?.coerceIn(0.5f, 2.0f) ?: 1.0f
        PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Play(playbackSpeed))
    }

    override fun pause(instanceId: UnsignedIntegerFourBytes) {
        PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Pause)
    }

    override fun stop(instanceId: UnsignedIntegerFourBytes) {
        PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Stop)
    }

    override fun seek(instanceId: UnsignedIntegerFourBytes, unit: String?, target: String?) {
        val ms = parseUpnpTimeToMs(target)
        PlaybackBridge.sendCommand(PlaybackBridge.ControlCommand.Seek(ms))
    }

    override fun getMediaInfo(instanceId: UnsignedIntegerFourBytes): MediaInfo {
        val snap = PlaybackBridge.snapshot.value
        return MediaInfo(
            snap.currentUri,
            snap.currentMetaData,
            UnsignedIntegerFourBytes(1),
            formatMsToUpnpTime(snap.durationMs),
            StorageMedium.NETWORK
        )
    }

    override fun getTransportInfo(instanceId: UnsignedIntegerFourBytes): TransportInfo {
        val snap = PlaybackBridge.snapshot.value
        val state = when (snap.state) {
            PlaybackBridge.State.PLAYING -> TransportState.PLAYING
            PlaybackBridge.State.PAUSED -> TransportState.PAUSED_PLAYBACK
            PlaybackBridge.State.BUFFERING -> TransportState.TRANSITIONING
            PlaybackBridge.State.STOPPED -> TransportState.STOPPED
        }
        return TransportInfo(state)
    }

    override fun getPositionInfo(instanceId: UnsignedIntegerFourBytes): PositionInfo {
        val snap = PlaybackBridge.snapshot.value
        return PositionInfo(
            1,
            formatMsToUpnpTime(snap.durationMs),
            snap.currentMetaData,
            snap.currentUri,
            formatMsToUpnpTime(snap.positionMs),
            formatMsToUpnpTime(snap.positionMs),
            Int.MAX_VALUE,
            Int.MAX_VALUE
        )
    }

    override fun getDeviceCapabilities(instanceId: UnsignedIntegerFourBytes): DeviceCapabilities {
        return DeviceCapabilities(arrayOf(StorageMedium.NETWORK))
    }

    override fun getTransportSettings(instanceId: UnsignedIntegerFourBytes): TransportSettings {
        return TransportSettings()
    }

    override fun next(instanceId: UnsignedIntegerFourBytes) = Unit
    override fun previous(instanceId: UnsignedIntegerFourBytes) = Unit
    override fun setPlayMode(instanceId: UnsignedIntegerFourBytes, newPlayMode: String?) = Unit
    override fun setRecordQualityMode(instanceId: UnsignedIntegerFourBytes, newRecordQualityMode: String?) = Unit
    override fun record(instanceId: UnsignedIntegerFourBytes) = Unit

    override fun getCurrentTransportActions(instanceId: UnsignedIntegerFourBytes): Array<TransportAction> {
        return arrayOf(
            TransportAction.Play,
            TransportAction.Pause,
            TransportAction.Stop,
            TransportAction.Seek
        )
    }

    private fun extractDidlTitle(metadata: String?): String? {
        if (metadata.isNullOrBlank()) return null
        val match = Regex("<dc:title>(.*?)</dc:title>").find(metadata)
        return match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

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
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }
}
