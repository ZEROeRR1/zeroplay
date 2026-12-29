package com.zeroplay.app.ui

import android.content.Context

/** Icon customization has been removed; ZeroPlay uses a single default launcher icon. */
object AppIconManager {

    const val DEFAULT_KEY = "default"

    fun currentKey(context: Context): String = DEFAULT_KEY

    fun apply(context: Context, key: String = DEFAULT_KEY) = Unit

    fun ensureApplied(context: Context, key: String = DEFAULT_KEY) = Unit

    fun aliasExists(context: Context, alias: String): Boolean = false

    fun resolveAvailable(context: Context, key: String = DEFAULT_KEY): String = DEFAULT_KEY

    fun reconcileOnStart(context: Context): String = DEFAULT_KEY
}
