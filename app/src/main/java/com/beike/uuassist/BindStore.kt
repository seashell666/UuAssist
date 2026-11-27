package com.beike.uuassist

import android.content.Context
import org.json.JSONObject

/**
 * 一台受控电脑的桌面绑定记录。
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
    var lastResolveAt: Long = 0L
) {
    /** 兼容旧字段：0.2.0 只有 online 布尔值 */
    var online: Boolean
        get() = state == STATE_ON
        set(v) { state = if (v) STATE_ON else STATE_OFF }

    companion object {
        const val STATE_ON = "on"
        const val STATE_OFF = "off"
        const val STATE_UNKNOWN = "unknown"
    }
}

/**
 * 本地持久化：SharedPreferences 里存一份 JSON。
 *
 * - bindings:   widgetId → Binding，桌面每个组件一条
 * - pending:    长按卡片确认后、组件还没被桌面分配 id 之前的临时绑定
 * - deviceInfo: UU 远程本地缓存里的设备信息（deviceName → ip/deviceId/mac），找 IP 用
 * - lanHosts:   局域网扫描结果（ip → 3389 证书主机名），IP 变了之后重新找回电脑用
 *
 * 组件进程长期驻留，所有读写都走这里，不依赖 App 页面存活。
 */
object BindStore {

    private const val FILE = "uu_assist_prefs"
    private const val KEY_BINDINGS = "bindings"
    private const val KEY_PENDING = "pending"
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
            lastResolveAt = o.optLong("lastResolveAt", 0L)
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

    // ---------- 待落桌的临时绑定 ----------

    @Synchronized
    fun savePending(ctx: Context, deviceName: String, label: String, host: String = "") {
        val b = Binding(
            deviceName = deviceName,
            label = label.ifBlank { deviceName },
            state = Binding.STATE_UNKNOWN,
            host = host.trim()
        )
        prefs(ctx).edit().putString(KEY_PENDING, toJson(b).toString()).apply()
    }

    /** 取出临时绑定；取走即清空，避免后面新落桌的组件错配到旧记录 */
    @Synchronized
    fun takePending(ctx: Context): Binding? {
        val raw = prefs(ctx).getString(KEY_PENDING, null) ?: return null
        prefs(ctx).edit().remove(KEY_PENDING).apply()
        return runCatching { fromJson(JSONObject(raw)) }.getOrNull()
    }

    @Synchronized
    fun clearPending(ctx: Context) {
        prefs(ctx).edit().remove(KEY_PENDING).apply()
    }

    // ---------- 状态来源与合成 ----------

    /**
     * 局域网探测结果回写。返回受影响的组件 id（状态或 stale 变了才返回，否则空）。
     * 开机：一次成功立刻算开；关机：连失败两次才算关（防 Wi-Fi 抖一下误报）。
     */
    @Synchronized
    fun applyLan(ctx: Context, widgetId: Int, online: Boolean): List<Int> {
        val now = System.currentTimeMillis()
        val root = loadRoot(ctx)
        val o = root.optJSONObject(widgetId.toString()) ?: return emptyList()
        val b = fromJson(o)
        val before = b.state to b.stale
        b.lanOnline = online
        b.lanAt = now
        b.failStreak = if (online) 0 else b.failStreak + 1
        applyEffective(b, now)
        root.put(widgetId.toString(), toJson(b))
        saveRoot(ctx, root)
        return if ((b.state to b.stale) != before) listOf(widgetId) else emptyList()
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
            val before = b.state to b.stale
            b.uuOnline = online
            b.uuAt = now
            applyEffective(b, now)
            root.put(k, toJson(b))
            dirty = true
            if ((b.state to b.stale) != before) (k.toIntOrNull() ?: continue).let { affected.add(it) }
        }
        if (dirty) saveRoot(ctx, root)
        return affected
    }

    /** 手机离开/回到局域网：stale 标记切换，返回受影响的组件 id */
    @Synchronized
    fun setStale(ctx: Context, stale: Boolean): List<Int> {
        val affected = ArrayList<Int>()
        val root = loadRoot(ctx)
        val keys = root.keys()
        var dirty = false
        while (keys.hasNext()) {
            val k = keys.next()
            val o = root.optJSONObject(k) ?: continue
            val b = fromJson(o)
            if (b.stale == stale) continue
            b.stale = stale
            root.put(k, toJson(b))
            affected.add(k.toIntOrNull() ?: continue)
            dirty = true
        }
        if (dirty) saveRoot(ctx, root)
        return affected
    }

    /**
     * 按来源优先级算出组件该显示什么，写回 b.state / b.stale。
     * 返回 true 表示 state 变了。
     *
     * 优先级：局域网探测（几秒内、最真实）> UU 列表页正在前台时的说法 > 最后一次知道的状态。
     * 电脑开着但 3389 被防火墙拦了、UU 又正好开着说在线 → 信 UU（算开机）。
     */
    fun applyEffective(b: Binding, now: Long): Boolean {
        val lanFresh = b.lanAt > 0 && now - b.lanAt < LAN_FRESH_MS
        val uuFresh = b.uuAt > 0 && now - b.uuAt < UU_FRESH_MS
        val newState: String
        val newStale: Boolean
        when {
            lanFresh && b.lanOnline -> { newState = Binding.STATE_ON; newStale = false }
            lanFresh && !b.lanOnline && b.failStreak >= 2 && !(uuFresh && b.uuOnline) -> {
                newState = Binding.STATE_OFF; newStale = false
            }
            uuFresh -> { newState = if (b.uuOnline) Binding.STATE_ON else Binding.STATE_OFF; newStale = false }
            lanFresh -> { newState = b.state; newStale = false }
            else -> { newState = b.state; newStale = true }
        }
        val changed = newState != b.state
        b.state = newState
        b.stale = newStale
        return changed
    }

    // ---------- UU 本地缓存里的设备信息 ----------

    data class DeviceInfo(val ip: String, val deviceId: String, val mac: String)

    /** 存一条设备信息；返回 true 表示有新内容（比如第一次拿到 device id），调用方据此刷新组件点击目标 */
    @Synchronized
    fun putDeviceInfo(ctx: Context, name: String, ip: String, deviceId: String, mac: String): Boolean {
        if (name.isBlank()) return false
        val p = prefs(ctx)
        val root = runCatching { JSONObject(p.getString(KEY_DEVICE_INFO, "{}")) }.getOrDefault(JSONObject())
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
