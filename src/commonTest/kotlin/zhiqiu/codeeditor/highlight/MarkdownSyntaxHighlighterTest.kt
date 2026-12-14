package zhiqiu.codeeditor.highlight

import zhiqiu.codeeditor.EditorLanguage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MarkdownSyntaxHighlighterTest {
    private fun create() = createSyntaxHighlighter(EditorLanguage.Markdown)

    @Test
    fun headingQuoteAndListUseStructureTokens() {
        val highlighter = create()

        val headingLine = "# 标题"
        val heading = highlighter.tokenize(headingLine, null).first
        assertTrue(heading.any { it.type == TokenType.Punctuation && headingLine.substring(it.start, it.end) == "#" })
        assertTrue(heading.any { it.type == TokenType.Keyword && headingLine.substring(it.start, it.end).trim() == "标题" })

        val quoteLine = "> 引用"
        val quote = highlighter.tokenize(quoteLine, null).first
        assertTrue(quote.any { it.type == TokenType.Comment && quoteLine.substring(it.start, it.end) == ">" })

        val listLine = "- 项目"
        val list = highlighter.tokenize(listLine, null).first
        assertTrue(list.any { it.type == TokenType.Operator && listLine.substring(it.start, it.end) == "-" })
    }

    @Test
    fun inlineEmphasisCodeAndLinkAreColored() {
        val line = "**粗体** [链接](https://example.com) `code` ~~删除~~"
        val tokens = create().tokenize(line, null).first

        assertEquals("**粗体**", tokens.textOf(TokenType.Type, line))
        assertEquals("链接", tokens.textOf(TokenType.Function, line))
        assertEquals(listOf("https://example.com", "`code`"), tokens.textsOf(TokenType.String, line))
        assertEquals("~~删除~~", tokens.textOf(TokenType.Comment, line))
    }

    @Test
    fun fencedCodeBlockKeepsStateAcrossLines() {
        val highlighter = create()
        var state = highlighter.initial()

        val open = highlighter.tokenize("```kotlin", state)
        state = open.second
        assertEquals("```", state.openString)

        val bodyLine = "val x = 1"
        val body = highlighter.tokenize(bodyLine, state)
        state = body.second
        assertEquals(listOf(TokenType.String), body.first.map { it.type })
        assertEquals("```", state.openString)

        val close = highlighter.tokenize("```", state)
        assertNull(close.second.openString)
    }

    private fun List<Token>.textOf(
        type: TokenType,
        line: String,
    ): String? =
        firstOrNull { it.type == type }?.let { line.substring(it.start, it.end) }

    private fun List<Token>.textsOf(
        type: TokenType,
        line: String,
    ): List<String> =
        filter { it.type == type }.map { line.substring(it.start, it.end) }
}
