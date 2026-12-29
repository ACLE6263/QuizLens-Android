package io.github.acle6263.quizlens.ai

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.ensureActive
import io.github.acle6263.quizlens.checkedAnswer
import io.github.acle6263.quizlens.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * DeepSeek 兼容客户端（OpenAI 风格 /chat/completions）。
 * Base URL 与模型名可在设置页修改，天然兼容大多数中转站。
 * 两种识别方式：OCR 文本（默认）或截图直发视觉模型（需接口/模型支持图片输入）。
 */
class DeepSeekProvider(private val context: Context) : AnswerProvider {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    /** 发起一次对话，返回 choices[0]。userMessages 为 user 角色消息数组（文本或图文混排） */
    private suspend fun chat(systemPrompt: String, userMessages: JSONArray, jsonMode: Boolean, maxTokens: Int): JSONObject {
        kotlin.coroutines.coroutineContext.ensureActive()
        if (Prefs.getApiKey(context).isBlank()) throw AnswerException("请先在设置中填写 API Key")
        // 补全协议头：填中转地址时容易漏 https://，缺了 OkHttp 会抛生硬的 IllegalArgumentException
        val base = Prefs.getBaseUrl(context).trimEnd('/')
        val fullBase = if (base.startsWith("http://") || base.startsWith("https://")) base else "https://$base"
        val url = "$fullBase/chat/completions"
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
        for (i in 0 until userMessages.length()) messages.put(userMessages.getJSONObject(i))
        val body = JSONObject().apply {
            put("model", Prefs.getModel(context))
            put("messages", messages)
            put("temperature", 0.0)
            put("max_tokens", maxTokens)
            if (jsonMode) put("response_format", JSONObject().put("type", "json_object"))
        }
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${Prefs.getApiKey(context)}")
            .post(body.toString().toRequestBody(jsonMedia))
            .build()
        return kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val call = client.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    cont.resumeWith(Result.failure(AnswerException("连接失败或超时，请检查网络和接口地址")))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    cont.resumeWith(runCatching {
                        response.use {
                            if (!it.isSuccessful) throw AnswerException(mapHttpError(it.code))
                            val text = it.body?.string().orEmpty()
                            try {
                                JSONObject(text).getJSONArray("choices").getJSONObject(0)
                            } catch (_: org.json.JSONException) {
                                throw AnswerException("接口返回格式异常，请检查模型和接口地址")
                            }
                        }
                    })
                }
            })
        }
    }

    private suspend fun answerCall(
        systemPrompt: String, userMessages: JSONArray, maxTokens: Int, jsonObject: Boolean = true
    ): String {
        val choice = chat(systemPrompt, userMessages, jsonMode = jsonObject, maxTokens = maxTokens)
        val content = choice.optJSONObject("message")?.optString("content").orEmpty().trim()
        if (content.isNotBlank()) return content
        val retry = chat(systemPrompt, userMessages, jsonMode = false, maxTokens = maxOf(maxTokens, 6000))
        val msg = retry.optJSONObject("message")
        val retryContent = msg?.optString("content").orEmpty().trim()
        if (retryContent.isNotBlank()) return retryContent
        throw AnswerException("模型未返回答案，请检查模型配置或重试")
    }

    private fun textMessage(text: String): JSONArray =
        JSONArray().put(JSONObject().put("role", "user").put("content", text))

    private fun mapHttpError(code: Int): String = when (code) {
        401 -> "API Key 无效（401），请到设置页检查"
        402 -> "API 余额不足（402），请到 DeepSeek 平台充值"
        404 -> "接口地址不对（404）：检查 Base URL，官方为 https://api.deepseek.com"
        429 -> "请求太频繁（429），稍等几秒再试"
        400 -> "请求被拒绝（400），长截图、快速模式和截图直发需要支持图片输入的模型"
        in 500..599 -> "服务端错误（$code），稍后重试"
        else -> "请求失败（$code）"
    }

    private fun extractJson(content: String): JSONObject {
        var t = content.trim()
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            t = t.trimEnd('`', ' ', '\n')
        }
        val start = t.indexOf('{')
        val end = t.lastIndexOf('}')
        if (start >= 0 && end > start) {
            val body = t.substring(start, end + 1)
            runCatching { return JSONObject(body) }
            // 抢救：analysis 里常见未转义的英文引号会让 JSON 非法，逐字段宽松提取
            runCatching {
                val salvaged = JSONObject()
                salvaged.put("type", field(body, "type") ?: "")
                salvaged.put("answer", field(body, "answer") ?: "")
                salvaged.put("analysis", lastField(body, "analysis"))
                if (salvaged.optString("answer").isNotBlank()) return salvaged
            }
        }
        throw AnswerException("模型返回的答案格式有误，请重试")
    }

    /** 提取字符串字段：逐字符扫描，容忍转义；用于严格 JSON 解析失败后的抢救 */
    private fun field(body: String, key: String): String? {
        val k = body.indexOf("\"$key\"")
        if (k < 0) return null
        val colon = body.indexOf(':', k)
        if (colon < 0) return null
        var i = colon + 1
        while (i < body.length && body[i].isWhitespace()) i++
        if (i >= body.length || body[i] != '"') return null
        i++
        val v = StringBuilder()
        while (i < body.length) {
            val c = body[i]
            if (c == '\\' && i + 1 < body.length) {
                val n = body[i + 1]
                v.append(
                    when (n) {
                        'n' -> '\n'
                        't' -> '\t'
                        else -> n
                    }
                )
                i += 2
            } else if (c == '"') {
                break
            } else {
                v.append(c)
                i++
            }
        }
        return v.toString()
    }

    /** 取末字段的值：直接切到对象结尾（值内可能有未转义引号） */
    private fun lastField(body: String, key: String): String {
        val k = body.indexOf("\"$key\"")
        if (k < 0) return ""
        val colon = body.indexOf(':', k)
        if (colon < 0) return ""
        var i = colon + 1
        while (i < body.length && body[i].isWhitespace()) i++
        if (i < body.length && body[i] == '"') i++
        val end = body.lastIndexOf('}')
        if (end <= i) return ""
        return body.substring(i, end).trim().trimEnd('"', ' ', ',')
    }
    /** 截图压缩转 base64 数据 URL（视觉模式用），长边压到 maxSide，JPEG 82 */
    internal fun encodeImage(bmp: Bitmap, maxSide: Int = 1600): String {
        var b = bmp
        val side = maxOf(b.width, b.height)
        if (side > maxSide) {
            val s = maxSide.toFloat() / side
            b = Bitmap.createScaledBitmap(
                b,
                (b.width * s).toInt().coerceAtLeast(1),
                (b.height * s).toInt().coerceAtLeast(1),
                true
            )
        }
        val out = ByteArrayOutputStream()
        try {
            if (!b.compress(Bitmap.CompressFormat.JPEG, 82, out)) throw AnswerException("图片编码失败")
        } finally {
            if (b !== bmp) b.recycle()
        }
        return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    override suspend fun answer(questionText: String, screenshot: Bitmap?): AnswerResult = withContext(Dispatchers.IO) {
        if (Prefs.getApiKey(context).isEmpty()) throw AnswerException("还没有配置 API Key，请打开 App 设置页填写")

        val q: String
        val systemPrompt: String
        val userMessages: JSONArray
        if (screenshot != null) {
            q = ""
            systemPrompt = Prompt.SYSTEM_VISION
            val parts = JSONArray()
                .put(JSONObject().put("type", "text").put("text", "请回答这张手机截图里的作业题。"))
                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", encodeImage(screenshot))))
            userMessages = JSONArray().put(JSONObject().put("role", "user").put("content", parts))
        } else {
            q = questionText.trim()
            if (q.isEmpty()) throw AnswerException("这块区域没有识别出文字，请重新框选")
            systemPrompt = Prompt.SYSTEM
            userMessages = textMessage(q)
        }

        val content = answerCall(systemPrompt, userMessages, 2400)
        val obj = extractJson(content)
        val answer = checkedAnswer(obj.optString("type"), obj.optString("answer"))
        if (answer.isEmpty() && obj.optString("analysis").isBlank()) throw AnswerException("答案格式异常，请重新识别")
        AnswerResult(
            type = QuestionType.fromModel(obj.optString("type")),
            answer = answer,
            analysis = obj.optString("analysis").trim(),
            questionText = q,
            rawModelOutput = content
        )
    }

    override suspend fun completeText(systemPrompt: String, userText: String, maxTokens: Int): String =
        withContext(Dispatchers.IO) { answerCall(systemPrompt, textMessage(userText), maxTokens) }

    override suspend fun completeImage(
        systemPrompt: String, image: Bitmap, instruction: String, maxTokens: Int, maxSide: Int
    ): String =
        withContext(Dispatchers.IO) {
            completeEncoded(systemPrompt, encodeImage(image, maxSide), instruction, maxTokens)
        }

    // 清单、分题和重试共用一份编码。数组任务不能强制 json_object。
    internal suspend fun completeEncoded(
        systemPrompt: String, dataUrl: String, instruction: String, maxTokens: Int, single: Boolean = false
    ): String {
        val parts = JSONArray()
            .put(JSONObject().put("type", "text").put("text", instruction))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", dataUrl)))
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", parts))
        return answerCall(systemPrompt, messages, maxTokens, jsonObject = single)
    }

    override suspend fun testConnection(): String = withContext(Dispatchers.IO) {
        if (Prefs.getApiKey(context).isEmpty()) throw AnswerException("还没有配置 API Key")
        val choice = chat(
            "你是连通性测试助手，必须只回复用户指定的内容。",
            textMessage(Prompt.TEST_USER),
            jsonMode = false, maxTokens = 100
        )
        val content = choice.optJSONObject("message")?.optString("content").orEmpty().trim()
        content.ifBlank { "（模型返回了空内容，但连接本身是通的）" }
    }
}
