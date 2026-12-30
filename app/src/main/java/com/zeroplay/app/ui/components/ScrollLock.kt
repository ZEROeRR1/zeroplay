package com.zeroplay.app.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

/**
 * Coordinates vertical-first scroll priority between a parent vertical list
 * (e.g. HomeScreen, Collections, MyStuff) and nested horizontal containers
 * (HeroBanner HorizontalPager, MediaRow LazyRow, MyStuff HorizontalPager).
 *
 * Observes pointer movement in [PointerEventPass.Initial] WITHOUT consuming
 * events: if the gesture moves vertically or diagonally-vertically, horizontal
 * children yield immediately via [horizontalLocked], preventing accidental
 * sideways jumps during fast thumb scrolling.
 */
@Stable
class VerticalScrollLockState {
    var horizontalLocked by mutableStateOf(false)
        internal set
}

val LocalVerticalScrollLock = compositionLocalOf { VerticalScrollLockState() }

@Composable
fun ProvideVerticalScrollLock(
    content: @Composable (VerticalScrollLockState) -> Unit,
) {
    val state = remember { VerticalScrollLockState() }
    CompositionLocalProvider(LocalVerticalScrollLock provides state) {
        content(state)
    }
}

fun Modifier.verticalScrollDominant(
    state: VerticalScrollLockState,
    verticalBias: Float = 0.85f,
): Modifier = pointerInput(state, verticalBias) {
    val slop = viewConfiguration.touchSlop
    val detectThreshold = slop * 0.6f
    awaitEachGesture {
        val down = awaitFirstDown(
            requireUnconsumed = false,
            pass = PointerEventPass.Initial,
        )
        state.horizontalLocked = false
        var decided = false
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                if (!decided) {
                    val absDx = abs(change.position.x - down.position.x)
                    val absDy = abs(change.position.y - down.position.y)
                    if (absDx > detectThreshold || absDy > detectThreshold) {
                        // Lock horizontal children whenever the drag is vertical
                        // or diagonally vertical (e.g. typical one-handed thumb flick).
                        state.horizontalLocked = absDy >= absDx * verticalBias
                        decided = true
                    }
                }
            }
        } finally {
            state.horizontalLocked = false
        }
    }
}
