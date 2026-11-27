package com.beike.uuassist.probe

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
 * 用 TCP 连 Windows 开机就会监听的端口——3389（远程桌面）优先，备用 135/445/22。
 * 开机：连接成功，或被立刻拒绝（有回应说明机器在）；
 * 关机：所有端口都等不到回应（超时）。
 * 四个端口并行连，最坏 1.5 秒出结果。
 */
object LanProbe {

    val PORTS = intArrayOf(3389, 135, 445, 22)
    private const val CONNECT_TIMEOUT_MS = 1500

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
     * 扫整个网段，找出 3389 开着的电脑（ip → 证书 CN）。只在「已知 IP 连不上」时偶尔跑一次：
     * 64 线程并发，每台最多等 0.7 秒，整个 /24 大约 3 秒内扫完。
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
                futures.add(pool.submit(Callable { connect(ip, 3389, timeoutMs) }))
            }
            for ((idx, f) in futures.withIndex()) {
                val ok = try {
                    f.get((timeoutMs + 2500).toLong(), TimeUnit.MILLISECONDS)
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
