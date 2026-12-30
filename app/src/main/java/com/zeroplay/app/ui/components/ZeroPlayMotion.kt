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
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.navigation.NavBackStackEntry
import com.zeroplay.app.tv.TvMode

/**
 * Single centralized motion system for ZeroPlay.
 *
 * Design rules:
 * 1. GPU-only (graphicsLayer alpha/scale/translation) — zero per-frame layout
 *    measurement (no onGloballyPositioned / boundsInWindow) and zero offscreen blur.
 * 2. One consistent easing curve & duration family across posters, dialogs, and
 *    screen navigation so the entire app feels cohesive at 60Hz+.
 * 3. Automatically respects Android's "Remove animations" setting and TV mode.
 */
object ZeroPlayMotion {

    // ---- Shared Easing & Timing Tokens ----
    val EmphasizedDecelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)
    val StandardEasing: Easing = FastOutSlowInEasing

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

    // ---- Content / Poster Entrance (GPU-only, zero layout tracking) ----
    fun Modifier.posterReveal(axis: RevealAxis): Modifier = composed {
        val ctx = LocalContext.current
        ScrollReveal.ensureLoaded(ctx)
        if (!ScrollReveal.enabled || isReducedMotion(ctx) || TvMode.current()) {
            return@composed this
        }
        val density = LocalDensity.current
        val shiftPx = remember(density) { with(density) { 12.dp.toPx() } }
        val progress = remember { Animatable(0f) }
        LaunchedEffect(Unit) {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = POSTER_REVEAL_MS,
                    easing = EmphasizedDecelerate,
                ),
            )
        }
        this.graphicsLayer {
            val p = progress.value.coerceIn(0f, 1f)
            alpha = 0.20f + 0.80f * p
            val s = 0.95f + 0.05f * p
            scaleX = s
            scaleY = s
            val offset = (1f - p) * shiftPx
            if (axis == RevealAxis.Horizontal) {
                translationX = offset
                translationY = 0f
            } else {
                translationY = offset
                translationX = 0f
            }
        }
    }

    // ---- Coil Native Image Crossfade ----
    // ZeroPlayApp configures Coil's global ImageLoader with IMAGE_CROSSFADE_MS,
    // so when using the standard duration without reduced-motion we return the
    // cached model directly (zero extra ImageRequest allocations per cell).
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
