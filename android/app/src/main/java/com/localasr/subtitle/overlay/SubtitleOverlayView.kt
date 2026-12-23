package com.localasr.subtitle.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.localasr.subtitle.SubtitleMode

/**
 * 悬浮字幕根视图：
 * - 锁定态（默认观影）：除带描边字幕文字外完全透明镂空，不绘制任何底框，完全点穿透。
 * - 解锁态（调节位置）：显示轻量半透明拖动条与「锁定穿透」按钮，单指上下拖动定位后点锁定。
 */
@SuppressLint("ViewConstructor")
class SubtitleOverlayView(
    context: Context,
    private val onDragDeltaY: (deltaY: Int) -> Unit,
    private val onRequestLock: () -> Unit
) : LinearLayout(context) {

    private val dragBar: LinearLayout
    private val tvZh: StrokeTextView
    private val tvJa: StrokeTextView
    private val mainHandler = Handler(Looper.getMainLooper())

    private var mode: SubtitleMode = SubtitleMode.BILINGUAL
    private var unlocked: Boolean = false
    private var lastSeqId: Int = -1
    private var currentZh: String = ""
    private var currentJa: String = ""
    private var lastTouchRawY: Float = 0f

    private val autoHideRunnable = Runnable {
        if (!unlocked) {
            animate().alpha(0f).setDuration(350).start()
        }
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setBackgroundColor(Color.TRANSPARENT)
        clipChildren = false
        clipToPadding = false
        val sidePad = dp(16)
        setPadding(sidePad, dp(4), sidePad, dp(4))

        // 解锁调节态提示条（观影锁定态默认 GONE，确保 100% 透明镂空）
        dragBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(190, 20, 25, 36))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.argb(180, 96, 165, 250))
            }
            visibility = View.GONE

            val hint = TextView(context).apply {
                text = "↕ 上下拖动调整字幕位置   "
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
            val lockBtn = TextView(context).apply {
                text = "锁定穿透"
                setTextColor(Color.parseColor("#34D399"))
                setTypeface(null, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(8), dp(2), dp(4), dp(2))
                setOnClickListener { onRequestLock() }
            }
            addView(hint)
            addView(lockBtn)
        }

        tvZh = StrokeTextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            maxLines = 3
        }

        tvJa = StrokeTextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FFE985"))
            setTypeface(null, Typeface.NORMAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 3
        }

        addView(dragBar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        addView(tvZh, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(tvJa, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        setOnTouchListener { _, event ->
            if (!unlocked) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchRawY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - lastTouchRawY).toInt()
                    if (dy != 0) {
                        lastTouchRawY = event.rawY
                        onDragDeltaY(dy)
                    }
                    true
                }
                else -> false
            }
        }
    }

    fun applyStyle(
        newMode: SubtitleMode,
        zhSizeSp: Float,
        jaSizeSp: Float,
        strokeWidthDp: Float
    ) {
        mode = newMode
        tvZh.setTextSize(TypedValue.COMPLEX_UNIT_SP, zhSizeSp)
        tvJa.setTextSize(TypedValue.COMPLEX_UNIT_SP, jaSizeSp)
        tvZh.setStrokeStyle(Color.BLACK, strokeWidthDp)
        tvJa.setStrokeStyle(Color.BLACK, (strokeWidthDp * 0.8f).coerceAtLeast(1.5f))
        refreshTextViews(isPartial = false)
    }

    fun setUnlocked(isUnlocked: Boolean) {
        unlocked = isUnlocked
        dragBar.visibility = if (isUnlocked) View.VISIBLE else View.GONE
        if (isUnlocked) {
            mainHandler.removeCallbacks(autoHideRunnable)
            animate().cancel()
            alpha = 1f
            if (currentZh.isBlank() && currentJa.isBlank()) {
                tvZh.text = "这里是实时中文字幕预览（拖动调节位置）"
                tvJa.text = "ここに日本語字幕が表示されます"
                tvZh.visibility = View.VISIBLE
                tvJa.visibility = if (mode == SubtitleMode.BILINGUAL) View.VISIBLE else View.GONE
            }
        } else {
            scheduleAutoHide()
        }
    }

    fun showStatusHint(hintZh: String, hintJa: String = "") {
        currentZh = hintZh
        currentJa = hintJa
        tvZh.alpha = 0.88f
        tvJa.alpha = 0.85f
        refreshTextViews(isPartial = false)
        revealAndScheduleHide(4000L)
    }

    fun onPartial(seqId: Int, jaText: String) {
        if (jaText.isBlank() || seqId < lastSeqId) return
        // 仅中文模式下不因日文 partial 提前擦除正在阅读的上一句完整中文，彻底消除闪屏
        if (mode == SubtitleMode.ZH_ONLY) return
        if (seqId > lastSeqId) {
            lastSeqId = seqId
            currentZh = ""
        }
        currentJa = jaText
        tvZh.alpha = 0.88f
        tvJa.alpha = 0.84f
        refreshTextViews(isPartial = true)
        revealAndScheduleHide(5500L)
    }

    fun onPartialZh(seqId: Int, jaText: String, zhText: String) {
        if (zhText.isBlank() || seqId < lastSeqId) return
        lastSeqId = seqId
        if (jaText.isNotBlank()) currentJa = jaText
        currentZh = zhText
        // 微信同传式边说边译并实时纠错
        tvZh.alpha = 0.90f
        tvJa.alpha = 0.86f
        refreshTextViews(isPartial = true)
        revealAndScheduleHide(5500L)
    }

    fun onFinalJa(seqId: Int, jaText: String) {
        if (jaText.isBlank() || seqId < lastSeqId) return
        // 双语/仅中文模式下等待 final_zh 一次性同时刷新中+日，避免翻译期间中文行闪空
        if (mode != SubtitleMode.JA_ONLY) return
        lastSeqId = seqId
        currentJa = jaText
        currentZh = ""
        tvZh.alpha = 1f
        tvJa.alpha = 1f
        refreshTextViews(isPartial = false)
        revealAndScheduleHide(6500L)
    }

    fun onFinalZh(seqId: Int, jaText: String, zhText: String) {
        // 丢弃比当前屏幕更新更老的乱序翻译包
        if (seqId < lastSeqId) return
        lastSeqId = seqId
        if (jaText.isNotBlank()) currentJa = jaText
        currentZh = zhText
        tvZh.alpha = 1f
        tvJa.alpha = 1f
        refreshTextViews(isPartial = false)
        revealAndScheduleHide(6500L)
    }

    private fun refreshTextViews(isPartial: Boolean) {
        when (mode) {
            SubtitleMode.BILINGUAL -> {
                tvZh.text = currentZh
                tvJa.text = currentJa
                tvZh.visibility = if (currentZh.isNotBlank()) View.VISIBLE else View.GONE
                tvJa.visibility = if (currentJa.isNotBlank()) View.VISIBLE else View.GONE
            }
            SubtitleMode.ZH_ONLY -> {
                tvZh.text = currentZh.ifBlank { if (isPartial && currentJa.isNotBlank()) "…$currentJa" else "" }
                tvZh.visibility = if (tvZh.text.isNotBlank()) View.VISIBLE else View.GONE
                tvJa.visibility = View.GONE
            }
            SubtitleMode.JA_ONLY -> {
                tvZh.visibility = View.GONE
                tvJa.text = currentJa
                tvJa.visibility = if (currentJa.isNotBlank()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun revealAndScheduleHide(delayMs: Long) {
        mainHandler.removeCallbacks(autoHideRunnable)
        animate().cancel()
        alpha = 1f
        if (!unlocked) {
            mainHandler.postDelayed(autoHideRunnable, delayMs)
        }
    }

    private fun scheduleAutoHide() {
        mainHandler.removeCallbacks(autoHideRunnable)
        mainHandler.postDelayed(autoHideRunnable, 5500L)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
}
