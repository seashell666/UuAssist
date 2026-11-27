package com.beike.uuassist

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 只读 UU 远程窗口的无障碍服务。
 *
 * UU 的设备列表是 Compose 自绘的，普通 View 树里没有卡片坐标；
 * 无障碍节点树里才有每张卡片的真实屏幕矩形。长按时把手指坐标发过来，
 * 这里找出「落点所在的、文字里含已知电脑名」的最小节点，返回电脑名。
 *
 * 服务在 Android 设置里需要用户手动开启一次；没开启时调用方会退回候选列表，
 * 不会默认抓第一台。
 */
class UuA11yService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: UuA11yService? = null
            private set

        private const val TAG = "UuA11y"
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    /**
     * 按屏幕坐标找电脑名；认不出返回 null。
     * 只在「文字里含已知电脑名」的节点里找，避免把普通文案当设备。
     */
    fun deviceAt(x: Int, y: Int): String? {
        val root = rootInActiveWindow
        Log.i(TAG, "deviceAt($x,$y) root=${root?.packageName} children=${root?.childCount ?: -1}")
        if (root == null) return null
        val known = (BindStore.allProfiles(this).keys + BindStore.allDeviceInfo(this).keys)
            .filter { it.isNotBlank() }
            .distinct()
        if (known.isEmpty()) return null

        data class Hit(val name: String, val rect: Rect)

        val hits = ArrayList<Hit>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 20 || !visited.add(n)) return
            val r = Rect()
            n.getBoundsInScreen(r)
            val texts = listOf(n.text?.toString(), n.contentDescription?.toString())
            for (t in texts) {
                if (t.isNullOrBlank()) continue
                val name = known.firstOrNull { t.contains(it) } ?: continue
                hits.add(Hit(name, Rect(r)))
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        Log.i(TAG, "known=${known.joinToString("|")} hits=${hits.joinToString(";") { "${it.name}${it.rect}" }}")
        if (hits.isEmpty()) return null

        // 1) 落点正好在某个节点矩形里：取面积最小的（最内层）
        val inside = hits.filter { it.rect.contains(x, y) }
            .sortedBy { it.rect.width().toLong() * it.rect.height().toLong() }
        if (inside.isNotEmpty()) return inside.first().name

        // 2) 文字节点比卡片小：取同一行里纵向最近的那个
        val limit = resources.displayMetrics.heightPixels / 8
        val near = hits.filter {
            Math.abs((it.rect.top + it.rect.bottom) / 2 - y) <= limit
        }.minByOrNull {
            Math.abs((it.rect.top + it.rect.bottom) / 2 - y)
        }
        return near?.name
    }
}
