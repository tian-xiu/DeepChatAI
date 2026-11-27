package com.kristian.deepchatai

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection

class MainActivity : AppCompatActivity(), ChatActions, ConversationActions {

    private lateinit var prefs: SharedPreferences
    private lateinit var db: ChatDbHelper

    private lateinit var drawerLayout: DrawerLayout
    private lateinit var toolbarTitle: TextView
    private lateinit var toolbarSubtitle: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyHint: TextView
    private lateinit var input: EditText
    private lateinit var sendBtn: ImageButton
    private lateinit var attachBtn: ImageButton
    private lateinit var webBtn: TextView
    private lateinit var thinkBtn: TextView
    private lateinit var modelChip: TextView
    private lateinit var thumbScroll: View
    private lateinit var thumbStrip: LinearLayout

    private lateinit var convAdapter: ConversationAdapter
    private lateinit var searchInput: EditText
    private lateinit var balanceText: TextView
    private lateinit var selectionBar: LinearLayout
    private lateinit var selectionCount: TextView
    private lateinit var convStatsText: TextView
    private lateinit var reincarnateHint: TextView
    private lateinit var memoryHint: TextView

    private val messages = mutableListOf<ChatMessage>()
    private lateinit var adapter: ChatAdapter

    private var currentConv: Conversation? = null
    private val pendingImages = mutableListOf<String>()

    @Volatile
    private var streaming = false

    @Volatile
    private var streamingConvId: Long = -1

    @Volatile
    private var currentConn: HttpURLConnection? = null

    /** 转生压缩进行中的连接（取消时断开）。 */
    @Volatile
    private var reincarnateConn: HttpURLConnection? = null

    /** 转生是否已被用户取消（取消后后台结果直接丢弃，不建新会话）。 */
    @Volatile
    private var reincarnateCancelled = false

    private var atBottom = true
    private var models: List<String> = DeepSeekApi.FALLBACK_MODELS

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("deepseek_chat", Context.MODE_PRIVATE)
        db = ChatDbHelper(this)
        models = loadModels()

        // v1 迁移：SharedPreferences 里的单会话历史转入 SQLite。
        migrateV1History()

        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        toolbarTitle = findViewById(R.id.toolbarTitle)
        toolbarSubtitle = findViewById(R.id.toolbarSubtitle)
        findViewById<TextView>(R.id.menuButton).setOnClickListener {
            drawerLayout.openDrawer(GravityCompat.START)
        }
        findViewById<ImageButton>(R.id.newChatButtonTop).setOnClickListener { createNewConversation() }
        toolbarTitle.setOnClickListener { currentConv?.let { renameConversation(it) } }
        toolbarSubtitle.setOnClickListener { showModelPicker() }

        drawerLayout = findViewById(R.id.drawerLayout)

