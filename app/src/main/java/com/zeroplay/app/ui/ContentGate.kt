package com.zeroplay.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.zeroplay.app.ZeroPlayApp
import com.zeroplay.app.data.CatalogRow
import com.zeroplay.app.data.MediaItem
import com.zeroplay.app.data.NsfwGate
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private object NsfwEnabledCache {
    private val started = AtomicBoolean(false)
    var enabled by mutableStateOf(NsfwGate.enabled)
        private set

    fun ensureStarted(app: ZeroPlayApp) {
        if (!started.compareAndSet(false, true)) return
        app.appScope.launch {
            app.store.nsfwEnabledFlow().collect { v ->
                withContext(Dispatchers.Main.immediate) {
                    if (enabled != v) enabled = v
                }
            }
        }
    }
}

@Composable
fun rememberNsfwEnabled(): Boolean {
    val app = LocalContext.current.applicationContext as ZeroPlayApp
    NsfwEnabledCache.ensureStarted(app)
    return NsfwEnabledCache.enabled
}

@Composable
fun rememberVisibleItems(items: List<MediaItem>, dedupe: Boolean = true): List<MediaItem> {
    val on = rememberNsfwEnabled()
    return remember(items, on, dedupe) {
        val base = if (dedupe) items.distinctBy { it.uniqueId } else items
        NsfwGate.filter(base)
    }
}

/**
 * The rows of a shelf that may be shown: each row's items filtered, and a row
 * whose every item was filtered away dropped with them (see [NsfwGate.filterRows]).
 */
@Composable
fun rememberVisibleRows(rows: List<CatalogRow>): List<CatalogRow> {
    val on = rememberNsfwEnabled()
    return remember(rows, on) { NsfwGate.filterRows(rows) }
}
