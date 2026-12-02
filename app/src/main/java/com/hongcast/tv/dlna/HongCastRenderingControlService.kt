package com.hongcast.tv.dlna

import org.jupnp.model.types.UnsignedIntegerFourBytes
import org.jupnp.model.types.UnsignedIntegerTwoBytes
import org.jupnp.support.model.Channel
import org.jupnp.support.renderingcontrol.AbstractAudioRenderingControl

class HongCastRenderingControlService : AbstractAudioRenderingControl() {

    override fun getMute(instanceId: UnsignedIntegerFourBytes, channelName: String?): Boolean {
        return PlaybackBridge.getSystemVolumePercent() == 0
    }

    override fun setMute(
        instanceId: UnsignedIntegerFourBytes,
        channelName: String?,
        desiredMute: Boolean
    ) {
        PlaybackBridge.setSystemMute(desiredMute)
    }

    override fun getVolume(
        instanceId: UnsignedIntegerFourBytes,
        channelName: String?
    ): UnsignedIntegerTwoBytes {
        return UnsignedIntegerTwoBytes(PlaybackBridge.getSystemVolumePercent().toLong())
    }

    override fun setVolume(
        instanceId: UnsignedIntegerFourBytes,
        channelName: String?,
        desiredVolume: UnsignedIntegerTwoBytes
    ) {
        PlaybackBridge.setSystemVolumePercent(desiredVolume.value.toInt())
    }

    override fun getCurrentChannels(): Array<Channel> = arrayOf(Channel.Master)
}
