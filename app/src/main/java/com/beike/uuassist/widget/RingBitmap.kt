package com.beike.uuassist.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF

/**
 * 桌面方块的进度环（只画环，中间对勾/叉号由布局里的 TextView 负责）。
 * 位图按 160dp 绘制后由 ImageView fitCenter 等比缩放，桌面给多大都能撑满。
 * 复刻日刻 RingBitmap：开机 progress=1 满圈，关机 progress=0 空圈。
 */
object RingBitmap {

    private const val DENSITY_BASE = 160f

    fun draw(
        sizePx: Int,
        progress: Float,
        fgColor: Int,
        trackColor: Int
    ): Bitmap {
        val s = sizePx.coerceAtLeast(8)
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val cx = s / 2f
        val cy = s / 2f
        val outerR = s * 0.5f - 1f
        val stroke = s * 0.055f

        val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            color = trackColor
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawCircle(cx, cy, outerR - stroke / 2f, track)

        val p = progress.coerceIn(0f, 1f)
        if (p > 0.004f) {
            val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = stroke
                color = fgColor
                strokeCap = Paint.Cap.ROUND
            }
            val rr = outerR - stroke / 2f
            val rect = RectF(cx - rr, cy - rr, cx + rr, cy + rr)
            canvas.drawArc(rect, -90f, 360f * p, false, arc)
        }
        return bmp
    }

    fun defaultSize(ctx: Context): Int =
        Math.round(DENSITY_BASE * ctx.resources.displayMetrics.density)
}
