package com.hongcast.tv.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.hongcast.tv.BuildConfig
import com.hongcast.tv.dlna.PlaybackBridge
import com.hongcast.tv.service.BootWatchdogJobService
import com.hongcast.tv.service.DlnaReceiverService
import com.hongcast.tv.ui.MainActivity

class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        Log.i(TAG, "收到系统启动/唤醒广播: $action")

        if (
            action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_REBOOT ||
            action == Intent.ACTION_USER_PRESENT ||
            action == Intent.ACTION_MEDIA_MOUNTED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            val shortAction = action.substringAfterLast('.')
            PlaybackBridge.recordBootBroadcast(context, shortAction)
            BootWatchdogJobService.schedulePersistentJobs(context)

            val serviceIntent = Intent(context, DlnaReceiverService::class.java).apply {
                putExtra(DlnaReceiverService.EXTRA_TRIGGER_SOURCE, "boot:$shortAction")
            }

            runCatching {
                ContextCompat.startForegroundService(context, serviceIntent)
            }.onFailure { err ->
                Log.w(TAG, "startForegroundService 异常，尝试普通 startService 兜底", err)
                runCatching { context.startService(serviceIntent) }
            }

            if (BuildConfig.LAUNCH_UI_ON_BOOT && action != Intent.ACTION_MEDIA_MOUNTED) {
                val uiIntent = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                runCatching { context.startActivity(uiIntent) }
                    .onFailure { Log.w(TAG, "开机拉起首页失败，保留后台静默接收", it) }
            }
        }
    }

    companion object {
        private const val TAG = "HongCastBoot"
    }
}
