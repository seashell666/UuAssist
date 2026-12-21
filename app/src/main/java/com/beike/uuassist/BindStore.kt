package com.beike.uuassist

import android.content.Context
import com.beike.uuassist.probe.LanProbe
import org.json.JSONObject

/**
 * 一台受控电脑的桌面绑定记录（一个桌面组件一条）。
 *
 * @param deviceName UU 远程里的原始设备名（匹配用，不改）
 * @param label 组件上显示的自定义名称（用户可改成 107 这种短名）
 * @param state 组件当前显示的状态："on" 开机 / "off" 关机 / "unknown" 还不知道
 * @param stale 手机不在局域网里时为 true：组件显示的是最后一次知道的状态（颜色变暗）
 * @param host 这台电脑的局域网 IP（探测目标）
 * @param certCn 电脑 3389 端口证书里的主机名；IP 变了之后靠它在局域网里重新找回
 * @param uuOnline / uuAt UU 远程列表页最近一次说的在线/离线，以及说的时间
 * @param lanOnline / lanAt 局域网探测最近一次结果和时间
 * @param failStreak 局域网探测连续失败次数（连失败两次才敢判关机，防 Wi-Fi 抖一下误报）
 * @param lastResolveAt 上一次自动找 IP 的时间（限频用）
 * @param busy 正在执行的电源动作："off" / "reboot" / "wake"；空表示没有进行中的动作
 * @param busyAt 动作下发时间，用于超时和"进行中"渲染
 * @param offAcked 关机时电脑电源服务是否回了"收到"；没回也不代表没执行，只代表没确认
 * @param notice 上一次电源动作留下的短提示（比如"上次关机没成功"），下次打开菜单时显示
 */
data class Binding(
    val deviceName: String,
    var label: String,
    var state: String = STATE_UNKNOWN,
    var stale: Boolean = false,
    var host: String = "",
    var certCn: String = "",
    var uuOnline: Boolean = false,
    var uuAt: Long = 0L,
    var lanOnline: Boolean = false,
    var lanAt: Long = 0L,
    var failStreak: Int = 0,
    var lastResolveAt: Long = 0L,
    var busy: String = "",
    var busyAt: Long = 0L,
    var offAcked: Boolean = false,
    var notice: String = ""
) {
    /** 兼容旧字段：0.2.0 只有 online 布尔值 */
    var online: Boolean
        get() = state == STATE_ON
        set(v) { state = if (v) STATE_ON else STATE_OFF }

    companion object {
        const val STATE_ON = "on"
        const val STATE_OFF = "off"
        const val STATE_UNKNOWN = "unknown"

        const val BUSY_OFF = "off"
        const val BUSY_REBOOT = "reboot"
        const val BUSY_WAKE = "wake"

        /** 重启/唤醒超过这个时间还没结果，就不再画"…"，回到真实状态 */
        const val BUSY_TIMEOUT_MS = 150_000L
        /**
         * 关机挂起时"…"的显示上限：关机本身可能比重启慢很多，
         * 到点只显示问号，绝不再把状态翻回开机。
         */
        const val BUSY_OFF_TIMEOUT_MS = 450_000L
        /** 关机/重启后至少等这么久才允许用"探测到在线"推翻进行中（避开那 5 秒缓冲） */
        const val BUSY_MIN_SETTLE_MS = 15_000L
        /**
         * 关机指令发出后，人在路上、手机已经连不到家里局域网：
         * 超过这段时间还没法确认，就显示"未确认"，不冒充纯黑。
         */
        const val OFF_UNCONFIRMED_MS = 60_000L
        /**
         * 人回到家、手机重新连上局域网后，如果电脑还一直"在线"，
         * 等这么久再判定"关机没成功"并回到金色，避免关机慢的电脑被误报。
         */
        const val OFF_HOME_ONLINE_SETTLE_MS = 120_000L

        /** 按动作类型取等待上限：关机单独用更长的窗口。 */
        fun busyTimeoutMs(busy: String): Long =
            if (busy == BUSY_OFF) BUSY_OFF_TIMEOUT_MS else BUSY_TIMEOUT_MS
    }
}

