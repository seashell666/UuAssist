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
 * - 亮屏时每 3 秒探一次（TCP 连 3389，一两个数据包的事）；灭屏后降到 30 秒一次，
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
            if (isWifi(network)) handler.post { markNoNetwork() }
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
        val phoneIp = wifiIp()
        if (phoneIp == null) {
            // 不在局域网里：不再探测，组件保留最后一次知道的状态（变暗提示）
            markNoNetwork()
            scheduleNext(INTERVAL_SCREEN_ON)
            return
        }
        val ctx = this
        executor.execute {
            val changed = HashSet<Int>()
            runCatching { probeAll(ctx, phoneIp, changed) }
                .onFailure { Log.w(TAG, "probe err", it) }
            handler.post {
                if (changed.isNotEmpty()) UuAssistWidget.refreshAll(ctx)
                scheduleNext(if (screenOn) INTERVAL_SCREEN_ON else INTERVAL_SCREEN_OFF)
            }
        }
    }

    private fun markNoNetwork() {
        val changed = BindStore.setStale(this, true)
        val now = System.currentTimeMillis()
        // 没有局域网时不会再走 applyLan，组件只能靠这里定时重画：
        // 关机中超过 60 秒要能从"…"走到"黑底问号（未确认）"。
        if (changed.isNotEmpty() || now - lastNoNetworkRefreshAt >= NO_NETWORK_REFRESH_MS) {
            lastNoNetworkRefreshAt = now
            UuAssistWidget.refreshAll(this)
        }
    }

    /**
     * 多台电脑并行探测（TCP 3389 一把连，最坏 2 秒），连不上的再逐个重新找 IP。
     * 找 IP 要扫网段，串行做，避免几台电脑同时扫把路由器打满。
     */
    private fun probeAll(ctx: Context, phoneIp: String, changed: MutableSet<Int>) {
        val bindings = BindStore.allBindings(ctx)
        if (bindings.isEmpty()) return
        val futures = bindings.map { (id, b) ->
            val host = b.host
            val f = probePool.submit<Pair<Int, Boolean>> {
                Pair(id, host.isNotBlank() && LanProbe.probe(host))
            }
            Triple(id, b, f)
        }
        val misses = ArrayList<Pair<Int, Binding>>()
        for ((id, b, f) in futures) {
            val ok = runCatching { f.get(4, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull()?.second ?: false
            if (ok) {
                changed += BindStore.applyLan(ctx, id, true)
            } else {
                misses.add(id to b)
            }
        }
        for ((id, b) in misses) {
            // 连不上：先按已知线索重新找 IP，找到且能连上 → 开机；否则记一次失败
            val resolved = HostResolver.resolve(ctx, id, phoneIp, allowScan = true, exclude = b.host)
            changed += BindStore.applyLan(ctx, id, resolved != null)
        }
    }

    private fun isWifi(network: Network): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    /** 手机在 Wi-Fi 上的 IPv4 地址；没有 Wi-Fi 返回 null */
    private fun wifiIp(): String? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifiNet = cm.allNetworks.firstOrNull { isWifi(it) } ?: return null
        val lp: LinkProperties = cm.getLinkProperties(wifiNet) ?: return null
        for (la in lp.linkAddresses) {
            val ip = LanProbe.toIp(la.address as? java.net.Inet4Address) ?: continue
            if (ip.startsWith("127.")) continue
            return ip
        }
        return null
    }
}