        // ---- 聊天列表 ----
        recyclerView = findViewById(R.id.recyclerView)
        recyclerView.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        emptyHint = findViewById(R.id.emptyHint)
        val codeBg = resolveColor(R.color.code_bg)
        val quoteColor = resolveColor(R.color.accent)
        val mutedColor = resolveColor(R.color.muted)
        adapter = ChatAdapter(messages, this, codeBg, quoteColor, mutedColor)
        recyclerView.adapter = adapter
        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as LinearLayoutManager
                atBottom = lm.findLastCompletelyVisibleItemPosition() >= adapter.itemCount - 1
            }
        })

        // ---- 输入区 ----
        input = findViewById(R.id.inputEditText)
        sendBtn = findViewById(R.id.sendButton)
        attachBtn = findViewById(R.id.attachButton)
        webBtn = findViewById(R.id.webButton)
        thinkBtn = findViewById(R.id.thinkButton)
        modelChip = findViewById(R.id.modelChip)
        thumbScroll = findViewById(R.id.thumbScroll)
        thumbStrip = findViewById(R.id.thumbStrip)
        reincarnateHint = findViewById(R.id.reincarnateHint)
        memoryHint = findViewById(R.id.memoryHint)
        reincarnateHint.setOnClickListener { runReincarnation() }

        sendBtn.setOnClickListener {
            if (streaming) stopStreaming() else sendToDeepSeek()
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendToDeepSeek()
                true
            } else false
        }
        attachBtn.setOnClickListener { pickImages() }
        webBtn.setOnClickListener { toggleWebSearch() }
        thinkBtn.setOnClickListener { toggleThinking() }
        thinkBtn.setOnLongClickListener {
            showEffortPicker()
            true
        }
        modelChip.setOnClickListener { showModelPicker() }

        // ---- 侧边栏 ----
        val convList = findViewById<RecyclerView>(R.id.convRecyclerView)
        convList.layoutManager = LinearLayoutManager(this)
        convAdapter = ConversationAdapter(this)
        convAdapter.onSelectionChanged = { updateSelectionBar() }
        convList.adapter = convAdapter

        searchInput = findViewById(R.id.searchEditText)
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                refreshSidebar()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        balanceText = findViewById(R.id.balanceText)
        findViewById<TextView>(R.id.refreshBalanceButton).setOnClickListener { refreshBalance() }
        findViewById<TextView>(R.id.newChatButton).setOnClickListener { createNewConversation() }
        findViewById<TextView>(R.id.settingsButton).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        selectionBar = findViewById(R.id.selectionBar)
        selectionCount = findViewById(R.id.selectionCount)
        findViewById<TextView>(R.id.deleteSelectedButton).setOnClickListener { deleteSelected() }
        findViewById<TextView>(R.id.renameSelectedButton).setOnClickListener {
            val id = convAdapter.selectedIds.singleOrNull() ?: return@setOnClickListener
            val conv = db.getConversation(id) ?: return@setOnClickListener
            convAdapter.selectionMode = false
            updateSelectionBar()
            renameConversation(conv)
        }
        findViewById<TextView>(R.id.pinSelectedButton).setOnClickListener {
            val id = convAdapter.selectedIds.singleOrNull() ?: return@setOnClickListener
            val conv = db.getConversation(id) ?: return@setOnClickListener
            convAdapter.selectionMode = false
            updateSelectionBar()
            onTogglePin(conv)
        }
        findViewById<TextView>(R.id.cancelSelectionButton).setOnClickListener {
            convAdapter.selectionMode = false
            updateSelectionBar()
        }
        convStatsText = findViewById(R.id.convStatsText)

        // ---- 打开最近的会话或新建 ----
        val convs = db.listConversations()
        if (convs.isEmpty()) {
            createNewConversation(silent = true)
        } else {
            switchConversation(convs[0])
        }
        refreshSidebar()
        refreshBalance()

        if (ApiKeyStore.load(prefs).isBlank()) {
            startActivity(Intent(this, SettingsActivity::class.java))
            Toast.makeText(this, "请先填入你的 DeepSeek API Key", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        models = loadModels()
        refreshSidebar()
        // 从设置页导入完成后点“查看导入的对话”会带这个标记回来，直接打开最新的导入会话。
        val openId = prefs.getLong("open_conv_after_import", -1)
        if (openId > 0) {
            prefs.edit().remove("open_conv_after_import").apply()
            db.getConversation(openId)?.let { switchConversation(it) }
        }
        updateToolbar()
        updateToggleButtons()
        updateHints()
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val conv = currentConv
        menu.findItem(R.id.action_memory_toggle)?.title =
            if (conv?.memoryOff == true) "长期记忆：关" else "长期记忆：开"
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_reincarnate -> {
                runReincarnation()
                true
            }
            R.id.action_memory_toggle -> {
                val conv = currentConv ?: return true
                conv.memoryOff = !conv.memoryOff
                db.updateConversation(conv)
                Toast.makeText(
                    this,
                    if (conv.memoryOff) "本会话已关闭长期记忆" else "本会话已开启长期记忆",
                    Toast.LENGTH_SHORT
                ).show()
                true
            }
            R.id.action_share_md -> {
                shareConversation(asMarkdown = true)
                true
            }
            R.id.action_share_json -> {
                shareConversation(asMarkdown = false)
                true
            }
            R.id.action_clear_conv -> {
                currentConv?.let { conv ->
                    AlertDialog.Builder(this)
                        .setTitle("清空本会话消息")
                        .setMessage("将删除「${conv.title}」里的全部消息，会话本身保留。确定吗？")
                        .setPositiveButton("清空") { _, _ ->
                            val dbw = db.writableDatabase
                            dbw.delete("messages", "conv_id=?", arrayOf(conv.id.toString()))
                            messages.clear()
                            adapter.notifyDataSetChanged()
                            updateEmptyHint()
                            refreshSidebar()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
                true
            }
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // ================= 会话管理 =================

    private fun createNewConversation(silent: Boolean = false) {
        val conv = Conversation(
            title = "新对话",
            model = prefs.getString("default_model", DeepSeekApi.DEFAULT_MODEL)
                ?: DeepSeekApi.DEFAULT_MODEL,
            thinking = true,
            reasoningEffort = "high",
            webSearch = false,
            systemPrompt = prefs.getString("system_prompt", "").orEmpty()
        )
        conv.id = db.createConversation(conv)
        pendingImages.clear()
        renderThumbs()
        switchConversation(conv)
        refreshSidebar()
        if (!silent) drawerLayout.closeDrawer(GravityCompat.START)
    }

    private fun switchConversation(conv: Conversation) {
        currentConv = conv
        val loaded = db.listMessages(conv.id)
        messages.clear()
        messages.addAll(loaded)
        adapter.setItems(messages)
        adapter.streamingMessageId = -1
        updateEmptyHint()
        updateToolbar()
        updateToggleButtons()
        memoryHint.visibility = View.GONE
        updateHints()
        atBottom = true
        scrollToBottom()
        drawerLayout.closeDrawer(GravityCompat.START)
        refreshConvStats()
    }

    /** 轮次 ≥30 时提示转生压缩。 */
    private fun updateHints() {
        val turns = messages.count { it.role == "user" }
        reincarnateHint.visibility =
            if (turns >= Reincarnate.RECENT_TURNS) View.VISIBLE else View.GONE
    }

    private fun memoryEnabled(conv: Conversation?): Boolean {
        if (conv == null) return false
        if (!prefs.getBoolean("memory_enabled", true)) return false
        if (conv.memoryOff) return false
        return true
    }

    /** 转生摘要 + 滚动上下文拼进 system 提示词前部（无内容时返回空串）。 */
    private fun reincarnationContextBlock(conv: Conversation): String {
        if (conv.memory.isBlank() && conv.recentContext.isBlank()) return ""
        return buildString {
            append("【对话记忆】\n")
            if (conv.memory.isNotBlank()) append("稳定摘要：${conv.memory}\n")
            if (conv.recentContext.isNotBlank()) append("近期上下文：${conv.recentContext}\n")
        }
    }

    private fun updateToolbar() {
        val conv = currentConv
        toolbarTitle.text = conv?.title ?: "DeepChatAI"
        toolbarSubtitle.text = if (conv == null) "" else buildString {
            append(conv.model)
            if (conv.thinking) append(" · 思考 ${conv.reasoningEffort}") else append(" · 思考关")
            if (conv.webSearch) append(" · 联网")
        }
        modelChip.text = conv?.model ?: DeepSeekApi.DEFAULT_MODEL
    }

    private fun updateToggleButtons() {
        val conv = currentConv
        webBtn.text = if (conv?.webSearch == true) "🌐 联网：开" else "🌐 联网：关"
        webBtn.setBackgroundResource(
            if (conv?.webSearch == true) R.drawable.chip_bg_on else R.drawable.chip_bg
        )
        thinkBtn.text = if (conv?.thinking == true) "💭 思考：开" else "💭 思考：关"
        thinkBtn.setBackgroundResource(
            if (conv?.thinking == true) R.drawable.chip_bg_on else R.drawable.chip_bg
        )
        val supportsImages = conv?.let { DeepSeekApi.supportsImages(it.model) } ?: true
        attachBtn.alpha = if (supportsImages) 1.0f else 0.4f
    }

    private fun toggleWebSearch() {
        val conv = currentConv ?: return
        conv.webSearch = !conv.webSearch
        conv.updatedAt = System.currentTimeMillis()
        db.updateConversation(conv)
        updateToolbar()
        updateToggleButtons()
    }

    private fun toggleThinking() {
        val conv = currentConv ?: return
        conv.thinking = !conv.thinking
        conv.updatedAt = System.currentTimeMillis()
        db.updateConversation(conv)
        updateToolbar()
        updateToggleButtons()
    }

    private fun showEffortPicker() {
        val conv = currentConv ?: return
        val efforts = arrayOf("low", "high", "max")
        val labels = arrayOf("low（快速）", "high（默认）", "max（最强）")
        AlertDialog.Builder(this)
            .setTitle("思考强度")
            .setSingleChoiceItems(labels, efforts.indexOf(conv.reasoningEffort)) { dialog, which ->
                conv.reasoningEffort = efforts[which]
                db.updateConversation(conv)
                updateToolbar()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showModelPicker() {
        val conv = currentConv ?: return
        val list = models.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择模型")
            .setSingleChoiceItems(list, list.indexOf(conv.model)) { dialog, which ->
                val chosen = list[which]
                if (!DeepSeekApi.supportsImages(chosen) && pendingImages.isNotEmpty()) {
                    pendingImages.clear()
                    renderThumbs()
                    Toast.makeText(this, "该模型不支持图片，已移除待发送图片", Toast.LENGTH_SHORT).show()
                }
                conv.model = chosen
                db.updateConversation(conv)
                updateToolbar()
                updateToggleButtons()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renameConversation(conv: Conversation) {
        val edit = EditText(this).apply {
            setText(conv.title)
            selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle("修改标题")
            .setView(edit)
            .setPositiveButton("保存") { _, _ ->
                val t = edit.text.toString().trim()
                if (t.isNotEmpty()) {
                    conv.title = t
                    conv.titleAuto = true
                    db.updateConversation(conv)
                    updateToolbar()
                    refreshSidebar()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ================= 转生压缩 =================

    private fun runReincarnation() {
        val conv = currentConv ?: return
        if (streaming) {
            Toast.makeText(this, "正在生成中，请先停止", Toast.LENGTH_SHORT).show()
            return
        }
        if (messages.isEmpty()) {
            Toast.makeText(this, "当前对话还是空的，没什么可压缩", Toast.LENGTH_SHORT).show()
            return
        }
        val key = ApiKeyStore.load(prefs)
        if (key.isBlank()) {
            Toast.makeText(this, "请先在设置里填入 API Key", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        val turns = messages.count { it.role == "user" }
        AlertDialog.Builder(this)
            .setTitle("压缩对话（转生）")
            .setMessage(
                "把当前 $turns 轮对话压缩成摘要 + 近期上下文，带着记忆开一个新对话。" +
                    "原对话原样保留，不会删除。\n\n" +
                    "压缩要调用一次模型（按 token 计费，输入约 ${messages.sumOf { it.content.length } / 1000}k 字" +
                    "，以实际用量为准），失败不建新对话、不重复扣费。"
            )
            .setPositiveButton("带着记忆转生") { _, _ -> startReincarnation(conv) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startReincarnation(conv: Conversation) {
        val key = ApiKeyStore.load(prefs)
        val baseUrl = prefs.getString("base_url", DeepSeekApi.DEFAULT_BASE_URL)
            .orEmpty().trim().trimEnd('/').ifEmpty { DeepSeekApi.DEFAULT_BASE_URL }
        val prices = PriceTable.fromJson(prefs.getString("prices_json", null))
        val snapshot = messages.toList()
        val stable = conv.memory
        val previousRecent = conv.recentContext

        val progress = AlertDialog.Builder(this)
            .setTitle("正在压缩对话…")
            .setMessage("正在整理最近 ${minOf(Reincarnate.RECENT_TURNS, snapshot.count { it.role == "user" })} 轮对话，请稍候")
            .setNegativeButton("取消") { _, _ ->
                reincarnateCancelled = true
                try {
                    reincarnateConn?.disconnect()
                } catch (_: Exception) {
                }
            }
            .setCancelable(false)
            .show()

        reincarnateCancelled = false
        Thread {
            var result: Reincarnate.Result? = null
            var failed = false
            try {
                result = Reincarnate.compress(
                    baseUrl, key, conv.model, prices, snapshot, stable, previousRecent
                ) { reincarnateConn = it }
            } catch (_: Exception) {
                failed = true
            }
            val res = result
            runOnUiThread {
                try {
                    progress.dismiss()
                } catch (_: Exception) {
                }
                if (reincarnateCancelled) {
                    Toast.makeText(this, "已取消转生", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                if (res == null || failed) {
                    Toast.makeText(this, "压缩失败：请检查网络与 Key 后重试", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val newConv = Conversation(
                    title = (conv.title + "（转生）").take(22),
                    model = conv.model,
                    thinking = conv.thinking,
                    reasoningEffort = conv.reasoningEffort,
                    webSearch = conv.webSearch,
                    systemPrompt = conv.systemPrompt,
                    titleAuto = true,
                    memory = res.longMemory,
                    recentContext = res.recentContext
                )
                newConv.id = db.createConversation(newConv)
                switchConversation(newConv)
                refreshSidebar()
                val cost = res.usage?.let { "，本次压缩约 ¥${formatCost(it.costCny)}" } ?: ""
                Toast.makeText(
                    this,
                    "已带着记忆进入新对话（稳定摘要 ${res.longMemory.length} 字，" +
                        "近期上下文 ${res.recentContext.length} 字$cost）",
                    Toast.LENGTH_LONG
                ).show()
                // 顺带把原对话沉淀成长期记忆（静默，失败不影响转生）
                maybeExtractMemory(conv, force = true)
            }
        }.start()
    }

    // ================= 长期记忆 =================

    /**
     * 助手回复完成后，后台判断是否提取记忆：同一会话距离上次提取新增 ≥4 轮
     * 才提取一次。失败静默跳过，不打扰用户、不自动重试。
     */
    private fun maybeExtractMemory(conv: Conversation, force: Boolean = false) {
        if (!memoryEnabled(conv)) return
        val key = ApiKeyStore.load(prefs)
        if (key.isBlank()) return
        val all = db.listMessages(conv.id)
        val turns = all.count { it.role == "user" }
        val markerKey = "mem_extract_turns_${conv.id}"
        val lastTurns = prefs.getInt(markerKey, 0)
        if (!force && turns - lastTurns < 4) return
        val baseUrl = prefs.getString("base_url", DeepSeekApi.DEFAULT_BASE_URL)
            .orEmpty().trim().trimEnd('/').ifEmpty { DeepSeekApi.DEFAULT_BASE_URL }
        val prices = PriceTable.fromJson(prefs.getString("prices_json", null))
        val transcript = MemoryStore.transcriptOf(all)
        if (transcript.isBlank()) return
        Thread {
            try {
                val msgs = org.json.JSONArray().apply {
                    put(
                        org.json.JSONObject().put("role", "system")
                            .put("content", MemoryStore.EXTRACT_SYSTEM_PROMPT)
                    )
                    put(
                        org.json.JSONObject().put("role", "user")
                            .put("content", "请从下面这段对话里抽取长期记忆：\n\n" + transcript)
                    )
                }
                val once = DeepSeekApi.chatCompletionOnce(
                    baseUrl, key, conv.model, msgs, maxTokens = 800, prices = prices
                )
                val content = once?.content.orEmpty()
                if (content.isNotBlank()) {
                    val items = MemoryStore.parseMemoriesLoose(content)
                    if (items.isNotEmpty()) {
                        MemoryStore.ingest(db, items)
                        prefs.edit().putInt(markerKey, turns).apply()
                    }
                }
            } catch (_: Exception) {
                // 静默跳过
            }
        }.start()
    }

    // ---- ConversationActions ----

    override fun onOpen(conv: Conversation) {
        switchConversation(conv)
        refreshSidebar()
    }

    override fun onRename(conv: Conversation) = renameConversation(conv)

    override fun onTogglePin(conv: Conversation) {
        conv.pinned = !conv.pinned
        db.updateConversation(conv)
        refreshSidebar()
    }

    override fun onDelete(conv: Conversation) {
        AlertDialog.Builder(this)
            .setTitle("删除对话")
            .setMessage("确定删除「${conv.title}」吗？其中的消息也会一并删除。")
            .setPositiveButton("删除") { _, _ ->
                val wasCurrent = currentConv?.id == conv.id
                db.deleteConversation(conv.id)
                if (wasCurrent) {
                    val rest = db.listConversations()
                    if (rest.isEmpty()) createNewConversation(silent = true)
                    else switchConversation(rest[0])
                }
                refreshSidebar()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---- 侧边栏 ----

    private fun refreshSidebar() {
        val query = searchInput.text.toString().trim()
        val convs = if (query.isEmpty()) db.listConversations()
        else db.searchConversations(query)
        // 摘要一次查全，不再逐个会话查（导入 927 个会话后会卡住界面）。
        val allSnippets = db.lastMessageSnippets()
        val snippets = mutableMapOf<Long, String>()
        for (c in convs) {
            snippets[c.id] = allSnippets[c.id].orEmpty()
        }
        convAdapter.items = convs
        convAdapter.snippets = snippets
    }

    private fun updateSelectionBar() {
        val on = convAdapter.selectionMode
        selectionBar.visibility = if (on) View.VISIBLE else View.GONE
        if (on) {
            selectionCount.text = "已选 ${convAdapter.selectedIds.size} 个"
            // 只选 1 个时可改名 / 置顶
            val single = convAdapter.selectedIds.size == 1
            findViewById<TextView>(R.id.renameSelectedButton).visibility =
                if (single) View.VISIBLE else View.GONE
            findViewById<TextView>(R.id.pinSelectedButton).visibility =
                if (single) View.VISIBLE else View.GONE
        }
    }

    private fun deleteSelected() {
        val ids = convAdapter.selectedIds.toList()
        if (ids.isEmpty()) {
            convAdapter.selectionMode = false
            updateSelectionBar()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("批量删除")
            .setMessage("确定删除选中的 ${ids.size} 个对话吗？")
            .setPositiveButton("删除") { _, _ ->
                val currentGone = currentConv?.id in ids
                for (id in ids) db.deleteConversation(id)
                convAdapter.selectionMode = false
                updateSelectionBar()
                if (currentGone) {
                    val rest = db.listConversations()
                    if (rest.isEmpty()) createNewConversation(silent = true)
                    else switchConversation(rest[0])
                }
                refreshSidebar()
            }
            .setNegativeButton("取消", null)
            .show()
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

    private fun refreshConvStats() {
        val conv = currentConv ?: return
        Thread {
            val u = db.sumUsage(conv.id)
            runOnUiThread {
                convStatsText.text = if (u.promptTokens == 0 && u.completionTokens == 0) {
                    "本会话累计：暂无用量"
                } else {
                    "本会话累计：↑${u.promptTokens} ↓${u.completionTokens} · 约 ¥${formatCost(u.costCny)}（本地估算）"
                }
            }
        }.start()
    }

    // ================= 发送与流式 =================

    private fun sendToDeepSeek() {
        val key = ApiKeyStore.load(prefs)
        if (key.isBlank()) {
            Toast.makeText(this, "请先在设置里填入 API Key", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        if (streaming) {
            Toast.makeText(this, "正在生成中，请先停止或等待完成", Toast.LENGTH_SHORT).show()
            return
        }
        var conv = currentConv ?: return
        val userText = input.text.toString().trim()
        if (userText.isEmpty() && pendingImages.isEmpty()) return
        if (pendingImages.isNotEmpty() && !DeepSeekApi.supportsImages(conv.model)) {
            Toast.makeText(this, "当前模型不支持图片，请切换到 deepseek-flash", Toast.LENGTH_LONG).show()
            return
        }
        if (messages.any { it.imagePaths.isNotEmpty() } &&
            !DeepSeekApi.supportsImages(conv.model)
        ) {
            Toast.makeText(this, "当前模型不支持图片，请切换到 deepseek-flash", Toast.LENGTH_LONG).show()
            return
        }
        input.setText("")

        // 首条消息定默认标题
        val isFirstExchange = messages.isEmpty()
        if (isFirstExchange) {
            conv.title = when {
                userText.isNotEmpty() -> userText.take(16)
                else -> "图片对话"
            }
            db.updateConversation(conv)
            updateToolbar()
        }

        val userMsg = ChatMessage(
            convId = conv.id, role = "user",
            content = userText, imagePaths = pendingImages.toList()
        )
        userMsg.id = db.insertMessage(userMsg)
        messages.add(userMsg)
        pendingImages.clear()
        renderThumbs()

        val assistantMsg = ChatMessage(convId = conv.id, role = "assistant")
        assistantMsg.id = db.insertMessage(assistantMsg)
        messages.add(assistantMsg)
        adapter.notifyItemRangeInserted(messages.size - 2, 2)
        updateEmptyHint()
        scrollToBottom()

        streamReply(conv, assistantMsg, isFirstExchange)
    }

    /** 从某条用户消息开始重新生成（删除其后的全部消息后重发）。 */
    private fun resendFrom(userMsg: ChatMessage) {
        if (streaming) {
            Toast.makeText(this, "正在生成中，请先停止或等待完成", Toast.LENGTH_SHORT).show()
            return
        }
        val conv = currentConv ?: return
        val key = ApiKeyStore.load(prefs)
        if (key.isBlank()) {
            Toast.makeText(this, "请先在设置里填入 API Key", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        val idx = messages.indexOf(userMsg)
        if (idx < 0) return
        // 删除该用户消息之后的所有消息
        val after = messages.subList(idx + 1, messages.size).toList()
        for (m in after) db.deleteMessage(m.id)
        messages.subList(idx + 1, messages.size).clear()
        adapter.notifyItemRangeRemoved(idx + 1, after.size)

        val assistantMsg = ChatMessage(convId = conv.id, role = "assistant")
        assistantMsg.id = db.insertMessage(assistantMsg)
        messages.add(assistantMsg)
        adapter.notifyItemInserted(messages.size - 1)
        scrollToBottom()
        streamReply(conv, assistantMsg, isFirstExchange = false)
    }

    private fun streamReply(
        conv: Conversation,
        assistantMsg: ChatMessage,
        isFirstExchange: Boolean
    ) {
        val key = ApiKeyStore.load(prefs)
        val baseUrl = prefs.getString("base_url", DeepSeekApi.DEFAULT_BASE_URL)
            .orEmpty().trim().trimEnd('/').ifEmpty { DeepSeekApi.DEFAULT_BASE_URL }
        val baseSystemPrompt = conv.systemPrompt.ifBlank {
            prefs.getString("system_prompt", "").orEmpty()
        }
        val prices = PriceTable.fromJson(prefs.getString("prices_json", null))
        val history = messages.dropLast(1).toList() // 排除空的 assistant 占位

        // 系统提示词 = 转生上下文 + 用户系统提示词 + 本次注入的长期记忆。
        // 记忆注入只按当前问题挑相关的条目（总开关/单会话开关/字符预算三道闸）。
        val lastUserText = history.lastOrNull { it.role == "user" }?.content.orEmpty()
        var memoryInjected = 0
        val memoryBlock = if (memoryEnabled(conv) && lastUserText.isNotBlank()) {
            val budget = prefs.getInt("memory_budget", MemoryStore.DEFAULT_BUDGET_CHARS)
            val (block, count) = MemoryStore.promptBlock(db, lastUserText, maxChars = budget)
            memoryInjected = count
            block
        } else ""
        val systemPrompt = buildString {
            append(reincarnationContextBlock(conv))
            if (baseSystemPrompt.isNotBlank()) append(baseSystemPrompt)
            if (memoryBlock.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append(memoryBlock)
            }
        }
        runOnUiThread {
            memoryHint.visibility = if (memoryInjected > 0) View.VISIBLE else View.GONE
            if (memoryInjected > 0) memoryHint.text = "本次已注入 $memoryInjected 条长期记忆"
        }

        streaming = true
        streamingConvId = conv.id
        adapter.streamingMessageId = assistantMsg.id
        adapter.notifyItemChanged(messages.size - 1)
        updateSendButton()

        Thread {
            try {
                DeepSeekApi.chatStream(
                    baseUrl, key, conv.model, history, systemPrompt,
                    conv.thinking, conv.reasoningEffort, conv.webSearch,
                    prices, { !streaming }, { currentConn = it },
                    object : StreamListener {
                        override fun onReasoningDelta(text: String) {
                            assistantMsg.reasoning += text
                            refreshStreamingItem()
                        }

                        override fun onContentDelta(text: String) {
                            assistantMsg.content += text
                            refreshStreamingItem()
                        }

                        override fun onToolEvent(line: String) {
                            assistantMsg.toolEvents =
                                if (assistantMsg.toolEvents.isEmpty()) line
                                else assistantMsg.toolEvents + "\n" + line
                            refreshStreamingItem()
                        }

                        override fun onFinal(
                            usage: Usage?,
                            citations: List<Citation>,
                            toolCallsJson: String
                        ) {
                            assistantMsg.usage = usage
                            assistantMsg.citations = citations
                            assistantMsg.toolCallsJson = toolCallsJson
                            if (usage != null) DeepSeekApi.addTotals(prefs, usage)
                            db.updateMessage(assistantMsg)
                            conv.updatedAt = System.currentTimeMillis()
                            db.updateConversation(conv)
                            runOnUiThread {
                                refreshSidebar()
                                refreshConvStats()
                            }
                        }

                        override fun onStreamError(hint: String) {
                            appendStatusLine(assistantMsg, "⚠️ $hint")
                            db.updateMessage(assistantMsg)
                        }

                        override fun onDone() {}
                    }
                )
            } catch (e: ApiException) {
                if (streaming) {
                    if (assistantMsg.content.isBlank() && assistantMsg.reasoning.isBlank()) {
                        assistantMsg.content = "出错了：${e.message}"
                    } else {
                        appendStatusLine(assistantMsg, "⚠️ ${e.message}")
                    }
                    db.updateMessage(assistantMsg)
                }
            } catch (e: Exception) {
                if (streaming) {
                    // 网络异常：保留已生成内容，只给提示
                    if (assistantMsg.content.isBlank() && assistantMsg.reasoning.isBlank()) {
                        assistantMsg.content = "网络异常，请检查网络后点「重新生成」重试"
                    } else {
                        appendStatusLine(assistantMsg, "⚠️ 网络异常，已保留已生成内容，可点重新生成重试")
                    }
                    db.updateMessage(assistantMsg)
                }
            } finally {
                runOnUiThread { finishStreaming(assistantMsg, conv, isFirstExchange) }
            }
        }.start()
    }

    private fun refreshStreamingItem() {
        if (currentConv?.id != streamingConvId) return
        runOnUiThread {
            if (messages.isNotEmpty()) {
                adapter.notifyItemChanged(messages.size - 1)
                if (atBottom) scrollToBottom()
            }
        }
    }

    private fun appendStatusLine(msg: ChatMessage, line: String) {
        msg.toolEvents = if (msg.toolEvents.isEmpty()) line else msg.toolEvents + "\n" + line
        refreshStreamingItem()
    }

    private fun finishStreaming(
        assistantMsg: ChatMessage,
        conv: Conversation,
        isFirstExchange: Boolean
    ) {
        streaming = false
        streamingConvId = -1
        currentConn = null
        adapter.streamingMessageId = -1
        if (assistantMsg.content.isBlank() && assistantMsg.reasoning.isBlank()) {
            assistantMsg.content = "（已停止生成）"
        }
        db.updateMessage(assistantMsg)
        updateSendButton()
        if (currentConv?.id == conv.id) {
            adapter.notifyItemChanged(messages.size - 1)
            refreshConvStats()
            updateHints()
        }
        refreshSidebar()
        // 助手回复完成后，后台判断是否提取长期记忆（节流：新增 ≥4 轮才提一次）
        maybeExtractMemory(conv)
        // 首轮完成后，后台生成一次简短标题
        if (isFirstExchange && !conv.titleAuto && assistantMsg.content.isNotBlank()) {
            conv.titleAuto = true
            db.updateConversation(conv)
            maybeGenerateTitle(conv)
        }
    }

    private fun maybeGenerateTitle(conv: Conversation) {
        val firstUser = db.listMessages(conv.id).firstOrNull { it.role == "user" } ?: return
        val key = ApiKeyStore.load(prefs)
        if (key.isBlank()) return
        val baseUrl = prefs.getString("base_url", DeepSeekApi.DEFAULT_BASE_URL)
            .orEmpty().trim().trimEnd('/').ifEmpty { DeepSeekApi.DEFAULT_BASE_URL }
        Thread {
            val title = DeepSeekApi.generateTitle(baseUrl, key, firstUser.content)
            if (!title.isNullOrBlank()) {
                conv.title = title
                db.updateConversation(conv)
                runOnUiThread {
                    if (currentConv?.id == conv.id) updateToolbar()
                    refreshSidebar()
                }
            }
        }.start()
    }

    private fun stopStreaming() {
        streaming = false
        try {
            currentConn?.disconnect()
        } catch (_: Exception) {
        }
    }

    private fun updateSendButton() {
        runOnUiThread {
            sendBtn.setImageResource(
                if (streaming) android.R.drawable.ic_media_pause
                else android.R.drawable.ic_menu_send
            )
        }
    }

    private fun scrollToBottom() {
        if (messages.isNotEmpty()) {
            recyclerView.scrollToPosition(messages.size - 1)
        }
    }

    private fun updateEmptyHint() {
        val empty = messages.isEmpty()
        emptyHint.visibility = if (empty) View.VISIBLE else View.GONE
        recyclerView.visibility = if (empty) View.GONE else View.VISIBLE
    }

    // ================= ChatActions =================

    override fun onCopy(msg: ChatMessage) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = if (msg.role == "assistant" && msg.reasoning.isNotBlank()) {
            "思考：\n${msg.reasoning}\n\n${msg.content}"
        } else {
            msg.content
        }
        cm.setPrimaryClip(ClipData.newPlainText("DeepChatAI", text))
        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
    }

    override fun onRegenerate(msg: ChatMessage) {
        val idx = messages.indexOf(msg)
        if (idx < 0) return
        // 找到这条 assistant 消息之前最近的一条 user 消息
        var userIdx = -1
        for (i in idx - 1 downTo 0) {
            if (messages[i].role == "user") {
                userIdx = i
                break
            }
        }
        if (userIdx < 0) {
            Toast.makeText(this, "找不到对应的用户消息", Toast.LENGTH_SHORT).show()
            return
        }
        resendFrom(messages[userIdx])
    }

    override fun onEditUser(msg: ChatMessage) {
        if (streaming) {
            Toast.makeText(this, "正在生成中，请先停止", Toast.LENGTH_SHORT).show()
            return
        }
        val edit = EditText(this).apply {
            setText(msg.content)
            setSelection(msg.content.length)
            minLines = 3
        }
        AlertDialog.Builder(this)
            .setTitle("编辑消息")
            .setView(edit)
            .setPositiveButton("重新提问") { _, _ ->
                val newText = edit.text.toString().trim()
                if (newText.isEmpty()) {
                    Toast.makeText(this, "内容不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                msg.content = newText
                db.updateMessage(msg)
                resendFrom(msg)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onBranch(msg: ChatMessage) {
        val conv = currentConv ?: return
        val idx = messages.indexOf(msg)
        if (idx < 0) return
        val newConv = Conversation(
            title = conv.title + " · 分支",
            model = conv.model,
            thinking = conv.thinking,
            reasoningEffort = conv.reasoningEffort,
            webSearch = conv.webSearch,
            systemPrompt = conv.systemPrompt,
            titleAuto = true,
            memory = conv.memory,
            recentContext = conv.recentContext,
            memoryOff = conv.memoryOff
        )
        newConv.id = db.createConversation(newConv)
        for (i in 0..idx) {
            val m = messages[i]
            val copy = m.copy(id = 0, convId = newConv.id)
            db.insertMessage(copy)
        }
        switchConversation(newConv)
        refreshSidebar()
        Toast.makeText(this, "已创建分支", Toast.LENGTH_SHORT).show()
    }

    override fun onImageClick(path: String) {
        // 应用内查看大图（私有目录文件不能用 file:// URI 分享给外部应用）。
        val bitmap = decodeThumb(path, 2048)
        if (bitmap == null) {
            Toast.makeText(this, "无法打开图片", Toast.LENGTH_SHORT).show()
            return
        }
        val iv = ImageView(this)
        iv.setImageBitmap(bitmap)
        iv.adjustViewBounds = true
        AlertDialog.Builder(this)
            .setView(iv)
            .setPositiveButton("关闭", null)
            .show()
    }

    // ================= 图片 =================

    private fun pickImages() {
        val conv = currentConv
        if (conv != null && !DeepSeekApi.supportsImages(conv.model)) {
            Toast.makeText(this, "当前模型不支持图片，请切换到 deepseek-flash", Toast.LENGTH_LONG).show()
            return
        }
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(Intent.createChooser(intent, "选择图片"), REQ_PICK_IMAGES)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_IMAGES && resultCode == Activity.RESULT_OK && data != null) {
            val uris = mutableListOf<Uri>()
            data.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
            }
            data.data?.let { uris.add(it) }
            Thread {
                var added = 0
                for (uri in uris) {
                    val path = saveDownsampledImage(uri)
                    if (path != null) {
                        pendingImages.add(path)
                        added++
                    }
                }
                runOnUiThread {
                    renderThumbs()
                    if (added < uris.size) {
                        Toast.makeText(this, "有 ${uris.size - added} 张图片处理失败", Toast.LENGTH_SHORT).show()
                    }
                }
            }.start()
        }
    }

    /** 下采样到最长边 1280、JPEG q85，存入私有 files 目录。 */
    private fun saveDownsampledImage(uri: Uri): String? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            val maxEdge = maxOf(opts.outWidth, opts.outHeight)
            while (maxEdge / sample > 1280) sample *= 2
            val bmp = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return null
            val scaled = if (maxOf(bmp.width, bmp.height) > 1280) {
                val scale = 1280f / maxOf(bmp.width, bmp.height)
                Bitmap.createScaledBitmap(
                    bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true
                )
            } else bmp
            val dir = File(filesDir, "images").apply { mkdirs() }
            val out = File(dir, "img_${System.currentTimeMillis()}_${pendingImages.size}.jpg")
            FileOutputStream(out).use { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            if (scaled !== bmp) bmp.recycle()
            out.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    private fun renderThumbs() {
        thumbStrip.removeAllViews()
        if (pendingImages.isEmpty()) {
            thumbScroll.visibility = View.GONE
            return
        }
        thumbScroll.visibility = View.VISIBLE
        for (path in pendingImages.toList()) {
            val frame = FrameLayout(this)
            val size = (64 * resources.displayMetrics.density).toInt()
            frame.layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = (6 * resources.displayMetrics.density).toInt()
            }
            val iv = ImageView(this)
            iv.layoutParams = FrameLayout.LayoutParams(size, size)
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
            iv.setImageBitmap(decodeThumb(path, 128))
            frame.addView(iv)
            val remove = TextView(this).apply {
                text = "✕"
                textSize = 14f
                setPadding(6, 0, 6, 0)
                setBackgroundColor(0xAA000000.toInt())
                setTextColor(0xFFFFFFFF.toInt())
            }
            val rp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = android.view.Gravity.TOP or android.view.Gravity.END }
            remove.layoutParams = rp
            remove.setOnClickListener {
                pendingImages.remove(path)
                renderThumbs()
            }
            frame.addView(remove)
            thumbStrip.addView(frame)
        }
    }

    private fun decodeThumb(path: String, sizePx: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            var sample = 1
            while (opts.outWidth / sample > sizePx || opts.outHeight / sample > sizePx) sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: Exception) {
            null
        }
    }

    // ================= 导出 =================

    private fun shareConversation(asMarkdown: Boolean) {
        val conv = currentConv ?: return
        val text = if (asMarkdown) exportMarkdown(conv) else exportJson(conv)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, conv.title)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "分享对话"))
    }

    private fun exportMarkdown(conv: Conversation): String {
        val sb = StringBuilder()
        sb.append("# ${conv.title}\n\n")
        sb.append("模型：${conv.model} · 导出时间：${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date())}\n\n")
        for (m in messages) {
            if (m.role == "user") {
                sb.append("## 👤 用户\n\n${m.content}\n\n")
                if (m.imagePaths.isNotEmpty()) {
                    sb.append("[图片：${m.imagePaths.size} 张]\n\n")
                }
            } else {
                if (m.reasoning.isNotBlank()) {
                    sb.append("<details><summary>💭 思考过程</summary>\n\n${m.reasoning}\n\n</details>\n\n")
                }
                sb.append("## 🤖 DeepSeek\n\n${m.content}\n\n")
                if (m.citations.isNotEmpty()) {
                    sb.append("来源：\n")
                    m.citations.forEachIndexed { i, c ->
                        sb.append("[${i + 1}] [${c.title}](${c.url})\n")
                    }
                    sb.append("\n")
                }
                m.usage?.let { u ->
                    sb.append("（↑${u.promptTokens} ↓${u.completionTokens}，约 ¥${formatCost(u.costCny)}，本地估算）\n\n")
                }
            }
        }
        return sb.toString()
    }

    private fun exportJson(conv: Conversation): String {
        val root = JSONObject()
        root.put("title", conv.title)
        root.put("model", conv.model)
        root.put("exported_at", System.currentTimeMillis())
        val arr = JSONArray()
        for (m in messages) {
            val o = JSONObject()
            o.put("role", m.role)
            o.put("content", m.content)
            if (m.reasoning.isNotBlank()) o.put("reasoning", m.reasoning)
            if (m.imagePaths.isNotEmpty()) o.put("images", JSONArray(m.imagePaths))
            if (m.citations.isNotEmpty()) {
                val ca = JSONArray()
                for (c in m.citations) {
                    ca.put(JSONObject().put("title", c.title).put("url", c.url))
                }
                o.put("citations", ca)
            }
            m.usage?.let { o.put("usage", JSONObject(it.toJson())) }
            arr.put(o)
        }
        root.put("messages", arr)
        return root.toString(2)
    }

    // ================= 杂项 =================

    private fun loadModels(): List<String> {
        return try {
            val raw = prefs.getString("models_json", null) ?: return DeepSeekApi.FALLBACK_MODELS
            val arr = JSONArray(raw)
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) out.add(arr.getString(i))
            if (out.isEmpty()) DeepSeekApi.FALLBACK_MODELS else out
        } catch (_: Exception) {
            DeepSeekApi.FALLBACK_MODELS
        }
    }

    private fun resolveColor(resId: Int): Int {
        @Suppress("DEPRECATION")
        return resources.getColor(resId, theme)
    }

    private fun formatCost(c: Double): String =
        if (c < 0.01) "%.4f".format(c) else "%.2f".format(c)

    private fun migrateV1History() {
        if (db.listConversations().isNotEmpty()) return
        val raw = prefs.getString("history", null) ?: return
        try {
            val arr = JSONArray(raw)
            if (arr.length() == 0) return
            val conv = Conversation(title = "旧对话", titleAuto = true)
            conv.id = db.createConversation(conv)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val role = o.optString("role")
                var content = o.optString("content")
                var reasoning = ""
                if (role == "assistant" && content.startsWith("💭 思考：\n")) {
                    val body = content.removePrefix("💭 思考：\n")
                    val split = body.indexOf("\n\n")
                    if (split > 0) {
                        reasoning = body.substring(0, split)
                        content = body.substring(split + 2)
                    }
                }
                if (content.isBlank()) continue
                db.insertMessage(
                    ChatMessage(convId = conv.id, role = role, content = content, reasoning = reasoning)
                )
            }
            prefs.edit().remove("history").apply()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val REQ_PICK_IMAGES = 1001
    }
}
