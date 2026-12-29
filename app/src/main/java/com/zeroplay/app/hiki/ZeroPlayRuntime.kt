package com.zeroplay.app.hiki

import com.zeroplay.app.ZeroPlayApp
import com.zeroplay.app.data.ProviderConfig
import com.zeroplay.ext.ZeroPlayProvider
import java.io.File

object ZeroPlayRuntime {

    fun providerFor(config: ProviderConfig): ZeroPlayProvider? {
        val path = config.url
        if (path.isBlank()) {
            // Clone-site: read the original's config (see CloneHosts).
            val className = com.zeroplay.app.data.CloneHosts.effectiveExtra(config)?.takeIf { it.isNotBlank() } ?: return null
            return try {
                Class.forName(className).getDeclaredConstructor().newInstance() as? ZeroPlayProvider
            } catch (t: Throwable) {
                null
            }
        }
        val file = File(path)
        if (!file.exists()) return null
        // Clone-site: read the original's config (see CloneHosts).
        val index = com.zeroplay.app.data.CloneHosts.effectiveExtra(config)?.substringAfterLast('|')?.toIntOrNull() ?: 0
        return ZeroPlayPluginManager.providersFor(ZeroPlayApp.instance, file).getOrNull(index)
    }
}
