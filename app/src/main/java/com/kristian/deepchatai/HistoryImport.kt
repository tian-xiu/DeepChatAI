package com.kristian.deepchatai

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipFile

/**
 * 官方历史记录导入（DeepSeek 网页端导出 zip，export_format_version 3）。
 *
 * 只读 zip、不改原文件；user.json 完全不碰（不读取、不存储、不展示）。
 * 每个会话按 current_message_id 沿 parent 链回溯，只导入当前分支；
 * 分支外的废弃重新生成不导入。导入不联网、不消耗 Token。
 *
 * 核查过的真实导出结构（2026-11-26，deepseek_data-2026-11-25.zip，927 会话）：
 * - FILE 条目与附件的对应关系以 export_path 为准（id 并不可靠，样本里只有
 *   137/562 的 id 能直接对应附件文件名；export_path 492/493 存在，1 个缺失）。
 * - 非图片 FILE 的 export_path 为空，zip 里只有图片附件。
 * - THINK 只出现在 ASSISTANT 消息里（样本 2202/2202）。
 * - TOOL_SEARCH.results[] 含 url / title / snippet / published_at / site_icon / site_name。
 * - 时间戳是 ISO 8601 字符串，如 2026-08-31T09:43:47.434Z。
 */
object HistoryImport {

    data class ImportResult(
        val total: Int,
        val imported: Int,
        val skipped: Int,
        val failed: Int,
        val importedMessages: Int,
        val importedImages: Int,
        /** 本次导入的会话里 updated_at 最新的那个本地 id（导入后一键打开用）。 */
        val newestImportedConvId: Long = -1
    )

    class ImportFormatException(message: String) : Exception(message)

