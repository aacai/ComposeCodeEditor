package zhiqiu.codeeditor

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import zhiqiu.codeeditor.buffer.ContentDigest
import zhiqiu.codeeditor.buffer.LargeFileStrategy
import zhiqiu.codeeditor.buffer.LineBuffer
import zhiqiu.codeeditor.buffer.PerformanceMode

/**
 * 「选中文件 → 编辑器装载」链路的性能回归约束。
 *
 * 不在这里断言绝对耗时（CI 机器波动太大），而是断言造成卡顿的结构性指标：
 * 性能模式正确降级、整状态写入次数受控、全文摘要单次扫描结果正确。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EditorOpenPerformanceTest {
    private val testDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setup() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun ninetyKbTextFallsBackToPerformanceMode() {
        assertEquals(PerformanceMode.FULL, LargeFileStrategy.getPerformanceMode(32 * 1024, 400))
        assertEquals(
            PerformanceMode.PERFORMANCE,
            LargeFileStrategy.getPerformanceMode(90 * 1024, 0),
            "仅按大小预判时也应降级，避免装载前就按 FULL 规划",
        )
        assertEquals(
            PerformanceMode.PERFORMANCE,
            LargeFileStrategy.getPerformanceMode(90 * 1024, 3000),
            "约 90KB 的常见文本不应吃满逐行/全文功能",
        )
        assertEquals(
            PerformanceMode.PERFORMANCE,
            LargeFileStrategy.getPerformanceMode(90 * 1024, 200),
            "长行文件同样不该因为行数少而回到 FULL",
        )
    }

    @Test
    fun lineBufferDigestMatchesSinglePassFullScan() {
        val text = (0 until 3_000).joinToString("\n") { "line $it fun main() { val x = $it }" }
        val buffer = LineBuffer(text)
        assertEquals(text.length, buffer.getLength())
        assertEquals(ContentDigest.of(text), buffer.contentDigest())
        assertEquals(3_000, buffer.lineCount)
    }

    @Test
    fun loadingLargeTextDoesNotEmitPerHighlightSlice() =
        runTest {
            val viewModel = NativeEditorViewModel(defaultDispatcher = testDispatcher)
            val text = (0 until 3_000).joinToString("\n") { "line $it fun main() { val x = $it }" }
            var emissions = 0
            val collector =
                launch {
                    try {
                        viewModel.state.collect { emissions++ }
                    } catch (_: CancellationException) {
                        // 收集器在断言后主动取消
                    }
                }
            yield()

            viewModel.loadContent(text, "big.txt", EditorLanguage.PlainText)
            advanceUntilIdle()

            assertEquals(
                PerformanceMode.PERFORMANCE,
                viewModel.state.value.performanceMode,
            )
            assertTrue(
                emissions <= 4,
                "装载期间整状态写入应受控（初始 + loading + document），实际 $emissions 次",
            )
            collector.cancel()
        }
}
