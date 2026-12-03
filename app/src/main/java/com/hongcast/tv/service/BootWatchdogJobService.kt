package com.hongcast.tv.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.hongcast.tv.dlna.PlaybackBridge

class BootWatchdogJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val jobId = params?.jobId ?: -1
        Log.i(TAG, "持久化 JobScheduler 触发 (jobId=$jobId, isRunning=${DlnaReceiverService.isRunning})")

        if (!DlnaReceiverService.isRunning) {
            PlaybackBridge.recordBootBroadcast(applicationContext, "JOB_SCHEDULER_$jobId")
            val intent = Intent(applicationContext, DlnaReceiverService::class.java).apply {
                putExtra(DlnaReceiverService.EXTRA_TRIGGER_SOURCE, "job_scheduler_boot")
            }
            runCatching {
                ContextCompat.startForegroundService(applicationContext, intent)
            }.onFailure { err ->
                Log.w(TAG, "JobScheduler 拉起前台服务异常", err)
                runCatching { applicationContext.startService(intent) }
            }
        } else {
            val reannounce = Intent(applicationContext, DlnaReceiverService::class.java).apply {
                action = DlnaReceiverService.ACTION_REANNOUNCE
            }
            runCatching { ContextCompat.startForegroundService(applicationContext, reannounce) }
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val TAG = "HongCastBootJob"
        private const val JOB_ID_PERIODIC = 2001

        fun schedulePersistentJobs(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (scheduler.getPendingJob(JOB_ID_PERIODIC) != null) {
                return
            }

            val component = ComponentName(context, BootWatchdogJobService::class.java)
            val periodicJob = JobInfo.Builder(JOB_ID_PERIODIC, component)
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(15 * 60 * 1000L)
                .build()

            val result = runCatching { scheduler.schedule(periodicJob) }.getOrDefault(JobScheduler.RESULT_FAILURE)
            Log.i(TAG, "注册跨重启持久化 JobScheduler 结果: $result")
        }

        fun isWatchdogArmed(context: Context): Boolean {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
            return scheduler.getPendingJob(JOB_ID_PERIODIC) != null
        }
    }
}
