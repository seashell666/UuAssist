package com.beike.uuassist.probe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.beike.uuassist.BindStore
import com.beike.uuassist.Binding
import com.beike.uuassist.R
import com.beike.uuassist.widget.UuAssistWidget
import java.util.concurrent.Executors

/**
 * 局域网探测前台服务：不开 UU 远程、不开模块界面，组件也能几秒内跟上电脑开关机。
 *
 * 怎么做到低能耗：
 * - 亮屏时每 3 秒探一次（TCP 连 8765 电源服务 / 3389，一两个数据包的事）；灭屏后降到 30 秒一次，
 *   系统真睡下去时定时器根本不跑，相当于零消耗；一亮屏立刻探一次，所以看到的就是最新状态。
 * - 电源动作下发后额外插一次 5 秒后的探测，关机/开机结果更快落下来。
 * - 不持任何 wake lock，不刷 GPS、不扫 Wi-Fi。
 * - 只有「已知 IP 连不上」时才会偶尔扫一次网段找电脑（十分钟最多一次）。
 *
 * 状态来源优先级在 BindStore.applyEffective：局域网探测 > UU 列表页正在前台时的说法 > 最后一次知道的状态。
 */
class ProbeService : Service() {

    companion object {
        private const val TAG = "UuAssist"
        private const val CHANNEL_ID = "probe"
        private const val NOTIF_ID = 1001
        const val ACTION_PROBE_NOW = "com.beike.uuassist.PROBE_NOW"
        private const val EXTRA_DELAY_MS = "probe_delay_ms"
        const val INTERVAL_SCREEN_ON = 3_000L
        const val INTERVAL_SCREEN_OFF = 30_000L
        /** 没有局域网时也要隔一会儿重画组件，让"关机中"到"未确认"的时间门槛能自己走到 */
        private const val NO_NETWORK_REFRESH_MS = 15_000L
        private const val TARGET_PKG = "com.netease.uuremote"

        /** 本进程里服务是否活着。开机后 MIUI 常把「后台起前台服务」拦掉，
         *  这时靠 root 直接让系统去起（root 起的服务不受后台限制）。 */
        @Volatile
        private var alive = false

        /** 有绑定才拉起服务；没有绑定就别白跑 */
        fun ensureStarted(ctx: Context) {
            if (!BindStore.hasBindings(ctx)) return
            if (alive) return
            runCatching {
                ContextCompat.startForegroundService(ctx, Intent(ctx, ProbeService::class.java))
            }.onFailure {
                Log.w(TAG, "start service err: ${it.message}, fallback to root")
                startViaRoot()
            }
            // 系统静默拦下（不抛异常也不起服务）时的二次兜底：1.2 秒后还没活就走 root
            Handler(Looper.getMainLooper()).postDelayed({
                if (!alive) startViaRoot()
            }, 1200)
        }

        /** 让 root 去起服务。su 已在 RootKeeper 里授权为 allow + 静默。 */
        private fun startViaRoot() {
            Thread {
                runCatching {
                    val p = Runtime.getRuntime().exec(
                        arrayOf("su", "-c", "am start-foreground-service -n com.beike.uuassist/.probe.ProbeService")
                    )
                    p.waitFor()
                    Log.i(TAG, "root start exit=${p.exitValue()} alive=$alive")
                }.onFailure { Log.w(TAG, "root start err: ${it.message}") }
            }.start()
        }

        /**
         * 电源动作下发后立刻排一次探测：不用等下一个 3 秒周期，关机/开机结果更快落下来。
         * 如果服务已经活着，就只改下一次 tick 的时间；没活着则顺带拉起。
         */
        fun requestProbe(ctx: Context, delayMs: Long) {
            if (!BindStore.hasBindings(ctx)) return
            runCatching {
                ContextCompat.startForegroundService(
                    ctx,
                    Intent(ctx, ProbeService::class.java)
                        .setAction(ACTION_PROBE_NOW)
                        .putExtra(EXTRA_DELAY_MS, delayMs)
                )
            }.onFailure {
                Log.w(TAG, "request probe err: ${it.message}")
                startViaRoot()
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "uu-resolve").apply { isDaemon = true } }
    /** 多台电脑的 TCP 探测并行跑，别让第二台等第一台的超时 */
    private val probePool = Executors.newFixedThreadPool(4) { r -> Thread(r, "uu-probe").apply { isDaemon = true } }
    private var screenOn = true
    private var receiversRegistered = false
    private var lastNoNetworkRefreshAt = 0L
    private var lastBusyRefreshAt = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> { screenOn = true; scheduleNext(0) }
                Intent.ACTION_SCREEN_OFF -> screenOn = false
            }
        }
    }

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (isWifi(network)) scheduleNext(300)
        }

        override fun onLost(network: Network) {
            if (isWifi(network)) handler.post {
                if (LanProbe.wifiIps(this@ProbeService).isEmpty()) markNoNetwork() else scheduleNext(300)
            }
        }
    }

    private val tick = Runnable { runCatching { onTick() }.onFailure { Log.w(TAG, "tick err", it) } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        alive = true
        Log.i(TAG, "ProbeService onCreate")
        startForegroundSafely()
        // 覆盖安装后组件 id 可能被换掉，先把旧记录接到新组件上，再开始探测
        runCatching { UuAssistWidget.adoptOrphans(this) }
        // 进程被系统杀掉重启后，组件画面上可能还停在旧状态；起来先按本地记录重画一遍，
        // 不然这一轮探测如果"状态没变化"，组件就永远对不上（比如 105 已经在线、组件还是上次的黑叉）
        runCatching { UuAssistWidget.refreshAll(this) }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        screenOn = pm.isInteractive
        registerReceivers()
        RootKeeper.applyAsync(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!BindStore.hasBindings(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_PROBE_NOW) {
            scheduleNext(intent.getLongExtra(EXTRA_DELAY_MS, 0L).coerceAtLeast(0L))
        } else {
            scheduleNext(300)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        unregisterReceivers()
        alive = false
        Log.i(TAG, "ProbeService onDestroy")
        super.onDestroy()
    }

    private fun startForegroundSafely() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.probe_channel), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
        }
        val launch = packageManager.getLaunchIntentForPackage(TARGET_PKG)
        val pi = launch?.let {
            PendingIntent.getActivity(
                this, 0, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_probe)
            .setContentTitle(getString(R.string.probe_notif_title))
            .setContentText(getString(R.string.probe_notif_text))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pi)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else 0
        runCatching { ServiceCompat.startForeground(this, NOTIF_ID, notif, type) }
            .onFailure { Log.w(TAG, "startForeground err: ${it.message}") }
    }

    private fun registerReceivers() {
        if (receiversRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                netCallback
            )
        }.onFailure { Log.w(TAG, "net callback err: ${it.message}") }
        receiversRegistered = true
    }

    private fun unregisterReceivers() {
        if (!receiversRegistered) return
        runCatching { unregisterReceiver(screenReceiver) }
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        runCatching { cm.unregisterNetworkCallback(netCallback) }
        receiversRegistered = false
    }

    private fun scheduleNext(delayMs: Long) {
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, delayMs)
    }

    private fun onTick() {
        if (!BindStore.hasBindings(this)) { stopSelf(); return }
        val phoneIps = LanProbe.wifiIps(this)
        if (phoneIps.isEmpty()) {
            // 没连 Wi-Fi（走流量）：不在家里局域网，全部显示"不知道"，不再探测
            markNoNetwork()
            scheduleNext(INTERVAL_SCREEN_ON)
            return
        }
        val ctx = this
        executor.execute {
            val changed = HashSet<Int>()
            runCatching { probeAll(ctx, phoneIps, changed) }
                .onFailure { Log.w(TAG, "probe err", it) }
            handler.post {
                val now = System.currentTimeMillis()
                // 关机挂起中（… / ?）要靠定时重画让"60 秒没确认 → 黑底问号"自己走到位
                val busyTick = now - lastBusyRefreshAt >= NO_NETWORK_REFRESH_MS &&
                    BindStore.allBindings(ctx).values.any { it.busy.isNotBlank() }
                if (changed.isNotEmpty() || busyTick) {
                    lastBusyRefreshAt = now
                    UuAssistWidget.refreshAll(ctx)
                }
                scheduleNext(if (screenOn) INTERVAL_SCREEN_ON else INTERVAL_SCREEN_OFF)
            }
        }
    }

    private fun markNoNetwork() {
        // 不在局域网里时所有组件都是「不知道」，不是"上次看到的状态"
        val changed = BindStore.markAway(this, BindStore.allBindings(this).keys)
        val now = System.currentTimeMillis()
        // 没有局域网时不会再走 applyLan，组件只能靠这里定时重画：
        // 关机中超过 60 秒要能从"…"走到"黑底问号（未确认）"。
        if (changed.isNotEmpty() || now - lastNoNetworkRefreshAt >= NO_NETWORK_REFRESH_MS) {
            lastNoNetworkRefreshAt = now
            UuAssistWidget.refreshAll(this)
        }
    }

    /**
     * 多台电脑并行探测（TCP 8765/3389 一把连，最坏 2 秒），连不上的再逐个重新找 IP。
     * 找 IP 要扫网段，串行做，避免几台电脑同时扫把路由器打满。
     *
     * 先分两类：
     * - 这台电脑的已知地址和手机当前 Wi-Fi 在同一网段 → 在家里局域网，正常探测；
     * - 不在同一网段（连了别人家的 Wi-Fi / 走流量）→ 探不到也证明不了什么，
     *   不去探、不去扫别人家的网段、不改地址，一律标成"不知道"。
     */
    private fun probeAll(ctx: Context, phoneIps: List<String>, changed: MutableSet<Int>) {
        val bindings = BindStore.allBindings(ctx)
        if (bindings.isEmpty()) return
        val phoneBases = phoneIps.mapNotNull { LanProbe.subnetBase(it) }.toSet()
        val home = ArrayList<Pair<Int, Binding>>()
        val away = ArrayList<Int>()
        for ((id, b) in bindings) {
            if (phoneBases.isNotEmpty() && onHomeLan(ctx, b, phoneBases)) home.add(id to b) else away.add(id)
        }
        if (away.isNotEmpty()) changed += BindStore.markAway(ctx, away)
        if (home.isEmpty()) return

        val futures = home.map { (id, b) ->
            val host = b.host
            val f = probePool.submit<Pair<Int, Boolean>> {
                Pair(id, host.isNotBlank() && LanProbe.probe(host))
            }
            Triple(id, b, f)
        }
        val portOk = HashMap<Int, Boolean>()
        for ((id, _, f) in futures) {
            portOk[id] = runCatching { f.get(4, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull()?.second ?: false
        }
        // 端口有回应 → 直接算开机；端口全没回应 → 主动刷新 ARP 再判一次（区分"端口被防火墙拦"和"真关机"）
        // 同一台电脑可能有多个组件（多条绑定），同一轮里 ARP 只刷一次
        val arpHit = HashMap<String, Boolean>()
        val misses = ArrayList<Pair<Int, Binding>>()
        for ((id, b) in home) {
            val mac = BindStore.macOf(ctx, b.deviceName)
            val portOkOne = portOk[id] ?: false
            val alive = b.host.isNotBlank() &&
                (portOkOne || arpHit.getOrPut(b.host) { LanProbe.freshArpAlive(b.host, mac) })
            if (alive) {
                changed += BindStore.applyLan(ctx, id, true)
            } else {
                Log.i(TAG, "probe miss ${b.label} host=${b.host} port=$portOkOne mac=$mac")
                misses.add(id to b)
            }
        }
        for ((id, b) in misses) {
            // 连不上：先按已知线索重新找 IP，找到且能连上 → 开机；否则记一次失败
            val resolved = HostResolver.resolve(ctx, id, phoneIps, allowScan = true, exclude = b.host)
            changed += BindStore.applyLan(ctx, id, resolved != null)
        }
    }

    /**
     * 这台电脑的已知地址是否落在手机当前 Wi-Fi 的网段里。
     * 不在同一网段 = 手机连的是别人家的 Wi-Fi / 根本不在家里局域网。
     */
    private fun onHomeLan(ctx: Context, b: Binding, phoneBases: Set<String>): Boolean {
        val hosts = ArrayList<String>()
        if (LanProbe.isIpv4(b.host)) hosts.add(b.host)
        BindStore.getProfile(ctx, b.deviceName)?.host?.takeIf { LanProbe.isIpv4(it) }?.let { hosts.add(it) }
        if (b.certCn.isNotBlank()) {
            BindStore.lanHosts(ctx).filter { it.value.equals(b.certCn, ignoreCase = true) }.keys.forEach { hosts.add(it) }
        }
        return hosts.any { LanProbe.subnetBase(it) in phoneBases }
    }

    private fun isWifi(network: Network): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }
}
