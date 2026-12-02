package com.hongcast.tv.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.hongcast.tv.BuildConfig
import com.hongcast.tv.service.DlnaReceiverService
import com.hongcast.tv.ui.MainActivity

/**
 * 免 ADB 开机自启广播接收器。
 * 注意：Android 9 要求应用安装后至少手动打开一次（解除 Stopped State），
 * 并且需在长虹「电视管家」中允许自启，系统才会稳定派发 BOOT_COMPLETED。
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        Log.i(TAG, "收到系统启动广播: $action")

        if (
            action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            // 1. 优先拉起前台 DLNA 守护服务，让 iPhone B 站秒级发现本电视
            val serviceIntent = Intent(context, DlnaReceiverService::class.java).apply {
                putExtra(DlnaReceiverService.EXTRA_TRIGGER_SOURCE, action)
            }
            ContextCompat.startForegroundService(context, serviceIntent)

            // 2. 若用户选择了「开机直接展示待命大屏」，利用 targetSdk 28 权限拉起首页
            if (BuildConfig.LAUNCH_UI_ON_BOOT) {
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
