package com.beike.uuassist

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.beike.uuassist.probe.ProbeService
import com.beike.uuassist.widget.UuAssistWidget

/**
 * 模块钩子（跑在 UU 远程进程里）跨进程回写的入口。只接受本模块组件名定向发来的显式广播：
 * - 在线状态同步（UU 列表页在前台时每 4 秒扫一次）
 * - 设备信息回传（UU 本地缓存里的局域网 IP / device id，找 IP 用）
 * 收到任何一条都顺手确保探测服务在跑。
 */
class BridgeReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_SYNC_STATUS = "com.beike.uuassist.BRIDGE_SYNC_STATUS"
        const val ACTION_DEVICE_INFO = "com.beike.uuassist.BRIDGE_DEVICE_INFO"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_SYNC_STATUS -> {
                val deviceName = intent.getStringExtra(BindStore.EXTRA_DEVICE_NAME) ?: return
                val online = intent.getBooleanExtra(BindStore.EXTRA_ONLINE, true)
                val affected = BindStore.applyUu(context, deviceName, online)
                if (affected.isNotEmpty()) UuAssistWidget.refreshAll(context)
                ProbeService.ensureStarted(context)
            }
            ACTION_DEVICE_INFO -> {
                val deviceName = intent.getStringExtra(BindStore.EXTRA_DEVICE_NAME) ?: return
                val changed = BindStore.putDeviceInfo(
                    context, deviceName,
                    ip = intent.getStringExtra(BindStore.EXTRA_HOST).orEmpty(),
                    deviceId = intent.getStringExtra(BindStore.EXTRA_DEVICE_ID).orEmpty(),
                    mac = intent.getStringExtra(BindStore.EXTRA_MAC).orEmpty()
                )
                if (changed) UuAssistWidget.refreshAll(context)
                ProbeService.ensureStarted(context)
            }
        }
    }
}
