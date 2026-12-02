package com.hongcast.tv.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.hongcast.tv.BuildConfig
import com.hongcast.tv.R
import com.hongcast.tv.dlna.PlaybackBridge
import com.hongcast.tv.service.DlnaReceiverService
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private lateinit var tvDeviceName: TextView
    private lateinit var tvStatusText: TextView
    private lateinit var tvIpAddress: TextView
    private lateinit var tvBatteryStatus: TextView
    private lateinit var btnBatteryWhitelist: Button
    private lateinit var btnOpenAppSettings: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvDeviceName = findViewById(R.id.tv_device_name)
        tvStatusText = findViewById(R.id.tv_service_status)
        tvIpAddress = findViewById(R.id.tv_lan_ip)
        tvBatteryStatus = findViewById(R.id.tv_battery_status)
        btnBatteryWhitelist = findViewById(R.id.btn_battery_whitelist)
        btnOpenAppSettings = findViewById(R.id.btn_open_app_settings)

        tvDeviceName.text = BuildConfig.DEFAULT_DEVICE_NAME
        tvIpAddress.text = "局域网地址：${resolveLocalIpv4()}:49152"

        val intent = Intent(this, DlnaReceiverService::class.java).apply {
            putExtra(DlnaReceiverService.EXTRA_TRIGGER_SOURCE, "manual_home_launch")
        }
        ContextCompat.startForegroundService(this, intent)

        btnBatteryWhitelist.setOnClickListener { requestIgnoreBatteryOptimizationsSafely() }
        btnOpenAppSettings.setOnClickListener { openSystemAppDetailSettings() }

        lifecycleScope.launch {
            PlaybackBridge.snapshot.collect { snap ->
                tvStatusText.text = if (snap.serviceReady) {
                    "DLNA 广播在线 · 请在 iPhone 哔哩哔哩点击「TV 投屏」"
                } else {
                    "正在初始化局域网 SSDP 广播..."
                }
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
            "后台保活状态：已豁免电池优化（推荐再于长虹电视管家开启自启）"
        } else {
            "后台保活状态：尚未豁免电池优化（请按遥控器确认键点击下方按钮授权）"
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizationsSafely() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
            Toast.makeText(this, "已处于电池优化白名单中", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching {
            startActivity(intent)
        }.onFailure {
            Toast.makeText(
                this,
                "当前长虹系统精简了电池弹窗，已为您跳转应用权限详情页",
                Toast.LENGTH_LONG
            ).show()
            openSystemAppDetailSettings()
        }
    }

    private fun openSystemAppDetailSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }
            .onFailure {
                Toast.makeText(this, "请按遥控器返回桌面，打开「电视管家」开启本应用自启", Toast.LENGTH_LONG).show()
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
                        return addr.hostAddress ?: "未获取"
                    }
                }
            }
        }
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val ip = wifi?.connectionInfo?.ipAddress ?: 0
        if (ip != 0) {
            return "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"
        }
        return "等待连接局域网"
    }
}
