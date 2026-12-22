package zhiqiu.codeeditor.highlight

import zhiqiu.codeeditor.EditorLanguage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScriptSyntaxHighlighterTest {

    private fun batch() = createSyntaxHighlighter(EditorLanguage.Batch)

    private fun powerShell() = createSyntaxHighlighter(EditorLanguage.PowerShell)

    private fun List<Token>.textOf(
        type: TokenType,
        line: String,
    ): String? = firstOrNull { it.type == type }?.let { line.substring(it.start, it.end) }

    @Test
    fun batchCommentsLabelsAndVariables() {
        val highlighter = batch()

        val remLine = "REM 这是一行注释"
        assertEquals(remLine, highlighter.tokenize(remLine, null).first.textOf(TokenType.Comment, remLine))

        val colonLine = ":: 这也是注释"
        assertEquals(colonLine, highlighter.tokenize(colonLine, null).first.textOf(TokenType.Comment, colonLine))

        val labelLine = ":done"
        assertEquals(labelLine, highlighter.tokenize(labelLine, null).first.textOf(TokenType.Type, labelLine))

        val line = "@echo off && set NAME=%USERNAME%"
        val tokens = highlighter.tokenize(line, null).first
        assertEquals("@", tokens.textOf(TokenType.Operator, line))
        assertEquals("echo", tokens.textOf(TokenType.Keyword, line))
        assertTrue(tokens.any { it.type == TokenType.Parameter && line.substring(it.start, it.end) == "%USERNAME%" })
    }

    @Test
    fun batchPositionParametersAndNumbers() {
        val line = "if %1==10 goto :done"
        val tokens = batch().tokenize(line, null).first
        val keywords = tokens.filter { it.type == TokenType.Keyword }.map { line.substring(it.start, it.end) }
        assertEquals(listOf("if", "goto"), keywords)
        assertTrue(tokens.any { it.type == TokenType.Parameter && line.substring(it.start, it.end) == "%1" })
        assertTrue(tokens.any { it.type == TokenType.Number && line.substring(it.start, it.end) == "10" })
    }

    @Test
    fun powershellCmdletsVariablesAndOperators() {
        val line = "Get-ChildItem -Path \$env:TEMP | Where-Object { \$_.Length -gt 10 }"
        val tokens = powerShell().tokenize(line, null).first
        assertEquals("Get-ChildItem", tokens.textOf(TokenType.Function, line))
        assertEquals("Where-Object", tokens.filter { it.type == TokenType.Function }.map { line.substring(it.start, it.end) }.last())
        assertTrue(tokens.any { it.type == TokenType.Parameter && line.substring(it.start, it.end) == "\$env" })
        assertTrue(tokens.any { it.type == TokenType.Parameter && line.substring(it.start, it.end) == "\$_" })
        assertTrue(tokens.any { it.type == TokenType.Operator && line.substring(it.start, it.end) == "-gt" })
        assertEquals("10", tokens.textOf(TokenType.Number, line))
    }

    @Test
    fun powershellCommentsCrossLines() {
        val highlighter = powerShell()
        assertEquals("# 注释", highlighter.tokenize("# 注释", null).first.textOf(TokenType.Comment, "# 注释"))

        var state = highlighter.initial()
        val open = highlighter.tokenize("<# 开始", state)
        assertEquals(1, open.second.commentDepth)
        state = open.second

        val middle = highlighter.tokenize("仍在注释里", state)
        assertEquals(listOf(TokenType.Comment), middle.first.map { it.type })
        state = middle.second

        val closeLine = "结束 #> Write-Host 1"
        val close = highlighter.tokenize(closeLine, state)
        assertEquals(0, close.second.commentDepth)
        assertTrue(close.first.any { it.type == TokenType.Comment && closeLine.substring(it.start, it.end) == "结束 #>" })
        assertEquals("Write-Host", close.first.textOf(TokenType.Function, closeLine))
    }

    @Test
    fun powershellHereStringCrossLines() {
        val highlighter = powerShell()
        var state = highlighter.initial()
        val open = highlighter.tokenize("@\"", state)
        assertEquals("\"@", open.second.openString)
        state = open.second

        val body = highlighter.tokenize("内容 \$name", state)
        assertEquals(listOf(TokenType.String), body.first.map { it.type })
        state = body.second

        val close = highlighter.tokenize("\"@", state)
        assertEquals(0, close.second.commentDepth)
        assertNull(close.second.openString)
    }
}
