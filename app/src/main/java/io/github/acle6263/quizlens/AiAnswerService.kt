package io.github.acle6263.quizlens

import android.app.Activity
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Point
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.acle6263.quizlens.ai.AnswerException
import io.github.acle6263.quizlens.ai.AnswerResult
import io.github.acle6263.quizlens.ai.DeepSeekProvider
import io.github.acle6263.quizlens.ai.Prompt
import io.github.acle6263.quizlens.capture.CaptureManager
import io.github.acle6263.quizlens.data.Prefs
import io.github.acle6263.quizlens.data.PresetStore
import io.github.acle6263.quizlens.ocr.OcrEngine
import io.github.acle6263.quizlens.overlay.BubbleView
import io.github.acle6263.quizlens.overlay.RegionSelectView
import io.github.acle6263.quizlens.overlay.ResultPanelView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException

/**
 * 核心前台服务：承载悬浮气泡、框选覆盖层、结果浮窗，持有 MediaProjection 截屏管线。
 * 授权流程：点气泡 →（无授权时）透明 ConsentActivity 拉起系统授权 → 回本服务 ATTACH。
 */
class AiAnswerService : Service() {

    companion object {
        const val ACTION_START = "io.github.acle6263.quizlens.action.START"
        const val ACTION_STOP = "io.github.acle6263.quizlens.action.STOP"
        const val ACTION_ATTACH = "io.github.acle6263.quizlens.action.ATTACH"
        const val ACTION_SCAN_TOGGLE = "io.github.acle6263.quizlens.action.SCAN_TOGGLE"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"
        private const val NOTIF_ID = 1001

        fun start(context: Context) {
            context.startService(Intent(context, AiAnswerService::class.java).setAction(ACTION_START))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, AiAnswerService::class.java).setAction(ACTION_STOP))
        }

        /** 快速模式开关：开=持续监视屏幕，稳定后自动全屏识别 */
        fun toggleScan(context: Context) {
            context.startService(Intent(context, AiAnswerService::class.java).setAction(ACTION_SCAN_TOGGLE))
        }

        fun attach(context: Context, resultCode: Int, data: Intent) {
            context.startService(
                Intent(context, AiAnswerService::class.java)
                    .setAction(ACTION_ATTACH)
                    .putExtra(EXTRA_CODE, resultCode)
                    .putExtra(EXTRA_DATA, data)
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var wm: WindowManager
    private val capture by lazy { CaptureManager(this) }
    private val ocr by lazy { OcrEngine() }
    private val provider by lazy { DeepSeekProvider(this) }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bubble: BubbleView? = null
    private var regionSelect: RegionSelectView? = null
    private var panel: ResultPanelView? = null
    private var job: Job? = null

    /** 授权回来后要接着执行的动作 */
    private var pendingAction: String? = null
    private var scanJob: kotlinx.coroutines.Job? = null
    private val screenOff = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) stopScan()
        }
    }
    private var armed = false
    private var lastResult: AnswerResult? = null
    private var lastAttemptRect: FloatArray? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        androidx.core.content.ContextCompat.registerReceiver(
            this, screenOff, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ServiceState.running = true
        ServiceState.projectionReady = false
        capture.hideSelf = ::hideOverlaysForCapture
        capture.restoreSelf = ::restoreOverlaysAfterCapture
        capture.projectionLost = {
            ServiceState.projectionReady = false
            stopScan()
            job?.cancel()
            clearAnswer()
            closeRegionSelect()
            closePanel()
            enterForeground(useProjectionType = false)
            toast("屏幕捕获已停止，点气泡可重新授权")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ATTACH -> handleAttach(intent)
            ACTION_SCAN_TOGGLE -> {
                enterForeground(useProjectionType = capture.hasProjection)
                ServiceState.running = true
                showBubble()
                toggleFastScan()
            }
            ACTION_STOP -> {
                teardown()
                stopSelf()
            }
            else -> {
                // 启动即转前台（specialUse 类型）：否则未授权截屏前会被系统当闲置服务杀掉。
                // 已持有投影时保持 mediaProjection 类型：Android 14+ 重复 startForeground 若缺该类型
                // 会降级 FGS 类型并导致系统终止投屏会话
                ServiceState.running = true
                enterForeground(useProjectionType = capture.hasProjection)
                showBubble()
            }
        }
        return START_NOT_STICKY
    }

    // ---------------- 授权 ----------------

    private fun handleAttach(intent: Intent) {
        val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
        if (code != Activity.RESULT_OK || data == null) {
            toast("未授权屏幕捕获")
            showBubble()
            return
        }
        enterForeground(useProjectionType = true)
        runCatching { capture.attach(code, data) }
            .onSuccess {
                ServiceState.projectionReady = true
                showBubble()
                when (pendingAction) {
                    "select" -> openRegionSelect()
                    "quick" -> scope.launch {
                        delay(450)
                        if (capture.hasProjection && !armed && scanJob == null && regionSelect == null) quickRecognize()
                    }
                    "scan" -> toggleFastScan()
                }
                pendingAction = null
            }
            .onFailure {
                ServiceState.projectionReady = false
                toast("屏幕捕获初始化失败：${it.message}")
                showBubble()
            }
    }

    /** 转前台服务。截屏授权前用 specialUse；授权后升级带 mediaProjection 类型（Android 14+ 要求） */
    private fun enterForeground(useProjectionType: Boolean) {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, App.CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(getString(R.string.service_notif_title))
            .setContentText(getString(R.string.service_notif_text))
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
        val type = if (useProjectionType) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        runCatching { ServiceCompat.startForeground(this, NOTIF_ID, n, type) }
            .onFailure {
                // 老系统（<34）不认识 specialUse 位，退回普通前台
                runCatching { ServiceCompat.startForeground(this, NOTIF_ID, n, 0) }
            }
    }

    private fun requestConsent() {
        if (!Settings.canDrawOverlays(this)) {
            toast("缺少悬浮窗权限，请打开 App 授权")
            return
        }
        runCatching {
            startActivity(Intent(this, ConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { toast("无法打开授权页：${it.message}") }
    }

    /** 旋转/折叠屏：悬浮球与结果窗按新尺寸重新夹紧，开着的框选层直接关闭（区域百分比已失效） */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post {
            val (sw, sh) = realScreenSize()
            bubble?.reclamp(sw, sh)
            // attach 内部检测到尺寸变化会重建窗口参数
            panel?.let { p ->
                if (p.attached) p.attach(wm, sw, sh)
            }
            if (regionSelect != null) {
                closeRegionSelect()
                toast("屏幕方向已切换，请重新框选")
            }
        }
    }

    // ---------------- 悬浮气泡 ----------------

    private fun showBubble() {
        if (bubble?.attached == true) return
        if (!Settings.canDrawOverlays(this)) {
            toast("缺少悬浮窗权限，请打开 App 授权")
            return
        }
        val (sw, sh) = realScreenSize()
        if (bubble == null) {
            bubble = BubbleView(
                this,
                onTap = ::handleBubbleTap,
                onDoubleTap = {
                    lastResult?.let { result ->
                        if (panel != null) closePanel()
                        else ensurePanel().showResult(result, true)
                    }
                },
                onLongPress = ::handleBubbleLongPress,
                onMoved = { x, y -> Prefs.setBubblePos(this, x, y) }
            )
        }
        val saved = Prefs.getBubblePos(this)
        bubble?.attach(wm, sw, sh, saved?.get(0), saved?.get(1))
    }

    /** 单点：直接用上次的区域识别（主路径） */
    private fun handleBubbleTap() {
        if (scanJob != null) {
            stopScan()
            return
        }
        if (armed) {
            if (App.visibleActivities > 0) {
                toast("请切到题目页面再点「扫」")
                return
            }
            armed = false
            bubble?.label = "停"
            scanJob = scope.launch { fastScanLoop() }
            return
        }
        if (job?.isActive == true) {
            job?.cancel()
            clearAnswer()
            return
        }
        if (!capture.hasProjection) {
            pendingAction = "quick"
            requestConsent()
            return
        }
        quickRecognize()
    }

    /** 长按：打开框选/预设（配置路径） */
    private fun handleBubbleLongPress() {
        if (armed || scanJob != null) {
            stopScan()
            return
        }
        if (job?.isActive == true) return
        if (!capture.hasProjection) {
            pendingAction = "select"
            requestConsent()
            return
        }
        openRegionSelect()
    }

    // ---------------- 框选 ----------------

    private fun openRegionSelect(initialOverride: FloatArray? = null) {
        if (regionSelect != null) return
        clearAnswer()
        val presets = PresetStore.list(this)
        val active = PresetStore.byId(this, Prefs.getLastPresetId(this))
        val initial = initialOverride
            ?: active?.rect()
            ?: Prefs.getLastRect(this)
            ?: floatArrayOf(0.06f, 0.15f, 0.94f, 0.62f)
        val v = RegionSelectView(
            context = this,
            presets = presets,
            activePresetId = active?.id,
            initialRectPct = initial,
            currentRotation = capture.currentRotation(),
            onRecognize = { rect ->
                // 同面板：框选层自身的按钮回调也在其触摸派发中，窗口移除必须 post
                mainHandler.post {
                    Prefs.setLastRect(this, rect)
                    closeRegionSelect()
                    recognize(rect)
                }
            },
            onSavePreset = { rect -> mainHandler.post { promptSavePreset(rect) } },
            onApplyPreset = { id -> Prefs.setLastPresetId(this, id) },
            onManualEdit = { Prefs.setLastPresetId(this, null) },
            onCancel = { mainHandler.post { closeRegionSelect() } }
        )
        if (v.attach(wm)) {
            regionSelect = v
        } else {
            toast("框选层创建失败：悬浮窗权限可能被系统回收，请回 App 重新授权")
        }
    }

    private fun closeRegionSelect() {
        regionSelect?.detach()
        regionSelect = null
    }

    private fun promptSavePreset(rect: FloatArray) {
        val input = EditText(this).apply {
            hint = "名称，如：学习通-选择题"
            setSingleLine()
        }
        val positive = {
            val p = PresetStore.add(this, input.text.toString(), rect, capture.currentRotation())
            Prefs.setLastPresetId(this, p.id)
            toast("已保存预设「${p.name}」")
            val current = regionSelect?.rectPct()
            closeRegionSelect()
            openRegionSelect(current)
        }
        runCatching {
            val dialog = MaterialAlertDialogBuilder(this)
                .setTitle("保存预设区域")
                .setMessage("保存当前框选范围，之后在框选界面点预设名即可一键套用")
                .setView(input)
                .setPositiveButton("保存") { _, _ -> positive() }
                .setNegativeButton("取消", null)
                .create()
            dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            dialog.show()
        }.onFailure {
            // 服务上下文建 Material 对话框失败的兜底
            runCatching {
                val dialog = android.app.AlertDialog.Builder(this)
                    .setTitle("保存预设区域")
                    .setView(input)
                    .setPositiveButton("保存") { _, _ -> positive() }
                    .setNegativeButton("取消", null)
                    .create()
                dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                dialog.show()
            }.onFailure { e ->
                toast("打开命名框失败：${e.message}")
            }
        }
    }

    // ---------------- 识别主流程 ----------------

    private fun stopScan() {
        if (!armed && scanJob == null) return
        armed = false
        scanJob?.cancel()
        scanJob = null
        bubble?.label = "题"
        closePanel()
        ServiceState.scanUi.value = ServiceState.ScanUi.Idle
    }

    private fun toggleFastScan() {
        if (scanJob != null || armed) {
            stopScan()
            return
        }
        if (!capture.hasProjection) {
            pendingAction = "scan"
            requestConsent()
            return
        }
        if (job?.isActive == true || regionSelect != null) {
            toast("请先结束单题识别")
            return
        }
        clearAnswer()
        armed = true
        bubble?.label = "扫"
        ServiceState.scanUi.value = ServiceState.ScanUi.Running("切到题目页后点「扫」开始，长按可取消", waiting = true)
        toast("切到题目页后点「扫」开始")
    }

    private fun canScan(): Boolean = App.visibleActivities == 0 && capture.hasProjection &&
        Settings.canDrawOverlays(this) && bubble?.attached == true &&
        getSystemService(android.os.PowerManager::class.java).isInteractive &&
        !getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked

    private suspend fun samplePage(): IntArray? {
        val mask = listOfNotNull(bubble, panel).filter { it.isAttachedToWindow }.map {
            val pos = IntArray(2)
            it.getLocationOnScreen(pos)
            android.graphics.Rect(pos[0], pos[1], pos[0] + it.width, pos[1] + it.height).apply { inset(-12, -12) }
        }
        return capture.sample(mask)
    }

    private suspend fun fastScanLoop() {
        var base: IntArray? = null
        try {
            while (currentCoroutineContext().isActive) {
                delay(if (base == null) 280 else 650)
                if (!canScan()) {
                    stopScan()
                    return
                }
                val first = samplePage() ?: continue
                val previous = base
                if (previous != null && !pageChanged(previous, first)) {
                    base = first
                    continue
                }
                // 屏幕静止时 ImageReader 不再生成新帧，沿用上一帧完成确认。
                var current = first
                while (true) {
                    delay(280)
                    if (!canScan()) { stopScan(); return }
                    val next = samplePage() ?: break
                    val changed = pageChanged(current, next)
                    current = next
                    if (!changed) break
                }
                base = current
                if (previous != null && !pageChanged(previous, current)) continue
                val results = try {
                    runFullScan()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val msg = e.message ?: "识别失败"
                    ServiceState.scanUi.value = ServiceState.ScanUi.Failed(msg)
                    if (canScan()) ensurePanel().showScan(msg)
                    continue
                }
                if (!canScan()) { stopScan(); return }
                // 等待接口期间翻页时，不把旧答案盖在新题上。
                val latest = samplePage()
                if (latest != null && pageChanged(current, latest)) {
                    base = null
                    closePanel()
                    bubble?.invalidate()
                    continue
                }
                ServiceState.scanUi.value = ServiceState.ScanUi.Done(results)
                ensurePanel().showScan(results.mapIndexed { i, row ->
                    row.no.ifBlank { (i + 1).toString() } + "  ·  " + row.answer.ifBlank { "待核对" }
                }.chunked(2).joinToString("\n") { it.joinToString("           ") })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            toast("画面采样失败，已停止自动识别")
            stopScan()
        }
    }

    private suspend fun runFullScan(): List<QAResult> {
        ServiceState.scanUi.value = ServiceState.ScanUi.Running("正在识别当前页面…")
        ensurePanel().showScan("正在识别当前页面…")
        val bmp = capture.captureCrop(0f, 0f, 1f, 1f)
        val content = try {
            currentCoroutineContext().ensureActive()
            if (!canScan()) throw AnswerException("自动识别已暂停")
            provider.completeImage(Prompt.SCAN_FULL, bmp, "作答图里所有题目。", 8192, 4000)
        } finally { bmp.recycle() }
        val arr = parseJsonArrayLoose(content)
        val rows = (0 until arr.length()).map { k ->
            val o = arr.getJSONObject(k)
            QAResult(o.optString("no").trim(), typeLabel(o.optString("type")),
                o.optString("q").trim(), checkedAnswer(o.optString("type"), o.optString("answer")),
                o.optString("analysis").trim())
        }
        if (rows.isEmpty()) throw AnswerException("未找到完整题目，翻页后会继续识别")
        return rows
    }

    private fun parseJsonArrayLoose(content: String): org.json.JSONArray {
        var t = content.trim()
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            t = t.trim().trimEnd('`', ' ')
        }
        val a1 = t.indexOf('[')
        val a2 = t.lastIndexOf(']')
        if (a1 >= 0 && a2 > a1) {
            runCatching { return org.json.JSONArray(t.substring(a1, a2 + 1)) }
        }
        throw AnswerException("返回的题目列表不完整，请重新识别")
    }

    private fun typeLabel(t: String): String = when {
        "choice" in t || "选择" in t -> "选择题"
        "judge" in t || "判断" in t -> "判断题"
        "blank" in t || "填空" in t -> "填空题"
        else -> "题"
    }

    private fun quickRecognize() {
        val r = Prefs.getLastRect(this)
        if (r == null) {
            toast("还没有可复用的区域：先点气泡框选一次")
            openRegionSelect()
            return
        }
        recognize(r)
    }

    private fun recognize(rect: FloatArray) {
        if (job?.isActive == true || armed || scanJob != null) return
        if (App.visibleActivities > 0) {
            toast("请先切到题目页，再点悬浮球")
            return
        }
        clearAnswer()
        lastAttemptRect = rect
        bubble?.label = "…"
        val compact = Prefs.compact(this) && !Prefs.getShowAnalysis(this)
        val p = if (compact) null else ensurePanel()
        p?.showLoading("正在截屏…")
        job = scope.launch {
            try {
                val bmp = capture.captureCrop(rect[0], rect[1], rect[2], rect[3])
                if (App.visibleActivities > 0) {
                    bmp.recycle()
                    clearAnswer()
                    return@launch
                }
                val result = if (Prefs.getVisionMode(this@AiAnswerService)) {
                    p?.updateStep("AI 看图中…")
                    try { provider.answer("", bmp) } finally { bmp.recycle() }
                } else {
                    p?.updateStep("识别文字中…")
                    var text = ocr.recognize(bmp)
                    if (text.isBlank()) {
                        // 可能撞上取帧时序：自动再试一次
                        p?.updateStep("画面不清晰，再试一次…")
                        val bmp2 = capture.captureCrop(rect[0], rect[1], rect[2], rect[3])
                        text = ocr.recognize(bmp2)
                    }
                    if (text.isBlank()) {
                        throw AnswerException("这块区域没认出文字：把框拉大一点包住完整题目，或换个更清晰的画面试试")
                    }
                    p?.updateStep("AI 思考中…")
                    provider.answer(text, null)
                }
                Prefs.setLastRect(this@AiAnswerService, rect)
                val short = fitsBubble(result.answer)
                if (short) lastResult = result
                bubble?.hasDetail = short
                bubble?.label = if (short) result.answer else "题"
                if (!short || !compact) ensurePanel().showResult(result, Prefs.getShowAnalysis(this@AiAnswerService))
            } catch (ce: CancellationException) {
                clearAnswer()
                throw ce
            } catch (e: Exception) {
                bubble?.label = "!"
                ensurePanel().showError(friendlyError(e))
            }
        }
    }

    private fun friendlyError(e: Exception): String = when (e) {
        is AnswerException -> e.message ?: "出错了"
        is IOException -> "网络异常：${e.message ?: "无法连接"}"
        is IllegalStateException -> e.message ?: "状态异常"
        is JSONException -> "AI 返回解析失败，可点重试"
        else -> "${e.javaClass.simpleName}: ${e.message ?: "未知错误"}"
    }

    // ---------------- 悬浮窗管理 ----------------

    private fun ensurePanel(): ResultPanelView {
        var p = panel
        if (p == null) {
            p = ResultPanelView(
                context = this,
                onClose = {
                    // 面板按钮的回调运行在面板窗口自身的触摸派发过程中，
                    // ColorOS 对此期间的窗口移除/新建会静默失败（重框无响应的根因），一律 post 出去
                    mainHandler.post {
                        if (scanJob != null) stopScan()
                        else {
                            job?.cancel()
                            clearAnswer()
                        }
                    }
                },
                onRetry = {
                    mainHandler.post { lastAttemptRect?.let { recognize(it) } }
                },
                onReselect = {
                    mainHandler.post {
                        closePanel()
                        if (!capture.hasProjection) {
                            pendingAction = "select"
                            requestConsent()
                        } else {
                            openRegionSelect()
                        }
                    }
                },
                loadPos = { Prefs.getPanelPos(this)?.let { it[0] to it[1] } },
                storePos = { x, y -> Prefs.setPanelPos(this, x, y) }
            )
            panel = p
        }
        val (sw, sh) = realScreenSize()
        p.attach(wm, sw, sh)
        if (scanJob == null && !armed) p.avoidRegion(lastAttemptRect)
        return p
    }

    private fun clearAnswer() {
        lastResult = null
        bubble?.hasDetail = false
        bubble?.label = "题"
        closePanel()
    }

    private fun closePanel() {
        panel?.detach()
        panel = null
    }

    /** 截屏瞬间移除自家悬浮 UI，由 CaptureManager 在主线程调用。 */
    private fun hideOverlaysForCapture() {
        bubble?.detach()
        panel?.detach()
        regionSelect?.detach()
    }

    private fun restoreOverlaysAfterCapture() {
        if (!ServiceState.running || !scope.isActive) return
        showBubble()
        panel?.let { p ->
            val (sw, sh) = realScreenSize()
            p.attach(wm, sw, sh)
        }
        regionSelect?.let { it.attach(wm) }
    }

    // ---------------- 生命周期 ----------------

    private fun teardown() {
        stopScan()
        ServiceState.scanUi.value = ServiceState.ScanUi.Idle
        job?.cancel()
        job = null
        pendingAction = null
        closeRegionSelect()
        closePanel()
        bubble?.detach()
        bubble = null
        runCatching { ocr.close() }
        capture.destroy()
        ServiceState.running = false
        ServiceState.projectionReady = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        mainHandler.removeCallbacksAndMessages(null)
        scope.cancel()
        teardown()
        super.onDestroy()
    }

    // ---------------- 工具 ----------------

    @Suppress("DEPRECATION")
    private fun realScreenSize(): Pair<Int, Int> {
        val disp = (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay
        val pt = Point()
        disp.getRealSize(pt)
        return pt.x to pt.y
    }

    private fun toast(msg: String) {
        mainHandler.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }
}
