package zhiqiu.codeeditor.highlight

/**
 * Markdown 逐行高亮器。
 *
 * 覆盖常用 Markdown 语法：ATX 标题、引用、列表、代码块（跨行）、行内代码、
 * 链接/图片、粗体、斜体、删除线、水平线。复用现有 TokenType 映射主题色：
 * 标题 Keyword、引用 Comment、链接文字 Function、链接地址/行内代码 String、
 * 强调 Type/Annotation、结构符号 Punctuation/Operator。
 */
internal class MarkdownSyntaxHighlighter : SyntaxHighlighter {
    private data class InlineRule(
        val regex: Regex,
        val type: TokenType,
    )

    override fun tokenize(
        line: String,
        prevState: HighlightState?,
    ): Pair<List<Token>, HighlightState> = tokenizeLine(line, prevState)

    private fun tokenizeLine(
        line: String,
        prevState: HighlightState?,
    ): Pair<List<Token>, HighlightState> {
        val fence = prevState?.openString
        if (fence != null) {
            if (line.isEmpty()) return emptyList<Token>() to prevState
            val trimmed = line.trimStart()
            val closes = trimmed.length >= fence.length && trimmed.startsWith(fence)
            return listOf(Token(0, line.length, TokenType.String)) to
                if (closes) HighlightState() else prevState
        }

        val opening = FENCE.find(line)
        if (opening != null && opening.range.first <= 3) {
            return listOf(Token(0, line.length, TokenType.String)) to
                HighlightState(openString = opening.groupValues[1])
        }

        return normalLineTokens(line) to HighlightState()
    }

    private fun normalLineTokens(line: String): List<Token> {
        if (line.isEmpty()) return emptyList()

        val heading = ATX_HEADING.find(line)
        if (heading != null && heading.range.first <= 3) {
            val marker = heading.groups[1]!!.range
            val tokens = mutableListOf<Token>()
            if (marker.first > 0) {
                tokens += Token(0, marker.first, TokenType.Plain)
            }
            tokens += Token(marker.first, marker.last + 1, TokenType.Punctuation)
            var textStart = marker.last + 1
            while (textStart < line.length && line[textStart].isWhitespace()) textStart++
            if (textStart < line.length) {
                tokens += Token(textStart, line.length, TokenType.Keyword)
            }
            return tokens
        }

        if (SETEXT.matches(line)) return listOf(Token(0, line.length, TokenType.Keyword))
        if (THEMATIC_BREAK.matches(line)) return listOf(Token(0, line.length, TokenType.Punctuation))

        val quote = BLOCK_QUOTE.find(line)
        if (quote != null && quote.range.first <= 3) {
            val marker = quote.groups[1]!!.range
            val tokens = mutableListOf<Token>()
            if (marker.first > 0) tokens += Token(0, marker.first, TokenType.Plain)
            val end = marker.last + 1
            tokens += Token(marker.first, end, TokenType.Comment)
            return tokens + normalLineTokens(line.substring(end)).shifted(end)
        }

        val listMarker = LIST_MARKER.find(line)
        if (listMarker != null && listMarker.range.first <= 6) {
            val marker = listMarker.groups[1]!!.range
            val tokens = mutableListOf<Token>()
            if (marker.first > 0) tokens += Token(0, marker.first, TokenType.Plain)
            val end = marker.last + 1
            tokens += Token(marker.first, end, TokenType.Operator)
            var textStart = end
            while (textStart < line.length && line[textStart].isWhitespace()) textStart++
            return tokens + normalLineTokens(line.substring(textStart)).shifted(textStart)
        }

        return inlineTokens(line)
    }

    private fun inlineTokens(line: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var pos = 0
        while (pos < line.length) {
            var bestStart = -1
            var bestRule: InlineRule? = null
            var bestMatch: MatchResult? = null
            for (rule in INLINE_RULES) {
                val match = rule.regex.find(line, pos) ?: continue
                if (match.range.isEmpty()) continue
                if (bestStart == -1 || match.range.first < bestStart) {
                    bestStart = match.range.first
                    bestRule = rule
                    bestMatch = match
                }
            }
            val match = bestMatch
            val rule = bestRule
            if (match == null || rule == null) {
                tokens += Token(pos, line.length, TokenType.Plain)
                break
            }
            if (match.range.first > pos) {
                tokens += Token(pos, match.range.first, TokenType.Plain)
            }
            if (rule.type == LINK_TYPE) {
                emitLink(tokens, match.value, match.range.first)
            } else {
                tokens += Token(match.range.first, match.range.last + 1, rule.type)
            }
            pos = match.range.last + 1
        }
        return tokens
    }

    private fun emitLink(
        tokens: MutableList<Token>,
        text: String,
        start: Int,
    ) {
        var cursor = start
        val end = start + text.length
        if (text.startsWith("!")) {
            tokens += Token(cursor, cursor + 1, TokenType.Operator)
            cursor++
        }
        tokens += Token(cursor, cursor + 1, TokenType.Punctuation)
        cursor++
        val labelClose = text.indexOf(']', cursor - start)
        if (labelClose > cursor - start) {
            tokens += Token(cursor, start + labelClose, TokenType.Function)
        }
        cursor = start + labelClose + 1
        if (cursor < end && text[cursor - start] == '(') {
            tokens += Token(cursor, cursor + 1, TokenType.Punctuation)
            cursor++
        }
        if (end - 1 > cursor) {
            tokens += Token(cursor, end - 1, TokenType.String)
        }
        tokens += Token(end - 1, end, TokenType.Punctuation)
    }

    private fun List<Token>.shifted(offset: Int): List<Token> =
        map { Token(it.start + offset, it.end + offset, it.type) }

    private companion object {
        val FENCE = Regex("^\\s*(`{3,}|~{3,})")
        val ATX_HEADING = Regex("^\\s{0,3}(#{1,6})(?:\\s+|$)")
        val SETEXT = Regex("^\\s{0,3}=+\\s*$")
        val THEMATIC_BREAK = Regex("^\\s{0,3}(?:\\*\\s*){3,}$|^\\s{0,3}(?:-\\s*){3,}$|^\\s{0,3}(?:_\\s*){3,}$")
        val BLOCK_QUOTE = Regex("^\\s{0,3}(>+)\\s?")
        val LIST_MARKER = Regex("^\\s{0,3}((?:[-*+]|\\d+[.)]))\\s+")
        val LINK_TYPE = TokenType.Function

        val INLINE_RULES =
            listOf(
                InlineRule(Regex("(`+)(.*?)\\1"), TokenType.String),
                InlineRule(Regex("!?\\[[^\\]\\n]*\\]\\([^)\\n]*\\)"), LINK_TYPE),
                InlineRule(Regex("\\*\\*[^*\\n]+\\*\\*|__[^_\\n]+__"), TokenType.Type),
                InlineRule(Regex("~~[^~\\n]+~~"), TokenType.Comment),
                InlineRule(Regex("\\*[^*\\n]+\\*|_[^_\\n]+_"), TokenType.Annotation),
                InlineRule(Regex("<[^>\\n]+>"), TokenType.String),
            )
    }
}
