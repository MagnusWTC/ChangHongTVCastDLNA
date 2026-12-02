package com.hongcast.tv.service

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.Worker
import androidx.work.WorkerParameters

class KeepAliveWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        if (!DlnaReceiverService.isRunning) {
            Log.i(TAG, "检测到 DLNA 接收服务已休眠，正在自动拉起恢复广播...")
            val intent = Intent(applicationContext, DlnaReceiverService::class.java).apply {
                putExtra(DlnaReceiverService.EXTRA_TRIGGER_SOURCE, "work_manager_watchdog")
            }
            runCatching {
                ContextCompat.startForegroundService(applicationContext, intent)
            }.onFailure {
                Log.w(TAG, "后台拉起失败，等待下次重试", it)
                return Result.retry()
            }
        }
        return Result.success()
    }

    companion object {
        const val WORK_NAME = "hongcast_dlna_keep_alive"
        private const val TAG = "HongCastWatchdog"
    }
}
