package com.beike.uuassist.probe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 开机 / 更新安装后拉起探测服务。
 * MIUI 要在安全中心给了「自启动」才会收到 BOOT_COMPLETED；
 * 没给也没关系，桌面组件刷新时和 Magisk 开机脚本都会兜底拉起服务。
 * 这里顺手记一行日志，方便确认广播到底有没有被放行。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        logBoot(context, "recv ${intent.action}")
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                // 覆盖安装后系统常把旧进程杀掉；先把 root 看门狗重新装一遍，再拉起服务
                RootKeeper.applyAsync(context)
                ProbeService.ensureStarted(context)
            }
        }
    }

    private fun logBoot(ctx: Context, msg: String) {
        runCatching {
            val f = File(ctx.filesDir, "boot.log")
            if (f.length() > 64 * 1024) f.delete()
            val t = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            f.appendText("$t $msg\n")
        }.onFailure { Log.w("UuAssist", "boot log err: ${it.message}") }
    }
}

