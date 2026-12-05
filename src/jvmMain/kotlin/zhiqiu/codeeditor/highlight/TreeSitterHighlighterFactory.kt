package zhiqiu.codeeditor.highlight

import zhiqiu.codeeditor.EditorLanguage

internal actual fun createTreeSitterHighlighter(language: EditorLanguage): IncrementalSyntaxHighlighter? =
    if (KtreesitterBackend.supports(language)) {
        TreeSitterSyntaxHighlighter(language, KtreesitterBackend)
    } else {
        null
    }