/**
 * 一台电脑的档案（不跟桌面组件绑定，桌面可以有 0 个或多个组件管它）。
 *
 * @param deviceName UU 远程里的原始设备名（主键）
 * @param label 显示名（107 / 106 这种短名）
 * @param host 局域网 IP
 * @param certCn 3389 证书主机名（IP 变了靠它找回）
 */
data class Profile(
    val deviceName: String,
    var label: String,
    var host: String = "",
    var certCn: String = ""
)

/**
 * 本地持久化：SharedPreferences 里存一份 JSON。
 *
 * - profiles:   deviceName → Profile，用户登记过的电脑档案
 * - bindings:   widgetId → Binding，桌面每个组件一条
 * - deviceInfo: UU 远程本地缓存里的设备信息（deviceName → ip/deviceId/mac），找 IP / 列名单用
 * - lanHosts:   局域网扫描结果（ip → 3389 证书主机名），IP 变了之后重新找回电脑用
 *
 * 组件进程长期驻留，所有读写都走这里，不依赖 App 页面存活。
 */
object BindStore {

    private const val FILE = "uu_assist_prefs"
    private const val KEY_BINDINGS = "bindings"
    private const val KEY_PROFILES = "profiles"
    private const val KEY_DEVICE_INFO = "device_info"
    private const val KEY_LAN_HOSTS = "lan_hosts"

    const val TOKEN = "uu-assist-bind-v1"
    const val EXTRA_DEVICE_NAME = "device_name"
    const val EXTRA_LABEL = "label"
    const val EXTRA_ONLINE = "online"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_WIDGET_ID = "widget_id"
    const val EXTRA_HOST = "host"
    const val EXTRA_DEVICE_ID = "device_id"
    const val EXTRA_MAC = "mac"
    const val EXTRA_MODE = "mode"
    const val EXTRA_CANDIDATES = "candidates"
    const val EXTRA_X = "hit_x"
    const val EXTRA_Y = "hit_y"

    const val MODE_REGISTER = "register"
    const val MODE_CHOOSE = "choose"

    /** UU 说在线/离线的「保鲜期」：只有 UU 列表页正在前台时它的状态才算数 */
    const val UU_FRESH_MS = 30_000L
    /** 局域网探测结果的「保鲜期」 */
    const val LAN_FRESH_MS = 90_000L

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun loadRoot(ctx: Context): JSONObject {
        val raw = prefs(ctx).getString(KEY_BINDINGS, "{}") ?: "{}"
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    private fun saveRoot(ctx: Context, root: JSONObject) {
        prefs(ctx).edit().putString(KEY_BINDINGS, root.toString()).apply()
    }

    private fun fromJson(o: JSONObject): Binding {
        val state = when {
            o.has("state") -> o.optString("state", Binding.STATE_UNKNOWN)
            o.has("online") -> if (o.optBoolean("online", true)) Binding.STATE_ON else Binding.STATE_OFF
            else -> Binding.STATE_UNKNOWN
        }
        return Binding(
            deviceName = o.optString("deviceName"),
            label = o.optString("label"),
            state = state,
            stale = o.optBoolean("stale", false),
            host = o.optString("host"),
            certCn = o.optString("certCn"),
            uuOnline = o.optBoolean("uuOnline", false),
            uuAt = o.optLong("uuAt", 0L),
            lanOnline = o.optBoolean("lanOnline", false),
            lanAt = o.optLong("lanAt", 0L),
            failStreak = o.optInt("failStreak", 0),
            lastResolveAt = o.optLong("lastResolveAt", 0L),
            busy = o.optString("busy", ""),
            busyAt = o.optLong("busyAt", 0L),
            offAcked = o.optBoolean("offAcked", false),
            notice = o.optString("notice", "")
        )
    }

    private fun toJson(b: Binding) = JSONObject().apply {
        put("deviceName", b.deviceName)
        put("label", b.label)
        put("state", b.state)
        put("stale", b.stale)
        put("host", b.host)
        put("certCn", b.certCn)
        put("uuOnline", b.uuOnline)
        put("uuAt", b.uuAt)
        put("lanOnline", b.lanOnline)
        put("lanAt", b.lanAt)
        put("failStreak", b.failStreak)
        put("lastResolveAt", b.lastResolveAt)
        put("busy", b.busy)
        put("busyAt", b.busyAt)
        put("offAcked", b.offAcked)
        if (b.notice.isNotBlank()) put("notice", b.notice)
    }

    // ---------- 已落桌的组件绑定 ----------

    @Synchronized
    fun getBinding(ctx: Context, widgetId: Int): Binding? {
        val o = loadRoot(ctx).optJSONObject(widgetId.toString()) ?: return null
        return fromJson(o)
    }

    @Synchronized
    fun putBinding(ctx: Context, widgetId: Int, b: Binding) {
        val root = loadRoot(ctx)
        root.put(widgetId.toString(), toJson(b))
        saveRoot(ctx, root)
    }

    @Synchronized
    fun removeBinding(ctx: Context, widgetId: Int) {
        val root = loadRoot(ctx)
        root.remove(widgetId.toString())
        saveRoot(ctx, root)
    }

    @Synchronized
    fun allBindings(ctx: Context): Map<Int, Binding> {
        val root = loadRoot(ctx)
        val out = HashMap<Int, Binding>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val id = k.toIntOrNull() ?: continue
            root.optJSONObject(k)?.let { out[id] = fromJson(it) }
        }
        return out
    }

