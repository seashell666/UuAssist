package com.beike.uuassist

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.beike.uuassist.probe.ProbeService
import com.beike.uuassist.widget.UuAssistWidget

/**
 * 模块钩子（跑在 UU 远程进程里）跨进程回写的入口。只接受本模块组件名定向发来的显式广播：
 * - 在线状态同步（UU 列表页在前台时每 4 秒扫一次）
 * - 设备信息回传（UU 本地缓存里的局域网 IP / device id，找 IP 用）
 * - 长按落点识别（有序广播：无障碍服务算出电脑名，结果回给 UU 进程里的钩子）
 * 收到任何一条都顺手确保探测服务在跑。
 */
class BridgeReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_SYNC_STATUS = "com.beike.uuassist.BRIDGE_SYNC_STATUS"
        const val ACTION_DEVICE_INFO = "com.beike.uuassist.BRIDGE_DEVICE_INFO"
        const val ACTION_HIT_TEST = "com.beike.uuassist.BRIDGE_HIT_TEST"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_HIT_TEST -> {
                val x = intent.getIntExtra(BindStore.EXTRA_X, 0)
                val y = intent.getIntExtra(BindStore.EXTRA_Y, 0)
                val name = UuA11yService.instance?.deviceAt(x, y).orEmpty()
                android.util.Log.i("UuA11y", "bridge hit($x,$y) service=${UuA11yService.instance != null} name=$name")
                // 有序广播：把结果塞回给 UU 进程里的发送方
                setResultExtras(Bundle().apply {
                    putString(BindStore.EXTRA_DEVICE_NAME, name)
                })
            }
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