    /**
     * 在后台线程调用。onProgress(done, total) 在后台线程触发，调用方自行切回主线程。
     * @throws ImportFormatException zip 损坏或格式版本不是 3。
     */
    fun importZip(
        context: Context,
        db: ChatDbHelper,
        uri: Uri,
        onProgress: (done: Int, total: Int) -> Unit
    ): ImportResult {
        val tmp = File(context.cacheDir, "import_history_tmp.zip")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(8192)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) out.write(buf, 0, n)
                }
            } ?: throw ImportFormatException("无法读取所选文件")

            val zf = try {
                ZipFile(tmp)
            } catch (e: Exception) {
                throw ImportFormatException("zip 文件损坏或不是有效的 zip：${e.message}")
            }
            zf.use { zip ->
                // 校验 manifest（user.json 完全不碰）
                val manifestEntry = zip.getEntry("manifest.json")
                    ?: throw ImportFormatException("zip 里没有 manifest.json，不是 DeepSeek 导出文件")
                val manifest = JSONObject(zip.getInputStream(manifestEntry).bufferedReader().readText())
                val version = manifest.optInt("export_format_version", -1)
                if (version != 3) {
                    throw ImportFormatException("导出格式版本是 $version，本 App 只支持版本 3")
                }
                val sessionEntries = zip.entries().toList()
                    .filter { it.name.startsWith("chat_sessions/") && it.name.endsWith(".json") }
                    .sortedBy { it.name }
                var imported = 0
                var skipped = 0
                var failed = 0
                var importedMessages = 0
                var importedImages = 0
                var newestImportedConvId = -1L
                var newestUpdated = -1L
                for ((index, entry) in sessionEntries.withIndex()) {
                    try {
                        val json = JSONObject(zip.getInputStream(entry).bufferedReader().readText())
                        val sessionId = json.optString("id")
                        if (sessionId.isBlank()) {
                            failed++
                        } else if (db.getConversationBySourceId(sessionId) != null) {
                            skipped++
                        } else {
                            val counts = importSession(context, db, zip, json)
                            imported++
                            importedMessages += counts.first
                            importedImages += counts.second
                            val upd = parseIsoMillis(json.optString("updated_at"))
                            if (counts.third > 0 && upd > newestUpdated) {
                                newestUpdated = upd
                                newestImportedConvId = counts.third
                            }
                        }
                    } catch (_: Exception) {
                        failed++
                    }
                    onProgress(index + 1, sessionEntries.size)
                }
                return ImportResult(
                    total = sessionEntries.size,
                    imported = imported,
                    skipped = skipped,
                    failed = failed,
                    importedMessages = importedMessages,
                    importedImages = importedImages,
                    newestImportedConvId = newestImportedConvId
                )
            }
        } finally {
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 导入一个会话。返回 (导入消息数, 导入图片数, 新会话本地 id)。
     * 整个会话在一个事务里写：失败则回滚，不留半截会话。
     */
    private fun importSession(
        context: Context,
        db: ChatDbHelper,
        zip: ZipFile,
        session: JSONObject
    ): Triple<Int, Int, Long> {
        val sessionId = session.optString("id")
        val rawMessages = session.optJSONArray("messages") ?: return Triple(0, 0, -1)
        val byId = HashMap<String, JSONObject>()
        for (i in 0 until rawMessages.length()) {
            val m = rawMessages.optJSONObject(i) ?: continue
            val id = m.optString("id")
            if (id.isNotEmpty()) byId[id] = m
        }
        // 沿 parent 链从当前分支末端回溯到根，再反转成时间顺序
        val chain = mutableListOf<JSONObject>()
        val visited = HashSet<String>()
        var curId: String? = session.optString("current_message_id").ifEmpty { null }
        var guard = 0
        while (curId != null && guard < 10_000) {
            guard++
            if (!visited.add(curId)) break // 环路保护
            val msg = byId[curId] ?: break
            chain.add(msg)
            val parent = msg.optString("parent_id")
            curId = if (parent.isEmpty()) null else parent
        }
        chain.reverse()

        val sessionCreated = parseIsoMillis(session.optString("inserted_at"))
        val sessionUpdated = parseIsoMillis(session.optString("updated_at"))
        val conv = Conversation(
            title = session.optString("title").ifEmpty { "导入对话" },
            createdAt = if (sessionCreated > 0) sessionCreated else System.currentTimeMillis(),
            updatedAt = if (sessionUpdated > 0) sessionUpdated else System.currentTimeMillis(),
            pinned = session.optBoolean("pinned", false),
            model = DeepSeekApi.DEFAULT_MODEL,
            thinking = true,
            reasoningEffort = "high",
            webSearch = false,
            systemPrompt = "",
            titleAuto = true,
            sourceId = sessionId
        )

        val writable = db.writableDatabase
        writable.beginTransaction()
        try {
            conv.id = db.createConversation(conv)
            var msgCount = 0
            var imgCount = 0
            for (msgJson in chain) {
                val role = when (msgJson.optString("role")) {
                    "USER" -> "user"
                    "ASSISTANT" -> "assistant"
                    else -> continue
                }
                val built = buildMessage(context, zip, msgJson, role, conv.id, sessionCreated)
                    ?: continue
                db.insertMessage(built.first)
                msgCount++
                imgCount += built.second
            }
            writable.setTransactionSuccessful()
            return Triple(msgCount, imgCount, conv.id)
        } finally {
            writable.endTransaction()
        }
    }

    /**
     * 把导出里的一条消息转成本地 ChatMessage。
     * 返回 (消息, 导入图片数)，内容/思考/图片全空时返回 null（不插空消息）。
     * 搜索类 fragment 进 citations_json（展示用）与 toolEvents（状态行）；
     * 不写 tool_calls_json，避免把自造结构当成服务端工具调用回传给 API。
     */
    private fun buildMessage(
        context: Context,
        zip: ZipFile,
        msgJson: JSONObject,
        role: String,
        convId: Long,
        sessionCreated: Long
    ): Pair<ChatMessage, Int>? {
        val contentSb = StringBuilder()
        val reasoningSb = StringBuilder()
        val imagePaths = mutableListOf<String>()
        val citations = mutableListOf<Citation>()
        val toolLines = mutableListOf<String>()
        var images = 0

        val fragments = msgJson.optJSONArray("fragments") ?: return null
        for (i in 0 until fragments.length()) {
            val f = fragments.optJSONObject(i) ?: continue
            when (f.optString("type")) {
                "REQUEST", "RESPONSE", "TEMPLATE_RESPONSE" -> {
                    val text = f.optString("content")
                    if (text.isNotEmpty()) {
                        if (contentSb.isNotEmpty()) contentSb.append("\n")
                        contentSb.append(text)
                    }
                }
                "THINK" -> {
                    val text = f.optString("content")
                    if (text.isNotEmpty()) {
                        if (reasoningSb.isNotEmpty()) reasoningSb.append("\n")
                        reasoningSb.append(text)
                    }
                }
                "CONTENT_RISK" -> {
                    val text = f.optString("content")
                    if (text.isNotEmpty()) {
                        if (contentSb.isNotEmpty()) contentSb.append("\n")
                        contentSb.append("[风控提示] $text")
                    }
                }
                "TOOL_SEARCH" -> {
                    val queries = f.optJSONArray("queries")
                    val qs = mutableListOf<String>()
                    if (queries != null) {
                        for (j in 0 until queries.length()) {
                            val q = queries.optString(j)
                            if (q.isNotEmpty()) qs.add(q)
                        }
                    }
                    val results = f.optJSONArray("results")
                    val n = results?.length() ?: 0
                    if (results != null) {
                        for (j in 0 until results.length()) {
                            val r = results.optJSONObject(j) ?: continue
                            val url = r.optString("url")
                            if (url.isNotEmpty()) {
                                citations.add(Citation(r.optString("title").ifEmpty { url }, url))
                            }
                        }
                    }
                    toolLines.add(
                        "🔍 搜索：${if (qs.isEmpty()) "…" else qs.joinToString("、")}（$n 个结果）"
                    )
                }
                "TOOL_OPEN" -> {
                    val title = f.optString("title")
                    val url = f.optString("url")
                    if (url.isNotEmpty()) {
                        citations.add(Citation(title.ifEmpty { url }, url))
                    }
                    toolLines.add("🌐 打开网页：${title.ifEmpty { url }}")
                }
                "TOOL_FIND" -> {
                    toolLines.add("🔍 页内查找：${f.optString("pattern")}")
                }
                "TOOL_IMAGE_SEARCH" -> {
                    val results = f.optJSONArray("results")
                    val n = results?.length() ?: 0
                    if (results != null) {
                        for (j in 0 until results.length()) {
                            val r = results.optJSONObject(j) ?: continue
                            val url = r.optString("url")
                            if (url.isNotEmpty()) {
                                citations.add(Citation(r.optString("title").ifEmpty { url }, url))
                            }
                        }
                    }
                    toolLines.add("🖼️ 图片搜索（$n 个结果）")
                }
                "READ_LINK" -> {
                    val results = f.optJSONArray("results")
                    val n = results?.length() ?: 0
                    if (results != null) {
                        for (j in 0 until results.length()) {
                            val r = results.optJSONObject(j) ?: continue
                            val url = r.optString("url")
                            if (url.isNotEmpty()) {
                                citations.add(Citation(r.optString("title").ifEmpty { url }, url))
                            }
                        }
                    }
                    toolLines.add("🔗 阅读链接（$n 个结果）")
                }
                "FILE" -> {
                    val files = f.optJSONArray("files")
                    if (files != null) {
                        for (j in 0 until files.length()) {
                            val fi = files.optJSONObject(j) ?: continue
                            val fileName = fi.optString("file_name").ifEmpty { "文件" }
                            if (fi.optBoolean("is_image", false)) {
                                val exportPath = fi.optString("export_path")
                                val dest = if (exportPath.isNotEmpty()) {
                                    copyImageFromZip(context, zip, exportPath)
                                } else null
                                if (dest != null) {
                                    imagePaths.add(dest)
                                    images++
                                } else {
                                    if (contentSb.isNotEmpty()) contentSb.append("\n")
                                    contentSb.append("[附件图片：$fileName（原文件缺失，未导入）]")
                                }
                            } else {
                                if (contentSb.isNotEmpty()) contentSb.append("\n")
                                contentSb.append("[附件：$fileName（导入时不支持该类型）]")
                            }
                        }
                    }
                }
                else -> {
                    // 未知 fragment 类型：忽略，不中断导入
                }
            }
        }

        val content = contentSb.toString().trim()
        val reasoning = reasoningSb.toString().trim()
        if (content.isEmpty() && reasoning.isEmpty() && imagePaths.isEmpty()) return null

        val createdAt = parseIsoMillis(msgJson.optString("inserted_at"))
        val msg = ChatMessage(
            convId = convId,
            role = role,
            content = content,
            reasoning = reasoning,
            imagePaths = imagePaths,
            citations = citations.distinctBy { it.url },
            toolEvents = toolLines.joinToString("\n"),
            createdAt = if (createdAt > 0) createdAt else sessionCreated
        )
        return msg to images
    }

    /** 从 zip 里把一张图片拷到应用私有 files/images 目录，返回绝对路径；失败返回 null。 */
    private fun copyImageFromZip(context: Context, zip: ZipFile, exportPath: String): String? {
        return try {
            val entry = zip.getEntry(exportPath) ?: return null
            val baseName = exportPath.substringAfterLast('/').ifEmpty { return null }
            val dir = File(context.filesDir, "images").apply { mkdirs() }
            val dest = File(dir, baseName)
            zip.getInputStream(entry).use { input ->
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(8192)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) out.write(buf, 0, n)
                }
            }
            dest.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    /** ISO 8601（如 2026-08-31T09:43:47.434Z）→ epoch millis；解析失败返回 -1。 */
    fun parseIsoMillis(s: String?): Long {
        if (s.isNullOrBlank()) return -1
        val utc = TimeZone.getTimeZone("UTC")
        val formats = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (pattern in formats) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US)
                fmt.timeZone = utc
                val d = fmt.parse(s) ?: continue
                return d.time
            } catch (_: Exception) {
            }
        }
        return -1
    }
}