    @Synchronized
    fun hasBindings(ctx: Context) = loadRoot(ctx).length() > 0

    /** 在一个事务里改一条绑定：读 → 改 → 写，返回改后的绑定（没有就返回 null） */
    @Synchronized
    fun update(ctx: Context, widgetId: Int, edit: (Binding) -> Unit): Binding? {
        val root = loadRoot(ctx)
        val o = root.optJSONObject(widgetId.toString()) ?: return null
        val b = fromJson(o)
        edit(b)
        root.put(widgetId.toString(), toJson(b))
        saveRoot(ctx, root)
        return b
    }

    // ---------- 电脑档案（不跟组件绑定） ----------

    private fun loadProfiles(ctx: Context): JSONObject {
        val raw = prefs(ctx).getString(KEY_PROFILES, "{}") ?: "{}"
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    private fun saveProfiles(ctx: Context, root: JSONObject) {
        prefs(ctx).edit().putString(KEY_PROFILES, root.toString()).apply()
    }

    @Synchronized
    fun getProfile(ctx: Context, deviceName: String): Profile? {
        if (deviceName.isBlank()) return null
        val o = loadProfiles(ctx).optJSONObject(deviceName) ?: return null
        return Profile(
            deviceName = deviceName,
            label = o.optString("label").ifBlank { shortLabel(deviceName) },
            host = o.optString("host"),
            certCn = o.optString("certCn")
        )
    }

    @Synchronized
    fun allProfiles(ctx: Context): Map<String, Profile> {
        val root = loadProfiles(ctx)
        val out = LinkedHashMap<String, Profile>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val o = root.optJSONObject(k) ?: continue
            out[k] = Profile(
                deviceName = k,
                label = o.optString("label").ifBlank { shortLabel(k) },
                host = o.optString("host"),
                certCn = o.optString("certCn")
            )
        }
        return out
    }

