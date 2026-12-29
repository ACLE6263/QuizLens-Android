package io.github.acle6263.quizlens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.acle6263.quizlens.ai.AnswerException
import io.github.acle6263.quizlens.ai.DeepSeekProvider
import io.github.acle6263.quizlens.ai.Prompt
import io.github.acle6263.quizlens.data.Prefs
import io.github.acle6263.quizlens.data.PresetStore
import io.github.acle6263.quizlens.data.RegionPreset
import io.github.acle6263.quizlens.databinding.ActivityMainBinding
import io.github.acle6263.quizlens.databinding.ItemPresetBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val provider by lazy { DeepSeekProvider(this) }

    private var batch: Job? = null
    private val slots = Semaphore(3)

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val pickLong = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> if (uri != null) processLongScreenshot(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnPermOverlay.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        binding.btnStartToggle.setOnClickListener {
            if (ServiceState.running) AiAnswerService.stop(this) else startServiceFlow()
            binding.root.postDelayed({ refreshStatus() }, 400)
        }

        refreshModeToggle()
        binding.btnPickLong.setOnClickListener {
            if (batch?.isActive == true) {
                batch?.cancel()
                return@setOnClickListener
            }
            if (Prefs.getApiKey(this).isBlank()) {
                toast("请先在设置中填写 API Key")
                return@setOnClickListener
            }
            pickLong.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        binding.tvModeToggle.setOnClickListener {
            val precise = !Prefs.getPreciseMode(this)
            Prefs.setPreciseMode(this, precise)
            refreshModeToggle()
            Toast.makeText(
                this,
                if (precise) "精确识别：先定位清单再作答" else "快速识别：手选题数后直接按顺序作答",
                Toast.LENGTH_SHORT
            ).show()
        }

        // 使用说明默认折叠
        binding.helpHeader.setOnClickListener {
            val show = binding.tvHelp.visibility == View.GONE
            binding.tvHelp.visibility = if (show) View.VISIBLE else View.GONE
            binding.helpHeader.text = if (show) "④ 使用说明 ▾" else "④ 使用说明 ▸"
        }

        // 先告知整屏上传范围，再由用户在题目页点球启动。
        binding.btnScanFast.setOnClickListener {
            when {
                ServiceState.scanUi.value !is ServiceState.ScanUi.Idle -> AiAnswerService.toggleScan(this)
                !Settings.canDrawOverlays(this) -> binding.btnPermOverlay.performClick()
                Prefs.getApiKey(this).isBlank() -> toast("请先在设置中填写 API Key")
                else -> MaterialAlertDialogBuilder(this)
                    .setTitle("开启自动识别？")
                    .setMessage("切到题目页后，画面变化会触发整屏截图并发给你配置的视觉模型，可能产生费用。打开聊天或支付等页面前，请点悬浮球「停」关闭。")
                    .setPositiveButton("开启") { _, _ -> AiAnswerService.toggleScan(this) }
                    .setNegativeButton("取消", null).show()
            }
        }
        lifecycleScope.launch {
            ServiceState.scanUi.collect { state ->
                binding.btnScanFast.text = when (state) {
                    is ServiceState.ScanUi.Idle -> "自动识别：关"
                    else -> "自动识别：开"
                }
                binding.btnPickLong.isEnabled = state is ServiceState.ScanUi.Idle
                refreshStatus()
                when (state) {
                    is ServiceState.ScanUi.Running -> {
                        binding.longResultContainer.removeAllViews()
                        showLongProgress(state.stage)
                        if (state.waiting) binding.longProgress.visibility = View.GONE
                    }
                    is ServiceState.ScanUi.Done -> {
                        binding.longProgress.visibility = View.GONE
                        binding.longProgressText.visibility = View.VISIBLE
                        binding.longProgressText.text = resultSummary(state.results)
                        renderResults(state.results)
                    }
                    is ServiceState.ScanUi.Failed -> {
                        binding.longProgress.visibility = View.GONE
                        binding.longProgressText.text = "失败：${state.message}"
                    }
                    ServiceState.ScanUi.Idle -> if (batch?.isActive != true) {
                        binding.longProgress.visibility = View.GONE
                        if (binding.longResultContainer.childCount == 0) binding.longProgressText.visibility = View.GONE
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        refreshPresets()
    }

    private fun refreshStatus() {
        val overlayOk = Settings.canDrawOverlays(this)
        val running = ServiceState.running
        val ready = ServiceState.projectionReady

        // 状态徽章：绿=运行中已授权，橙=等待授权，灰=未启动
        val dot = when {
            running && ready -> 0xFF16A34A.toInt()
            running -> 0xFFF59E0B.toInt()
            else -> 0xFF9CA3AF.toInt()
        }
        binding.statusDot.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(dot)
        }
        binding.statusBadge.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 18f * resources.displayMetrics.density
            setColor((0x1A shl 24) or (dot and 0x00FFFFFF))
        }
        binding.tvServiceStatus.text = when {
            running && ready -> "运行中 · 屏幕捕获已授权"
            running -> "运行中 · 等待屏幕捕获授权"
            else -> "未启动"
        }
        binding.tvServiceStatus.setTextColor(dot)
        binding.permRow.visibility = if (overlayOk) View.GONE else View.VISIBLE

        // 单按钮：未启动=紫色启动，运行中=灰色停止
        if (running) {
            binding.btnStartToggle.text = "停止"
            binding.btnStartToggle.backgroundTintList =
                android.content.res.ColorStateList.valueOf(0xFF6B7280.toInt())
        } else {
            binding.btnStartToggle.text = "启动答题服务"
            binding.btnStartToggle.backgroundTintList =
                android.content.res.ColorStateList.valueOf(0xFF4F46E5.toInt())
        }
    }

    private fun startServiceFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Prefs.getApiKey(this).isBlank()) {
            Toast.makeText(this, "提示：还没填 API Key，识别会失败，去「设置」里填好", Toast.LENGTH_LONG).show()
        }
        AiAnswerService.start(this)
        Toast.makeText(this, "已启动：切到作业 App，点悬浮球「题」", Toast.LENGTH_SHORT).show()
    }

    // ---------------- 上传长截图：选数量 → N 路并发 ----------------

    private fun processLongScreenshot(uri: Uri) {
        val options = listOf("自动统计题数（普通图最多 20 题）") + (1..20).map { "$it 道题" }
        MaterialAlertDialogBuilder(this)
            .setTitle("按题作答 · 图片将发送给视觉模型")
            .setItems(options.toTypedArray()) { _, count -> runNumberedPipeline(uri, count) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshModeToggle() {
        val precise = Prefs.getPreciseMode(this)
        binding.tvModeToggle.text = if (precise) "🎯 精确识别" else "⚡ 快速识别"
        binding.tvModeToggle.setTextColor(if (precise) 0xFF4F46E5.toInt() else 0xFFEA580C.toInt())
    }

    private fun runNumberedPipeline(uri: Uri, count: Int) {
        if (batch?.isActive == true || ServiceState.scanUi.value !is ServiceState.ScanUi.Idle) return
        binding.longResultContainer.removeAllViews()
        val precise = count == 0 || Prefs.getPreciseMode(this)
        showLongProgress(if (precise) "读取图片，定位题目清单…" else "读取图片，准备作答…")
        binding.btnPickLong.text = "取消识别"
        binding.btnScanFast.isEnabled = false
        binding.btnSettings.isEnabled = false
        binding.tvModeToggle.isEnabled = false
        batch = lifecycleScope.launch {
            try {
                val results = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val dec = openDecoder(uri)
                    try {
                        val w = dec.width
                        val h = dec.height
                        if (h > w * 4.5f) {
                            setLongProgress("长图分段作答…")
                            answerSlices(dec)
                        } else {
                            val bmp = decodeRegionBmp(dec, 0, 0, w, h)
                            val image = try { provider.encodeImage(bmp, 4000) } finally { bmp.recycle() }
                            val index = if (precise) extractIndex(image) else emptyList()
                            val n = if (count == 0) index.size else count
                            if (n !in 1..20) throw AnswerException("未识别到 1～20 道完整题，请分图或手动选择题数")
                            if (index.isNotEmpty() && n != index.size) {
                                throw AnswerException("选择了 $count 题，但定位到 " + index.size + " 题。请核对图片，或用快速识别手动指定题数")
                            }
                            answerNumbered(image, n, index)
                        }
                    } finally {
                        dec.recycle()
                    }
                }
                binding.longProgressText.text = resultSummary(results, count)
                renderResults(results)
            } catch (e: CancellationException) {
                binding.longProgressText.text = "已取消识别"
                throw e
            } catch (e: Exception) {
                binding.longProgressText.text = "失败：" + (e.message ?: "请换一张清晰图片")
            } finally {
                binding.longProgress.visibility = View.GONE
                binding.btnPickLong.text = "选择长截图（相册）"
                binding.btnScanFast.isEnabled = true
                binding.btnSettings.isEnabled = true
                binding.tvModeToggle.isEnabled = true
            }
        }
    }

    private data class Anchor(val no: String, val hint: String)

    private suspend fun extractIndex(image: String): List<Anchor> {
        val raw = provider.completeEncoded(Prompt.EXTRACT_INDEX, image, "列出题目清单。", 2400)
        val arr = parseArray(raw)
        return (0 until arr.length()).map {
            val row = arr.getJSONObject(it)
            Anchor(row.optString("no").trim().take(20), row.optString("hint").trim().take(60))
        }.also {
            if (it.isEmpty()) throw AnswerException("没有定位到完整题目，请检查图片或切换快速识别")
        }
    }

    // awaitAll 保留输入顺序，无需多个协程并发写同一个 MutableMap。
    private suspend fun answerNumbered(image: String, count: Int, index: List<Anchor>): List<QAResult> = coroutineScope {
        val done = java.util.concurrent.atomic.AtomicInteger()
        (1..count).map { x ->
            async {
                slots.withPermit {
                    val anchor = index.getOrNull(x - 1) ?: Anchor("", "")
                    val label = anchor.no.ifBlank { x.toString() }
                    val prompt = Prompt.answerNumbered(x, anchor.hint, anchor.no)
                    try {
                        var result: QAResult? = null
                        for (attempt in 0..1) {
                            val text = if (attempt == 0) "只答指定的一题。" else "请重新检查题号和题干，找不到就返回 notfound。"
                            val o = parseObjectLoose(provider.completeEncoded(prompt, image, text, 4000, single = true))
                            val no = o.optString("no").trim()
                            val answer = checkedAnswer(o.optString("type"), o.optString("answer"))
                            if (o.optBoolean("notfound") || answer.isBlank()) continue
                            if (anchor.no.isNotBlank() && no.isNotBlank() && anchor.no != no) continue
                            result = QAResult(label, typeLabel(o.optString("type")),
                                o.optString("q").trim().ifBlank { anchor.hint }, answer, o.optString("analysis").trim())
                            break
                        }
                        result ?: QAResult(label, "待核对", anchor.hint, "", "未能确认题号或答案，请核对原图")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        QAResult(label, "待核对", anchor.hint, "", e.message ?: "作答失败")
                    } finally {
                        setLongProgress("已处理 " + done.incrementAndGet() + "/$count 题")
                    }
                }
            }
        }.awaitAll()
    }

    /** 兼容模型在解析中漏转义引号的情况。 */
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
    /** 超长图：切片并行直答（每段作答本段所有完整题），按题号/题干去重合并 */
    private suspend fun answerSlices(dec: android.graphics.BitmapRegionDecoder): List<QAResult> {
        val slices = sliceRanges(dec.width, dec.height)
        val done = java.util.concurrent.atomic.AtomicInteger()
        val raw = coroutineScope {
            slices.mapIndexed { i, range ->
                async {
                    slots.withPermit {
                        try {
                            val bmp = synchronized(dec) {
                                decodeRegionBmp(dec, 0, range.first, dec.width, range.last + 1)
                            }
                            val content = try {
                                provider.completeImage(Prompt.ANSWER_SLICE_DIRECT, bmp, "作答本段里的题目。", 8192, 1600)
                            } finally { bmp.recycle() }
                            val arr = parseArray(content)
                            (0 until arr.length()).map { k ->
                                val o = arr.getJSONObject(k)
                                QAResult(
                                    o.optString("no").trim(), typeLabel(o.optString("type")),
                                    o.optString("q").trim(), checkedAnswer(o.optString("type"), o.optString("answer")),
                                    o.optString("analysis").trim()
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            listOf(QAResult("分段 " + (i + 1), "待核对", "", "", e.message ?: "分段识别失败"))
                        } finally {
                            setLongProgress("已处理 " + done.incrementAndGet() + "/" + slices.size + " 段")
                        }
                    }
                }
            }.awaitAll()
        }
        return mergeSlices(raw)
    }

    private fun parseArray(content: String): JSONArray {
        var t = content.trim()
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            t = t.trim().trimEnd('`', ' ')
        }
        val start = t.indexOf('[')
        val end = t.lastIndexOf(']')
        if (start >= 0 && end > start) {
            runCatching { return JSONArray(t.substring(start, end + 1)) }
        }
        throw AnswerException("模型没有按约定返回 JSON 数组，请重试")
    }

    /** 宽容解析单个 JSON 对象（容忍 ``` 包裹与值内未转义引号） */
    private fun parseObjectLoose(content: String): JSONObject {
        var t = content.trim()
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            t = t.trim().trimEnd('`', ' ')
        }
        val start = t.indexOf('{')
        val end = t.lastIndexOf('}')
        if (start >= 0 && end > start) {
            val body = t.substring(start, end + 1)
            runCatching { return JSONObject(body) }
            runCatching {
                val salvaged = JSONObject()
                salvaged.put("no", field(body, "no") ?: "")
                salvaged.put("q", field(body, "q") ?: "")
                salvaged.put("type", field(body, "type") ?: "choice")
                salvaged.put("answer", field(body, "answer") ?: "")
                salvaged.put("analysis", lastField(body, "analysis"))
                return salvaged
            }
        }
        throw AnswerException("模型没有按约定返回 JSON，请重试")
    }

    /** 打开区域解码器（兼容性远好于 BitmapFactory 的 bounds 预解码，超长图也不会返回 null） */
    private fun openDecoder(uri: Uri): android.graphics.BitmapRegionDecoder =
        try {
            contentResolver.openInputStream(uri)?.use {
                android.graphics.BitmapRegionDecoder.newInstance(it, false)
            } ?: throw AnswerException("无法打开所选图片：文件流为空（可能是云端未下载的相册项，先下载到本机再选）")
        } catch (e: AnswerException) {
            throw e
        } catch (e: java.io.FileNotFoundException) {
            throw AnswerException("所选图片不可读（可能已被移动或删除）：${e.message}")
        } catch (e: Exception) {
            throw AnswerException("图片解码失败（格式可能不支持）：${e.message ?: e.javaClass.simpleName}")
        }

    /** 解码一个区域，面积 >16MP 时自动降采样 */
    private fun decodeRegionBmp(
        dec: android.graphics.BitmapRegionDecoder, l: Int, t: Int, r: Int, b: Int
    ): android.graphics.Bitmap {
        var sample = 1
        val area = (r.toLong() - l) * (b.toLong() - t)
        while (area / (sample.toLong() * sample) > 16_000_000L) sample++
        val o = BitmapFactory.Options().apply { inSampleSize = sample }
        return dec.decodeRegion(Rect(l, t, r, b), o)
            ?: throw AnswerException("图片区域解码失败")
    }

    private fun typeLabel(t: String): String = when {
        "choice" in t || "选择" in t -> "选择题"
        "judge" in t || "判断" in t -> "判断题"
        "blank" in t || "填空" in t -> "填空题"
        else -> "题"
    }

    // ---------------- 预设区域管理 ----------------

    private fun refreshPresets() {
        val list = PresetStore.list(this)
        binding.tvPresetEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        binding.presetList.removeAllViews()
        list.forEach { p -> addPresetRow(p) }
    }

    private fun addPresetRow(p: RegionPreset) {
        val row = ItemPresetBinding.inflate(layoutInflater, binding.presetList, false)
        row.tvPresetName.text = p.name
        row.tvPresetMeta.text = p.describe()
        row.tvPresetRename.setOnClickListener { promptRename(p) }
        row.tvPresetDelete.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("删除预设「${p.name}」？")
                .setPositiveButton("删除") { _, _ ->
                    PresetStore.delete(this, p.id)
                    refreshPresets()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        binding.presetList.addView(row.root)
    }

    private fun promptRename(p: RegionPreset) {
        val input = android.widget.EditText(this).apply { setText(p.name); setSingleLine() }
        MaterialAlertDialogBuilder(this)
            .setTitle("重命名预设")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                PresetStore.rename(this, p.id, input.text.toString())
                refreshPresets()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 结果列表渲染 ----------------

    private fun showLongProgress(text: String) {
        binding.longProgressText.visibility = View.VISIBLE
        binding.longProgress.visibility = View.VISIBLE
        binding.longProgressText.text = text
    }

    private fun setLongProgress(text: String) {
        // 可能从 IO 线程调用（并发作答内部），post 到主线程更新
        binding.root.post { if (batch?.isActive == true) binding.longProgressText.text = text }
    }

    private fun renderResults(results: List<QAResult>) {
        val container = binding.longResultContainer
        container.removeAllViews()
        val dp = { v: Float -> (v * resources.displayMetrics.density).toInt() }
        val expandedDefault0 = Prefs.getAnalysisExpanded(this)
        results.forEach { r ->
            // 深色答案卡：与悬浮结果窗同款视觉
            val card = com.google.android.material.card.MaterialCardView(this).apply {
                radius = dp(14f).toFloat()
                setCardBackgroundColor(0xFF161B26.toInt())
                strokeWidth = dp(1f)
                strokeColor = 0x40FFFFFF.toInt()
                cardElevation = 0f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8f) }
            }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            }
            // 题干摘要（小灰字）
            val stem = TextView(this).apply {
                text = listOf(r.no, r.stem).filter { it.isNotBlank() }.joinToString("  ")
                textSize = 12f
                setTextColor(0xFF9AA3B5.toInt())
                visibility = if (r.stem.isBlank() && r.no.isBlank()) View.GONE else View.VISIBLE
            }
            // 题型徽章 + 答案大字
            val answer = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(8f), 0, 0)
            }
            answer.addView(
                TextView(this).apply {
                    text = r.typeLabel
                    textSize = 11f
                    setTextColor(0xFF0E7490.toInt())
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(9f).toFloat()
                        setColor(0xFF22D3EE.toInt())
                    }
                    setPadding(dp(8f), 0, dp(8f), 0)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(18f))
            )
            answer.addView(
                TextView(this).apply {
                    text = if (r.answer.isBlank()) "未获取到答案" else "答案：${r.answer}"
                    textSize = 18f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(if (r.answer.isBlank()) 0xFF9AA3B5.toInt() else 0xFFFFFFFF.toInt())
                    setPadding(dp(8f), 0, 0, 0)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            // 解析（默认状态 = 用户上次的选择）
            val expandedDefault = (expandedDefault0 || r.answer.isBlank()) && r.analysis.isNotBlank()
            val analysis = TextView(this).apply {
                text = "解析：${r.analysis}"
                textSize = 13f
                setTextColor(0xFFD8DCEC.toInt())
                setPadding(0, dp(8f), 0, 0)
                visibility = if (expandedDefault) View.VISIBLE else View.GONE
            }
            // 幽灵按钮：解析 / 复制答案
            fun ghost(label: String, onClick: (TextView) -> Unit): TextView = TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(0xFFE5E7EB.toInt())
                gravity = android.view.Gravity.CENTER
                setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(16f).toFloat()
                    setStroke(dp(1f), 0x59FFFFFF.toInt())
                    setColor(0x1FFFFFFF.toInt())
                }
                setOnClickListener { onClick(this) }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10f), 0, 0)
            }
            row.addView(ghost(if (expandedDefault) "收起解析" else "解析") { btn ->
                val show = analysis.visibility != View.VISIBLE
                analysis.visibility = if (show) View.VISIBLE else View.GONE
                Prefs.setAnalysisExpanded(this@MainActivity, show)
                btn.text = if (show) "收起解析" else "解析"
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6f) })
            if (r.answer.isNotBlank()) row.addView(ghost("复制答案") {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("answer", r.answer))
                Toast.makeText(this@MainActivity, "已复制：${r.answer}", Toast.LENGTH_SHORT).show()
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(stem)
            box.addView(answer)
            box.addView(analysis)
            box.addView(row)
            card.addView(box)
            container.addView(card)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
