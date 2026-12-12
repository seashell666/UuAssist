package com.beike.uuassist.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * 局域网探测：判断「某个 IP 上的电脑现在开没开机」。
 *
 * 不用 ping：Windows 防火墙默认拦 ICMP，TOPAZ-107 就 ping 不通但明明开着。
 * 用 TCP 连电脑开机就会监听的端口：
 *  1) 8765 —— 本模块自己的电源服务，装了模块的电脑一定有，防火墙也是安装脚本显式放行的，
 *     不依赖"远程桌面有没有开""文件共享有没有开"，最可靠；
 *  2) 3389（远程桌面）/ 135 / 445 / 22 —— 系统端口，电源服务没装或没起来时的兜底。
 * 开机：连接成功，或被立刻拒绝（有回应说明机器在）；
 * 关机：所有端口都等不到回应（超时）。
 * 五个端口并行连，最坏 1.5 秒出结果。
 */
object LanProbe {

    /** 电源服务端口。只要电脑开着、服务在，这个口就一定有回应，比任何系统端口都稳 */
    const val POWER_PORT = 8765

    val PORTS = intArrayOf(POWER_PORT, 3389, 135, 445, 22)
    private const val CONNECT_TIMEOUT_MS = 1500

    /** 扫网段时每台试的端口：电源服务优先，3389 只为顺手读证书名 */
    private val SCAN_PORTS = intArrayOf(POWER_PORT, 3389)

