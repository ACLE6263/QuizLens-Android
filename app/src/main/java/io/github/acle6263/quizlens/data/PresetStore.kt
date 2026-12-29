package io.github.acle6263.quizlens.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 预设区域存储。坐标用屏幕百分比保存（分辨率变化时仍可用），
 * rotation 记录保存时的屏幕方向，方向不一致时界面会提醒用户核对。
 */
data class RegionPreset(
    val id: String,
    val name: String,
    val leftPct: Float,
    val topPct: Float,
    val rightPct: Float,
    val bottomPct: Float,
    val rotation: Int
) {
    fun rect(): FloatArray = floatArrayOf(leftPct, topPct, rightPct, bottomPct)
    fun describe(): String =
        "左${(leftPct * 100).toInt()}% 上${(topPct * 100).toInt()}% → 右${(rightPct * 100).toInt()}% 下${(bottomPct * 100).toInt()}%" +
            if (rotation == android.view.Surface.ROTATION_90 || rotation == android.view.Surface.ROTATION_270) " · 横屏" else " · 竖屏"
}

object PresetStore {
    private fun sp(c: Context) = c.getSharedPreferences("presets", Context.MODE_PRIVATE)

    fun list(c: Context): MutableList<RegionPreset> {
        val arr = runCatching { JSONArray(sp(c).getString("presets", "[]")) }.getOrNull() ?: JSONArray()
        val out = mutableListOf<RegionPreset>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += RegionPreset(
                o.optString("id"),
                o.optString("name"),
                o.optDouble("l").toFloat(),
                o.optDouble("t").toFloat(),
                o.optDouble("r").toFloat(),
                o.optDouble("b").toFloat(),
                o.optInt("rot", 0)
            )
        }
        return out
    }

    private fun save(c: Context, items: List<RegionPreset>) {
        val arr = JSONArray()
        items.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id).put("name", it.name)
                    .put("l", it.leftPct.toDouble()).put("t", it.topPct.toDouble())
                    .put("r", it.rightPct.toDouble()).put("b", it.bottomPct.toDouble())
                    .put("rot", it.rotation)
            )
        }
        sp(c).edit().putString("presets", arr.toString()).apply()
    }

    fun add(c: Context, name: String, rect: FloatArray, rotation: Int): RegionPreset {
        val items = list(c)
        val p = RegionPreset(
            UUID.randomUUID().toString(),
            name.trim().ifBlank { "区域${items.size + 1}" },
            rect[0], rect[1], rect[2], rect[3], rotation
        )
        items.add(p)
        save(c, items)
        return p
    }

    fun rename(c: Context, id: String, newName: String) {
        save(c, list(c).map { if (it.id == id) it.copy(name = newName.trim()) else it })
    }

    fun delete(c: Context, id: String) {
        save(c, list(c).filter { it.id != id })
        if (getLastUsedId(c) == id) Prefs.setLastPresetId(c, null)
    }

    fun byId(c: Context, id: String?): RegionPreset? {
        if (id == null) return null
        return list(c).firstOrNull { it.id == id }
    }

    private fun getLastUsedId(c: Context): String? = Prefs.getLastPresetId(c)
}
