package com.beike.uuassist

import android.app.Activity
import android.app.Dialog
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.beike.uuassist.probe.LanProbe
import com.beike.uuassist.probe.ProbeService
import com.beike.uuassist.widget.UuAssistWidget

/**
 * 两个用途，共用同一个居中卡片：
 *
 * 1) 登记 / 编辑一台电脑（长按 UU 里的设备卡片拉起）：只写电脑档案，不往桌面钉组件。
 * 2) 给一个桌面方块选电脑（点未绑定方块 / 菜单「换一台」拉起）：选一台就绑上。
 *
 * 0.3.6 的交互：米白卡片居中，点卡片外任意位置即取消；不再放「取消」按钮。
 */
class BindConfigActivity : Activity() {

    private var dialog: Dialog? = null
    private var finishing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showDialog(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        closeDialog()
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

    private fun showCard(content: LinearLayout) {
        dialog = UiKit.showDialog(this, content).also { d ->
            d.setOnDismissListener {
                finishing = true
                finish()
            }
        }
    }

    private fun closeDialog() {
        dialog?.setOnDismissListener(null)
        runCatching { dialog?.dismiss() }
        dialog = null
    }

    /** 换下一张卡片时，不触发整页 finish */
    private fun switchTo(build: () -> Unit) {
        closeDialog()
        build()
    }

    // ---------------- 登记 / 编辑电脑档案 ----------------

    private fun showRegister(deviceName: String) {
        val profile = BindStore.getProfile(this, deviceName)
        val editing = profile != null
        val content = UiKit.card(this)
        content.addView(UiKit.title(this, if (editing) "编辑这台电脑" else "登记这台电脑"))
        content.addView(UiKit.subtitle(this,
            if (editing) "改的是这台电脑的档案，绑着它的桌面方块会一起更新"
            else "只登记档案，不会往桌面钉方块"
        ))
        content.addView(UiKit.spacer(this, 16))

        val rawEdit: EditText?
        if (deviceName.isBlank()) {
            val (rawWrap, raw) = UiKit.fieldBlock(
                this, "UU 里显示的电脑名", "如 TOPAZ-107", "", false
            )
            content.addView(rawWrap)
            content.addView(UiKit.spacer(this, 12))
            rawEdit = raw
        } else {
            rawEdit = null
        }

        val labelDefault = profile?.label ?: BindStore.shortLabel(deviceName).ifBlank { deviceName }
        val (nameWrap, nameEdit) = UiKit.fieldBlock(
            this, "桌面方块上显示的名字", "如 107", labelDefault, false
        )
        content.addView(nameWrap)
        content.addView(UiKit.spacer(this, 12))

        val hostDefault = profile?.host ?: BindStore.deriveHost(deviceName, wifiIp())
        val (ipWrap, ipEdit) = UiKit.fieldBlock(
            this, "局域网 IP", "可留空自动识别，如 192.168.0.107", hostDefault, true
        )
        content.addView(ipWrap)
        content.addView(UiKit.spacer(this, 9))

        content.addView(TextView(this).apply {
            text = "IP 留空会自动认：名字末尾数字当 IP（TOPAZ-107 → .107），或用 UU 缓存里的地址。"
            setTextColor(UiKit.INK3)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10.5f)
            includeFontPadding = false
            setLineSpacing(UiKit.dp(this@BindConfigActivity, 3).toFloat(), 1f)
        })

        val error = TextView(this).apply {
            setTextColor(UiKit.RED_DK)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10.5f)
            includeFontPadding = false
            visibility = View.GONE
            setPadding(0, UiKit.dp(this@BindConfigActivity, 8), 0, 0)
        }
        content.addView(error)