    private val probePool: ExecutorService = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "uu-probe").apply { isDaemon = true }
    }

    enum class Result { OPEN, REFUSED, SILENT }

    fun connectResult(ip: String, port: Int, timeoutMs: Int = CONNECT_TIMEOUT_MS): Result {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), timeoutMs)
            }
            Result.OPEN
        } catch (e: java.net.NoRouteToHostException) {
            // 网络层直接说"这台机器不在"（ICMP unreachable / 网段里没人应答这个 IP）
            Result.SILENT
        } catch (e: java.net.ConnectException) {
            // 注意：Android 把 ECONNREFUSED 和 EHOSTUNREACH 都折成 ConnectException，
            // 只有 message 里明确是 refused 才是"机器在、端口没开"；
            // 其余（No route to host / EHOSTUNREACH / 超时）一律当没开机。
            val m = (e.message ?: "").lowercase()
            if (m.contains("refused") || m.contains("econnrefused")) Result.REFUSED else Result.SILENT
        } catch (e: Exception) {
            Result.SILENT
        }
    }

    /** 端口是否真的开着（扫描用：拒绝不算开） */
    fun connect(ip: String, port: Int, timeoutMs: Int = CONNECT_TIMEOUT_MS): Boolean =
        connectResult(ip, port, timeoutMs) == Result.OPEN

    /** 电脑是否开机：任一端口有回应（连上或被拒）就算开 */
    fun probe(ip: String, timeoutMs: Int = CONNECT_TIMEOUT_MS): Boolean {
        if (!isIpv4(ip)) return false
        val futures: List<Future<Result>> = PORTS.map { p ->
            probePool.submit(Callable { connectResult(ip, p, timeoutMs) })
        }
        return futures.any { f ->
            try {
                f.get((timeoutMs + 400).toLong(), TimeUnit.MILLISECONDS) != Result.SILENT
            } catch (e: Exception) {
                false
            }
        }
    }

    /**
     * 读 3389 证书里的主机名（CN）。Windows 远程桌面的自签证书 CN 就是电脑名，
     * IP 被 DHCP 换了之后，靠它在局域网里把这台电脑重新认出来。
     */
    fun readCertCn(ip: String, port: Int = 3389, timeoutMs: Int = 1500): String? {
        return try {
            val tm = arrayOf<X509TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            val sc = SSLContext.getInstance("TLS")
            sc.init(null, tm, SecureRandom())
            val s = sc.socketFactory.createSocket() as SSLSocket
            s.connect(InetSocketAddress(ip, port), timeoutMs)
            s.soTimeout = timeoutMs
            s.startHandshake()
            val cn = (s.session.peerCertificates.firstOrNull() as? X509Certificate)
                ?.subjectX500Principal?.name?.let { parseCn(it) }
            s.close()
            cn
        } catch (e: Exception) {
            null
        }
    }

    private fun parseCn(dn: String): String? {
        val m = Regex("(?:^|,)\\s*CN=([^,]+)", RegexOption.IGNORE_CASE).find(dn) ?: return null
        return m.groupValues[1].trim()
    }

    fun isIpv4(s: String): Boolean {
        val parts = s.split(".")
        if (parts.size != 4) return false
        return parts.all { p -> p.toIntOrNull() in 0..255 }
    }

    /** 从手机自己的 Wi-Fi 地址推出局域网段（按 /24 处理）：192.168.0.103 → 192.168.0 */
    fun subnetBase(phoneIp: String?): String? {
        if (phoneIp == null || !isIpv4(phoneIp)) return null
        return phoneIp.substringBeforeLast(".")
    }

    /**
     * 手机在 Wi-Fi 上的所有 IPv4 地址（当前活动网络排最前）。
     *
     * 不能只取「第一个 Wi-Fi 网络」：Wi-Fi 切换时系统会短暂保留旧的 CONNECTING 网络对象，
     * 它的 LinkProperties 还停在旧网段（比如连过别的路由器留下的 192.168.1.x）。
     * 一旦它排在真正连着的网络前面，后面按网段推导的候选 IP 和扫网段都会跑偏，
     * 电脑明明开着也永远探不到 —— 这就是「方块一直是黑的」的真正原因。
     *
     * 绑定对话框、电源菜单、探测服务统一走这里，避免各自取到过期的网段。
     */
    fun wifiIps(ctx: Context): List<String> {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        fun isWifi(net: android.net.Network): Boolean =
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val out = LinkedHashSet<String>()
        val active = cm.activeNetwork
        if (active != null && isWifi(active)) collectIpv4(cm.getLinkProperties(active), out)
        val others = cm.allNetworks
            .filter { it != active && isWifi(it) }
            .sortedByDescending { ncScore(cm.getNetworkCapabilities(it)) }
        for (n in others) collectIpv4(cm.getLinkProperties(n), out)
        return out.toList()
    }

    /** 网络可信度：验证过外网 > 声称能上网；把切换残留的旧网络排到后面 */
    private fun ncScore(nc: NetworkCapabilities?): Int {
        if (nc == null) return 0
        var s = 0
        if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) s += 4
        if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) s += 2
        return s
    }

    private fun collectIpv4(lp: LinkProperties?, out: MutableSet<String>) {
        if (lp == null) return
        for (la in lp.linkAddresses) {
            val ip = toIp(la.address as? java.net.Inet4Address) ?: continue
            if (ip.startsWith("127.") || ip.startsWith("169.254.")) continue
            out.add(ip)
        }
    }

    /**
     * 扫整个网段，找出开着的电脑（ip → 3389 证书里的主机名，读不到就是空串）。
     * 每台先试电源服务 8765、再试远程桌面 3389：电脑没开远程桌面时，也能靠电源服务认出来。
     * 只在「已知 IP 连不上」时偶尔跑一次：64 线程并发，每台最多等 0.7 秒，整个 /24 大约 3 秒内扫完。
     */
    fun scanSubnet(base: String, timeoutMs: Int = 700, onHost: ((String) -> Unit)? = null): Map<String, String> {
        val pool: ExecutorService = Executors.newFixedThreadPool(64) { r ->
            Thread(r, "uu-scan").apply { isDaemon = true }
        }
        val found = ArrayList<String>()
        try {
            val futures = ArrayList<Future<Boolean>>()
            for (i in 1 until 255) {
                val ip = "$base.$i"
                futures.add(pool.submit(Callable {
                    SCAN_PORTS.any { connect(ip, it, timeoutMs) }
                }))
            }
            for ((idx, f) in futures.withIndex()) {
                val ok = try {
                    // 每台要多试 SCAN_PORTS 个端口，等待上限跟着放大，别把慢机器提前判死
                    f.get((timeoutMs.toLong() * SCAN_PORTS.size + 2500), TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    false
                }
                if (ok) {
                    val ip = "$base.${idx + 1}"
                    found.add(ip)
                    onHost?.invoke(ip)
                }
            }
        } finally {
            pool.shutdownNow()
        }
        val out = LinkedHashMap<String, String>()
        for (ip in found) out[ip] = readCertCn(ip) ?: ""
        return out
    }

    fun isPrivate(ip: String): Boolean {
        val p = ip.split(".")
        if (p.size != 4) return false
        val a = p[0].toIntOrNull() ?: return false
        val b = p[1].toIntOrNull() ?: return false
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
    }

    fun toIp(a: Inet4Address?): String? {
        return a?.hostAddress?.takeIf { isIpv4(it) }
    }
}
