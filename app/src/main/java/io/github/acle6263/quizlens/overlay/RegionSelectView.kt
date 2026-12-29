package io.github.acle6263.quizlens.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.acle6263.quizlens.data.RegionPreset
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import android.view.Surface

/**
 * 全屏框选覆盖层：暗幕 + 选框（拖动移动 / 四角缩放 / 空白处拖动重画）
 * + 底部操作栏（预设条、存为预设、识别、取消）。
 */
class RegionSelectView(
    context: Context,
    private val presets: List<RegionPreset>,
    private val activePresetId: String?,
    initialRectPct: FloatArray,
    private val currentRotation: Int,
    private val onRecognize: (FloatArray) -> Unit,
    private val onSavePreset: (FloatArray) -> Unit,
    private val onApplyPreset: (String) -> Unit,
    private val onManualEdit: () -> Unit,
    private val onCancel: () -> Unit
) : FrameLayout(context) {

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private val dimPaint = Paint().apply { color = 0x8C000000.toInt() }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF22D3EE.toInt()
        strokeWidth = dp(2f)
        style = Paint.Style.STROKE
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF22D3EE.toInt() }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(12f)
        setShadowLayer(4f, 0f, 0f, 0xFF000000.toInt())
    }

    private val rect = RectF()
    private var viewW = 0
    private var viewH = 0
    private val minSize = dp(56f)
    private val handleTouchR = dp(26f)
    private var currentPresetId: String? = activePresetId
    private val initialRect = RectF()

    private enum class Mode { NONE, MOVE, RESIZE_LT, RESIZE_RT, RESIZE_LB, RESIZE_RB, CREATE }

    private var mode = Mode.NONE
    private var lastX = 0f
    private var lastY = 0f
    private var createX = 0f
    private var createY = 0f
    private var downX = 0f
    private var downY = 0f
    private val rectAtDown = RectF()

    private val chipRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val rotationHint = TextView(context).apply {
        setTextColor(0xFFFBBF24.toInt())
        textSize = 12f
        gravity = Gravity.CENTER
        visibility = View.GONE
        setPadding(0, dp(6f).toInt(), 0, 0)
    }

    private val cropView = object : View(context) {
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            viewW = w
            viewH = h
            if (oldw == 0 && oldh == 0 && rect.isEmpty) {
                initialRect.set(
                    initialRectPct[0] * w, initialRectPct[1] * h,
                    initialRectPct[2] * w, initialRectPct[3] * h
                )
                rect.set(initialRect)
                clampRect()
            }
        }

        override fun onDraw(c: Canvas) {
            drawScene(c)
        }
    }

    init {
        clipChildren = false
        addView(cropView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 顶部操作提示（不可点击，触摸会穿透到选框层）
        val hint = TextView(context).apply {
            text = "拖动选框移动 · 拖四角缩放 · 空白处拖动重新画框"
            setTextColor(0xE6FFFFFF.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
        }
        addView(hint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
            topMargin = dp(44f).toInt()
        })

        addView(buildBottomBar(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        rebuildChips()
    }

    // ---------- 窗口管理 ----------

    private var wm: WindowManager? = null

    fun attach(wm: WindowManager): Boolean {
        this.wm = wm
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // LAYOUT_IN_SCREEN：覆盖整块屏幕（含状态栏区域），保证选框百分比与截图像素 1:1 对应
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        // 失败要返回 false 让调用方处理，否则上层记录了非空引用、框选层永远打不开
        return runCatching { wm.addView(this, p) }.isSuccess
    }

    fun detach() {
        runCatching { wm?.removeView(this) }
    }

    fun rectPct(): FloatArray {
        if (viewW == 0 || viewH == 0) return floatArrayOf(0.06f, 0.15f, 0.94f, 0.62f)
        val l = (rect.left / viewW).coerceIn(0f, 1f)
        val t = (rect.top / viewH).coerceIn(0f, 1f)
        val r = (rect.right / viewW).coerceIn(0f, 1f)
        val b = (rect.bottom / viewH).coerceIn(0f, 1f)
        return floatArrayOf(min(l, r), min(t, b), max(l, r), max(t, b))
    }

    // ---------- 绘制 ----------

    private fun drawScene(c: Canvas) {
        if (viewW == 0 || viewH == 0) return
        val l = rect.left.coerceIn(0f, viewW.toFloat())
        val r = rect.right.coerceIn(0f, viewW.toFloat())
        val t = rect.top.coerceIn(0f, viewH.toFloat())
        val b = rect.bottom.coerceIn(0f, viewH.toFloat())
        if (t > 0) c.drawRect(0f, 0f, viewW.toFloat(), t, dimPaint)
        if (b < viewH) c.drawRect(0f, b, viewW.toFloat(), viewH.toFloat(), dimPaint)
        if (l > 0 && b > t) c.drawRect(0f, t, l, b, dimPaint)
        if (r < viewW && b > t) c.drawRect(r, t, viewW.toFloat(), b, dimPaint)

        c.drawRect(l, t, r, b, framePaint)
        val hr = dp(7f)
        c.drawCircle(l, t, hr, handlePaint)
        c.drawCircle(r, t, hr, handlePaint)
        c.drawCircle(l, b, hr, handlePaint)
        c.drawCircle(r, b, hr, handlePaint)

        val label = "宽${(rect.width() / viewW * 100).toInt()}% × 高${(rect.height() / viewH * 100).toInt()}%"
        val tw = labelPaint.measureText(label)
        val lx = (rect.left - tw / 2).coerceIn(dp(4f), viewW - tw - dp(4f))
        val ly = (rect.top - dp(8f)).coerceAtLeast(dp(24f))
        c.drawText(label, lx, ly, labelPaint)
    }

    // ---------- 触摸 ----------

    init {
        cropView.setOnTouchListener { _, e -> handleTouch(e) }
    }

    private fun handleTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x
                lastY = e.y
                downX = e.x
                downY = e.y
                rectAtDown.set(rect)
                mode = hitMode(e.x, e.y)
                if (mode == Mode.CREATE) {
                    createX = e.x
                    createY = e.y
                    rect.set(e.x, e.y, e.x + 1, e.y + 1)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - lastX
                val dy = e.y - lastY
                lastX = e.x
                lastY = e.y
                when (mode) {
                    Mode.MOVE -> rect.offset(dx, dy)
                    Mode.CREATE -> rect.set(
                        min(createX, e.x), min(createY, e.y),
                        max(createX, e.x), max(createY, e.y)
                    )
                    Mode.RESIZE_LT -> { rect.left += dx; rect.top += dy }
                    Mode.RESIZE_RT -> { rect.right += dx; rect.top += dy }
                    Mode.RESIZE_LB -> { rect.left += dx; rect.bottom += dy }
                    Mode.RESIZE_RB -> { rect.right += dx; rect.bottom += dy }
                    Mode.NONE -> return true
                }
                clampRect()
                cropView.invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (mode == Mode.CREATE) {
                    val dragged = Math.hypot((e.x - downX).toDouble(), (e.y - downY).toDouble()) > dp(18f)
                    if (dragged && (rect.width() < minSize || rect.height() < minSize)) {
                        val cx = rect.centerX()
                        rect.set(cx - minSize / 2, rect.centerY() - minSize / 2, cx + minSize / 2, rect.centerY() + minSize / 2)
                        clampRect()
                    } else if (!dragged) {
                        // 只是点了一下空白处：不建新框，恢复原选框
                        rect.set(rectAtDown)
                    }
                }
                if (mode != Mode.NONE) {
                    currentPresetId = null
                    onManualEdit()
                    rebuildChips()
                }
                mode = Mode.NONE
                cropView.invalidate()
                return true
            }
        }
        return false
    }

    private fun hitMode(x: Float, y: Float): Mode {
        fun near(cx: Float, cy: Float) = abs(x - cx) < handleTouchR && abs(y - cy) < handleTouchR
        return when {
            near(rect.left, rect.top) -> Mode.RESIZE_LT
            near(rect.right, rect.top) -> Mode.RESIZE_RT
            near(rect.left, rect.bottom) -> Mode.RESIZE_LB
            near(rect.right, rect.bottom) -> Mode.RESIZE_RB
            rect.contains(x, y) -> Mode.MOVE
            else -> Mode.CREATE
        }
    }

    private fun clampRect() {
        if (viewW == 0) return
        if (rect.width() < minSize) rect.right = rect.left + minSize
        if (rect.height() < minSize) rect.bottom = rect.top + minSize
        if (rect.left < 0) rect.offset(-rect.left, 0f)
        if (rect.top < 0) rect.offset(0f, -rect.top)
        if (rect.right > viewW) rect.offset(viewW - rect.right, 0f)
        if (rect.bottom > viewH) rect.offset(0f, viewH - rect.bottom)
    }

    // ---------- 底部操作栏 ----------

    private fun buildBottomBar(): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xF20F172A.toInt())
            setPadding(dp(12f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(24f).toInt())

            if (presets.isNotEmpty()) {
                val scroll = HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(chipRow)
                }
                addView(scroll, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ))
                addView(rotationHint)
            }

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10f).toInt(), 0, 0)

                addView(ghostBtn("取消") { onCancel() }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6f).toInt()
                })
                addView(ghostBtn("存为预设") { onSavePreset(rectPct()) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6f).toInt()
                })
                addView(primaryBtn("识 别") { onRecognize(rectPct()) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f))
            }
            addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    private fun ghostBtn(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 15f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(6f).toInt(), dp(11f).toInt(), dp(6f).toInt(), dp(11f).toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(22f)
            setStroke(dp(1f).toInt(), 0x59FFFFFF.toInt())
            setColor(0x1FFFFFFF.toInt())
        }
        setOnClickListener { onClick() }
    }

    private fun primaryBtn(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 16f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(6f).toInt(), dp(12f).toInt(), dp(6f).toInt(), dp(12f).toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(22f)
            setColor(0xFF4F46E5.toInt())
        }
        setOnClickListener { onClick() }
    }

    private fun rebuildChips() {
        chipRow.removeAllViews()
        presets.forEach { p ->
            val active = p.id == currentPresetId
            val chip = TextView(context).apply {
                text = p.name
                textSize = 13f
                maxLines = 1
                setTextColor(if (active) 0xFF0E7490.toInt() else Color.WHITE)
                setPadding(dp(12f).toInt(), dp(7f).toInt(), dp(12f).toInt(), dp(7f).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = dp(16f)
                    setColor(if (active) 0xFF22D3EE.toInt() else 0x33FFFFFF.toInt())
                }
                setOnClickListener {
                    currentPresetId = p.id
                    applyPresetRect(p)
                    onApplyPreset(p.id)
                    rebuildChips()
                }
            }
            chipRow.addView(chip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8f).toInt() })
        }
    }

    private fun applyPresetRect(p: RegionPreset) {
        if (viewW == 0 || viewH == 0) return
        rect.set(
            p.leftPct * viewW, p.topPct * viewH,
            p.rightPct * viewW, p.bottomPct * viewH
        )
        clampRect()
        val landscape = p.rotation == Surface.ROTATION_90 || p.rotation == Surface.ROTATION_270
        val currentLandscape = currentRotation == Surface.ROTATION_90 || currentRotation == Surface.ROTATION_270
        rotationHint.text = if (landscape != currentLandscape) {
            "⚠ 该预设是${if (landscape) "横屏" else "竖屏"}时保存的，当前屏幕方向不同，注意核对范围"
        } else ""
        rotationHint.visibility = if (landscape != currentLandscape) View.VISIBLE else View.GONE
        cropView.invalidate()
    }
}
