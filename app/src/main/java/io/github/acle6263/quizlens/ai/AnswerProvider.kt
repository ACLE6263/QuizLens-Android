package io.github.acle6263.quizlens.ai

import android.graphics.Bitmap

/**
 * v1 支持的题型。扩展新题型：在这里加枚举 + Prompt 约定 + ResultPanel 的展示映射。
 */
enum class QuestionType(val label: String) {
    CHOICE("选择题"),
    JUDGE("判断题"),
    BLANK("填空题"),
    UNKNOWN("未识别题型");

    companion object {
        /** 模型可能输出英文或中文，做宽松映射 */
        fun fromModel(s: String?): QuestionType {
            val t = (s ?: "").lowercase()
            return when {
                "choice" in t || "选择" in t -> CHOICE
                "judge" in t || "判断" in t -> JUDGE
                "blank" in t || "填空" in t -> BLANK
                else -> UNKNOWN
            }
        }
    }
}

data class AnswerResult(
    val type: QuestionType,
    val answer: String,
    val analysis: String,
    val questionText: String,
    val rawModelOutput: String
)

class AnswerException(message: String) : Exception(message)

/**
 * 答题提供方抽象。
 * - OCR 模式：questionText 为识别出的文字，screenshot 传 null
 * - 视觉模式：screenshot 传框选截图（直发模型），questionText 留空
 * completeText/completeImage 是通用补全入口（长截图批量识别等高级功能用）。
 * 以后接其他厂商：新增一个实现类并在 AiAnswerService 里替换即可。
 */
interface AnswerProvider {
    suspend fun answer(questionText: String, screenshot: Bitmap?): AnswerResult

    /** 纯文本补全，返回模型 content 原文（带空内容重试） */
    suspend fun completeText(systemPrompt: String, userText: String, maxTokens: Int): String

    /** 图文补全，返回模型 content 原文（带空内容重试）；maxSide 控制发图前的长边压缩上限 */
    suspend fun completeImage(
        systemPrompt: String, image: Bitmap, instruction: String, maxTokens: Int, maxSide: Int = 1600
    ): String

    /** 设置页「测试连接」用 */
    suspend fun testConnection(): String
}