        content.addView(UiKit.spacer(this, 12))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        actions.addView(UiKit.primaryButton(this, "保存") {
            val raw = rawEdit?.text?.toString()?.trim().orEmpty().ifBlank { deviceName }
            val label = nameEdit.text.toString().trim().ifBlank { BindStore.shortLabel(raw) }
            val host = ipEdit.text.toString().trim()
            if (raw.isBlank()) {
                error.text = "电脑名不能为空"
                error.visibility = View.VISIBLE
                return@primaryButton
            }
            if (host.isNotBlank() && !LanProbe.isIpv4(host)) {
                error.text = "IP 格式不对，应该是 192.168.0.107 这样"
                error.visibility = View.VISIBLE
                return@primaryButton
            }
            BindStore.putProfile(this, Profile(raw, label, host, profile?.certCn ?: ""))
            UuAssistWidget.refreshAll(this)
            ProbeService.ensureStarted(this)
            ProbeService.requestProbe(this, 1_000)
            UiKit.notice(
                content, UiKit.Tone.OK,
                "已登记 $label",
                "电脑档案已保存；桌面方块不会新增，绑定关系不变"
            )
            UiKit.fitDialog(this, dialog)
            UiKit.autoFade(dialog, content, 1_500, 400) { finish() }
        })
        content.addView(actions)

