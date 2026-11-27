package com.kristian.deepchatai

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/** 设置页：API 配置、模型、价格、用量统计。Key 用 AndroidKeyStore 加密存储。 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var db: ChatDbHelper
    private var models: List<String> = DeepSeekApi.FALLBACK_MODELS
    private lateinit var modelSpinner: Spinner
    private lateinit var testResult: TextView
    private lateinit var statsText: TextView
    private lateinit var balanceText: TextView
    private lateinit var memoryCountText: TextView
    private lateinit var importStatusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "设置"

        prefs = getSharedPreferences("deepseek_chat", Context.MODE_PRIVATE)
        db = ChatDbHelper(this)
        models = loadModels()

        val keyInput = findViewById<EditText>(R.id.keyEditText)
        val showKey = findViewById<CheckBox>(R.id.showKeyCheckBox)
        val baseUrlInput = findViewById<EditText>(R.id.baseUrlEditText)
        val systemInput = findViewById<EditText>(R.id.systemEditText)
        modelSpinner = findViewById(R.id.modelSpinner)
        testResult = findViewById(R.id.testResultText)
        statsText = findViewById(R.id.statsText)
        balanceText = findViewById(R.id.balanceText)

        val priceFlashCached = findViewById<EditText>(R.id.priceFlashCached)
        val priceFlashIn = findViewById<EditText>(R.id.priceFlashIn)
        val priceFlashOut = findViewById<EditText>(R.id.priceFlashOut)
        val priceProIn = findViewById<EditText>(R.id.priceProIn)
        val priceProOut = findViewById<EditText>(R.id.priceProOut)

        keyInput.setText(ApiKeyStore.load(prefs))
        showKey.setOnCheckedChangeListener { _, checked ->
            keyInput.inputType = if (checked) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            keyInput.setSelection(keyInput.text.length)
        }
        baseUrlInput.setText(prefs.getString("base_url", DeepSeekApi.DEFAULT_BASE_URL))
        systemInput.setText(prefs.getString("system_prompt", ""))

        refreshModelSpinner(prefs.getString("default_model", DeepSeekApi.DEFAULT_MODEL))

        val prices = PriceTable.fromJson(prefs.getString("prices_json", null))
        priceFlashCached.setText(prices.flashInCached.toString())
        priceFlashIn.setText(prices.flashIn.toString())
        priceFlashOut.setText(prices.flashOut.toString())
        priceProIn.setText(prices.proIn.toString())
        priceProOut.setText(prices.proOut.toString())

        refreshStats()
        refreshBalance()
        refreshMemoryCount()

        // ---- 长期记忆 ----
        val memoryEnabledBox = findViewById<CheckBox>(R.id.memoryEnabledCheckBox)
        val memoryBudgetInput = findViewById<EditText>(R.id.memoryBudgetEditText)
        memoryCountText = findViewById(R.id.memoryCountText)
        memoryEnabledBox.isChecked = prefs.getBoolean("memory_enabled", true)
        memoryBudgetInput.setText(
            prefs.getInt("memory_budget", MemoryStore.DEFAULT_BUDGET_CHARS).toString()
        )
        findViewById<Button>(R.id.manageMemoryButton).setOnClickListener {
            startActivity(Intent(this, MemoryActivity::class.java))
        }

        // ---- 导入历史记录 ----
        importStatusText = findViewById(R.id.importStatusText)
        findViewById<Button>(R.id.importHistoryButton).setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "application/zip"
                addCategory(Intent.CATEGORY_OPENABLE)
                // 部分文件管理器不识别 zip MIME，备选：不限类型由用户自选
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed"))
            }
            startActivityForResult(
                Intent.createChooser(intent, "选择 DeepSeek 导出文件（.zip）"),
                REQ_IMPORT_ZIP
            )
        }

        findViewById<Button>(R.id.getKeyButton).setOnClickListener {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://platform.deepseek.com/api_keys"))
            )
        }
        findViewById<Button>(R.id.testButton).setOnClickListener {
            testConnectivity(keyInput.text.toString().trim(), baseUrlInput.text.toString().trim())
        }
        findViewById<Button>(R.id.refreshBalanceButton).setOnClickListener { refreshBalance() }
        findViewById<Button>(R.id.saveButton).setOnClickListener {
            val key = keyInput.text.toString().trim()
            val baseUrl = baseUrlInput.text.toString().trim()
                .ifEmpty { DeepSeekApi.DEFAULT_BASE_URL }
            try {
                if (key.isNotEmpty()) ApiKeyStore.save(prefs, key)
                else ApiKeyStore.clear(prefs)
            } catch (e: Exception) {
                Toast.makeText(this, "保存 Key 失败：${e.message}", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val newPrices = PriceTable(
                flashInCached = priceFlashCached.text.toString().toDoubleOrNull()
                    ?: prices.flashInCached,
                flashIn = priceFlashIn.text.toString().toDoubleOrNull() ?: prices.flashIn,
                flashOut = priceFlashOut.text.toString().toDoubleOrNull() ?: prices.flashOut,
                proIn = priceProIn.text.toString().toDoubleOrNull() ?: prices.proIn,
                proOut = priceProOut.text.toString().toDoubleOrNull() ?: prices.proOut
            )
            prefs.edit()
                .putString("base_url", baseUrl)
                .putString(
                    "default_model",
                    modelSpinner.selectedItem as? String ?: DeepSeekApi.DEFAULT_MODEL
                )
                .putString("system_prompt", systemInput.text.toString().trim())
                .putString("prices_json", newPrices.toJson())
                .putBoolean(
                    "memory_enabled",
                    findViewById<CheckBox>(R.id.memoryEnabledCheckBox).isChecked
                )
                .putInt(
                    "memory_budget",
                    findViewById<EditText>(R.id.memoryBudgetEditText).text.toString()
                        .toIntOrNull() ?: MemoryStore.DEFAULT_BUDGET_CHARS
                )
                .apply()
            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshMemoryCount()
    }

    private fun refreshMemoryCount() {
        if (!::memoryCountText.isInitialized) return
        val n = try {
            db.countMemoryItems()
        } catch (_: Exception) {
            0
        }
        memoryCountText.text = "已保存 $n 条记忆"
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_IMPORT_ZIP && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            runImport(uri)
        }
    }

    /** 后台线程导入导出 zip，进度对话框实时更新，结束时汇总报告数量。 */
    private fun runImport(uri: Uri) {
        importStatusText.text = "正在导入…"
        val progressText = TextView(this).apply {
            text = "正在读取导出文件…"
            setPadding(48, 32, 48, 32)
            textSize = 15f
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("正在导入历史记录")
            .setView(progressText)
            .setCancelable(false)
            .show()
        Thread {
            var result: HistoryImport.ImportResult? = null
            var error: String? = null
            try {
                result = HistoryImport.importZip(this, db, uri) { done, total ->
                    runOnUiThread {
                        progressText.text = "正在导入会话 $done / $total …\n请勿退出，178MB 的导出文件需要一些时间"
                    }
                }
            } catch (e: HistoryImport.ImportFormatException) {
                error = e.message
            } catch (e: Exception) {
                error = "导入中断：${e.message}"
            }
            val res = result
            val err = error
            runOnUiThread {
                try {
                    dialog.dismiss()
                } catch (_: Exception) {
                }
                if (err != null) {
                    importStatusText.text = "导入失败：$err"
                    AlertDialog.Builder(this)
                        .setTitle("导入失败")
                        .setMessage(err)
                        .setPositiveButton("确定", null)
                        .show()
                    return@runOnUiThread
                }
                if (res != null) {
                    val summary = "导入完成：共 ${res.total} 个会话，" +
                        "成功 ${res.imported} 个（${res.importedMessages} 条消息，" +
                        "${res.importedImages} 张图片），" +
                        "跳过已导入 ${res.skipped} 个，失败 ${res.failed} 个"
                    importStatusText.text = summary
                    AlertDialog.Builder(this)
                        .setTitle("导入完成")
                        .setMessage(summary + "\n\n导入的会话已出现在侧边栏，和普通对话一样：点开就能看全部消息，继续发消息时会把整段历史当作上下文。")
                        .setPositiveButton("确定", null)
                        .setNeutralButton("查看导入的对话") { _, _ ->
                            if (res.newestImportedConvId > 0) {
                                prefs.edit()
                                    .putLong("open_conv_after_import", res.newestImportedConvId)
                                    .apply()
                            }
                            finish()
                        }
                        .show()
                }
            }
        }.start()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun refreshModelSpinner(selected: String?) {
        modelSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, models
        )
        val idx = models.indexOf(selected)
        if (idx >= 0) modelSpinner.setSelection(idx)
    }

    private fun loadModels(): List<String> {
        return try {
            val raw = prefs.getString("models_json", null) ?: return DeepSeekApi.FALLBACK_MODELS
            val arr = org.json.JSONArray(raw)
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) out.add(arr.getString(i))
            if (out.isEmpty()) DeepSeekApi.FALLBACK_MODELS else out
        } catch (_: Exception) {
            DeepSeekApi.FALLBACK_MODELS
        }
    }

    private fun testConnectivity(key: String, baseUrl: String) {
        if (key.isBlank()) {
            testResult.text = "请先填入 API Key"
            return
        }
        testResult.text = "测试中…"
        val url = baseUrl.ifEmpty { DeepSeekApi.DEFAULT_BASE_URL }
        Thread {
            val list = DeepSeekApi.fetchModels(url, key)
            runOnUiThread {
                if (list == null) {
                    testResult.text = "连接失败：请检查 Key、Base URL 与网络"
                } else {
                    models = list
                    prefs.edit()
                        .putString("models_json", org.json.JSONArray(list).toString())
                        .apply()
                    refreshModelSpinner(prefs.getString("default_model", DeepSeekApi.DEFAULT_MODEL))
                    testResult.text = "连接成功，可用模型 ${list.size} 个：${list.joinToString("、")}"
                }
            }
        }.start()
    }

    private fun refreshBalance() {
        val key = ApiKeyStore.load(prefs)
        if (key.isBlank()) {
            balanceText.text = "余额：未填 Key"
            return
        }
        balanceText.text = "余额：查询中…"
        val baseUrl = prefs.getString("base_url", DeepSeekApi.DEFAULT_BASE_URL)
            .orEmpty().trim().trimEnd('/')
        Thread {
            val bal = DeepSeekApi.fetchBalance(baseUrl.ifEmpty { DeepSeekApi.DEFAULT_BASE_URL }, key)
            runOnUiThread {
                balanceText.text = when {
                    bal == null -> "余额：查询失败"
                    bal.totalCny != null -> "余额：¥${bal.totalCny}"
                    bal.totalUsd != null -> "余额：\$${bal.totalUsd}"
                    else -> "余额：--"
                }
            }
        }.start()
    }

    private fun refreshStats() {
        val prompt = prefs.getInt("total_prompt", 0)
        val completion = prefs.getInt("total_completion", 0)
        val cost = prefs.getString("total_cost", "0")?.toDoubleOrNull() ?: 0.0
        statsText.text = "累计输入 $prompt tokens · 累计输出 $completion tokens\n" +
            "累计费用约 ¥${if (cost < 0.01) "%.4f".format(cost) else "%.2f".format(cost)}" +
            "（本地估算，以官方实际扣费为准）"
    }

    companion object {
        private const val REQ_IMPORT_ZIP = 2001
    }
}
