/*
 * Ported from Kaos599/Maglev (GPL-3.0)
 * Source: modules/maglev-engine/android/src/main/java/com/maglev/engine/videosites/signin/SignInCookies.kt
 * (Trimmed of SignInFiles/SignInStore/PrivateProfiles dependencies not used by UDM.)
 */
package com.maglev.engine.videosites.signin

import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewFeature
import com.maglev.engine.browser.WebViewSupport
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** One cookie, as a Netscape line holds it. [expires] is epoch seconds, 0 for a session cookie. */
data class Cookie(
    val domain: String,
    val path: String,
    val name: String,
    val value: String,
    val expires: Long,
    val secure: Boolean,
    val httpOnly: Boolean,
    val partitioned: Boolean = false,
)

object SignInCookies {
    const val MAX_COOKIES = 500
    internal const val MAX_PATH_LEVELS = 32
    private const val HEADER_HTTPONLY = "#HttpOnly_"

    fun browserSupported(): Boolean = try {
        WebViewSupport.loaded() &&
            WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)
    } catch (t: Throwable) {
        WebViewSupport.noteBroken(t)
        false
    }

    private val DATE_FORMATS = listOf(
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        "EEE, dd-MMM-yyyy HH:mm:ss zzz",
        "EEE, dd-MMM-yy HH:mm:ss zzz"
    )

    internal fun parseHttpDate(s: String): Long {
        for (f in DATE_FORMATS) {
            try {
                val fmt = SimpleDateFormat(f, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                    isLenient = false
                }
                return fmt.parse(s.trim())!!.time / 1000
            } catch (_: Throwable) {
            }
        }
        return 0
    }

    /**
     * One string from `getCookieInfo`: `name=value; domain=...; path=...; expires=...; secure; httponly; samesite=...`.
     * A host-only cookie has its host as the domain (no leading dot); a `Domain=` cookie has a leading dot.
     * [urlHost] stands in for a missing domain. Null for a line with no `=`.
     */
    fun parseCookieInfo(line: String, urlHost: String): Cookie? {
        val parts = line.split(';')
        val first = parts[0]
        val eq = first.indexOf('=')
        if (eq < 0) return null
        val name = first.substring(0, eq).trim()
        val value = first.substring(eq + 1).trim()
        var domain = urlHost
        var path = "/"
        var expires = 0L
        var secure = false
        var httpOnly = false
        var partitioned = false
        for (attr in parts.drop(1)) {
            val a = attr.trim()
            val k = a.substringBefore('=').trim().lowercase()
            val v = if (a.contains('=')) a.substringAfter('=').trim() else ""
            when (k) {
                "domain" -> if (v.isNotEmpty()) domain = v
                "path" -> if (v.isNotEmpty()) path = v
                "expires" -> expires = parseHttpDate(v)
                "secure" -> secure = true
                "httponly" -> httpOnly = true
                "partitioned" -> partitioned = true
            }
        }
        return Cookie(domain.lowercase(), path, name, value, expires, secure, httpOnly, partitioned)
    }

    private fun writable(c: Cookie): Boolean =
        c.name.isNotEmpty() && c.domain.isNotEmpty() &&
            listOf(c.name, c.value, c.domain, c.path).none { s -> s.any { it == '\t' || it == '\r' || it == '\n' } }

    fun filterForSite(cookies: List<Cookie>, site: String, nowSec: Long): List<Cookie> {
        val seen = HashSet<Triple<String, String, String>>()
        val out = ArrayList<Cookie>()
        for (c in cookies) {
            if (!SignInSites.covers(site, c.domain) || !writable(c)) continue
            if (c.expires != 0L && c.expires <= nowSec) continue
            if (seen.add(Triple(c.domain, c.path, c.name))) out.add(c)
        }
        return out
    }

    fun toNetscapeLine(c: Cookie): String {
        val sub = if (c.domain.startsWith(".")) "TRUE" else "FALSE"
        val prefix = if (c.httpOnly) HEADER_HTTPONLY else ""
        return listOf(
            prefix + c.domain,
            sub,
            c.path.ifEmpty { "/" },
            if (c.secure) "TRUE" else "FALSE",
            c.expires.toString(),
            c.name,
            c.value
        ).joinToString("\t")
    }

    fun getCookieInfoLines(url: String): List<String> {
        if (!browserSupported()) return emptyList()
        val cm = WebViewSupport.cookieManager() ?: return emptyList()
        return try {
            CookieManagerCompat.getCookieInfo(cm, url)
        } catch (_: Throwable) {
            emptyList()
        }
    }
}
