/*
 * Minimal Android CookieManager bridge for ported Kaos599/Maglev browser cookie modules (GPL-3.0).
 */
package com.maglev.engine.browser

import android.webkit.CookieManager

object WebViewSupport {
    fun loaded(): Boolean = true
    fun noteBroken(@Suppress("UNUSED_PARAMETER") t: Throwable) = Unit
    fun cookieManager(): CookieManager? = runCatching { CookieManager.getInstance() }.getOrNull()
}
