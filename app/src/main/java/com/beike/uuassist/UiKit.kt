package com.beike.uuassist

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 日刻 DayTally 的视觉语言，集中在这里：
 * 米白纸底、暖紫、墨色文字、少量红与金；卡片 26dp 圆角，弹窗一律屏幕正中。
 */
object UiKit {

    val INK = 0xFF2B2338.toInt()
    val INK2 = 0xFF6A6079.toInt()
    val INK3 = 0xFFA296B2.toInt()
    val PAPER = 0xFFFBF8FF.toInt()
    val LINE = 0xFFE9DFF7.toInt()
    val LINE_SOFT = 0xFFF0E8FB.toInt()

    val RED = 0xFFD2505C.toInt()
    val RED_DK = 0xFFB43644.toInt()
    val RED_WASH = 0xFFFBEBED.toInt()

    val PURPLE = 0xFF8B76D9.toInt()
    val PURPLE_DEEP = 0xFF6E58BE.toInt()
    val LILAC = 0xFFF3ECFE.toInt()
    val LILAC2 = 0xFFE9DFFB.toInt()

    val GREEN = 0xFF2E9A6B.toInt()
    val GREEN_WASH = 0xFFE7F5EE.toInt()

    val GOLD = 0xFFF7C325.toInt()
    val GOLD_DEEP = 0xFFE0A10C.toInt()
    val GOLD_WASH = 0xFFFFF6DA.toInt()

    enum class Tone(val bg: Int, val fg: Int, val glyph: String) {
        OK(GOLD_WASH, GOLD_DEEP, "✓"),
        PROGRESS(LILAC, PURPLE_DEEP, "…"),
        ERROR(RED_WASH, RED_DK, "!"),
        ONLINE(GREEN_WASH, GREEN, "✓")
    }

    fun dp(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density).toInt()

