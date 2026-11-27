package com.beike.uuassist.xposed

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.beike.uuassist.BindStore
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * UU 远程进程内的模块钩子。
 *
 * 做两件事：
 * 1. 在设备列表页长按某张卡片约 0.7 秒，弹出本模块的绑定窗口，
 *    让用户给这台电脑起一个组件名并把 1×1 助手组件固定到桌面。
 * 2. 设备列表页在前台时，定期读列表里每台设备的「在线/离线」徽标，
 *    按设备名把状态回写给本模块，桌面组件随之切换黄圈/灰叉。
 *
 * 事件只观察不拦截：UU 远程自己的点击、滑动照常走，长按命中后额外拉起绑定窗。
 */
class UuAssistXposed : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "UuAssist"
        private const val TARGET_PKG = "com.netease.uuremote"
        private const val SELF_PKG = "com.beike.uuassist"
        private const val BIND_ACTIVITY = "$SELF_PKG.BindConfigActivity"
        private const val BRIDGE_RECEIVER = "$SELF_PKG.BridgeReceiver"
        private const val ACTION_SYNC_STATUS = "com.beike.uuassist.BRIDGE_SYNC_STATUS"
        private const val ACTION_DEVICE_INFO = "com.beike.uuassist.BRIDGE_DEVICE_INFO"
        private const val LONG_PRESS_MS = 700L
        private const val SLOP = 60f
        private const val SCAN_INTERVAL_MS = 4000L
        private const val RESEND_INTERVAL_MS = 60000L

        @Volatile private var host: View? = null
        @Volatile private var downTime = 0L
        @Volatile private var downX = 0f
        @Volatile private var downY = 0f
        @Volatile private var fired = false
        @Volatile private var pending: Runnable? = null
        @Volatile private var lastEvtLogAt = 0L
        private val pressToken = AtomicInteger(0)
        private var reflectFail = 0

        // ---- 在线状态扫描 ----
        @Volatile private var inst: UuAssistXposed? = null
        // 模块类在进程 fork 阶段就被加载，那时主线程 Looper 还不存在，
        // Handler 必须等真正开扫时（onResume 之后）再懒创建，否则类初始化直接失败。
        private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
        @Volatile private var scanning = false
        private var scanActivity = WeakReference<Activity>(null)
        private val lastSent = HashMap<String, Boolean>()
        private val lastSentAt = HashMap<String, Long>()
        private val scanRunnable = object : Runnable {
            override fun run() {
                if (!scanning) return
                val self = inst ?: return
                val t0 = SystemClock.uptimeMillis()
                runCatching { self.scanStatus() }.onFailure { self.log("scan err: ${it.message}") }
                val cost = SystemClock.uptimeMillis() - t0
                if (cost > 80) self.log("scan slow ${cost}ms")
                if (scanning) mainHandler.postDelayed(this, SCAN_INTERVAL_MS)
            }
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != TARGET_PKG) return
        inst = this

        val callback = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                runCatching { handle(param) }
                    .onFailure { log("touch err: ${it.message}") }
            }
        }

        /* View.dispatchTouchEvent 是基类方法；ViewGroup/ComposeView 都重写了它，
           只挂 View 基类在 Compose 页面里收不到事件，所以两层都挂。 */
        val hookClasses = listOf<Class<*>>(View::class.java, ViewGroup::class.java)
        for (cls in hookClasses) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    cls, "dispatchTouchEvent", MotionEvent::class.java, callback
                )
            }.onFailure { log("hook fail ${cls.simpleName}: ${it.message}") }
        }

        // 在线状态扫描：主页面在前台时开扫，离开就停
        runCatching {
            XposedHelpers.findAndHookMethod(Activity::class.java, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val a = param.thisObject as? Activity ?: return
                    if (!a.javaClass.name.contains("ComposeMainActivity")) return
                    startScan(a)
                }
            })
            XposedHelpers.findAndHookMethod(Activity::class.java, "onPause", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val a = param.thisObject as? Activity ?: return
                    if (!a.javaClass.name.contains("ComposeMainActivity")) return
                    stopScan()
                }
            })
        }.onFailure { log("hook fail lifecycle: ${it.message}") }
        hookDeviceCache(lpparam.classLoader)
        log("loaded into $TARGET_PKG")
    }

    private fun handle(param: XC_MethodHook.MethodHookParam) {
        val v = param.thisObject as? View ?: return
        val ev = param.args.getOrNull(0) as? MotionEvent ?: return

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (host != null && ev.downTime == downTime) return
                cancel()
                val now = SystemClock.uptimeMillis()
                if (now - lastEvtLogAt > 1500) {
                    lastEvtLogAt = now
                    log("DOWN ${v.javaClass.simpleName} ${ev.rawX.toInt()},${ev.rawY.toInt()}")
                }
                val activity = findActivity(v.context)
                if (activity == null) {
                    log("no activity ctx=${v.context.javaClass.name}")
                    return
                }
                host = v
                downTime = ev.downTime
                downX = ev.rawX
                downY = ev.rawY
                fired = false
                val t = pressToken.incrementAndGet()
                val runnable = Runnable {
                    if (t != pressToken.get() || fired) return@Runnable
                    fired = true
                    onLongPress(activity, v, ev.rawX, ev.rawY)
                }
                pending = runnable
                v.postDelayed(runnable, LONG_PRESS_MS)
            }

            MotionEvent.ACTION_MOVE -> {
                if (host == null || ev.downTime != downTime) return
                if (Math.abs(ev.rawX - downX) > SLOP || Math.abs(ev.rawY - downY) > SLOP) cancel()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // 长按已经弹出绑定窗的话，把这次「抬手」改成 CANCEL 再交给 UU，
                // 否则 UU 会把它当成一次点击，顺手打开设备详情页。
                if (ev.actionMasked == MotionEvent.ACTION_UP && host === v && fired) {
                    runCatching { ev.setAction(MotionEvent.ACTION_CANCEL) }
                }
                cancel()
            }
        }
    }

    private fun onLongPress(activity: Activity, view: View, x: Float, y: Float) {
        val root = activity.window?.decorView ?: view.rootView
        var composeView: View? = null

        val loc0 = IntArray(2)
        fun locate(v: View) {
            if (v.javaClass.name.contains("AndroidComposeView")) composeView = v
            if (v is ViewGroup) for (i in 0 until v.childCount) locate(v.getChildAt(i))
        }
        locate(root)

        val owner = composeView?.let { cv ->
            runCatching {
                cv.javaClass.getMethod("getSemanticsOwner").invoke(cv)
            }.getOrNull()
        }
        val semAll = collectSemantics(owner, dedupe = false)
        val semStrings = semAll.distinct()
        val states = parseDeviceStates(semAll)
        val candidates = semStrings.ifEmpty { collectStrings(owner ?: composeView ?: root) }
        log("compose=${composeView?.javaClass?.name} owner=${owner?.javaClass?.name}")
        dumpFields(owner, "OWN")
        log("SEM: ${semStrings.joinToString(" | ")}")
        log("CANDATES: ${candidates.joinToString(" | ")}")

        val deviceTokens = candidates.filter { isDeviceToken(it) }
        // 设备名优先用「在线/离线分区」里解析出来的真名（最可靠）；
        // 不在设备列表页（比如「更多工具」里）时，只有长得像设备名（TOPAZ-107 这种）才认，
        // 纯中文按钮（文件传输/观看模式/重启）不弹绑定窗。
        val name = textUnder(root, x, y)?.takeIf { it in states || hasDeviceNameShape(it) }
            ?: states.keys.firstOrNull()
            ?: deviceTokens.firstOrNull { hasDeviceNameShape(it) }
        log("activity=${activity.javaClass.name} rootKids=${(root as? ViewGroup)?.childCount ?: -1}")
        dumpTree(root, x, y)
        if (states.isEmpty() && name == null) {
            log("long-press on non-device area, ignored at ${x.toInt()},${y.toInt()}")
            return
        }
        log("long-press card: ${name ?: "未识别设备"} tokens=${deviceTokens.joinToString(",")} at ${x.toInt()},${y.toInt()}")
        val intent = Intent().apply {
            setClassName(SELF_PKG, BIND_ACTIVITY)
            putExtra(BindStore.EXTRA_DEVICE_NAME, name)
            putExtra(BindStore.EXTRA_ONLINE, states[name] ?: true)
            putExtra(BindStore.EXTRA_TOKEN, BindStore.TOKEN)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { activity.startActivity(intent) }
            .onFailure { log("start bind activity err: ${it.message}") }
    }

    /** 沿视图树找按压点之下最内层的原生 TextView 文字（Compose 卡片没有原生 TextView，通常返回 null） */
    private fun textUnder(root: View, x: Float, y: Float): String? {
        val loc = IntArray(2)
        var best: String? = null

        fun walk(v: View, depth: Int) {
            if (best != null || depth > 30) return
            if (v.visibility != View.VISIBLE) return
            v.getLocationOnScreen(loc)
            val l = loc[0]
            val t = loc[1]
            if (x >= l && x <= l + v.width && y >= t && y <= t + v.height) {
                if (v is TextView) {
                    val s = v.text?.toString()?.trim().orEmpty()
                    if (s.isNotEmpty() && looksLikeDeviceName(s)) best = s
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }

        walk(root, 0)
        return best
    }

    /** 诊断：把视图树逐层类名/边界全打出来（不按命中过滤），另列所有窗口 root */
    private fun dumpTree(root: View, x: Float, y: Float) {
        val loc = IntArray(2)
        val sb = StringBuilder()

        fun walk(v: View, depth: Int) {
            if (depth > 14) return
            v.getLocationOnScreen(loc)
            val inside = x >= loc[0] && x <= loc[0] + v.width &&
                    y >= loc[1] && y <= loc[1] + v.height
            val desc = v.contentDescription?.toString()?.trim().orEmpty()
            sb.append("\n  d=$depth ${v.javaClass.name} [${loc[0]},${loc[1]} ${v.width}x${v.height}]${if (inside) " HIT" else ""}")
            if (desc.isNotEmpty()) sb.append(" desc=$desc")
            if (v is ViewGroup) {
                sb.append(" kids=${v.childCount}")
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }

        walk(root, 0)
        for (rv in allRootViews()) {
            rv.getLocationOnScreen(loc)
            sb.append("\n  ROOT ${rv.javaClass.name} [${loc[0]},${loc[1]} ${rv.width}x${rv.height}]")
        }
        log("TREE$sb")
    }

    private fun allRootViews(): List<View> {
        val out = ArrayList<View>()
        runCatching {
            val c = Class.forName("android.view.WindowManagerGlobal")
            val m = c.getDeclaredMethod("getInstance").apply { isAccessible = true }
            val inst = m.invoke(null)
            val f = c.getDeclaredField("mViews").apply { isAccessible = true }
            val views = f.get(inst) as? Array<*>
            views?.forEach { if (it is View) out.add(it) }
        }
        return out
    }

    // ---------------- 在线状态扫描 ----------------

    private fun startScan(activity: Activity) {
        scanActivity = WeakReference(activity)
        readUuDeviceCache(activity)
        if (scanning) return
        scanning = true
        mainHandler.removeCallbacks(scanRunnable)
        // 列表刚回来时数据可能还在刷新，先等一小会儿再扫第一次
        mainHandler.postDelayed(scanRunnable, 1200L)
    }

    // ---------------- UU 本地缓存里的设备信息 ----------------
    //
    // UU 把「可控设备列表」缓存在 j8.G 的 controllable_devices 字段里（MMKV + 内存缓存），
    // 直接读文件是密文，但在 UU 进程里调 getControllableDevices() 就能拿到明文 JSON。
    // 注意：只有 UU 自己通过 Koin 创建、并经过 onAccountLogin 的那个 G 实例才带数据库访问器，
    // 自己 new 出来的读不到，所以挂 onAccountLogin 把真实例抓住。
    // 另外挂 setControllableDevices：UU 每次从云端拉完设备列表都会写这个字段，直接截下来最省事。

    @Volatile private var realG: Any? = null
    private var lastCacheHash = 0
    private var lastCacheAt = 0L
    private val ipv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    private fun hookDeviceCache(classLoader: ClassLoader) {
        runCatching {
            val gCls = Class.forName("j8.G", false, classLoader)
            XposedHelpers.findAndHookMethod(gCls, "onAccountLogin", String::class.java, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    realG = param.thisObject
                    log("UU G instance captured")
                }
            })
            XposedHelpers.findAndHookMethod(gCls, "setControllableDevices", String::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val json = param.args.getOrNull(0) as? String ?: return
                    // UU 每次轮询都会重写这个字段，timestamp 每回都不一样；按 devices 内容去重，别反复吵醒模块进程
                    val h = contentHash(json)
                    if (h == lastCacheHash) return
                    lastCacheHash = h
                    log("UU setControllableDevices(${json.length}): ${json.take(2400)}")
                    val ctx = scanActivity.get() ?: activityFromThread() ?: return
                    runCatching { sendDeviceInfo(ctx, json) }
                        .onFailure { log("devinfo err: ${it.message}") }
                }
            })
        }.onFailure { log("hook j8.G fail: ${it.message}") }
    }

    private fun readUuDeviceCache(activity: Activity) {
        val now = SystemClock.uptimeMillis()
        if (now - lastCacheAt < 60_000L) return
        lastCacheAt = now
        // 刚进页面时登录态可能还没恢复，隔几秒再读一次
        for (delay in longArrayOf(300L, 3000L, 8000L)) {
            mainHandler.postDelayed({ runCatching { readCacheOnce(activity) }
                .onFailure { log("UU cache err: ${it.javaClass.name}: ${it.message}") } }, delay)
        }
    }

    private fun readCacheOnce(activity: Activity) {
        val g = realG ?: run { log("UU G instance not yet"); return }
        val json = g.javaClass.getMethod("getControllableDevices").invoke(g) as? String
        if (json.isNullOrBlank()) { log("UU cache empty"); return }
        val h = contentHash(json)
        if (h == lastCacheHash) return
        lastCacheHash = h
        log("UU cache(${json.length}): ${json.take(2400)}")
        sendDeviceInfo(activity, json)
    }

    /** 设备列表内容指纹：去掉每次都在变的 timestamp，只看 devices */
    private fun contentHash(json: String): Int = runCatching {
        val root = org.json.JSONTokener(json).nextValue()
        (root as? JSONObject)?.opt("devices")?.toString() ?: json
    }.getOrDefault(json).hashCode()

    /** 在 JSON 里递归找「像设备」的对象（有名字、有 id 或 ip），把信息发给模块 */
    private fun sendDeviceInfo(ctx: Context, json: String) {
        val root = runCatching { org.json.JSONTokener(json).nextValue() }.getOrNull() ?: return
        val objects = ArrayList<JSONObject>()
        fun walk(v: Any?, depth: Int) {
            if (v == null || depth > 5 || objects.size > 50) return
            when (v) {
                is JSONObject -> {
                    val name = firstStr(v, NAME_KEYS)
                    if (name != null) objects.add(v) else for (k in v.keys()) walk(v.opt(k), depth + 1)
                }
                is org.json.JSONArray -> for (i in 0 until v.length()) walk(v.opt(i), depth + 1)
            }
        }
        walk(root, 0)
        log("UU dev objects=${objects.size}")
        for (o in objects) {
            val name = firstStr(o, NAME_KEYS)?.trim() ?: continue
            val id = firstStr(o, ID_KEYS).orEmpty().trim()
            val mac = firstStr(o, MAC_KEYS).orEmpty().trim()
            val ip = pickIp(o)
            val keys = o.keys().asSequence().joinToString(",")
            log("UU dev name=$name id=$id ip=$ip mac=$mac keys=[$keys]")
            val intent = Intent(ACTION_DEVICE_INFO).apply {
                setClassName(SELF_PKG, BRIDGE_RECEIVER)
                putExtra(BindStore.EXTRA_DEVICE_NAME, name)
                putExtra(BindStore.EXTRA_HOST, ip)
                putExtra(BindStore.EXTRA_DEVICE_ID, id)
                putExtra(BindStore.EXTRA_MAC, mac)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
            }
            runCatching { ctx.sendBroadcast(intent) }.onFailure { log("devinfo err: ${it.message}") }
        }
    }

    private val NAME_KEYS = listOf("device_name", "deviceName", "nick_name", "nickName", "alias", "device_nick_name", "remark_name", "name")
    private val ID_KEYS = listOf("device_id", "deviceId", "client_id", "clientId", "uuid", "id")
    private val MAC_KEYS = listOf("mac", "mac_address", "macAddress")

    private fun firstStr(o: JSONObject, keys: List<String>): String? {
        for (k in keys) {
            val v = o.optString(k, "")
            if (v.isNotBlank() && v != "null") return v
        }
        return null
    }

    /** 挑最像局域网 IP 的那个值：键名带 local/inner/lan/private 的优先，其次任意带 ip 的键 */
    private fun pickIp(o: JSONObject): String {
        val ips = ArrayList<Pair<String, String>>()
        for (k in o.keys()) {
            val v = o.optString(k, "")
            if (ipv4.matches(v)) ips.add(k to v)
        }
        fun has(k: String, vararg words: String) = words.any { k.contains(it, ignoreCase = true) }
        return ips.firstOrNull { has(it.first, "local", "inner", "lan", "private") }?.second
            ?: ips.firstOrNull { has(it.first, "ip") }?.second
            ?: ""
    }

    private fun stopScan() {
        scanning = false
        mainHandler.removeCallbacks(scanRunnable)
    }

    private fun scanStatus() {
        val activity = scanActivity.get() ?: run { stopScan(); return }
        val root = activity.window?.decorView ?: return
        var composeView: View? = null
        fun locate(v: View) {
            if (v.javaClass.name.contains("AndroidComposeView")) composeView = v
            if (v is ViewGroup) for (i in 0 until v.childCount) locate(v.getChildAt(i))
        }
        locate(root)
        val cv = composeView ?: return
        val owner = runCatching { cv.javaClass.getMethod("getSemanticsOwner").invoke(cv) }.getOrNull() ?: return
        val texts = collectSemantics(owner, dedupe = false)
        val states = parseDeviceStates(texts)
        if (states.isEmpty()) return
        log("scan states=${states.entries.joinToString(",") { "${it.key}=${if (it.value) "on" else "off"}" }}")
        for ((name, online) in states) syncStatus(name, online)
    }

    /**
     * 从语义树文本序列里解析「设备名 → 是否在线」。
     * 列表页结构：`在线设备` 分区头 → 张数 → [在线 徽标, 设备名]… → `离线设备` 分区头 → [离线 徽标, 设备名]…
     * 优先用紧挨在设备名前面的徽标；徽标缺失时按所在分区兜底；两者都没有就不下发，避免误改。
     */
    private fun parseDeviceStates(texts: List<String>): Map<String, Boolean> {
        val out = LinkedHashMap<String, Boolean>()
        var section: Boolean? = null
        var badge: Boolean? = null
        for (raw in texts) {
            val t = raw.trim()
            when {
                t.startsWith("在线设备") -> { section = true; badge = null }
                t.startsWith("离线设备") -> { section = false; badge = null }
                // 离开设备列表区（底部标签栏等）就清掉分区，避免把别的页面文字当成设备
                t.startsWith("我的设备") || t == "远程协助" || t == "我的" ||
                    t.startsWith("可控设备") || t.startsWith("全部设备") -> { section = null; badge = null }
                t == "在线" || t.endsWith("在线") && !t.contains("设备") -> badge = true
                t == "离线" || t.endsWith("离线") && !t.contains("设备") -> badge = false
                isDeviceToken(t) -> {
                    // 徽标最可靠；没有徽标时只认「含英文字母或 -数字」的设备名形态，
                    // 纯中文的按钮/提示（如「进入桌面」）不再被当成设备。
                    val online = badge ?: if (section != null && hasDeviceNameShape(t)) section else null
                    if (online != null && !out.containsKey(t)) out[t] = online
                    badge = null
                }
                else -> badge = null
            }
        }
        return out
    }

    private fun syncStatus(deviceName: String, online: Boolean) {
        // 状态变化立即发；状态没变也每 60 秒重发一次「心跳」，
        // 这样即使模块侧被别的方式改过（比如调试广播翻离线），回到 UU 列表页后也会被纠正回来。
        // 心跳别太密：每发一次都会把模块进程从休眠里拉起来。
        val now = SystemClock.uptimeMillis()
        if (lastSent[deviceName] == online && now - (lastSentAt[deviceName] ?: 0L) < RESEND_INTERVAL_MS) return
        lastSent[deviceName] = online
        lastSentAt[deviceName] = now
        val intent = Intent(ACTION_SYNC_STATUS).apply {
            setClassName(SELF_PKG, BRIDGE_RECEIVER)
            putExtra(BindStore.EXTRA_DEVICE_NAME, deviceName)
            putExtra(BindStore.EXTRA_ONLINE, online)
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
        }
        val ctx = scanActivity.get() ?: return
        runCatching { ctx.sendBroadcast(intent) }
            .onFailure { log("sync err: ${it.message}") }
    }

    /** 按 Compose 语义节点树走：owner.a() 得到根包装节点，逐层取配置里的文本、子节点。
     *  比整棵对象树反射小得多，也更贴近屏幕上真正显示的文字。
     *  dedupe=false 时保留重复项（状态扫描要靠「在线」徽标出现的次数和位置配对）。 */
    private fun collectSemantics(owner: Any?, dedupe: Boolean = true): List<String> {
        val out = ArrayList<String>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val root = runCatching {
            owner?.javaClass?.getMethod("a")?.invoke(owner)
        }.getOrNull()
        walkSem(root, out, visited, 0)
        return if (dedupe) out.distinct() else out
    }

    private fun isSemWrapper(v: Any): Boolean = runCatching {
        v.javaClass.methods.any { it.name == "g" && it.parameterTypes.size == 3 && it.parameterTypes.all { t -> t == Boolean::class.javaPrimitiveType } }
    }.getOrDefault(false)

    private fun walkSem(node: Any?, out: MutableList<String>, visited: MutableSet<Any>, depth: Int) {
        if (node == null || depth > 16 || !visited.add(node)) return
        var c: Class<*>? = node.javaClass
        var g = 0
        while (c != null && c != Any::class.java && g < 4) {
            g++
            for (f in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                runCatching {
                    f.isAccessible = true
                    val v = f.get(node) ?: return@runCatching
                    when (v) {
                        is Map<*, *> -> v.values.forEach { extractText(it, out) }
                        is Collection<*> -> v.forEach {
                            val e = it ?: return@forEach
                            if (isSemWrapper(e)) walkSem(e, out, visited, depth + 1) else extractText(e, out)
                        }
                        else -> {
                            if (isSemWrapper(v)) walkSem(v, out, visited, depth + 1) else extractText(v, out)
                        }
                    }
                }
            }
            c = c.superclass
        }
        runCatching {
            val ch = node.javaClass.getMethod(
                "g", Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
            ).invoke(node, false, false, false)
            (ch as? List<*>)?.forEach { walkSem(it, out, visited, depth + 1) }
        }
    }

    /** 从语义值里剥出字符串：直接 CharSequence、集合、数组，或对象上的 String/CharSequence 字段 */
    private fun extractText(v: Any?, out: MutableList<String>) {
        if (v == null) return
        when (v) {
            is CharSequence -> {
                val s = v.toString().trim()
                if (s.isNotEmpty()) out.add(s)
            }
            is Collection<*> -> v.forEach { extractText(it, out) }
            else -> {
                if (v.javaClass.isArray) {
                    val len = java.lang.reflect.Array.getLength(v)
                    for (i in 0 until len) extractText(java.lang.reflect.Array.get(v, i), out)
                    return
                }
                var c: Class<*>? = v.javaClass
                var g = 0
                while (c != null && c != Any::class.java && g < 3) {
                    g++
                    for (f in c.declaredFields) {
                        runCatching {
                            f.isAccessible = true
                            val o = f.get(v)
                            if (o is CharSequence && o.isNotBlank()) out.add(o.toString().trim())
                        }
                    }
                    c = c.superclass
                }
            }
        }
    }

    /** 广度优先反射扫对象树，把所有可见字符串收集出来（用于读 Compose 语义树）。
     *  加了深度/队列上限和噪音包过滤，避免把 UU 里的线程、上报、渲染对象全扫一遍。 */
    private fun collectStrings(root: Any?, maxDepth: Int = 8): List<String> {
        val out = LinkedHashSet<String>()
        reflectFail = 0
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val queue = ArrayList<Pair<Any, Int>>()
        root?.let { queue.add(it to 0) }
        var qi = 0
        val cap = 30000
        while (qi < queue.size) {
            val pair = queue[qi++]
            val obj = pair.first
            val d = pair.second
            if (obj == null || d > maxDepth || !visited.add(obj)) continue
            if (queue.size > cap) break
            val cls = obj.javaClass
            if (obj is CharSequence) {
                val s = obj.toString().trim()
                if (s.isNotEmpty()) out.add(s)
                continue
            }
            if (cls.isArray) {
                val len = java.lang.reflect.Array.getLength(obj)
                for (i in 0 until len) {
                    java.lang.reflect.Array.get(obj, i)?.let { queue.add(it to d + 1) }
                }
                continue
            }
            if (obj is Collection<*>) {
                obj.forEach { it?.let { queue.add(it to d + 1) } }
                continue
            }
            if (obj is Map<*, *>) {
                obj.forEach { (k, v) ->
                    k?.let { queue.add(it to d + 1) }
                    v?.let { queue.add(it to d + 1) }
                }
                continue
            }
            var c: Class<*>? = cls
            var g = 0
            while (c != null && c != Any::class.java && g < 5) {
                g++
                for (f in c.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                    runCatching {
                        f.isAccessible = true
                        val v = f.get(obj) ?: return@runCatching
                        if (v is CharSequence) {
                            val s = v.toString().trim()
                            if (s.isNotEmpty()) out.add(s)
                        } else if (shouldDescend(v)) {
                            queue.add(v to d + 1)
                        }
                    }.onFailure { reflectFail++ }
                }
                c = c.superclass
            }
        }
        log("BFS END q=${queue.size} visited=${visited.size}")
        return out.toList()
    }

    /** 诊断：把某个对象自己的字段名/类型/值类型打出来 */
    private fun dumpFields(obj: Any?, tag: String) {
        obj ?: return
        var c: Class<*>? = obj.javaClass
        var g = 0
        while (c != null && c != Any::class.java && g < 4) {
            g++
            for (f in c.declaredFields) {
                runCatching {
                    f.isAccessible = true
                    val v = f.get(obj)
                    log("$tag ${f.name}:${f.type.simpleName}=${v?.javaClass?.name ?: "null"}")
                }.onFailure { reflectFail++ }
            }
            c = c.superclass
        }
    }

    private fun shouldDescend(v: Any): Boolean {
        val n = v.javaClass.name
        if (v is Class<*> || v is java.lang.reflect.Member) return false
        if (n.startsWith("android.view") || n.startsWith("android.content") ||
            n.startsWith("android.graphics") || n.startsWith("android.widget") ||
            n.startsWith("android.app") || n.startsWith("android.content.res")) return false
        // 噪音包：上报 SDK、渲染/线程/输入法/视图根/Fragment 等，跟设备卡片文字无关，不往下钻
        if (n.contains("sentry") || n.contains("Choreographer") || n.contains("InputMethod") ||
            n.contains("ViewRootImpl") || n.contains("ActivityThread") || n.contains("Fragment") ||
            n.contains("Transition") || n.contains("Handler") || n.contains("ReceiverDispatcher") ||
            n.contains("HardwareRenderer") || n.contains("ContentObserver") ||
            n.contains("DisplayManager") || n.contains("PendingTransaction") ||
            n.contains("SensorsData") || n.contains("analytics") ||
            n.startsWith("android.os") || n.startsWith("java.lang.Thread")) return false
        // 放行 AtomicReference / WeakReference 这类状态容器：Compose 的状态常藏在里面
        if (n.startsWith("java.util.concurrent.atomic") || n.startsWith("java.lang.ref")) return true
        if (n.startsWith("java.") || n.startsWith("kotlin.")) return false
        return true
    }

    private fun looksLikeDeviceName(s: String): Boolean {
        if (s.length !in 2..60) return false
        if (s.contains("android.") || s.contains("androidx.") || s.startsWith("Modifier")) return false
        return s.any { it.isLetterOrDigit() }
    }

    /** 形如 TOPAZ-107 / SHELL-105 / office-pc：含英文字母，或「-」后面带数字。纯中文不算。 */
    private fun hasDeviceNameShape(s: String): Boolean =
        s.any { it in 'A'..'Z' || it in 'a'..'z' } ||
            (s.contains("-") && s.substringAfterLast("-").any { it.isDigit() })

    /** 界面固定文案/状态词，不算设备名 */
    private val uiLabels = setOf(
        "在线", "离线", "在线设备", "离线设备", "全部设备", "可控设备", "我的设备",
        "远程协助", "我的", "UU远程", "未运行", "Device", "Assist", "Inactive", "Idle", "进入桌面",
        "Ltr", "RESUMED", "Unknown", "CURRENT", "DEBUG", "MEDIUM", "NONE", "OFF", "MANUAL",
        "provider", "reference", "value", "reference", "Idle"
    )

    /** 设备名候选：要么含中文，要么形如 SHELL-105 带短横线+数字；排除界面标签、方法名和类名脏值 */
    private fun isDeviceToken(s: String): Boolean {
        val t = s.trim()
        if (t in uiLabels) return false
        if (!looksLikeDeviceName(t)) return false
        if (t.contains(" ") || t.contains(".") || t.contains("(") || t.contains(")") ||
            t.contains("[") || t.contains("]") || t.contains("/") || t.contains("@")) return false
        val hasCjk = t.any { it in '一'..'鿿' }
        val hasDashDigit = t.contains("-") && t.substringAfterLast("-").any { it.isDigit() }
        return hasCjk || hasDashDigit
    }

    private fun findActivity(ctx: Context?): Activity? {
        var cur: Context = ctx ?: return activityFromThread()
        repeat(8) {
            when (cur) {
                is Activity -> return cur as Activity
                is ContextWrapper -> cur = (cur as ContextWrapper).baseContext
                else -> return activityFromThread()
            }
        }
        return activityFromThread()
    }

    /** 上下文链取不到时，从 ActivityThread 反射当前未暂停的 Activity */
    private fun activityFromThread(): Activity? = runCatching {
        val cls = Class.forName("android.app.ActivityThread")
        val thread = cls.getMethod("currentActivityThread").invoke(null)
        val map = cls.getDeclaredField("mActivities").apply { isAccessible = true }.get(thread) as Map<*, *>
        for (r in map.values) {
            r ?: continue
            val paused = runCatching {
                r.javaClass.getDeclaredField("paused").apply { isAccessible = true }.getBoolean(r)
            }.getOrDefault(false)
            if (paused) continue
            val a = runCatching {
                r.javaClass.getDeclaredField("activity").apply { isAccessible = true }.get(r) as? Activity
            }.getOrNull()
            if (a != null) return@runCatching a
        }
        null
    }.getOrNull()

    private fun cancel() {
        pending?.let { host?.removeCallbacks(it) }
        pending = null
        host = null
        fired = false
    }

    private fun log(msg: String) = XposedBridge.log("$TAG $msg")
}
