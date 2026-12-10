package zhiqiu.codeeditor.components

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.stringResource
import zhiqiu.applewidgets.kmp.oink.basic.OinkIcon
import zhiqiu.applewidgets.kmp.oink.theme.OinkTheme
import zhiqiu.codeeditor.NativeEditorState
import zhiqiu.codeeditor.displayName
import zhiqiu.codeeditor.generated.resources.Res
import zhiqiu.codeeditor.generated.resources.editor_chars
import zhiqiu.codeeditor.generated.resources.editor_change_font
import zhiqiu.codeeditor.generated.resources.editor_change_line_separator
import zhiqiu.codeeditor.generated.resources.editor_cursor_position
import zhiqiu.codeeditor.generated.resources.editor_go_to_line
import zhiqiu.codeeditor.generated.resources.editor_read_only

@Composable
fun NativeEditorStatusBar(
    state: NativeEditorState,
    modifier: Modifier = Modifier,
    onLineSeparatorClick: (() -> Unit)? = null,
    onFontFamilyClick: (() -> Unit)? = null,
    onPositionClick: (() -> Unit)? = null,
) {
    val colors = OinkTheme.colors
    val desktop = isDesktopPlatform()
    val separator = with(LocalDensity.current) { 1f.toDp() }
    Column(modifier.fillMaxWidth().background(colors.card)) {
        Box(Modifier.fillMaxWidth().height(separator).background(colors.line))
        BoxWithConstraints(Modifier.fillMaxWidth().navigationBarsPadding()) {
            val spacious = maxWidth >= 640.dp
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = if (desktop) 29.dp else 38.dp)
                    .padding(horizontal = if (desktop) 10.dp else 6.dp),
                horizontalArrangement = Arrangement.spacedBy(if (spacious) 10.dp else 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusItem(
                    text = stringResource(Res.string.editor_cursor_position, state.cursorLine + 1, state.cursorColumn + 1),
                    prominent = true,
                    onClickLabel = stringResource(Res.string.editor_go_to_line),
                    onClick = onPositionClick,
                )
                if (state.isReadOnly) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(horizontal = 4.dp),
                    ) {
                        val label = stringResource(Res.string.editor_read_only)
                        OinkIcon(Icons.Outlined.Lock, if (spacious) null else label, tint = colors.text2, size = 12.dp)
                        if (spacious) BasicText(label, style = OinkTheme.textStyles.caption.copy(color = colors.text2, fontSize = 11.sp))
                    }
                }
                if (spacious) StatusItem(stringResource(Res.string.editor_chars, state.content.getLength()))

                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(if (spacious) 7.dp else 0.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusItem(state.language.displayName)
                    StatusItem(
                        state.lineSeparator.displayName,
                        onClickLabel = stringResource(Res.string.editor_change_line_separator),
                        onClick = onLineSeparatorClick,
                    )
                    StatusItem("UTF-8")
                    StatusItem(
                        editorFontDisplayName(state.fontFamilyId),
                        onClickLabel = stringResource(Res.string.editor_change_font),
                        onClick = onFontFamilyClick,
                    )
                    if (!spacious) StatusItem(stringResource(Res.string.editor_chars, state.content.getLength()))
                }
            }
        }
    }
}

@Composable
private fun StatusItem(
    text: String,
    prominent: Boolean = false,
    onClickLabel: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val colors = OinkTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val background = when {
        hovered || focused -> colors.fillHover
        prominent -> colors.fill
        else -> Color.Transparent
    }
    val action = if (onClick != null) {
        Modifier.hoverable(interaction).clickable(
            interactionSource = interaction,
            indication = LocalIndication.current,
            onClickLabel = onClickLabel,
            role = Role.Button,
            onClick = onClick,
        )
    } else Modifier
    Box(
        modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(background)
            .then(action).heightIn(min = if (isDesktopPlatform()) 23.dp else 34.dp)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = OinkTheme.textStyles.caption.copy(
                color = if (prominent) colors.text else colors.text2,
                fontSize = 11.sp,
                fontWeight = if (prominent) FontWeight.Medium else FontWeight.Normal,
            ),
            maxLines = 1,
        )
    }
}
