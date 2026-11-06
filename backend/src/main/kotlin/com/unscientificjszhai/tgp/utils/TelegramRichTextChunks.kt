package com.unscientificjszhai.tgp.utils

import com.unscientificjszhai.tgp.models.TelegramReplyPart
import com.unscientificjszhai.tgp.models.TelegramRichFormat
import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.footnotes.FootnotesExtension
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.*
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.commonmark.parser.beta.LinkResult
import java.util.ArrayDeque
import java.util.Locale

/** Telegram 富消息的内容预算；HTTP 编码字节数与这些限制不同。 */
internal object TelegramRichLimits {
    const val TEXT_CHARACTERS = 32768
    const val BLOCKS = 500
    const val NESTING = 16
    const val MEDIA = 50
    const val TABLE_COLUMNS = 20
}

/**
 * 按结构规划 AI 回复，保留原文范围供持久化及普通消息降级使用。
 * 仅使用 AST 判断边界，发送内容取自原文；源码字符数作为解析后文字长度的保守上界。
 */
internal object TelegramRichTextChunks {
    private val parser = parserBuilder().build()

    private fun parserBuilder(builder: Parser.Builder = Parser.builder()): Parser.Builder = builder
        .extensions(
            listOf(
                TablesExtension.create(),
                FootnotesExtension.create(),
                TaskListItemsExtension.create(),
                StrikethroughExtension.create()
            )
        )
        .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)

    fun plan(source: String): List<TelegramReplyPart> {
        if (source.isBlank()) return emptyList()
        return try {
            Planner(source).build()
        } catch (_: Exception) {
            plainParts(source, 0, source.length)
        } catch (_: StackOverflowError) {
            // 解析器遇到异常深层结构时仍保留回复，不能让格式处理导致 AI 结果丢失。
            plainParts(source, 0, source.length)
        }
    }

    private fun plainParts(source: String, start: Int, end: Int): List<TelegramReplyPart> {
        var cursor = start
        return TelegramTextChunks.split(source.substring(start, end)).map { text ->
            TelegramReplyPart(text, cursor, cursor + text.length).also { cursor += text.length }
        }
    }

    private class Planner(private val source: String) {
        private val document = parser.parse(source)
        private val definitions = linkedMapOf<String, String>()
        private val result = mutableListOf<TelegramReplyPart>()
        private val protectedRanges = protectedRanges(source, document)
        private var lastRichRaw: String? = null
        private var planBytes = 0L
        private val planByteBudget = source.toByteArray(Charsets.UTF_8).size.toLong() * 4

        fun build(): List<TelegramReplyPart> {
            if (fits(source)) return listOf(TelegramReplyPart(source, 0, source.length, TelegramRichFormat.MARKDOWN))
            definitions.putAll(referenceDefinitions(source, document))
            val children = children(document)
            if (children.isEmpty()) return plainParts(source, 0, source.length)
            val boundaries = sortedSetOf(0, source.length)
            children.drop(1).forEach { node ->
                val start = startOf(node)
                if (protectedRanges.none { start > it.first && start < it.second }) boundaries += start
            }
            val positions = boundaries.toList()
            for (index in 0 until positions.lastIndex) {
                val start = positions[index]
                val end = positions[index + 1]
                val node = children.firstOrNull { startOf(it) in start until end }
                split(node, start, end)
            }
            check(result.first().sourceStart == 0 && result.last().sourceEnd == source.length)
            check(result.zipWithNext().all { (left, right) -> left.sourceEnd == right.sourceStart })
            return result
        }

        private fun split(node: Node?, start: Int, end: Int) {
            val raw = source.substring(start, end)
            if (emitRich(raw, start, end)) return
            if (node !is ListBlock && node !is BlockQuote && protectedRanges.any { start < it.second && end > it.first }) {
                emitPlain(start, end)
                return
            }
            when (node) {
                is FencedCodeBlock -> if (node.info?.trim() == "math") emitPlain(start, end) else splitCode(
                    node,
                    start,
                    end
                )

                is TableBlock -> splitTable(node, start, end)
                is ListBlock, is BlockQuote -> splitContainer(node, start, end)
                is Paragraph -> splitParagraph(node, start, end)
                else -> emitPlain(start, end)
            }
        }

        private fun splitCode(node: FencedCodeBlock, start: Int, end: Int) {
            val opening = startOf(node)
            val bodyStart = lineEnd(opening)
            val bodyEnd = if (node.closingFenceLength != null) lineStart(node.sourceSpans.last().inputIndex) else end
            if (bodyStart >= bodyEnd) {
                emitPlain(start, end)
                return
            }
            val fence = node.fenceCharacter.repeat(node.openingFenceLength ?: 3)
            // 保留原始 info 与缩进；重新编码 node.info 或去掉缩进会改变代码的含义。
            val prefix = source.substring(opening, bodyStart)
            val indent = prefix.takeWhile { it == ' ' || it == '\t' }
            val suffix = "$indent$fence\n"
            val allowance = TelegramRichLimits.TEXT_CHARACTERS - characterCount(prefix + "\n" + suffix)
            if (allowance <= 0) {
                emitPlain(start, end)
                return
            }
            var cursor = bodyStart
            while (cursor < bodyEnd) {
                val limit = codePointEnd(source, cursor, bodyEnd, allowance)
                val newline = source.lastIndexOf('\n', limit - 1).takeIf { it >= cursor }
                val next = if (limit < bodyEnd && newline != null) newline + 1 else limit
                val rangeStart = if (cursor == bodyStart) start else cursor
                val rangeEnd = if (next == bodyEnd) end else next
                val body = source.substring(cursor, next)
                val payload = prefix + body + (if (body.endsWith('\n')) "" else "\n") + suffix
                if (!emitRich(payload, rangeStart, rangeEnd, merge = false)) emitPlain(rangeStart, rangeEnd)
                cursor = next
            }
        }

        private fun splitTable(node: TableBlock, start: Int, end: Int) {
            val rows = mutableListOf<TableRow>()
            walk(node) { child, _ -> if (child is TableRow) rows += child }
            if (rows.size < 2 || rows.any { children(it).count { cell -> cell is TableCell } > TelegramRichLimits.TABLE_COLUMNS }) {
                emitPlain(start, end)
                return
            }
            val firstBodyStart = startOf(rows[1])
            val header = source.substring(start, firstBodyStart)
            var groupStart = start
            var body = ""
            for (index in 1 until rows.size) {
                val rowStart = startOf(rows[index])
                val rowEnd = if (index == rows.lastIndex) end else startOf(rows[index + 1])
                val row = source.substring(rowStart, rowEnd)
                if (fits(withReferences(header + body + row))) {
                    body += row
                    continue
                }
                if (body.isNotEmpty()) {
                    check(emitRich(header + body, groupStart, rowStart, merge = false))
                    groupStart = rowStart
                    body = ""
                }
                if (fits(withReferences(header + row))) {
                    body = row
                } else {
                    emitPlain(groupStart, rowEnd)
                    groupStart = rowEnd
                }
            }
            if (body.isNotEmpty()) check(emitRich(header + body, groupStart, end, merge = false))
        }

        private fun splitContainer(node: Node, start: Int, end: Int) {
            val items = children(node)
            if (items.size < 2) {
                emitPlain(start, end)
                return
            }
            val boundaries = sortedSetOf(start, end)
            items.drop(1).forEach { item ->
                val boundary = startOf(item)
                if (protectedRanges.none { boundary > it.first && boundary < it.second }) boundaries += boundary
            }
            boundaries.toList().zipWithNext().forEach { (itemStart, itemEnd) ->
                val raw = source.substring(itemStart, itemEnd)
                // 引用的惰性续行在新消息中也必须保留引用前缀。
                val payload = if (node is BlockQuote && !raw.trimStart().startsWith(">")) "> $raw" else raw
                if (!emitRich(payload, itemStart, itemEnd)) emitPlain(itemStart, itemEnd)
            }
        }

        private fun splitParagraph(node: Paragraph, start: Int, end: Int) {
            val raw = source.substring(start, end)
            // 普通文字可安全按 Unicode 边界续接；跨段内联格式和 Telegram 扩展不做猜测性改写。
            if (children(node).any { it !is Text && it !is SoftLineBreak && it !is HardLineBreak } ||
                raw.any { it == '$' || it == '<' || it == '\\' || it == '&' } || raw.contains("||") || raw.contains("==")
            ) {
                emitPlain(start, end)
                return
            }
            var cursor = start
            while (cursor < end) {
                val next = codePointEnd(source, cursor, end, TelegramRichLimits.TEXT_CHARACTERS)
                val fragment = source.substring(cursor, next)
                // 新片段的开头可能把原来的普通文字变成标题、列表、引用或分隔线。
                val fragmentNode = parser.parse(fragment).firstChild
                val retainsParagraph = fragmentNode is Paragraph && fragmentNode.next == null &&
                        children(fragmentNode).all { it is Text || it is SoftLineBreak || it is HardLineBreak }
                if (!retainsParagraph || !emitRich(fragment, cursor, next)) emitPlain(cursor, next)
                cursor = next
            }
        }

        private fun emitRich(raw: String, start: Int, end: Int, merge: Boolean = true): Boolean {
            val text = withReferences(raw)
            if (!fits(text) || hasConflictingDefinitions(text)) return false
            val previous = result.lastOrNull()
            if (merge && previous?.format == TelegramRichFormat.MARKDOWN && previous.sourceEnd == start) {
                // 合并尚未补充定义的正文，避免共享脚注或链接定义被重复计入预算和发送内容。
                val combinedRaw = checkNotNull(lastRichRaw) + "\n\n" + raw
                val combined = withReferences(combinedRaw)
                if (fits(combined) && !hasConflictingDefinitions(combinedRaw)) {
                    val merged = previous.copy(text = combined, sourceEnd = end)
                    accountPart(merged, previous)
                    result[result.lastIndex] = merged
                    lastRichRaw = combinedRaw
                    return true
                }
            }
            val part = TelegramReplyPart(text, start, end, TelegramRichFormat.MARKDOWN)
            accountPart(part)
            result += part
            lastRichRaw = raw
            return true
        }

        private fun emitPlain(start: Int, end: Int) {
            val parts = plainParts(source, start, end)
            parts.forEach { accountPart(it) }
            result += parts
            lastRichRaw = null
        }

        /** 将片段元数据和 JSON 转义计入预算，避免大量短片段挤满账本；超额时由 plan 无损降级。 */
        private fun accountPart(part: TelegramReplyPart, replaced: TelegramReplyPart? = null) {
            planBytes += serializedSize(part) - (replaced?.let(::serializedSize) ?: 0)
            check(planBytes <= planByteBudget) { "富消息投递计划超过原文体积预算。" }
        }

        private fun serializedSize(part: TelegramReplyPart): Int =
            ConfigJson.encodeToString(part).toByteArray(Charsets.UTF_8).size

        private fun withReferences(text: String): String {
            val needed = requiredDefinitions(text)
            if (needed.isEmpty()) return text
            // 代码或 HTML 示例中的同文字符串不是定义，不能阻止补齐真正的引用目标。
            val local = referenceDefinitions(text)
            val additions = needed.filter { (label, definition) -> local[label] != definition }
            if (additions.isEmpty()) return text
            // 链接定义可安全前置，确保列表或引用内部的重复定义不能覆盖全文首次定义。
            // 脚注前置可能吸收后续缩进代码；其冲突交给 emitRich 检查并局部降级。
            val conflicts = additions.filter { (label, _) -> label in local && !label.startsWith("^") }
            val prefix = if (conflicts.isEmpty()) "" else conflicts.values.joinToString("\n\n") + "\n\n"
            val suffix = additions.filterKeys { it !in conflicts }.values
            return prefix + text + if (suffix.isEmpty()) "" else "\n\n" + suffix.joinToString("\n\n")
        }

        private fun requiredDefinitions(text: String): Map<String, String> {
            if (definitions.isEmpty()) return emptyMap()
            val needed = linkedMapOf<String, String>()
            val queue = ArrayDeque<String>()
            queue.add(text)
            while (queue.isNotEmpty()) {
                val fragment = queue.removeFirst()
                referenceLabels(fragment).forEach { label ->
                    val definition = definitions[label]
                    if (definition != null && needed.putIfAbsent(label, definition) == null) queue.add(definition)
                }
            }
            return needed
        }

        /** 每个独立片段和合并片段都必须保留全文首次定义的优先级。 */
        private fun hasConflictingDefinitions(fragment: String): Boolean {
            val needed = requiredDefinitions(fragment)
            if (needed.isEmpty()) return false
            val local = referenceDefinitions(fragment)
            return needed.any { (label, definition) -> local[label]?.let { it != definition } == true }
        }

        /** 只读取 AST 中的实际定义，并保留同名定义首次出现的优先级。 */
        private fun referenceDefinitions(text: String, document: Node = parser.parse(text)): Map<String, String> =
            buildMap {
                walk(document) { node, _ ->
                    val label = when (node) {
                        is LinkReferenceDefinition -> node.label
                        is FootnoteDefinition -> "^${node.label}"
                        else -> null
                    }?.let(::normalizeLabel)
                    if (label != null && !containsKey(label) && node.sourceSpans.isNotEmpty()) {
                        val definition = if (node is LinkReferenceDefinition) {
                            // AST 跨度已去掉列表和引用前缀，补入其他片段时必须成为独立定义。
                            node.sourceSpans.joinToString("\n") { span ->
                                text.substring(span.inputIndex, span.inputIndex + span.length)
                            }
                        } else {
                            text.substring(startOf(node, text), endOf(node, text))
                        }
                        put(label, definition.trimEnd())
                    }
                }
            }

        /** 由解析器识别完整、折叠和快捷引用，保留标签的转义及跨行原文。 */
        private fun referenceLabels(fragment: String): Set<String> = buildSet {
            val builder = Parser.builder().linkProcessor { info, scanner, _ ->
                if (info.destination() == null) {
                    val label = info.label()?.takeIf { it.isNotEmpty() } ?: info.text(scanner)
                    add(normalizeLabel(label))
                }
                LinkResult.none()
            }
            // 收集器先于脚注处理器注册，未补齐定义的脚注也能被识别。
            val referenceParser = parserBuilder(builder).build()
            val document = referenceParser.parse(fragment)
            // Telegram 的 HTML 容器正文也允许 Markdown；按段落扫描其引用。
            val htmlReferenceParser = builder.enabledBlockTypes(
                setOf(
                    BlockQuote::class.java, Heading::class.java, FencedCodeBlock::class.java,
                    ThematicBreak::class.java, ListBlock::class.java, IndentedCodeBlock::class.java
                )
            ).build()
            walk(document) { node, _ ->
                if (node is HtmlBlock) htmlReferenceParser.parse(node.literal)
            }
        }

        private fun startOf(node: Node, text: String = source): Int =
            lineStart(node.sourceSpans.minOfOrNull { it.inputIndex } ?: 0, text)

        private fun endOf(node: Node, text: String = source): Int =
            lineEnd(node.sourceSpans.maxOfOrNull { it.inputIndex + it.length } ?: 0, text)

        private fun lineStart(offset: Int, text: String = source): Int =
            if (offset <= 0) 0 else text.lastIndexOf('\n', offset - 1) + 1

        private fun lineEnd(offset: Int, text: String = source): Int =
            text.indexOf('\n', offset).let { if (it < 0) text.length else it + 1 }
    }

    /** 以源码长度和 AST 计数保守规划，Telegram 对扩展语法保留最终判定权。 */
    private fun fits(text: String): Boolean {
        if (text.isEmpty() || characterCount(text) > TelegramRichLimits.TEXT_CHARACTERS) return false
        var blocks = 0
        var media = 0
        var valid = true
        val html = StringBuilder()
        walk(parser.parse(text)) { node, depth ->
            if (node is Block && node !is Document) blocks++
            if (node is TableRow) blocks++
            if (node is Image) media++
            if (depth > TelegramRichLimits.NESTING + 1) valid = false
            if (node is TableRow && children(node).count { it is TableCell } > TelegramRichLimits.TABLE_COLUMNS) valid =
                false
            // 围栏及行内代码里的标签只是文字，不能计为富消息容器或媒体。
            when (node) {
                is HtmlBlock -> html.append(node.literal).append('\n')
                is HtmlInline -> html.append(node.literal).append('\n')
            }
        }
        var htmlDepth = 0
        HTML_TAG.findAll(html).forEach { match ->
            val name = match.groupValues[2].lowercase(Locale.ROOT)
            if (name !in VOID_TAGS) {
                if (match.groupValues[1] == "/") htmlDepth = (htmlDepth - 1).coerceAtLeast(0)
                else if (!match.value.endsWith("/>")) htmlDepth++
                if (htmlDepth > TelegramRichLimits.NESTING) valid = false
            }
            if (match.groupValues[1].isEmpty()) {
                if (name in HTML_BLOCK_TAGS) blocks++
                if (name in setOf("img", "video", "audio")) media++
            }
        }
        return valid && blocks <= TelegramRichLimits.BLOCKS && media <= TelegramRichLimits.MEDIA
    }

    private fun children(node: Node): List<Node> = buildList {
        var child = node.firstChild
        while (child != null) {
            add(child)
            child = child.next
        }
    }

    private fun walk(root: Node, visit: (Node, Int) -> Unit) {
        val queue = ArrayDeque<Pair<Node, Int>>()
        queue.add(root to 0)
        while (queue.isNotEmpty()) {
            val (node, depth) = queue.removeLast()
            visit(node, depth)
            var child = node.lastChild
            while (child != null) {
                queue.add(child to depth + 1)
                child = child.previous
            }
        }
    }

    /** Telegram 容器及块公式即使含空行，也不能被 CommonMark 的普通段落边界切开。 */
    private fun protectedRanges(source: String, document: Node): List<Pair<Int, Int>> {
        val ranges = mutableListOf<Pair<Int, Int>>()
        val inlineCodeRanges = mutableListOf<IntRange>()
        walk(document) { node, _ ->
            if (node is Code && node.sourceSpans.isNotEmpty()) {
                inlineCodeRanges += node.sourceSpans.first().inputIndex until node.sourceSpans.last()
                    .let { it.inputIndex + it.length }
            }
        }
        var offset = 0
        var fenced: String? = null
        var protectedStart: Int? = null
        var tag: String? = null
        var depth = 0
        for (line in source.splitToSequence('\n')) {
            val trimmed = line.trim().replace(CONTAINER_PREFIX, "")
            val end = minOf(source.length, offset + line.length + 1)
            val fence = Regex("^(`{3,}|~{3,})").find(trimmed)?.value
            val markdownBody = tag == null || tag in setOf("details", "tg-collage", "tg-slideshow")
            if (fenced != null) {
                if (fence != null && fence.first() == fenced.first() && fence.length >= fenced.length && trimmed.drop(
                        fence.length
                    ).isBlank()
                ) fenced = null
            } else if (fence != null && (protectedStart == null || markdownBody)) {
                fenced = fence
            } else {
                if (protectedStart == null) {
                    val open = CONTAINER_OPEN.find(trimmed)
                    if (open != null) {
                        protectedStart = offset
                        tag = open.groupValues[1].lowercase(Locale.ROOT)
                        depth = 0
                    } else if (trimmed.startsWith("$$")) {
                        protectedStart = offset
                        tag = null
                    }
                }
                if (protectedStart != null) {
                    val currentTag = tag
                    val closed = if (currentTag != null) {
                        HTML_TAG.findAll(line).filter { match ->
                            match.groupValues[2].equals(currentTag, ignoreCase = true) &&
                                    inlineCodeRanges.none { offset + match.range.first in it }
                        }.forEach {
                            depth += if (it.groupValues[1] == "/") -1 else if (it.value.endsWith("/>")) 0 else 1
                        }
                        depth <= 0
                    } else {
                        trimmed.endsWith("$$") && (offset != protectedStart || trimmed.length > 2)
                    }
                    if (closed) {
                        ranges += protectedStart to end
                        protectedStart = null
                    }
                }
            }
            offset = end
        }
        protectedStart?.let { ranges += it to source.length }
        return ranges
    }

    private fun normalizeLabel(label: String): String =
        label.trim().lowercase(Locale.ROOT).uppercase(Locale.ROOT).replace(Regex("[ \t\r\n]+"), " ")

    private fun characterCount(text: String): Int = text.codePointCount(0, text.length)
    private fun codePointEnd(text: String, start: Int, end: Int, count: Int): Int =
        text.offsetByCodePoints(start, minOf(count, text.codePointCount(start, end)))

    private val HTML_TAG = Regex("<(/?)([a-zA-Z][\\w-]*)\\b[^>]*>")
    private val CONTAINER_OPEN = Regex(
        "^<(details|tg-collage|tg-slideshow|table|tg-math-block|tg-math|figure|blockquote|aside|pre)(?=[\\s/>])",
        RegexOption.IGNORE_CASE
    )
    private val CONTAINER_PREFIX = Regex("^(?:>[ \\t]*|[-+*][ \\t]+|[0-9]+[.)][ \\t]+)*")
    private val VOID_TAGS = setOf("img", "br", "hr", "source", "input")
    private val HTML_BLOCK_TAGS = setOf(
        "p",
        "h1",
        "h2",
        "h3",
        "h4",
        "h5",
        "h6",
        "li",
        "tr",
        "blockquote",
        "details",
        "pre",
        "hr",
        "img",
        "video",
        "audio"
    )
}
