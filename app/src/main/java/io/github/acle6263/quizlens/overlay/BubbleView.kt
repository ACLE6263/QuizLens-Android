package io.github.acle6263.quizlens.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.abs
import io.github.acle6263.quizlens.R
import io.github.acle6263.quizlens.data.Prefs

/**
 * 悬浮气泡：可拖动；点按复用最近区域，长按进入框选。
 */
class BubbleView(
    context: Context,
    private val onTap: () -> Unit,
    private val onDoubleTap: () -> Unit,
    private val onLongPress: () -> Unit,
    private val onMoved: (Int, Int) -> Unit
) : View(context) {

    private val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics) }
    private val size = dp(56f).toInt()

    var hasDetail = false
    private var pendingTap = false
    private var secondTap = false
    private val single = Runnable {
        pendingTap = false
        if (attached) onTap()
    }
    private val logo = context.getDrawable(R.drawable.ql_mark)?.mutate()
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(3f)
        color = 0xFF83FFE1.toInt()
    }
    private var opacity = 242
    private var answerSize = 22
    var label = "题"
        set(value) {
            field = value
            opacity = Prefs.opacity(context) * 255 / 100
            answerSize = Prefs.font(context)
            contentDescription = when (value) {
                "题" -> "点按识别，长按框选"
                "…" -> "识别中，点按取消"
                "!" -> "识别失败"
                "停" -> "停止自动识别"
                "扫" -> "开始自动识别"
                else -> "答案 $value，双击查看详情"
            }
            invalidate()
        }

    private val bg = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0xEE4F46E5.toInt())
        setStroke(dp(2f).toInt(), 0x73FFFFFF.toInt())
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        textSize = dp(23f)
    }

    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    var attached = false
        private set
    var posX = 0
        private set
    var posY = 0
        private set
    private var screenW = 0
    private var screenH = 0

    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var moved = false
    private var longFired = false
    private var longRunnable: Runnable? = null

    fun attach(wm: WindowManager, screenW: Int, screenH: Int, savedX: Int? = null, savedY: Int? = null) {
        this.wm = wm
        this.screenW = screenW
        this.screenH = screenH
        if (attached) return
        opacity = Prefs.opacity(context) * 255 / 100
        if (contentDescription == null) contentDescription = "点按识别，长按框选"
        if (params == null) {
            params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
        }
        posX = savedX?.coerceIn(0, (screenW - size).coerceAtLeast(0))
            ?: ((screenW - size - dp(10f)).toInt())
        posY = savedY?.coerceIn(0, (screenH - size).coerceAtLeast(0))
            ?: ((screenH * 0.28f).toInt())
        params?.x = posX
        params?.y = posY
        // addView 可能因权限运行中被回收抛 BadTokenException，失败时不能标记为已挂载，
        // 否则后续 attach 全部被 guard 挡掉，悬浮球永久消失
        attached = runCatching { wm.addView(this, params) }.isSuccess
    }

    /** 屏幕尺寸变化（旋转/折叠）后重新夹紧位置并同步窗口，防止气泡停在屏幕外够不着 */
    fun reclamp(sw: Int, sh: Int) {
        screenW = sw
        screenH = sh
        posX = posX.coerceIn(0, (screenW - size).coerceAtLeast(0))
        posY = posY.coerceIn(0, (screenH - size).coerceAtLeast(0))
        params?.x = posX
        params?.y = posY
        if (attached) runCatching { wm?.updateViewLayout(this, params) }
    }

    fun detach() {
        removeCallbacks(single)
        longRunnable?.let { removeCallbacks(it) }
        pendingTap = false
        runCatching { if (attached) wm?.removeView(this) }
        attached = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        bg.setColor(when (label) {
            "!" -> 0xFFBB5017.toInt()
            "停", "扫" -> 0xFF006D62.toInt()
            "题", "…" -> 0xFF5142DA.toInt()
            else -> 0xFF172144.toInt()
        })
        bg.alpha = opacity
        bg.setBounds(0, 0, width, height)
        bg.draw(canvas)
        if (label == "题" || label == "…") {
            val pad = dp(10f).toInt()
            logo?.setBounds(pad, pad, width - pad, height - pad)
            logo?.draw(canvas)
        } else {
            textPaint.color = if (hasDetail) 0xFF91FFE2.toInt() else Color.WHITE
            textPaint.textSize = dp(answerSize.toFloat())
            val maxWidth = width - dp(9f)
            val measured = textPaint.measureText(label)
            if (measured > maxWidth) textPaint.textSize *= maxWidth / measured
            val y = height / 2f - (textPaint.ascent() + textPaint.descent()) / 2
            canvas.drawText(label, width / 2f, y, textPaint)
        }
        if (label == "…" || label == "停") {
            val busy = label == "…"
            val time = android.os.SystemClock.uptimeMillis()
            val animate = android.animation.ValueAnimator.areAnimatorsEnabled()
            ring.alpha = if (busy || !animate) 255 else 150 + (90 * kotlin.math.sin(time / 400.0)).toInt()
            val d = dp(2f)
            canvas.drawArc(d, d, width-d, height-d, (time % 900) * 0.4f, if (busy) 115f else 360f, false, ring)
            if (animate) postInvalidateDelayed(if (busy) 34L else 100L)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (secondTap && hasDetail) {
            secondTap = false
            performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
            onDoubleTap()
        } else if (hasDetail) {
            pendingTap = true
            postDelayed(single, android.view.ViewConfiguration.getDoubleTapTimeout().toLong())
        } else onTap()
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                secondTap = pendingTap
                removeCallbacks(single)
                pendingTap = false
                downX = event.rawX
                downY = event.rawY
                moved = false
                longFired = false
                startX = posX
                startY = posY
                longRunnable = Runnable {
                    if (!moved) {
                        longFired = true
                        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                        onLongPress()
                    }
                }.also { postDelayed(it, 420) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (!moved && (abs(dx) > dp(7f) || abs(dy) > dp(7f))) {
                    moved = true
                    longRunnable?.let { removeCallbacks(it) }
                }
                if (moved) {
                    posX = (startX + dx).toInt().coerceIn(0, (screenW - size).coerceAtLeast(0))
                    posY = (startY + dy).toInt().coerceIn(0, (screenH - size).coerceAtLeast(0))
                    params?.x = posX
                    params?.y = posY
                    runCatching { wm?.updateViewLayout(this, params) }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                longRunnable?.let { removeCallbacks(it) }
                if (moved) {
                    if (Prefs.snap(context)) {
                        val gap = dp(6f).toInt()
                        posX = if (posX + size / 2 < screenW / 2) gap else (screenW - size - gap).coerceAtLeast(0)
                        params?.x = posX
                        runCatching { wm?.updateViewLayout(this, params) }
                    }
                    onMoved(posX, posY)
                } else if (!longFired) {
                    performClick()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                longRunnable?.let { removeCallbacks(it) }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
