package com.kristian.deepchatai

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.BulletSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan

/**
 * 轻量 Markdown 渲染器（不引入第三方库），把 assistant 文本转成 Spanned。
 * 支持：标题（含 # 后无空格）、粗体、粗斜体、斜体、删除线、行内代码、
 * 围栏代码块（等宽+背景）、无序/有序列表、引用、分割线、超链接、
 * 图片（显示为可点开的 [图片：说明] 链接）、真表格（等宽对齐列、表头加粗、
 * 支持 :--- / ---: / :---: 对齐、超长单元格自动换行，按中文 2 格算宽度）。
 * 流式时整段重渲染即可，内容短时无明显卡顿。
 *
 * 表格是独立块（[Block.isTable]）：调用方把它包进 HorizontalScrollView，
 * 超宽表格可以横向滑动，普通文本仍正常换行。
 */
object Markdown {

    /** 渲染出的一块内容：普通文本块或表格块。 */
    data class Block(val spanned: Spanned, val isTable: Boolean)

    /** 渲染为一段 Spanned（旧接口，内部拼接各块）。 */
    fun render(text: String, codeBg: Int, quoteColor: Int, mutedColor: Int): Spanned {
        val out = SpannableStringBuilder()
        val blocks = renderBlocks(text, codeBg, quoteColor, mutedColor)
        for ((index, b) in blocks.withIndex()) {
            if (index > 0) out.append("\n\n")
            out.append(b.spanned)
        }
        return out
    }

