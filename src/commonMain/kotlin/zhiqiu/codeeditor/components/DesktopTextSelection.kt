package zhiqiu.codeeditor.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import zhiqiu.codeeditor.text.CaretPosition

private data class TextClick(val position: Offset, val releaseTime: Long, val count: Int)

@Composable
internal fun Modifier.desktopTextSelection(
    document: Any,
    listState: LazyListState,
    horizontalScroll: ScrollState?,
    onPointerType: (PointerType) -> Unit,
    hitTest: (Offset) -> CaretPosition,
    selectionAnchor: () -> CaretPosition,
    onClick: (CaretPosition, Int) -> Unit,
    onDrag: (CaretPosition, CaretPosition) -> Unit,
    onCommit: (CaretPosition, CaretPosition) -> Unit,
    onDragFinished: () -> Unit,
): Modifier {
    val pointerType by rememberUpdatedState(onPointerType)
    val hit by rememberUpdatedState(hitTest)
    val anchorForExtension by rememberUpdatedState(selectionAnchor)
    val click by rememberUpdatedState(onClick)
    val drag by rememberUpdatedState(onDrag)
    val commit by rememberUpdatedState(onCommit)
    val finish by rememberUpdatedState(onDragFinished)

    // Observe the viewport before the text field or an individual row sees the gesture.
    // A click can move the input field onto a different row between presses.
    return pointerHoverIcon(PointerIcon.Text, overrideDescendants = true)
        .pointerInput(document, listState, horizontalScroll) {
            coroutineScope {
                var previousClick: TextClick? = null
                val dragSlop = 2.dp.toPx()
                val clickSlop = 5.dp.toPx()
                val edge = 12.dp.toPx()
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val down = event.changes.firstOrNull { it.changedToDownIgnoreConsumed() } ?: continue
                        pointerType(down.type)
                        if (down.type != PointerType.Mouse || !event.buttons.isPrimaryPressed) {
                            previousClick = null
                            continue
                        }

                        down.consume()
                        val start = down.position
                        val shift = event.keyboardModifiers.isShiftPressed
                        val count = previousClick?.let { last ->
                            val elapsed = down.uptimeMillis - last.releaseTime
                            if (!shift && elapsed in 0..viewConfiguration.doubleTapTimeoutMillis &&
                                (start - last.position).getDistance() <= clickSlop
                            ) last.count + 1 else 1
                        } ?: 1
                        val target = hit(start)
                        val anchor = if (shift) anchorForExtension() else target
                        if (shift) commit(anchor, target) else click(target, count)
                        var lastPosition = start
                        var dragging = false
                        var scrollJob: Job? = null
                        try {
                            while (true) {
                                val next = awaitPointerEvent(PointerEventPass.Initial)
                                if (next.type == PointerEventType.Scroll) continue
                                val change = next.changes.firstOrNull { it.id == down.id } ?: break
                                change.consume()
                                lastPosition = change.position

                                if (!change.pressed || !next.buttons.isPrimaryPressed) {
                                    if (dragging) commit(anchor, hit(lastPosition))
                                    previousClick =
                                        if (!dragging && !shift && count < 3 && !change.pressed) {
                                            TextClick(start, change.uptimeMillis, count)
                                        } else {
                                            null
                                        }
                                    break
                                }
                                if (!dragging && (lastPosition - start).getDistance() < dragSlop) continue
                                dragging = true
                                previousClick = null
                                drag(anchor, hit(lastPosition))

                                fun scrollDelta() = Offset(
                                    edgeScrollDelta(lastPosition.x, size.width, edge),
                                    edgeScrollDelta(lastPosition.y, size.height, edge),
                                )

                                if (scrollDelta() == Offset.Zero) {
                                    scrollJob?.cancel()
                                } else if (scrollJob?.isActive != true) {
                                    scrollJob = launch {
                                        while (true) {
                                            val moved = withFrameNanos {
                                                val delta = scrollDelta()
                                                val scrolledX = if (delta.x != 0f) {
                                                    horizontalScroll?.dispatchRawDelta(delta.x) ?: 0f
                                                } else {
                                                    0f
                                                }
                                                val scrolledY = if (delta.y != 0f) listState.dispatchRawDelta(delta.y) else 0f
                                                scrolledX != 0f || scrolledY != 0f
                                            }
                                            if (!moved) break
                                            drag(anchor, hit(lastPosition))
                                        }
                                    }
                                }
                            }
                        } finally {
                            scrollJob?.cancel()
                            if (dragging) finish()
                        }
                    }
                }
            }
        }
}

private fun edgeScrollDelta(position: Float, extent: Int, edge: Float): Float {
    val margin = minOf(edge, extent / 4f)
    return when {
        position < margin -> (position - margin).coerceAtLeast(-3 * edge)
        position > extent - margin -> (position - extent + margin).coerceAtMost(3 * edge)
        else -> 0f
    }
}
