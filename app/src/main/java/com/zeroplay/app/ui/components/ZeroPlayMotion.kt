package com.zeroplay.app.ui.components

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.navigation.NavBackStackEntry
import com.zeroplay.app.ZeroPlayApp
import com.zeroplay.app.tv.TvMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Single centralized motion system for ZeroPlay.
 *
 * Recreates the default Hikari poster reveal from scratch using a lightweight
 * Compose Modifier.Node (LayoutModifierNode + placeWithLayer) with zero
 * Modifier.composed sub-compositions, zero Animatable allocations, and zero
 * onGloballyPositioned/boundsInWindow tracking. When toggled OFF in Settings,
 * returns Modifier unchanged (0 overhead).
 */
object ZeroPlayMotion {

    // ---- Shared Easing & Timing Tokens ----
    val EmphasizedDecelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)
    val StandardEasing: Easing = FastOutSlowInEasing

    /** 12 frames at 60Hz — crisp Hikari rise without lingering. */
    const val POSTER_REVEAL_MS = 200
    const val IMAGE_CROSSFADE_MS = 160
    const val NAV_DURATION_MS = 240
    const val DIALOG_DURATION_MS = 170

    fun <T> snappySpring() = spring<T>(
        dampingRatio = 0.82f,
        stiffness = Spring.StiffnessMediumLow,
    )

    @Volatile
    private var cachedReducedMotion: Boolean? = null

    fun isReducedMotion(context: Context): Boolean {
        cachedReducedMotion?.let { return it }
        val off = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
        cachedReducedMotion = off
        return off
    }

    // ---- Hikari-Style Poster Reveal (zero-allocation Modifier.Node, GPU layer only) ----
    fun Modifier.posterReveal(axis: RevealAxis): Modifier {
        val ctx = runCatching { ZeroPlayApp.instance }.getOrNull() ?: return this
        ScrollReveal.ensureLoaded(ctx)
        if (!ScrollReveal.enabled || isReducedMotion(ctx) || TvMode.isTv) {
            return this
        }
        return this then PosterRevealElement(axis)
    }

    // ---- Coil Native Image Crossfade ----
    fun imageModel(
        context: Context,
        model: Any?,
        durationMs: Int = IMAGE_CROSSFADE_MS,
    ): Any? {
        if (model == null) return null
        val reduced = isReducedMotion(context)
        if (!reduced && durationMs == IMAGE_CROSSFADE_MS) return model
        val ms = if (reduced) 0 else durationMs
        return when (model) {
            is coil.request.ImageRequest -> model.newBuilder().crossfade(ms).build()
            else -> coil.request.ImageRequest.Builder(context)
                .data(model)
                .crossfade(ms)
                .build()
        }
    }

    // ---- Navigation Transitions (AppNav NavHost) ----
    object Nav {
        fun enter(): AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = {
            fadeIn(tween(NAV_DURATION_MS, easing = EmphasizedDecelerate)) +
                slideInHorizontally(tween(NAV_DURATION_MS, easing = EmphasizedDecelerate)) { it / 12 } +
                scaleIn(
                    initialScale = 0.98f,
                    animationSpec = tween(NAV_DURATION_MS, easing = EmphasizedDecelerate),
                )
        }

        fun exit(): AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = {
            fadeOut(tween(NAV_DURATION_MS - 40, easing = StandardEasing)) +
                slideOutHorizontally(tween(NAV_DURATION_MS, easing = StandardEasing)) { -it / 16 }
        }

        fun popEnter(): AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = {
            fadeIn(tween(NAV_DURATION_MS, easing = EmphasizedDecelerate)) +
                slideInHorizontally(tween(NAV_DURATION_MS, easing = EmphasizedDecelerate)) { -it / 16 }
        }

        fun popExit(): AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = {
            fadeOut(tween(NAV_DURATION_MS - 40, easing = StandardEasing)) +
                slideOutHorizontally(tween(NAV_DURATION_MS, easing = StandardEasing)) { it / 12 } +
                scaleOut(
                    targetScale = 0.98f,
                    animationSpec = tween(NAV_DURATION_MS, easing = StandardEasing),
                )
        }
    }

    // ---- Dialog / Overlay Entrance ----
    @Composable
    fun rememberDialogAppear(): Float {
        val appear = remember { Animatable(0f) }
        LaunchedEffect(Unit) {
            appear.animateTo(
                1f,
                tween(durationMillis = DIALOG_DURATION_MS, easing = EmphasizedDecelerate),
            )
        }
        return appear.value
    }
}

private data class PosterRevealElement(
    val axis: RevealAxis,
) : ModifierNodeElement<PosterRevealNode>() {
    override fun create(): PosterRevealNode = PosterRevealNode(axis)

    override fun update(node: PosterRevealNode) {
        node.axis = axis
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "posterReveal"
        properties["axis"] = axis
    }
}

private class PosterRevealNode(
    var axis: RevealAxis,
) : Modifier.Node(), LayoutModifierNode {

    private var progress by mutableFloatStateOf(0f)
    private var animJob: Job? = null

    override fun onAttach() {
        animJob?.cancel()
        progress = 0f
        animJob = coroutineScope.launch {
            try {
                val durationNanos = ZeroPlayMotion.POSTER_REVEAL_MS * 1_000_000L
                var startNanos = -1L
                while (true) {
                    val done = withFrameNanos { frameNanos ->
                        if (startNanos < 0L) startNanos = frameNanos
                        val elapsed = frameNanos - startNanos
                        if (elapsed >= durationNanos) {
                            progress = 1f
                            true
                        } else {
                            val fraction = (elapsed.toFloat() / durationNanos.toFloat())
                                .coerceIn(0f, 1f)
                            progress = ZeroPlayMotion.EmphasizedDecelerate.transform(fraction)
                            false
                        }
                    }
                    if (done) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                progress = 1f
            } finally {
                animJob = null
            }
        }
    }

    override fun onDetach() {
        animJob?.cancel()
        animJob = null
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        val shiftPx = 12.dp.toPx()
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                val p = progress
                if (p < 1f) {
                    alpha = 0.22f + 0.78f * p
                    val s = 0.94f + 0.06f * p
                    scaleX = s
                    scaleY = s
                    val offset = (1f - p) * shiftPx
                    if (axis == RevealAxis.Horizontal) {
                        translationX = offset
                        translationY = 0f
                    } else {
                        translationX = 0f
                        translationY = offset
                    }
                } else {
                    alpha = 1f
                    scaleX = 1f
                    scaleY = 1f
                    translationX = 0f
                    translationY = 0f
                }
            }
        }
    }
}