    /** 分块渲染：普通文本一块、每个表格单独一块（可横向滑动）。 */
    fun renderBlocks(text: String, codeBg: Int, quoteColor: Int, mutedColor: Int): List<Block> {
        var sb = SpannableStringBuilder()
        val segments = mutableListOf<Block>()
        val lines = text.split("\n")
        var i = 0
        val para = StringBuilder()
        val quoteBuf = StringBuilder()
        var inCode = false
        var codeLang = ""
        val codeBuf = StringBuilder()
        val tableBuf = mutableListOf<String>()
        var inTable = false
        var tableSepSeen = false
        val tableAlign = mutableListOf<Int>() // 0 左 1 居中 2 右

        /** 当前文本段收尾成块（表格前调用；表格块单独成段）。 */
        fun closeTextSegment() {
            if (sb.isNotEmpty()) {
                segments.add(Block(sb, false))
                sb = SpannableStringBuilder()
            }
        }

        fun flushPara() {
            if (para.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("\n\n")
                appendInline(sb, para.toString().trim(), codeBg)
                para.clear()
            }
        }

        fun flushQuote() {
            if (quoteBuf.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("\n\n")
                val start = sb.length
                appendInline(sb, quoteBuf.toString().trim(), codeBg)
                sb.setSpan(QuoteSpan(quoteColor), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                quoteBuf.clear()
            }
        }

        fun flushCode() {
            if (codeBuf.isNotEmpty() || codeLang.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("\n\n")
                val start = sb.length
                val body = codeBuf.toString().trimEnd('\n')
                if (codeLang.isNotEmpty()) sb.append("$codeLang\n")
                sb.append(body)
                sb.setSpan(TypefaceSpan("monospace"), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(BackgroundColorSpan(codeBg), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(RelativeSizeSpan(0.9f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                codeBuf.clear()
                codeLang = ""
            }
        }

        /**
         * 真表格：等宽字体 + 按显示宽度对齐的列 + 表头加粗 + 分隔线。
         * 列宽按中文 2 格、ASCII 1 格算，取自然宽度（单列超 60 格才换行）；
         * 总宽不压缩，超宽由外层 HorizontalScrollView 横向滑动。
         * 单元格单行时保留行内格式（粗体/链接等），换行后按纯文本显示。
         * 表格单独成段（Block.isTable = true），不与前后文本拼在同一个 TextView 里。
         */
        fun flushTable() {
            if (tableBuf.isEmpty()) {
                tableAlign.clear()
                inTable = false
                tableSepSeen = false
                return
            }
            val rawRows = tableBuf.map { splitRow(it) }
            val aligns = tableAlign.toList()
            tableBuf.clear()
            tableAlign.clear()
            inTable = false
            tableSepSeen = false
            val colCount = rawRows.maxOfOrNull { it.size } ?: 0
            if (colCount == 0) return
            val rows = rawRows.map { r -> List(colCount) { j -> if (j < r.size) r[j] else "" } }
            val colAlign = List(colCount) { j -> if (j < aligns.size) aligns[j] else 0 }
            val widths = IntArray(colCount) { j ->
                rows.maxOf { displayWidth(stripInline(it[j])) }.coerceAtLeast(1).coerceAtMost(60)
            }

            closeTextSegment()
            val tsb = SpannableStringBuilder()
            var firstVisualLine = true

            fun emitVisualLine(cells: List<Pair<String, Boolean>>, isHeader: Boolean, alignRow: List<Int>) {
                if (!firstVisualLine) tsb.append("\n") else firstVisualLine = false
                for (j in 0 until colCount) {
                    if (j > 0) tsb.append(" │ ")
                    val (lineText, canInline) = cells[j]
                    val w = displayWidth(stripInline(lineText))
                    val pad = (widths[j] - w).coerceAtLeast(0)
                    val (leftPad, rightPad) = when (alignRow[j]) {
                        2 -> pad to 0
                        1 -> pad / 2 to pad - pad / 2
                        else -> 0 to pad
                    }
                    repeat(leftPad) { tsb.append(" ") }
                    val cellStart = tsb.length
                    if (canInline) appendInline(tsb, lineText, codeBg) else tsb.append(lineText)
                    if (isHeader) {
                        tsb.setSpan(StyleSpan(Typeface.BOLD), cellStart, tsb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    repeat(rightPad) { tsb.append(" ") }
                }
            }

            for (rowIdx in rows.indices) {
                val row = rows[rowIdx]
                // 每格换行后的可视行：单行格保留原文（可渲染行内格式），多行格用纯文本。
                val cellLines = row.mapIndexed { j, cell ->
                    val plain = stripInline(cell)
                    if (displayWidth(plain) <= widths[j]) listOf(cell to true)
                    else wrapCell(plain, widths[j]).map { it to false }
                }
                val maxLines = cellLines.maxOf { it.size }
                for (li in 0 until maxLines) {
                    val visual = List(colCount) { j ->
                        if (li < cellLines[j].size) cellLines[j][li] else ("" to false)
                    }
                    emitVisualLine(visual, rowIdx == 0, colAlign)
                }
                if (rowIdx == 0) {
                    // 表头分隔线
                    if (!firstVisualLine) tsb.append("\n") else firstVisualLine = false
                    for (j in 0 until colCount) {
                        if (j > 0) tsb.append("─┼─")
                        repeat(widths[j]) { tsb.append("─") }
                    }
                }
            }
            tsb.setSpan(TypefaceSpan("monospace"), 0, tsb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            tsb.setSpan(BackgroundColorSpan(codeBg), 0, tsb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            tsb.setSpan(RelativeSizeSpan(0.88f), 0, tsb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            segments.add(Block(tsb, true))
        }

        while (i < lines.size) {
            val raw = lines[i]
            val line = raw.trimEnd()
            if (inCode) {
                if (line.trimStart().startsWith("```")) {
                    inCode = false
                    flushCode()
                } else {
                    codeBuf.append(raw).append("\n")
                }
                i++
                continue
            }
            val trimmed = line.trim()
            // 表格状态机：含 | 的行且下一行是分隔行时开始收表；
            // 表格中分隔行只记对齐方式，行不含 | 或空行时结束并正常处理本行。
            if (inTable) {
                if (trimmed.isEmpty() || !trimmed.contains("|")) {
                    flushTable()
                } else if (isTableSeparator(trimmed)) {
                    if (!tableSepSeen) {
                        tableSepSeen = true
                        tableAlign.clear()
                        tableAlign.addAll(splitRow(trimmed).map { parseAlign(it) })
                    }
                    i++
                    continue
                } else {
                    tableBuf.add(trimmed)
                    i++
                    continue
                }
            } else if (trimmed.contains("|") && i + 1 < lines.size && isTableSeparator(lines[i + 1])) {
                flushPara(); flushQuote()
                inTable = true
                tableSepSeen = false
                tableAlign.clear()
                tableBuf.add(trimmed)
                i++
                continue
            }
            when {
                trimmed.startsWith("```") -> {
                    flushPara(); flushQuote(); flushTable()
                    inCode = true
                    codeLang = trimmed.removePrefix("```").trim()
                }
                trimmed.isEmpty() -> {
                    flushPara(); flushQuote(); flushTable()
                }
                Regex("^#{1,6}\\s*.*").matches(trimmed) -> {
                    flushPara(); flushQuote(); flushTable()
                    val level = trimmed.takeWhile { it == '#' }.length
                    val body = trimmed.drop(level).trim()
                    if (body.isEmpty()) {
                        i++
                        continue
                    }
                    if (sb.isNotEmpty()) sb.append("\n\n")
                    val start = sb.length
                    appendInline(sb, body, codeBg)
                    val size = when (level) {
                        1 -> 1.5f
                        2 -> 1.35f
                        3 -> 1.2f
                        4 -> 1.1f
                        else -> 1.0f
                    }
                    sb.setSpan(RelativeSizeSpan(size), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmed.startsWith(">") -> {
                    flushPara(); flushTable()
                    if (quoteBuf.isNotEmpty()) quoteBuf.append(" ")
                    quoteBuf.append(trimmed.removePrefix(">").trim())
                }
                trimmed == "---" || trimmed == "***" || trimmed == "___" -> {
                    flushPara(); flushQuote(); flushTable()
                    if (sb.isNotEmpty()) sb.append("\n\n")
                    val start = sb.length
                    sb.append("────────────────")
                    sb.setSpan(ForegroundColorSpan(mutedColor), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                Regex("^\\s*[-*+]\\s+.+").matches(line) -> {
                    flushPara(); flushQuote(); flushTable()
                    if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
                    val indent = line.takeWhile { it == ' ' }.length / 2
                    val body = line.trim().removePrefix("-").removePrefix("*").removePrefix("+").trim()
                    val start = sb.length
                    appendInline(sb, body, codeBg)
                    sb.setSpan(
                        BulletSpan(16 + indent * 24),
                        start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    if (indent > 0) {
                        sb.setSpan(
                            LeadingMarginSpan.Standard(indent * 48, indent * 48 + 16),
                            start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
                Regex("^\\s*\\d+[.)]\\s+.+").matches(line) -> {
                    flushPara(); flushQuote(); flushTable()
                    if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
                    val indent = line.takeWhile { it == ' ' }.length / 2
                    val num = Regex("^\\s*(\\d+)[.)]").find(line)?.groupValues?.get(1) ?: "1"
                    val body = line.trim().replaceFirst(Regex("^\\d+[.)]\\s+"), "")
                    val start = sb.length
                    sb.append("$num. ")
                    appendInline(sb, body, codeBg)
                    sb.setSpan(
                        LeadingMarginSpan.Standard(indent * 48, indent * 48 + 48),
                        start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                else -> {
                    flushQuote(); flushTable()
                    if (para.isNotEmpty()) para.append(" ")
                    para.append(trimmed)
                }
            }
            i++
        }
        if (inCode) flushCode()
        flushPara(); flushQuote(); flushTable()
        closeTextSegment()
        return segments
    }

    // ---- 表格工具 ----

    /** 对齐方式：0 左，1 居中，2 右。 */
    private fun parseAlign(cell: String): Int {
        val t = cell.trim()
        val left = t.startsWith(":")
        val right = t.endsWith(":")
        return when {
            left && right -> 1
            right -> 2
            else -> 0
        }
    }

    /** 是否表格分隔行，如 | --- | :---: | ---: | */
    private fun isTableSeparator(line: String): Boolean {
        val t = line.trim().trim('|').trim()
        if (t.isEmpty()) return false
        var hasDash = false
        for (c in t.split("|")) {
            val cell = c.trim()
            if (!Regex("^:?-+:?$").matches(cell)) return false
            if (cell.contains("-")) hasDash = true
        }
        return hasDash
    }

    /** 把一行拆成单元格：处理首尾 | 与转义 \|。 */
    private fun splitRow(line: String): List<String> {
        val placeholder = "\u0001"
        val body = line.trim().replace("\\|", placeholder).trim().trim('|')
        if (body.isEmpty()) return emptyList()
        return body.split("|").map { it.trim().replace(placeholder, "|") }
    }

    /** 按显示宽度算字符串宽度：中文/全角/Emoji 算 2 格，ASCII 算 1 格。 */
    private fun displayWidth(s: String): Int {
        var w = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            w += if (isWideCodePoint(cp)) 2 else 1
            i += Character.charCount(cp)
        }
        return w
    }

    private fun isWideCodePoint(cp: Int): Boolean {
        return cp in 0x1100..0x115F || cp in 0x2E80..0x303E || cp in 0x3040..0xA4CF ||
            cp in 0xAC00..0xD7A3 || cp in 0xF900..0xFAFF || cp in 0xFE30..0xFE4F ||
            cp in 0xFF00..0xFF60 || cp in 0x20000..0x2FFFF || cp in 0x1F300..0x1FAFF
    }

    /** 去掉行内 Markdown 标记，只留纯文本（用于算宽度与换行）。 */
    private fun stripInline(s: String): String {
        var t = s
        t = IMAGE_RE.replace(t) { it.groupValues[1] }
        t = LINK_RE.replace(t) { it.groupValues[1] }
        t = t.replace("**", "").replace("__", "")
            .replace("~~", "").replace("`", "").replace("*", "")
        return t
    }

    /** 把纯文本按显示宽度换行：尽量在空格处断开，中文可任意断开，超长词按字硬切。 */
    private fun wrapCell(text: String, width: Int): List<String> {
        if (width <= 0) return listOf(text)
        if (displayWidth(text) <= width) return listOf(text)
        val toks = mutableListOf<Pair<String, Boolean>>() // 文本，前面是否需要空格
        var first = true
        for (part in text.split(" ")) {
            if (part.isEmpty()) continue
            if (displayWidth(part) <= width) {
                toks.add(part to !first)
                first = false
            } else {
                var cur = StringBuilder()
                var w = 0
                var i = 0
                var firstFrag = true
                while (i < part.length) {
                    val cp = part.codePointAt(i)
                    val cw = if (isWideCodePoint(cp)) 2 else 1
                    if (w + cw > width && cur.isNotEmpty()) {
                        toks.add(cur.toString() to (!first && firstFrag))
                        cur = StringBuilder()
                        w = 0
                        firstFrag = false
                    }
                    cur.append(part.substring(i, i + Character.charCount(cp)))
                    w += cw
                    i += Character.charCount(cp)
                }
                if (cur.isNotEmpty()) toks.add(cur.toString() to (!first && firstFrag))
                first = false
            }
        }
        val lines = mutableListOf<String>()
        var cur = StringBuilder()
        var curW = 0
        for ((tok, spaceBefore) in toks) {
            val tw = displayWidth(tok)
            val extra = if (cur.isEmpty() || !spaceBefore) 0 else 1
            if (curW + extra + tw > width && cur.isNotEmpty()) {
                lines.add(cur.toString())
                cur = StringBuilder(tok)
                curW = tw
            } else {
                if (extra == 1) {
                    cur.append(" ")
                    curW += 1
                }
                cur.append(tok)
                curW += tw
            }
        }
        if (cur.isNotEmpty()) lines.add(cur.toString())
        return if (lines.isEmpty()) listOf("") else lines
    }

    // ---- 行内格式：按层级处理，支持有限嵌套 ----

    private val IMAGE_RE = Regex("!\\[([^\\]]*)\\]\\(([^)\\s]+)\\)")
    private val LINK_RE = Regex("\\[([^\\]]+)\\]\\(([^)\\s]+)\\)")
    private val BOLD_ITALIC_RE = Regex("\\*\\*\\*([^\\*]+)\\*\\*\\*")
    private val BOLD_RE = Regex("\\*\\*([^\\*]+)\\*\\*")
    private val ITALIC_RE = Regex("(?<!\\*)\\*([^\\*\\n]+)\\*(?!\\*)")
    private val STRIKE_RE = Regex("~~([^~]+)~~")
    private val CODE_RE = Regex("`([^`\\n]+)`")

    private fun appendInline(sb: SpannableStringBuilder, text: String, codeBg: Int) {
        // 图片先剥离：显示为可点开的“[图片：说明]”链接，不再原样露出 ![...](...)。
        var pos = 0
        for (m in IMAGE_RE.findAll(text)) {
            if (m.range.first > pos) appendInlineNoImage(sb, text.substring(pos, m.range.first), codeBg)
            val alt = m.groupValues[1]
            val start = sb.length
            sb.append(if (alt.isNotEmpty()) "[图片：$alt]" else "[图片]")
            sb.setSpan(URLSpan(m.groupValues[2]), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            pos = m.range.last + 1
        }
        if (pos < text.length) appendInlineNoImage(sb, text.substring(pos), codeBg)
    }

    private fun appendInlineNoImage(sb: SpannableStringBuilder, text: String, codeBg: Int) {
        // 行内代码最先剥离
        var pos = 0
        for (m in CODE_RE.findAll(text)) {
            if (m.range.first > pos) appendLevel(sb, text.substring(pos, m.range.first), 0, codeBg)
            val start = sb.length
            sb.append(m.groupValues[1])
            sb.setSpan(TypefaceSpan("monospace"), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(BackgroundColorSpan(codeBg), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            pos = m.range.last + 1
        }
        if (pos < text.length) appendLevel(sb, text.substring(pos), 0, codeBg)
    }

    private fun appendLevel(sb: SpannableStringBuilder, text: String, level: Int, codeBg: Int) {
        val re = when (level) {
            0 -> LINK_RE
            1 -> BOLD_ITALIC_RE
            2 -> BOLD_RE
            3 -> ITALIC_RE
            4 -> STRIKE_RE
            else -> null
        }
        if (re == null) {
            sb.append(text)
            return
        }
        var pos = 0
        for (m in re.findAll(text)) {
            if (m.range.first > pos) appendLevel(sb, text.substring(pos, m.range.first), level + 1, codeBg)
            val inner = m.groupValues[1]
            when (level) {
                0 -> {
                    val start = sb.length
                    appendLevel(sb, inner, level + 1, codeBg)
                    sb.setSpan(URLSpan(m.groupValues[2]), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                1 -> {
                    val start = sb.length
                    appendLevel(sb, inner, level + 1, codeBg)
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(StyleSpan(Typeface.ITALIC), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                2 -> {
                    val start = sb.length
                    appendLevel(sb, inner, level + 1, codeBg)
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                3 -> {
                    val start = sb.length
                    appendLevel(sb, inner, level + 1, codeBg)
                    sb.setSpan(StyleSpan(Typeface.ITALIC), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                4 -> {
                    val start = sb.length
                    appendLevel(sb, inner, level + 1, codeBg)
                    sb.setSpan(
                        android.text.style.StrikethroughSpan(),
                        start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
            pos = m.range.last + 1
        }
        if (pos < text.length) appendLevel(sb, text.substring(pos), level + 1, codeBg)
    }
}
