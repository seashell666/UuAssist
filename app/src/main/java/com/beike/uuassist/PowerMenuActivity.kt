package com.beike.uuassist

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.beike.uuassist.probe.LanProbe
import com.beike.uuassist.widget.UuAssistWidget
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 点桌面组件弹出来的「这台电脑能干什么」菜单。
 *
 * 关机、重启靠电脑上的小服务（电脑端/server.ps1，监听 8765，带口令）；
 * 唤醒是手机直接发 WOL 魔术包，不需要电脑配合。
 *
 * 交互原则（0.3.5）：
 * - 中间不弹大白框；结果只用底部一行 Toast，详细原因写后台日志
 * - 当前状态下用不上的项直接置灰，不让人点了再看"已经开着"
 * - 不再在主线程提前探 IP：点了立刻出提示，请求全程在后台
 * - 关机/重启下发后 5 秒内可以在底部条上点「取消」
 */
class PowerMenuActivity : Activity() {

    companion object {
        private const val TAG = "UuAssistPower"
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
    private val handler = Handler(Looper.getMainLooper())
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private var binding: Binding? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showMenu(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showMenu(intent)
    }

    private fun showMenu(src: Intent) {
        widgetId = src.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val b = BindStore.getBinding(this, widgetId)
        if (b == null) {
            finish()
            return
        }
        binding = b
        val now = System.currentTimeMillis()
        val busy = b.busy.isNotBlank() && now - b.busyAt < Binding.BUSY_TIMEOUT_MS
        val isOn = b.state == Binding.STATE_ON && !b.stale

        val status = when {
            busy -> "正在执行…"
            b.state == Binding.STATE_ON && b.stale -> "电脑开着（上次看到）"
            b.state == Binding.STATE_ON -> "电脑开着"
            b.state == Binding.STATE_OFF && b.stale -> "电脑关着（上次看到）"
            b.state == Binding.STATE_OFF -> "电脑关着"
            else -> "还没确认状态"
        }
        val hostText = if (b.host.isBlank()) "IP 待识别" else b.host

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xF21C1C1E.toInt(), dp(20))
            setPadding(dp(18), dp(14), dp(18), dp(8))
        }

        // 标题行：名字 + 「换一台」
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = b.label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        titleRow.addView(TextView(this).apply {
            text = "换一台"
            setTextColor(0xFFB9B9BF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(10), dp(6), 0, dp(6))
            setOnClickListener { openChoose() }
        })
        content.addView(titleRow)

        content.addView(TextView(this).apply {
            text = "$status · $hostText"
            setTextColor(0xFF8E8E95.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(2), 0, dp(6))
        })

        content.addView(divider(0x33FFFFFF.toInt(), dp(1)))

