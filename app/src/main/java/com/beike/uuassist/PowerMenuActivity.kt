package com.beike.uuassist

import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.beike.uuassist.probe.HostResolver
import com.beike.uuassist.probe.LanProbe
import com.beike.uuassist.widget.UuAssistWidget
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.Executors

/**
 * 点桌面组件弹出来的「这台电脑能干什么」菜单。
 *
 * 之前点组件是直接跳 UU 的设备页，但要关机/重启还得再点「更多」— 多两步。
 * 这里把电源动作搬到组件上：进入桌面 / 关机 / 重启 / 网络唤醒。
 *
 * 关机、重启靠电脑上那个小服务（电脑端/server.ps1，监听 8765，带口令）；
 * 唤醒是手机直接发 WOL 魔术包，不需要电脑配合（需要网卡 MAC，开机时顺手缓存）。
 */
class PowerMenuActivity : Activity() {

    companion object {
        private const val TAG = "UuAssist"
        const val EXTRA_WIDGET_ID = "power_widget_id"
        const val DEFAULT_PORT = 8765
        const val DEFAULT_TOKEN = "beike-uu-107"

        private fun prefs(ctx: Context) =
            ctx.getSharedPreferences("uu_assist_prefs", Context.MODE_PRIVATE)

        fun macOf(ctx: Context, deviceName: String): String? =
            prefs(ctx).getString("mac_$deviceName", null)

        fun putMac(ctx: Context, deviceName: String, mac: String) {
            prefs(ctx).edit().putString("mac_$deviceName", mac).apply()
        }
    }

    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "power").apply { isDaemon = true } }
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showMenu(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dialog?.dismiss()
        showMenu(intent)
    }

    private fun showMenu(src: Intent) {
        val widgetId = src.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val binding = BindStore.getBinding(this, widgetId)
        if (binding == null) {
            finish()
            return
        }
        val isOn = binding.state == Binding.STATE_ON && !binding.stale
        // 四项固定摆出来：不管电脑现在开着还是关着，「开机」这一项永远在，
        // 这样关机以后不用满界面找 —— 点组件就能把电脑拉起来。
        val items = mutableListOf("开机（远程唤醒）", "关机", "重启", "进入桌面（打开这台电脑的 UU 页面）")

        dialog = AlertDialog.Builder(this)
            .setTitle(binding.label)
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> if (isOn) alert("${binding.label} 现在就是开着的，不用唤醒。") else doWake(binding)
                    1 -> if (isOn) doPower(binding, widgetId, "off", "关机") else alert("${binding.label} 现在就是关着的。")
                    2 -> if (isOn) doPower(binding, widgetId, "reboot", "重启") else alert("${binding.label} 现在关着，没法重启。")
                    else -> {
                        startActivity(intentForDevice(binding))
                        finish()
                    }
                }
            }
            .setNegativeButton("取消") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()

        // 电脑开着时顺手把 MAC 缓存下来，等它关机后才能被唤醒
        if (isOn && macOf(this, binding.deviceName).isNullOrBlank()) {
            pool.execute { fetchMac(binding) }
        }
    }

    private fun intentForDevice(binding: Binding): Intent {
        val deviceId = BindStore.deviceIdOf(this, binding.deviceName)
        return if (!deviceId.isNullOrBlank()) {
            Intent(Intent.ACTION_VIEW, Uri.parse("uuremote://external/device/detail?id=$deviceId")).apply {
                setPackage("com.netease.uuremote")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        } else {
            (packageManager.getLaunchIntentForPackage("com.netease.uuremote") ?: Intent()).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    /** 电脑 IP：绑定里存的；空了就先自动找一次 */
    private fun hostOf(binding: Binding): String? {
        if (binding.host.isNotBlank() && LanProbe.probe(binding.host)) return binding.host
        val phoneIp = wifiIp()
        return HostResolver.resolve(this, 0, phoneIp ?: return null, allowScan = false, exclude = binding.host)
            ?: binding.host.ifBlank { null }
    }

    private fun wifiIp(): String? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val net = cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: return null
        val lp = cm.getLinkProperties(net) ?: return null
        for (la in lp.linkAddresses) {
            val ip = LanProbe.toIp(la.address as? java.net.Inet4Address) ?: continue
            if (ip.startsWith("127.")) continue
            return ip
        }
        return null
    }

    private fun doPower(binding: Binding, widgetId: Int, action: String, label: String) {
        val host = hostOf(binding)
        if (host == null) {
            alert("找不到这台电脑的 IP。\n先在组件上点一次「进入桌面」旁边那项把 IP 填一下。")
            return
        }
        toast("正在给 ${binding.label} 下发$label…")
        pool.execute {
            val r = httpPost(host, action)
            runOnUiThread {
                if (r.first) {
                    if (action == "off") {
                        // 指令已送到，别等探测那几秒：先把组件画成"关着"，探测随后会自校正
                        val now = System.currentTimeMillis()
                        BindStore.update(this, widgetId) {
                            it.state = Binding.STATE_OFF
                            it.stale = false
                            it.lanOnline = false
                            it.lanAt = now
                            it.failStreak = 2
                        }
                        UuAssistWidget.refreshAll(this)
                    }
                    alert("$label 指令已送到 ${binding.label}，电脑 5 秒后执行。")
                } else {
                    alert("没连上 ${binding.label}（$host:8765）的电源服务。\n\n原因：${r.second}\n\n到那台电脑上装一次「电脑端」文件夹里的「安装-电源服务.bat」就行。")
                }
            }
        }
    }

    private fun httpPost(host: String, action: String): Pair<Boolean, String> {
        return try {
            val url = URL("http://$host:$DEFAULT_PORT/$action")
            val c = url.openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.setRequestProperty("X-Token", DEFAULT_TOKEN)
            c.connectTimeout = 3000
            c.readTimeout = 4000
            c.doInput = true
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
            c.disconnect()
            Pair(code in 200..299, if (code in 200..299) text else "HTTP $code")
        } catch (e: Exception) {
            Pair(false, e.message ?: "连接失败")
        }
    }

    private fun fetchMac(binding: Binding) {
        val host = hostOf(binding) ?: return
        try {
            val url = URL("http://$host:$DEFAULT_PORT/mac")
            val c = url.openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.setRequestProperty("X-Token", DEFAULT_TOKEN)
            c.connectTimeout = 2500
            c.readTimeout = 3000
            val text = c.inputStream.bufferedReader().readText()
            c.disconnect()
            val mac = Regex("\"mac\"\\s*:\\s*\"([0-9A-Fa-f:\\-]+)\"").find(text)?.groupValues?.get(1)
            if (!mac.isNullOrBlank()) {
                putMac(this, binding.deviceName, mac.replace("-", ":").uppercase())
                Log.i(TAG, "mac cached for ${binding.deviceName}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetch mac err: ${e.message}")
        }
    }

    private fun doWake(binding: Binding) {
        val mac = macOf(this, binding.deviceName)
        if (mac.isNullOrBlank()) {
            alert("还不知道 ${binding.label} 的网卡地址。\n\n电脑开着的时候点一次组件，会自动把它的网卡地址记下来；记到之后关机了才能被唤醒。\n如果一直记不到，说明电脑上的电源服务还没装。")
            return
        }
        toast("正在给 ${binding.label} 发唤醒包…")
        val host = hostOf(binding)
        pool.execute {
            val ok = sendWol(mac, host)
            runOnUiThread {
                alert(
                    if (ok) "唤醒包已经发出去了。\n电脑一般 10~30 秒起来，起来后这个组件会自己变亮。\n\n没反应的话，一般是电脑没开「网络唤醒」（BIOS 里叫 Wake on LAN / WOL，网卡属性里叫「允许此设备唤醒计算机」）。"
                    else "唤醒包发送失败，检查手机是不是还连着同一个 Wi-Fi。"
                )
            }
        }
    }

    private fun sendWol(mac: String, host: String?): Boolean {
        return try {
            val parts = mac.split(":", "-").filter { it.isNotBlank() }
            if (parts.size != 6) return false
            val macBytes = ByteArray(6) { parts[it].toInt(16).toByte() }
            val payload = ByteArray(6 + 16 * 6)
            for (i in 0 until 6) payload[i] = 0xFF.toByte()
            for (i in 6 until payload.size) payload[i] = macBytes[(i - 6) % 6]
            DatagramSocket().use { sock ->
                sock.broadcast = true
                // 广播 + 直接发给那台电脑的 IP 各来几发：有的网卡只认定向包，有的只认广播
                val targets = mutableListOf(InetAddress.getByName("255.255.255.255"))
                if (!host.isNullOrBlank()) {
                    runCatching { InetAddress.getByName(host) }.getOrNull()?.let { targets.add(it) }
                }
                repeat(3) {
                    targets.forEach { addr ->
                        listOf(9, 7).forEach { port ->
                            runCatching { sock.send(DatagramPacket(payload, payload.size, addr, port)) }
                        }
                    }
                    Thread.sleep(150)
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "wol err: ${e.message}")
            false
        }
    }

    /** 必须让人看见的提示：用对话框，别用一闪而过的 toast */
    private fun alert(msg: String) {
        if (isFinishing || isDestroyed) {
            Log.w(TAG, "alert skipped, activity gone: $msg")
            return
        }
        AlertDialog.Builder(this)
            .setMessage(msg)
            .setPositiveButton("知道了") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        // 这里不能 shutdownNow：点完菜单项 Activity 就进了 onDestroy，
        // 正在发的 HTTP / WOL 会被打断，提示也弹不出来（0.3.2 的 bug 就出在这）。
        super.onDestroy()
    }
}
