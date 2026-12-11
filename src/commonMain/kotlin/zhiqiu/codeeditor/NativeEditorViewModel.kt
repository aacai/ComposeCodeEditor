package zhiqiu.codeeditor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import zhiqiu.codeeditor.buffer.ChunkedLineBuffer
import zhiqiu.codeeditor.text.AutoClosePairs
import zhiqiu.codeeditor.text.CodeFolding
import zhiqiu.codeeditor.text.DocumentFormatter
import zhiqiu.codeeditor.text.EditDelta
import zhiqiu.codeeditor.text.EditOp
import zhiqiu.codeeditor.text.EnterIndent
import zhiqiu.codeeditor.text.Indent
import zhiqiu.codeeditor.text.LexicalError
import zhiqiu.codeeditor.text.LineSeparator
import zhiqiu.codeeditor.highlight.BackgroundLexWorker
import zhiqiu.codeeditor.highlight.DocumentSyntaxHighlighter
import zhiqiu.codeeditor.highlight.HighlightCache
import zhiqiu.codeeditor.buffer.ILineBuffer
import zhiqiu.codeeditor.buffer.LargeFileStrategy
import zhiqiu.codeeditor.buffer.LineBuffer
import zhiqiu.codeeditor.buffer.LineBufferFactory
import zhiqiu.codeeditor.buffer.PerformanceMode
import zhiqiu.codeeditor.render.RenderPlan
import zhiqiu.codeeditor.text.SelectionRange
import zhiqiu.codeeditor.highlight.SyntaxHighlighter
import zhiqiu.codeeditor.highlight.SyntaxHighlighterRegistry
import zhiqiu.codeeditor.text.UndoManager
import zhiqiu.codeeditor.text.WordBoundary

private const val OPENING_VIEWPORT_LINES = 48

private const val MAX_SEARCH_MATCHES = 5_000

private const val CURSOR_MIRROR_SYNC_DELAY_MS = 100L

private const val SEPARATOR_PROBE_LINES = 64

private const val LEXICAL_DIAGNOSE_DEBOUNCE_MS = 250L

private const val LEXICAL_DIAGNOSE_MAX_CHARS = 512 * 1024

/** 诊断坐标是 0 基的，讲给人听要换成 1 基。 */
private fun LexicalError.readablePosition(): String = "第 ${line + 1} 行 第 ${column + 1} 列：$message"

/**
 * 编辑器核心视图模型，承载文本编辑、光标、选区、语法高亮、搜索、撤销/重做与文件读写等全部逻辑。
 *
 * 通过 [state]（StateFlow<NativeEditorState>）向 UI 暴露不可变状态快照，
 * 通过 [uiEvents] 发送轻量提示（如保存结果）。UI 统一通过 [onEvent] 派发 [NativeEditorEvent]，
 * 所有处理逻辑在 [onEvent] 内做统一异常捕获，异常降级后暴露到 UI 而非导致进程崩溃。
 *
 * 实现要点：
 * - 构造注入的 [defaultDispatcher]/[ioDispatcher] 默认 Dispatchers.Default/IO，测试可替换以确定性等待。
 * - [cursor] 是光标热路径快照，结构性变更会取消其去抖镜像同步（见 [scheduleCursorMirrorSync]）。
 * - 后台任务（高亮/搜索/折叠/光标镜像）发起新任务前先取消上一次，避免竞态与重复扫描。
 * - 拖选期间以 selectionGestureAnchor 冻结锚点，避免跨行拖拽时选区两端对调乱跳。
 */
