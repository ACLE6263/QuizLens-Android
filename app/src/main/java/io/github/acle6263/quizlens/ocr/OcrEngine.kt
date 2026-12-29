package io.github.acle6263.quizlens.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 端侧中文 OCR（ML Kit bundled 模型，离线、免费、无需 Google 服务） */
class OcrEngine : AutoCloseable {

    // 不用 by lazy：close() 时若从未用过 OCR，lazy 会先初始化客户端再立刻关掉，白加载一次
    private var recognizer: TextRecognizer? = null

    private fun client(): TextRecognizer =
        recognizer ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            .also { recognizer = it }

    suspend fun recognize(bitmap: Bitmap): String {
        // 过大的图缩到 2200px 内，OCR 速度与识别率平衡
        var bmp = bitmap
        val side = maxOf(bmp.width, bmp.height)
        if (side > 2200) {
            val scale = 2200f / side
            bmp = Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1),
                true
            )
        }
        val text = suspendCancellableCoroutine { cont ->
            client().process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { t: Text -> if (cont.isActive) cont.resume(t) }
                .addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
        }
        return readingOrder(text)
    }

    /** 按「行」重组：同行（垂直位置接近）按左右排序，行与行按上下排序 */
    private fun readingOrder(t: Text): String {
        data class Line(val top: Int, val bottom: Int, val left: Int, val text: String)

        val lines = t.getTextBlocks().flatMap { b -> b.getLines() }.mapNotNull { l ->
            val bb = l.boundingBox ?: return@mapNotNull null
            Line(bb.top, bb.bottom, bb.left, l.text)
        }
        if (lines.isEmpty()) return ""

        val heights = lines.map { it.bottom - it.top }.filter { it > 0 }.sorted()
        val medianH = if (heights.isEmpty()) 40 else heights[heights.size / 2]

        val sorted = lines
            .map { Triple(Math.round(it.top / (medianH * 0.6f)), it.left, it.text) }
            .sortedWith(compareBy({ it.first }, { it.second }))
        // 状态栏/导航类噪音只可能出现在首末行；中间的纯数字行（如「50%」「3.14」）是题目内容，保留
        return sorted
            .mapIndexed { idx, triple ->
                if (idx == 0 || idx == sorted.lastIndex) isJunk(triple.third.trim()) else triple.third.trim()
            }
            .filterNotNull()
            .joinToString("\n") { it }
    }

    /**
     * 过滤状态栏/系统噪音行：时间(22:37)、纯数字电量(100)、碎片(38,0)、单字符(目)。
     * 规则从宽：含中文或有实际内容的行都保留，只丢确定的垃圾，避免误伤数学式。
     */
    private fun isJunk(t: String): String? {
        if (t.isEmpty()) return null
        if (t.length <= 1) return null
        if (Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$").matches(t)) return null
        if (Regex("^[\\d\\s.,%°℃+\\-()（）:：|iIl/]+$").matches(t)) return null
        return t
    }

    override fun close() {
        recognizer?.close()
        recognizer = null
    }
}
