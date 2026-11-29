package com.beike.uuassist.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.widget.RemoteViews
import com.beike.uuassist.BindConfigActivity
import com.beike.uuassist.BindStore
import com.beike.uuassist.Binding
import com.beike.uuassist.PowerMenuActivity
import com.beike.uuassist.R
import com.beike.uuassist.probe.ProbeService

/**
 * 1×1 桌面助手组件。每个实例绑定一台受控电脑：
 * - 开机：黄色底、满圈、白色对勾，名称白色
 * - 关机：深色底、空圈、灰色叉号，名称灰色
 * - 进行中（正在关机 / 重启 / 唤醒）：深色底、空圈、"…"
 * - 还没绑定电脑：深色底、空圈、"＋"、文字「点我绑定」，点一下选电脑
 * - 已绑定但还没确认状态（通常是还没找到 IP）：问号；点一下去填 IP
 * - 手机不在局域网里：保留最后一次知道的状态，颜色变暗提示「这是旧状态」
 *
 * 状态由探测服务（局域网 TCP 探测）和 UU 远程列表页回写共同维护，组件自己只负责画。
 */
class UuAssistWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_TOGGLE = "com.beike.uuassist.WIDGET_TOGGLE"
        const val EXTRA_WIDGET_ID = "widget_id"
        private const val TARGET_PKG = "com.netease.uuremote"
        private const val OFF_FG = 0xFF6A6079.toInt()
        private const val STALE_OFF_FG = 0x996A6079.toInt()
        // 确认关机后，回到之前那套黑底灰字灰叉；用户说这个才够醒目
        private const val DARK_OFF_FG = 0xFFC9C9CE.toInt()
        private const val DARK_STALE_OFF_FG = 0x80C9C9CE.toInt()
        private const val DARK_RING_OFF = 0x22FFFFFF
        private const val DARK_RING_STALE = 0x14FFFFFF
        private const val STALE_ON_FG = 0xCCFFFFFF.toInt()
        private const val RING_OFF = 0xFFE9DFF7.toInt()
        private const val RING_BUSY = 0xFF8B76D9.toInt()
        private const val PURPLE_DEEP = 0xFF6E58BE.toInt()
        private const val STALE_PURPLE = 0x996E58BE.toInt()

        /** 状态回写后刷新本模块所有桌面组件 */
        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val cn = ComponentName(context, UuAssistWidget::class.java)
            val w = UuAssistWidget()
            manager.getAppWidgetIds(cn).forEach { w.render(context, manager, it) }
        }

        /**
         * 覆盖安装后 launcher 常把组件 id 换掉（118 → 168），旧记录就成了孤儿，
         * 桌面上那个组件会变成"未绑定"的空壳，看起来像"组件没了"。
         * 这里兜住：孤儿只有一条、且恰好有一个没绑定的新组件时，直接把绑定接过去。
         * 多台电脑（多个孤儿）不自动猜，避免接错，留给用户自己点方块选。
         */
        fun adoptOrphans(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val cn = ComponentName(context, UuAssistWidget::class.java)
            val ids = manager.getAppWidgetIds(cn) ?: return
            val all = BindStore.allBindings(context)
            if (all.isEmpty()) return
            val live = ids.toSet()
            val orphans = all.keys.filter { it !in live }
            if (orphans.size != 1) return
            val free = ids.filter { BindStore.getBinding(context, it) == null }
            if (free.size != 1) return
            val oldId = orphans[0]
            val newId = free[0]
            val b = all[oldId] ?: return
            BindStore.removeBinding(context, oldId)
            BindStore.putBinding(context, newId, b)
            android.util.Log.i("UuAssist", "widget adopt: $oldId -> $newId (${b.label})")
        }
    }

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        adoptOrphans(context)
        ids.forEach { render(context, manager, it) }
        // 组件被放到桌面/刷新时顺手确保探测服务在跑（已绑定才跑）
        ProbeService.ensureStarted(context)
    }

    private fun render(context: Context, manager: AppWidgetManager, id: Int) {
        val binding = BindStore.getBinding(context, id)
        manager.updateAppWidget(id, buildTile(context, binding, id))
    }

    fun buildTile(context: Context, binding: Binding?, widgetId: Int): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_tile)
        val size = RingBitmap.defaultSize(context)
        val now = System.currentTimeMillis()
        val busyPending = binding != null && binding.busy.isNotBlank()
        val offPending = binding != null && binding.busy == Binding.BUSY_OFF
        // 关机中，但手机已经离开家里局域网：超过 60 秒还没确认，就画黑底问号，
        // 表示"指令发出去了/可能发出去了，但没法确认"，不冒充"确认关机"的纯黑叉。
        val offUnconfirmed = offPending &&
            (binding!!.stale || !binding.offAcked) &&
            now - binding.busyAt >= Binding.OFF_UNCONFIRMED_MS
        val busy = busyPending && !offUnconfirmed &&
            now - binding!!.busyAt < Binding.busyTimeoutMs(binding.busy)

        when {
            binding == null -> {
                // 还没绑定电脑的占位：米白卡片 + 空圈 + 加号 + 点我绑定
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_off)
                views.setImageViewBitmap(R.id.widget_ring, RingBitmap.draw(size, 0f, RING_OFF, RING_OFF))
                views.setTextViewText(R.id.widget_glyph, "＋")
                views.setTextColor(R.id.widget_glyph, PURPLE_DEEP)
                views.setTextViewText(R.id.widget_lbl, context.getString(R.string.widget_unbound))
                views.setTextColor(R.id.widget_lbl, PURPLE_DEEP)
            }
            busy -> {
                // 正在关机 / 重启 / 唤醒：淡紫卡片 + 紫色省略号，等探测确认后再定
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_busy)
                views.setImageViewBitmap(R.id.widget_ring, RingBitmap.draw(size, 1f, RING_BUSY, RING_OFF))
                views.setTextViewText(R.id.widget_glyph, "…")
                views.setTextColor(R.id.widget_glyph, PURPLE_DEEP)
                views.setTextViewText(R.id.widget_lbl, binding.label)
                views.setTextColor(R.id.widget_lbl, OFF_FG)
            }
            offUnconfirmed -> {
                // 关机指令发出去了（或可能发出去了），但人已离开家、一直没信号：
                // 黑底灰问号，表示"未确认"，不是"确认关机"的纯黑叉。
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_off_dark)
                views.setImageViewBitmap(
                    R.id.widget_ring,
                    RingBitmap.draw(size, 0f, DARK_STALE_OFF_FG, DARK_RING_STALE)
                )
                views.setTextViewText(R.id.widget_glyph, "?")
                views.setTextColor(R.id.widget_glyph, DARK_STALE_OFF_FG)
                views.setTextViewText(R.id.widget_lbl, binding.label)
                views.setTextColor(R.id.widget_lbl, DARK_STALE_OFF_FG)
            }
            busyPending -> {
                // "…" 等超时了还没拿到确认：显示问号，别假装已经关机
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_off)
                views.setImageViewBitmap(R.id.widget_ring, RingBitmap.draw(size, 0f, RING_OFF, RING_OFF))
                views.setTextViewText(R.id.widget_glyph, "?")
                views.setTextColor(R.id.widget_glyph, if (binding.stale) STALE_PURPLE else PURPLE_DEEP)
                views.setTextViewText(R.id.widget_lbl, binding.label)
                views.setTextColor(R.id.widget_lbl, if (binding.stale) STALE_OFF_FG else OFF_FG)
            }
            binding.state == Binding.STATE_UNKNOWN -> {
                // 已绑定但还没确认状态（通常是还没找到电脑 IP）：问号
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_off)
                views.setImageViewBitmap(R.id.widget_ring, RingBitmap.draw(size, 0f, RING_OFF, RING_OFF))
                views.setTextViewText(R.id.widget_glyph, "?")
                views.setTextColor(R.id.widget_glyph, if (binding.stale) STALE_PURPLE else PURPLE_DEEP)
                views.setTextViewText(R.id.widget_lbl, binding.label)
                views.setTextColor(R.id.widget_lbl, if (binding.stale) STALE_OFF_FG else OFF_FG)
            }
            binding.state == Binding.STATE_ON -> {
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_on)
                views.setImageViewBitmap(
                    R.id.widget_ring,
                    RingBitmap.draw(size, 1f, Color.WHITE, if (binding.stale) 0x66FFFFFF else 0x3DFFFFFF)
                )
                views.setTextViewText(R.id.widget_glyph, "✓")
                views.setTextColor(R.id.widget_glyph, if (binding.stale) STALE_ON_FG else Color.WHITE)
                views.setTextViewText(R.id.widget_lbl, binding.label)
                views.setTextColor(R.id.widget_lbl, if (binding.stale) STALE_ON_FG else Color.WHITE)
            }
            else -> {
                // 确认关机：回到旧版黑底 + 灰圈 + 灰叉，最醒目
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_off_dark)
                views.setImageViewBitmap(
                    R.id.widget_ring,
                    RingBitmap.draw(size, 0f,
                        if (binding.stale) DARK_STALE_OFF_FG else DARK_OFF_FG,
                        if (binding.stale) DARK_RING_STALE else DARK_RING_OFF)
                )
                views.setTextViewText(R.id.widget_glyph, "✕")
                views.setTextColor(R.id.widget_glyph, if (binding.stale) DARK_STALE_OFF_FG else DARK_OFF_FG)
                views.setTextViewText(R.id.widget_lbl, binding.label)
                views.setTextColor(R.id.widget_lbl, if (binding.stale) DARK_STALE_OFF_FG else DARK_OFF_FG)
            }
        }

        // 点组件：
        // - 还没绑定 → 打开"选一台电脑"（不弹菜单，不干等）
        // - 已绑定但没找到 IP → 打开登记窗填 IP
        // - 其它 → 弹出「这台电脑能干什么」菜单：开机 / 关机 / 重启 / 去 UU 里控制
        val pi = when {
            binding == null -> {
                val choose = Intent(context, BindConfigActivity::class.java).apply {
                    putExtra(BindStore.EXTRA_TOKEN, BindStore.TOKEN)
                    putExtra(BindStore.EXTRA_WIDGET_ID, widgetId)
                    putExtra(BindStore.EXTRA_MODE, BindStore.MODE_CHOOSE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY)
                }
                PendingIntent.getActivity(
                    context, widgetId.hashCode() + 20, choose,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            binding.state == Binding.STATE_UNKNOWN && binding.host.isBlank() -> {
                val reg = Intent(context, BindConfigActivity::class.java).apply {
                    putExtra(BindStore.EXTRA_TOKEN, BindStore.TOKEN)
                    putExtra(BindStore.EXTRA_WIDGET_ID, widgetId)
                    putExtra(BindStore.EXTRA_MODE, BindStore.MODE_REGISTER)
                    putExtra(BindStore.EXTRA_DEVICE_NAME, binding.deviceName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY)
                }
                PendingIntent.getActivity(
                    context, widgetId.hashCode() + 30, reg,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            else -> {
                val menu = Intent(context, PowerMenuActivity::class.java).apply {
                    putExtra(PowerMenuActivity.EXTRA_WIDGET_ID, widgetId)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY)
                }
                PendingIntent.getActivity(
                    context, widgetId.hashCode(), menu,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
        }
        views.setOnClickPendingIntent(R.id.tile_root, pi)
        return views
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        ids.forEach { BindStore.removeBinding(context, it) }
    }
}
