package li.lyc.lzuapp.data.repo

data class ServiceTimePage(val tabs: List<ServiceTimeTab>)

data class ServiceTimeTab(
    val title: String,
    val blocks: List<ServiceTimeBlock>,
)

sealed interface ServiceTimeBlock {
    data class Tip(val text: String) : ServiceTimeBlock

    data class Table(
        val title: String? = null,
        val intro: String? = null,
        val footer: String? = null,
        val rowCount: Int,
        val colCount: Int,
        val cells: List<ServiceTableCell>,
    ) : ServiceTimeBlock

    data class Note(val text: String) : ServiceTimeBlock

    data class InfoBox(
        val title: String,
        val paragraphs: List<String>,
    ) : ServiceTimeBlock
}

data class ServiceTableCell(
    val row: Int,
    val col: Int,
    val rowSpan: Int,
    val colSpan: Int,
    val text: String,
    val isHeader: Boolean,
)

/**
 * 纯 Kotlin 解析学校「服务时间」静态 HTML（`lzu-web-service_time_h5/`）：
 * - 不使用 WebView 执行第三方 JS/CSS，避免攻击面与样式不一致
 * - 兼容学校页面已存在的异常标签（如 `<td>图书借阅处</th>`）与越界 `colspan`
 */
object ServiceTimeParser {

