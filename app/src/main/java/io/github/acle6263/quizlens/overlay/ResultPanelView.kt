package io.github.acle6263.quizlens.overlay

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import io.github.acle6263.quizlens.ai.AnswerResult
import kotlin.math.abs
import io.github.acle6263.quizlens.data.Prefs
import io.github.acle6263.quizlens.preferredPanelY

/**
 * 结果浮窗：加载态（分步提示）/ 答案态（只显答案，可展开解析与题目原文）/ 错误态。
 * 顶部标题栏可拖动整窗。
 */
class ResultPanelView(
    context: Context,
    private val onClose: () -> Unit,
    private val onRetry: () -> Unit,
    private val onReselect: () -> Unit,
    private val loadPos: () -> Pair<Int, Int>? = { null },
    private val storePos: (Int, Int) -> Unit = { _, _ -> }
) : FrameLayout(context) {

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    var attached = false
        private set
    private var screenW = 0
    private var screenH = 0
    private var winW = 0
    private var lastResult: AnswerResult? = null

    private val bgDrawable = GradientDrawable().apply {
        setColor(0xFF171C38.toInt())
        cornerRadius = dp(18f)
        setStroke(dp(1f).toInt(), 0x40FFFFFF.toInt())
    }

    // ---- header ----
    private val titleText = TextView(context).apply {
        text = "答案"
        setTextColor(Color.WHITE)
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val closeBtn = TextView(context).apply {
        text = "✕"
        setTextColor(0xB3FFFFFF.toInt())
        textSize = 18f
        setPadding(dp(14f).toInt(), dp(2f).toInt(), dp(4f).toInt(), dp(8f).toInt())
        setOnClickListener { onClose() }
    }

    // ---- loading ----
    private val stepText = TextView(context).apply {
        text = "正在截屏…"
        setTextColor(0xE6FFFFFF.toInt())
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(0, dp(6f).toInt(), 0, dp(10f).toInt())
    }

    // ---- content ----
    private val typeChip = TextView(context).apply {
        textSize = 12f
        setTextColor(0xFF133D45.toInt())
        setPadding(dp(10f).toInt(), dp(3f).toInt(), dp(10f).toInt(), dp(3f).toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(12f)
            setColor(0xFF83FFE1.toInt())
        }
    }
    private val answerText = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = Prefs.font(context).toFloat()
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(10f).toInt(), 0, dp(4f).toInt())
    }
    private val questionToggle = TextView(context).apply {
        text = "题目 ▸"
        setTextColor(0x99FFFFFF.toInt())
        textSize = 12f
        setPadding(0, dp(2f).toInt(), 0, dp(2f).toInt())
        isClickable = true
    }
    private val questionText = TextView(context).apply {
        setTextColor(0xB3FFFFFF.toInt())
        textSize = 12f
        maxLines = 8
        ellipsize = TextUtils.TruncateAt.END
        visibility = View.GONE
        setPadding(0, dp(2f).toInt(), 0, dp(4f).toInt())
    }
    private val analysisLabel = TextView(context).apply {
        text = "解析"
        setTextColor(0x99FFFFFF.toInt())
        textSize = 12f
        visibility = View.GONE
        setPadding(0, dp(6f).toInt(), 0, dp(2f).toInt())
    }
    private val analysisText = TextView(context).apply {
        setTextColor(0xFFD8DCEC.toInt())
        textSize = 14f
        visibility = View.GONE
    }
    private val btnAnalysis = ghostBtn("解析")
    private val btnCopy = ghostBtn("复制")
    private val btnReselect = ghostBtn("重框")

    // ---- error ----
    private val errorText = TextView(context).apply {
        setTextColor(0xFFFCA5A5.toInt())
        textSize = 14f
        setPadding(0, dp(4f).toInt(), 0, dp(4f).toInt())
    }

    private val scanText = TextView(context).apply {
        textSize = Prefs.font(context).coerceAtMost(23).toFloat()
        setTextColor(Color.WHITE)
        setLineSpacing(dp(4f), 1f)
    }
    private val scanBox = object : android.widget.ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = minOf(dp(180f).toInt(), resources.displayMetrics.heightPixels / 3)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        }
    }.apply { addView(scanText) }

    private lateinit var loadingBox: LinearLayout
    private lateinit var contentBox: LinearLayout
    private lateinit var errorBox: LinearLayout

    init {
        buildUi()
    }

    private fun buildUi() {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = bgDrawable
            setPadding(dp(16f).toInt(), dp(10f).toInt(), dp(16f).toInt(), dp(12f).toInt())
        }

        // 可拖动标题栏
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(titleText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(closeBtn)
        makeDraggable(header)
        root.addView(header)

        // loading
        loadingBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8f).toInt(), 0, dp(4f).toInt())
            addView(stepText)
            addView(ProgressBar(context).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(0xFF83FFE1.toInt())
                progressTintList = ColorStateList.valueOf(0xFF83FFE1.toInt())
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f).toInt()
            })
            addView(TextView(context).apply {
                text = "点按悬浮球可取消"
                setTextColor(0x80FFFFFF.toInt())
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(0, dp(4f).toInt(), 0, dp(2f).toInt())
            })
            addView(primaryBtn("取消") { onClose() }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f).toInt() })
        }

        // content
        contentBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(typeChip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            addView(answerText)
            addView(questionToggle)
            addView(questionText)
            addView(analysisLabel)
            addView(analysisText)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(12f).toInt(), 0, 0)
                addView(btnAnalysis, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6f).toInt() })
                addView(btnCopy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6f).toInt() })
                addView(btnReselect, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        // error
        errorBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(errorText)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10f).toInt(), 0, 0)
                addView(primaryBtn("重试") { onRetry() }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6f).toInt() })
                addView(ghostBtn("重新框选") { onReselect() }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6f).toInt() })
                addView(ghostBtn("关闭") { onClose() }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        root.addView(scanBox)
        root.addView(loadingBox)
        root.addView(object : android.widget.ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = (resources.displayMetrics.heightPixels * 0.44f).toInt()
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
            }
        }.apply { addView(contentBox) })
        root.addView(errorBox)
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        questionToggle.setOnClickListener {
            questionText.visibility = if (questionText.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            questionToggle.text = if (questionText.visibility == View.VISIBLE) "题目 ▾" else "题目 ▸"
        }
        btnAnalysis.setOnClickListener {
            val show = analysisText.visibility != View.VISIBLE
            analysisLabel.visibility = if (show) View.VISIBLE else View.GONE
            analysisText.visibility = if (show) View.VISIBLE else View.GONE
            btnAnalysis.text = if (show) "收起解析" else "解析"
        }
        btnCopy.setOnClickListener {
            lastResult?.answer?.takeIf { it.isNotBlank() }?.let { ans ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("answer", ans))
                Toast.makeText(context, "答案已复制", Toast.LENGTH_SHORT).show()
            }
        }

        switchBox(loadingBox)
    }

    private fun switchBox(box: View) {
        scanBox.visibility = if (box === scanBox) View.VISIBLE else View.GONE
        titleText.text = if (box === scanBox) "自动识别 · 点「停」结束" else "答案"
        loadingBox.visibility = if (box == loadingBox) View.VISIBLE else View.GONE
        contentBox.visibility = if (box == contentBox) View.VISIBLE else View.GONE
        errorBox.visibility = if (box == errorBox) View.VISIBLE else View.GONE
    }

    // ---------- 对外状态 ----------

    fun showScan(message: String) {
        scanText.text = message
        switchBox(scanBox)
        scanBox.scrollTo(0, 0)
    }

    fun showLoading(step: String) {
        stepText.text = step
        switchBox(loadingBox)
    }

    fun updateStep(step: String) {
        stepText.text = step
    }

    fun showResult(result: AnswerResult, withAnalysis: Boolean) {
        lastResult = result
        typeChip.text = result.type.label
        answerText.text = if (result.answer.isBlank()) "（模型没给出明确答案，看解析）" else "答案：${result.answer}"
        if (result.questionText.isBlank()) {
            // 截图直发模式没有 OCR 文本可看
            questionToggle.visibility = View.GONE
            questionText.visibility = View.GONE
        } else {
            questionToggle.visibility = View.VISIBLE
            questionText.text = result.questionText
            questionText.visibility = View.GONE
            questionToggle.text = "题目 ▸"
        }
        val hasAnalysis = result.analysis.isNotBlank()
        analysisText.text = result.analysis
        btnAnalysis.visibility = if (hasAnalysis) View.VISIBLE else View.GONE
        if (!hasAnalysis) {
            analysisLabel.visibility = View.GONE
            analysisText.visibility = View.GONE
            btnAnalysis.text = "解析"
        } else if (withAnalysis) {
            analysisLabel.visibility = View.VISIBLE
            analysisText.visibility = View.VISIBLE
            btnAnalysis.text = "收起解析"
        } else {
            analysisLabel.visibility = View.GONE
            analysisText.visibility = View.GONE
            btnAnalysis.text = "解析"
        }
        switchBox(contentBox)
    }

    fun showError(message: String) {
        errorText.text = message
        switchBox(errorBox)
    }

    // ---------- 窗口 ----------

    fun attach(wm: WindowManager, screenW: Int, screenH: Int) {
        this.wm = wm
        bgDrawable.alpha = Prefs.opacity(context) * 255 / 100
        answerText.textSize = Prefs.font(context).toFloat()
        scanText.textSize = Prefs.font(context).coerceAtMost(23).toFloat()
        // 屏幕尺寸变化（旋转/折叠屏）后重建窗口参数：否则按旧方向算的宽度/坐标会把窗口顶出屏幕
        if (params != null && (this.screenW != screenW || this.screenH != screenH)) {
            if (attached) detach()
            params = null
        }
        this.screenW = screenW
        this.screenH = screenH
        if (params == null) {
            winW = minOf((screenW * 0.83f).toInt(), dp(332f).toInt())
            // 恢复用户上次拖到的位置；夹紧范围与拖动一致（60dp/80dp 边距），旋转后也不会被顶出屏幕
            val saved = loadPos()
            params = WindowManager.LayoutParams(
                winW,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = saved?.first?.coerceIn(0, (screenW - winW).coerceAtLeast(0))
                    ?: ((screenW - winW) / 2)
                y = saved?.second?.coerceIn(0, (screenH - height - dp(44f)).toInt().coerceAtLeast(0))
                    ?: dp(72f).toInt()
            }
        }
        if (!attached) {
            // addView 失败（如权限被回收）不能标记为已挂载，否则面板再也无法弹出
            attached = runCatching { wm.addView(this, params) }.isSuccess
        }
    }

    private var avoid: FloatArray? = null

    fun avoidRegion(rect: FloatArray?) {
        avoid = rect
        requestLayout()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val p = params ?: return
        val top = dp(32f).toInt()
        val bottom = (screenH - height - dp(44f).toInt()).coerceAtLeast(top)
        var y = p.y.coerceIn(top, bottom)
        avoid?.let {
            val start = (it[1] * screenH).toInt()
            val end = (it[3] * screenH).toInt()
            y = preferredPanelY(top, bottom, height, y, start, end)
        }
        avoid = null
        if (p.y != y) {
            p.y = y
            post { if (attached) runCatching { wm?.updateViewLayout(this, params) } }
        }
    }

    fun detach() {
        runCatching { if (attached) wm?.removeView(this) }
        attached = false
    }

    // ---------- 拖动 ----------

    private fun makeDraggable(v: View) {
        var startX = 0f
        var startY = 0f
        var startPx = 0
        var startPy = 0
        var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = e.rawX
                    startY = e.rawY
                    params?.let { startPx = it.x; startPy = it.y }
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - startX
                    val dy = e.rawY - startY
                    if (!moved && (abs(dx) > dp(6f) || abs(dy) > dp(6f))) moved = true
                    if (moved) {
                        params?.let { p ->
                            p.x = (startPx + dx).toInt().coerceIn(0, (screenW - winW).coerceAtLeast(0))
                            p.y = (startPy + dy).toInt().coerceIn(0, (screenH - height - dp(44f)).toInt().coerceAtLeast(0))
                            runCatching { wm?.updateViewLayout(this@ResultPanelView, p) }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    // 拖完落盘：面板实例被销毁重建（关闭/重框/服务重启）后才能回到同一位置
                    if (moved) params?.let { p -> storePos(p.x, p.y) }
                    true
                }
                else -> false
            }
        }
    }

    // ---------- 按钮样式 ----------

    private fun ghostBtn(label: String, onClick: (() -> Unit)? = null): TextView = TextView(context).apply {
        text = label
        textSize = 14f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(20f)
            setStroke(dp(1f).toInt(), 0x59FFFFFF.toInt())
            setColor(0x1FFFFFFF.toInt())
        }
        if (onClick != null) setOnClickListener { onClick() }
    }

    private fun primaryBtn(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(6f).toInt(), dp(11f).toInt(), dp(6f).toInt(), dp(11f).toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(20f)
            setColor(0xFF5142DA.toInt())
        }
        setOnClickListener { onClick() }
    }
}
