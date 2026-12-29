package io.github.acle6263.quizlens.data

import android.content.Context

/** 应用设置：API 配置、展示模式、最近使用的区域/预设、气泡位置 */
object Prefs {
    const val DEFAULT_BASE_URL = "https://api.deepseek.com"
    const val DEFAULT_MODEL = "deepseek-chat"

    private fun sp(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun getApiKey(c: Context): String = sp(c).getString("api_key", "").orEmpty().trim()
    fun setApiKey(c: Context, v: String) = sp(c).edit().putString("api_key", v.trim()).apply()

    fun getBaseUrl(c: Context): String =
        sp(c).getString("base_url", DEFAULT_BASE_URL)?.trim()?.trimEnd('/')
            ?.ifEmpty { DEFAULT_BASE_URL } ?: DEFAULT_BASE_URL

    fun setBaseUrl(c: Context, v: String) =
        sp(c).edit().putString("base_url", v.trim().ifEmpty { DEFAULT_BASE_URL }.trimEnd('/')).apply()

    fun getModel(c: Context): String =
        sp(c).getString("model", DEFAULT_MODEL)?.trim()?.ifEmpty { DEFAULT_MODEL } ?: DEFAULT_MODEL

    fun setModel(c: Context, v: String) =
        sp(c).edit().putString("model", v.trim().ifEmpty { DEFAULT_MODEL }).apply()

    fun getShowAnalysis(c: Context): Boolean = sp(c).getBoolean("show_analysis", false)
    fun setShowAnalysis(c: Context, v: Boolean) = sp(c).edit().putBoolean("show_analysis", v).apply()

    /** 长截图识别模式：true=精确（先列清单再锚点作答），false=快速（直接 N 路并发） */
    fun getPreciseMode(c: Context): Boolean = sp(c).getBoolean("precise_mode", true)
    fun setPreciseMode(c: Context, v: Boolean) = sp(c).edit().putBoolean("precise_mode", v).apply()

    /** 截图直发视觉模型（跳过 OCR）；需接口/模型支持图片输入 */
    fun getVisionMode(c: Context): Boolean = sp(c).getBoolean("vision_mode", false)
    fun setVisionMode(c: Context, v: Boolean) = sp(c).edit().putBoolean("vision_mode", v).apply()

    /** 结果卡的解析默认展开状态（记住用户上次的选择） */
    fun getAnalysisExpanded(c: Context): Boolean = sp(c).getBoolean("analysis_expanded", false)
    fun setAnalysisExpanded(c: Context, v: Boolean) = sp(c).edit().putBoolean("analysis_expanded", v).apply()

    fun getLastPresetId(c: Context): String? = sp(c).getString("last_preset_id", null)
    fun setLastPresetId(c: Context, id: String?) {
        sp(c).edit().putString("last_preset_id", id).apply()
    }

    /** 最近一次识别用的区域（百分比 [l,t,r,b]），点按气泡一键识别时复用 */
    fun getLastRect(c: Context): FloatArray? {
        val parts = sp(c).getString("last_rect", null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
        return if (parts?.size == 4) parts.toFloatArray() else null
    }

    fun setLastRect(c: Context, r: FloatArray) {
        sp(c).edit().putString("last_rect", r.joinToString(",")).apply()
    }

    fun getBubblePos(c: Context): IntArray? {
        val parts = sp(c).getString("bubble_pos", null)?.split(',')?.mapNotNull { it.toIntOrNull() }
        return if (parts?.size == 2) parts.toIntArray() else null
    }

    fun setBubblePos(c: Context, x: Int, y: Int) {
        sp(c).edit().putString("bubble_pos", "$x,$y").apply()
    }

    /** 结果浮窗左上角屏幕坐标，记住用户拖动后的位置 */
    fun getPanelPos(c: Context): IntArray? {
        val parts = sp(c).getString("panel_pos", null)?.split(',')?.mapNotNull { it.toIntOrNull() }
        return if (parts?.size == 2) parts.toIntArray() else null
    }

    fun setPanelPos(c: Context, x: Int, y: Int) {
        sp(c).edit().putString("panel_pos", "$x,$y").apply()
    }

    fun compact(c: Context) = sp(c).getBoolean("compact", true)
    fun snap(c: Context) = sp(c).getBoolean("snap", true)
    fun opacity(c: Context) = sp(c).getInt("opacity", 95)
    fun font(c: Context) = sp(c).getInt("font", 22)
    fun theme(c: Context) = sp(c).getInt("theme", -1)
    fun guide(c: Context) = !sp(c).getBoolean("guide", false)
    fun set(c: Context, name: String, value: Boolean) = sp(c).edit().putBoolean(name, value).apply()
    fun set(c: Context, name: String, value: Int) = sp(c).edit().putInt(name, value).apply()
}
