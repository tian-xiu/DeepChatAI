package com.kristian.deepchatai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/** 一条用量记录（来自流式响应的最后一个 chunk）。 */
data class Usage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val reasoningTokens: Int = 0,
    /** 本地估算费用（元），按收到时的价格表与北京时间高峰/空闲算出。 */
    val costCny: Double = 0.0
) {
    fun toJson(): String = JSONObject().apply {
        put("prompt_tokens", promptTokens)
        put("completion_tokens", completionTokens)
        put("cached_tokens", cachedTokens)
        put("reasoning_tokens", reasoningTokens)
        put("cost_cny", costCny)
    }.toString()

    companion object {
        fun fromJson(raw: String): Usage? {
            if (raw.isBlank()) return null
            return try {
                val o = JSONObject(raw)
                Usage(
                    o.optInt("prompt_tokens"),
                    o.optInt("completion_tokens"),
                    o.optInt("cached_tokens"),
                    o.optInt("reasoning_tokens"),
                    o.optDouble("cost_cny")
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

/** 一条引用来源（来自 API 返回的 annotations.url_citation）。 */
data class Citation(val title: String, val url: String)

/** 一条聊天消息。imagePaths 是本机私有目录下的图片文件绝对路径。 */
data class ChatMessage(
    var id: Long = 0,
    var convId: Long = 0,
    var role: String,
    var content: String = "",
    var reasoning: String = "",
    var imagePaths: List<String> = emptyList(),
    var usage: Usage? = null,
    var citations: List<Citation> = emptyList(),
    /** 服务端工具调用原始 JSON（多轮时原样回传给 API）。 */
    var toolCallsJson: String = "",
    /** 工具过程状态行（如“正在搜索：xxx”），用于界面展示。 */
    var toolEvents: String = "",
    var createdAt: Long = System.currentTimeMillis()
)

/** 一条长期记忆（全局跨会话，与单个会话的转生摘要是两回事）。 */
data class MemoryItem(
    var id: Long = 0,
    var kind: String = "fact",
    var text: String = "",
    var hits: Int = 0,
    var score: Double = 0.0,
    var createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = System.currentTimeMillis()
)

/** 一个会话。 */
data class Conversation(
    var id: Long = 0,
    var title: String,
    var createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = System.currentTimeMillis(),
    var pinned: Boolean = false,
    var model: String = "deepseek-flash",
    var thinking: Boolean = true,
    var reasoningEffort: String = "high",
    var webSearch: Boolean = false,
    var systemPrompt: String = "",
    /** 是否已尝试过自动生成标题（成功或失败都只尝试一次）。 */
    var titleAuto: Boolean = false,
    /** 转生稳定摘要：首次转生时生成，之后原样沿用。 */
    var memory: String = "",
    /** 转生滚动上下文：最近 30 轮对话的压缩短文。 */
    var recentContext: String = "",
    /** 本会话不参与长期记忆（不注入也不提取）。 */
    var memoryOff: Boolean = false,
    /** 官方导出导入时的会话 uuid，用于去重；普通会话为空。 */
    var sourceId: String = ""
)

class ChatDbHelper(context: Context) :
    SQLiteOpenHelper(context, "deepseek_chat.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE conversations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                pinned INTEGER NOT NULL DEFAULT 0,
                model TEXT NOT NULL DEFAULT 'deepseek-flash',
                thinking INTEGER NOT NULL DEFAULT 1,
                reasoning_effort TEXT NOT NULL DEFAULT 'high',
                web_search INTEGER NOT NULL DEFAULT 0,
                system_prompt TEXT NOT NULL DEFAULT '',
                title_auto INTEGER NOT NULL DEFAULT 0,
                memory TEXT NOT NULL DEFAULT '',
                recent_context TEXT NOT NULL DEFAULT '',
                memory_off INTEGER NOT NULL DEFAULT 0,
                source_id TEXT NOT NULL DEFAULT ''
            )"""
        )
        db.execSQL(
            """CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                conv_id INTEGER NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL DEFAULT '',
                reasoning TEXT NOT NULL DEFAULT '',
                image_paths TEXT NOT NULL DEFAULT '[]',
                usage_json TEXT NOT NULL DEFAULT '',
                citations_json TEXT NOT NULL DEFAULT '',
                tool_calls_json TEXT NOT NULL DEFAULT '',
                tool_events TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX idx_messages_conv ON messages(conv_id, id)")
        createMemoryItemsTable(db)
    }

    private fun createMemoryItemsTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                kind TEXT NOT NULL DEFAULT 'fact',
                text TEXT NOT NULL,
                hits INTEGER NOT NULL DEFAULT 0,
                score REAL NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memory_text ON memory_items(text)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // v1 → v2：转生摘要/滚动上下文/单会话记忆开关/导入去重 id。
            val cols = listOf(
                "memory TEXT NOT NULL DEFAULT ''",
                "recent_context TEXT NOT NULL DEFAULT ''",
                "memory_off INTEGER NOT NULL DEFAULT 0",
                "source_id TEXT NOT NULL DEFAULT ''"
            )
            for (c in cols) {
                try {
                    db.execSQL("ALTER TABLE conversations ADD COLUMN $c")
                } catch (_: Exception) {
                    // 列已存在（重复升级）时忽略
                }
            }
            createMemoryItemsTable(db)
        }
    }

    // ---- 会话 ----

    fun createConversation(conv: Conversation): Long {
        val values = ContentValues().apply {
            put("title", conv.title)
            put("created_at", conv.createdAt)
            put("updated_at", conv.updatedAt)
            put("pinned", if (conv.pinned) 1 else 0)
            put("model", conv.model)
            put("thinking", if (conv.thinking) 1 else 0)
            put("reasoning_effort", conv.reasoningEffort)
            put("web_search", if (conv.webSearch) 1 else 0)
            put("system_prompt", conv.systemPrompt)
            put("title_auto", if (conv.titleAuto) 1 else 0)
            put("memory", conv.memory)
            put("recent_context", conv.recentContext)
            put("memory_off", if (conv.memoryOff) 1 else 0)
            put("source_id", conv.sourceId)
        }
        return writableDatabase.insert("conversations", null, values)
    }

    fun updateConversation(conv: Conversation) {
        val values = ContentValues().apply {
            put("title", conv.title)
            put("updated_at", conv.updatedAt)
            put("pinned", if (conv.pinned) 1 else 0)
            put("model", conv.model)
            put("thinking", if (conv.thinking) 1 else 0)
            put("reasoning_effort", conv.reasoningEffort)
            put("web_search", if (conv.webSearch) 1 else 0)
            put("system_prompt", conv.systemPrompt)
            put("title_auto", if (conv.titleAuto) 1 else 0)
            put("memory", conv.memory)
            put("recent_context", conv.recentContext)
            put("memory_off", if (conv.memoryOff) 1 else 0)
            put("source_id", conv.sourceId)
        }
        writableDatabase.update("conversations", values, "id=?", arrayOf(conv.id.toString()))
    }

    /** 按导出会话 uuid 查找已导入的会话（导入去重用）。 */
    fun getConversationBySourceId(sourceId: String): Conversation? {
        if (sourceId.isBlank()) return null
        val c = readableDatabase.query(
            "conversations", null, "source_id=?", arrayOf(sourceId),
            null, null, null
        )
        c.use {
            if (!it.moveToFirst()) return null
            return conversationFromCursor(it)
        }
    }

    fun deleteConversation(id: Long) {
        val db = writableDatabase
        db.delete("messages", "conv_id=?", arrayOf(id.toString()))
        db.delete("conversations", "id=?", arrayOf(id.toString()))
    }

    fun getConversation(id: Long): Conversation? {
        val c = readableDatabase.query(
            "conversations", null, "id=?", arrayOf(id.toString()),
            null, null, null
        )
        c.use {
            if (!it.moveToFirst()) return null
            return conversationFromCursor(it)
        }
    }

    fun listConversations(): List<Conversation> {
        val out = mutableListOf<Conversation>()
        val c = readableDatabase.query(
            "conversations", null, null, null, null, null,
            "pinned DESC, updated_at DESC"
        )
        c.use {
            while (it.moveToNext()) out.add(conversationFromCursor(it))
        }
        return out
    }

    /** 按标题或消息内容搜索，返回匹配的会话（置顶在前）。 */
    fun searchConversations(query: String): List<Conversation> {
        val like = "%$query%"
        val out = mutableListOf<Conversation>()
        val db = readableDatabase
        val c = db.rawQuery(
            """SELECT DISTINCT c.* FROM conversations c
               LEFT JOIN messages m ON m.conv_id = c.id
               WHERE c.title LIKE ? OR m.content LIKE ?
               ORDER BY c.pinned DESC, c.updated_at DESC""",
            arrayOf(like, like)
        )
        c.use {
            while (it.moveToNext()) out.add(conversationFromCursor(it))
        }
        return out
    }

    private fun conversationFromCursor(c: android.database.Cursor): Conversation {
        fun optString(name: String): String = try {
            c.getString(c.getColumnIndexOrThrow(name)) ?: ""
        } catch (_: Exception) {
            ""
        }
        fun optInt(name: String): Int = try {
            c.getInt(c.getColumnIndexOrThrow(name))
        } catch (_: Exception) {
            0
        }
        return Conversation(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            title = c.getString(c.getColumnIndexOrThrow("title")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
            pinned = c.getInt(c.getColumnIndexOrThrow("pinned")) == 1,
            model = c.getString(c.getColumnIndexOrThrow("model")),
            thinking = c.getInt(c.getColumnIndexOrThrow("thinking")) == 1,
            reasoningEffort = c.getString(c.getColumnIndexOrThrow("reasoning_effort")),
            webSearch = c.getInt(c.getColumnIndexOrThrow("web_search")) == 1,
            systemPrompt = c.getString(c.getColumnIndexOrThrow("system_prompt")),
            titleAuto = c.getInt(c.getColumnIndexOrThrow("title_auto")) == 1,
            memory = optString("memory"),
            recentContext = optString("recent_context"),
            memoryOff = optInt("memory_off") == 1,
            sourceId = optString("source_id")
        )
    }

    // ---- 长期记忆 ----

    fun insertMemoryItem(item: MemoryItem): Long {
        val values = ContentValues().apply {
            put("kind", item.kind)
            put("text", item.text)
            put("hits", item.hits)
            put("score", item.score)
            put("created_at", item.createdAt)
            put("updated_at", item.updatedAt)
        }
        return writableDatabase.insert("memory_items", null, values)
    }

    fun updateMemoryItem(item: MemoryItem) {
        val values = ContentValues().apply {
            put("kind", item.kind)
            put("text", item.text)
            put("hits", item.hits)
            put("score", item.score)
            put("updated_at", item.updatedAt)
        }
        writableDatabase.update("memory_items", values, "id=?", arrayOf(item.id.toString()))
    }

    fun deleteMemoryItem(id: Long) {
        writableDatabase.delete("memory_items", "id=?", arrayOf(id.toString()))
    }

    fun clearMemoryItems() {
        writableDatabase.delete("memory_items", null, null)
    }

    fun listMemoryItems(): List<MemoryItem> {
        val out = mutableListOf<MemoryItem>()
        val c = readableDatabase.query(
            "memory_items", null, null, null, null, null, "score DESC, updated_at DESC"
        )
        c.use {
            while (it.moveToNext()) {
                out.add(
                    MemoryItem(
                        id = it.getLong(it.getColumnIndexOrThrow("id")),
                        kind = it.getString(it.getColumnIndexOrThrow("kind")),
                        text = it.getString(it.getColumnIndexOrThrow("text")),
                        hits = it.getInt(it.getColumnIndexOrThrow("hits")),
                        score = it.getDouble(it.getColumnIndexOrThrow("score")),
                        createdAt = it.getLong(it.getColumnIndexOrThrow("created_at")),
                        updatedAt = it.getLong(it.getColumnIndexOrThrow("updated_at"))
                    )
                )
            }
        }
        return out
    }

    fun countMemoryItems(): Int {
        val c = readableDatabase.rawQuery("SELECT COUNT(*) FROM memory_items", null)
        c.use {
            if (!it.moveToFirst()) return 0
            return it.getInt(0)
        }
    }

    // ---- 消息 ----

    fun insertMessage(msg: ChatMessage): Long {
        val values = ContentValues().apply {
            put("conv_id", msg.convId)
            put("role", msg.role)
            put("content", msg.content)
            put("reasoning", msg.reasoning)
            put("image_paths", JSONArray(msg.imagePaths).toString())
            put("usage_json", msg.usage?.toJson() ?: "")
            put("citations_json", citationsToJson(msg.citations))
            put("tool_calls_json", msg.toolCallsJson)
            put("tool_events", msg.toolEvents)
            put("created_at", msg.createdAt)
        }
        return writableDatabase.insert("messages", null, values)
    }

    fun updateMessage(msg: ChatMessage) {
        val values = ContentValues().apply {
            put("content", msg.content)
            put("reasoning", msg.reasoning)
            put("image_paths", JSONArray(msg.imagePaths).toString())
            put("usage_json", msg.usage?.toJson() ?: "")
            put("citations_json", citationsToJson(msg.citations))
            put("tool_calls_json", msg.toolCallsJson)
            put("tool_events", msg.toolEvents)
        }
        writableDatabase.update("messages", values, "id=?", arrayOf(msg.id.toString()))
    }

    fun deleteMessage(id: Long) {
        writableDatabase.delete("messages", "id=?", arrayOf(id.toString()))
    }

    /** 删除某条消息之后（含该条之后）的全部消息。 */
    fun deleteMessagesAfter(convId: Long, messageId: Long) {
        writableDatabase.delete(
            "messages", "conv_id=? AND id>=?",
            arrayOf(convId.toString(), messageId.toString())
        )
    }

    fun listMessages(convId: Long): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        val c = readableDatabase.query(
            "messages", null, "conv_id=?", arrayOf(convId.toString()),
            null, null, "id ASC"
        )
        c.use {
            while (it.moveToNext()) out.add(messageFromCursor(it))
        }
        return out
    }

    fun getLastMessage(convId: Long): ChatMessage? {
        val c = readableDatabase.query(
            "messages", null, "conv_id=?", arrayOf(convId.toString()),
            null, null, "id DESC", "1"
        )
        c.use {
            if (!it.moveToFirst()) return null
            return messageFromCursor(it)
        }
    }

    /**
     * 一次查询取全部会话的最后一条消息摘要。导入上千个会话后，
     * 侧边栏如果逐个会话查一次会在主线程卡几秒，用单条查询代替。
     */
    fun lastMessageSnippets(): Map<Long, String> {
        val out = mutableMapOf<Long, String>()
        val c = readableDatabase.rawQuery(
            """SELECT m.conv_id, m.content, m.image_paths FROM messages m
               INNER JOIN (SELECT conv_id, MAX(id) AS max_id FROM messages GROUP BY conv_id) t
               ON m.id = t.max_id""",
            null
        )
        c.use {
            while (it.moveToNext()) {
                val convId = it.getLong(0)
                var text = it.getString(1).orEmpty().replace("\n", " ").trim()
                val images = it.getString(2).orEmpty()
                if (text.isEmpty() && images.isNotEmpty() && images != "[]") text = "[图片]"
                out[convId] = text.take(30)
            }
        }
        return out
    }

    /** 会话累计用量（输入/输出 token 与估算费用）。 */
    fun sumUsage(convId: Long): Usage {
        var prompt = 0
        var completion = 0
        var cached = 0
        var reasoning = 0
        var cost = 0.0
        for (m in listMessages(convId)) {
            val u = m.usage ?: continue
            prompt += u.promptTokens
            completion += u.completionTokens
            cached += u.cachedTokens
            reasoning += u.reasoningTokens
            cost += u.costCny
        }
        return Usage(prompt, completion, cached, reasoning, cost)
    }

    private fun messageFromCursor(c: android.database.Cursor): ChatMessage {
        val imagePaths = mutableListOf<String>()
        try {
            val arr = JSONArray(c.getString(c.getColumnIndexOrThrow("image_paths")))
            for (i in 0 until arr.length()) imagePaths.add(arr.getString(i))
        } catch (_: Exception) {
        }
        val citations = mutableListOf<Citation>()
        try {
            val arr = JSONArray(c.getString(c.getColumnIndexOrThrow("citations_json")))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                citations.add(Citation(o.optString("title"), o.optString("url")))
            }
        } catch (_: Exception) {
        }
        return ChatMessage(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            convId = c.getLong(c.getColumnIndexOrThrow("conv_id")),
            role = c.getString(c.getColumnIndexOrThrow("role")),
            content = c.getString(c.getColumnIndexOrThrow("content")),
            reasoning = c.getString(c.getColumnIndexOrThrow("reasoning")),
            imagePaths = imagePaths,
            usage = Usage.fromJson(c.getString(c.getColumnIndexOrThrow("usage_json"))),
            citations = citations,
            toolCallsJson = c.getString(c.getColumnIndexOrThrow("tool_calls_json")),
            toolEvents = c.getString(c.getColumnIndexOrThrow("tool_events")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at"))
        )
    }

    companion object {
        fun citationsToJson(citations: List<Citation>): String {
            val arr = JSONArray()
            for (c in citations) {
                arr.put(JSONObject().put("title", c.title).put("url", c.url))
            }
            return arr.toString()
        }
    }
}
