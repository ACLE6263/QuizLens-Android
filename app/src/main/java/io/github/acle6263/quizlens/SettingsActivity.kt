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
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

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
        binding.tvTestResult.setTextColor(0xFF666F8A.toInt())
        lifecycleScope.launch {
            try {
                val reply = provider.testConnection()
                binding.tvTestResult.text = "✓ 连接正常，模型回复：$reply"
                binding.tvTestResult.setTextColor(0xFF16A34A.toInt())
            } catch (e: Exception) {
                val msg = (e as? AnswerException)?.message ?: (e.message ?: "未知错误")
                binding.tvTestResult.text = "✗ $msg"
                binding.tvTestResult.setTextColor(0xFFDC2626.toInt())
            } finally {
                binding.btnTestApi.isEnabled = true
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
