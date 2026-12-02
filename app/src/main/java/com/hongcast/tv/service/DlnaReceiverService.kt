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
import com.hongcast.tv.dlna.DlnaHttpSoapServer
import com.hongcast.tv.dlna.DlnaSsdpResponder
import com.hongcast.tv.dlna.PlaybackBridge
import com.hongcast.tv.ui.CastPlayerActivity
import com.hongcast.tv.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

class DlnaReceiverService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var httpServer: DlnaHttpSoapServer? = null
    private var ssdpResponder: DlnaSsdpResponder? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        PlaybackBridge.attachContext(applicationContext)
        startForeground(NOTIFICATION_ID, buildPersistentNotification())
        acquireNetworkAndCpuLocks()
        startDlnaStack()
        observeIncomingCastRequests()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    private fun buildPersistentNotification(): Notification {
        val openHomeIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, HongCastApp.CHANNEL_DLNA_SERVICE)
            .setContentTitle("${BuildConfig.DEFAULT_DEVICE_NAME} · 投屏待命中")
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

    private fun startDlnaStack() {
        val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?: "changhong-tv"
        val udn = UUID.nameUUIDFromBytes("hongcast-$androidId".toByteArray()).toString()

        httpServer = DlnaHttpSoapServer(
            port = BuildConfig.DLNA_HTTP_PORT,
            udn = udn,
            friendlyName = BuildConfig.DEFAULT_DEVICE_NAME
        ).also { it.start(serviceScope) }

        ssdpResponder = DlnaSsdpResponder(
            udn = udn,
            httpPort = BuildConfig.DLNA_HTTP_PORT,
            ipProvider = { resolveLocalIpv4() }
        ).also { it.start(serviceScope) }

        PlaybackBridge.setServiceReady(true, BuildConfig.DEFAULT_DEVICE_NAME)
        Log.i(TAG, "纯 Kotlin DLNA DMR 服务已启动: ${BuildConfig.DEFAULT_DEVICE_NAME}")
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

    private fun resolveLocalIpv4(): String {
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress
                        if (!host.isNullOrBlank()) return host
                    }
                }
            }
        }
        return ""
    }

    override fun onDestroy() {
        isRunning = false
        PlaybackBridge.setServiceReady(false, BuildConfig.DEFAULT_DEVICE_NAME)
        ssdpResponder?.stop()
        httpServer?.stop()
        serviceScope.cancel()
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
