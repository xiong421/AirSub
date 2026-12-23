package com.airsub.offline.overlay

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
import com.airsub.offline.SubtitleMode

/**
 * 纯透明镂空点穿透字幕层：
 * - 观影锁定态除描边字形外 100% 透明且完全点穿透
 * - 针对 Sakura-7B 端侧推理支持「整句定稿后逐 Token 原地顺滑追加」，首字约 0.4s 且零推翻零闪烁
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
    private var lastSeqId: Long = -1L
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

        dragBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(195, 18, 24, 38))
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

    fun applyStyle(newMode: SubtitleMode, zhSizeSp: Float, jaSizeSp: Float, strokeWidthDp: Float) {
        mode = newMode
        tvZh.setTextSize(TypedValue.COMPLEX_UNIT_SP, zhSizeSp)
        tvJa.setTextSize(TypedValue.COMPLEX_UNIT_SP, jaSizeSp)
        tvZh.setStrokeStyle(Color.BLACK, strokeWidthDp)
        tvJa.setStrokeStyle(Color.BLACK, (strokeWidthDp * 0.8f).coerceAtLeast(1.5f))
        refreshTextViews()
    }

    fun setUnlocked(isUnlocked: Boolean) {
        unlocked = isUnlocked
        dragBar.visibility = if (isUnlocked) View.VISIBLE else View.GONE
        if (isUnlocked) {
            mainHandler.removeCallbacks(autoHideRunnable)
            animate().cancel()
            alpha = 1f
            if (currentZh.isBlank() && currentJa.isBlank()) {
                tvZh.text = "浮影字幕·离线版 预览（拖动调节位置）"
                tvJa.text = "ここに日本語字幕が表示されます"
                tvZh.visibility = View.VISIBLE
                tvJa.visibility = if (mode == SubtitleMode.BILINGUAL) View.VISIBLE else View.GONE
            }
        } else {
            scheduleAutoHide(5500L)
        }
    }

    fun showStatusHint(hintZh: String, hintJa: String = "", durationMs: Long = 4500L) {
        currentZh = hintZh
        currentJa = hintJa
        tvZh.alpha = 0.90f
        tvJa.alpha = 0.85f
        refreshTextViews()
        revealAndScheduleHide(durationMs)
    }

    fun onFinalJa(seqId: Long, jaText: String) {
        if (jaText.isBlank() || seqId < lastSeqId) return
        // 双语/仅中文模式下等待 Sakura-7B 首字或整句译文到达时同步刷新，杜绝翻译空窗闪空
        if (mode != SubtitleMode.JA_ONLY) return
        lastSeqId = seqId
        currentJa = jaText
        currentZh = ""
        tvZh.alpha = 1f
        tvJa.alpha = 1f
        refreshTextViews()
        revealAndScheduleHide(6500L)
    }

    fun onStreamZh(seqId: Long, jaText: String, partialZh: String) {
        if (partialZh.isBlank() || seqId < lastSeqId) return
        lastSeqId = seqId
        if (jaText.isNotBlank()) currentJa = jaText
        currentZh = partialZh
        tvZh.alpha = 0.96f
        tvJa.alpha = 0.96f
        refreshTextViews()
        revealAndScheduleHide(6500L)
    }

    fun onFinalZh(seqId: Long, jaText: String, zhText: String) {
        if (seqId < lastSeqId) return
        lastSeqId = seqId
        if (jaText.isNotBlank()) currentJa = jaText
        currentZh = zhText
        tvZh.alpha = 1f
        tvJa.alpha = 1f
        refreshTextViews()
        revealAndScheduleHide(7000L)
    }

    private fun refreshTextViews() {
        when (mode) {
            SubtitleMode.BILINGUAL -> {
                tvZh.text = currentZh
                tvJa.text = currentJa
                tvZh.visibility = if (currentZh.isNotBlank()) View.VISIBLE else View.GONE
                tvJa.visibility = if (currentJa.isNotBlank()) View.VISIBLE else View.GONE
            }
            SubtitleMode.ZH_ONLY -> {
                tvZh.text = currentZh
                tvZh.visibility = if (currentZh.isNotBlank()) View.VISIBLE else View.GONE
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

    private fun scheduleAutoHide(delayMs: Long) {
        mainHandler.removeCallbacks(autoHideRunnable)
        mainHandler.postDelayed(autoHideRunnable, delayMs)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
}
