/*
 * Ported 1:1 from Kaos599/Maglev (GPL-3.0)
 * Source: native/maglev-core/src/http_dl/cookies.rs
 */
package com.maglev.engine.httpdl

import java.net.URI

/**
 * Which of the browser's cookies go with a request.
 *
 * Goes by the whole address: host, path and scheme, as a browser does (RFC 6265, 5.4).
 * So a cookie of one host never reaches another, and one marked Secure never leaves over plain http.
 */
object MaglevCookies {
    /** Cookies of one scope, as one `Cookie` header value. */
    data class HostCookie(
        val host: String = "",
        val cookie: String = "",
        /**
         * `true`: this host alone. `false`: the site set it for its whole domain, so every host below gets it too.
         * `null`: the caller made one whole header per host; the entry of the longest matching host is sent alone.
         */
        val hostOnly: Boolean? = null,
        /** Never over plain http. */
        val secure: Boolean = false,
        /** Only for addresses at or below this path. */
        val path: String? = null
    ) {
        internal fun domain(): String = host.trimStart('.').lowercase()

        /** True when the entry belongs to `hostLower`, whatever the path and scheme. */
        internal fun coversHost(hostLower: String): Boolean {
            val d = domain()
            return if (hostOnly == true) {
                d.isNotEmpty() && hostLower == d
            } else {
                hostInDomain(hostLower, d)
            }
        }

        /** RFC 6265, 5.1.4: the same path, or one below it. `/a` covers `/a/b` and not `/ab`. */
        internal fun coversPath(requestPath: String): Boolean {
            val own = path?.takeIf { it.startsWith('/') } ?: return true
            if (!requestPath.startsWith(own)) return false
            val rest = requestPath.substring(own.length)
            return rest.isEmpty() || own.endsWith('/') || rest.startsWith('/')
        }
    }

    internal fun hostInDomain(host: String, domain: String): Boolean =
        domain.isNotEmpty() && (host == domain || host.endsWith(".$domain"))

    /**
     * The `Cookie` header for a request to [url], or null.
     *
     * Every scoped entry that covers the address is sent, the longest path first. Without one, the unscoped entry of
     * the longest matching host. Without that, the link's own cookie, when [url] is on [linkHost]; an https link's
     * cookie may hold Secure ones, so it stays off plain http ([linkHttps]).
     */
    fun pickCookie(
        entries: List<HostCookie>,
        linkCookie: String?,
        linkHost: String,
        linkHttps: Boolean,
        url: String
    ): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        val https = uri.scheme?.equals("https", ignoreCase = true) == true
        val reqPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        var known = false
        val scoped = ArrayList<HostCookie>()
        var widest: HostCookie? = null
        var widestLen = -1

        for (e in entries) {
            if (e.cookie.isEmpty() || !e.coversHost(host)) continue
            if (e.hostOnly != null) {
                known = true
                if ((https || !e.secure) && e.coversPath(reqPath)) {
                    scoped.add(e)
                }
                continue
            }
            val len = e.domain().length
            if (len > widestLen) {
                widest = e
                widestLen = len
            }
        }
        if (scoped.isNotEmpty()) {
            // Stable sort: cookies of one path keep the jar's order.
            scoped.sortByDescending { it.path?.length ?: 0 }
            return scoped.joinToString("; ") { it.cookie }
        }
        if (widest != null) {
            return if (https || !widest.secure) widest.cookie else null
        }
        if (!known && host == linkHost.lowercase() && (https || !linkHttps)) {
            return linkCookie
        }
        return null
    }
}
