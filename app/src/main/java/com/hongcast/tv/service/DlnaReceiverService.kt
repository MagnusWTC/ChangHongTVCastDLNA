package com.hongcast.tv.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
import java.util.UUID

class DlnaReceiverService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var httpServer: DlnaHttpSoapServer? = null
    private var ssdpResponder: DlnaSsdpResponder? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var screenWakeReceiver: BroadcastReceiver? = null
    private var initialTriggerRecorded = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        PlaybackBridge.attachContext(applicationContext)
        startForeground(NOTIFICATION_ID, buildPersistentNotification())
        acquireNetworkAndCpuLocks()
        registerNetworkAndWakeObservers()
        startDlnaStack()
        observeIncomingCastRequests()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val trigger = intent?.getStringExtra(EXTRA_TRIGGER_SOURCE) ?: "system_sticky_restart"
        if (!initialTriggerRecorded) {
            initialTriggerRecorded = true
            PlaybackBridge.recordServiceStarted(trigger)
        }
        if (intent?.action == ACTION_REANNOUNCE) {
            ensureMulticastLockHeld()
            ssdpResponder?.triggerImmediateAnnounce(serviceScope)
        }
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
        runCatching {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("HongCastSSDP")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Log.w(TAG, "获取 MulticastLock 失败（稍后重试）", it) }

        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HongCast::DlnaKeepAlive")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Log.w(TAG, "获取 WakeLock 失败", it) }
    }

    private fun ensureMulticastLockHeld() {
        runCatching {
            if (multicastLock == null) {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifi?.createMulticastLock("HongCastSSDP")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld != true) {
                multicastLock?.acquire()
            }
        }
    }

    private fun registerNetworkAndWakeObservers() {
        // 1. 监听 Wi-Fi / 有线网就绪与 IP 变更（开机慢连 Wi-Fi 或 STR 唤醒后自动补加入组播）
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            connectivityManager = cm
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    ensureMulticastLockHeld()
                    ssdpResponder?.onNetworkChanged(serviceScope, "network_available")
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    ensureMulticastLockHeld()
                    ssdpResponder?.onNetworkChanged(serviceScope, "link_properties_changed")
                }
            }
            cm?.registerNetworkCallback(request, callback)
            networkCallback = callback
        }.onFailure { Log.w(TAG, "注册 NetworkCallback 失败", it) }

        // 2. 监听长虹 STR 待机唤醒（假关机按遥控器开机键不会发 BOOT_COMPLETED，只会发 SCREEN_ON）
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val act = intent?.action ?: return
                    ensureMulticastLockHeld()
                    ssdpResponder?.onNetworkChanged(serviceScope, act.substringAfterLast('.'))
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            registerReceiver(receiver, filter)
            screenWakeReceiver = receiver
        }.onFailure { Log.w(TAG, "注册亮屏唤醒监听失败", it) }
    }

    private fun startDlnaStack() {
        val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?: "changhong-tv"
        val udn = UUID.nameUUIDFromBytes("hongcast-$androidId".toByteArray()).toString()

        serviceScope.launch(Dispatchers.IO) {
            val server = DlnaHttpSoapServer(
                preferredPort = BuildConfig.DLNA_HTTP_PORT,
                udn = udn,
                friendlyName = BuildConfig.DEFAULT_DEVICE_NAME
            )
            val exclusivePort = server.bindExclusivePortAndStart(serviceScope)
            httpServer = server

            ssdpResponder = DlnaSsdpResponder(
                context = applicationContext,
                udn = udn,
                httpPort = exclusivePort
            ).also { it.start(serviceScope) }

            PlaybackBridge.setServiceReady(true, BuildConfig.DEFAULT_DEVICE_NAME)
            Log.i(TAG, "纯 Kotlin DLNA DMR 服务已启动: ${BuildConfig.DEFAULT_DEVICE_NAME} (HTTP 独占端口 $exclusivePort)")
        }
    }

    private fun observeIncomingCastRequests() {
        serviceScope.launch {
            PlaybackBridge.castRequests.collect { request ->
                // targetSdk = 28 在 Android 9 上允许从后台服务直接无缝拉起全屏播放页
                val intent = Intent(applicationContext, CastPlayerActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(CastPlayerActivity.EXTRA_SESSION_ID, request.sessionId)
                    putExtra(CastPlayerActivity.EXTRA_MEDIA_URI, request.mediaUri)
                    putExtra(CastPlayerActivity.EXTRA_MEDIA_TITLE, request.title)
                    putExtra(CastPlayerActivity.EXTRA_PROTOCOL_INFO, request.protocolInfo)
                    putExtra(CastPlayerActivity.EXTRA_MIME_HINT, request.mimeTypeHint)
                }
                startActivity(intent)
            }
        }
    }

    override fun onDestroy() {
        isRunning = false
        PlaybackBridge.setServiceReady(false, BuildConfig.DEFAULT_DEVICE_NAME)
        runCatching { networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) } }
        runCatching { screenWakeReceiver?.let { unregisterReceiver(it) } }
        ssdpResponder?.stop()
        httpServer?.stop()
        serviceScope.cancel()
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        const val EXTRA_TRIGGER_SOURCE = "extra_trigger_source"
        const val ACTION_REANNOUNCE = "action_reannounce_ssdp"
        private const val NOTIFICATION_ID = 1009
        private const val TAG = "HongCastDlnaService"
    }
}
