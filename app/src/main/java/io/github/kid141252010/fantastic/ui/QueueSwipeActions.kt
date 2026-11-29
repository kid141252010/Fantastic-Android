package io.github.kid141252010.fantastic.ui

import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.PlaylistAdd
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.kid141252010.fantastic.playback.QueueInsertion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sign

private val PlayNextSwipe = listOf(QueueInsertion.PlayNext)
private val BothQueueSwipes = listOf(QueueInsertion.AddToQueue, QueueInsertion.PlayNext)

internal fun queueSwipeActions(canEditQueue: Boolean, canAddToQueueSection: Boolean): List<QueueInsertion> = when {
    !canEditQueue -> emptyList()
    canAddToQueueSection -> BothQueueSwipes
    else -> PlayNextSwipe
}

internal val QueueInsertion.swipeLabel: String
    get() = when (this) {
        QueueInsertion.AddToQueue -> AppText.get(R.string.player_add_queue)
        QueueInsertion.PlayNext -> AppText.get(R.string.player_play_next)
    }

internal val LocalQueueSwipeCoordinator = staticCompositionLocalOf { QueueSwipeCoordinator() }

internal class QueueSwipeCoordinator {
    private var active: QueueSwipeState? = null

    fun activate(state: QueueSwipeState) {
        if (active !== state) {
            active?.close()
            active = state
        }
    }

    fun release(state: QueueSwipeState) {
        if (active === state) active = null
    }
}

@Composable
internal fun QueueSwipeRow(
    modifier: Modifier,
    actions: List<QueueInsertion>,
    onAction: (QueueInsertion) -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val coordinator = LocalQueueSwipeCoordinator.current
    val state = remember(actions, scope) { QueueSwipeState(scope, actions.size) }
    val latestOnAction by rememberUpdatedState(onAction)
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    DisposableEffect(state, coordinator) {
        onDispose {
            coordinator.release(state)
            state.dispose()
        }
    }
    Box(modifier.fillMaxWidth().clipToBounds().onSizeChanged { state.resize(it.width) }
        .pointerInput(state, coordinator, direction) {
            val tracker = VelocityTracker()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                coordinator.activate(state)
                val logicalX = if (direction > 0f) down.position.x else size.width - down.position.x
                if (logicalX < state.offset) return@awaitEachGesture
                val wasOpen = state.offset > 0f
                if (wasOpen) down.consume()
                // Finish this DOWN's Main pass before the slop helper starts waiting for movement.
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                tracker.resetTracking()
                tracker.addPosition(down.uptimeMillis, down.position)
                var overSlop = 0f
                val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                    val delta = change.positionChange()
                    if ((over * direction > 0f || state.offset > 0f) &&
                        atan2(abs(delta.y), abs(delta.x)) < Math.PI.toFloat() / 6f
                    ) {
                        overSlop = over * direction
                        tracker.addPosition(change.uptimeMillis, change.position)
                        change.consume()
                    }
                }
                if (drag == null) {
                    if (wasOpen) state.close()
                    return@awaitEachGesture
                }
                state.stopAnimation()
                state.dragBy(overSlop)
                var released = false
                try {
                    released = horizontalDrag(drag.id) { change ->
                        tracker.addPosition(change.uptimeMillis, change.position)
                        state.dragBy(change.positionChange().x * direction)
                        change.consume()
                    }
                } finally {
                    if (!released) state.close()
                }
                if (released) state.settle(tracker.calculateVelocity().x * direction) {
                    latestOnAction(actions.first())
                }
            }
        }) {
        Layout(
            modifier = Modifier.matchParentSize(),
            content = {
                actions.forEachIndexed { index, action ->
                    val enabled by remember(state, index) {
                        derivedStateOf {
                            state.actionWidth > 0f && state.offset >= state.actionWidth * (index + 1) &&
                                (index == 0 || state.offset <= state.actionWidth * actions.size)
                        }
                    }
                    val color = when (action) {
                        QueueInsertion.AddToQueue -> if (dark) Color(0xFFFF9F0A) else Color(0xFFFF9500)
                        QueueInsertion.PlayNext -> if (dark) Color(0xFF5E5CE6) else Color(0xFF5856D6)
                    }
                    Box(Modifier.clipToBounds().background(color).clickable(enabled = enabled) {
                        state.stopAnimation()
                        latestOnAction(action)
                        state.close()
                    }, contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (action == QueueInsertion.AddToQueue)
                                Icons.AutoMirrored.Outlined.PlaylistAdd else Icons.AutoMirrored.Outlined.PlaylistPlay,
                            contentDescription = action.swipeLabel,
                            tint = Color.White,
                            modifier = Modifier.size(24.dp).graphicsLayer {
                                val visible = if (index == 0) 1f else 1f - state.fullSwipeProgress
                                alpha = visible
                                scaleX = visible
                                scaleY = visible
                            },
                        )
                    }
                }
            },
        ) { measurables, constraints ->
            val distance = state.offset.roundToInt().coerceIn(0, constraints.maxWidth)
            val secondaryWidth = if (actions.size > 1)
                ((state.offset - state.actionWidth).coerceIn(0f, state.actionWidth) *
                    (1f - state.fullSwipeProgress)).roundToInt().coerceIn(0, distance) else 0
            val primary = measurables[0].measure(Constraints.fixed(distance - secondaryWidth, constraints.maxHeight))
            val secondary = measurables.getOrNull(1)?.measure(Constraints.fixed(secondaryWidth, constraints.maxHeight))
            layout(constraints.maxWidth, constraints.maxHeight) {
                primary.placeRelative(0, 0)
                secondary?.placeRelative(primary.width, 0)
            }
        }
        content(Modifier.offset { IntOffset((state.offset * direction).roundToInt(), 0) })
    }
}

