package com.hongcast.tv.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.hongcast.tv.BuildConfig
import com.hongcast.tv.R
import com.hongcast.tv.dlna.PlaybackBridge
import com.hongcast.tv.service.BootWatchdogJobService
import com.hongcast.tv.service.DlnaReceiverService
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var tvDeviceName: TextView
    private lateinit var tvStatusText: TextView
    private lateinit var tvIpAddress: TextView
    private lateinit var tvSafariTestUrl: TextView
    private lateinit var tvDiagLine: TextView
    private lateinit var tvLastSearchDetail: TextView
    private lateinit var tvPeerDlnaInfo: TextView
    private lateinit var tvBootStatus: TextView
    private lateinit var tvBatteryStatus: TextView
    private lateinit var tvActionFeedback: TextView
    private lateinit var btnBatteryWhitelist: Button
    private lateinit var btnReannounce: Button
    private lateinit var btnOpenAppSettings: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvDeviceName = findViewById(R.id.tv_device_name)
        tvStatusText = findViewById(R.id.tv_service_status)
        tvIpAddress = findViewById(R.id.tv_lan_ip)
        tvSafariTestUrl = findViewById(R.id.tv_safari_test_url)
        tvDiagLine = findViewById(R.id.tv_diag_line)
        tvLastSearchDetail = findViewById(R.id.tv_last_search_detail)
        tvPeerDlnaInfo = findViewById(R.id.tv_peer_dlna_info)
        tvBootStatus = findViewById(R.id.tv_boot_status)
        tvBatteryStatus = findViewById(R.id.tv_battery_status)
        tvActionFeedback = findViewById(R.id.tv_action_feedback)
        btnBatteryWhitelist = findViewById(R.id.btn_battery_whitelist)
        btnReannounce = findViewById(R.id.btn_reannounce)
        btnOpenAppSettings = findViewById(R.id.btn_open_app_settings)

        tvDeviceName.text = BuildConfig.DEFAULT_DEVICE_NAME

        PlaybackBridge.attachContext(this)
        BootWatchdogJobService.schedulePersistentJobs(this)

        val intent = Intent(this, DlnaReceiverService::class.java).apply {
            putExtra(DlnaReceiverService.EXTRA_TRIGGER_SOURCE, "manual_home_launch")
            if (DlnaReceiverService.isRunning) {
                action = DlnaReceiverService.ACTION_REANNOUNCE
            }
        }
        ContextCompat.startForegroundService(this, intent)

        btnBatteryWhitelist.setOnClickListener { requestIgnoreBatteryOptimizationsSafely() }
        btnReannounce.setOnClickListener { triggerReannounce() }
        btnOpenAppSettings.setOnClickListener { openSystemAppDetailSettings() }

        // 电视端必须显式请求初始焦点，否则直接按遥控器确认键无响应
        btnBatteryWhitelist.post { btnBatteryWhitelist.requestFocus() }

        lifecycleScope.launch {
            PlaybackBridge.snapshot.collect { snap ->
                tvStatusText.text = snap.ssdpStatus
                tvIpAddress.text = "绑定网卡：${snap.boundSummary}（v${BuildConfig.VERSION_NAME}）"
                tvSafariTestUrl.text = if (snap.localIpForTest.isNotEmpty()) {
                    "手机浏览器自测/实时日志：http://${snap.localIpForTest}:${snap.activeHttpPort}/debug"
                } else {
                    "手机浏览器自测/实时日志：等待电视获取局域网 IP..."
                }
                tvDiagLine.text =
                    "抓包计数：主动广播 ${snap.notifySentCount} 次 · 外机搜索 ${snap.mSearchCount} 次（已回包 ${snap.replySentCount} 次）· HTTP ${snap.httpRequestCount} 次 · GENA订阅 ${snap.genaSubscriberCount}"
                tvLastSearchDetail.text = if (snap.lastSearcherIp.isNotEmpty()) {
                    val stAll = snap.seenSearchTargets.joinToString(", ")
                    val httpSuffix = if (snap.lastHttpPath.isNotEmpty()) " | HTTP=${snap.lastHttpPath}" else ""
                    "最近外机：${snap.lastSearcherIp}:${snap.lastSearcherPort} | 回包=${snap.lastReplyStatus} | 收到ST=[$stAll]$httpSuffix"
                } else {
                    "最近外机搜索：等待 iPhone 哔哩哔哩点击「刷新」..."
                }
                tvPeerDlnaInfo.text = snap.peerDlnaSummary
                val jobArmed = if (BootWatchdogJobService.isWatchdogArmed(this@MainActivity)) "已就绪" else "未注册"
                val startTimePart = if (snap.serviceStartTime.isNotEmpty()) "(${snap.serviceStartTime})" else ""
                tvBootStatus.text =
                    "自启守护：当前服务=${snap.serviceStartSource}$startTimePart · 上次开机广播=${snap.lastBootBroadcastSummary} · Job守护=$jobArmed"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryWhitelistStatus()
    }

    private fun refreshBatteryWhitelistStatus() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignored = pm?.isIgnoringBatteryOptimizations(packageName) == true
        tvBatteryStatus.text = if (ignored) {
            "后台保活状态：已豁免电池优化（建议再于长虹电视管家开启自启）"
        } else {
            "后台保活状态：尚未豁免电池优化（部分长虹电视精简了此系统页，可直接在「电视管家」开启自启）"
        }
    }

    private fun triggerReannounce() {
        val intent = Intent(this, DlnaReceiverService::class.java).apply {
            action = DlnaReceiverService.ACTION_REANNOUNCE
        }
        ContextCompat.startForegroundService(this, intent)
        tvActionFeedback.text = "已重新向局域网发送 DLNA 上线广播，请立即在 iPhone 哔哩哔哩点击「TV 投屏」刷新列表。"
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizationsSafely() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
            tvActionFeedback.text = "当前应用已在电池优化白名单中，无需重复授权。"
            return
        }

        // 长虹 Android 9 固件经常精简原生电池弹窗：按顺序验证可用页面并立即给出大屏文字反馈
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        if (directIntent.resolveActivity(packageManager) != null) {
            val ok = runCatching { startActivity(directIntent) }.isSuccess
            if (ok) {
                tvActionFeedback.text =
                    "已请求打开系统电池优化弹窗；若长虹系统无弹窗返回，请点击右侧「打开应用设置」或去长虹「电视管家」设置白名单。"
                return
            }
        }

        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (listIntent.resolveActivity(packageManager) != null &&
            runCatching { startActivity(listIntent) }.isSuccess
        ) {
            tvActionFeedback.text = "已跳转系统电池优化列表，请找到本应用并设为「不优化」。"
            return
        }

        tvActionFeedback.text =
            "检测到长虹 Android 9 系统精简了电池优化界面，正在为您打开应用权限详情页；也可返回桌面在「电视管家」开启自启。"
        openSystemAppDetailSettings()
    }

    private fun openSystemAppDetailSettings() {
        val detailIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
        if (detailIntent.resolveActivity(packageManager) != null &&
            runCatching { startActivity(detailIntent) }.isSuccess
        ) {
            tvActionFeedback.text = "已打开应用详情页，请检查权限与后台运行设置。"
            return
        }

        val fallbackSettings = Intent(Settings.ACTION_SETTINGS)
        if (runCatching { startActivity(fallbackSettings) }.isSuccess) {
            tvActionFeedback.text = "已打开长虹系统设置，请进入「应用管理 / 电视管家」开启自启白名单。"
        } else {
            tvActionFeedback.text = "当前固件限制直接跳转设置，请按遥控器主页键手动打开「电视管家」开启自启。"
        }
    }
}