    /**
     * 写一台电脑的档案，并把所有绑了这台电脑的组件同步过去（名字变了、IP 变了都跟着走）。
     * 返回受影响的组件 id，调用方据此刷新。
     */
    @Synchronized
    fun putProfile(ctx: Context, p: Profile): List<Int> {
        if (p.deviceName.isBlank()) return emptyList()
        val profilesRoot = loadProfiles(ctx)
        profilesRoot.put(p.deviceName, JSONObject().apply {
            put("label", p.label.ifBlank { shortLabel(p.deviceName) })
            put("host", p.host)
            put("certCn", p.certCn)
        })
        saveProfiles(ctx, profilesRoot)

        val bindingsRoot = loadRoot(ctx)
        val affected = ArrayList<Int>()
        val keys = bindingsRoot.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val id = k.toIntOrNull() ?: continue
            val o = bindingsRoot.optJSONObject(k) ?: continue
            if (o.optString("deviceName") != p.deviceName) continue
            val b = fromJson(o)
            b.label = p.label.ifBlank { p.deviceName }
            if (p.host.isNotBlank() && b.host != p.host) {
                b.host = p.host
                b.certCn = p.certCn
                b.state = Binding.STATE_UNKNOWN
                b.stale = false
                b.failStreak = 0
                b.lanAt = 0
                b.lastResolveAt = 0
            }
            bindingsRoot.put(k, toJson(b))
            affected.add(id)
        }
        if (affected.isNotEmpty()) saveRoot(ctx, bindingsRoot)
        return affected
    }

    /** 把一个桌面组件绑到一台电脑上（从档案复制） */
    @Synchronized
    fun bindWidget(ctx: Context, widgetId: Int, p: Profile) {
        putBinding(
            ctx, widgetId, Binding(
                deviceName = p.deviceName,
                label = p.label.ifBlank { p.deviceName },
                host = p.host,
                certCn = p.certCn
            )
        )
    }

    /** 107 / 106 这种短名：设备名末尾有 -数字 就取数字，否则取名字（太长就取后 4 个字符） */
    fun shortLabel(name: String): String {
        val t = name.trim()
        if (t.isEmpty()) return ""
        val m = Regex("-(\\d{1,3})$").find(t)
        if (m != null) return m.groupValues[1]
        return if (t.length <= 6) t else t.takeLast(4)
    }

    /** 从设备名末尾数字推 IP：TOPAZ-107 + 192.168.0 → 192.168.0.107 */
    fun deriveHost(name: String, phoneIp: String?): String {
        val base = LanProbe.subnetBase(phoneIp) ?: return ""
        val n = Regex("-(\\d{1,3})$").find(name.trim())?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 1..254 } ?: return ""
        return "$base.$n"
    }

    /**
     * 桌面方块点开时能选的电脑名单：
     * 用户登记过的档案在前，UU 缓存里见过但没登记过的在后（名字自动截短、IP 用名字末尾数字推）。
     */
    @Synchronized
    fun knownComputers(ctx: Context, phoneIp: String?): List<Profile> {
        val out = ArrayList<Profile>()
        val explicit = allProfiles(ctx)
        explicit.values.sortedBy { it.label.lowercase() }.forEach { out.add(it) }
        for ((name, info) in allDeviceInfo(ctx)) {
            if (explicit.containsKey(name)) continue
            val host = info.ip.takeIf { LanProbe.isIpv4(it) && LanProbe.isPrivate(it) }
                ?: deriveHost(name, phoneIp)
            out.add(Profile(deviceName = name, label = shortLabel(name), host = host))
        }
        return out
    }

    // ---------- 状态来源与合成 ----------

    /**
     * 局域网探测结果回写。返回受影响的组件 id（状态 / stale / 进行中 变了才返回，否则空）。
     * 开机：一次成功立刻算开；关机：连失败两次才算关（防 Wi-Fi 抖一下误报）。
     */
    @Synchronized
    fun applyLan(ctx: Context, widgetId: Int, online: Boolean): List<Int> {
        val now = System.currentTimeMillis()
        val root = loadRoot(ctx)
        val o = root.optJSONObject(widgetId.toString()) ?: return emptyList()
        val b = fromJson(o)
        val before = Triple(b.state, b.stale, b.busy)
        b.lanOnline = online
        b.lanAt = now
        if (online) {
            b.failStreak = 0
            when (b.busy) {
                // 唤醒：一探测到在线就结束"…"
                Binding.BUSY_WAKE -> b.busy = ""
                // 重启：至少等过那 5 秒缓冲，再允许用"在线"推翻"…"
                Binding.BUSY_REBOOT ->
                    if (now - b.busyAt >= Binding.BUSY_MIN_SETTLE_MS) b.busy = ""
                // 关机：端口有回应（含"拒绝连接"）不代表还开着，继续等；
                // 但人回到家、电脑过了合理关机时间还在线，说明关机没成功，不能永远锁着。
                Binding.BUSY_OFF -> {
                    if (now - b.busyAt >= Binding.OFF_HOME_ONLINE_SETTLE_MS) {
                        val acked = b.offAcked
                        b.busy = ""
                        b.offAcked = false
                        b.notice = if (acked) "上次关机没成功" else "上次关机没发出去"
                        b.state = Binding.STATE_ON
                    }
                }
            }
        } else {
            b.failStreak += 1
            // 关机：确认离线了，"…"可以收掉；但至少等过那 5 秒关机缓冲，
            // 免得电脑还在执行关机、网络先掉，就过早画成黑底灰叉
            if (b.busy == Binding.BUSY_OFF && b.failStreak >= 2 &&
                now - b.busyAt >= Binding.BUSY_MIN_SETTLE_MS) {
                b.busy = ""
                b.offAcked = false
                b.notice = ""
            }
        }
        // 兜底：重启/唤醒超时收掉，落成"不知道"；关机不靠超时收掉，
        // 只让组件在 450 秒后显示问号，等真正离线后再变黑。
        if (b.busy.isNotBlank() && b.busy != Binding.BUSY_OFF &&
            now - b.busyAt > Binding.busyTimeoutMs(b.busy)) {
            b.busy = ""
            b.state = Binding.STATE_UNKNOWN
        }
        applyEffective(b, now)
        root.put(widgetId.toString(), toJson(b))
        saveRoot(ctx, root)
        return if (Triple(b.state, b.stale, b.busy) != before) listOf(widgetId) else emptyList()
    }

    /** UU 远程列表页回写（只在它前台时有效），返回受影响的组件 id */
    @Synchronized
    fun applyUu(ctx: Context, deviceName: String, online: Boolean): List<Int> {
        val now = System.currentTimeMillis()
        val affected = ArrayList<Int>()
        val root = loadRoot(ctx)
        val keys = root.keys()
        var dirty = false
        while (keys.hasNext()) {
            val k = keys.next()
            val o = root.optJSONObject(k) ?: continue
            if (o.optString("deviceName") != deviceName) continue
            val b = fromJson(o)
            val before = Triple(b.state, b.stale, b.busy)
            b.uuOnline = online
            b.uuAt = now
            // 唤醒中 UU 说在线了，也可以收掉"…"
            if (online && b.busy == Binding.BUSY_WAKE) b.busy = ""
            applyEffective(b, now)
            root.put(k, toJson(b))
            dirty = true
            if (Triple(b.state, b.stale, b.busy) != before) (k.toIntOrNull() ?: continue).let { affected.add(it) }
        }
        if (dirty) saveRoot(ctx, root)
        return affected
    }

    /**
     * 手机不在这些电脑所在的局域网（连了别人家的 Wi-Fi / 走流量 / 没连网）：
     * 局域网里根本看不到它们，状态只能是「不知道」——不能留着上次的金色或黑色冒充现在，
     * 也不能把 UU 列表页的旧说法、旧探测结果当作现在还在线。
     * 返回显示有变化的组件 id。
     */
    @Synchronized
    fun markAway(ctx: Context, widgetIds: Collection<Int>): List<Int> {
        if (widgetIds.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val root = loadRoot(ctx)
        val affected = ArrayList<Int>()
        var dirty = false
        for (id in widgetIds) {
            val k = id.toString()
            val o = root.optJSONObject(k) ?: continue
            val before = Triple(o.optString("state", ""), o.optBoolean("stale", false), o.optString("busy", ""))
            val b = fromJson(o)
            b.lanOnline = false
            b.lanAt = 0
            b.failStreak = 0
            b.state = Binding.STATE_UNKNOWN
            b.stale = true
            applyEffective(b, now)
            val after = Triple(b.state, b.stale, b.busy)
            val json = toJson(b)
            if (json.toString() != o.toString()) {
                root.put(k, json)
                dirty = true
            }
            if (after != before) affected.add(id)
        }
        if (dirty) saveRoot(ctx, root)
        return affected
    }

    /**
     * 按来源优先级算出组件该显示什么，写回 b.state / b.stale。
     * 返回 true 表示 state 变了。
     *
     * 优先级：局域网探测（几秒内、最真实）> UU 列表页正在前台时的说法 > 最后一次知道的状态。
     * 但「不在电脑所在局域网」时（stale=true 且没有新的探测结果）一律显示「不知道」：
     * 手机在别人家 Wi-Fi / 走流量，家里电脑开没开根本看不到，不能拿上次的金色或 UU 的旧回写冒充在线。
     */
    fun applyEffective(b: Binding, now: Long): Boolean {
        val lanFresh = b.lanAt > 0 && now - b.lanAt < LAN_FRESH_MS
        val uuFresh = b.uuAt > 0 && now - b.uuAt < UU_FRESH_MS
        var newState: String
        val newStale: Boolean
        when {
            b.stale && !lanFresh -> { newState = Binding.STATE_UNKNOWN; newStale = true }
            lanFresh && b.lanOnline -> { newState = Binding.STATE_ON; newStale = false }
            lanFresh && !b.lanOnline && b.failStreak >= 2 && !(uuFresh && b.uuOnline) -> {
                newState = Binding.STATE_OFF; newStale = false
            }
            uuFresh -> { newState = if (b.uuOnline) Binding.STATE_ON else Binding.STATE_OFF; newStale = false }
            lanFresh -> { newState = b.state; newStale = false }
            else -> { newState = b.state; newStale = true }
        }
        // 关机挂起期间，任何来源说"在线"都不算数：端口会先于电源关闭，
        // 只有 applyLan 的两次完全无回应才能结束这个挂起。
        if (b.busy == Binding.BUSY_OFF && newState == Binding.STATE_ON) {
            newState = Binding.STATE_OFF
        }
        val changed = newState != b.state
        b.state = newState
        b.stale = newStale
        return changed
    }

    // ---------- 电脑网卡地址（唤醒用 + 探测时认人） ----------

    @Synchronized
    fun macOf(ctx: Context, deviceName: String): String? =
        prefs(ctx).getString("mac_$deviceName", null)

    @Synchronized
    fun putMac(ctx: Context, deviceName: String, mac: String) {
        prefs(ctx).edit().putString("mac_$deviceName", mac).apply()
    }

    // ---------- UU 本地缓存里的设备信息 ----------

    data class DeviceInfo(val ip: String, val deviceId: String, val mac: String)

    /** 存一条设备信息；返回 true 表示有新内容（比如第一次拿到 device id），调用方据此刷新组件点击目标 */
    @Synchronized
    fun putDeviceInfo(ctx: Context, name: String, ip: String, deviceId: String, mac: String): Boolean {
        if (name.isBlank()) return false
        val p = prefs(ctx)
        val root = runCatching { JSONObject(p.getString(KEY_DEVICE_INFO, "{}").orEmpty()) }.getOrDefault(JSONObject())
        val o = root.optJSONObject(name) ?: JSONObject()
        val before = o.toString()
        if (ip.isNotBlank()) o.put("ip", ip)
        if (deviceId.isNotBlank()) o.put("deviceId", deviceId)
        if (mac.isNotBlank()) o.put("mac", mac)
        val changed = o.toString() != before
        if (!changed) return false
        root.put(name, o)
        p.edit().putString(KEY_DEVICE_INFO, root.toString()).apply()
        return true
    }

    @Synchronized
    fun deviceInfo(ctx: Context, name: String): DeviceInfo? {
        val raw = prefs(ctx).getString(KEY_DEVICE_INFO, "{}") ?: return null
        val o = runCatching { JSONObject(raw).optJSONObject(name) }.getOrNull() ?: return null
        return DeviceInfo(o.optString("ip"), o.optString("deviceId"), o.optString("mac"))
    }

    @Synchronized
    fun allDeviceInfo(ctx: Context): Map<String, DeviceInfo> {
        val raw = prefs(ctx).getString(KEY_DEVICE_INFO, "{}") ?: return emptyMap()
        val out = LinkedHashMap<String, DeviceInfo>()
        runCatching {
            val root = JSONObject(raw)
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val o = root.optJSONObject(k) ?: continue
                out[k] = DeviceInfo(o.optString("ip"), o.optString("deviceId"), o.optString("mac"))
            }
        }
        return out
    }

    @Synchronized
    fun deviceIdOf(ctx: Context, name: String): String? = deviceInfo(ctx, name)?.deviceId?.takeIf { it.isNotBlank() }

    // ---------- 局域网扫描结果 ----------

    @Synchronized
    fun lanHosts(ctx: Context): Map<String, String> {
        val raw = prefs(ctx).getString(KEY_LAN_HOSTS, "{}") ?: return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val out = LinkedHashMap<String, String>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out[k] = root.optString(k)
            }
            out
        }.getOrDefault(emptyMap())
    }

    @Synchronized
    fun saveLanHosts(ctx: Context, hosts: Map<String, String>) {
        val root = JSONObject()
        hosts.forEach { (ip, cn) -> root.put(ip, cn) }
        prefs(ctx).edit().putString(KEY_LAN_HOSTS, root.toString()).apply()
    }
}
