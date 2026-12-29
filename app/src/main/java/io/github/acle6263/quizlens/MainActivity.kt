package io.github.acle6263.quizlens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    // 切换主题或旋转时保留当前答案，不写入磁盘。
    class Sheet : androidx.lifecycle.ViewModel() {
        var rows = emptyList<QAResult>()
        var anchors = emptyList<Anchor>()
        var uri: Uri? = null
    }
    private val sheet by lazy { androidx.lifecycle.ViewModelProvider(this)[Sheet::class.java] }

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

        if (sheet.rows.isNotEmpty()) {
            binding.results.isVisible = true
            binding.longProgress.isVisible = false
            val restored = sheet.rows.map { if (it.typeLabel == "等待") it.copy(typeLabel = "已取消") else it }
            renderResults(restored)
            binding.longProgressText.text = resultSummary(restored)
        }
        binding.btnStartToggle.isFocusable = true
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.guide.isVisible = Prefs.guide(this)
        binding.dismiss.setOnClickListener {
            Prefs.set(this, "guide", true)
            binding.guide.isVisible = false
        }
        binding.clear.setOnClickListener {
            resetResults()
            binding.results.isVisible = false
        }
        binding.helpHeader.setOnClickListener {
            MaterialAlertDialogBuilder(this).setTitle("使用指南")
                .setMessage(R.string.help_text).setPositiveButton("知道了", null).show()
        }
        binding.btnStartToggle.setOnClickListener {
            when {
                ServiceState.running -> AiAnswerService.stop(this)
                Prefs.getApiKey(this).isBlank() -> binding.btnSettings.performClick()
                !Settings.canDrawOverlays(this) -> requestOverlay()
                else -> startServiceFlow()
            }
            binding.root.postDelayed({ refreshStatus() }, 400)
        }
        refreshModeToggle()
        binding.btnPickLong.setOnClickListener {
            if (batch?.isActive == true) {
                batch?.cancel()
                return@setOnClickListener
            }
            if (Prefs.getApiKey(this).isBlank()) {
                binding.btnSettings.performClick()
                return@setOnClickListener
            }
            pickLong.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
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

        // 先告知整屏上传范围，再由用户在题目页点球启动。
        binding.btnScanFast.setOnClickListener {
            when {
                ServiceState.scanUi.value !is ServiceState.ScanUi.Idle -> AiAnswerService.toggleScan(this)
                !Settings.canDrawOverlays(this) -> requestOverlay()
                Prefs.getApiKey(this).isBlank() -> binding.btnSettings.performClick()
                else -> MaterialAlertDialogBuilder(this)
                    .setTitle("开启自动识别？")
                    .setMessage("切到题目页后，画面变化会触发整屏截图并发给你配置的视觉模型，可能产生费用。打开聊天或支付等页面前，请点悬浮球「停」关闭。")
                    .setPositiveButton("开启") { _, _ -> AiAnswerService.toggleScan(this) }
                    .setNegativeButton("取消", null).show()
            }
        }
        lifecycleScope.launch {
            ServiceState.scanUi.collect { state ->
                val idle = state is ServiceState.ScanUi.Idle
                binding.btnScanFastTitle.text = if (idle) "自动识别" else "停止识别"
                binding.btnScanFastHint.text = if (idle) "翻页后更新答案" else "点击结束自动识别"
                binding.btnPickLong.isEnabled = idle
                binding.btnPickLong.alpha = if (idle) 1f else 0.5f
                binding.clear.isVisible = idle && batch?.isActive != true
                refreshStatus()
                when (state) {
                    is ServiceState.ScanUi.Running -> {
                        resetResults()
                        showLongProgress(state.stage)
                        if (state.waiting) binding.longProgress.visibility = View.GONE
                    }
                    is ServiceState.ScanUi.Done -> {
                        resetResults()
                        binding.longProgress.visibility = View.GONE
                        binding.results.isVisible = true
                        binding.longProgressText.visibility = View.VISIBLE
                        binding.longProgressText.text = resultSummary(state.results)
                        renderResults(state.results)
                    }
                    is ServiceState.ScanUi.Failed -> {
                        binding.longProgress.visibility = View.GONE
                        binding.results.isVisible = true
                        binding.longProgressText.text = "失败：${state.message}"
                    }
                    ServiceState.ScanUi.Idle -> if (batch?.isActive != true) {
                        binding.longProgress.visibility = View.GONE
                        if (binding.longResultContainer.childCount == 0) binding.results.isVisible = false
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

        val key = Prefs.getApiKey(this).isNotBlank()
        binding.statusDot.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(if (running) 0xFF7AFBCE.toInt() else 0xFFD5D1FF.toInt())
        }
        binding.tvServiceStatus.text = when {
            running && ready -> "屏幕捕获中"
            running -> "等待屏幕授权"
            else -> "服务未启动"
        }
        binding.serviceHint.text = when {
            !key -> "先连接你的 AI 模型"
            !overlayOk -> "需要显示悬浮窗权限"
            else -> "点按识别，长按框选"
        }
        binding.btnStartToggle.apply {
            text = when {
                running -> "停止服务"
                !key -> "配置模型"
                !overlayOk -> "授权悬浮窗"
                else -> "启动悬浮球"
            }
            val icon = getDrawable(if (running) R.drawable.ql_stop else R.drawable.ql_play)?.mutate()
            icon?.setTint(getColor(R.color.brandDark))
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
        }
    }

    private fun requestOverlay() {
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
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
        Toast.makeText(this, "已启动：切到作业 App，点悬浮球", Toast.LENGTH_SHORT).show()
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
        binding.tvModeToggle.text = if (precise) "长图 · 精确  ⇄" else "长图 · 快速  ⇄"
    }

    private fun runNumberedPipeline(uri: Uri, count: Int) {
        if (batch?.isActive == true || ServiceState.scanUi.value !is ServiceState.ScanUi.Idle) return
        resetResults()
        val precise = count == 0 || Prefs.getPreciseMode(this)
        showLongProgress(if (precise) "读取图片，定位题目清单…" else "读取图片，准备作答…")
        setBusy(true)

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
                            withContext(Dispatchers.Main) {
                                retryUri = uri
                                anchors = index
                                renderResults(List(n) { i ->
                                    QAResult(index.getOrNull(i)?.no.orEmpty().ifBlank { (i+1).toString() }, "等待", "", "", "")
                                })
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
                current = current.map { if (it.typeLabel == "等待") it.copy(typeLabel = "已取消") else it }
                renderResults(current)
                binding.longProgressText.text = "已取消识别"
                throw e
            } catch (e: Exception) {
                binding.longProgressText.text = "失败：" + (e.message ?: "请换一张清晰图片")
            } finally {
                binding.longProgress.visibility = View.GONE
                setBusy(false)

            }
        }
    }

    data class Anchor(val no: String, val hint: String)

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
        (1..count).map { x ->
            async {
                slots.withPermit {
                    val row = answerOne(image, x, index)
                    withContext(Dispatchers.Main) {
                        replaceResult(x - 1, row)
                        val done = current.count { it.typeLabel != "等待" }
                        binding.longProgressText.text = "已处理 $done / $count 题"
                    }
                    row
                }
            }
        }.awaitAll()
    }

    private suspend fun answerOne(image: String, x: Int, index: List<Anchor>): QAResult {
        val anchor = index.getOrNull(x - 1) ?: Anchor("", "")
        val label = anchor.no.ifBlank { x.toString() }
        val prompt = Prompt.answerNumbered(x, anchor.hint, anchor.no)
        return try {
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
        }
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
        val partial = MutableList<List<QAResult>?>(slices.size) { null }
        val raw = coroutineScope {
            slices.mapIndexed { i, range ->
                async {
                    slots.withPermit {
                        val part = try {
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
                        }
                        withContext(Dispatchers.Main) {
                            partial[i] = part
                            renderResults(mergeSlices(partial.map { it.orEmpty() }))
                            binding.longProgressText.text = "已处理 " + partial.count { it != null } + " / " + slices.size + " 段"
                        }
                        part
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
        binding.results.isVisible = true
        binding.longProgressText.visibility = View.VISIBLE
        binding.longProgress.visibility = View.VISIBLE
        binding.longProgressText.text = text
    }

    private fun setLongProgress(text: String) {
        // 可能从 IO 线程调用（并发作答内部），post 到主线程更新
        binding.root.post { if (batch?.isActive == true) binding.longProgressText.text = text }
    }

    private val board by lazy { AnswerBoard(binding.longResultContainer, ::retry) }
    private var current: List<QAResult>
        get() = sheet.rows
        set(value) { sheet.rows = value }
    private var anchors: List<Anchor>
        get() = sheet.anchors
        set(value) { sheet.anchors = value }
    private var retryUri: Uri?
        get() = sheet.uri
        set(value) { sheet.uri = value }

    private fun setBusy(busy: Boolean) {
        binding.btnPickLongTitle.text = if (busy) "取消识别" else "长图识别"
        binding.btnPickLongHint.text = if (busy) "保留已完成的答案" else "从相册批量答题"
        binding.btnScanFast.isEnabled = !busy
        binding.btnScanFast.alpha = if (busy) 0.5f else 1f
        binding.btnSettings.isEnabled = !busy
        binding.tvModeToggle.isEnabled = !busy
        binding.clear.isVisible = !busy
    }

    private fun resetResults() {
        current = emptyList()
        anchors = emptyList()
        retryUri = null
        board.clear()
    }

    private fun replaceResult(i: Int, row: QAResult) {
        current = current.toMutableList().apply { set(i, row) }
        board.update(i, row)
    }

    private fun renderResults(results: List<QAResult>) {
        current = results
        board.render(results, retryUri != null)
    }

    private fun retry(i: Int) {
        val uri = retryUri ?: return
        if (batch?.isActive == true || i !in current.indices) return
        setBusy(true)
        showLongProgress("正在重试第 " + current[i].no + " 题…")
        batch = lifecycleScope.launch {
            try {
                val row = withContext(Dispatchers.IO) {
                    val dec = openDecoder(uri)
                    val image = try {
                        val bmp = decodeRegionBmp(dec, 0, 0, dec.width, dec.height)
                        try { provider.encodeImage(bmp, 4000) } finally { bmp.recycle() }
                    } finally { dec.recycle() }
                    answerOne(image, i + 1, anchors)
                }
                replaceResult(i, row)
                binding.longProgressText.text = resultSummary(current)
            } catch (e: CancellationException) {
                binding.longProgressText.text = "已取消重试"
                throw e
            } catch (e: Exception) {
                binding.longProgressText.text = "重试失败，请重新选图"
            } finally {
                binding.longProgress.isVisible = false
                setBusy(false)
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
