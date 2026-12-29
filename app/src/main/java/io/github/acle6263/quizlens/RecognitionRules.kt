package io.github.acle6263.quizlens

internal fun resultSummary(rows: List<QAResult>, expected: Int = 0): String {
    if (rows.isEmpty()) return "未识别到完整题目，请检查截图"
    val answered = rows.count { it.answer.isNotBlank() }
    val pending = rows.size - answered
    return "已答 $answered 题" +
        (if (pending > 0) " · $pending 项待核对" else "") +
        (if (expected > 0 && answered != expected) " · 预期 $expected 题，请核对" else "")
}

internal fun sliceRanges(width: Int, height: Int): List<IntRange> {
    val size = (width * 2).coerceAtLeast(1200)
    val step = size - (width * 0.35f).toInt()
    val ranges = mutableListOf<IntRange>()
    var y = 0
    while (y < height) {
        require(ranges.size < 20) { "图片超过 20 段，请分成多张后再识别" }
        val end = minOf(height, y + size)
        ranges.add(y until end)
        if (end == height) break
        y += step
    }
    return ranges
}

// 只比较相邻重叠段。不同题号即便题干相似也要分别保留。
internal fun mergeSlices(slices: List<List<QAResult>>): List<QAResult> {
    val out = mutableListOf<QAResult>()
    var previous = emptyList<Int>()
    for (slice in slices) {
        val available = previous.toMutableList()
        previous = slice.map { row ->
            val index = available.firstOrNull { i ->
                val old = out[i]
                if (old.no.isNotBlank() && row.no.isNotBlank()) old.no == row.no
                else row.stem.length >= 10 && row.stem == old.stem
            }
            if (index == null) {
                out.add(row)
                out.lastIndex
            } else {
                available.remove(index)
                val old = out[index]
                if (old.answer != row.answer) {
                    out[index] = old.copy(answer = "", typeLabel = "待核对", analysis = "重叠部分答案不一致，请核对原题")
                }
                index
            }
        }
    }
    return out
}

// 负值代表本应用浮窗遮住的样本。忽略单点动画、轻微色差和遮罩移动。
internal fun pageChanged(a: IntArray, b: IntArray): Boolean {
    if (a.size != b.size) return true
    var changes = 0
    for (i in a.indices) {
        if (a[i] < 0 || b[i] < 0) continue
        if (kotlin.math.abs(a[i] - b[i]) >= 38 && ++changes >= 14) return true
    }
    return false
}

// 只核对返回格式，不能据此判断知识性答案正确。
internal fun checkedAnswer(type: String, raw: String): String {
    val value = raw.trim()
    if (value.lowercase() in setOf("", "null", "unknown", "undefined", "...", "…")) return ""
    return when {
        "choice" in type.lowercase() || "选择" in type -> {
            val letters = value.uppercase().replace(Regex("[、,， \\s]"), "")
            if (letters.matches(Regex("[A-Z]{1,12}")) && letters.toSet().size == letters.length) letters else ""
        }
        "judge" in type.lowercase() || "判断" in type -> when (value.lowercase()) {
            "正确", "对", "√", "✓", "true" -> "正确"
            "错误", "错", "×", "✗", "false" -> "错误"
            else -> ""
        }
        else -> value
    }
}

/** 只在圆形悬浮球里展示短答案。长内容保留可选取的完整浮窗。 */
internal fun fitsBubble(answer: String): Boolean =
    answer.isNotBlank() && answer.length <= 3 && answer.none { it.isWhitespace() }

internal fun preferredPanelY(top: Int, bottom: Int, height: Int, y: Int, start: Int, end: Int): Int {
    val bounded = y.coerceIn(top, bottom)
    if (bounded >= end || bounded + height <= start) return bounded
    return if (start - top > bottom + height - end) top else bottom
}
