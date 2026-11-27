package com.kristian.deepchatai

import org.json.JSONObject
import kotlin.math.max

/**
 * 长期记忆（全局跨会话，与单个会话的转生摘要是两回事）。
 *
 * 设计参考 DeepSleep 的 memory 思路（本地实现，不依赖任何向量服务）：
 * 提取交给模型，落库、去重、打分、淘汰都在本地做；中文按 2-gram、英文按词
 * 做集合，用 Jaccard 风格的重合度算相似度。
 */
object MemoryStore {

    const val MAX_ITEMS = 150
    const val MERGE_AT = 0.72
    const val DEFAULT_BUDGET_CHARS = 2000
    const val DEFAULT_MAX_ITEMS = 8
    val KINDS = listOf("profile", "preference", "project", "fact", "todo")

    fun kindLabel(kind: String): String = when (kind) {
        "profile" -> "用户画像"
        "preference" -> "偏好"
        "project" -> "项目"
        "todo" -> "待办"
        else -> "事实"
    }

    /** 中文取 2-gram，英文取词，混在一个集合里。 */
    fun grams(s: String): Set<String> {
        val out = mutableSetOf<String>()
        val t = s.lowercase()
        val wordRe = Regex("[a-z0-9_\\-.]{2,}")
        for (m in wordRe.findAll(t)) out.add("w:" + m.value)
        val cjk = t.replace(Regex("[^\\u4e00-\\u9fa5]"), "")
        for (j in 0 until cjk.length - 1) out.add("c:" + cjk.substring(j, j + 2))
        return out
    }

    /** Jaccard 风格重合度：命中数 / 较长一方的集合大小。 */
    fun similarity(a: String, b: String): Double {
        val ga = grams(a)
        val gb = grams(b)
        if (ga.isEmpty() || gb.isEmpty()) {
            return if (a.trim() == b.trim()) 1.0 else 0.0
        }
        var hit = 0
        for (g in ga) if (gb.contains(g)) hit++
        return hit.toDouble() / max(ga.size, gb.size)
    }

    private fun relevanceOf(item: MemoryItem, queryGrams: Set<String>): Double {
        if (queryGrams.isEmpty()) return 0.0
        val g = grams(item.text)
        if (g.isEmpty()) return 0.0
        var hit = 0
        for (k in g) if (queryGrams.contains(k)) hit++
        return hit.toDouble() / g.size
    }

    private fun kindBonus(kind: String): Double = when (kind) {
        "preference" -> 0.32
        "profile" -> 0.28
        "project" -> 0.18
        "todo" -> 0.12
        else -> 0.0
    }

    /** 综合分 = 相关度×2 + 新鲜度×0.45 + 类型权重 + 命中微调。 */
    fun scoreOf(item: MemoryItem, queryGrams: Set<String>): Double {
        val rel = relevanceOf(item, queryGrams)
        val ageDays = (System.currentTimeMillis() - item.updatedAt) / 86_400_000.0
        val recency = max(0.0, 1.0 - ageDays / 90.0)
        val used = minOf(item.hits, 20) * 0.01
        return rel * 2 + recency * 0.45 + kindBonus(item.kind) + used
    }

    private fun isAlwaysKind(kind: String): Boolean =
        kind == "preference" || kind == "profile"

    private fun findSimilar(db: ChatDbHelper, text: String): MemoryItem? {
        var best: MemoryItem? = null
        var bestSim = 0.0
        for (item in db.listMemoryItems()) {
            val s = similarity(item.text, text)
            if (s > bestSim) {
                bestSim = s
                best = item
            }
        }
        return if (bestSim >= MERGE_AT) best else null
    }

    /**
     * 把模型抽出的记忆并入库。返回 (新增数, 合并数)。
     * 相似度 ≥0.72 时合并：新说法更长就替换旧文本，并刷新时间与命中数。
     */
    fun ingest(db: ChatDbHelper, list: List<Pair<String, String>>): Pair<Int, Int> {
        var added = 0
        var merged = 0
        for ((kindRaw, textRaw) in list) {
            val text = textRaw.trim().replace(Regex("\\s+"), " ")
            if (text.length < 4 || text.length > 300) continue
            val kind = if (KINDS.contains(kindRaw)) kindRaw else "fact"
            val dup = findSimilar(db, text)
            if (dup != null) {
                if (text.length > dup.text.length) dup.text = text
                dup.updatedAt = System.currentTimeMillis()
                dup.hits += 1
                dup.score = scoreOf(dup, emptySet())
                db.updateMemoryItem(dup)
                merged++
            } else {
                val item = MemoryItem(
                    kind = kind, text = text,
                    score = scoreOf(
                        MemoryItem(kind = kind, text = text), emptySet()
                    )
                )
                db.insertMemoryItem(item)
                added++
            }
        }
        trim(db)
        return added to merged
    }

    /** 超过上限时按综合分淘汰低分条目。 */
    private fun trim(db: ChatDbHelper) {
        val items = db.listMemoryItems()
        if (items.size <= MAX_ITEMS) return
        val sorted = items.sortedByDescending { scoreOf(it, emptySet()) }
        for (item in sorted.drop(MAX_ITEMS)) db.deleteMemoryItem(item.id)
    }

