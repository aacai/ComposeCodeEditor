package zhiqiu.codeeditor.components

import androidx.compose.foundation.HorizontalScrollbar as FoundationHorizontalScrollbar
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import zhiqiu.applewidgets.kmp.oink.theme.OinkTheme

/** 降低横向滚动条的静止对比度，让它与状态栏保持清楚的视觉层级。 */
@Composable
internal actual fun HorizontalScrollbar(
    scrollState: ScrollState,
    modifier: Modifier,
) {
    FoundationHorizontalScrollbar(
        adapter = rememberScrollbarAdapter(scrollState = scrollState),
        modifier = modifier,
        style =
            ScrollbarStyle(
                minimalHeight = 16.dp,
                thickness = 9.dp,
                shape = RoundedCornerShape(4.5.dp),
                hoverDurationMillis = 120,
                unhoverColor = OinkTheme.colors.scrollbar.copy(alpha = 0.48f),
                hoverColor = OinkTheme.colors.scrollbarHover,
            ),
    )
}
