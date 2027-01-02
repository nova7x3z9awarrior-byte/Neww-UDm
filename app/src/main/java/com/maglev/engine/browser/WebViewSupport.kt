/*
 * Ported from Kaos599/Maglev (GPL-3.0).
 * Minimal Android CookieManager & low-memory device bridge.
 */
package com.maglev.engine.browser

import android.app.ActivityManager
import android.content.Context
import android.webkit.CookieManager

object WebViewSupport {
    fun loaded(): Boolean = true
    fun noteBroken(@Suppress("UNUSED_PARAMETER") t: Throwable) = Unit
    fun cookieManager(): CookieManager? = runCatching { CookieManager.getInstance() }.getOrNull()

    /**
     * True on a phone where loading the browser's filter engine at every start costs too much memory: Android calls it
     * a low-RAM device, or it has under 2.25 GB: a 2 GB phone. Phones sold as 3 GB report about 2.7 to 2.9 GB and load
     * it at start. There the engine loads when the browser first opens, and video streams hold less in memory.
     */
    fun lowMemory(c: Context): Boolean = try {
        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        am.isLowRamDevice || info.totalMem < 9L * 256 * 1024 * 1024
    } catch (_: Throwable) {
        false
    }
}