        showCard(content)
    }

    // ---------------- 给方块选电脑 ----------------

    private fun showChoose(widgetId: Int) {
        val computers = BindStore.knownComputers(this, wifiIp())
        if (computers.isEmpty()) {
            showManualChoose(widgetId)
            return
        }
        val bound = BindStore.getBinding(this, widgetId) != null
        val content = UiKit.card(this)
        content.addView(UiKit.title(this, "这个方块控制哪台电脑？"))
        content.addView(UiKit.subtitle(this, "选一台电脑，这个桌面方块以后就归它管"))
        content.addView(UiKit.spacer(this, 14))

        computers.forEachIndexed { index, p ->
            if (index > 0) content.addView(UiKit.divider(this))
            val host = if (p.host.isBlank()) "IP 待识别" else p.host
            val badge = if (p.label.length <= 3) p.label else "PC"
            content.addView(UiKit.itemRow(
                this, badge, UiKit.LILAC, UiKit.PURPLE_DEEP,
                p.label, host, true
            ) {
                bind(widgetId, p, content)
            })
        }

        if (bound) {
            content.addView(UiKit.spacer(this, 6))
            content.addView(UiKit.divider(this))
            content.addView(UiKit.spacer(this, 10))
            val footer = LinearLayout(this).apply { gravity = Gravity.START }
            footer.addView(UiKit.dangerButton(this, "解绑这个方块") {
                BindStore.removeBinding(this, widgetId)
                UuAssistWidget.refreshAll(this)
                ProbeService.ensureStarted(this)
                UiKit.notice(
                    content, UiKit.Tone.OK,
                    "已解绑",
                    "方块变回「点我绑定」，电脑档案还在，下次还能选回来"
                )
                UiKit.fitDialog(this, dialog)
                UiKit.autoFade(dialog, content, 1_500, 400) { finish() }
            })
            content.addView(footer)
        }

        showCard(content)
    }

    private fun bind(widgetId: Int, p: Profile, content: LinearLayout) {
        BindStore.putProfile(this, p)
        BindStore.bindWidget(this, widgetId, p)
        UuAssistWidget.refreshAll(this)
        ProbeService.ensureStarted(this)
        ProbeService.requestProbe(this, 1_000)
        UiKit.notice(
            content, UiKit.Tone.OK,
            "已绑定 ${p.label}",
            "方块会在几秒内显示这台电脑的开关状态"
        )
        UiKit.fitDialog(this, dialog)
        UiKit.autoFade(dialog, content, 1_500, 400) { finish() }
    }

    /** 名单为空（从没打开过 UU）时的兜底：手动填一台 */
    private fun showManualChoose(widgetId: Int) {
        val content = UiKit.card(this)
        content.addView(UiKit.title(this, "手动登记一台电脑"))
        content.addView(UiKit.subtitle(this, "UU 里还没见过电脑，先填一台也能用"))
        content.addView(UiKit.spacer(this, 16))

        val (rawWrap, rawEdit) = UiKit.fieldBlock(
            this, "UU 里显示的电脑名", "如 TOPAZ-107", "", false
        )
        content.addView(rawWrap)
        content.addView(UiKit.spacer(this, 12))
        val (labelWrap, labelEdit) = UiKit.fieldBlock(
            this, "桌面方块上显示的名字", "如 107", "", false
        )
        content.addView(labelWrap)
        content.addView(UiKit.spacer(this, 12))
        val (ipWrap, ipEdit) = UiKit.fieldBlock(
            this, "局域网 IP", "可留空自动识别", "", true
        )
        content.addView(ipWrap)

        val error = TextView(this).apply {
            setTextColor(UiKit.RED_DK)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10.5f)
            includeFontPadding = false
            visibility = View.GONE
            setPadding(0, UiKit.dp(this@BindConfigActivity, 8), 0, 0)
        }
        content.addView(error)
        content.addView(UiKit.spacer(this, 12))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        actions.addView(UiKit.primaryButton(this, "绑定") {
            val raw = rawEdit.text.toString().trim()
            val label = labelEdit.text.toString().trim().ifBlank { BindStore.shortLabel(raw) }
            val host = ipEdit.text.toString().trim()
            if (raw.isBlank()) {
                error.text = "电脑名不能为空"
                error.visibility = View.VISIBLE
                return@primaryButton
            }
            if (host.isNotBlank() && !LanProbe.isIpv4(host)) {
                error.text = "IP 格式不对，应该是 192.168.0.107 这样"
                error.visibility = View.VISIBLE
                return@primaryButton
            }
            bind(widgetId, Profile(raw, label, host), content)
        })
        content.addView(actions)
        showCard(content)
    }

    /** 长按落点识别不出来时的兜底：绝不默认第一台，让用户自己点 */
    private fun showCandidatePicker(names: Array<String>) {
        val content = UiKit.card(this)
        content.addView(UiKit.title(this, "你按的是哪台电脑？"))
        content.addView(UiKit.subtitle(this, "长按的落点没认出来，先手动选一台"))
        content.addView(UiKit.spacer(this, 12))

        names.forEachIndexed { index, name ->
            if (index > 0) content.addView(UiKit.divider(this))
            val short = BindStore.shortLabel(name)
            content.addView(UiKit.itemRow(
                this, if (short.length <= 3) short else "PC",
                UiKit.LILAC, UiKit.PURPLE_DEEP,
                short, name, true
            ) {
                switchTo { showRegister(name) }
            })
        }

        if (UuA11yService.instance == null) {
            content.addView(UiKit.spacer(this, 12))
            val hint = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(UiKit.LILAC)
                    cornerRadius = UiKit.dp(this@BindConfigActivity, 16).toFloat()
                    setStroke(UiKit.dp(this@BindConfigActivity, 1), UiKit.LILAC2)
                }
                setPadding(
                    UiKit.dp(this@BindConfigActivity, 14),
                    UiKit.dp(this@BindConfigActivity, 11),
                    UiKit.dp(this@BindConfigActivity, 14),
                    UiKit.dp(this@BindConfigActivity, 7)
                )
            }
            hint.addView(TextView(this).apply {
                text = "开启「无障碍」后，长按就能直接认出你按的是哪台，不用每次手动选。"
                setTextColor(UiKit.INK2)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10.5f)
                includeFontPadding = false
                setLineSpacing(UiKit.dp(this@BindConfigActivity, 3).toFloat(), 1f)
            })
            hint.addView(UiKit.textAction(this, "去开启") {
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                finish()
            })
            content.addView(hint)
        }

        showCard(content)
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

    override fun onDestroy() {
        if (!finishing) {
            dialog?.setOnDismissListener(null)
            runCatching { dialog?.dismiss() }
        }
        super.onDestroy()
    }
}
