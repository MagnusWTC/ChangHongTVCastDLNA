package com.hongcast.tv

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.hongcast.tv.service.KeepAliveWorker
import java.util.concurrent.TimeUnit

class HongCastApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        if (BuildConfig.ENABLE_WORK_KEEP_ALIVE) {
            scheduleKeepAliveWatchdog()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_DLNA_SERVICE,
                "虹影投屏后台接收服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持局域网 DLNA 广播在线，确保 iPhone 哔哩哔哩秒级发现长虹电视"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun scheduleKeepAliveWatchdog() {
        val request = PeriodicWorkRequestBuilder<KeepAliveWorker>(
            15, TimeUnit.MINUTES
        ).build()

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            KeepAliveWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    companion object {
        const val CHANNEL_DLNA_SERVICE = "hongcast_dlna_fg_channel"
    }
}