    private val COMMENT_REGEX = Regex("<!--.*?-->", setOf(RegexOption.DOT_MATCHES_ALL))
    private val SCRIPT_REGEX = Regex("<script\\b[^>]*>.*?</script>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val STYLE_REGEX = Regex("<style\\b[^>]*>.*?</style>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val NAV_UL_REGEX = Regex(
        "<ul\\b[^>]*class=[\"'][^\"']*\\bmyIndentNav\\b[^\"']*[\"'][^>]*>(.*?)</ul>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val LI_REGEX = Regex("<li\\b[^>]*>(.*?)</li>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val DIV_OPEN_TAG_REGEX = Regex("<div\\b([^>]*)>", RegexOption.IGNORE_CASE)
    private val DIV_TOKEN_REGEX = Regex("</?div\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val TABLE_OPEN_REGEX = Regex("<table\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val TABLE_CLOSE_REGEX = Regex("</table\\s*>", RegexOption.IGNORE_CASE)
    private val TR_REGEX = Regex("<tr\\b[^>]*>(.*?)</tr>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    // 兼容学校真实 HTML 中出现的 `<td>...</th>` 错配闭合标签，不强约束 \1 反向引用
    private val CELL_REGEX = Regex(
        "<(td|th)\\b([^>]*)>(.*?)</(?:td|th)\\s*>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val CLASS_ATTR_REGEX = Regex("class\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", RegexOption.IGNORE_CASE)
    private val ROWSPAN_REGEX = Regex("rowspan\\s*=\\s*[\"']?(\\d+)", RegexOption.IGNORE_CASE)
    private val COLSPAN_REGEX = Regex("colspan\\s*=\\s*[\"']?(\\d+)", RegexOption.IGNORE_CASE)
    private val INFO_TEXT_REGEX = Regex(
        "<div\\b[^>]*class=[\"'][^\"']*\\binfo-text\\b[^\"']*[\"'][^>]*>(.*?)</div>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val P_REGEX = Regex("<p\\b[^>]*>(.*?)</p>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val BR_OR_P_CLOSE_REGEX = Regex("<br\\s*/?>|</p\\s*>", RegexOption.IGNORE_CASE)
    private val TAG_REGEX = Regex("<[^>]+>")
    private val HORIZONTAL_WS_REGEX = Regex("[ \\t\\r\\u00A0]+")
    private val DEC_ENTITY_REGEX = Regex("&#(\\d+);")
    private val HEX_ENTITY_REGEX = Regex("&#[xX]([0-9a-fA-F]+);")

    private const val MAX_ROW_SPAN = 100
    private const val MAX_COL_SPAN = 20

    fun parse(rawHtml: String): ServiceTimePage {
        if (rawHtml.isBlank()) return ServiceTimePage(emptyList())
        val cleaned = rawHtml
            .replace(COMMENT_REGEX, "")
            .replace(SCRIPT_REGEX, "")
            .replace(STYLE_REGEX, "")

        val navTitles = NAV_UL_REGEX.find(cleaned)?.groupValues?.get(1)?.let { ulInner ->
            LI_REGEX.findAll(ulInner).map { cleanInlineText(it.groupValues[1]) }.toList()
        }.orEmpty()

        val slides = extractDivsByClass(cleaned, "swiper-slide")
        val tabs = mutableListOf<ServiceTimeTab>()
        slides.forEachIndexed { index, slideInner ->
            val blocks = parseSlideBlocks(slideInner)
            if (blocks.isNotEmpty()) {
                val title = navTitles.getOrNull(index)?.takeIf { it.isNotBlank() } ?: "服务 ${index + 1}"
                tabs.add(ServiceTimeTab(title = title, blocks = blocks))
            }
        }
        return ServiceTimePage(tabs)
    }

    private fun parseSlideBlocks(slideInner: String): List<ServiceTimeBlock> {
        val blocks = mutableListOf<ServiceTimeBlock>()
        var cursor = 0
        val length = slideInner.length
        while (cursor < length) {
            val nextDiv = DIV_OPEN_TAG_REGEX.find(slideInner, cursor)
            val nextTable = TABLE_OPEN_REGEX.find(slideInner, cursor)
            val divPos = nextDiv?.range?.first ?: Int.MAX_VALUE
            val tablePos = nextTable?.range?.first ?: Int.MAX_VALUE
            if (divPos == Int.MAX_VALUE && tablePos == Int.MAX_VALUE) break

            if (tablePos < divPos && nextTable != null) {
                val closeMatch = TABLE_CLOSE_REGEX.find(slideInner, nextTable.range.last + 1)
                if (closeMatch == null) {
                    cursor = nextTable.range.last + 1
                    continue
                }
                val tableInner = slideInner.substring(nextTable.range.last + 1, closeMatch.range.first)
                parseTable(tableInner)?.let(blocks::add)
                cursor = closeMatch.range.last + 1
            } else if (nextDiv != null) {
                val classes = extractClasses(nextDiv.groupValues[1])
                val closeStart = findMatchingDivClose(slideInner, nextDiv.range.first)
                if (closeStart < 0) {
                    cursor = nextDiv.range.last + 1
                    continue
                }
                val divInner = slideInner.substring(nextDiv.range.last + 1, closeStart)
                when {
                    "tips" in classes -> {
                        val text = cleanMultilineText(divInner)
                        if (text.isNotBlank()) blocks.add(ServiceTimeBlock.Tip(text))
                        cursor = skipClosingDiv(slideInner, closeStart)
                    }
                    "notes" in classes -> {
                        val text = cleanMultilineText(divInner)
                        if (text.isNotBlank()) blocks.add(ServiceTimeBlock.Note(text))
                        cursor = skipClosingDiv(slideInner, closeStart)
                    }
                    "info-box" in classes -> {
                        parseInfoBox(divInner)?.let(blocks::add)
                        cursor = skipClosingDiv(slideInner, closeStart)
                    }
                    else -> {
                        // 容器 div（如 <div class="table">）：继续深入其内部查找子块
                        blocks.addAll(parseSlideBlocks(divInner))
                        cursor = skipClosingDiv(slideInner, closeStart)
                    }
                }
            }
        }
        return blocks
    }

    private fun parseInfoBox(inner: String): ServiceTimeBlock.InfoBox? {
        val titleMatch = INFO_TEXT_REGEX.find(inner)
        val title = titleMatch?.groupValues?.get(1)?.let(::cleanInlineText).orEmpty().ifBlank { "其他说明" }
        val withoutTitle = if (titleMatch != null) inner.removeRange(titleMatch.range) else inner
        val pMatches = P_REGEX.findAll(withoutTitle)
            .map { cleanMultilineText(it.groupValues[1]) }
            .filter { it.isNotBlank() }
            .toList()
        val paragraphs = pMatches.ifEmpty {
            cleanMultilineText(withoutTitle)
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .toList()
        }
        return if (paragraphs.isEmpty()) null else ServiceTimeBlock.InfoBox(title = title, paragraphs = paragraphs)
    }

    private data class RawCell(
        val text: String,
        val rowSpan: Int,
        val colSpan: Int,
        val isHeader: Boolean,
    )

    private fun parseTable(tableInner: String): ServiceTimeBlock.Table? {
        val parsedRows = TR_REGEX.findAll(tableInner).mapNotNull { trMatch ->
            val cells = CELL_REGEX.findAll(trMatch.groupValues[1]).map { cm ->
                val isHeader = cm.groupValues[1].equals("th", ignoreCase = true)
                val attrs = cm.groupValues[2]
                val rowSpan = (ROWSPAN_REGEX.find(attrs)?.groupValues?.get(1)?.toIntOrNull() ?: 1)
                    .coerceIn(1, MAX_ROW_SPAN)
                val colSpan = (COLSPAN_REGEX.find(attrs)?.groupValues?.get(1)?.toIntOrNull() ?: 1)
                    .coerceIn(1, MAX_COL_SPAN)
                val text = cleanMultilineText(cm.groupValues[3])
                RawCell(text = text, rowSpan = rowSpan, colSpan = colSpan, isHeader = isHeader)
            }.toList()
            cells.takeIf { it.isNotEmpty() }
        }.toList()

        if (parsedRows.isEmpty()) return null

        var startIdx = 0
        var title: String? = null
        var intro: String? = null
        val firstRow = parsedRows[startIdx]
        if (firstRow.size == 1 && firstRow[0].isHeader && firstRow[0].colSpan >= 2 && firstRow[0].text.isNotBlank()) {
            title = firstRow[0].text
            startIdx++
        }
        if (startIdx < parsedRows.size) {
            val nextRow = parsedRows[startIdx]
            if (nextRow.size == 1 && nextRow[0].colSpan >= 2 && nextRow[0].text.isNotBlank()) {
                intro = nextRow[0].text
                startIdx++
            }
        }
        if (startIdx >= parsedRows.size) {
            return if (title != null || intro != null) {
                ServiceTimeBlock.Table(title = title, intro = intro, rowCount = 0, colCount = 0, cells = emptyList())
            } else {
                null
            }
        }

        val remaining = parsedRows.subList(startIdx, parsedRows.size).toMutableList()
        val colCount = remaining.first().sumOf { it.colSpan }
            .takeIf { it > 0 }
            ?: remaining.maxOf { it.size }.coerceAtLeast(1)

        var footer: String? = null
        if (remaining.size >= 2) {
            val lastRow = remaining.last()
            val singleNonBlank = lastRow.size == 1 && lastRow[0].text.isNotBlank()
            // 严格大于 colCount（如学校公共设施页脚 colspan="7"）说明原意就是整表页脚，即使前文 rowspan 写多 1 行也提取
            val isFooter = singleNonBlank && (
                lastRow[0].colSpan > colCount ||
                    (lastRow[0].colSpan == colCount && !hasRowSpanReachingLastRow(remaining, colCount))
                )
            if (isFooter) {
                footer = lastRow[0].text
                remaining.removeAt(remaining.lastIndex)
            }
        }

        val rowCount = remaining.size
        val occupied = Array(rowCount) { BooleanArray(colCount) }
        val placedCells = mutableListOf<ServiceTableCell>()
        for (r in 0 until rowCount) {
            var col = 0
            for (raw in remaining[r]) {
                while (col < colCount && occupied[r][col]) col++
                if (col >= colCount) break
                val effColSpan = raw.colSpan.coerceAtMost(colCount - col).coerceAtLeast(1)
                val effRowSpan = raw.rowSpan.coerceAtMost(rowCount - r).coerceAtLeast(1)
                for (rr in r until r + effRowSpan) {
                    for (cc in col until col + effColSpan) {
                        occupied[rr][cc] = true
                    }
                }
                placedCells.add(
                    ServiceTableCell(
                        row = r,
                        col = col,
                        rowSpan = effRowSpan,
                        colSpan = effColSpan,
                        text = raw.text,
                        isHeader = raw.isHeader,
                    ),
                )
                col += effColSpan
            }
        }
        return ServiceTimeBlock.Table(
            title = title,
            intro = intro,
            footer = footer,
            rowCount = rowCount,
            colCount = colCount,
            cells = placedCells,
        )
    }

    /** 模拟前 rowCount - 1 行的 rowspan 占位，防止把被合并占满的末行误提为 footer */
    private fun hasRowSpanReachingLastRow(rows: List<List<RawCell>>, colCount: Int): Boolean {
        val rowCount = rows.size
        val occupied = Array(rowCount) { BooleanArray(colCount) }
        for (r in 0 until rowCount - 1) {
            var col = 0
            for (raw in rows[r]) {
                while (col < colCount && occupied[r][col]) col++
                if (col >= colCount) break
                val effColSpan = raw.colSpan.coerceAtMost(colCount - col).coerceAtLeast(1)
                val effRowSpan = raw.rowSpan.coerceAtMost(rowCount - r).coerceAtLeast(1)
                if (r + effRowSpan >= rowCount) return true
                for (rr in r until r + effRowSpan) {
                    for (cc in col until col + effColSpan) {
                        occupied[rr][cc] = true
                    }
                }
                col += effColSpan
            }
        }
        return occupied[rowCount - 1].any { it }
    }

    private fun extractDivsByClass(html: String, targetClass: String): List<String> {
        val results = mutableListOf<String>()
        var cursor = 0
        while (cursor < html.length) {
            val openMatch = DIV_OPEN_TAG_REGEX.find(html, cursor) ?: break
            val classes = extractClasses(openMatch.groupValues[1])
            if (targetClass in classes) {
                val closeStart = findMatchingDivClose(html, openMatch.range.first)
                if (closeStart < 0) break
                results.add(html.substring(openMatch.range.last + 1, closeStart))
                cursor = skipClosingDiv(html, closeStart)
            } else {
                cursor = openMatch.range.last + 1
            }
        }
        return results
    }

    private fun findMatchingDivClose(html: String, openStart: Int): Int {
        var depth = 0
        for (token in DIV_TOKEN_REGEX.findAll(html, openStart)) {
            val raw = token.value
            if (raw.startsWith("</")) {
                depth--
                if (depth == 0) return token.range.first
            } else if (!raw.endsWith("/>")) {
                depth++
            }
        }
        return -1
    }

    private fun skipClosingDiv(html: String, closeStart: Int): Int {
        val gt = html.indexOf('>', closeStart)
        return if (gt >= 0) gt + 1 else html.length
    }

    private fun extractClasses(attrs: String): Set<String> {
        val m = CLASS_ATTR_REGEX.find(attrs) ?: return emptySet()
        val raw = m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] }
        return raw.split(Regex("\\s+")).filterTo(mutableSetOf()) { it.isNotEmpty() }
    }

    private fun cleanInlineText(raw: String): String =
        cleanMultilineText(raw).replace('\n', ' ').trim()

    private fun cleanMultilineText(raw: String): String {
        val withBreaks = raw
            .replace(BR_OR_P_CLOSE_REGEX, "\n")
            .replace(TAG_REGEX, "")
        val decoded = decodeEntities(withBreaks)
        return decoded
            .lineSequence()
            .map { it.replace(HORIZONTAL_WS_REGEX, " ").trim() }
            .dropWhile { it.isEmpty() }
            .toList()
            .dropLastWhile { it.isEmpty() }
            .joinToString("\n")
    }

    private fun decodeEntities(text: String): String {
        var result = text
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
        result = DEC_ENTITY_REGEX.replace(result) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 0..0x10FFFF) String(Character.toChars(code)) else m.value
        }
        result = HEX_ENTITY_REGEX.replace(result) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null && code in 0..0x10FFFF) String(Character.toChars(code)) else m.value
        }
        // &amp; 最后还原，避免二次解码
        return result.replace("&amp;", "&")
    }
}
