package com.hongcast.tv.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.hongcast.tv.BuildConfig
import com.hongcast.tv.HongCastApp
import com.hongcast.tv.dlna.HongCastAVTransportService
import com.hongcast.tv.dlna.HongCastRenderingControlService
import com.hongcast.tv.dlna.PlaybackBridge
import com.hongcast.tv.ui.CastPlayerActivity
import com.hongcast.tv.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.jupnp.UpnpService
import org.jupnp.UpnpServiceImpl
import org.jupnp.android.AndroidUpnpServiceConfiguration
import org.jupnp.binding.annotations.AnnotationLocalServiceBinder
import org.jupnp.model.DefaultServiceManager
import org.jupnp.model.meta.DeviceDetails
import org.jupnp.model.meta.DeviceIdentity
import org.jupnp.model.meta.LocalDevice
import org.jupnp.model.meta.LocalService
import org.jupnp.model.meta.ManufacturerDetails
import org.jupnp.model.meta.ModelDetails
import org.jupnp.model.types.UDADeviceType
import org.jupnp.model.types.UDN
import java.util.UUID

class DlnaReceiverService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var upnpService: UpnpService? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        PlaybackBridge.attachContext(applicationContext)
        startForeground(NOTIFICATION_ID, buildPersistentNotification())
        acquireNetworkAndCpuLocks()
        registerMediaRendererAsync()
        observeIncomingCastRequests()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // START_STICKY：若系统内存紧张终止服务，空闲后尽量重建
        return START_STICKY
    }

    private fun buildPersistentNotification(): Notification {
        val openHomeIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, HongCastApp.CHANNEL_DLNA_SERVICE)
            .setContentTitle("长虹客厅影院 · 投屏待命中")
            .setContentText("已开启 DLNA 局域网广播，可在 iPhone 哔哩哔哩中直接投屏")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(openHomeIntent)
            .build()
    }

    private fun acquireNetworkAndCpuLocks() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicastLock = wifi?.createMulticastLock("HongCastSSDP")?.apply {
            setReferenceCounted(false)
            acquire()
        }

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HongCast::DlnaKeepAlive")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun registerMediaRendererAsync() {
        serviceScope.launch {
            runCatching {
                val config = object : AndroidUpnpServiceConfiguration() {
                    override fun getRegistryMaintenanceIntervalMillis(): Int = 3000
                }
                val service = UpnpServiceImpl(config)
                service.startup()
                service.registry.addDevice(createLocalMediaRendererDevice())
                upnpService = service
                PlaybackBridge.setServiceReady(true, BuildConfig.DEFAULT_DEVICE_NAME)
                Log.i(TAG, "DLNA MediaRenderer 广播已上线: ${BuildConfig.DEFAULT_DEVICE_NAME}")
            }.onFailure {
                Log.e(TAG, "启动 jUPnP 服务失败", it)
                PlaybackBridge.setServiceReady(false, BuildConfig.DEFAULT_DEVICE_NAME)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun createLocalMediaRendererDevice(): LocalDevice {
        val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?: "changhong-tv"
        val stableUuid = UUID.nameUUIDFromBytes("hongcast-$androidId".toByteArray())
        val identity = DeviceIdentity(UDN(stableUuid))
        val type = UDADeviceType("MediaRenderer", 1)

        val details = DeviceDetails(
            BuildConfig.DEFAULT_DEVICE_NAME,
            ManufacturerDetails("Changhong HongCast"),
            ModelDetails("HongCast Android9 DMR", "iOS Bilibili Ultra-Fast DLNA Receiver", "1.0")
        )

        val avTransportService = AnnotationLocalServiceBinder()
            .read(HongCastAVTransportService::class.java) as LocalService<HongCastAVTransportService>
        avTransportService.manager = DefaultServiceManager(
            avTransportService,
            HongCastAVTransportService::class.java
        )

        val renderingControlService = AnnotationLocalServiceBinder()
            .read(HongCastRenderingControlService::class.java) as LocalService<HongCastRenderingControlService>
        renderingControlService.manager = DefaultServiceManager(
            renderingControlService,
            HongCastRenderingControlService::class.java
        )

        return LocalDevice(
            identity,
            type,
            details,
            arrayOf(avTransportService, renderingControlService)
        )
    }

    private fun observeIncomingCastRequests() {
        serviceScope.launch {
            PlaybackBridge.castRequests.collect { request ->
                // targetSdk = 28 在 Android 9 上允许从后台服务直接无缝拉起全屏播放页
                val intent = Intent(applicationContext, CastPlayerActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(CastPlayerActivity.EXTRA_MEDIA_URI, request.mediaUri)
                    putExtra(CastPlayerActivity.EXTRA_MEDIA_TITLE, request.title)
                }
                startActivity(intent)
            }
        }
    }

    override fun onDestroy() {
        isRunning = false
        PlaybackBridge.setServiceReady(false, BuildConfig.DEFAULT_DEVICE_NAME)
        serviceScope.cancel()
        runCatching { upnpService?.shutdown() }
        if (multicastLock?.isHeld == true) multicastLock?.release()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        const val EXTRA_TRIGGER_SOURCE = "extra_trigger_source"
        private const val NOTIFICATION_ID = 1009
        private const val TAG = "HongCastDlnaService"
    }
}