/** Distances and speeds are normalized to the measured row width, not screen dp. */
internal class QueueSwipeState(private val scope: CoroutineScope, private val actionCount: Int) {
    private var widthPx by mutableIntStateOf(0)
    var offset by mutableFloatStateOf(0f)
        private set
    private var animation: Job? = null
    val actionWidth: Float get() = widthPx * .25f
    private val revealedWidth: Float get() = actionWidth * actionCount
    private val fullSwipeThreshold: Float get() = revealedWidth + (widthPx - revealedWidth) * .2f
    val fullSwipeProgress: Float
        get() = if (fullSwipeThreshold > revealedWidth)
            ((offset - revealedWidth) / (fullSwipeThreshold - revealedWidth)).coerceIn(0f, 1f) else 0f

    fun resize(width: Int) {
        if (widthPx == width) return
        dispose()
        widthPx = width
    }

    fun stopAnimation() {
        animation?.cancel()
        animation = null
    }

    fun dragBy(delta: Float) {
        val resistance = if (delta > 0f && offset >= actionWidth && offset < revealedWidth) .6f else 1f
        offset = (offset + delta * resistance).coerceIn(0f, widthPx.toFloat())
    }

    fun settle(velocity: Float, onFullSwipe: () -> Unit) {
        if (widthPx <= 0 || offset <= 0f) {
            close()
            return
        }
        val fullSwipe = offset >= fullSwipeThreshold ||
            (offset > revealedWidth * .3f && velocity > widthPx * 6f)
        val target = if (fullSwipe) widthPx.toFloat() else {
            val velocityStep = if (abs(velocity) > actionWidth) velocity.sign.toInt() else 0
            ((offset / actionWidth + .7f).toInt() + velocityStep).coerceIn(0, actionCount) * actionWidth
        }
        animateTo(target, 400f) {
            if (fullSwipe) {
                onFullSwipe()
                close()
            }
        }
    }

    fun close() = animateTo(0f, 1500f)

    fun dispose() {
        stopAnimation()
        offset = 0f
    }

    private fun animateTo(target: Float, stiffness: Float, onFinished: () -> Unit = {}) {
        stopAnimation()
        if (offset == target) {
            onFinished()
            return
        }
        animation = scope.launch {
            animate(offset, target, animationSpec = spring(stiffness = stiffness)) { value, _ ->
                offset = value.coerceIn(0f, widthPx.toFloat())
            }
            offset = target
            animation = null
            onFinished()
        }
    }
}