    /**
     * 按当前问题挑记忆，拼成可塞进 system 的文本块。
     * 三道闸：画像/偏好最多带 4 条（与问题无关也带）；其余必须有实际相关度；
     * 总字符预算（默认 2000 字）是硬上限，单条截到 120 字。
     * 返回 (文本块, 注入条数)；无可注入时返回 ("", 0)。
     * 注入的条目命中数 +1（延迟体现在下次打分里）。
     */
    fun promptBlock(
        db: ChatDbHelper,
        query: String,
        maxItems: Int = DEFAULT_MAX_ITEMS,
        maxChars: Int = DEFAULT_BUDGET_CHARS
    ): Pair<String, Int> {
        val items = db.listMemoryItems()
        if (items.isEmpty()) return "" to 0
        val qg = grams(query)
        val scored = items.map { it to scoreOf(it, qg) }
            .sortedByDescending { it.second }
        val picked = mutableListOf<MemoryItem>()
        val seen = mutableSetOf<Long>()
        // 1) 画像/偏好永远带上（本身有上限）
        for ((item, _) in scored) {
            if (picked.size >= 4) break
            if (!isAlwaysKind(item.kind)) continue
            picked.add(item)
            seen.add(item.id)
        }
        // 2) 其余按相关度补，且必须有实际相关度
        for ((item, _) in scored) {
            if (picked.size >= maxItems) break
            if (seen.contains(item.id)) continue
            if (relevanceOf(item, qg) <= 0) continue
            picked.add(item)
            seen.add(item.id)
        }
        // 3) 按字符预算收口
        val header = "以下是关于这位用户的长期记忆，请在合适的时候自然运用，不要生硬复述：\n"
        val lines = mutableListOf<String>()
        var used = header.length
        for (item in picked) {
            var text = item.text
            if (text.length > 120) text = text.substring(0, 118) + "…"
            val line = "- [${kindLabel(item.kind)}] $text"
            if (used + line.length + 1 > maxChars) break
            lines.add(line)
            used += line.length + 1
        }
        if (lines.isEmpty()) return "" to 0
        // 命中计数 +1
        for (i in 0 until lines.size) {
            val item = picked[i]
            item.hits += 1
            item.score = scoreOf(item, qg)
            db.updateMemoryItem(item)
        }
        return (header + lines.joinToString("\n")) to lines.size
    }

    // ---- 模型提取 ----

    val EXTRACT_SYSTEM_PROMPT = listOf(
        "你是长期记忆提取器。从用户给你的对话里抽出「值得跨对话长期记住」的信息。",
        "",
        "只记这几类：",
        "- profile：用户的身份、角色、技术栈、所在领域",
        "- preference：用户明确表达过的长期偏好或硬性要求（例如「不要客套话」）",
        "- project：正在做的项目、它的状态和关键决策",
        "- fact：已经确认的事实性结论或约定",
        "- todo：用户交代过但还没做完的事",
        "",
        "不要记：寒暄、一次性的提问、已经完成的琐碎步骤、模型的客套话、",
        "以及任何离开这段对话就没有意义的内容。",
        "",
        "只输出一个 JSON 对象，不要代码围栏、不要任何解释文字，格式严格如下：",
        "{\"memories\":[{\"kind\":\"project\",\"text\":\"...\"}]}",
        "",
        "text 用第三人称陈述、一句话说清、不超过 60 字。",
        "如果确实没有值得长期记住的内容，返回空数组。"
    ).joinToString("\n")

    /** 从可能带围栏、带前后废话的文本里把 JSON 抠出来；失败时按行降级抽取。 */
    fun parseMemoriesLoose(text: String): List<Pair<String, String>> {
        var s = text.trim()
            .replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("```\\s*$"), "").trim()
        val a = s.indexOf('{')
        val b = s.lastIndexOf('}')
        if (a >= 0 && b > a) {
            try {
                val obj = JSONObject(s.substring(a, b + 1))
                val arr = obj.optJSONArray("memories")
                if (arr != null) {
                    val out = mutableListOf<Pair<String, String>>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        out.add(o.optString("kind") to o.optString("text"))
                    }
                    return out
                }
            } catch (_: Exception) {
            }
        }
        // 降级：按行抽 "- xxx" 当记忆，总比什么都没有强
        return s.split("\n")
            .map { it.replace(Regex("^\\s*[-*·\\d.]+\\s*"), "").trim() }
            .filter { it.length in 6..120 }
            .take(10)
            .map { "fact" to it }
    }

    /** 把对话摊平成纯文本（超长时保留开头 30% + 结尾 70%）。 */
    fun transcriptOf(messages: List<ChatMessage>, maxChars: Int = 14_000): String {
        val parts = mutableListOf<String>()
        for (m in messages) {
            val text = m.content.trim()
            if (text.isEmpty()) continue
            parts.add((if (m.role == "user") "用户" else "助手") + "：" + text)
        }
        val s = parts.joinToString("\n\n")
        if (s.length <= maxChars) return s
        val head = (maxChars * 0.3).toInt()
        val tail = maxChars - head
        return s.substring(0, head) + "\n\n……（中间省略）……\n\n" + s.substring(s.length - tail)
    }
}