class NativeEditorViewModel(
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val fileBridge: EditorFileBridge = EditorFileBridge,
) : ViewModel() {
    private val _state = MutableStateFlow(NativeEditorState(content = LineBuffer()))
    val state: StateFlow<NativeEditorState> = _state.asStateFlow()

    val cursor = EditorCursorState()

    private var cursorSyncJob: Job? = null

    private val _uiEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val uiEvents: SharedFlow<String> = _uiEvents.asSharedFlow()

    private val undoManager = UndoManager()
    private val fileSystem = FileSystem.SYSTEM

    private var selectionGestureAnchor: Pair<Int, Int>? = null

    private var highlighter: SyntaxHighlighter =
        SyntaxHighlighterRegistry.resolve(EditorLanguage.PlainText)
    var highlightCache: HighlightCache = HighlightCache(highlighter)

    private var highlightJob: Job? = null

    private var searchJob: Job? = null

    private var foldJob: Job? = null

    private var languageSwitchJob: Job? = null

    private var pendingFilePath: String? = null

    private var pendingSession: EditorSession? = null

    private var sourceApkPath: String? = null
    private var sourceEntryName: String? = null

    init {
        observeLexicalErrors()
    }

    /**
     * 结构性错误（JSON 少个 `}`、XML 标签不配对）是逐行词法器看不出来的，只能整篇解析。
     * 这里盯住内容修订号：输入停歇后在后台解析一次，把出错坐标交给高亮缓存就地标红。
     */
    @OptIn(FlowPreview::class)
    private fun observeLexicalErrors() {
        viewModelScope.launch {
            _state
                .distinctUntilChanged { previous, next ->
                    previous.content === next.content &&
                        previous.contentRevision == next.contentRevision &&
                        previous.language == next.language &&
                        previous.performanceMode.enableSyntaxHighlight == next.performanceMode.enableSyntaxHighlight
                }
                .debounce(LEXICAL_DIAGNOSE_DEBOUNCE_MS)
                .collect { snapshot -> markLexicalError(snapshot) }
        }
    }

    private suspend fun markLexicalError(snapshot: NativeEditorState) {
        // 基线体积先拦一道：取全文是主线程上的 O(n) 拼接，加载大文件后不该每次停笔都拼一遍
        val diagnosable =
            DocumentFormatter.supports(snapshot.language) &&
                snapshot.performanceMode.enableSyntaxHighlight &&
                snapshot.originalText.length <= LEXICAL_DIAGNOSE_MAX_CHARS
        val error = if (diagnosable) diagnoseDocument(snapshot) else null
        if (highlightCache.setLexicalError(error)) {
            _state.value =
                _state.value.copy(
                    highlightVersion = _state.value.highlightVersion + 1,
                )
        }
    }

    private suspend fun diagnoseDocument(snapshot: NativeEditorState): LexicalError? {
        // 全文只能在主线程取：行缓冲会被输入实时改写，后台读它就是并发读一个正在变的 List，
        // 正是「切换语言 / 预览时输入崩溃」那一类竞争。拿到不可变 String 后才交给后台解析。
        val text = snapshot.content.getText()
        if (text.length > LEXICAL_DIAGNOSE_MAX_CHARS) return null
        val parsed =
            withContext(defaultDispatcher) {
                runCatching {
                    DocumentFormatter.diagnose(text, snapshot.language)?.anchorToText(text)
                }.getOrNull()
            }
        // 解析期间用户又改了内容或换了语言：这一版结论已经过期，交给下一个去抖周期
        return if (isDiagnoseSnapshotCurrent(snapshot)) parsed else null
    }

    /**
     * 快照是否仍然代表当前文档。
     * 逐行编辑是原地改同一个 [ILineBuffer]，只比对象引用看不出来，必须连修订号一起比。
     */
    private fun isDiagnoseSnapshotCurrent(snapshot: NativeEditorState): Boolean {
        val current = _state.value
        return current.content === snapshot.content &&
            current.contentRevision == snapshot.contentRevision &&
            current.language == snapshot.language
    }

    /** 设置当前文件的来源 APK 信息（来自 APK 内 XML 时由编辑器传入）。 */
    fun setSourceContext(apkPath: String?, entryName: String?) {
        sourceApkPath = apkPath
        sourceEntryName = entryName
        val current = _state.value
        if (current.sourceApkPath == apkPath && current.sourceEntryName == entryName) return
        stagedArchiveContent = null
        _state.value = current.copy(
            sourceApkPath = apkPath,
            sourceEntryName = entryName,
        )
    }

    fun onEvent(event: NativeEditorEvent) {
        // 统一异常捕获：任何同步 handler 抛出的异常都不再直接崩溃进程，
        // 而是降级并把「异常类型 + 消息 + 精简堆栈」暴露到 UI，方便定位与上报。
        try {
            dispatchEvent(event)
        } catch (t: Throwable) {
            reportError(event::class.simpleName ?: "Unknown", t)
        }
    }

    private fun dispatchEvent(event: NativeEditorEvent) {
        // 降级模式（MINIMAL）整体停用搜索：在大文件入口拦下，免得面板打开后再全文扫一遍。
        // CloseSearch 不在受限集合里，Esc 任何时候都能收起已打开的面板。
        if (event.isSearchEvent() && !_state.value.performanceMode.enableSearch) {
            if (event is NativeEditorEvent.OpenSearch) {
                _uiEvents.tryEmit("文件过大，已禁用搜索")
            }
            return
        }
        when (event) {
            is NativeEditorEvent.ContentChanged -> {
                handleContentChanged(event.newText)
            }

            is NativeEditorEvent.LineContentChanged -> {
                handleLineContentChanged(event.lineIndex, event.newLineText)
            }

            is NativeEditorEvent.SyncBlock -> {
                handleSyncBlock(event)
            }

            is NativeEditorEvent.CursorMoved -> {
                handleCursorMoved(event.line, event.column)
            }

            is NativeEditorEvent.EnterPressed -> {
                handleEnterKey(event.line, event.column)
            }

            is NativeEditorEvent.LanguageChanged -> {
                handleLanguageChanged(event.language)
            }

            is NativeEditorEvent.SearchQueryChanged -> {
                handleSearchQueryChanged(event.query)
            }

            is NativeEditorEvent.ToggleWordWrap -> {
                handleToggleWordWrap()
            }

            is NativeEditorEvent.OutdentCurrentLine -> {
                handleOutdentCurrentLine()
            }

            is NativeEditorEvent.DismissOverlay -> {
                handleDismissOverlay()
            }

            is NativeEditorEvent.Undo -> {
                handleUndo()
            }

            is NativeEditorEvent.Redo -> {
                handleRedo()
            }

            is NativeEditorEvent.LoadFile -> {
                handleLoadFile(event.path, event.session)
            }

            is NativeEditorEvent.FontSizeChanged -> {
                handleFontSizeChanged(event.size)
            }
            is NativeEditorEvent.FontFamilyChanged -> {
                handleFontFamilyChanged(event.fontFamilyId)
            }

            is NativeEditorEvent.TabSizeChanged -> {
                handleTabSizeChanged(event.size)
            }

            is NativeEditorEvent.LineSeparatorChanged -> {
                handleLineSeparatorChanged(event.separator)
            }

            NativeEditorEvent.FormatDocument -> {
                handleFormatDocument()
            }

            is NativeEditorEvent.SelectionStarted -> {
                handleSelectionStarted(event.line, event.col)
            }

            is NativeEditorEvent.SelectionUpdated -> {
                handleSelectionUpdated(event.line, event.col)
            }

            is NativeEditorEvent.SelectWord -> {
                handleSelectWord(event.line, event.col)
            }

            is NativeEditorEvent.SelectionHandleDragged -> {
                handleSelectionHandleDragged(
                    event.anchorLine,
                    event.anchorCol,
                    event.dragLine,
                    event.dragCol,
                )
            }

            is NativeEditorEvent.SelectionBoxChanged -> {
                handleSelectionBoxChanged(
                    event.anchorLine,
                    event.anchorCol,
                    event.focusLine,
                    event.focusCol,
                )
            }

            is NativeEditorEvent.SelectionCleared -> {
                handleSelectionCleared()
            }

            is NativeEditorEvent.SelectAll -> {
                handleSelectAll()
            }

            is NativeEditorEvent.SelectLine -> {
                handleSelectLine(event.line)
            }

            is NativeEditorEvent.ToggleReadOnly -> {
                handleToggleReadOnly()
            }

            is NativeEditorEvent.Recompile -> {
                handleRecompile()
            }

            is NativeEditorEvent.Save -> {
                handleSave()
            }

            is NativeEditorEvent.RenameFile -> {
                handleRenameFile(event.name)
            }

            is NativeEditorEvent.SaveAs -> {
                handleSaveAs(event.path)
            }

            is NativeEditorEvent.CutSelection -> {
                handleDeleteSelection()
            }

            is NativeEditorEvent.DeleteSelection -> {
                handleDeleteSelection()
            }

            is NativeEditorEvent.CutCurrentLine -> {
                handleCutCurrentLine()
            }

            is NativeEditorEvent.BackspaceAtLineStart -> {
                handleBackspaceAtLineStart()
            }

            is NativeEditorEvent.PasteSelection -> {
                handlePasteSelection(event.text)
            }

            is NativeEditorEvent.DismissError -> {
                _state.value = _state.value.copy(error = null)
            }

            is NativeEditorEvent.ConfirmLoadLargeFile -> {
                handleConfirmLoadLargeFile()
            }

            is NativeEditorEvent.CancelLoadLargeFile -> {
                handleCancelLoadLargeFile()
            }

            is NativeEditorEvent.OpenSearch -> handleOpenSearch()
            is NativeEditorEvent.CloseSearch -> handleCloseSearch()
            is NativeEditorEvent.ToggleReplace -> {
                _state.value = _state.value.copy(isReplaceExpanded = !_state.value.isReplaceExpanded)
            }
            is NativeEditorEvent.ReplaceQueryChanged -> {
                _state.value = _state.value.copy(replaceQuery = event.query)
            }
            is NativeEditorEvent.SearchNext -> handleSearchNavigate(+1)
            is NativeEditorEvent.SearchPrev -> handleSearchNavigate(-1)
            is NativeEditorEvent.ReplaceNext -> handleReplaceNext()
            is NativeEditorEvent.ReplaceAll -> handleReplaceAll()
            is NativeEditorEvent.SearchOptionToggled -> handleSearchOptionToggled(event.option)
            is NativeEditorEvent.GoToLine -> handleGoToLine(event.line)
            is NativeEditorEvent.ToggleFold -> handleToggleFold(event.startLine)
        }
    }

    /** 属于「搜索/替换」语义的事件集合，性能降级时整体受限。 */
    private fun NativeEditorEvent.isSearchEvent(): Boolean =
        this is NativeEditorEvent.OpenSearch ||
            this is NativeEditorEvent.SearchQueryChanged ||
            this is NativeEditorEvent.SearchNext ||
            this is NativeEditorEvent.SearchPrev ||
            this is NativeEditorEvent.ToggleReplace ||
            this is NativeEditorEvent.ReplaceQueryChanged ||
            this is NativeEditorEvent.ReplaceNext ||
            this is NativeEditorEvent.ReplaceAll ||
            this is NativeEditorEvent.SearchOptionToggled

    /**
     * 判断当前内容是否相对基线（已加载 / 已保存）发生改动。
     * 用内容对比而非依赖 isModified 自身历史值，避免撤销回原始内容后仍残留「未保存」标记。
     */
    private fun isContentModified(state: NativeEditorState = _state.value): Boolean =
        isModifiedAgainst(state)

    /**
     * 当前内容相对基线是否已改动：文本按 LF 归一后比对，风格单独比对。
     * 只切 LF/CRLF 也算改动，否则保存后直接关闭会丢掉风格变更。
     *
     * 长度 + 内容摘要先拦：两者都是运行中增量维护的 O(1) 量，对不上即已改动，
     * 不必拼全文；都对上只说明「大概率回到基线」——基线文本没捕获时（大文件按块
     * 加载，不落全文基线）摘要即结论，捕获了则整篇精确比对一次，挡掉摘要碰撞，
     * 保证撤销回原稿能精确落回「未改动」。
     */
    private fun isModifiedAgainst(state: NativeEditorState): Boolean {
        if (state.lineSeparator != state.originalLineSeparator) return true
        val content = state.content
        if (content.getLength() != state.baselineLength) return true
        if (content.contentDigest() != state.baselineDigest) return true
        if (state.originalText.isEmpty()) return false
        return LineSeparator.normalize(content.getText()) != state.originalText
    }

    /** 统一错误上报：把异常信息（类型 + 消息 + 前几行堆栈）写入 state.error，供 UI 展示。 */
    private fun reportError(
        where: String,
        t: Throwable,
    ) {
        val trace =
            t
                .stackTraceToString()
                .lineSequence()
                .take(6)
                .joinToString("\n")
        _state.value =
            _state.value.copy(
                error = "编辑器异常[$where] ${t::class.simpleName}: ${t.message}\n$trace",
            )
    }

    private fun handleContentChanged(newText: String) {
        highlightJob?.cancel()
        val currentState = _state.value
        val oldText = currentState.content.getText()
        if (oldText == newText) return
        val newContent = LineBufferFactory.create(newText)
        highlightCache.rebuild(newContent.getLines())
        undoManager.push(EditOp.ReplaceAll(oldText, newText))
        _state.value =
            currentState.copy(
                content = newContent,
                isModified = true,
                highlightVersion = currentState.highlightVersion + 1,
                contentRevision = currentState.contentRevision + 1,
                lastEditDelta = null,
                canUndo = undoManager.canUndo,
                canRedo = undoManager.canRedo,
            )
        scheduleFoldRefresh()
        // 整篇换过：命中没有增量信息可用，防抖后整篇重扫
        scheduleSearchRescan()
        // 文档级高亮（Tree-sitter）随之整篇重解析
        startIncrementalHighlight(newContent.getLines())
    }

    /** 行级 splice：把 [start, start+replaceCount) 替换为 [inserted]；replaceCount=0 即插入。 */
    private fun applyBlockSplice(
        lines: List<String>,
        start: Int,
        replaceCount: Int,
        inserted: List<String>,
    ): List<String> {
        val s = start.coerceIn(0, lines.size)
        val out = ArrayList<String>(lines.size - replaceCount + inserted.size)
        out.addAll(lines.subList(0, s))
        out.addAll(inserted)
        out.addAll(lines.subList((s + replaceCount).coerceAtMost(lines.size), lines.size))
        return out
    }

    /** 原地块替换，避免粘贴/撤销时整篇拷贝成新缓冲。 */
    private fun spliceLinesInPlace(
        content: ILineBuffer,
        start: Int,
        replaceCount: Int,
        inserted: List<String>,
    ) {
        val s = start.coerceIn(0, content.lineCount)
        val remove = replaceCount.coerceIn(0, content.lineCount - s)
        when {
            remove == 0 && inserted.isEmpty() -> return
            remove == 0 -> {
                inserted.forEachIndexed { i, line -> content.insertLine(s + i, line) }
            }
            inserted.isEmpty() -> {
                repeat(remove) { content.deleteLine(s) }
            }
            remove == inserted.size -> {
                for (i in inserted.indices) content.setLine(s + i, inserted[i])
            }
            remove < inserted.size -> {
                for (i in 0 until remove) content.setLine(s + i, inserted[i])
                for (i in remove until inserted.size) content.insertLine(s + i, inserted[i])
            }
            else -> {
                for (i in inserted.indices) content.setLine(s + i, inserted[i])
                repeat(remove - inserted.size) { content.deleteLine(s + inserted.size) }
            }
        }
    }

    /**
     * 整块同步推送：单次 splice + [EditDelta] 局部高亮（NFR-001），
     * 压入一个 [EditOp.Block]（仅存块内行，FR-007/NFR-002）。
     */
    private fun handleSyncBlock(e: NativeEditorEvent.SyncBlock) {
        highlightJob?.cancel()
        val currentState = _state.value
        val lines = currentState.content.getLines()
        val oldSlice =
            if (e.replaceCount > 0) {
                lines
                    .subList(e.targetStart, (e.targetStart + e.replaceCount).coerceAtMost(lines.size))
                    .toList()
            } else {
                emptyList()
            }
        spliceLinesInPlace(currentState.content, e.targetStart, e.replaceCount, e.newLines)
        val newLines = currentState.content.getLines()
        val delta = EditDelta.replaceLines(e.targetStart, e.replaceCount, e.newLines.size)
        undoManager.push(EditOp.Block(oldSlice, e.newLines, e.targetStart, e.replaceCount))
        _state.value =
            currentState.copy(
                isModified = isModifiedAgainst(currentState),
                highlightVersion = currentState.highlightVersion + 1,
                contentRevision = currentState.contentRevision + 1,
                lastEditDelta = delta,
                canUndo = undoManager.canUndo,
                canRedo = undoManager.canRedo,
            )
        afterEditDelta(delta, newLines)
    }

    /** 局部失效高亮；文档级（Tree-sitter）必重解析，逐行模式脊未满才 warm。 */
    private fun refreshHighlightAfterEdit(
        delta: EditDelta,
        lines: List<String>,
    ) {
        highlightCache.applyDelta(delta, lines)
        val doc = highlighter as? DocumentSyntaxHighlighter
        if (doc != null) {
            startDocumentParse(doc, lines, delta)
            return
        }
        if (highlightCache.getStateReadyUpTo() < lines.size) {
            startIncrementalHighlight(lines)
        }
    }

    /**
     * 编辑后唯一副作用总线：高亮 → 搜索命中 → 可选折叠。
     * 必须在 [NativeEditorState.contentRevision] / [NativeEditorState.lastEditDelta] 已写入之后调用，
     * 这样文档级解析才能认准当前修订号（避免解析完成时被误判为过期）。
     */
    private fun afterEditDelta(
        delta: EditDelta,
        lines: List<String>,
        refreshFolds: Boolean = true,
    ) {
        refreshHighlightAfterEdit(delta, lines)
        updateSearchMatchesAfterDelta(delta, lines)
        if (refreshFolds) scheduleFoldRefresh()
    }

    private fun handleLineContentChanged(
        lineIndex: Int,
        newLineText: String,
    ) {
        highlightJob?.cancel()
        val currentState = _state.value
        if (lineIndex !in 0 until currentState.content.lineCount) return
        val oldText = currentState.content.getLine(lineIndex)
        if (oldText == newLineText) return
        // LineContentChanged 先于对应 CursorMoved 到达，这里读到的还是编辑前的位置。
        // 单行选区存在时键入落在选区上，配对判据不适用，改走包裹/覆盖判定。
        val selectedOnLine =
            currentState.selection?.normalize()?.takeIf {
                it.startLine == it.endLine && it.startLine == lineIndex
            }
        val replaceStart = selectedOnLine?.startCol?.coerceAtMost(oldText.length) ?: cursor.column
        val replaceEnd = selectedOnLine?.endCol?.coerceAtMost(oldText.length) ?: cursor.column
        val wrapped =
            selectedOnLine?.let {
                AutoClosePairs.surroundSelection(oldText, replaceStart, replaceEnd, newLineText)
            }
        val pairEdit =
            if (selectedOnLine == null) {
                AutoClosePairs.apply(oldText, newLineText, cursor.column)
            } else {
                null
            }
        val finalText = wrapped?.line ?: pairEdit?.line ?: newLineText
        if (oldText == finalText) return
        currentState.content.setLine(lineIndex, finalText)
        val lines = currentState.content.getLines()
        val delta = EditDelta.singleLine(lineIndex)
        // 行级增量：仅记录被替换的那一行，避免每次按键存储整份文件（大文件 OOM 闪退根因）
        undoManager.push(EditOp.Single(lineIndex, oldText, finalText, replaceStart))
        var next =
            currentState.copy(
                highlightVersion = currentState.highlightVersion + 1,
                contentRevision = currentState.contentRevision + 1,
                lastEditDelta = delta,
                canUndo = undoManager.canUndo,
                canRedo = undoManager.canRedo,
            )
        when {
            // 包裹成功：选中的仍是原文本，接着敲可以整体再换一次（CodeMirror 行为）
            wrapped != null -> {
                syncCursorNow(lineIndex, wrapped.selectionEnd)
                next =
                    next.copy(
                        selection = SelectionRange(lineIndex, wrapped.selectionStart, lineIndex, wrapped.selectionEnd),
                        cursorLine = lineIndex,
                        cursorColumn = wrapped.selectionEnd,
                    )
            }
            // 选区被普通字符覆盖：选区已经不在了，光标落到写入内容之后
            selectedOnLine != null -> {
                val typed = newLineText.length - oldText.length + (replaceEnd - replaceStart)
                val caret = (replaceStart + typed).coerceAtLeast(0)
                syncCursorNow(lineIndex, caret)
                next = next.copy(selection = null, cursorLine = lineIndex, cursorColumn = caret)
            }
        }
        // 是否改动按内容精确判（长度/摘要是 O(1) 快路径）：改一个字又删掉不该残留「未保存」
        next = next.copy(isModified = isModifiedAgainst(next))
        _state.value = next
        // 括号 / import 相关改动才重算折叠，避免每个字符都扫全文件
        val needFolds =
            finalText.any { it == '{' || it == '}' } ||
                oldText.any { it == '{' || it == '}' } ||
                finalText.trimStart().startsWith("import") ||
                oldText.trimStart().startsWith("import")
        afterEditDelta(delta, lines, refreshFolds = needFolds)
    }

    private fun handleCursorMoved(
        line: Int,
        column: Int,
    ) {
        val maxCol = if (line in 0 until _state.value.content.lineCount) {
            _state.value.content.getLine(line).length
        } else {
            0
        }
        val newLine = line.coerceIn(0, (_state.value.content.lineCount - 1).coerceAtLeast(0))
        val newCol = column.coerceIn(0, maxCol)
        // 热路径：只写 snapshot state，不 copy 整个 NativeEditorState；镜像去抖同步
        cursor.line = newLine
        cursor.column = newCol
        scheduleCursorMirrorSync()
    }

    /** 热路径镜像去抖：连续移动光标时合并为最后一次同步进 StateFlow。 */
    private fun scheduleCursorMirrorSync() {
        cursorSyncJob?.cancel()
        cursorSyncJob = viewModelScope.launch {
            delay(CURSOR_MIRROR_SYNC_DELAY_MS)
            _state.value = _state.value.copy(cursorLine = cursor.line, cursorColumn = cursor.column)
        }
    }

    /**
     * 结构性变更（回车/撤销/粘贴/选区/跳转等）：holder 立即写入；
     * 镜像由调用方随本次 `copy(cursorLine=…, cursorColumn=…)` 写入，故取消挂起的去抖任务。
     */
    private fun syncCursorNow(
        line: Int,
        column: Int,
    ) {
        cursorSyncJob?.cancel()
        cursorSyncJob = null
        cursor.line = line
        cursor.column = column
    }

    /** 结构性变更通用收口：把刚写入 StateFlow 的镜像光标同步回 holder。 */
    private fun syncCursorFromState() {
        syncCursorNow(_state.value.cursorLine, _state.value.cursorColumn)
    }

    /**
     * 回车拆行：新行继承当前行缩进，光标前是开括号（Python 还含 `:`）时再进一级，
     * 详见 [EnterIndent]。高亮走 [EditDelta] 局部失效。
     */
    private fun handleEnterKey(
        line: Int,
        column: Int,
    ) {
        val currentState = _state.value
        if (line < 0 || line >= currentState.content.lineCount) return
        val current = currentState.content.getLine(line)
        val split = EnterIndent.split(
            line = current,
            column = column,
            tabSize = currentState.tabSize,
            indentAfterColon = currentState.language == EditorLanguage.Python,
        )
        currentState.content.setLine(line, split.originalLine)
        split.appendedLines.forEachIndexed { offset, text ->
            currentState.content.insertLine(line + 1 + offset, text)
        }
        val newLines = currentState.content.getLines()
        val delta =
            EditDelta.replaceLines(
                startLine = line,
                oldLineCount = 1,
                newLineCount = 1 + split.appendedLines.size,
            )
        undoManager.push(
            EditOp.Enter(
                lineIndex = line,
                oldText = current,
                left = split.originalLine,
                newLines = split.appendedLines,
                cursorLineOffset = split.cursorLineOffset,
                cursorColumn = split.cursorColumn,
            ),
        )
        val cursorLine = line + split.cursorLineOffset
        syncCursorNow(cursorLine, split.cursorColumn)
        _state.value =
            currentState.copy(
                cursorLine = cursorLine,
                cursorColumn = split.cursorColumn,
                isModified = true,
                highlightVersion = currentState.highlightVersion + 1,
                contentRevision = currentState.contentRevision + 1,
                lastEditDelta = delta,
                canUndo = undoManager.canUndo,
                canRedo = undoManager.canRedo,
            )
        afterEditDelta(delta, newLines)
    }

    private fun handleLanguageChanged(language: EditorLanguage) {
        highlightJob?.cancel()
        foldJob?.cancel()
        languageSwitchJob?.cancel()
        val current = _state.value
        val lines = current.content.getLines()
        // 高亮器创建 + 缓存重置保持同步：语言状态与缓存对 UI/测试立即可用。
        // 缓存重置不再逐行预分配（见 HighlightCache.resetForLanguageSwitch），主线程只做 O(1) clear。
        highlighter = SyntaxHighlighterRegistry.resolve(language)
        highlightCache.resetForLanguageSwitch(highlighter, lines.size)
        _state.value =
            current.copy(
                language = language,
                highlightVersion = current.highlightVersion + 1,
                canUndo = undoManager.canUndo,
                canRedo = undoManager.canRedo,
            )
        // 其余重活挪后台：全文 token 化 + 折叠区间扫描，避免切语言瞬间掉帧。
        languageSwitchJob =
            viewModelScope.launch(defaultDispatcher) {
                try {
                    startIncrementalHighlight(lines)
                    refreshFoldsAfterLanguageSwitch(lines, language)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    reportError("LanguageSwitch", t)
                }
            }
    }

    /** 后台算折叠区间，回主线程只做一次状态写入；语言切换时用新语言检测。 */
    private suspend fun refreshFoldsAfterLanguageSwitch(
        lines: List<String>,
        language: EditorLanguage,
    ) {
        val state = _state.value
        if (!state.performanceMode.enableCodeFolding) {
            if (state.foldRegions.isNotEmpty() || state.collapsedFolds.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    _state.value = _state.value.copy(foldRegions = emptyList(), collapsedFolds = emptySet())
                }
            }
            return
        }
        val regions = CodeFolding.detect(lines, language)
        val validStarts = regions.mapTo(mutableSetOf()) { it.startLine }
        val collapsed = state.collapsedFolds.filterTo(mutableSetOf()) { it in validStarts }
        if (regions == state.foldRegions && collapsed == state.collapsedFolds) return
        withContext(Dispatchers.Main) {
            val latest = _state.value
            if (latest.language != language) return@withContext
            _state.value = latest.copy(foldRegions = regions, collapsedFolds = collapsed)
        }
    }

    private fun handleSearchQueryChanged(query: String) {
        // 先更新查询词以便 UI 即时回显，重文本的匹配放到后台并防抖，避免主线程卡顿
        val regexError = validateRegex(query)
        _state.value = _state.value.copy(
            searchQuery = query,
            searchCurrentIndex = 0,
            searchRegexError = regexError,
        )
        searchJob?.cancel()
        if (query.isEmpty() || regexError) {
            // 空查询或正则非法：清空旧匹配、中止扫描（正则非法时保留 searchRegexError=true 供 UI 提示）
            _state.value = _state.value.copy(searchMatches = emptyList())
            return
        }
        val case = _state.value.isCaseSensitive
        val whole = _state.value.isWholeWord
        val regex = _state.value.isRegex
        searchJob =
            viewModelScope.launch {
                delay(200) // 输入防抖：停顿 200ms 后才执行扫描
                // 主线程安全快照：先取文本（LineBuffer 被原地修改，须在调度器线程上取一致快照），
                // 再切到后台线程做全文本扫描，既避免主线程掉帧，又避免与编辑并发读写竞争。
                val text = withContext(Dispatchers.Main) { _state.value.content.getText() }
                val matches =
                    try {
                        withContext(defaultDispatcher) { findMatches(text, query, case, whole, regex) }
                    } catch (t: Throwable) {
                        reportError("Search", t)
                        emptyList()
                    }
                if (!isActive) return@launch
                _state.value = _state.value.copy(searchMatches = matches)
                if (matches.isNotEmpty()) locateMatch(matches, 0)
            }
    }

    /**
     * 校验当前搜索表达式的合法性（仅正则模式生效）。
     *
     * 在搜索**执行前**核验表达式，避免把非法正则传给 [Regex] 后静默失败（高亮消失但用户无从得知原因）。
     * 返回 true 表示表达式非法（或当前非正则模式 / 空查询时为 false，即无需提示）。
     */
    private fun validateRegex(query: String): Boolean {
        if (!_state.value.isRegex || query.isEmpty()) return false
        return runCatching { Regex(query) }.exceptionOrNull() != null
    }

    private fun findMatches(
        text: String,
        query: String,
        caseSensitive: Boolean,
        wholeWord: Boolean,
        regex: Boolean,
    ): List<SearchMatch> {
        if (query.isEmpty()) return emptyList()
        // 仅用文本快照算行起点，避免后台线程读正在编辑的 LineBuffer
        val lineStarts = buildLineStarts(text)
        if (regex) {
            val pattern =
                runCatching {
                    Regex(query, if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
                }.getOrNull() ?: return emptyList()
            val matches = ArrayList<SearchMatch>(256)
            for (m in pattern.findAll(text)) {
                rangeToMatch(m.range, text, lineStarts)?.let { matches.add(it) }
                if (matches.size >= MAX_SEARCH_MATCHES) break
            }
            return matches
        }
        val q = if (caseSensitive) query else query.lowercase()
        val t = if (caseSensitive) text else text.lowercase()
        val matches = ArrayList<SearchMatch>(256)
        var startIndex = 0
        while (matches.size < MAX_SEARCH_MATCHES) {
            val index = t.indexOf(q, startIndex)
            if (index == -1) break
            val end = index + query.length
            if (wholeWord && !isWordBoundary(text, index, end)) {
                startIndex = index + 1
                continue
            }
            rangeToMatch(index until end, text, lineStarts)?.let { matches.add(it) }
            startIndex = index + 1
        }
        return matches
    }

    private fun buildLineStarts(text: String): IntArray {
        val starts = ArrayList<Int>(text.length / 32 + 2)
        starts.add(0)
        for (i in text.indices) {
            if (text[i] == '\n') starts.add(i + 1)
        }
        return starts.toIntArray()
    }

    /** 将全局字符偏移（命中区间）转换为 [SearchMatch]（行号 + 行内列区间）。 */
    private fun rangeToMatch(
        range: IntRange,
        text: String,
        lineStarts: IntArray,
    ): SearchMatch? {
        val start = lineColForOffset(range.first, lineStarts) ?: return null
        val end = lineColForOffset(range.last, lineStarts) ?: return null
        val startCol = start.second
        val endCol =
            if (end.first == start.first) {
                end.second + 1
            } else {
                val lineStart = lineStarts[start.first]
                val lineEnd =
                    if (start.first + 1 < lineStarts.size) {
                        lineStarts[start.first + 1] - 1
                    } else {
                        text.length
                    }
                (lineEnd - lineStart).coerceAtLeast(0)
            }
        return SearchMatch(start.first, startCol, endCol.coerceAtLeast(startCol))
    }

    /** 把 [SearchMatch] 还原为全局字符区间，供替换操作使用（基于最新分行，避免陈旧偏移）。 */
    private fun matchRange(m: SearchMatch, lines: List<String>): IntRange {
        var acc = 0
        for (i in 0 until m.line) acc += lines[i].length + 1
        val start = acc + m.startCol
        val endExclusive = acc + m.endCol
        return start until endExclusive
    }

    /** 把全文字符偏移换算成 (行, 列)；[lineStarts] 为各行起始偏移。 */
    private fun lineColForOffset(
        offset: Int,
        lineStarts: IntArray,
    ): Pair<Int, Int>? {
        if (offset < 0 || lineStarts.isEmpty()) return null
        var lo = 0
        var hi = lineStarts.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val start = lineStarts[mid]
            val next = if (mid + 1 < lineStarts.size) lineStarts[mid + 1] else Int.MAX_VALUE
            when {
                offset < start -> hi = mid - 1
                offset >= next -> lo = mid + 1
                else -> return mid to (offset - start)
            }
        }
        val last = lineStarts.lastIndex
        return last to (offset - lineStarts[last]).coerceAtLeast(0)
    }

    /** 判断 [start, end) 是否处于单词边界（用于全词匹配）。 */
    private fun isWordBoundary(
        text: String,
        start: Int,
        end: Int,
    ): Boolean {
        val before = if (start > 0) text[start - 1] else '\n'
        val after = if (end < text.length) text[end] else '\n'
        return !before.isWordChar() && !after.isWordChar()
    }

    private fun Char.isWordChar(): Boolean = this.isLetterOrDigit() || this == '_'

    /** 把光标定位到 [matches] 的第 [index] 处匹配起点，并清除选区。 */
    private fun locateMatch(
        matches: List<SearchMatch>,
        index: Int,
    ) {
        if (matches.isEmpty()) return
        val idx = index.coerceIn(0, matches.lastIndex)
        val m = matches[idx]
        _state.value =
            _state.value.copy(
                searchCurrentIndex = idx,
                cursorLine = m.line,
                cursorColumn = m.startCol,
                selection = null,
            )
        syncCursorFromState()
    }

    private fun handleOpenSearch() {
        // 打开时若已是正则模式且存在查询词，立即核验表达式合法性（如从历史状态恢复）
        val regexError = validateRegex(_state.value.searchQuery)
        _state.value = _state.value.copy(isSearchOpen = true, searchRegexError = regexError)
    }

    private fun handleCloseSearch() {
        _state.value =
            _state.value.copy(
                isSearchOpen = false,
                searchMatches = emptyList(),
                searchCurrentIndex = 0,
            )
    }

    private fun handleSearchNavigate(direction: Int) {
        val matches = _state.value.searchMatches
        if (matches.isEmpty()) return
        val idx = (_state.value.searchCurrentIndex + direction).mod(matches.size)
        locateMatch(matches, idx)
    }

    private fun handleSearchOptionToggled(option: SearchOption) {
        val s = _state.value
        val newState =
            when (option) {
                SearchOption.CASE -> s.copy(isCaseSensitive = !s.isCaseSensitive)
                SearchOption.WHOLE_WORD -> s.copy(isWholeWord = !s.isWholeWord)
                SearchOption.REGEX -> s.copy(isRegex = !s.isRegex)
            }
        _state.value = newState
        handleSearchQueryChanged(newState.searchQuery)
    }

    /** 后台重算匹配（替换后刷新）；返回最新命中列表。 */
    private suspend fun refreshSearchNow(): List<SearchMatch> {
        searchJob?.cancel()
        return rescanMatches()
    }

    /** 防抖一段后整篇重扫（正则模式 / 整篇重建后没有增量信息可用时）。 */
    private fun scheduleSearchRescan(delayMs: Long = 200L) {
        searchJob?.cancel()
        searchJob =
            viewModelScope.launch {
                delay(delayMs)
                if (isActive) rescanMatches()
            }
    }

    private suspend fun rescanMatches(): List<SearchMatch> {
        val s = _state.value
        val query = s.searchQuery
        if (query.isEmpty() || validateRegex(query)) {
            _state.value =
                s.copy(
                    searchMatches = emptyList(),
                    searchCurrentIndex = 0,
                    searchRegexError = if (query.isNotEmpty()) true else s.searchRegexError,
                )
            return emptyList()
        }
        val case = s.isCaseSensitive
        val whole = s.isWholeWord
        val regex = s.isRegex
        val text = withContext(Dispatchers.Main) { _state.value.content.getText() }
        val matches =
            try {
                withContext(defaultDispatcher) { findMatches(text, query, case, whole, regex) }
            } catch (t: Throwable) {
                reportError("SearchRefresh", t)
                emptyList()
            }
        _state.value = _state.value.copy(searchMatches = matches, searchCurrentIndex = 0)
        return matches
    }

    /**
     * 编辑后增量更新查找命中：区间外的命中按行号平移保留，区间内的丢掉后按新文本重算，
     * 不必每次编辑整篇重扫（原来只有替换才刷新，键入后命中一直是陈的）。
     *
     * 正则模式退回整篇重扫：正则匹配可以跨行，按行切分重算会漏。
     */
    private fun updateSearchMatchesAfterDelta(
        delta: EditDelta,
        lines: List<String>,
    ) {
        val s = _state.value
        if (!s.isSearchOpen || s.searchQuery.isEmpty() || s.searchRegexError) return
        if (s.isRegex) {
            scheduleSearchRescan()
            return
        }
        val startLine = delta.startLine
        val oldEnd = delta.oldEndExclusive
        val newEnd = delta.newEndExclusive
        val oldMatches = s.searchMatches
        // 区间前的命中原样保留；区间后的统一平移行差；区间内的丢弃后重算
        val prefix = oldMatches.filter { it.line < startLine }
        val suffix =
            oldMatches.mapNotNull { m ->
                if (m.line >= oldEnd) m.copy(line = m.line + delta.lineDelta) else null
            }
        val recomputed = ArrayList<SearchMatch>()
        for (li in startLine until newEnd) {
            val line = lines.getOrNull(li) ?: continue
            recomputed.addAll(
                findMatchesInLine(
                    line = line,
                    lineNumber = li,
                    query = s.searchQuery,
                    caseSensitive = s.isCaseSensitive,
                    wholeWord = s.isWholeWord,
                ),
            )
        }
        var newMatches = ArrayList<SearchMatch>(prefix.size + recomputed.size + suffix.size)
        newMatches.addAll(prefix)
        newMatches.addAll(recomputed)
        newMatches.addAll(suffix)
        if (newMatches.size > MAX_SEARCH_MATCHES) {
            newMatches = ArrayList(newMatches.take(MAX_SEARCH_MATCHES))
        }
        // 当前命中按调整后坐标找回原序号；被改掉了就地钳住，不强行跳光标
        val oldCurrent = oldMatches.getOrNull(s.searchCurrentIndex)
        val adjustedCurrent =
            when {
                oldCurrent == null -> null
                oldCurrent.line < startLine -> oldCurrent
                oldCurrent.line >= oldEnd -> oldCurrent.copy(line = oldCurrent.line + delta.lineDelta)
                else -> null
            }
        val newIndex =
            adjustedCurrent?.let { ac ->
                newMatches
                    .indexOfFirst { it.line == ac.line && it.startCol == ac.startCol }
                    .takeIf { it >= 0 }
            } ?: s.searchCurrentIndex.coerceIn(0, (newMatches.size - 1).coerceAtLeast(0))
        // 只叠搜索字段在最新状态上：调用方都在状态写完之后才调本函数，不会互相覆盖
        val current = _state.value
        _state.value = current.copy(searchMatches = newMatches, searchCurrentIndex = newIndex)
    }

    /** 单行内找 [query] 的全部命中（大小写/全词规则同全篇扫描；命中恒不跨行）。 */
    private fun findMatchesInLine(
        line: String,
        lineNumber: Int,
        query: String,
        caseSensitive: Boolean,
        wholeWord: Boolean,
    ): List<SearchMatch> {
        if (query.isEmpty() || line.isEmpty()) return emptyList()
        val q = if (caseSensitive) query else query.lowercase()
        val t = if (caseSensitive) line else line.lowercase()
        val out = ArrayList<SearchMatch>()
        var from = 0
        while (true) {
            val idx = t.indexOf(q, from)
            if (idx < 0) break
            val end = idx + query.length
            // 行首/行尾的边界字符即行分隔符，与全篇扫描口径一致
            if (!wholeWord || isWordBoundary(t, idx, end)) {
                out.add(SearchMatch(lineNumber, idx, end))
            }
            from = idx + 1
        }
        return out
    }

    private fun handleReplaceNext() {
        viewModelScope.launch {
            val s = _state.value
            val matches = s.searchMatches
            if (matches.isEmpty()) return@launch
            val idx = s.searchCurrentIndex.coerceIn(0, matches.lastIndex)
            if (!replaceSingleMatch(matches[idx])) return@launch
            // 命中已在 refreshHighlightAfterEdit 里增量更新，直接按原序号定位下一处
            val refreshed = _state.value.searchMatches
            if (refreshed.isNotEmpty()) locateMatch(refreshed, idx.coerceAtMost(refreshed.lastIndex))
        }
    }

    /**
     * 替换单条命中：命中恒为单行（见 [SearchMatch]），只动所在行，
     * 走 setLine + 行级增量（EditDelta 局部高亮 + 增量维护搜索命中），
     * 不再整篇重建缓冲与高亮。返回 false 表示该命中已失效（越界/无变化）。
     */
    private fun replaceSingleMatch(m: SearchMatch): Boolean {
        val currentState = _state.value
        if (m.line !in 0 until currentState.content.lineCount) return false
        val oldLine = currentState.content.getLine(m.line)
        val start = m.startCol.coerceIn(0, oldLine.length)
        val end = m.endCol.coerceIn(start, oldLine.length)
        val newLine = oldLine.substring(0, start) + currentState.replaceQuery + oldLine.substring(end)
        if (newLine == oldLine) return false
        currentState.content.setLine(m.line, newLine)
        val lines = currentState.content.getLines()
        val delta = EditDelta.singleLine(m.line)
        undoManager.push(EditOp.Single(m.line, oldLine, newLine, start))
        val next =
            currentState.copy(
                highlightVersion = currentState.highlightVersion + 1,
                contentRevision = currentState.contentRevision + 1,
                lastEditDelta = delta,
                canUndo = undoManager.canUndo,
                canRedo = undoManager.canRedo,
            )
        _state.value = next.copy(isModified = isModifiedAgainst(next))
        afterEditDelta(delta, lines)
        return true
    }

    private val replaceAllDeltaMaxLines = 20_000

    private fun handleReplaceAll() {
        viewModelScope.launch {
            val s = _state.value
            val matches = s.searchMatches
            if (matches.isEmpty()) return@launch
            val lines = s.content.getLines()
            val firstLine = matches.first().line
            val lastLine = matches.last().line
            if (firstLine !in lines.indices || lastLine !in lines.indices) return@launch
            if (lastLine - firstLine + 1 > replaceAllDeltaMaxLines) {
                replaceAllByRebuild(s, matches)
                return@launch
            }
            // 命中集中在有限行区间：只重写该区间，块级撤销 + EditDelta 局部高亮。
            // 同一行内按文档序从前往后替换，与已写入内容重叠的命中跳过（VS Code 语义）。
            val oldSlice = lines.subList(firstLine, lastLine + 1).toList()
            val newSlice = ArrayList<String>()
            var mi = matches.indexOfFirst { it.line >= firstLine }.coerceAtLeast(0)
            for (li in firstLine..lastLine) {
                val text = lines[li]
                val sb = StringBuilder(text.length)
                var cursorCol = 0
                while (mi < matches.size && matches[mi].line == li) {
                    val m = matches[mi++]
                    val start = m.startCol.coerceIn(0, text.length)
                    val end = m.endCol.coerceIn(start, text.length)
                    if (start < cursorCol) continue
                    sb.append(text, cursorCol, start)
                    sb.append(s.replaceQuery)
                    cursorCol = end
                }
                sb.append(text, cursorCol, text.length)
                // 替换文本可能带换行（粘贴板场景），按行拆开保持行缓冲 LF 语义
                newSlice.addAll(LineSeparator.normalize(sb.toString()).split("\n"))
            }
            if (newSlice == oldSlice) return@launch
            val delta = EditDelta.replaceLines(firstLine, oldSlice.size, newSlice.size)
            spliceLinesInPlace(s.content, firstLine, oldSlice.size, newSlice)
            val splicedLines = s.content.getLines()
            undoManager.push(EditOp.Block(oldSlice, newSlice, firstLine, oldSlice.size))
            val next =
                s.copy(
                    highlightVersion = s.highlightVersion + 1,
                    contentRevision = s.contentRevision + 1,
                    lastEditDelta = delta,
                    canUndo = undoManager.canUndo,
                    canRedo = undoManager.canRedo,
                )
            _state.value = next.copy(isModified = isModifiedAgainst(next))
            afterEditDelta(delta, splicedLines)
        }
    }

    /** 命中过于分散时的兜底：整篇替换 + 一次 ReplaceAll 撤销记录。 */
    private suspend fun replaceAllByRebuild(
        s: NativeEditorState,
        matches: List<SearchMatch>,
    ) {
        val lines = s.content.getLines()
        var newText = s.content.getText()
        for (i in matches.lastIndex downTo 0) {
            val r = matchRange(matches[i], lines)
            if (r.first >= 0 && r.last < newText.length) {
                newText = newText.replaceRange(r, s.replaceQuery)
            }
        }
        handleContentChanged(newText)
        refreshSearchNow()
    }

    /**
     * Shift+Tab：当前行左移一级缩进（见 [Indent.outdentLine]），无缩进可去时不做任何事。
     * 光标同步左移，缩进变化会影响基于缩进的折叠区间，故重算折叠。
     */
    private fun handleOutdentCurrentLine() {
        val currentState = _state.value
        val line = cursor.line.coerceIn(0, (currentState.content.lineCount - 1).coerceAtLeast(0))
        val oldText = currentState.content.getLine(line)
        val newText = Indent.outdentLine(oldText, currentState.tabSize)
        if (newText == oldText) return
        val removed = oldText.length - newText.length
        currentState.content.setLine(line, newText)
        val lines = currentState.content.getLines()
        val delta = EditDelta.singleLine(line)
        undoManager.push(EditOp.Single(line, oldText, newText, cursor.column))
        val newColumn = (cursor.column - removed).coerceAtLeast(0)
        syncCursorNow(line, newColumn)
        _state.value =
            currentState.copy(
                cursorLine = line,
                cursorColumn = newColumn,
                isModified = true,
                highlightVersion = currentState.highlightVersion + 1,
                contentRevision = currentState.contentRevision + 1,
                lastEditDelta = delta,
                canUndo = undoManager.canUndo,
                canRedo = undoManager.canRedo,
            )
        afterEditDelta(delta, lines)
    }

    /** Esc：先收起搜索/替换面板，没有面板时清掉选区。 */
    private fun handleDismissOverlay() {
        val currentState = _state.value
        when {
            currentState.isSearchOpen -> handleCloseSearch()
            currentState.selection != null -> handleSelectionCleared()
        }
    }

    private fun handleGoToLine(line: Int) {
        val lineCount = _state.value.content.lineCount
        if (line < 1 || line > lineCount) return
        val target = (line - 1).coerceIn(0, (lineCount - 1).coerceAtLeast(0))
        _state.value =
            _state.value.copy(
                cursorLine = target,
                cursorColumn = 0,
                selection = null,
            )
        syncCursorFromState()
    }

    private fun handleToggleWordWrap() {
        _state.value = _state.value.copy(isWordWrap = !_state.value.isWordWrap)
    }

    private fun handleUndo() {
        highlightJob?.cancel()
        val currentState = _state.value
        val op = undoManager.undo() ?: return
        when (op) {
            is EditOp.Single -> {
                if (op.lineIndex !in 0 until currentState.content.lineCount) {
                    undoManager.cancelUndo(op)
                    return
                }
                currentState.content.setLine(op.lineIndex, op.oldText)
                val lines = currentState.content.getLines()
                val delta = EditDelta.singleLine(op.lineIndex)
                _state.value =
                    currentState.copy(
                        isModified = isContentModified(currentState),
                        highlightVersion = currentState.highlightVersion + 1,
                        contentRevision = currentState.contentRevision + 1,
                        lastEditDelta = delta,
                        cursorLine = op.lineIndex,
                        cursorColumn =
                            op.cursorColumn.coerceIn(
                                0,
                                lines.getOrNull(op.lineIndex)?.length ?: 0,
                            ),
                        selection = null,
                        canUndo = undoManager.canUndo,
                        canRedo = undoManager.canRedo,
                    )
                afterEditDelta(delta, lines)
            }

            is EditOp.Enter -> {
                val lastInserted = op.lineIndex + op.newLines.size
                if (op.lineIndex !in 0 until currentState.content.lineCount ||
                    lastInserted >= currentState.content.lineCount
                ) {
                    undoManager.cancelUndo(op)
                    return
                }
                currentState.content.setLine(op.lineIndex, op.oldText)
                repeat(op.newLines.size) {
                    currentState.content.deleteLine(op.lineIndex + 1)
                }
                val lines = currentState.content.getLines()
                val delta = EditDelta.replaceLines(op.lineIndex, 1 + op.newLines.size, 1)
                _state.value =
                    currentState.copy(
                        isModified = isContentModified(currentState),
                        highlightVersion = currentState.highlightVersion + 1,
                        contentRevision = currentState.contentRevision + 1,
                        lastEditDelta = delta,
                        cursorLine = op.lineIndex,
                        cursorColumn =
                            op.oldText.length.coerceAtMost(
                                lines.getOrNull(op.lineIndex)?.length ?: 0,
                            ),
                        selection = null,
                        canUndo = undoManager.canUndo,
                        canRedo = undoManager.canRedo,
                    )
                afterEditDelta(delta, lines)
            }

            is EditOp.ReplaceAll -> {
                val newContent = LineBufferFactory.create(op.oldText)
                val lines = newContent.getLines()
                highlightCache.rebuild(lines)
                val lastLine = lines.lastIndex.coerceAtLeast(0)
                val cursorLine = cursor.line.coerceIn(0, lastLine)
                val cursorColumn =
                    cursor.column.coerceIn(
                        0,
                        lines.getOrNull(cursorLine)?.length ?: 0,
                    )
                val next =
                    currentState.copy(
                        content = newContent,
                        highlightVersion = currentState.highlightVersion + 1,
                        contentRevision = currentState.contentRevision + 1,
                        lastEditDelta = null,
                        cursorLine = cursorLine,
                        cursorColumn = cursorColumn,
                        selection = null,
                        canUndo = undoManager.canUndo,
                        canRedo = undoManager.canRedo,
                    )
                // 新内容就位后再判基线：长度/摘要对不上必然是改动，
                // 用恢复后的 newContent 而非撤销前旧内容，撤销回原始内容才不会残留「未保存」
                _state.value = next.copy(isModified = isModifiedAgainst(next))
                scheduleSearchRescan()
                scheduleFoldRefresh()
            }

            is EditOp.Block -> {
                if (op.targetStart !in 0..currentState.content.lineCount) {
                    undoManager.cancelUndo(op)
                    return
                }
                spliceLinesInPlace(
                    currentState.content,
                    op.targetStart,
                    op.newLines.size,
                    op.oldLines,
                )
                val restored = currentState.content.getLines()
                val delta = EditDelta.replaceLines(op.targetStart, op.newLines.size, op.oldLines.size)
                // 撤销后光标回到操作前的位置（合并行等操作会记录）；
                // 未记录时沿用状态里的当前光标，避免光标被甩到无关行。
                val undoLine =
                    if (op.undoCursorLine >= 0) {
                        op.undoCursorLine
                    } else {
                        currentState.cursorLine
                    }
                val undoColumn =
                    if (op.undoCursorLine >= 0) {
                        op.undoCursorColumn.coerceIn(
                            0,
                            restored.getOrNull(undoLine)?.length ?: 0,
                        )
                    } else {
                        currentState.cursorColumn
                    }
                _state.value =
                    currentState.copy(
                        isModified = isModifiedAgainst(currentState),
                        highlightVersion = currentState.highlightVersion + 1,
                        contentRevision = currentState.contentRevision + 1,
                        lastEditDelta = delta,
                        cursorLine = undoLine.coerceIn(
                            0,
                            (restored.size - 1).coerceAtLeast(0),
                        ),
                        cursorColumn = undoColumn,
                        selection = null,
                        canUndo = undoManager.canUndo,
                        canRedo = undoManager.canRedo,
                    )
                afterEditDelta(delta, restored)
            }
        }
        syncCursorFromState()
    }

    private fun handleRedo() {
        highlightJob?.cancel()
        val currentState = _state.value
        val op = undoManager.redo() ?: return
        when (op) {
            is EditOp.Single -> {
                if (op.lineIndex !in 0 until currentState.content.lineCount) {
                    undoManager.cancelRedo(op)
                    return
                }
                currentState.content.setLine(op.lineIndex, op.newText)
                val lines = currentState.content.getLines()
                val delta = EditDelta.singleLine(op.lineIndex)
                _state.value =
                    currentState.copy(
                        isModified = true,
                        highlightVersion = currentState.highlightVersion + 1,
                        contentRevision = currentState.contentRevision + 1,
                        lastEditDelta = delta,
                        cursorLine = op.lineIndex,
                        cursorColumn =
                            (op.cursorColumn + (op.newText.length - op.oldText.length))
                                .coerceIn(0, lines.getOrNull(op.lineIndex)?.length ?: 0),
                        selection = null,
                        canUndo = undoManager.canUndo,
                        canRedo = undoManager.canRedo,
                    )
                afterEditDelta(delta, lines)
            }

            is EditOp.Enter -> {
                if (op.lineIndex !in 0 until currentState.content.lineCount) {
                    undoManager.cancelRedo(op)
                    return
                }
                currentState.content.setLine(op.lineIndex, op.left)
                op.newLines.forEachIndexed { offset, text ->
                    currentState.content.insertLine(op.lineIndex + 1 + offset, text)
                }
                val lines = currentState.content.getLines()
                val delta = EditDelta.replaceLines(op.lineIndex, 1, 1 + op.newLines.size)
                val cursorLine = op.lineIndex + op.cursorLineOffset
                _state.value =
                    currentState.copy(
                        isModified = true,
                        highlightVersion = currentState.highlightVersion + 1,
                        contentRevision = currentState.contentRevision + 1,
                        lastEditDelta = delta,
                        cursorLine = cursorLine,
                        cursorColumn =
                            op.cursorColumn.coerceAtMost(
                                lines.getOrNull(cursorLine)?.length ?: 0,
                            ),
                        selection = null,
                        canUndo = undoManager.canUndo,
                        canRedo = undoManager.canRedo,
                    )
                afterEditDelta(delta, lines)
            }

            is EditOp.ReplaceAll -> {
                val newContent = LineBufferFactory.create(op.newText)
                val lines = newContent.getLines()
                highlightCache.rebuild(lines)
                val lastLine = lines.lastIndex.coerceAtLeast(0)
                val cursorLine = cursor.line.coerceIn(0, lastLine)
                val cursorColumn =
                    cursor.column.coerceIn(
                        0,
                        lines.getOrNull(cursorLine)?.length ?: 0,
                    )
                val next =
                    currentState.copy(
                        content = newContent,
                        highlightVersion = currentState.highlightVersion + 1,
                        contentRevision = currentState.contentRevision + 1,
                        lastEditDelta = null,
                        cursorLine = cursorLine,
                        cursorColumn = cursorColumn,
                        selection = null,
                        canUndo = undoManager.canUndo,
                        canRedo = undoManager.canRedo,
                    )
                // 重做后内容整篇换过，用新内容对比基线
                _state.value = next.copy(isModified = isModifiedAgainst(next))
                scheduleSearchRescan()
                scheduleFoldRefresh()
            }

            is EditOp.Block -> {
                if (op.targetStart !in 0..currentState.content.lineCount) {
                    undoManager.cancelRedo(op)
                    return
                }
                spliceLinesInPlace(
                    currentState.content,
                    op.targetStart,
                    op.replaceCount,
                    op.newLines,
                )
                val applied = currentState.content.getLines()
                val delta = EditDelta.replaceLines(op.targetStart, op.replaceCount, op.newLines.size)
                _state.value =
                    currentState.copy(
                        isModified = isModifiedAgainst(currentState),
                        highlightVersion = currentState.highlightVersion + 1,
                        contentRevision = currentState.contentRevision + 1,
                        lastEditDelta = delta,
                        canUndo = undoManager.canUndo,
                        canRedo = undoManager.canRedo,
                    )
                afterEditDelta(delta, applied)
            }
        }
        syncCursorFromState()
    }

    private fun handleLoadFile(
        path: String,
        session: EditorSession?,
    ) {
        // 发出指令就置 loading：查大小、等确认的这段时间文档还是空的，
        // 宿主在这段时间采到的会话必须作废，否则会把上次的位置覆盖成第 0 行
        _state.value = _state.value.copy(isLoading = true, error = null)
        viewModelScope.launch {
            // 先检查文件大小，判断是否需要显示警告
            try {
                val fileSize = withContext(ioDispatcher) {
                    fileSystem.metadata(path.toPath()).size ?: 0L
                }

                // 如果文件大小超过警告阈值，显示警告对话框
                if (LargeFileStrategy.shouldShowWarning(fileSize, 0)) {
                    pendingFilePath = path
                    pendingSession = session
                    _state.value = _state.value.copy(
                        showLargeFileWarning = LargeFileWarning(
                            filePath = path,
                            fileSize = fileSize,
                        ),
                    )
                    return@launch
                }
            } catch (e: Exception) {
                // 文件大小检测失败，继续尝试加载
            }

            // 执行实际加载
            loadFileInternal(path, session)
        }
    }

    /**
     * 换行符探测取样：分块缓冲只读前 [SEPARATOR_PROBE_LINES] 行，避免为探测而全文物化。
     * 逐行用 `\n` 重新拼接，CRLF 文件残留的行尾 `\r` 因此仍能被识别。
     */
    private fun sampleForSeparatorProbe(buffer: ILineBuffer): String {
        val count = minOf(SEPARATOR_PROBE_LINES, buffer.lineCount)
        return (0 until count).joinToString("\n") { buffer.getLine(it) }
    }

    /**
     * 实际执行文件加载（内部函数）
     */    private suspend fun loadFileInternal(
        path: String,
        session: EditorSession?,
    ) {
        // handleLoadFile 已同步置位 loading，这里只在确有字段需要清理时再写一次，
        // 避免正常打开路径上连续两次整状态写入触发屏幕级重组。
        val beforeLoad = _state.value
        if (!beforeLoad.isLoading || beforeLoad.error != null || beforeLoad.showLargeFileWarning != null) {
            _state.value = beforeLoad.copy(
                isLoading = true,
                error = null,
                showLargeFileWarning = null,
            )
        }
        try {
            val text: String
            val separator: LineSeparator
            val detectedLanguage: EditorLanguage
            val newContent: ILineBuffer
            val fileSize: Long
            val lineCount: Int

            withContext(ioDispatcher) {
                val size = fileSystem.metadata(path.toPath()).size ?: 0L
                detectedLanguage = EditorLanguage.fromFileName(path)

                // 预判性能模式
                val estimatedMode = LargeFileStrategy.getPerformanceMode(size)

                // 根据性能模式选择 LineBuffer 或 ChunkedLineBuffer
                if (estimatedMode == PerformanceMode.MINIMAL && size >= LargeFileStrategy.LARGE_FILE_THRESHOLD) {
                    // 大文件：使用 ChunkedLineBuffer 分块加载
                    newContent =
                        ChunkedLineBuffer(
                            filePath = path,
                            chunkSize = estimatedMode.chunkSize,
                            maxCachedChunks = 10,
                            fileSystem = fileSystem,
                        )
                    text = "" // 大文件不预读全文
                    // 分块缓冲按 \n 切行，CRLF 文件的行尾残留 \r，取样前几行即可探测风格
                    separator = LineSeparator.detect(sampleForSeparatorProbe(newContent))
                    fileSize = size
                    lineCount = newContent.lineCount
                } else {
                    // 小/中文件：使用传统 LineBuffer 完整加载
                    // 行缓冲内部恒为 LF：载入时归一，写盘时再按 separator 还原，
                    // 免得 \r 混进列号、选区与高亮等一切行内计算
                    val raw = fileSystem.source(path.toPath()).buffer().use { it.readUtf8() }
                    separator = LineSeparator.detect(raw)
                    text = LineSeparator.normalize(raw)
                    newContent = LineBufferFactory.create(text)
                    fileSize = size
                    lineCount = newContent.lineCount
                }
            }

            installDocument(
                newContent = newContent,
                filePath = path,
                fileName = path.substringAfterLast('/').substringAfterLast('\\'),
                // 用户手动切过语言模式就沿用它，否则按扩展名探测
                language = session?.language ?: detectedLanguage,
                separator = separator,
                originalSeparator = separator,
                baselineText = text,
                modified = false,
                readOnly = false,
                fileSize = fileSize,
                session = session,
            )
        } catch (e: Exception) {
            _state.value = _state.value.copy(isLoading = false, error = "加载文件失败: ${e.message}")
        }
    }

    /**
     * 文档装载的统一收口：建高亮缓存、落状态、清撤销栈、渐进上色、重算折叠。
     * 磁盘加载 / 内存内容 / 未保存草稿三条入口都汇到这里，会话恢复因此只实现一次。
     *
     * 全文预填、视口 tokenize 与折叠扫描都在 defaultDispatcher 上完成；
     * 主线程只接收 StateFlow 的不可变快照，不再承担 O(N) 装载工作。
     */
    private suspend fun installDocument(
        newContent: ILineBuffer,
        filePath: String,
        fileName: String,
        language: EditorLanguage,
        separator: LineSeparator,
        originalSeparator: LineSeparator,
        baselineText: String,
        modified: Boolean,
        readOnly: Boolean,
        fileSize: Long,
        session: EditorSession?,
    ) =
        withContext(defaultDispatcher) {
            val lineCount = newContent.lineCount
            val performanceMode = LargeFileStrategy.getPerformanceMode(fileSize, lineCount)
            highlighter = SyntaxHighlighterRegistry.resolve(language)
            highlightCache = HighlightCache(highlighter, lineCount)
            val lines = newContent.getLines()
            highlightCache.prefill(lines)
            val target = clampSessionToContent(session, newContent)
            syncCursorNow(target.line, target.column)
            _state.value =
                NativeEditorState(
                    content = newContent,
                    language = language,
                    isLoading = false,
                    fileName = fileName,
                    filePath = filePath,
                    sourceApkPath = sourceApkPath,
                    sourceEntryName = sourceEntryName,
                    originalText = baselineText,
                    // 基线长度/摘要直接取装载后的内容：撤销一路回到载入态即可精确落回「未改动」，
                    // 大文件按块加载没捕获全文基线时，摘要就是结论（见 isModifiedAgainst）
                    baselineLength = newContent.getLength(),
                    baselineDigest = newContent.contentDigest(),
                    lineSeparator = separator,
                    originalLineSeparator = originalSeparator,
                    isModified = modified,
                    canUndo = false,
                    canRedo = false,
                    isReadOnly = readOnly,
                    performanceMode = performanceMode,
                    cursorLine = target.line,
                    cursorColumn = target.column,
                    selection = target.selection,
                    collapsedFolds = session?.collapsedFoldStarts ?: emptySet(),
                )
            undoManager.clear()
            // 状态已发布，缓存会被 UI 的视口 tokenize 读取；这里切回主线程串行写入，
            // 避免与 LaunchedEffect 中的 paintViewport 并发改 HighlightCache。
            withContext(Dispatchers.Main) {
                highlightViewportNow(
                    startLine = maxOf(0, target.line - 5),
                    endLineExclusive = minOf(lines.size, target.line + OPENING_VIEWPORT_LINES),
                    lines = lines,
                )
            }
            startIncrementalHighlight(lines)
            refreshFolds(lines)
        }

    fun highlightViewportNow(
        startLine: Int,
        endLineExclusive: Int,
        lines: List<String>? = null,
    ) {
        if (!_state.value.performanceMode.enableSyntaxHighlight) return
        val doc = lines ?: _state.value.content.getLines()
        if (doc.isEmpty()) return
        val start = startLine.coerceIn(0, doc.lastIndex)
        val end = endLineExclusive.coerceIn(start, doc.size)
        highlightCache.applyRenderPlan(
            RenderPlan.fromViewport(doc.size, start, end),
        )
        highlightCache.tokenizeVisibleRange(
            startLine = start,
            endLine = end,
            lines = doc,
            expectedGen = highlightCache.generation,
            syncStateBudget = HighlightCache.ViewportSyncStateBudget,
        )
    }

    /** 会话坐标落到新文档上的有效落点。 */
    private data class SessionTarget(
        val line: Int,
        val column: Int,
        val selection: SelectionRange?,
    )

    /**
     * 快照坐标来自上一版本文档，直接写进状态就是越界索引：光标钳回有效行列，
     * 选区只要有一端超出内容就整块丢弃（留半截选区比没有更难解释）。
     */
    private fun clampSessionToContent(
        session: EditorSession?,
        content: ILineBuffer,
    ): SessionTarget {
        val lineCount = content.lineCount
        if (session == null || lineCount <= 0) return SessionTarget(0, 0, null)
        val line = session.cursorLine.coerceIn(0, lineCount - 1)
        val column = session.cursorColumn.coerceIn(0, content.getLine(line).length)
        val selection = session.selection?.normalize()?.takeIf { it.usableIn(content) }
        return SessionTarget(line, column, selection)
    }

    /**
     * 会话里的选区还配不配回到这份内容上。
     *
     * 盒选区的右边缘本来就常悬在短行之外（取值时逐行夹），所以它只校验行范围，
     * 按普通选区那样逐行判列会把正常的盒子丢掉。
     */
    private fun SelectionRange.usableIn(content: ILineBuffer): Boolean {
        if (startLine !in 0 until content.lineCount || endLine !in 0 until content.lineCount) return false
        if (startCol < 0 || endCol < 0) return false
        if (columnar) return true
        return startCol <= content.getLine(startLine).length && endCol <= content.getLine(endLine).length
    }

    /**
     * 确认加载大文件
     */
    private fun handleConfirmLoadLargeFile() {
        val path = pendingFilePath
        val session = pendingSession
        pendingFilePath = null
        pendingSession = null
        _state.value = _state.value.copy(showLargeFileWarning = null)

        if (path != null) {
            viewModelScope.launch {
                loadFileInternal(path, session)
            }
        }
    }

    /**
     * 取消加载大文件
     */
    private fun handleCancelLoadLargeFile() {
        pendingFilePath = null
        pendingSession = null
        // 载入被用户拒掉：清空 loading，否则界面永远卡在「正在加载」
        _state.value = _state.value.copy(isLoading = false, showLargeFileWarning = null)
    }

    private fun handleToggleFold(startLine: Int) {
        val state = _state.value
        if (!state.performanceMode.enableCodeFolding) return
        val region = CodeFolding.regionStartingAt(state.foldRegions, startLine) ?: return
        val collapsing = startLine !in state.collapsedFolds
        val next = state.collapsedFolds.toMutableSet()
        if (collapsing) next.add(startLine) else next.remove(startLine)

        var cursorLine = cursor.line
        var cursorColumn = cursor.column
        var selection = state.selection
        if (collapsing) {
            val hideRange = (startLine + 1)..region.endLine
            if (cursorLine in hideRange) {
                cursorLine = startLine
                val lineLen = state.content.getLines().getOrNull(startLine)?.length ?: 0
                cursorColumn = cursorColumn.coerceIn(0, lineLen)
            }
            selection?.normalize()?.let { sel ->
                if (sel.startLine in hideRange || sel.endLine in hideRange) {
                    selection = null
                }
            }
        }
        _state.value = state.copy(
            collapsedFolds = next,
            cursorLine = cursorLine,
            cursorColumn = cursorColumn,
            selection = selection,
        )
        syncCursorFromState()
    }

    private fun scheduleFoldRefresh() {
        if (!_state.value.performanceMode.enableCodeFolding) return
        foldJob?.cancel()
        // 去抖等待与全文折叠扫描都放后台，回主线程只做一次状态写入。
        foldJob =
            viewModelScope.launch(defaultDispatcher) {
                delay(250)
                refreshFolds(_state.value.content.getLines())
            }
    }

    private suspend fun refreshFolds(lines: List<String>) {
        val state = _state.value
        if (!state.performanceMode.enableCodeFolding) {
            if (state.foldRegions.isNotEmpty() || state.collapsedFolds.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    _state.value = _state.value.copy(foldRegions = emptyList(), collapsedFolds = emptySet())
                }
            }
            return
        }
        val regions = withContext(defaultDispatcher) { CodeFolding.detect(lines, state.language) }
        val validStarts = regions.mapTo(mutableSetOf()) { it.startLine }
        val collapsed = state.collapsedFolds.filterTo(mutableSetOf()) { it in validStarts }
        // 内容未变时不要 copy 新 List，避免编辑器无意义重组 / 打断输入
        if (regions == state.foldRegions && collapsed == state.collapsedFolds) return
        withContext(Dispatchers.Main) {
            val latest = _state.value
            // 后台扫描期间文档或语言已切换时丢弃旧结果，避免折叠区间错位。
            if (latest.content !== state.content || latest.language != state.language) return@withContext
            _state.value = latest.copy(foldRegions = regions, collapsedFolds = collapsed)
        }
    }

    private fun handleFontSizeChanged(size: Int) {
        _state.value = _state.value.copy(fontSize = size)
    }

    private fun handleFontFamilyChanged(fontFamilyId: String) {
        val id = fontFamilyId.ifBlank { "default" }
        if (_state.value.fontFamilyId == id) return
        _state.value = _state.value.copy(fontFamilyId = id)
    }

    private fun handleTabSizeChanged(size: Int) {
        _state.value = _state.value.copy(tabSize = size)
    }

    /**
     * 切换换行符风格：只改文档属性，行缓冲里始终是 LF，写盘时才展开（见 [textForSave]）。
     * 正因为如此，它与 [NativeEditorState.originalLineSeparator] 不一致就等于有未保存改动。
     */
    private fun handleLineSeparatorChanged(separator: LineSeparator) {
        val currentState = _state.value
        if (currentState.isReadOnly || currentState.lineSeparator == separator) return
        val next = currentState.copy(lineSeparator = separator)
        _state.value = next.copy(isModified = isContentModified(next))
    }

    /**
     * 格式化整篇文档：只重排空白，内容逐字保留。
     * 语言不支持、内容读不通、或本来就是规范格式时不改文档，只回一条提示。
     */
    private fun handleFormatDocument() {
        val currentState = _state.value
        if (currentState.isReadOnly) {
            _uiEvents.tryEmit("只读文件无法格式化")
            return
        }
        val language = currentState.language
        if (!DocumentFormatter.supports(language)) {
            _uiEvents.tryEmit("${language.displayName} 暂不支持格式化")
            return
        }
        val text = currentState.content.getText()
        // XML 的格式化器不校验标签配对，垃圾进照样往外排，必须先诊断再动手；
        // JSON 的格式化本身就是一次严格解析，失败即非法，拿它当校验就省掉整篇重复解析。
        if (language == EditorLanguage.XML) {
            DocumentFormatter.diagnose(text, language)?.let { error ->
                _uiEvents.tryEmit(error.readablePosition())
                return
            }
        }
        val formatted = DocumentFormatter.format(text, language, currentState.tabSize)
        if (formatted == null) {
            _uiEvents.tryEmit(
                DocumentFormatter.diagnose(text, language)?.readablePosition()
                    ?: "内容不合法，无法格式化",
            )
            return
        }
        if (formatted == text) {
            _uiEvents.tryEmit("已是规范格式")
            return
        }
        // 整篇重排走一次 ReplaceAll：撤销一次即可回到原样，行数变化不影响撤销粒度
        handleContentChanged(formatted)
        clampCursorIntoContent()
    }

    /** 文档整体重写后把光标收进新内容，避免悬在已经不存在的行/列上。 */
    private fun clampCursorIntoContent() {
        val state = _state.value
        val line = cursor.line.coerceIn(0, (state.content.lineCount - 1).coerceAtLeast(0))
        val column = cursor.column.coerceIn(0, state.content.getLine(line).length)
        if (line != cursor.line || column != cursor.column) syncCursorNow(line, column)
    }

    private fun handleSelectionStarted(
        line: Int,
        col: Int,
    ) {
        selectionGestureAnchor = line to col
        syncCursorNow(line, col)
        // 仅记录锚点，不写入空选区（避免「选中 0 字符」仍显示选区菜单）
        _state.value =
            _state.value.copy(
                selection = null,
                cursorLine = line,
                cursorColumn = col,
            )
    }

    private fun handleSelectionUpdated(
        line: Int,
        col: Int,
    ) {
        // 锚点在手势开始时冻结；若尚未设置，用当前选区起点（若有）
        val anchor =
            selectionGestureAnchor
                ?: _state.value.selection?.normalize()?.let { it.startLine to it.startCol }?.also {
                    selectionGestureAnchor = it
                }
                ?: return
        val newSel = SelectionRange(anchor.first, anchor.second, line, col).normalize()
        if (!newSel.isNotEmpty()) {
            // 拖回锚点：清掉选区，不保留折叠空选区
            if (_state.value.selection != null) {
                syncCursorNow(line, col)
                _state.value =
                    _state.value.copy(
                        selection = null,
                        cursorLine = line,
                        cursorColumn = col,
                    )
            }
            return
        }
        val current = _state.value.selection
        // 无变化则跳过状态拷贝，避免拖动时每帧冗余重组（优化卡顿）
        if (current != null && newSel == current.normalize()) {
            return
        }
        syncCursorNow(line, col)
        _state.value =
            _state.value.copy(
                selection = newSel,
                cursorLine = line,
                cursorColumn = col,
            )
    }

    /**
     * 长按/双击选词：仅选中代码标识符；空白或标点处不创建选区，只定位光标。
     */
    private fun handleSelectWord(
        line: Int,
        col: Int,
    ) {
        val lines = _state.value.content.getLines()
        val text = lines.getOrNull(line) ?: return
        val range = WordBoundary.wordRangeAt(text, col)
        _state.value =
            if (range == null) {
                selectionGestureAnchor = null
                _state.value.copy(
                    selection = null,
                    cursorLine = line,
                    cursorColumn = col.coerceIn(0, text.length),
                )
            } else {
                selectionGestureAnchor = line to range.first
                _state.value.copy(
                    selection = SelectionRange(line, range.first, line, range.second),
                    cursorLine = line,
                    cursorColumn = range.second,
                )
            }
        syncCursorFromState()
    }

    /**
     * 选区手柄拖拽：保持锚点（未被拖拽的一端）不动，用拖拽端更新选区并 [normalize] 规整。
     * 拖动期间仅更新选区，光标在 UI 层 [HandleLayer.endDrag] 结束时同步到选区末端，避免 InputLayer 跳行闪烁。
     */
    private fun handleSelectionHandleDragged(
        anchorLine: Int,
        anchorCol: Int,
        dragLine: Int,
        dragCol: Int,
    ) {
        selectionGestureAnchor = anchorLine to anchorCol
        val sel = SelectionRange(anchorLine, anchorCol, dragLine, dragCol).normalize()
        if (!sel.isNotEmpty()) {
            // 拖动手柄过程中允许短暂为空（预览层处理）；提交态由 UI endDrag 清选区。
            // 此处仍写入空选区会导致菜单在 isHandleDragging=false 的间隙闪一下，故直接清掉。
            if (_state.value.selection != null) {
                selectionGestureAnchor = null
                _state.value = _state.value.copy(selection = null)
            }
            return
        }
        val cur = _state.value.selection
        if (cur == sel) {
            return
        }
        _state.value = _state.value.copy(selection = sel)
    }

    /**
     * 盒选区：锚点与焦点撑成矩形，`columnar` 一路带到逐行列窗口的取值/高亮。
     *
     * 宽度为 0 但跨行的盒子要留在状态里 —— 它是「下一次按左右把宽度撑开」的支点，
     * 一旦按普通选区的空判据清掉，行高就在第二次按键时丢了。只有塌成一个点才清。
     */
    private fun handleSelectionBoxChanged(
        anchorLine: Int,
        anchorCol: Int,
        focusLine: Int,
        focusCol: Int,
    ) {
        selectionGestureAnchor = anchorLine to anchorCol
        val box = SelectionRange(anchorLine, anchorCol, focusLine, focusCol, columnar = true).normalize()
        if (box.startLine == box.endLine && box.startCol == box.endCol) {
            if (_state.value.selection != null) {
                syncCursorNow(focusLine, focusCol)
                _state.value =
                    _state.value.copy(
                        selection = null,
                        cursorLine = focusLine,
                        cursorColumn = focusCol,
                    )
            }
            return
        }
        if (box == _state.value.selection) {
            return
        }
        syncCursorNow(focusLine, focusCol)
        _state.value =
            _state.value.copy(
                selection = box,
                cursorLine = focusLine,
                cursorColumn = focusCol,
            )
    }

    private fun handleSelectionCleared() {
        selectionGestureAnchor = null
        _state.value = _state.value.copy(selection = null)
    }

    private fun handleSelectAll() {
        val lines = _state.value.content.getLines()
        if (lines.isEmpty()) return
        val last = lines.lastIndex
        val endCol = lines[last].length
        selectionGestureAnchor = 0 to 0
        _state.value =
            _state.value.copy(
                selection = SelectionRange(0, 0, last, endCol),
                cursorLine = last,
                cursorColumn = endCol,
            )
        syncCursorFromState()
    }

    /**
     * 点击行号栏第 [line] 行：选中该整行（含行尾换行），光标活动端落到下一行行首；
     * 若已是末行则选中整行并置于该行行尾（无下一行）。点击直接覆盖既有选区。
     */
    private fun handleSelectLine(line: Int) {
        val lines = _state.value.content.getLines()
        if (lines.isEmpty()) return
        val target = line.coerceIn(0, lines.lastIndex)
        val lineLen = lines[target].length
        selectionGestureAnchor = target to 0
        if (target == lines.lastIndex) {
            _state.value =
                _state.value.copy(
                    selection = SelectionRange(target, 0, target, lineLen),
                    cursorLine = target,
                    cursorColumn = lineLen,
                )
        } else {
            _state.value =
                _state.value.copy(
                    selection = SelectionRange(target, 0, target + 1, 0),
                    cursorLine = target + 1,
                    cursorColumn = 0,
                )
        }
        syncCursorFromState()
    }

    private fun handleToggleReadOnly() {
        _state.value = _state.value.copy(isReadOnly = !_state.value.isReadOnly)
    }

    /**
     * 即将写盘的全文：把 LF 行缓冲还原成 [NativeEditorState.lineSeparator] 风格。
     *
     * 宿主若自己走文件写入（而非 [save]），也应取这里的结果，否则 CRLF 文档会被悄悄改成 LF。
     */
    fun textForSave(): String =
        LineSeparator.render(_state.value.content.getText(), _state.value.lineSeparator)

    private var stagedArchiveContent: String? = null

    fun pendingArchiveContent(): String? = stagedArchiveContent

    private val saveLock = Mutex()
    private val _isSaving = MutableStateFlow(false)
    val isSaving = _isSaving.asStateFlow()

    private suspend fun runSave(block: suspend () -> Boolean): Boolean {
        if (!saveLock.tryLock()) return false
        _isSaving.value = true
        return try {
            block()
        } finally {
            _isSaving.value = false
            saveLock.unlock()
        }
    }

    suspend fun save(): Boolean = runSave { saveDocument() }

    /** Saves to the original APK entry when present, or to the local document otherwise. */
    private suspend fun saveDocument(): Boolean {
        val state = _state.value
        val path = state.filePath
        if (path.isBlank()) {
            _uiEvents.tryEmit("无法保存：没有本地路径")
            return false
        }
        val text = state.content.getText()
        val length = state.content.getLength()
        val digest = state.content.contentDigest()
        val content = LineSeparator.render(text, state.lineSeparator)
        val apk = state.sourceApkPath?.takeIf { it.isNotBlank() }
        val entry = state.sourceEntryName?.takeIf { it.isNotBlank() }
        val recompile = apk != null && entry != null
        return try {
            withContext(ioDispatcher) {
                if (apk != null && entry != null) {
                    fileBridge.validateRecompile(apk, entry, fileBridge.prepareForRecompile(content)).getOrThrow()
                } else {
                    java.io.File(path).writeText(content, Charsets.UTF_8)
                }
            }
            val current = _state.value
            if (current.filePath == path && current.sourceApkPath == state.sourceApkPath &&
                current.sourceEntryName == state.sourceEntryName
            ) {
                if (recompile) stagedArchiveContent = fileBridge.prepareForRecompile(content)
                _state.value = current.copy(
                    isModified = current.content.getLength() != length ||
                        current.content.contentDigest() != digest || current.lineSeparator != state.lineSeparator,
                    originalText = LineSeparator.normalize(text),
                    baselineLength = length,
                    baselineDigest = digest,
                    originalLineSeparator = state.lineSeparator,
                )
            }
            if (!recompile) runCatching { fileBridge.onLocalSaved(path) }
            true
        } catch (e: Exception) {
            _uiEvents.tryEmit("保存失败: ${e.message}")
            false
        }
    }

    private fun handleSave() {
        viewModelScope.launch { save() }
    }

    private fun handleRenameFile(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        _state.value = _state.value.copy(fileName = trimmed)
    }

    /**
     * 另存为：把当前内容写入 [path]，并回写 filePath/fileName 与基线，使后续保存直接覆盖新路径。
     * @return true 表示写入成功
     */
    suspend fun saveAs(path: String): Boolean = runSave { saveDocumentAs(path) }

    private suspend fun saveDocumentAs(path: String): Boolean {
        val state = _state.value
        val text = state.content.getText()
        val length = state.content.getLength()
        val digest = state.content.contentDigest()
        val content = LineSeparator.render(text, state.lineSeparator)
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        return try {
            withContext(ioDispatcher) {
                java.io.File(path).writeText(content, Charsets.UTF_8)
            }
            val current = _state.value
            if (current.filePath == state.filePath && current.sourceApkPath == state.sourceApkPath &&
                current.sourceEntryName == state.sourceEntryName
            ) {
                setSourceContext(null, null)
                _state.value = current.copy(
                    sourceApkPath = null,
                    sourceEntryName = null,
                    isModified = current.content.getLength() != length ||
                        current.content.contentDigest() != digest || current.lineSeparator != state.lineSeparator,
                    originalText = LineSeparator.normalize(text),
                    baselineLength = length,
                    baselineDigest = digest,
                    originalLineSeparator = state.lineSeparator,
                    filePath = path,
                    fileName = name,
                )
            }
            true
        } catch (e: Exception) {
            _uiEvents.tryEmit("保存失败：${e.message}")
            false
        }
    }

    private fun handleSaveAs(path: String) {
        viewModelScope.launch { saveAs(path) }
    }

    private fun handleRecompile() {
        val apkPath = sourceApkPath
        val entryName = sourceEntryName
        if (apkPath.isNullOrBlank() || entryName.isNullOrBlank()) {
            _uiEvents.tryEmit("当前文件不是来自 APK 内的 XML，无法回编译")
            return
        }
        handleSave()
    }

    private fun handleDeleteSelection() {
        // 实际写入剪贴板由界面层完成；此处仅删除选区内容。
        // 没有非空选区时一律不动刀：否则「删除」会退化成在光标处整行重写，
        // 白白压一条撤销记录并把文档标脏。
        val sel = _state.value.selection?.takeIf { it.isNotEmpty() } ?: return
        applyReplacement("", sel)
    }

    /**
     * 行首退格（VS Code 行为）：把当前行拼到上一行末尾，删除两行之间的换行。
     * 走 Block 撤销链路，一次撤销即可恢复原来的两行。
     */
    private fun handleBackspaceAtLineStart() {
        val currentState = _state.value
        val line = cursor.line.coerceIn(0, (currentState.content.lineCount - 1).coerceAtLeast(0))
        if (line <= 0) return
        val prevLine = currentState.content.getLine(line - 1)
        val curLine = currentState.content.getLine(line)
        val merged = prevLine + curLine
        val oldSlice = listOf(prevLine, curLine)
        val newSlice = listOf(merged)

        spliceLinesInPlace(currentState.content, line - 1, oldSlice.size, newSlice)
        val splicedLines = currentState.content.getLines()
        val delta = EditDelta.replaceLines(line - 1, oldSlice.size, newSlice.size)
        undoManager.push(
            EditOp.Block(
                oldLines = oldSlice,
                newLines = newSlice,
                targetStart = line - 1,
                replaceCount = oldSlice.size,
                // 撤销后光标回到操作前（当前行行首），而不是停在合并点
                undoCursorLine = line,
                undoCursorColumn = cursor.column,
            )
        )
        selectionGestureAnchor = null
        _state.value =
            currentState.copy(
                cursorLine = line - 1,
                cursorColumn = prevLine.length,
                isModified = true,
                selection = null,
                highlightVersion = currentState.highlightVersion + 1,
                contentRevision = currentState.contentRevision + 1,
                lastEditDelta = delta,
                canUndo = undoManager.canUndo,
                canRedo = undoManager.canRedo,
            )
        afterEditDelta(delta, splicedLines)
        syncCursorFromState()
    }

    private fun handleCutCurrentLine() {
        // 删除当前行（实际写入剪贴板由界面层完成）
        val currentState = _state.value
        val lines = currentState.content.getLines()
        val currentLine = cursor.line.coerceIn(0, lines.lastIndex.coerceAtLeast(0))

        // 如果只有一行，清空该行
        if (lines.size == 1) {
            applyReplacement("", SelectionRange(0, 0, 0, lines[0].length))
            return
        }

        // 如果是最后一行，删除前一行的换行符和当前行
        if (currentLine == lines.lastIndex) {
            applyReplacement("", SelectionRange(currentLine - 1, lines[currentLine - 1].length, currentLine, lines[currentLine].length))
            return
        }

        // 否则删除当前行和其后的换行符
        applyReplacement("", SelectionRange(currentLine, 0, currentLine + 1, 0))
    }

    private fun handlePasteSelection(text: String) {
        if (text.isEmpty()) return
        applyReplacement(text, _state.value.selection)
    }

    /**
     * 用 [replacement] 替换当前选区（无选区则在光标处插入），并维护光标位置、撤销栈与高亮缓存。
     */
    private fun applyReplacement(
        replacement: String,
        sel: SelectionRange?,
    ) {
        val currentState = _state.value
        val lines = currentState.content.getLines()
        val n = sel?.normalize()

        // 跨行盒选区：每行只动同一段列窗口，行与行互不影响。
        // 多行剪贴板（带换行）不走这条路 —— 盒子按行铺开粘贴语义要与换行打架，暂按普通选区处理。
        if (n != null && n.columnar && n.startLine != n.endLine && !replacement.contains('\n')) {
            applyColumnarReplacement(replacement, n, lines)
            return
        }

        // 统一归一化替换区间为 (startLine,startCol)..(endLine,endCol)；无选区时区间退化为光标点。
        val startLine: Int
        val startCol: Int
        val endLine: Int
        val endCol: Int
        if (n == null) {
            val cl = cursor.line.coerceIn(0, lines.lastIndex.coerceAtLeast(0))
            val cc = cursor.column.coerceIn(0, lines.getOrNull(cl)?.length ?: 0)
            startLine = cl
            startCol = cc
            endLine = cl
            endCol = cc
        } else {
            startLine = n.startLine.coerceIn(0, lines.lastIndex.coerceAtLeast(0))
            endLine = n.endLine.coerceIn(0, lines.lastIndex.coerceAtLeast(0))
            startCol = minOf(n.startCol, lines.getOrNull(startLine)?.length ?: 0)
            endCol = minOf(n.endCol, lines.getOrNull(endLine)?.length ?: 0)
        }

        val before = (lines.getOrNull(startLine) ?: "").substring(0, startCol)
        val after = (lines.getOrNull(endLine) ?: "").substring(endCol)
        // 剪贴板常带 CRLF，而行缓冲只认 LF：先归一再切行，免得 \r 混进列宽与高亮
        val insertLines = LineSeparator.normalize(replacement).split("\n")

        val replaced = mutableListOf<String>()
        replaced.addAll(lines.subList(0, startLine))
        val cursorLine: Int
        val cursorColumn: Int
        if (insertLines.size == 1) {
            // 单行替换/插入：首尾在同一行内合并，避免误拆成两行
            replaced.add(before + insertLines[0] + after)
            cursorLine = startLine
            cursorColumn = before.length + insertLines[0].length
        } else {
            replaced.add(before + insertLines.first())
            replaced.addAll(insertLines.subList(1, insertLines.size - 1))
            replaced.add(insertLines.last() + after)
            cursorLine = startLine + insertLines.size - 1
            cursorColumn = insertLines.last().length
        }
        replaced.addAll(lines.subList(endLine + 1, lines.size))

        val oldSlice = lines.subList(startLine, endLine + 1).toList()
        val newSlice = replaced.subList(startLine, startLine + insertLines.size).toList()
        spliceLinesInPlace(currentState.content, startLine, oldSlice.size, newSlice)
        val splicedLines = currentState.content.getLines()
        val delta = EditDelta.replaceLines(startLine, oldSlice.size, newSlice.size)
        undoManager.push(EditOp.Block(oldSlice, newSlice, startLine, oldSlice.size))
        selectionGestureAnchor = null
        _state.value =
            currentState.copy(
                cursorLine = cursorLine,
                cursorColumn = cursorColumn,
                isModified = true,
                selection = null,
                highlightVersion = currentState.highlightVersion + 1,
                contentRevision = currentState.contentRevision + 1,
                lastEditDelta = delta,
                canUndo = undoManager.canUndo,
                canRedo = undoManager.canRedo,
            )
        afterEditDelta(delta, splicedLines)
        syncCursorFromState()
    }

    /**
     * 盒选区写入：把 [box] 的列窗口在每一行都替换成 [replacement]（剪切/删除时为空串）。
     * 与 [applyReplacement] 同一条链路：块级撤销 + EditDelta 局部高亮。
     */
    private fun applyColumnarReplacement(
        replacement: String,
        box: SelectionRange,
        lines: List<String>,
    ) {
        if (lines.isEmpty()) return
        val lastRow = minOf(box.endLine, lines.lastIndex)
        val firstRow = minOf(box.startLine, lastRow)
        val replaced = lines.toMutableList()
        val oldSlice = lines.subList(firstRow, lastRow + 1).toList()
        for (row in firstRow..lastRow) {
            val text = replaced[row]
            val left = text.substring(0, minOf(box.startCol, text.length))
            val right = text.substring(minOf(box.endCol, text.length))
            replaced[row] = left + replacement + right
        }
        val newSlice = replaced.subList(firstRow, lastRow + 1).toList()
        val currentState = _state.value
        spliceLinesInPlace(currentState.content, firstRow, oldSlice.size, newSlice)
        val splicedLines = currentState.content.getLines()
        val delta = EditDelta.replaceLines(firstRow, oldSlice.size, newSlice.size)
        undoManager.push(EditOp.Block(oldSlice, newSlice, firstRow, oldSlice.size))
        selectionGestureAnchor = null
        val caretLine = cursor.line.coerceIn(firstRow, lastRow)
        val caretLen = currentState.content.getLine(caretLine).length
        _state.value =
            currentState.copy(
                cursorLine = caretLine,
                cursorColumn = minOf(box.startCol + replacement.length, caretLen),
                isModified = true,
                selection = null,
                highlightVersion = currentState.highlightVersion + 1,
                contentRevision = currentState.contentRevision + 1,
                lastEditDelta = delta,
                canUndo = undoManager.canUndo,
                canRedo = undoManager.canRedo,
            )
        afterEditDelta(delta, splicedLines)
        syncCursorFromState()
    }

    /**
     * 文档级高亮（Tree-sitter）后台整篇解析：完成后作废行 token 并重绘视口。
     * 解析期间用户又改了内容，这一版结论直接丢弃，交给下一轮。
     * [delta] 传给解析器做旧全文局部 splice，避免每键 join 整篇。
     */
    private fun startDocumentParse(
        doc: DocumentSyntaxHighlighter,
        lines: List<String>,
        delta: EditDelta? = null,
    ) {
        val previous = highlightJob
        val revision = _state.value.contentRevision
        highlightJob =
            viewModelScope.launch {
                try {
                    // 等上一轮解析彻底结束再开新的：同一 Parser 实例不并发解析
                    previous?.cancelAndJoin()
                    if (!isActive) return@launch
                    val snapshot = ArrayList(lines)
                    val edit = delta
                    val ok =
                        withContext(defaultDispatcher) {
                            runCatching { doc.parseDocument(snapshot, edit) }.getOrDefault(false)
                        }
                    if (!ok || !isActive) {
                        // 文档解析失败（无 grammar / ABI 不兼容 / 解析抛错）时不能让视口空着：
                        // TreeSitterSyntaxHighlighter 自带逐行 fallback，这里补一次可见区预热。
                        if (!ok && isActive && _state.value.performanceMode.enableSyntaxHighlight) {
                            val fallbackGen = highlightCache.generation
                            val (visStart, visEnd) = highlightCache.getVisibleRange()
                            if (visEnd > visStart) {
                                val prev = highlightCache.prevStateFor(visStart)
                                val slice =
                                    withContext(defaultDispatcher) {
                                        BackgroundLexWorker.warmSlice(
                                            highlighter = highlighter,
                                            lines = snapshot,
                                            fromIndex = visStart,
                                            toExclusive = visEnd,
                                            prevState = prev,
                                            deadline =
                                                BackgroundLexWorker.markNowPlus(
                                                    HighlightCache.BackgroundSliceBudget,
                                                ),
                                            retainTokens = true,
                                        )
                                    }
                                if (highlightCache.generation == fallbackGen) {
                                    highlightCache.invalidateLineTokens()
                                    highlightCache.applyLexSlice(slice, fallbackGen)
                                    highlightCache.revalidateVisibleExact(snapshot, fallbackGen)
                                    _state.value =
                                        _state.value.copy(
                                            highlightVersion = _state.value.highlightVersion + 1,
                                        )
                                }
                            }
                        }
                        return@launch
                    }
                    if (_state.value.contentRevision != revision) return@launch
                    highlightCache.invalidateLineTokens()
                    val (visStart, visEnd) = highlightCache.getVisibleRange()
                    if (visEnd > visStart) {
                        highlightCache.tokenizeVisibleRange(
                            startLine = visStart,
                            endLine = visEnd,
                            lines = _state.value.content.getLines(),
                            expectedGen = highlightCache.generation,
                        )
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    reportError("DocumentParse", t)
                }
            }
    }

    private fun startIncrementalHighlight(lines: List<String>) {
        // 文档级高亮（Tree-sitter）：后台整篇解析，与逐行 warm 互斥
        val doc = highlighter as? DocumentSyntaxHighlighter
        if (doc != null) {
            startDocumentParse(doc, lines, delta = null)
            return
        }
        val previous = highlightJob
        highlightJob =
            viewModelScope.launch {
                try {
                    previous?.cancelAndJoin()
                    if (!isActive) return@launch
                    val mode = _state.value.performanceMode
                    if (!mode.enableSyntaxHighlight || lines.isEmpty()) return@launch
                    val expectedGen = highlightCache.generation
                    val snapshot = ArrayList(lines)
                    val lex = highlighter
                    val total = snapshot.size
                    var from = highlightCache.getStateReadyUpTo().coerceIn(0, total)
                    var viewportCaughtUp = false
                    while (from < total) {
                        if (!isActive) break
                        val (visStart, visEnd) = highlightCache.getVisibleRange()
                        if (visEnd > from && highlightCache.hasHeuristicIn(visStart, visEnd)) {
                            viewportCaughtUp = false
                        }
                        val priorityEnd =
                            if (!viewportCaughtUp && visEnd > from) {
                                visEnd.coerceIn(from + 1, total)
                            } else {
                                total
                            }
                        val prev = highlightCache.prevStateFor(from)
                        val slice =
                            withContext(defaultDispatcher) {
                                BackgroundLexWorker.warmSlice(
                                    highlighter = lex,
                                    lines = snapshot,
                                    fromIndex = from,
                                    toExclusive = priorityEnd,
                                    prevState = prev,
                                    deadline = BackgroundLexWorker.markNowPlus(HighlightCache.BackgroundSliceBudget),
                                    retainTokens = mode.eagerFullHighlight,
                                )
                            }
                        if (highlightCache.generation != expectedGen) break
                        val progressed = highlightCache.applyLexSlice(slice, expectedGen)
                        if (progressed == null || progressed <= from) break
                        from = progressed
                        if (!viewportCaughtUp && from >= highlightCache.getVisibleRange().second) {
                            viewportCaughtUp = true
                            highlightCache.revalidateVisibleExact(snapshot, expectedGen)
                        }
                        // 逐片写整状态会让 collectAsState 的屏幕级组合整体失效。
                        // applyLexSlice 在 retainTokens 时已 bumpDisplay()，行渲染的
                        // highlightVersion + displayEpoch 组合键足以触发细粒度重组，
                        // 这里不再重复写 NativeEditorState。
                        yield()
                    }
                    if (highlightCache.getStateReadyUpTo() >= total) {
                        highlightCache.revalidateVisibleExact(snapshot, expectedGen)
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    reportError("IncrementalHighlight", t)
                }
            }
    }

    /**
     * 以纯文本载入编辑器（不走文件 IO），用于内存内容编辑场景（如 smali 编辑）。
     * 设定语言、基线文本与只读态，重建高亮缓存并在主线程分块渐进上色。
     * [session] 用来恢复上次的浏览位置（如切走再切回同一个类），语言仍以调用方指定为准。
     */
    fun loadContent(
        text: String,
        fileName: String,
        language: EditorLanguage,
        readOnly: Boolean = false,
        session: EditorSession? = null,
    ) {
        // 与磁盘载入同理：装载期间置位，宿主据此作废采到的空会话
        _state.value = _state.value.copy(isLoading = true, error = null)
        viewModelScope.launch {
            try {
                val separator = LineSeparator.detect(text)
                val lfText = LineSeparator.normalize(text)
                installDocument(
                    newContent = LineBufferFactory.create(lfText),
                    filePath = "",
                    fileName = fileName,
                    language = language,
                    separator = separator,
                    originalSeparator = separator,
                    baselineText = lfText,
                    modified = false,
                    readOnly = readOnly,
                    fileSize = text.length.toLong(),
                    session = session,
                )
            } catch (t: Throwable) {
                reportError("loadContent", t)
            }
        }
    }

    /**
     * 恢复上次离开时未保存的草稿：内容用草稿，基线用磁盘现存文本（读不到就按空算），
     * 于是打开即「已修改」，保存会写回原路径。
     * [filePath] 传空串即便签态：没有磁盘基线，标题取会话里的 [EditorSession.fileName]。
     */
    fun loadDraft(
        draftText: String,
        filePath: String,
        session: EditorSession? = null,
    ) {
        _state.value = _state.value.copy(isLoading = true, error = null)
        viewModelScope.launch {
            try {
                val diskText =
                    if (filePath.isBlank()) {
                        ""
                    } else {
                        withContext(ioDispatcher) {
                            runCatching {
                                fileSystem.source(filePath.toPath()).buffer().use { it.readUtf8() }
                            }.getOrDefault("")
                        }
                    }
                val lfDraft = LineSeparator.normalize(draftText)
                val baseline = LineSeparator.normalize(diskText)
                // 草稿里保留的是用户选的风格，磁盘那份才是基线；只改风格没改字面也要算已修改
                val separator = session?.lineSeparator ?: LineSeparator.detect(draftText)
                val originalSeparator = LineSeparator.detect(diskText)
                val language = session?.language ?: EditorLanguage.fromFileName(filePath)
                installDocument(
                    newContent = LineBufferFactory.create(lfDraft),
                    filePath = filePath,
                    fileName = session?.fileName?.takeIf { it.isNotBlank() }
                        ?: filePath.substringAfterLast('/').substringAfterLast('\\'),
                    language = language,
                    separator = separator,
                    originalSeparator = originalSeparator,
                    baselineText = baseline,
                    modified = baseline != lfDraft || separator != originalSeparator,
                    readOnly = false,
                    fileSize = draftText.length.toLong(),
                    session = session,
                )
            } catch (t: Throwable) {
                reportError("loadDraft", t)
            }
        }
    }

    /**
     * 采集当前会话交给宿主持久化。
     * 光标取热路径 holder 而非 StateFlow 镜像：镜像是去抖的，关闭瞬间可能还停在上一处。
     * 载入中/载入失败时没有可信坐标，返回空会话（宿主按 lineCount==0 忽略即可）。
     */
    fun currentSession(): EditorSession {
        val state = _state.value
        if (state.isLoading || state.error != null || state.showLargeFileWarning != null) {
            return EditorSession()
        }
        return EditorSession(
            cursorLine = cursor.line,
            cursorColumn = cursor.column,
            selection = state.selection,
            collapsedFoldStarts = state.collapsedFolds,
            language = state.language,
            lineSeparator = state.lineSeparator,
            fileName = state.fileName,
            lineCount = state.content.lineCount,
        )
    }

    /** 当前编辑器全文。 */
    fun getText(): String = _state.value.content.getText()

    /** 标记内容已保存：清除修改标记并以当前全文作为新基线。 */
    fun markAsSaved() {
        val state = _state.value
        _state.value =
            state.copy(
                isModified = false,
                originalText = LineSeparator.normalize(state.content.getText()),
                baselineLength = state.content.getLength(),
                baselineDigest = state.content.contentDigest(),
                originalLineSeparator = state.lineSeparator,
            )
    }
}
