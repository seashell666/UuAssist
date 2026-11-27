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
 * - 还不知道（刚绑定、还没找到电脑 IP）：深色底、空圈、问号；点一下去填 IP
 * - 手机不在局域网里：保留最后一次知道的状态，颜色变暗提示「这是旧状态」
 *
 * 状态由探测服务（局域网 TCP 探测）和 UU 远程列表页回写共同维护，组件自己只负责画。
 */
class UuAssistWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_TOGGLE = "com.beike.uuassist.WIDGET_TOGGLE"
        const val EXTRA_WIDGET_ID = "widget_id"
        private const val TARGET_PKG = "com.netease.uuremote"
        private const val OFF_FG = 0xFFC9C9CE.toInt()
        private const val STALE_OFF_FG = 0x80C9C9CE.toInt()
        private const val ON_FG = 0xFFFFFFFF.toInt()
        private const val STALE_ON_FG = 0x80FFFFFF.toInt()
        private const val RING_OFF = 0x22FFFFFF
        private const val RING_STALE = 0x14FFFFFF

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
         * 多台电脑（多个孤儿）不自动猜，避免接错，留给用户长按重新绑。
         *
         * 组件 onUpdate 和探测服务启动时都会调一次，谁先醒谁修。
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
        // 组件被放到桌面/刷新时顺手确保探测服务在跑（刚绑定的新组件就从这里启动）
        ProbeService.ensureStarted(context)
    }

    private fun render(context: Context, manager: AppWidgetManager, id: Int) {
        val binding = BindStore.getBinding(context, id)
            ?: BindStore.takePending(context)?.also { BindStore.putBinding(context, id, it) }
        manager.updateAppWidget(id, buildTile(context, binding, id))
    }

    fun buildTile(context: Context, binding: Binding?, widgetId: Int): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_tile)
        val size = RingBitmap.defaultSize(context)

        when {
            binding == null -> {
                // 还没绑定设备的占位：深色空叉
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_off)
                views.setImageViewBitmap(R.id.widget_ring, RingBitmap.draw(size, 0f, OFF_FG, RING_OFF))
                views.setTextViewText(R.id.widget_glyph, "✕")
                views.setTextColor(R.id.widget_glyph, OFF_FG)
                views.setTextViewText(R.id.widget_lbl, context.getString(R.string.widget_unbound))
                views.setTextColor(R.id.widget_lbl, OFF_FG)
            }
            binding.state == Binding.STATE_UNKNOWN -> {
                // 还不知道开没开机（通常是还没找到电脑 IP）：问号
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_off)
                views.setImageViewBitmap(R.id.widget_ring, RingBitmap.draw(size, 0f, OFF_FG, RING_OFF))
                views.setTextViewText(R.id.widget_glyph, "?")
                views.setTextColor(R.id.widget_glyph, OFF_FG)
                views.setTextViewText(R.id.widget_lbl, binding.label)
                views.setTextColor(R.id.widget_lbl, OFF_FG)
            }
            binding.state == Binding.STATE_ON -> {
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_on)
                views.setImageViewBitmap(
                    R.id.widget_ring,
                    RingBitmap.draw(size, 1f, Color.WHITE, if (binding.stale) RING_STALE else 0x3DFFFFFF)
                )
                views.setTextViewText(R.id.widget_glyph, "✓")
                views.setTextColor(R.id.widget_glyph, if (binding.stale) STALE_ON_FG else Color.WHITE)
                views.setTextViewText(R.id.widget_lbl, binding.label)
                views.setTextColor(R.id.widget_lbl, if (binding.stale) STALE_ON_FG else Color.WHITE)
            }
            else -> {
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_off)
                views.setImageViewBitmap(
                    R.id.widget_ring,
                    RingBitmap.draw(size, 0f, if (binding.stale) STALE_OFF_FG else OFF_FG, if (binding.stale) RING_STALE else RING_OFF)
                )
                views.setTextViewText(R.id.widget_glyph, "✕")
                views.setTextColor(R.id.widget_glyph, if (binding.stale) STALE_OFF_FG else OFF_FG)
                views.setTextViewText(R.id.widget_lbl, binding.label)
                views.setTextColor(R.id.widget_lbl, if (binding.stale) STALE_OFF_FG else OFF_FG)
            }
        }

        // 点组件：
        // - 还不知道开没开机（没找到 IP）→ 打开本模块的编辑窗填 IP
        // - 其它情况 → 弹出「这台电脑能干什么」菜单：进入桌面 / 关机 / 重启 / 网络唤醒。
        //   关机重启靠电脑上的小服务（电脑端/server.ps1，端口 8765），
        //   唤醒是手机直接发 WOL 魔术包。比原来"只跳 UU 首页、再点更多"少好几步。
        val needsIp = binding != null && binding.state == Binding.STATE_UNKNOWN && binding.host.isBlank()
        val pi = if (needsIp) {
            val edit = Intent(context, BindConfigActivity::class.java).apply {
                putExtra(BindStore.EXTRA_TOKEN, BindStore.TOKEN)
                putExtra(BindStore.EXTRA_WIDGET_ID, widgetId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY)
            }
            PendingIntent.getActivity(
                context, widgetId.hashCode() + 1, edit,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            val menu = Intent(context, PowerMenuActivity::class.java).apply {
                putExtra(PowerMenuActivity.EXTRA_WIDGET_ID, widgetId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY)
            }
            PendingIntent.getActivity(
                context, widgetId.hashCode(), menu,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        if (pi != null) views.setOnClickPendingIntent(R.id.tile_root, pi)
        return views
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        ids.forEach { BindStore.removeBinding(context, it) }
    }
}
