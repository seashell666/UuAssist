package com.beike.uuassist.probe

import android.content.Context
import android.util.Log
import com.beike.uuassist.BindStore
import com.beike.uuassist.Binding

/**
 * 「设备名 → 局域网 IP」的自动发现。
 *
 * UU 远程里显示的名字（TOPAZ-107、SHELL-105）是用户起的别名，不是电脑主机名，
 * 所以不能靠名字解析。按可靠程度依次试：
 *  1. 绑定时用户填的 IP / 上次探测成功的 IP
 *  2. 电脑档案里存的 IP（绑定记录被写坏时，档案这份往往还是对的）
 *  3. UU 远程本地缓存里记的这台设备的局域网 IP（钩子从 UU 进程里读出来回传的）
 *  4. 名字末尾的数字当 IP 末段（TOPAZ-107 → 192.168.0.107），连得上才算
 *  5. 上次扫到的主机里，3389 证书主机名跟这台电脑一致的那台（IP 被 DHCP 换了的情况）
 *  6. 都不行再扫一次整个网段（限频，十分钟最多一次）：只认证书主机名对得上、
 *     或扫描结果里主机名带这台电脑名的，不做"只剩一台就猜它"的兜底
 */
object HostResolver {

    private const val TAG = "UuAssist"
    const val RESOLVE_MIN_INTERVAL_MS = 60_000L
    const val SCAN_MIN_INTERVAL_MS = 10 * 60_000L

    private val suffixRegex = Regex("-(\\d{1,3})$")

    /** 返回能连通的 IP；找不到返回 null。会把找到的 IP / 证书名写回绑定。
     *  [exclude] 是刚刚已经探测失败过的 IP，不再重复试。 */
    fun resolve(ctx: Context, widgetId: Int, phoneIps: List<String>, allowScan: Boolean, exclude: String? = null): String? {
        val b = BindStore.getBinding(ctx, widgetId) ?: return null
        // 这台电脑的网卡地址（唤醒时缓存的）：ARP 里对不上就说明这个 IP 是别的设备
        val expectMac = BindStore.macOf(ctx, b.deviceName)
        // 手机可能同时挂着多个 Wi-Fi（双 WLAN 加速），每个网段都算候选
        val bases = phoneIps.mapNotNull { LanProbe.subnetBase(it) }.distinct()
        val now = System.currentTimeMillis()
        val candidates = LinkedHashSet<String>()

        if (LanProbe.isIpv4(b.host) && b.host != exclude) candidates.add(b.host)
        // 电脑档案里存的 IP：绑定记录被写坏（比如手机曾在别的网段，名字末尾数字被拼成
        // 172.0.0.105）时，档案里那份往往还是对的，先用它纠回来
        BindStore.getProfile(ctx, b.deviceName)?.host
            ?.takeIf { LanProbe.isIpv4(it) && it != exclude }?.let { candidates.add(it) }
        BindStore.deviceInfo(ctx, b.deviceName)?.ip?.takeIf { LanProbe.isIpv4(it) && LanProbe.isPrivate(it) }
            ?.let { candidates.add(it) }
        val suffix = suffixRegex.find(b.deviceName.trim())?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 1..254 }
        if (suffix != null) {
            for (base in bases) {
                val ip = "$base.$suffix"
                if (ip != exclude) candidates.add(ip)
            }
        }
        // 证书主机名相同的已知主机（IP 变了的情况）
        if (b.certCn.isNotBlank()) {
            BindStore.lanHosts(ctx).filter { it.value.equals(b.certCn, ignoreCase = true) }
                .forEach { candidates.add(it.key) }
        }

        for (ip in candidates) {
            // hostAlive：端口有回应，或 ARP 表里这台 IP 的 MAC 对得上这台电脑（同一局域网里有回应）
            if (LanProbe.hostAlive(ip, expectMac)) {
                confirm(ctx, widgetId, ip)
                return ip
            }
        }

        // 已知的都不通，才扫网段（限频，十分钟最多一次；每个网段都扫一遍）
        if (!allowScan || bases.isEmpty()) return null
        if (now - b.lastResolveAt < SCAN_MIN_INTERVAL_MS) return null
        BindStore.update(ctx, widgetId) { it.lastResolveAt = now }
        val allHosts = LinkedHashMap<String, String>()
        for (base in bases) {
            Log.i(TAG, "scan subnet $base for ${b.deviceName}")
            val hosts = LanProbe.scanSubnet(base)
            if (hosts.isNotEmpty()) {
                BindStore.saveLanHosts(ctx, (BindStore.lanHosts(ctx) + hosts))
                allHosts.putAll(hosts)
            }
            Log.i(TAG, "scan found ${hosts.entries.joinToString(",") { "${it.key}=${it.value.ifBlank { "?" }}" }}")
        }

        val boundHosts = BindStore.allBindings(ctx).filterKeys { it != widgetId }.values.map { it.host }.toSet()

        // 扫过一遍之后，ARP 表里会有这个网段所有活着的设备。知道电脑的网卡地址就按 MAC 认人：
        // 哪怕 IP 被 DHCP 换了、电脑没开远程桌面，也能直接认出来
        if (!expectMac.isNullOrBlank()) {
            val arp = LanProbe.arpTable()
            val hit = arp.values.firstOrNull {
                it.complete && it.mac.equals(expectMac.trim().lowercase(), true) && it.ip !in boundHosts
            }
            if (hit != null && bases.contains(LanProbe.subnetBase(hit.ip))) {
                Log.i(TAG, "scan mac match ${hit.ip} mac=$expectMac for ${b.deviceName}")
                confirm(ctx, widgetId, hit.ip)
                return hit.ip
            }
        }

        val named = allHosts.filter { it.value.isNotBlank() }
        // 只认"证书主机名对得上"或"名字里带这台电脑名"的；不做"只剩一台就猜它"的兜底 ——
        // 那会在电脑关机后把网段里别的电脑（比如 192.168.0.27）认成它，组件就误显示开着。
        val pick = named.entries.firstOrNull { b.certCn.isNotBlank() && it.value.equals(b.certCn, ignoreCase = true) }?.key
            ?: named.entries.firstOrNull { b.deviceName.contains(it.value, ignoreCase = true) }?.key
        if (pick != null && pick !in boundHosts && LanProbe.hostAlive(pick, expectMac)) {
            confirm(ctx, widgetId, pick)
            return pick
        }
        return null
    }

    /** 记下找到的 IP；3389 证书主机名第一次拿到就存起来，以后 IP 变了靠它找回 */
    private fun confirm(ctx: Context, widgetId: Int, ip: String) {
        BindStore.update(ctx, widgetId) { b ->
            b.host = ip
            if (b.certCn.isBlank()) b.certCn = LanProbe.readCertCn(ip) ?: ""
        }
    }

    fun nameSuffix(name: String): Int? =
        suffixRegex.find(name.trim())?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..254 }

    fun sameHost(a: Binding?, b: Binding?): Boolean = a != null && b != null && a.host.isNotBlank() && a.host == b.host
}