    /** 东一块西一块的卡片统一长这样 */
    fun card(c: Context): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFFFFFFFF.toInt(), 0xFFFDF9FF.toInt(), 0xFFFBF8FF.toInt())
        ).apply {
            cornerRadius = dp(c, 26).toFloat()
            setStroke(dp(c, 1), LINE)
        }
        setPadding(dp(c, 20), dp(c, 18), dp(c, 20), dp(c, 18))
        elevation = dp(c, 14).toFloat()
    }

    fun title(c: Context, text: String): TextView = TextView(c).apply {
        this.text = text
        setTextColor(INK)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        includeFontPadding = false
        letterSpacing = -0.02f
    }

    fun subtitle(c: Context, text: String): TextView = TextView(c).apply {
        this.text = text
        setTextColor(INK3)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        includeFontPadding = false
        setLineSpacing(dp(c, 3).toFloat(), 1f)
    }

    fun label(c: Context, text: String): TextView = TextView(c).apply {
        this.text = text
        setTextColor(INK2)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        includeFontPadding = false
        letterSpacing = 0.04f
    }

    fun divider(c: Context): View = View(c).apply {
        setBackgroundColor(LINE_SOFT)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 1))
    }

    fun spacer(c: Context, h: Int): View = View(c).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(c, h))
    }

    fun primaryButton(c: Context, text: String, onClick: () -> Unit): TextView =
        TextView(c).apply {
            this.text = text
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            minHeight = dp(c, 46)
            setPadding(dp(c, 20), dp(c, 12), dp(c, 20), dp(c, 12))
            background = RippleDrawable(
                ColorStateList.valueOf(0x338B76D9),
                GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(PURPLE, PURPLE_DEEP)
                ).apply { cornerRadius = dp(c, 999).toFloat() },
                null
            )
            isClickable = true
            setOnClickListener { onClick() }
        }

    fun ghostButton(c: Context, text: String, onClick: () -> Unit): TextView =
        TextView(c).apply {
            this.text = text
            gravity = Gravity.CENTER
            setTextColor(INK2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            minHeight = dp(c, 44)
            setPadding(dp(c, 18), dp(c, 10), dp(c, 18), dp(c, 10))
            background = RippleDrawable(
                ColorStateList.valueOf(0x228B76D9),
                GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(c, 999).toFloat()
                    setStroke(dp(c, 1), LINE)
                },
                null
            )
            isClickable = true
            setOnClickListener { onClick() }
        }

    fun dangerButton(c: Context, text: String, onClick: () -> Unit): TextView =
        TextView(c).apply {
            this.text = text
            setTextColor(RED_DK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(c, 42)
            setPadding(dp(c, 14), dp(c, 9), dp(c, 14), dp(c, 9))
            background = RippleDrawable(
                ColorStateList.valueOf(0x33D2505C),
                GradientDrawable().apply {
                    setColor(RED_WASH)
                    cornerRadius = dp(c, 14).toFloat()
                    setStroke(dp(c, 1), 0x33D2505C)
                },
                null
            )
            isClickable = true
            setOnClickListener { onClick() }
        }

    fun textAction(c: Context, text: String, color: Int = PURPLE_DEEP, onClick: () -> Unit): TextView =
        TextView(c).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(c, 40)
            setPadding(dp(c, 8), dp(c, 6), dp(c, 2), dp(c, 6))
            isClickable = true
            setOnClickListener { onClick() }
        }

    /** 带小圆标的菜单/名单行。禁用时整行降到 38% 不透明度。 */
    fun itemRow(
        c: Context,
        badge: String,
        badgeBg: Int,
        badgeFg: Int,
        title: String,
        sub: String,
        enabled: Boolean,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(c, 58)
            setPadding(dp(c, 4), dp(c, 10), dp(c, 2), dp(c, 10))
            isClickable = enabled
            if (enabled) setOnClickListener { onClick() }
        }
        val badgeView = TextView(c).apply {
            text = badge
            gravity = Gravity.CENTER
            setTextColor(badgeFg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (badge.length <= 3) 11f else 9f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            includeFontPadding = false
            background = GradientDrawable().apply {
                setShape(GradientDrawable.OVAL)
                setColor(badgeBg)
                setStroke(dp(c, 1), 0x228B76D9)
            }
        }
        row.addView(badgeView, LinearLayout.LayoutParams(dp(c, 36), dp(c, 36)))

        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(c).apply {
            text = title
            setTextColor(INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            includeFontPadding = false
        })
        if (sub.isNotBlank()) {
            col.addView(TextView(c).apply {
                text = sub
                setTextColor(INK3)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                includeFontPadding = false
                setPadding(0, dp(c, 3), 0, 0)
            })
        }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(c, 12)
        })

        row.addView(TextView(c).apply {
            text = "›"
            setTextColor(INK3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(dp(c, 24), dp(c, 36)))

        if (!enabled) row.alpha = 0.38f
        return row
    }

    /** 输入框：上方小标签 + 白底圆角输入区 */
    fun fieldBlock(
        c: Context,
        labelText: String,
        hintText: String,
        value: String,
        numeric: Boolean = false
    ): Pair<LinearLayout, EditText> {
        val wrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(label(c, labelText))
        val et = EditText(c).apply {
            this.hint = hintText
            setText(value)
            setSelection(value.length)
            setTextColor(INK)
            setHintTextColor(INK3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            includeFontPadding = false
            isSingleLine = true
            inputType = if (numeric) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            setPadding(dp(c, 14), dp(c, 11), dp(c, 14), dp(c, 11))
            minimumHeight = dp(c, 48)
            background = fieldBackground(c)
        }
        wrap.addView(et, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(c, 7) })
        return wrap to et
    }

    private fun fieldBackground(c: Context): StateListDrawable {
        fun shape(fill: Int, stroke: Int) = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(c, 14).toFloat()
            setStroke(dp(c, 1), stroke)
        }
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_focused),
                shape(0xFFFFFFFF.toInt(), PURPLE)
            )
            addState(intArrayOf(), shape(0xFFFFFFFF.toInt(), LINE))
        }
    }

    /** 居中的弹窗。点卡片外的任何位置都会关闭（Dialog 自带 touch outside 取消）。 */
    fun showDialog(owner: Activity, card: View): Dialog {
        val scroll = ScrollView(owner).apply {
            isFillViewport = false
            clipToPadding = false
            setPadding(0, dp(owner, 10), 0, dp(owner, 10))
            addView(card, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        val dialog = Dialog(owner)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(scroll)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnShowListener {
            val w: Window = dialog.window ?: return@setOnShowListener
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(0.30f)
            w.setGravity(Gravity.CENTER)
            val width = (owner.resources.displayMetrics.widthPixels * 0.88f).toInt()
            w.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        card.alpha = 0f
        card.scaleX = 0.96f
        card.scaleY = 0.96f
        card.post {
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
        }
        dialog.show()
        return dialog
    }

    /** 卡片内容变短（比如换成结果提示）后，让窗口重新按内容高度居中 */
    fun fitDialog(owner: Activity, dialog: Dialog?) {
        val w = dialog?.window ?: return
        val width = (owner.resources.displayMetrics.widthPixels * 0.88f).toInt()
        w.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        w.setGravity(Gravity.CENTER)
    }

    private var lastToast: Toast? = null

    /**
     * 底部半透明小胶囊，只放一行字。
     * 和系统「Shell 已被授予超级用户权限」那种提示一样：不挡桌面、不抢焦点、自己淡出。
     */
    fun capsuleToast(context: Context, text: String, tone: Tone = Tone.OK): Toast {
        lastToast?.cancel()
        val c = context.applicationContext
        val view = TextView(c).apply {
            this.text = text
            gravity = Gravity.CENTER
            setTextColor(if (tone == Tone.ERROR) RED_DK else INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            includeFontPadding = false
            setPadding(dp(c, 17), dp(c, 8), dp(c, 17), dp(c, 8))
            background = GradientDrawable().apply {
                setColor(0xCCFBF8FF.toInt())
                cornerRadius = dp(c, 26).toFloat()
            }
        }
        val toast = Toast(c).apply {
            this.view = view
            duration = Toast.LENGTH_LONG
            setGravity(Gravity.BOTTOM, 0, dp(c, 94))
        }
        lastToast = toast
        toast.show()
        return toast
    }

    /** 在已经显示的卡片上换成一条结果提示：图标 + 标题 + 说明 */
    fun notice(card: LinearLayout, tone: Tone, noticeTitle: String, noticeSub: String) {
        card.animate().cancel()
        card.alpha = 1f
        card.removeAllViews()
        val row = LinearLayout(card.context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val icon = TextView(card.context).apply {
            text = tone.glyph
            gravity = Gravity.CENTER
            setTextColor(tone.fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            includeFontPadding = false
            background = GradientDrawable().apply {
                setShape(GradientDrawable.OVAL)
                setColor(tone.bg)
                setStroke(dp(card.context, 1), 0x228B76D9)
            }
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(card.context, 48), dp(card.context, 48)))
        val col = LinearLayout(card.context).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(card.context).apply {
            text = noticeTitle
            setTextColor(INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            includeFontPadding = false
        })
        col.addView(TextView(card.context).apply {
            text = noticeSub
            setTextColor(INK2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            includeFontPadding = false
            setPadding(0, dp(card.context, 5), 0, 0)
            setLineSpacing(dp(card.context, 3).toFloat(), 1f)
        })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(card.context, 14)
        })
        card.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    /** 停一会儿，整张卡片淡出。 */
    fun autoFade(dialog: Dialog?, card: View, delayMs: Long, durationMs: Long, onDone: () -> Unit) {
        card.animate().cancel()
        card.animate()
            .alpha(0f)
            .setStartDelay(delayMs)
            .setDuration(durationMs)
            .withEndAction {
                runCatching {
                    if (dialog?.isShowing == true) dialog.dismiss()
                }
                onDone()
            }
            .start()
    }
}
