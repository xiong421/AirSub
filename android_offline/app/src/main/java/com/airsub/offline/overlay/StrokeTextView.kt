package com.airsub.offline.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.util.TypedValue
import androidx.appcompat.widget.AppCompatTextView

/**
 * 透明镂空描边字幕控件：
 * 背景强制全透明，双层绘制圆角黑边描边与柔光阴影，通过 isDrawingStrokePass 杜绝重绘死循环。
 */
class StrokeTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private var strokeColor: Int = Color.BLACK
    private var strokeWidthPx: Float = dpToPx(4.5f)
    private var isDrawingStrokePass: Boolean = false

    init {
        setBackgroundColor(Color.TRANSPARENT)
        includeFontPadding = true
        setShadowLayer(dpToPx(3.0f), 0f, dpToPx(1.2f), Color.argb(230, 0, 0, 0))
        applyStrokePadding()
    }

    fun setStrokeStyle(color: Int, widthDp: Float) {
        strokeColor = color
        strokeWidthPx = dpToPx(widthDp.coerceIn(0f, 12f))
        applyStrokePadding()
        invalidate()
    }

    private fun applyStrokePadding() {
        val padH = (strokeWidthPx * 1.4f).toInt().coerceAtLeast(12)
        val padV = (strokeWidthPx * 0.8f).toInt().coerceAtLeast(4)
        setPadding(padH, padV, padH, padV)
    }

    override fun invalidate() {
        if (isDrawingStrokePass) return
        super.invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (text.isNullOrEmpty()) return
        val savedColors = textColors
        val p = paint

        isDrawingStrokePass = true
        if (strokeWidthPx > 0.1f) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = strokeWidthPx
            p.strokeJoin = Paint.Join.ROUND
            p.strokeCap = Paint.Cap.ROUND
            super.setTextColor(strokeColor)
            super.onDraw(canvas)
        }

        p.style = Paint.Style.FILL
        super.setTextColor(savedColors)
        super.onDraw(canvas)
        isDrawingStrokePass = false
    }

    private fun dpToPx(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)
}
