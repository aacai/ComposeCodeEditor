package zhiqiu.codeeditor.highlight

import zhiqiu.codeeditor.EditorLanguage
import zhiqiu.codeeditor.text.EditDelta
import zhiqiu.codeeditor.text.InvalLines

/**
 * 可增量失效的高亮器（Tree-sitter 等接入点）。
 * 默认实现仍走逐行正则；替换 [SyntaxHighlighterRegistry.provider] 即可挂真解析器。
 */
interface IncrementalSyntaxHighlighter : SyntaxHighlighter {
    fun invalForEdit(delta: EditDelta): InvalLines = delta.toInvalLines()
}

class RegexIncrementalHighlighter(
    private val inner: SyntaxHighlighter,
) : IncrementalSyntaxHighlighter {
    override fun tokenize(
        line: String,
        prevState: HighlightState?,
    ): Pair<List<Token>, HighlightState> = inner.tokenize(line, prevState)

    override fun initial(): HighlightState = inner.initial()
}

object IncrementalHighlighterProvider : SyntaxHighlighterProvider {
    override fun create(language: EditorLanguage): SyntaxHighlighter {
        // XML/HTML（含 .plist）走专用手写高亮器：Tree-sitter 的节点类型映射对这类标记语言
        // 覆盖不全（plist 的 dict/key/string 等节点映射不上），会「宁可漏上色」导致几乎无高亮。
        // 专用实现逐行处理标签名/命名空间/属性/字符串/注释，对 plist 与 Android XML 都稳定。
        if (language == EditorLanguage.XML || language == EditorLanguage.HTML) {
            return RegexIncrementalHighlighter(createSyntaxHighlighter(language))
        }
        // YAML 走专用逐行高亮器：键/值/注释/文档标记/锚点都有明确 token 映射，
        // 比 Tree-sitter 的通用节点名映射更稳定；也避免 Android 无 grammar 时
        // 被包装成文档级高亮器后 parseDocument 恒失败、视口完全没有 token。
        if (language == EditorLanguage.Yaml) {
            return RegexIncrementalHighlighter(createSyntaxHighlighter(language))
        }
        // Markdown 用专用逐行高亮器：标题/引用/列表/代码块/链接/强调的 token 映射
        // 比 tree-sitter 通用节点名更贴合编辑器主题，且各端行为一致。
        if (language == EditorLanguage.Markdown) {
            return RegexIncrementalHighlighter(createSyntaxHighlighter(language))
        }
        // 其它语言桌面返回真 Tree-sitter 高亮器；平台无对应 grammar 时返回 null，
        // 这里回退逐行正则高亮，编辑器行为不变。
        val ts = createTreeSitterHighlighter(language)
        if (ts != null) return ts
        return RegexIncrementalHighlighter(createSyntaxHighlighter(language))
    }
}
