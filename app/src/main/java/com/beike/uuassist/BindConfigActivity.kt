package com.beike.uuassist

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.beike.uuassist.probe.ProbeService
import com.beike.uuassist.widget.UuAssistWidget
import java.util.concurrent.TimeUnit

/**
 * 绑定弹窗：模块钩子在 UU 远程里长按设备卡片后拉起。
 * 透明、无历史、不进桌面；先校验 token，只接受模块自己发来的绑定请求。
 *
 * 两行输入：组件名称（可改成 107 这种短名）、电脑的局域网 IP（可留空，自动识别：
 * 名字末尾的数字 / UU 缓存里的 IP / 扫网段）。确认后把记录存成待绑定，再走系统标准
 * requestPinAppWidget 把组件固定到桌面；桌面分配好 widgetId 后，组件 onUpdate 会把待绑定记录挂上去。
 *
 * 带widgetId 进来是「编辑」模式：改名称 / 改 IP，直接更新已有组件（点「?」组件进来）。
 *
 * 启动模式是 singleInstance：上一张卡片的窗口还在时又长按另一张，走 onNewIntent 换内容，
 * 不会把新设备名丢掉。
 */
class BindConfigActivity : Activity() {

    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showDialog(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dialog?.dismiss()
        showDialog(intent)
    }

    private fun showDialog(src: Intent) {
        if (src.getStringExtra(BindStore.EXTRA_TOKEN) != BindStore.TOKEN) {
            finish()
            return
        }
        val widgetId = src.getIntExtra(BindStore.EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val editing = widgetId != AppWidgetManager.INVALID_APPWIDGET_ID
        val deviceName = src.getStringExtra(BindStore.EXTRA_DEVICE_NAME).orEmpty()
        // 长按的设备如果已经有组件了，就走「编辑」：改名称/IP 直接更新那个组件，不再多钉一个
        val existingBoundId = if (!editing && deviceName.isNotBlank()) {
            BindStore.allBindings(this).entries.firstOrNull { it.value.deviceName == deviceName }?.key
                ?: AppWidgetManager.INVALID_APPWIDGET_ID
        } else AppWidgetManager.INVALID_APPWIDGET_ID
        val targetId = if (editing) widgetId else existingBoundId
        val editingNow = targetId != AppWidgetManager.INVALID_APPWIDGET_ID
        val existing = if (editingNow) BindStore.getBinding(this, targetId) else null
        val initialLabel = existing?.label ?: deviceName
        val initialHost = existing?.host ?: ""

        val pad = (16 * resources.displayMetrics.density).toInt()
        fun field(text: String, hintRes: Int, numeric: Boolean = false) = EditText(this).apply {
            inputType = if (numeric) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI else InputType.TYPE_CLASS_TEXT
            setText(text)
            setSelection(text.length)
            hint = getString(hintRes)
            setSingleLine()
            setPadding(pad, pad / 3, pad, pad / 3)
        }
        val nameEdit = field(initialLabel, R.string.bind_name_hint)
        val ipEdit = field(initialHost, R.string.bind_ip_hint, numeric = true)
        val tip = TextView(this).apply {
            setText(R.string.bind_ip_tip)
            textSize = 12f
            setPadding(pad, pad / 6, pad, 0)
            setTextColor(0xFF9A9AA0.toInt())
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(nameEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(ipEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 2 })
            addView(tip)
        }

        dialog = AlertDialog.Builder(this)
            .setTitle(if (editingNow) R.string.bind_edit_title else R.string.bind_title)
            .setView(container)
            .setNegativeButton(R.string.bind_cancel) { _, _ -> finish() }
            .setPositiveButton(if (editingNow) R.string.bind_save else R.string.bind_confirm) { _, _ ->
                val label = nameEdit.text.toString().trim()
                val host = ipEdit.text.toString().trim()
                if (editingNow) {
                    val b = existing ?: Binding(deviceName, label)
                    b.label = label.ifBlank { b.deviceName }
                    if (host != b.host) {
                        b.host = host
                        b.certCn = ""
                        b.state = Binding.STATE_UNKNOWN
                        b.failStreak = 0
                        b.lanAt = 0
                    }
                    BindStore.putBinding(this, targetId, b)
                    UuAssistWidget.refreshAll(this)
                    ProbeService.ensureStarted(this)
                    finish()
                    return@setPositiveButton
                }
                // 钩子没认出设备名时，直接用用户填写的短名作为绑定键，不存「未识别设备」这种脏值
                val key = deviceName.ifBlank { label }
                // 桌面上已经有从组件列表拖出来、还没绑定的组件时，优先把它用掉，不再新钉一个
                val reused = reuseUnboundWidget(key, label, host)
                val pinned = if (reused) {
                    BindStore.clearPending(this)
                    false
                } else {
                    // 先存待绑定记录：桌面给新组件分配 id 后，组件 onUpdate 会把它挂上去
                    BindStore.savePending(this, key, label, host)
                    ensureShortcutAppOp()
                    pinWidget()
                }
                // 系统固定组件的确认/摆放流程需要宿主 Activity 还在前台；
                // 参照日刻做法，延后一段时间再退出，避免请求刚发出去就被回收。
                if (pinned) {
                    Handler(Looper.getMainLooper()).postDelayed({ finish() }, 10_000)
                } else {
                    finish()
                }
            }
            .setOnCancelListener { finish() }
            .show()
    }

    /** 桌面上若有「从组件列表拖出来但没绑定」的组件，就把这次绑定挂到它上面，返回 true */
    private fun reuseUnboundWidget(deviceName: String, label: String, host: String): Boolean {
        val manager = AppWidgetManager.getInstance(this) ?: return false
        val ids = manager.getAppWidgetIds(ComponentName(this, UuAssistWidget::class.java))
        val bound = BindStore.allBindings(this).keys
        val free = ids.firstOrNull { it != AppWidgetManager.INVALID_APPWIDGET_ID && it !in bound } ?: return false
        BindStore.putBinding(this, free, Binding(deviceName, label, host = host.trim()))
        UuAssistWidget.refreshAll(this)
        ProbeService.ensureStarted(this)
        return true
    }

    /**
     * MIUI 每次更新安装都会把「桌面快捷方式」开关(OP 10017)打回 ignore，导致钉组件被桌面拒绝。
     * 这台机器有 root，这里在钉组件前顺手用 su 放行一次，省得每次更新都得手动敲命令。
     * 没有 su 或被拒绝时静默跳过，不影响其它功能。
     */
    private fun ensureShortcutAppOp() {
        runCatching {
            val p = ProcessBuilder("su", "-c", "appops set $packageName 10017 allow")
                .redirectErrorStream(true)
                .start()
            p.waitFor(2, TimeUnit.SECONDS)
            p.destroy()
        }
    }

    private fun pinWidget(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val manager = AppWidgetManager.getInstance(this) ?: return false
        if (!manager.isRequestPinAppWidgetSupported) return false
        val provider = ComponentName(this, UuAssistWidget::class.java)
        manager.requestPinAppWidget(provider, null, null)
        return true
    }
}
