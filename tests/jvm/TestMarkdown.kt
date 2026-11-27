import com.kristian.deepchatai.Markdown

/** 显示宽度：中文/全角=2，ASCII=1（与 Markdown.kt 的规则一致）。 */
fun dw(s: String): Int {
    var w = 0; var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        w += if (cp in 0x1100..0x115F || cp in 0x2E80..0xA4CF || cp in 0xAC00..0xD7A3 || cp in 0xFF00..0xFF60 || cp in 0x20000..0x2FFFF) 2 else 1
        i += Character.charCount(cp)
    }
    return w
}

fun check(name: String, cond: Boolean) {
    println("${if (cond) "PASS" else "FAIL"}: $name")
    if (!cond) System.exit(1)
}

fun main() {
    // 1. 中文三列表格：对齐、表头加粗、分隔行
    val t1 = Markdown.renderBlocks(
        "| 姓名 | 年龄 | 城市 |\n| :--- | ---: | :---: |\n| 张三 | 25 | 北京 |\n| 李四 | 30 | 上海 |\n| 王小明 | 28 | 深圳 |",
        0xEFEFEF, 0x1A73E8, 0x757575
    )
    check("中文表是单个表格块", t1.size == 1 && t1[0].isTable)
    val rows1 = t1[0].spanned.toString().split("\n")
    check("中文表各行等宽对齐", rows1.map { dw(it) }.toSet().size == 1)
    check("中文表有表头分隔线", rows1[1].contains("─"))

    // 2. 宽表：自然宽度不压缩（可横向滑动），前后文本分块
    val t2 = Markdown.renderBlocks(
        "先介绍一下这张表：\n| 姓名 | 年龄 | 城市 | 职业 | 爱好 | 备注 |\n| :--- | ---: | :---: | :--- | :--- | :--- |\n| 张三 | 25 | 北京 | 工程师 | 阅读 | 一二三四五六七八九十 |\n| 李四 | 30 | 上海 | 设计师 | 旅行 | 短 |\n表格后面还有一段文字。",
        0xEFEFEF, 0x1A73E8, 0x757575
    )
    check("宽表分块为 文本/表格/文本", t2.size == 3 && !t2[0].isTable && t2[1].isTable && !t2[2].isTable)
    val rows2 = t2[1].spanned.toString().split("\n")
    check("宽表保持自然宽度（>40 格不压缩）", dw(rows2[0]) > 40)
    check("宽表各行等宽对齐", rows2.map { dw(it) }.toSet().size == 1)

    // 3. 超长格：单列超 60 格才换行
    val t3 = Markdown.renderBlocks(
        "| 功能 | 说明 |\n| :--- | :--- |\n| 转生压缩 | 这是一个非常非常长的说明文字用来测试超长单元格会不会按六十格换行显示出来看看效果如何继续写下去还有更多内容在这里 |",
        0xEFEFEF, 0x1A73E8, 0x757575
    )
    val rows3 = t3[0].spanned.toString().split("\n")
    check("超长格换行后各行等宽", rows3.map { dw(it) }.toSet().size == 1)
    check("超长格总宽 71（8+3+60）", dw(rows3[0]) == 71)

    // 4. 单元格内粗体/链接保留 span
    val t4 = Markdown.renderBlocks(
        "| 项目 | 链接 |\n| :--- | :--- |\n| **重点** | [官网](https://example.com) |",
        0xEFEFEF, 0x1A73E8, 0x757575
    )
    val spanNames = (t4[0].spanned as android.text.SpannableStringBuilder).spanTypeNames()
    check("单元格粗体/链接 span 保留", spanNames.contains("StyleSpan") && spanNames.contains("URLSpan"))

    // 5. 无分隔行不是表格
    val t5 = Markdown.renderBlocks("今天天气很好 | 心情不错\n就是普通的一行字\n", 0xEFEFEF, 0x1A73E8, 0x757575)
    check("无分隔行的 | 不是表格", t5.size == 1 && !t5[0].isTable)

    // 6. 混合文档回归：标题、粗体、图片、列表、引用、代码
    val t6 = Markdown.renderBlocks(
        "# 标题\n这是**粗体**和*斜体*，以及`行内代码`。\n![示意图](https://example.com/a.png)\n- 列表项一\n> 引用内容\n```kotlin\nval x = 1\n```",
        0xEFEFEF, 0x1A73E8, 0x757575
    )
    val text6 = t6.joinToString("") { it.spanned.toString() }
    check("混合文档内容完整", text6.contains("标题") && text6.contains("粗体") && text6.contains("[图片：示意图]") && text6.contains("列表项一") && text6.contains("引用内容") && text6.contains("val x = 1"))
    println("ALL MARKDOWN TESTS PASSED")
}
