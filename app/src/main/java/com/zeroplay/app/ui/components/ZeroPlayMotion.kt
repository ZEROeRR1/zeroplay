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
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.LayoutAwareModifierNode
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
 * Recreates the default Hikari poster reveal using a lightweight Compose
 * Modifier.Node (LayoutModifierNode + LayoutAwareModifierNode + placeWithLayer).
 * Waits until the card actually enters the visible viewport (avoiding Compose
 * prefetch firing the animation off-screen), then runs a crisp 300ms EaseOutCubic
 * fade + scale + directional rise purely on the GPU RenderNode.
 *
 * When toggled OFF in Settings (default for new installs), returns `this`
 * immediately with zero modifier nodes or layer overhead.
 */
object ZeroPlayMotion {

    // ---- Shared Easing & Timing Tokens ----
    val EmphasizedDecelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)
    /** Evenly paced ease-out so frames 1..15 at 60Hz stay clearly visible. */
    val PosterRevealEasing: Easing = CubicBezierEasing(0.33f, 1.0f, 0.68f, 1.0f)
    val StandardEasing: Easing = FastOutSlowInEasing

    /** 18 frames at 60Hz — crisp, unmistakable Hikari rise. */
    const val POSTER_REVEAL_MS = 300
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
    // Controlled explicitly by the in-app "Poster scroll animation" toggle (and off on TV),
    // so flipping the toggle ON always plays even if Android animator scale was lowered.
    fun Modifier.posterReveal(axis: RevealAxis): Modifier {
        val ctx = runCatching { ZeroPlayApp.instance }.getOrNull() ?: return this
        ScrollReveal.ensureLoaded(ctx)
        if (!ScrollReveal.enabled || TvMode.isTv) {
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
) : Modifier.Node(), LayoutModifierNode, LayoutAwareModifierNode {

    private var progress by mutableFloatStateOf(0f)
    private var animJob: Job? = null
    private var latestCoords: LayoutCoordinates? = null
    private var settled = false

    override fun onAttach() {
        resetState()
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        latestCoords = coordinates
        if (!isAttached || settled) return
        if (animJob == null && isInViewport(coordinates)) {
            startReveal(waitForViewport = false)
        } else if (animJob == null) {
            startReveal(waitForViewport = true)
        }
    }

    override fun onReset() {
        resetState()
    }

    override fun onDetach() {
        animJob?.cancel()
        animJob = null
        latestCoords = null
        settled = false
    }

    private fun resetState() {
        animJob?.cancel()
        animJob = null
        latestCoords = null
        settled = false
        progress = 0f
    }

    private fun isInViewport(coords: LayoutCoordinates): Boolean {
        if (!coords.isAttached) return false
        val root = coords.findRootCoordinates()
        val rootW = root.size.width.toFloat()
        val rootH = root.size.height.toFloat()
        if (rootW <= 0f || rootH <= 0f) return false
        val pos = coords.positionInRoot()
        val w = coords.size.width.toFloat()
        val h = coords.size.height.toFloat()
        if (w <= 0f || h <= 0f) return false
        return pos.x + w > 0f && pos.x < rootW && pos.y + h > 0f && pos.y < rootH
    }

    private fun startReveal(waitForViewport: Boolean) {
        animJob?.cancel()
        animJob = coroutineScope.launch {
            try {
                if (waitForViewport) {
                    var waitedFrames = 0
                    val maxWaitFrames = 60 // ~1s at 60Hz max wait for prefetched items
                    var visible = false
                    while (waitedFrames < maxWaitFrames) {
                        visible = withFrameNanos {
                            val c = latestCoords
                            c != null && isInViewport(c)
                        }
                        if (visible) break
                        waitedFrames++
                    }
                    if (!visible) {
                        // Never leave an off-screen card dim or keep Choreographer spinning.
                        progress = 1f
                        settled = true
                        return@launch
                    }
                }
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
                            progress = ZeroPlayMotion.PosterRevealEasing.transform(fraction)
                            false
                        }
                    }
                    if (done) break
                }
                settled = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                progress = 1f
                settled = true
            } finally {
                animJob = null
            }
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        val shiftPx = 26.dp.toPx()
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                val p = progress
                if (p < 1f) {
                    alpha = 0.12f + 0.88f * p
                    val s = 0.88f + 0.12f * p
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
