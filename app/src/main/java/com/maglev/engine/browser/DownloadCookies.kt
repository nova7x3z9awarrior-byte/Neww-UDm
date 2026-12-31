/*
 * Ported from Kaos599/Maglev (GPL-3.0)
 * Source: modules/maglev-engine/android/src/main/java/com/maglev/engine/browser/DownloadCookies.kt
 * (Private-profile hooks omitted; UDM uses its own incognito session isolation.)
 */
package com.maglev.engine.browser

import android.content.Context
import android.webkit.CookieManager
import androidx.webkit.CookieManagerCompat
import com.maglev.engine.videosites.signin.Cookie
import com.maglev.engine.videosites.signin.SignInCookies
import com.maglev.engine.videosites.signin.SignInSites

/**
 * The browser's cookies for a download, each with the scope it was set for, so the engine can send them where the browser
 * would and nowhere else: a cookie for one host stays on it, one set for a whole site reaches its other hosts, a Secure
 * one never goes over plain http.
 */
object DownloadCookies {
    /** More than a few sites ever set. A page that sets thousands must not make a request header no server takes. */
    private const val MAX_COOKIES = 300

    /** Cookies of one scope as one `Cookie` header. [host] has no leading dot; [hostOnly] false means every host below it too. */
    data class Entry(
        val host: String,
        val cookie: String,
        val hostOnly: Boolean,
        val path: String,
        val secure: Boolean
    ) {
        fun toMap(): Map<String, Any?> = linkedMapOf(
            "host" to host,
            "cookie" to cookie,
            "hostOnly" to hostOnly,
            "path" to path,
            "secure" to secure
        )
    }

    /**
     * Reads scoped cookies for [urls] and any media hosts seen on [page].
     * Returns null when this WebView can't tell a cookie's scope.
     */
    fun readEntries(urls: List<String>, page: String? = null): List<Entry>? {
        if (!SignInCookies.browserSupported()) return null
        return try {
            val cm = WebViewSupport.cookieManager() ?: return null
            val media = mediaOf(page, MediaHosts.seenOn(page))
            val asked = urls.map { it.trim() }.filter(::isWeb).distinct()
            val more = media.filterKeys { it !in asked }
            val answers = (asked + more.keys).map { it to CookieManagerCompat.getCookieInfo(cm, it) }
            entries(answers, System.currentTimeMillis() / 1000, more.filterValues { it }.keys)
        } catch (_: Throwable) {
            null
        }
    }

    fun read(c: Context?, urls: List<String>, page: String? = null): Map<String, Any?>? {
        if (c == null) return answer("", emptyList())
        if (!SignInCookies.browserSupported()) return null
        return try {
            val cm = WebViewSupport.cookieManager() ?: return null
            scoped(cm, urls, mediaOf(page, MediaHosts.seenOn(page)))
        } catch (_: Throwable) {
            null
        }
    }

    private fun scoped(cm: CookieManager, urls: List<String>, media: Map<String, Boolean>): Map<String, Any?> {
        val asked = urls.map { it.trim() }.filter(::isWeb).distinct()
        val more = media.filterKeys { it !in asked }
        val answers = (asked + more.keys).map { it to CookieManagerCompat.getCookieInfo(cm, it) }
        return answer(first(cm, urls), entries(answers, System.currentTimeMillis() / 1000, more.filterValues { it }.keys))
    }

    private fun first(cm: CookieManager, urls: List<String>): String =
        urls.firstOrNull()?.trim()?.takeIf(::isWeb)?.let { cm.getCookie(it) }.orEmpty()

    /**
     * The media addresses of [page] whose cookies may go along; true when only the cookies their site opened to other sites
     * may (`SameSite=None; Secure`).
     */
    internal fun mediaOf(page: String?, seen: List<MediaHosts.Seen>): Map<String, Boolean> {
        val home = page?.let { SignInSites.hostOf(it) } ?: return emptyMap()
        val out = LinkedHashMap<String, Boolean>()
        for (s in seen) {
            val same = RegistrableHost.sameSite(home, SignInSites.hostOf(s.url))
            if (isWeb(s.url) && (same || s.others)) out[s.url] = !same
        }
        return out
    }

    private fun openToOthers(line: String): Boolean {
        val attrs = line.split(';').drop(1).map { it.replace(" ", "").lowercase() }
        return "samesite=none" in attrs && "secure" in attrs
    }

    private fun answer(cookie: String, entries: List<Entry>): Map<String, Any?> =
        mapOf("cookie" to cookie, "cookies" to entries.map { it.toMap() })

    private fun isWeb(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

    /** One entry per scope from the jar's [answers]. [nowSec] is epoch seconds. */
    internal fun entries(
        answers: List<Pair<String, List<String>>>,
        nowSec: Long,
        others: Set<String> = emptySet()
    ): List<Entry> {
        val seen = HashSet<Triple<String, String, String>>()
        val byScope = LinkedHashMap<Triple<String, String, Boolean>, MutableList<String>>()
        for ((url, lines) in answers) {
            val host = SignInSites.hostOf(url) ?: continue
            for (line in lines) {
                if (seen.size >= MAX_COOKIES) break
                if (url in others && !openToOthers(line)) continue
                val k = SignInCookies.parseCookieInfo(line, host) ?: continue
                if (!sendable(k, host, nowSec)) continue
                if (!seen.add(Triple(k.domain, k.path, k.name))) continue
                byScope.getOrPut(Triple(k.domain, k.path, k.secure)) { ArrayList() }.add(k.name + "=" + k.value)
            }
        }
        return byScope.map { (scope, pairs) ->
            val (domain, path, secure) = scope
            Entry(domain.trimStart('.'), pairs.joinToString("; "), !domain.startsWith("."), path, secure)
        }
    }

    private fun sendable(k: Cookie, host: String, nowSec: Long): Boolean {
        val domain = k.domain.trimStart('.')
        return k.name.isNotEmpty() && (k.expires == 0L || k.expires > nowSec) &&
            (host == domain || (k.domain.startsWith(".") && host.endsWith(".$domain"))) &&
            (k.name + k.value).all { it.code in 0x20..0x7e && it != ';' }
    }
}
