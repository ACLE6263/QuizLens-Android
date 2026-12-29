package io.github.acle6263.quizlens

import kotlinx.coroutines.flow.MutableStateFlow

/** 上传识别的结果条目（应用内结果卡与全屏扫描共用） */
data class QAResult(
    val no: String, val typeLabel: String, val stem: String,
    val answer: String, val analysis: String
)

/** 供 MainActivity 读取的服务状态快照（服务进程内共享） */
object ServiceState {
    @Volatile var running: Boolean = false
    @Volatile var projectionReady: Boolean = false

    /** 全屏快速模式状态机：Idle(关) → Running(阶段) → Done(结果) / Failed(原因) */
    sealed interface ScanUi {
        data object Idle : ScanUi
        data class Running(val stage: String, val waiting: Boolean = false) : ScanUi
        data class Done(val results: List<QAResult>) : ScanUi
        data class Failed(val message: String) : ScanUi
    }
    val scanUi = MutableStateFlow<ScanUi>(ScanUi.Idle)
}
