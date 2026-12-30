package com.zeroplay.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier

/**
 * Scroll-priority seam kept for call-site compatibility across Home, Search,
 * Collections, MyStuff, and AnimeCalendar.
 *
 * Previously this flipped a `mutableStateOf(Boolean)` on every finger down,
 * vertical drag start, and release — forcing every visible LazyRow and
 * HorizontalPager to recompose mid-scroll (a major source of Home lag compared
 * to CollectionGridScreen, which does not use it).
 *
 * Compose's built-in gesture slop already arbitrates vertical vs horizontal
 * drags without recomposition or an extra PointerEventPass.Initial loop.
 */
@Stable
class VerticalScrollLockState {
    var horizontalLocked: Boolean = false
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
): Modifier = this
