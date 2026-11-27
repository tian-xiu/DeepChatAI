package com.kristian.deepchatai

import android.content.SharedPreferences
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.TimeZone

/**
 * 价格表（元/百万 tokens，高峰价；空闲价为高峰一半）。
 * 默认值来自 2026-11-26 官方价格页；用户可在设置页修改，存在 SharedPreferences。
 * 高峰 = 北京时间工作日 9:00-12:00、14:00-18:00。
 */
data class PriceTable(
    val flashInCached: Double = 0.02,
    val flashIn: Double = 1.0,
    val flashOut: Double = 4.0,
    val proIn: Double = 4.5,
    val proOut: Double = 13.5
) {
    fun toJson(): String = JSONObject().apply {
        put("flash_in_cached", flashInCached)
        put("flash_in", flashIn)
        put("flash_out", flashOut)
        put("pro_in", proIn)
        put("pro_out", proOut)
    }.toString()

    companion object {
        fun fromJson(raw: String?): PriceTable {
            if (raw.isNullOrBlank()) return PriceTable()
            return try {
                val o = JSONObject(raw)
                PriceTable(
                    o.optDouble("flash_in_cached", 0.02),
                    o.optDouble("flash_in", 1.0),
                    o.optDouble("flash_out", 4.0),
                    o.optDouble("pro_in", 4.5),
                    o.optDouble("pro_out", 13.5)
                )
            } catch (_: Exception) {
                PriceTable()
            }
        }
    }

    /** 是否北京时间高峰时段。 */
    fun isPeakBeijing(atMillis: Long): Boolean {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"))
        cal.timeInMillis = atMillis
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return false
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return (hour in 9 until 12) || (hour in 14 until 18)
    }

    /**
     * 估算一次请求的费用（元）。pro 没有公布缓存命中价，缓存 token 按未命中价计
     * （会略高估），见 README。
     */
    fun estimateCost(model: String, usage: Usage, atMillis: Long): Double {
        val factor = if (isPeakBeijing(atMillis)) 1.0 else 0.5
        val isPro = model.contains("pro")
        val inCachedPrice = if (isPro) proIn else flashInCached
        val inPrice = if (isPro) proIn else flashIn
        val outPrice = if (isPro) proOut else flashOut
        val uncached = (usage.promptTokens - usage.cachedTokens).coerceAtLeast(0)
        return (
            usage.cachedTokens * inCachedPrice +
                uncached * inPrice +
                usage.completionTokens * outPrice
            ) / 1_000_000.0 * factor
    }
}

/** 账户余额。 */
data class Balance(val isAvailable: Boolean, val totalCny: String?, val totalUsd: String?)

class ApiException(val code: Int, hint: String) : RuntimeException(hint)

/** 流式响应的事件回调（均在调用线程，即后台线程触发）。 */
interface StreamListener {
    fun onReasoningDelta(text: String)
    fun onContentDelta(text: String)
    fun onToolEvent(line: String)
    fun onFinal(usage: Usage?, citations: List<Citation>, toolCallsJson: String)
    /** 流中途出错：已生成内容保留，hint 为中文提示。 */
    fun onStreamError(hint: String)
    fun onDone()
}

object DeepSeekApi {
    const val DEFAULT_BASE_URL = "https://api.deepseek.com"
    val FALLBACK_MODELS = listOf("deepseek-flash", "deepseek-v4-pro")
    const val DEFAULT_MODEL = "deepseek-flash"

    fun supportsImages(model: String): Boolean = model.contains("flash")

    /**
     * 安全读 JSON 字符串：DeepSeek 流式分片里不活跃的字段是显式 JSON null
     * （如思考阶段 content 为 null、回答阶段 reasoning_content 为 null），
     * 个别 Android 版本的 optString 会把它读成字面 "null" 并显示出来。
     * 先判 isNull，彻底杜绝 "null" 乱码。
     */
    private fun JSONObject.optStr(name: String): String =
        if (isNull(name)) "" else optString(name, "")

    // ---- 模型列表 / 余额 ----

