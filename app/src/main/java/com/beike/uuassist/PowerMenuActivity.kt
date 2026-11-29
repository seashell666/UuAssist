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
import android.view.WindowManager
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
 * - 电源动作点下就收掉菜单，改成底部半透明小胶囊提示；不挡桌面、不抢焦点
 * - 关机 / 重启 / 唤醒一旦点下就先把组件落成「…」，请求在后台跑
 * - 确认关机后组件回到旧版黑底灰叉，最醒目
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
    private var toastMode = false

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
        val offPending = b.busy == Binding.BUSY_OFF
        // 关机中，但手机已经离开家里局域网，超过 60 秒还没确认：显示"未确认"，不锁成永远正在关机。
        val offUnconfirmed = offPending && b.stale &&
            now - b.busyAt >= Binding.OFF_UNCONFIRMED_MS
        // 关机挂起期间一直锁住电源动作，直到探测确认离线/在线；重启/唤醒沿用 150 秒。
        val busy = offPending ||
            (b.busy.isNotBlank() && now - b.busyAt < Binding.BUSY_TIMEOUT_MS)
        val isOn = b.state == Binding.STATE_ON && !b.stale
        val note = b.notice

        val status = when {
            offPending && !b.offAcked -> "关机指令未确认"
            offPending && offUnconfirmed -> "已发关机，未确认"
            offPending -> "正在关机，等确认"
            busy -> "正在执行…"
            b.state == Binding.STATE_ON && note.isNotBlank() -> "电脑开着 · $note"
            b.state == Binding.STATE_ON && b.stale -> "电脑开着（上次看到）"
            b.state == Binding.STATE_ON -> "电脑开着"
            b.state == Binding.STATE_OFF && b.stale -> "电脑关着（上次看到）"
            b.state == Binding.STATE_OFF -> "电脑关着"
            else -> "还没确认状态"
        }
        val hostText = if (b.host.isBlank()) "IP 待识别" else b.host
        val statusColor = when {
            offPending || busy -> UiKit.PURPLE_DEEP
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
        // "上次关机没成功"只提示这一次，别每次打开菜单都挂着一句旧话。
        if (note.isNotBlank()) {
            BindStore.update(this, widgetId) { it.notice = "" }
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
            showResult(UiKit.Tone.ERROR, "找不到 ${b.label} 的 IP")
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
            it.offAcked = false
            it.notice = ""
        }
        UuAssistWidget.refreshAll(this)
        prepareToastMode()
        UiKit.capsuleToast(this, "正在下发$actionName…", UiKit.Tone.PROGRESS)
        ProbeService.requestProbe(this, 5_000)

        pool.execute {
            // 关机前确保 MAC 已缓存；否则电脑关了以后，下次「开机」就没有魔术包地址
            if (macOf(this, b.deviceName).isNullOrBlank()) fetchMac(b)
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
                    it.offAcked = action == Binding.BUSY_OFF
                }
                UuAssistWidget.refreshAll(this)
                ProbeService.requestProbe(this, 3_000)
                handler.post {
                    showResult(UiKit.Tone.OK, "${actionName}指令已下发")
                }
            } else {
                if (action == Binding.BUSY_OFF) {
                    // 关机请求没送达/没回包，人可能已经在路上：
                    // 不能退回金色假装"电脑还开着"，保持"关机未确认"，让人回家后靠探测收尾。
                    BindStore.update(this, widgetId) {
                        it.state = Binding.STATE_OFF
                        it.stale = false
                        it.busy = Binding.BUSY_OFF
                        it.failStreak = 0
                        it.offAcked = false
                        it.notice = ""
                    }
                    UuAssistWidget.refreshAll(this)
                    handler.post {
                        showResult(UiKit.Tone.ERROR, "没连上 ${b.label} 的电源服务，关机未确认")
                    }
                } else {
                    BindStore.update(this, widgetId) {
                        it.state = prevState
                        it.stale = prevStale
                        it.busy = prevBusy
                        it.busyAt = prevBusyAt
                        it.failStreak = prevFail
                        it.offAcked = false
                        it.notice = ""
                    }
                    UuAssistWidget.refreshAll(this)
                    handler.post {
                        showResult(UiKit.Tone.ERROR, "没连上 ${b.label} 的电源服务")
                    }
                }
            }
        }
    }

    private fun doWake(b: Binding) {
        val mac = macOf(this, b.deviceName)
        if (mac.isNullOrBlank()) {
            showResult(
                UiKit.Tone.ERROR,
                "还不知道 ${b.label} 的网卡地址"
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
            it.offAcked = false
            it.notice = ""
        }
        UuAssistWidget.refreshAll(this)
        prepareToastMode()
        UiKit.capsuleToast(this, "正在唤醒 ${b.label}…", UiKit.Tone.PROGRESS)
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
                    showResult(UiKit.Tone.OK, "唤醒包已发出")
                } else {
                    showResult(UiKit.Tone.ERROR, "唤醒包发送失败")
                }
            }
        }
    }

    /** 电源动作一开始，就把居中菜单收掉，改走底部小胶囊；桌面触摸直接穿透 */
    private fun prepareToastMode() {
        if (toastMode) return
        toastMode = true
        dialog?.setOnDismissListener(null)
        runCatching { dialog?.dismiss() }
        dialog = null
        runCatching {
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            // 把整块透明 Activity 缩到 1×1，桌面上只剩底部那颗小胶囊；
            // 这样弹提示的 3 秒里，桌面图标和滑动都照常能点。
            window.setLayout(1, 1)
            val lp = window.attributes
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = 0
            lp.y = 0
            window.attributes = lp
        }
    }

    private fun showResult(tone: UiKit.Tone, text: String) {
        if (isFinishing || isDestroyed) return
        prepareToastMode()
        UiKit.capsuleToast(this, text, tone)
        handler.postDelayed({ finish() }, 80)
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