        // 四项电源/跳转动作：当前用不上的置灰
        val items = listOf(
            Triple("开机（远程唤醒）", !busy && !isOn) { doWake(b) },
            Triple("关机", !busy && isOn) { doPower(b, "off", "关机") },
            Triple("重启", !busy && isOn) { doPower(b, "reboot", "重启") },
            Triple("去 UU 里控制（打开设备页）", true) {
                runCatching { startActivity(intentForDevice(b)) }
                finish()
            }
        )
        for ((label, enabled, action) in items) {
            content.addView(TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(if (enabled) Color.WHITE else 0x59FFFFFF)
                setPadding(dp(4), dp(14), dp(4), dp(14))
                isEnabled = enabled
                if (enabled) setOnClickListener {
                    action()
                }
            })
            content.addView(divider(0x1AFFFFFF, dp(1)))
        }

        content.addView(TextView(this).apply {
            text = "取消"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFFB9B9BF.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(10))
            setOnClickListener { finish() }
        })

        val root = FrameLayout(this).apply {
            setBackgroundColor(0x66000000)
        }
        content.isClickable = true
        content.setOnClickListener { }
        root.addView(
            content,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
                leftMargin = dp(12)
                rightMargin = dp(12)
                bottomMargin = dp(14)
            }
        )
        setContentView(root)

        // 电脑开着时顺手把 MAC 缓存下来，等它关机后才能被唤醒（后台，不挡界面）
        if (isOn && macOf(this, b.deviceName).isNullOrBlank()) {
            pool.execute { fetchMac(b) }
        }
    }

    // ---------------- 电源动作 ----------------

    private fun doPower(b: Binding, action: String, label: String) {
        val candidates = hostCandidates(b)
        if (candidates.isEmpty()) {
            toast("找不到 ${b.label} 的 IP")
            log("power $action ${b.label}: no host")
            finish()
            return
        }
        log("power $action ${b.label} candidates=$candidates")
        pool.execute {
            var okHost: String? = null
            for (h in candidates) {
                val r = httpPost(h, action)
                log("power $action -> $h ok=${r.first} ${r.second}")
                if (r.first) {
                    okHost = h
                    break
                }
            }
            val host = okHost
            if (host != null) {
                BindStore.update(this, widgetId) {
                    it.host = host
                    it.busy = action
                    it.busyAt = System.currentTimeMillis()
                    it.stale = false
                }
                UuAssistWidget.refreshAll(this)
                handler.post {
                    toast("$label 指令已送到 ${b.label}")
                    showCancelBar(b.label, label, host, action)
                }
            } else {
                handler.post {
                    toast("没连上 ${b.label} 的电源服务")
                    finish()
                }
            }
        }
    }

    private fun doWake(b: Binding) {
        val mac = macOf(this, b.deviceName)
        if (mac.isNullOrBlank()) {
            toast("还不知道 ${b.label} 的网卡地址")
            log("wake ${b.label}: no mac")
            finish()
            return
        }
        val hosts = hostCandidates(b)
        BindStore.update(this, widgetId) {
            it.busy = Binding.BUSY_WAKE
            it.busyAt = System.currentTimeMillis()
            it.stale = false
        }
        UuAssistWidget.refreshAll(this)
        pool.execute {
            val ok = sendWol(mac, hosts)
            log("wake ${b.label} mac=$mac targets=$hosts ok=$ok")
            if (!ok) {
                BindStore.update(this, widgetId) { it.busy = "" }
                UuAssistWidget.refreshAll(this)
            }
            handler.post {
                toast(if (ok) "唤醒包已发出，等 30 秒看组件" else "唤醒包发送失败")
                finish()
            }
        }
    }

    /** 关机/重启下发成功后的 5 秒取消条（底部一条，不是大白框） */
    private fun showCancelBar(label: String, actionName: String, host: String, action: String) {
        log("showCancelBar $actionName isFinishing=$isFinishing isDestroyed=$isDestroyed")
        if (isFinishing || isDestroyed) return
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(0xF21C1C1E.toInt(), dp(18))
            setPadding(dp(16), dp(12), dp(12), dp(12))
        }
        val msgText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setText("${actionName}指令已下发，5 秒内可取消")
        }
        card.addView(msgText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(TextView(this).apply {
            setText("取消$actionName")
            setTextColor(0xFFFFC24B.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(10), dp(6), dp(4), dp(6))
            setOnClickListener { cancelPower(label, actionName, host, action) }
        })

        val root = FrameLayout(this).apply { setBackgroundColor(Color.TRANSPARENT) }
        root.addView(
            card,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
                leftMargin = dp(16)
                rightMargin = dp(16)
                bottomMargin = dp(30)
            }
        )
        setContentView(root)

        var left = 5
        val ticker = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                if (left <= 0) {
                    finish()
                    return
                }
                msgText.text = "${actionName}指令已下发，${left} 秒内可取消"
                left -= 1
                handler.postDelayed(this, 1000)
            }
        }
        handler.postDelayed(ticker, 1000)
    }

    private fun cancelPower(label: String, actionName: String, host: String, action: String) {
        toast("正在取消…")
        pool.execute {
            val r = httpPost(host, "abort")
            log("abort $action ${label} -> $host ok=${r.first} ${r.second}")
            if (r.first) {
                BindStore.update(this, widgetId) { it.busy = "" }
                UuAssistWidget.refreshAll(this)
            }
            handler.post {
                toast(if (r.first) "已取消$actionName" else "来不及了，已经${actionName}了")
                finish()
            }
        }
    }

    // ---------------- 网络 ----------------

    /** 这台电脑可能用的 IP：绑定里记的 / UU 缓存里的 / 名字末尾数字推出来的 */
    private fun hostCandidates(b: Binding): List<String> {
        val out = LinkedHashSet<String>()
        if (LanProbe.isIpv4(b.host) && LanProbe.isPrivate(b.host)) out.add(b.host)
        BindStore.deviceInfo(this, b.deviceName)?.ip
            ?.takeIf { LanProbe.isIpv4(it) && LanProbe.isPrivate(it) }?.let { out.add(it) }
        BindStore.deriveHost(b.deviceName, wifiIp()).takeIf { it.isNotBlank() }?.let { out.add(it) }
        return out.toList()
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

    private fun httpPost(host: String, action: String): Pair<Boolean, String> {
        return try {
            val url = URL("http://$host:$DEFAULT_PORT/$action")
            val c = url.openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.setRequestProperty("X-Token", DEFAULT_TOKEN)
            c.connectTimeout = 2500
            c.readTimeout = 3500
            c.doInput = true
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
            c.disconnect()
            Pair(code in 200..299, if (code in 200..299) text else "HTTP $code $text")
        } catch (e: Exception) {
            Pair(false, e.message ?: "连接失败")
        }
    }

    private fun sendWol(mac: String, hosts: List<String>): Boolean {
        return try {
            val parts = mac.split(":", "-").filter { it.isNotBlank() }
            if (parts.size != 6) return false
            val macBytes = ByteArray(6) { parts[it].toInt(16).toByte() }
            val payload = ByteArray(6 + 16 * 6)
            for (i in 0 until 6) payload[i] = 0xFF.toByte()
            for (i in 6 until payload.size) payload[i] = macBytes[(i - 6) % 6]
            val targets = ArrayList<InetAddress>()
            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
            hosts.forEach { h -> runCatching { InetAddress.getByName(h) }.getOrNull()?.let { targets.add(it) } }
            if (targets.isEmpty()) return false
            DatagramSocket().use { sock ->
                sock.broadcast = true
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
            log("wol err: ${e.message}")
            false
        }
    }

    private fun fetchMac(b: Binding) {
        val candidates = hostCandidates(b)
        for (h in candidates) {
            try {
                val url = URL("http://$h:$DEFAULT_PORT/mac")
                val c = url.openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.setRequestProperty("X-Token", DEFAULT_TOKEN)
                c.connectTimeout = 2000
                c.readTimeout = 2500
                val text = c.inputStream.bufferedReader().readText()
                c.disconnect()
                val mac = Regex("\"mac\"\\s*:\\s*\"([0-9A-Fa-f:\\-]+)\"").find(text)?.groupValues?.get(1)
                if (!mac.isNullOrBlank()) {
                    putMac(this, b.deviceName, mac.replace("-", ":").uppercase())
                    log("mac cached ${b.label} $mac @$h")
                }
                return
            } catch (e: Exception) {
                // 换下一个候选
            }
        }
    }

    private fun intentForDevice(b: Binding): Intent {
        val deviceId = BindStore.deviceIdOf(this, b.deviceName)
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

    private fun openChoose() {
        val i = Intent(this, BindConfigActivity::class.java).apply {
            putExtra(BindStore.EXTRA_TOKEN, BindStore.TOKEN)
            putExtra(BindStore.EXTRA_WIDGET_ID, widgetId)
            putExtra(BindStore.EXTRA_MODE, BindStore.MODE_CHOOSE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY)
        }
        runCatching { startActivity(i) }
        finish()
    }

    // ---------------- 小工具 ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private fun divider(color: Int, height: Int): View = View(this).apply {
        setBackgroundColor(color)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        runCatching {
            val f = File(filesDir, "power.log")
            if (f.length() > 256_000) f.delete()
            val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            f.appendText("$ts  $msg\n")
        }
    }

    override fun onDestroy() {
        log("PowerMenu onDestroy")
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
