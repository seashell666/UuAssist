package com.beike.uuassist

import android.app.Activity
import android.app.Dialog
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.beike.uuassist.probe.LanProbe
import com.beike.uuassist.probe.ProbeService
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
 * 点桌面组件弹出来的「这台电脑能干什么」。
 *
 * 0.3.6 的交互：
 * - 卡片在屏幕正中央，米白纸底 + 暖紫，和日刻一个色系；点卡片外任意位置关闭
 * - 没有底部取消行，也没有「5 秒内取消」的倒计时
 * - 关机 / 重启 / 唤醒一旦点下就先把组件落成「…」，请求在后台跑
 * - 结果卡片停 2.5 秒后 0.5 秒淡出，不挡着人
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

    private data class MenuItem(
        val title: String,
        val sub: String,
        val badge: String,
        val badgeBg: Int,
        val badgeFg: Int,
        val enabled: Boolean,
        val run: () -> Unit
    )

    private val pool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "power").apply { isDaemon = true }
    }
    private val handler = Handler(Looper.getMainLooper())
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private var binding: Binding? = null
    private var dialog: Dialog? = null
    private var card: LinearLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showMenu(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dialog?.setOnDismissListener(null)
        runCatching { dialog?.dismiss() }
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
        val statusColor = when {
            busy -> UiKit.PURPLE_DEEP
            isOn -> UiKit.GREEN
            b.state == Binding.STATE_OFF -> UiKit.RED_DK
            else -> UiKit.INK3
        }

        val content = UiKit.card(this)
        card = content

        // 标题行：短名 + 换一台
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(UiKit.title(this, b.label), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val change = UiKit.textAction(this, "换一台") { if (!busy) openChoose() }
        if (busy) {
            change.alpha = 0.35f
            change.isEnabled = false
        }
        head.addView(change)
        content.addView(head)

        // 状态行：小圆点 + 「电脑开着 · 192.168.0.105」
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(this@PowerMenuActivity, 5), 0, 0)
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                setShape(GradientDrawable.OVAL)
                setColor(statusColor)
            }
        }
        statusRow.addView(dot, LinearLayout.LayoutParams(UiKit.dp(this, 7), UiKit.dp(this, 7)))
        statusRow.addView(TextView(this).apply {
            text = "$status · $hostText"
            setTextColor(UiKit.INK3)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11.5f)
            includeFontPadding = false
            setPadding(UiKit.dp(this@PowerMenuActivity, 7), 0, 0, 0)
        })
        content.addView(statusRow)

        content.addView(UiKit.spacer(this, 10))
        content.addView(UiKit.divider(this))

        val items = listOf(
            MenuItem(
                "开机（远程唤醒）", "给电脑发网络唤醒包", "开",
                UiKit.LILAC, UiKit.PURPLE_DEEP,
                !busy && !isOn
            ) { doWake(b) },
            MenuItem(
                "关机", "让电脑马上关机", "关",
                UiKit.RED_WASH, UiKit.RED_DK,
                !busy && isOn
            ) { doPower(b, "off", "关机") },
            MenuItem(
                "重启", "让电脑马上重启", "重",
                UiKit.GOLD_WASH, UiKit.GOLD_DEEP,
                !busy && isOn
            ) { doPower(b, "reboot", "重启") },
            MenuItem(
                "去 UU 里控制", "打开这台电脑的 UU 设备页", "UU",
                UiKit.LILAC2, UiKit.PURPLE_DEEP,
                true
            ) {
                runCatching { startActivity(intentForDevice(b)) }
                finish()
            }
        )

        items.forEachIndexed { index, item ->
            if (index > 0) content.addView(UiKit.divider(this))
            content.addView(
                UiKit.itemRow(
                    this,
                    item.badge, item.badgeBg, item.badgeFg,
                    item.title, item.sub, item.enabled, item.run
                )
            )
        }

        dialog = UiKit.showDialog(this, content).also { d ->
            d.setOnDismissListener { finish() }
        }

        // 电脑开着时顺手把 MAC 缓存下来，等它关机后才能被唤醒（后台，不挡界面）
        if (isOn && macOf(this, b.deviceName).isNullOrBlank()) {
            pool.execute { fetchMac(b) }
        }
    }

    // ---------------- 电源动作 ----------------

    private fun doPower(b: Binding, action: String, actionName: String) {
        val candidates = hostCandidates(b)
        if (candidates.isEmpty()) {
            showResult(UiKit.Tone.ERROR, "找不到 ${b.label} 的 IP", "先在登记窗里填一下局域网 IP")
            return
        }
        val prevState = b.state
        val prevStale = b.stale
        val prevBusy = b.busy
        val prevBusyAt = b.busyAt
        val prevFail = b.failStreak

        // 点下就先落成「关 + 进行中」：锁屏再亮也不会弹回黄色
        BindStore.update(this, widgetId) {
            it.state = Binding.STATE_OFF
            it.stale = false
            it.busy = action
            it.busyAt = System.currentTimeMillis()
            it.failStreak = 0
        }
        UuAssistWidget.refreshAll(this)
        card?.let {
            UiKit.notice(
                it, UiKit.Tone.PROGRESS,
                "正在给 ${b.label} 下发$actionName",
                "请求在后台发送，不用等这个卡片"
            )
        }
        UiKit.fitDialog(this, dialog)
        ProbeService.requestProbe(this, 5_000)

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
                    it.state = Binding.STATE_OFF
                    it.stale = false
                    it.busy = action
                    it.busyAt = System.currentTimeMillis()
                    it.failStreak = 0
                }
                UuAssistWidget.refreshAll(this)
                ProbeService.requestProbe(this, 3_000)
                handler.post {
                    val sub = if (action == "off") {
                        "电脑即将关机，方块会自动变成关闭状态"
                    } else {
                        "电脑即将重启，方块会先变黑再自己变亮"
                    }
                    showResult(UiKit.Tone.OK, "${actionName}指令已下发", sub)
                }
            } else {
                BindStore.update(this, widgetId) {
                    it.state = prevState
                    it.stale = prevStale
                    it.busy = prevBusy
                    it.busyAt = prevBusyAt
                    it.failStreak = prevFail
                }
                UuAssistWidget.refreshAll(this)
                handler.post {
                    val sub = if (b.host == "192.168.0.105" || b.label == "105") {
                        "105 还没装电源服务；要在电脑上装一次才能关机/重启"
                    } else {
                        "检查电脑是否开着、IP 是否正确、电源服务是否在跑"
                    }
                    showResult(UiKit.Tone.ERROR, "没连上 ${b.label} 的电源服务", sub)
                }
            }
        }
    }

    private fun doWake(b: Binding) {
        val mac = macOf(this, b.deviceName)
        if (mac.isNullOrBlank()) {
            showResult(
                UiKit.Tone.ERROR,
                "还不知道 ${b.label} 的网卡地址",
                "电脑开着时点一次方块会自动取；或先在电脑上装一次电源服务"
            )
            return
        }
        val hosts = hostCandidates(b)
        val prevState = b.state
        val prevBusy = b.busy
        val prevBusyAt = b.busyAt

        BindStore.update(this, widgetId) {
            it.state = Binding.STATE_OFF
            it.stale = false
            it.busy = Binding.BUSY_WAKE
            it.busyAt = System.currentTimeMillis()
            it.failStreak = 0
        }
        UuAssistWidget.refreshAll(this)
        card?.let {
            UiKit.notice(
                it, UiKit.Tone.PROGRESS,
                "正在唤醒 ${b.label}",
                "已经发出网络唤醒包，等电脑自己起来"
            )
        }
        UiKit.fitDialog(this, dialog)
        ProbeService.requestProbe(this, 5_000)

        pool.execute {
            val ok = sendWol(mac, hosts)
            log("wake ${b.label} mac=$mac targets=$hosts ok=$ok")
            if (!ok) {
                BindStore.update(this, widgetId) {
                    it.state = prevState
                    it.busy = prevBusy
                    it.busyAt = prevBusyAt
                }
                UuAssistWidget.refreshAll(this)
            }
            handler.post {
                if (ok) {
                    showResult(
                        UiKit.Tone.OK,
                        "唤醒包已发出",
                        "电脑启动后，这个方块会自己变亮"
                    )
                } else {
                    showResult(
                        UiKit.Tone.ERROR,
                        "唤醒包发送失败",
                        "检查手机和电脑是否在同一个 Wi-Fi，或电脑是否开了网络唤醒"
                    )
                }
            }
        }
    }

    private fun showResult(tone: UiKit.Tone, title: String, sub: String) {
        if (isFinishing || isDestroyed) return
        val c = card ?: return
        UiKit.notice(c, tone, title, sub)
        UiKit.fitDialog(this, dialog)
        UiKit.autoFade(dialog, c, 2_500, 500) { finish() }
    }

    // ---------------- 网络 ----------------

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
        dialog?.setOnDismissListener(null)
        handler.removeCallbacksAndMessages(null)
        runCatching { pool.shutdown() }
        super.onDestroy()
    }
}
