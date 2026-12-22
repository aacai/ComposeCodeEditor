package zhiqiu.codeeditor

/**
 * 编辑器支持的语言枚举。
 *
 * 每个语言关联一组文件扩展名，可通过 [fromExtension] 由扩展名推断语言；
 * 未知扩展名回退为 [PlainText]。语法高亮由对应 [SyntaxHighlighter] 实现驱动。
 */
enum class EditorLanguage(
    val extensions: List<String>,
) {
    Kotlin(listOf("kt", "kts")),
    Java(listOf("java")),
    Python(listOf("py")),
    JavaScript(listOf("js", "mjs", "cjs")),
    TypeScript(listOf("ts", "tsx")),
    JSON(listOf("json")),
    XML(listOf("xml", "plist")),
    HTML(listOf("html", "htm")),
    CSS(listOf("css")),
    C(listOf("c", "h")),
    CPlus(listOf("cpp", "cc", "cxx", "hpp")),
    Go(listOf("go")),
    Rust(listOf("rs")),
    Swift(listOf("swift")),
    Shell(listOf("sh", "bash", "zsh")),
    Batch(listOf("bat", "cmd")),
    PowerShell(listOf("ps1", "psm1", "psd1")),
    SQL(listOf("sql")),
    Markdown(listOf("md", "markdown")),
    Log(listOf("log", "logcat")),
    Ini(listOf("ini", "cfg", "conf", "prop", "strings")),
    Toml(listOf("toml")),
    Yaml(listOf("yml", "yaml")),
    Smali(listOf("smali")),
    PlainText(listOf("txt")),
    ;

    companion object {
        fun fromExtension(ext: String): EditorLanguage {
            val normalized = ext.lowercase().trimStart('.')
            return entries.firstOrNull { lang ->
                lang.extensions.contains(normalized)
            } ?: PlainText
        }

        /**
         * 由完整文件名（含点开头文件）推断语言。
         * 先匹配完整文件名，再回退到扩展名。
         *
         * 点开头文件（dotfile）的「后缀」其实是名字的一部分，例如：
         * - `.zshrc` / `.bashrc` / `.bash_history` / `.profile` / `.zprofile` → Shell
         * - `.gitconfig` / `.editorconfig` → INI
         * - `.gitignore` 等无对应语法的仍回退到后缀匹配（通常得到 PlainText）
         */
        fun fromFileName(fileName: String): EditorLanguage {
            if (fileName.isBlank()) return PlainText
            val lower = fileName.lowercase()
            val base = lower.substringAfterLast('/').substringAfterLast('\\')
            val knownName =
                when (base) {
                    ".bashrc", ".bash_profile", ".bash_login", ".bash_logout", ".bash_history",
                    ".zshrc", ".zprofile", ".zshenv", ".zlogin", ".zsh_history",
                    ".profile", ".kshrc", ".cshrc", ".tcshrc", ".inputrc", ".xinitrc",
                    ".xsession", -> Shell
                    ".gitconfig", ".editorconfig" -> Ini
                    else -> null
                }
            if (knownName != null) return knownName
            return fromExtension(base.substringAfterLast('.', ""))
        }
    }
}

val EditorLanguage.displayName: String
    get() =
        when (this) {
            EditorLanguage.Kotlin -> "Kotlin"
            EditorLanguage.Java -> "Java"
            EditorLanguage.Python -> "Python"
            EditorLanguage.JavaScript -> "JavaScript"
            EditorLanguage.TypeScript -> "TypeScript"
            EditorLanguage.JSON -> "JSON"
            EditorLanguage.XML -> "XML"
            EditorLanguage.HTML -> "HTML"
            EditorLanguage.CSS -> "CSS"
            EditorLanguage.C -> "C"
            EditorLanguage.CPlus -> "C++"
            EditorLanguage.Go -> "Go"
            EditorLanguage.Rust -> "Rust"
            EditorLanguage.Swift -> "Swift"
            EditorLanguage.Shell -> "Shell"
            EditorLanguage.Batch -> "Batch"
            EditorLanguage.PowerShell -> "PowerShell"
            EditorLanguage.SQL -> "SQL"
            EditorLanguage.Markdown -> "Markdown"
            EditorLanguage.Log -> "Log"
            EditorLanguage.Ini -> "INI"
            EditorLanguage.Toml -> "TOML"
            EditorLanguage.Yaml -> "YAML"
            EditorLanguage.Smali -> "Smali"
            EditorLanguage.PlainText -> "Text"
        }
