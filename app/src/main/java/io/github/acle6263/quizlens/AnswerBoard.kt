package io.github.acle6263.quizlens

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import io.github.acle6263.quizlens.data.Prefs

/** 每题占一个固定位置，请求乱序完成时保持题号顺序。 */
internal class AnswerBoard(private val root: LinearLayout, private val retry: (Int) -> Unit) {
    private val ctx = root.context
    private val cells = mutableListOf<TextView>()
    private val cards = mutableListOf<LinearLayout>()
    private var canRetry = false
    private fun dp(n: Int) = (n * ctx.resources.displayMetrics.density).toInt()
    private fun label(value: String, size: Int, color: Int = R.color.ink) = TextView(ctx).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(ctx.getColor(color))
        setPadding(0, dp(5), 0, dp(5))
    }

    fun clear() {
        root.removeAllViews()
        cells.clear()
        cards.clear()
    }

    fun render(rows: List<QAResult>, retryAllowed: Boolean) {
        clear()
        canRetry = retryAllowed
        val cols = (ctx.resources.configuration.screenWidthDp / 95).coerceIn(3, 6)
        for (group in rows.indices.chunked(cols)) {
            val line = LinearLayout(ctx)
            root.addView(line)
            repeat(cols) { col ->
                val slot = label("", 15).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(52)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    typeface = Typeface.DEFAULT_BOLD
                }
                line.addView(slot, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(2),0,dp(2),dp(5)) })
                if (col < group.size) cells.add(slot) else slot.visibility = View.INVISIBLE
            }
        }
        rows.forEachIndexed { i, row ->
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.ql_paper)
                setPadding(dp(16), dp(10), dp(16), dp(10))
            }
            cards.add(card)
            root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            update(i, row)
        }
    }

    fun update(i: Int, row: QAResult) {
        val waiting = row.typeLabel == "等待"
        val failed = !waiting && row.answer.isBlank()
        val number = row.no.ifBlank { (i + 1).toString() }
        val ink = if (failed) R.color.errorInk else if (waiting) R.color.muted else R.color.accent
        val card = cards[i]
        card.removeAllViews()
        val head = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(label("$number   " + row.typeLabel, 14, R.color.muted), LinearLayout.LayoutParams(0,-2,1f))
        val button = label(if (failed) "单题重试" else "复制答案", 14, ink).apply {
            isVisible = !waiting && (!failed || canRetry)
            minHeight = dp(42)
            gravity = Gravity.CENTER
            setOnClickListener {
                if (failed) retry(i) else {
                    ctx.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("answer", row.answer))
                    Toast.makeText(ctx, "答案已复制", Toast.LENGTH_SHORT).show()
                }
            }
        }
        head.addView(button)
        card.addView(head)
        if (row.stem.isNotBlank()) card.addView(label(row.stem, 15))
        if (!waiting) card.addView(label(row.answer.ifBlank { "待核对" }, 21, ink).apply { typeface = Typeface.DEFAULT_BOLD })
        val detail = label(row.analysis, 15, R.color.muted).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            isVisible = failed || Prefs.getAnalysisExpanded(ctx)
        }
        val toggle = label("", 14, R.color.accent).apply { minHeight = dp(40); gravity = Gravity.CENTER_VERTICAL }
        fun expand(visible: Boolean) {
            detail.isVisible = visible
            toggle.text = if (visible) "收起解析  −" else "查看解析  ＋"
        }
        if (row.analysis.isNotBlank()) {
            expand(detail.isVisible)
            card.addView(toggle)
            card.addView(detail)
            toggle.setOnClickListener {
                expand(!detail.isVisible)
                Prefs.setAnalysisExpanded(ctx, detail.isVisible)
            }
        }
        cells[i].apply {
            if (isLaidOut && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                alpha = 0.45f
                animate().alpha(1f).setDuration(180).start()
            }
            text = number + "  " + when { waiting -> "…"; failed -> "?"; else -> row.answer }
            setBackgroundResource(if (failed || waiting) R.drawable.ql_paper else R.drawable.ql_soft)
            setTextColor(ctx.getColor(ink))
            setOnClickListener {
                expand(true)
                root.post {
                    val host = generateSequence(root.parent) { it.parent }.filterIsInstance<ScrollView>().firstOrNull()
                        ?: return@post
                    val rect = android.graphics.Rect()
                    card.getDrawingRect(rect)
                    host.offsetDescendantRectToMyCoords(card, rect)
                    host.smoothScrollTo(0, rect.top - dp(16))
                }
            }
        }
    }
}
