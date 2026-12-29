package io.github.acle6263.quizlens

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import io.github.acle6263.quizlens.ai.AnswerException
import io.github.acle6263.quizlens.ai.DeepSeekProvider
import io.github.acle6263.quizlens.data.Prefs
import io.github.acle6263.quizlens.databinding.ActivitySettingsBinding
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val provider by lazy { DeepSeekProvider(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.back.setOnClickListener { finish() }
        binding.compact.isChecked = Prefs.compact(this)
        binding.snap.isChecked = Prefs.snap(this)
        binding.compact.setOnCheckedChangeListener { _, on -> Prefs.set(this, "compact", on) }
        binding.snap.setOnCheckedChangeListener { _, on -> Prefs.set(this, "snap", on) }
        fun slider(bar: android.widget.SeekBar, name: String, base: Int, value: Int, title: android.widget.TextView, label: String, unit: String) {
            bar.progress = value - base
            title.text = "$label  $value$unit"
            bar.contentDescription = label
            bar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: android.widget.SeekBar, i: Int, user: Boolean) {
                    title.text = "$label  " + (base + i) + unit
                    if (user) Prefs.set(this@SettingsActivity, name, base + i)
                }
                override fun onStartTrackingTouch(b: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(b: android.widget.SeekBar) {}
            })
        }
        slider(binding.opacity, "opacity", 65, Prefs.opacity(this), binding.opacityLabel, "背景不透明度", "%")
        slider(binding.font, "font", 16, Prefs.font(this), binding.fontLabel, "答案字号", " sp")
        val themes = arrayOf("跟随系统", "浅色", "深色")
        val modes = listOf(-1, 1, 2)
        binding.themeMode.text = "外观    " + themes[modes.indexOf(Prefs.theme(this))]
        binding.themeMode.setOnClickListener {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("选择外观").setItems(themes) { _, i ->
                    Prefs.set(this, "theme", modes[i])
                    binding.themeMode.text = "外观    " + themes[i]
                    androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(modes[i])
                }.show()
        }
        binding.etApiKey.setText(Prefs.getApiKey(this))
        binding.etBaseUrl.setText(Prefs.getBaseUrl(this))
        binding.etModel.setText(Prefs.getModel(this))
        binding.swAnalysis.isChecked = Prefs.getShowAnalysis(this)
        binding.swVision.isChecked = Prefs.getVisionMode(this)

        binding.btnSaveApi.setOnClickListener { saveApiConfig(); toast("已保存") }
        binding.btnTestApi.setOnClickListener { saveApiConfig(); testConnection() }
        binding.swAnalysis.setOnCheckedChangeListener { _, checked ->
            Prefs.setShowAnalysis(this, checked)
        }
        binding.swVision.setOnCheckedChangeListener { _, checked ->
            Prefs.setVisionMode(this, checked)
            toast(if (checked) "已切换：截图直发视觉模型" else "已切换：端侧 OCR 文字识别")
        }
    }

    private fun saveApiConfig() {
        Prefs.setApiKey(this, binding.etApiKey.text.toString())
        Prefs.setBaseUrl(this, binding.etBaseUrl.text.toString())
        Prefs.setModel(this, binding.etModel.text.toString())
    }

    private fun testConnection() {
        binding.btnTestApi.isEnabled = false
        binding.tvTestResult.visibility = View.VISIBLE
        binding.tvTestResult.text = "测试中…"
        binding.tvTestResult.setTextColor(getColor(R.color.muted))
        lifecycleScope.launch {
            try {
                val reply = provider.testConnection()
                binding.tvTestResult.text = "✓ 连接正常，模型回复：$reply"
                binding.tvTestResult.setTextColor(getColor(R.color.jade))
            } catch (e: Exception) {
                val msg = (e as? AnswerException)?.message ?: (e.message ?: "未知错误")
                binding.tvTestResult.text = "✗ $msg"
                binding.tvTestResult.setTextColor(getColor(R.color.errorInk))
            } finally {
                binding.btnTestApi.isEnabled = true
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
