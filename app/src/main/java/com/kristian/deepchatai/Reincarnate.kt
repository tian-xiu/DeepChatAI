package com.kristian.deepchatai

import org.json.JSONArray
import org.json.JSONObject

/**
 * 对话转生压缩：稳定摘要原样沿用，最近 30 轮压成独立的滚动上下文。
 * 设计参考 DeepSleep 的 reincarnate 思路（本地重新实现）：
 * 转生后新建会话携带 memory + recentContext，原会话原样保留，绝不删除。
 */
object Reincarnate {

    const val RECENT_TURNS = 30
    const val OLDER_MAX_CHARS = 7000
    const val RECENT_MAX_CHARS = 12_000
    const val LONG_MEMORY_MAX = 900
    const val RECENT_CONTEXT_MAX = 5000

    data class Result(
        val longMemory: String,
        val recentContext: String,
        val turns: Int,
        val inputChars: Int,
        val usage: Usage?
    )

    private val COMPRESS_SYSTEM_PROMPT = listOf(
        "你是对话上下文压缩器。输出一个 JSON 对象，字段为 longMemory 和 recentContext。",
        "longMemory 是稳定摘要：首次转生时从较早对话和近期对话中提取长期有效目标、",
        "用户偏好、关键事实与未完成事项，最多 900 个中文字；已有稳定摘要时，",
        "longMemory 必须留空，调用方会原样沿用旧摘要。",
        "recentContext 是最近 30 轮对话的滚动上下文，用连贯的小作文写，不要写成流水账。",
        "尽量保留最新进展、结论、关键数字、文件名、路径、代码决定和下一步；",
        "旧的滚动上下文只用于补足这 30 轮窗口之前仍然相关的背景。",
        "recentContext 目标 2000–4500 个中文字，最多 5000 字；源对话较短时不要凑字。",
        "删除寒暄、重复、已推翻的尝试和思考过程。不要编造原文没有的信息。",
        "只输出严格 JSON，不要代码围栏或解释文字。"
    ).joinToString("\n")

    /** 超长时保留开头 30% + 结尾 70%，中间插省略标记。 */
    fun clampText(s: String, max: Int): String {
        if (s.length <= max) return s
        val head = (max * 0.3).toInt()
        val tail = max - head
        return s.substring(0, head) + "\n\n……（中间部分过长，已省略）……\n\n" + s.substring(s.length - tail)
    }

    private fun messageText(m: ChatMessage): String {
        var text = m.content.trim()
        if (m.imagePaths.isNotEmpty()) {
            text += (if (text.isNotEmpty()) "\n" else "") + "（附了 ${m.imagePaths.size} 张图片）"
        }
        return text
    }

    /** 按“用户消息起一轮”把对话分成若干轮（每轮 = 一条用户消息 + 其后的助手回复）。 */
    fun turnGroups(messages: List<ChatMessage>): List<List<String>> {
        val groups = mutableListOf<MutableList<String>>()
        var current: MutableList<String>? = null
        for (m in messages) {
            if (m.role != "user" && m.role != "assistant") continue
            val text = messageText(m)
            if (text.isEmpty()) continue
            if (m.role == "user") {
                current = mutableListOf()
                groups.add(current)
            }
            if (current == null) {
                current = mutableListOf()
                groups.add(current)
            }
            current.add((if (m.role == "user") "用户：" else "助手：") + text)
        }
        return groups
    }

    private fun formatGroups(groups: List<List<String>>, maxChars: Int): String {
        val s = groups.joinToString("\n\n") { it.joinToString("\n") }
        return clampText(s, maxChars)
    }

    /**
     * 调一次模型压缩对话。返回 null 表示失败（网络/解析/空结果）。
     * @param stableSummary 已有稳定摘要（为空表示首次转生，需模型生成）
     * @param previousRecent 上次的滚动上下文（对话不足 30 轮时作为背景补足）
     */
    fun compress(
        baseUrl: String,
        key: String,
        model: String,
        prices: PriceTable,
        messages: List<ChatMessage>,
        stableSummary: String,
        previousRecent: String,
        onConnection: ((java.net.HttpURLConnection) -> Unit)? = null
    ): Result? {
        val groups = turnGroups(messages)
        if (groups.isEmpty()) return null
        val split = maxOf(0, groups.size - RECENT_TURNS)
        val older = formatGroups(groups.subList(0, split), OLDER_MAX_CHARS)
        val recent = formatGroups(groups.subList(split, groups.size), RECENT_MAX_CHARS)

        val promptParts = mutableListOf<String>()
        if (stableSummary.isNotBlank()) {
            promptParts.add("[已有稳定摘要：请勿改写，调用方会原样带到新对话]\n" + stableSummary.take(1000))
        } else if (older.isNotBlank()) {
            promptParts.add("[较早对话：仅首次生成稳定摘要时使用]\n" + older)
        }
        if (groups.size < RECENT_TURNS && previousRecent.isNotBlank()) {
            promptParts.add(
                "[上次的滚动上下文：作为早于当前窗口的背景，仍相关的部分才保留]\n" +
                    previousRecent.take(3500)
            )
        }
        promptParts.add("[当前最近 ${minOf(RECENT_TURNS, groups.size)} 轮对话]\n" + recent)
        val userContent = promptParts.joinToString("\n\n")

        val msgs = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", COMPRESS_SYSTEM_PROMPT))
            put(JSONObject().put("role", "user").put("content", userContent))
        }
        val once = DeepSeekApi.chatCompletionOnce(
            baseUrl, key, model, msgs, maxTokens = 5000, prices = prices,
            onConnection = onConnection
        ) ?: return null
        val raw = once.content?.trim().orEmpty()
        if (raw.isEmpty()) return null

        // 抠出 JSON（去围栏、取首个 {...}）；解析失败时把全文当 recentContext 降级处理。
        val body = raw
            .replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("```\\s*$"), "").trim()
        var recentOut = ""
        var longOut = ""
        val a = body.indexOf('{')
        val b = body.lastIndexOf('}')
        if (a >= 0 && b > a) {
            try {
                val data = JSONObject(body.substring(a, b + 1))
                recentOut = data.optString("recentContext").trim()
                longOut = data.optString("longMemory").trim()
            } catch (_: Exception) {
            }
        }
        if (recentOut.isEmpty()) recentOut = body
        recentOut = recentOut.take(RECENT_CONTEXT_MAX)
        if (recentOut.isEmpty()) return null
        val longMemory = when {
            stableSummary.isNotBlank() -> stableSummary
            longOut.isNotBlank() -> longOut.take(LONG_MEMORY_MAX)
            else -> recentOut.take(LONG_MEMORY_MAX)
        }
        return Result(
            longMemory = longMemory,
            recentContext = recentOut,
            turns = groups.size,
            inputChars = userContent.length,
            usage = once.usage
        )
    }
}
