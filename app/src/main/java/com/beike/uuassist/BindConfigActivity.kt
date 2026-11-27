package com.beike.uuassist

import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.beike.uuassist.probe.LanProbe
import com.beike.uuassist.probe.ProbeService
import com.beike.uuassist.widget.UuAssistWidget

/**
 * 两个用途，共用同一个窗口：
 *
 * 1) 登记 / 编辑一台电脑（长按 UU 里的设备卡片拉起）：
 *    只写电脑档案（显示名 + 局域网 IP），不往桌面钉组件。
 *    桌面方块由用户自己从组件列表拖，拖出来是「未绑定」，点它再选电脑。
 *
 * 2) 给一个桌面方块选电脑（点未绑定方块 / 菜单里「换一台」拉起）：
 *    列出 UU 里见过的电脑（登记过的在前），选一台就绑上。
 *
 * 启动模式是 singleInstance：上一张卡片的窗口还在时又长按另一张，走 onNewIntent 换内容。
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
        val mode = src.getStringExtra(BindStore.EXTRA_MODE) ?: BindStore.MODE_REGISTER
        val widgetId = src.getIntExtra(BindStore.EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val deviceName = src.getStringExtra(BindStore.EXTRA_DEVICE_NAME).orEmpty()
        val candidates = src.getStringArrayExtra(BindStore.EXTRA_CANDIDATES)

        if (mode == BindStore.MODE_CHOOSE) {
            if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
                finish()
                return
            }
            showChoose(widgetId)
            return
        }
        // 长按没认出是哪张卡片：先让用户选一台，再进登记
        if (deviceName.isBlank() && !candidates.isNullOrEmpty()) {
            showCandidatePicker(candidates)
            return
        }
        showRegister(deviceName)
    }

    /** 长按落点识别不出来时的兜底：绝不默认第一台，让用户自己点 */
    private fun showCandidatePicker(names: Array<String>) {
        if (UuA11yService.instance == null) {
            toast("开启「无障碍」后，长按就能直接认出你按的是哪台")
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("你按的是哪台电脑？")
            .setItems(names) { _, which ->
                dialog?.dismiss()
                showRegister(names[which])
            }
            .setNegativeButton("取消") { _, _ -> finish() }
        if (UuA11yService.instance == null) {
            builder.setPositiveButton("去开启") { _, _ ->
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                finish()
            }
        }
        dialog = builder
            .setOnCancelListener { finish() }
            .show()
    }

    /** 登记 / 编辑一台电脑的档案 */
    private fun showRegister(deviceName: String) {
        val profile = BindStore.getProfile(this, deviceName)
        val editing = profile != null
        val pad = (16 * resources.displayMetrics.density).toInt()

        fun field(text: String, hint: String, numeric: Boolean = false) = EditText(this).apply {
            inputType = if (numeric) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI else InputType.TYPE_CLASS_TEXT
            setText(text)
            setSelection(text.length)
            this.hint = hint
            setSingleLine()
            setPadding(pad, pad / 3, pad, pad / 3)
        }

        // 长按进来一般都有原始设备名；没有（手动登记）才多要一个「原始名字」
        val rawEdit = if (deviceName.isBlank()) field("", "UU 里显示的电脑名（如 TOPAZ-107）") else null
        val labelDefault = profile?.label ?: BindStore.shortLabel(deviceName).ifBlank { deviceName }
        val hostDefault = profile?.host ?: BindStore.deriveHost(deviceName, wifiIp())
        val nameEdit = field(labelDefault, "组件上显示的名字（如 107）")
        val ipEdit = field(hostDefault, "局域网 IP（可留空自动识别）", numeric = true)
        val tip = TextView(this).apply {
            text = "IP 留空会自动认：名字末尾数字当 IP（TOPAZ-107 → .107），或用 UU 缓存里的地址。"
            textSize = 12f
            setPadding(pad, pad / 6, pad, 0)
            setTextColor(0xFF9A9AA0.toInt())
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            rawEdit?.let {
                addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            addView(nameEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 2 })
            addView(ipEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 2 })
            addView(tip)
        }

        val title = when {
            editing -> "编辑这台电脑"
            deviceName.isBlank() -> "登记一台电脑"
            else -> "登记这台电脑"
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(container)
            .setNegativeButton("取消") { _, _ -> finish() }
            .setPositiveButton("保存") { _, _ ->
                val raw = rawEdit?.text?.toString()?.trim().orEmpty().ifBlank { deviceName }
                val label = nameEdit.text.toString().trim().ifBlank { BindStore.shortLabel(raw) }
                val host = ipEdit.text.toString().trim()
                if (raw.isBlank()) {
                    toast("电脑名不能为空")
                    return@setPositiveButton
                }
                BindStore.putProfile(this, Profile(raw, label, host, profile?.certCn ?: ""))
                UuAssistWidget.refreshAll(this)
                ProbeService.ensureStarted(this)
                toast("已登记 $label")
                finish()
            }
            .setOnCancelListener { finish() }
            .show()
    }

    /** 点未绑定方块：选一台电脑 */
    private fun showChoose(widgetId: Int) {
        val computers = BindStore.knownComputers(this, wifiIp())
        if (computers.isEmpty()) {
            showManualChoose(widgetId)
            return
        }
        val rows = computers.map { c ->
            if (c.host.isBlank()) "${c.label}　IP 待识别" else "${c.label}　${c.host}"
        }.toTypedArray()
        val bound = BindStore.getBinding(this, widgetId) != null
        val builder = AlertDialog.Builder(this)
            .setTitle("这个方块控制哪台电脑？")
            .setItems(rows) { _, which ->
                dialog?.dismiss()
                bind(widgetId, computers[which])
            }
        if (bound) {
            // 已绑定的方块从「换一台」进来时，顺手给一个解绑出口；
            // 解绑只清组件绑定，电脑档案留着，下次还能从名单里选回来。
            builder.setNegativeButton("解绑这个方块") { _, _ ->
                dialog?.dismiss()
                BindStore.removeBinding(this, widgetId)
                UuAssistWidget.refreshAll(this)
                ProbeService.ensureStarted(this)
                toast("已解绑，方块变回「点我绑定」")
                finish()
            }
        } else {
            builder.setNegativeButton("取消") { _, _ -> finish() }
        }
        dialog = builder
            .setOnCancelListener { finish() }
            .show()
    }

    /** 名单为空（从没打开过 UU）时的兜底：手动填一台 */
    private fun showManualChoose(widgetId: Int) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        fun field(text: String, hint: String, numeric: Boolean = false) = EditText(this).apply {
            inputType = if (numeric) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI else InputType.TYPE_CLASS_TEXT
            setText(text)
            setSelection(text.length)
            this.hint = hint
            setSingleLine()
            setPadding(pad, pad / 3, pad, pad / 3)
        }
        val rawEdit = field("", "UU 里显示的电脑名（如 TOPAZ-107）")
        val labelEdit = field("", "组件上显示的名字（如 107）")
        val ipEdit = field("", "局域网 IP（可留空自动识别）", numeric = true)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(rawEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(labelEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 2 })
            addView(ipEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 2 })
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("手动登记一台电脑")
            .setView(container)
            .setNegativeButton("取消") { _, _ -> finish() }
            .setPositiveButton("绑定") { _, _ ->
                val raw = rawEdit.text.toString().trim()
                if (raw.isBlank()) {
                    toast("电脑名不能为空")
                    return@setPositiveButton
                }
                val label = labelEdit.text.toString().trim().ifBlank { BindStore.shortLabel(raw) }
                val host = ipEdit.text.toString().trim()
                bind(widgetId, Profile(raw, label, host))
            }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun bind(widgetId: Int, p: Profile) {
        BindStore.putProfile(this, p)
        BindStore.bindWidget(this, widgetId, p)
        UuAssistWidget.refreshAll(this)
        ProbeService.ensureStarted(this)
        toast("已绑定 ${p.label}")
        finish()
    }

    private fun wifiIp(): String? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: return null
        val lp = cm.getLinkProperties(net) ?: return null
        for (la in lp.linkAddresses) {
            val ip = LanProbe.toIp(la.address as? java.net.Inet4Address) ?: continue
            if (ip.startsWith("127.")) continue
            return ip
        }
        return null
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