    fun fetchModels(baseUrl: String, key: String): List<String>? {
        return try {
            val conn = openGet("$baseUrl/models", key)
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) return null
            val body = conn.inputStream.bufferedReader().readText()
            val data = JSONObject(body).optJSONArray("data") ?: return null
            val ids = mutableListOf<String>()
            for (i in 0 until data.length()) {
                val id = data.optJSONObject(i)?.optString("id").orEmpty()
                if (id.isNotEmpty()) ids.add(id)
            }
            if (ids.isEmpty()) null else ids.sortedWith(
                compareBy({ it != DEFAULT_MODEL }, { it })
            )
        } catch (_: Exception) {
            null
        }
    }

    fun fetchBalance(baseUrl: String, key: String): Balance? {
        return try {
            val conn = openGet("$baseUrl/user/balance", key)
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = conn.inputStream.bufferedReader().readText()
            val root = JSONObject(body)
            val infos = root.optJSONArray("balance_infos")
            var cny: String? = null
            var usd: String? = null
            if (infos != null) {
                for (i in 0 until infos.length()) {
                    val o = infos.getJSONObject(i)
                    when (o.optString("currency")) {
                        "CNY" -> cny = o.optString("total_balance")
                        "USD" -> usd = o.optString("total_balance")
                    }
                }
            }
            Balance(root.optBoolean("is_available", true), cny, usd)
        } catch (_: Exception) {
            null
        }
    }

    private fun openGet(url: String, key: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("Authorization", "Bearer $key")
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        return conn
    }

    // ---- 标题生成（轻量非流式） ----

    fun generateTitle(baseUrl: String, key: String, firstUserText: String): String? {
        return try {
            val conn = URL("$baseUrl/v1/chat/completions").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            val body = JSONObject().apply {
                put("model", DEFAULT_MODEL)
                put("stream", false)
                put("thinking", JSONObject().put("type", "disabled"))
                put("max_tokens", 32)
                val arr = JSONArray()
                arr.put(
                    JSONObject().put("role", "system").put(
                        "content",
                        "你是一个对话标题生成器。根据用户的第一条消息，生成一个不超过10个字的对话标题。只输出标题本身，不要标点、引号或解释。"
                    )
                )
                arr.put(
                    JSONObject().put("role", "user")
                        .put("content", firstUserText.take(500))
                )
                put("messages", arr)
            }
            OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body.toString()) }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val resp = JSONObject(conn.inputStream.bufferedReader().readText())
            val title = resp.optJSONArray("choices")
                ?.optJSONObject(0)?.optJSONObject("message")
                ?.optString("content").orEmpty()
                .trim().trim('"', '\'', '“', '”', '《', '》', ' ', '\n')
            if (title.isEmpty() || title.length > 12) null else title
        } catch (_: Exception) {
            null
        }
    }

    // ---- 非流式单次调用（转生压缩、记忆提取用；thinking 关闭） ----

    data class OnceResult(val content: String?, val usage: Usage?)

    /**
     * 非流式 chat completions 调用一次，返回正文与用量；失败返回 null。
     * 注意：这是一次计费的模型调用，调用方应节流并向用户说明。
     */
    fun chatCompletionOnce(
        baseUrl: String,
        key: String,
        model: String,
        messages: JSONArray,
        maxTokens: Int,
        prices: PriceTable,
        timeoutMs: Int = 60_000,
        onConnection: ((HttpURLConnection) -> Unit)? = null
    ): OnceResult? {
        return try {
            val conn = URL("$baseUrl/v1/chat/completions").openConnection() as HttpURLConnection
            onConnection?.invoke(conn)
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = timeoutMs
            val body = JSONObject().apply {
                put("model", model)
                put("stream", false)
                put("thinking", JSONObject().put("type", "disabled"))
                put("max_tokens", maxTokens)
                put("messages", messages)
            }
            OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body.toString()) }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val resp = JSONObject(conn.inputStream.bufferedReader().readText())
            val content = resp.optJSONArray("choices")
                ?.optJSONObject(0)?.optJSONObject("message")
                ?.optString("content")
            val usage = parseUsage(resp, model, prices)
            OnceResult(content, usage)
        } catch (_: Exception) {
            null
        }
    }

    // ---- 流式聊天 ----

    fun chatStream(
        baseUrl: String,
        key: String,
        model: String,
        history: List<ChatMessage>,
        systemPrompt: String,
        thinking: Boolean,
        reasoningEffort: String,
        webSearch: Boolean,
        prices: PriceTable,
        isStopped: () -> Boolean,
        onConnection: ((HttpURLConnection) -> Unit)? = null,
        listener: StreamListener
    ) {
        val conn = URL("$baseUrl/v1/chat/completions").openConnection() as HttpURLConnection
        onConnection?.invoke(conn)
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer $key")
        conn.setRequestProperty("Accept", "text/event-stream")
        conn.doOutput = true
        conn.connectTimeout = 30_000
        conn.readTimeout = 120_000

        val body = JSONObject().apply {
            put("model", model)
            put("stream", true)
            put(
                "thinking",
                JSONObject().put("type", if (thinking) "enabled" else "disabled")
            )
            if (thinking) put("reasoning_effort", reasoningEffort)
            if (webSearch) {
                val tools = JSONArray()
                tools.put(JSONObject().put("type", "deepseek_web_search"))
                tools.put(JSONObject().put("type", "deepseek_read_url"))
                put("tools", tools)
            }
            put("messages", buildMessages(history, systemPrompt, webSearch))
        }
        OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body.toString()) }

        val code = conn.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            val err = try {
                conn.errorStream?.bufferedReader()?.readText().orEmpty()
            } catch (_: Exception) {
                ""
            }
            throw ApiException(code, friendlyHttpError(code, err))
        }

        val reader = BufferedReader(InputStreamReader(conn.inputStream, "UTF-8"))
        var usage: Usage? = null
        var citations: List<Citation> = emptyList()
        var toolCallsJson = ""
        var sawError = false
        try {
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                if (isStopped()) break
                val l = line!!.trim()
                if (!l.startsWith("data:")) continue
                val data = l.removePrefix("data:").trim()
                if (data == "[DONE]") break
                try {
                    val j = JSONObject(data)
                    if (j.has("error")) {
                        val errObj = j.optJSONObject("error")
                        val msg = errObj?.optString("message").orEmpty()
                        sawError = true
                        listener.onStreamError(friendlyStreamError(msg))
                        break
                    }
                    val choice = j.optJSONArray("choices")?.optJSONObject(0) ?: continue
                    val delta = choice.optJSONObject("delta")
                    if (delta != null) {
                        val rc = delta.optStr("reasoning_content")
                        if (rc.isNotEmpty()) listener.onReasoningDelta(rc)
                        val c = delta.optStr("content")
                        if (c.isNotEmpty()) listener.onContentDelta(c)
                        // 引用与工具调用只在带 finish_reason 的最后 chunk 的 delta 里。
                        val ann = delta.optJSONArray("annotations")
                        if (ann != null) citations = parseCitations(ann)
                        if (!delta.isNull("server_tool_calls")) {
                            toolCallsJson = delta.opt("server_tool_calls").toString()
                        }
                    }
                    val event = choice.optJSONObject("server_tool_event")
                    if (event != null) {
                        val line2 = formatToolEvent(event)
                        if (line2 != null) listener.onToolEvent(line2)
                    }
                    if (j.has("usage")) {
                        usage = parseUsage(j, model, prices)
                    }
                } catch (_: Exception) {
                    // 跳过无法解析的分片
                }
            }
        } finally {
            try {
                reader.close()
            } catch (_: Exception) {
            }
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
        }
        if (!sawError) {
            listener.onFinal(usage, citations, toolCallsJson)
        }
        listener.onDone()
    }

    /** 把本地消息转成 API 的 messages 数组。 */
    fun buildMessages(
        history: List<ChatMessage>,
        systemPrompt: String,
        webSearch: Boolean
    ): JSONArray {
        val arr = JSONArray()
        if (systemPrompt.isNotBlank()) {
            arr.put(JSONObject().put("role", "system").put("content", systemPrompt))
        }
        for (m in history) {
            val o = JSONObject().put("role", m.role)
            when (m.role) {
                "user" -> {
                    if (m.imagePaths.isNotEmpty()) {
                        val blocks = JSONArray()
                        if (m.content.isNotEmpty()) {
                            blocks.put(
                                JSONObject().put("type", "text")
                                    .put("text", m.content)
                            )
                        }
                        for (path in m.imagePaths) {
                            val dataUrl = imageFileToDataUrl(path) ?: continue
                            blocks.put(
                                JSONObject().put("type", "image_url")
                                    .put(
                                        "image_url",
                                        JSONObject().put("url", dataUrl)
                                            .put("detail", "auto")
                                    )
                            )
                        }
                        o.put("content", blocks)
                    } else {
                        o.put("content", m.content)
                    }
                }
                "assistant" -> {
                    o.put("content", m.content)
                    if (m.toolCallsJson.isNotBlank()) {
                        try {
                            o.put("server_tool_calls", JSONObject(m.toolCallsJson))
                        } catch (_: Exception) {
                            try {
                                o.put("server_tool_calls", JSONArray(m.toolCallsJson))
                            } catch (_: Exception) {
                            }
                        }
                    }
                    // 带工具的请求必须原样回传 reasoning_content，否则 400。
                    if (webSearch && m.reasoning.isNotBlank()) {
                        o.put("reasoning_content", m.reasoning)
                    }
                }
                else -> o.put("content", m.content)
            }
            arr.put(o)
        }
        return arr
    }

    private fun imageFileToDataUrl(path: String): String? {
        return try {
            val f = File(path)
            if (!f.exists() || f.length() > 32L * 1024 * 1024) return null
            val bytes = f.readBytes()
            "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseCitations(ann: JSONArray): List<Citation> {
        val out = mutableListOf<Citation>()
        for (i in 0 until ann.length()) {
            val item = ann.optJSONObject(i) ?: continue
            if (item.optStr("type") != "url_citation") continue
            val uc = item.optJSONObject("url_citation") ?: continue
            val url = uc.optStr("url")
            val title = uc.optStr("title").ifEmpty { url }
            if (url.isNotEmpty()) out.add(Citation(title, url))
        }
        return out
    }

    /**
     * 服务端工具事件 → 界面状态行。字段形状按官方文档的描述解析，
     * action/sources/page 的内部结构未完全验证，均做防御性读取。
     */
    private fun formatToolEvent(event: JSONObject): String? {
        return when (event.optStr("type")) {
            "step_reasoning_done" -> null // 思考过程已有专门展示，不重复
            "call_started" -> {
                val action = event.optJSONObject("action")
                val kind = action?.optStr("type").orEmpty()
                val query = action?.optStr("query").orEmpty()
                val url = action?.optStr("url").orEmpty()
                when {
                    query.isNotEmpty() -> "🔍 正在搜索：$query"
                    url.isNotEmpty() -> "🌐 正在打开网页：$url"
                    kind == "web_search" -> "🔍 正在搜索…"
                    kind == "read_url" -> "🌐 正在打开网页…"
                    else -> "🔍 正在使用联网工具…"
                }
            }
            "call_completed" -> {
                val status = event.optStr("status")
                if (status.isNotEmpty() && status != "success" && status != "completed") {
                    val err = event.optStr("error")
                    return "⚠️ 联网工具失败：${err.ifEmpty { status }}"
                }
                val sources = event.optJSONArray("sources")
                if (sources != null && sources.length() > 0) {
                    return "🔍 搜索完成，共 ${sources.length()} 个来源"
                }
                val page = event.optJSONObject("page")
                val pageTitle = page?.optStr("title").orEmpty()
                if (pageTitle.isNotEmpty()) return "🌐 已打开网页：$pageTitle"
                val url = event.optStr("url")
                if (url.isNotEmpty()) return "🌐 已打开网页：$url"
                "🔍 搜索完成"
            }
            else -> null
        }
    }

    /** 同时兼容 OpenAI 风格与 Messages 风格的 usage。 */
    fun parseUsage(chunk: JSONObject, model: String, prices: PriceTable): Usage? {
        val u = chunk.optJSONObject("usage") ?: return null
        var prompt = u.optInt("prompt_tokens", -1)
        var completion = u.optInt("completion_tokens", -1)
        var cached = u.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens", 0) ?: 0
        var reasoning = u.optJSONObject("completion_tokens_details")
            ?.optInt("reasoning_tokens", 0) ?: 0
        if (prompt < 0) {
            prompt = u.optInt("input_tokens", 0)
            completion = u.optInt("output_tokens", 0)
            cached = u.optInt("cache_read_input_tokens", 0)
            reasoning = u.optJSONObject("output_tokens_details")
                ?.optInt("thinking_tokens", 0) ?: 0
        }
        val base = Usage(prompt, completion, cached, reasoning)
        return base.copy(costCny = prices.estimateCost(model, base, System.currentTimeMillis()))
    }

    fun friendlyHttpError(code: Int, body: String): String {
        val detail = try {
            JSONObject(body).optJSONObject("error")?.optStr("message").orEmpty()
        } catch (_: Exception) {
            ""
        }
        val hint = when (code) {
            401 -> "Key 无效或未授权，请检查设置里的 API Key"
            402 -> "账户余额不足，请充值"
            429 -> "请求过于频繁或触发限流，稍后再试"
            400 -> "请求参数有误（${detail.ifEmpty { "请检查模型或图片设置" }}）"
            404 -> "接口地址或模型不存在，请检查 Base URL 与模型"
            500, 502, 503 -> "服务端暂时异常，稍后再试"
            else -> "请求失败（HTTP $code）"
        }
        return if (detail.isNotEmpty() && code != 400) "$hint\n$detail" else hint
    }

    private fun friendlyStreamError(message: String): String {
        val lower = message.lowercase()
        return when {
            lower.contains("insufficient balance") || lower.contains("402") -> "账户余额不足，请充值"
            lower.contains("invalid") && lower.contains("key") -> "Key 无效或未授权，请检查设置里的 API Key"
            lower.contains("rate limit") || lower.contains("429") -> "请求过于频繁或触发限流，稍后再试"
            message.isNotEmpty() -> "生成中断：$message"
            else -> "生成中断，请重试"
        }
    }

    /** SharedPreferences 里的累计用量统计。 */
    fun addTotals(prefs: SharedPreferences, usage: Usage) {
        prefs.edit()
            .putInt("total_prompt", prefs.getInt("total_prompt", 0) + usage.promptTokens)
            .putInt("total_completion", prefs.getInt("total_completion", 0) + usage.completionTokens)
            .putString(
                "total_cost",
                ((prefs.getString("total_cost", "0")?.toDoubleOrNull() ?: 0.0)
                    + usage.costCny).toString()
            )
            .apply()
    }
}
