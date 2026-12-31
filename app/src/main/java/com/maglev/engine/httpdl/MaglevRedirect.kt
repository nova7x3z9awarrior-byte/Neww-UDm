/*
 * Ported 1:1 from Kaos599/Maglev (GPL-3.0)
 * Source: native/maglev-core/src/http_dl/redirect.rs & rules.rs (redirect/LAN helpers)
 */
package com.maglev.engine.httpdl

import com.maglev.engine.browser.LocalHost
import java.net.URI
import java.net.URL

/**
 * Manual redirect rules from Maglev:
 * - Follow redirects by hand so every hop gets the right host-scoped cookies (RFC 6265).
 * - Never leak Authorization, Proxy-Authorization, Origin, or old-host Cookies across origins.
 * - Refuse https -> http downgrade hops.
 * - Refuse outside -> local/LAN redirects.
 */
object MaglevRedirect {
    const val MAX_HOPS = 10

    sealed class SendError(val message: String) {
        data object TooManyHops : SendError("Too many redirects")
        data object Downgrade : SendError("Redirect from https to http refused")
        data object BadLocation : SendError("Redirect to a link that is not http or https")
        data object LocalNetworkRefused : SendError("Redirect from outside host to local network refused")
    }

    data class CookiePicker(
        val hostCookies: List<MaglevCookies.HostCookie> = emptyList(),
        val linkCookie: String? = null,
        val linkHost: String = "",
        val linkHttps: Boolean = false,
        val origin: String? = null
    ) {
        fun forUrl(url: String): String? =
            MaglevCookies.pickCookie(hostCookies, linkCookie, linkHost, linkHttps, url)

        companion object {
            fun forLink(
                linkUrl: String,
                linkCookie: String? = null,
                hostCookies: List<MaglevCookies.HostCookie> = emptyList(),
                origin: String? = null
            ): CookiePicker {
                val uri = runCatching { URI(linkUrl) }.getOrNull()
                return CookiePicker(
                    hostCookies = hostCookies,
                    linkCookie = linkCookie,
                    linkHost = uri?.host?.lowercase().orEmpty(),
                    linkHttps = uri?.scheme?.equals("https", ignoreCase = true) == true,
                    origin = origin
                )
            }
        }
    }

    fun isRedirect(status: Int): Boolean = status in setOf(301, 302, 303, 307, 308)

    fun hopMethod(status: Int, method: String): String {
        val upper = method.uppercase()
        return when {
            status == 303 && upper != "HEAD" -> "GET"
            (status == 301 || status == 302) && upper == "POST" -> "GET"
            else -> upper
        }
    }

    fun redirectHostAllowed(originalHost: String, targetHost: String): Boolean =
        !LocalHost.isLanHost(targetHost) || LocalHost.isLanHost(originalHost)

    fun sameOrigin(from: URI, to: URI): Boolean {
        val fromScheme = from.scheme?.lowercase() ?: return false
        val toScheme = to.scheme?.lowercase() ?: return false
        val fromHost = from.host?.lowercase() ?: return false
        val toHost = to.host?.lowercase() ?: return false
        val fromPort = effectivePort(fromScheme, from.port)
        val toPort = effectivePort(toScheme, to.port)
        return fromScheme == toScheme && fromHost == toHost && fromPort == toPort
    }

    private fun effectivePort(scheme: String, port: Int): Int = when {
        port > 0 -> port
        scheme == "https" -> 443
        scheme == "http" -> 80
        else -> -1
    }

    /**
     * Headers for the next hop: preserves everything except old-host `Cookie` (replaced by target's scoped cookie)
     * and strips `Authorization`, `Proxy-Authorization`, and `Origin` across origins.
     */
    fun hopHeaders(
        prev: Map<String, String>,
        from: URI,
        to: URI,
        picker: CookiePicker
    ): Map<String, String> {
        val same = sameOrigin(from, to)
        val out = LinkedHashMap<String, String>()
        for ((k, v) in prev) {
            if (k.equals("Cookie", ignoreCase = true)) continue
            if (!same && (k.equals("Authorization", ignoreCase = true) ||
                    k.equals("Proxy-Authorization", ignoreCase = true) ||
                    k.equals("Origin", ignoreCase = true))
            ) {
                continue
            }
            out[k] = v
        }
        if (from.scheme.equals("https", ignoreCase = true) && !to.scheme.equals("https", ignoreCase = true)) {
            return out
        }
        picker.forUrl(to.toString())?.let { out["Cookie"] = it }
        return out
    }

    data class Hop(
        val method: String,
        val url: String,
        val headers: Map<String, String>
    )

    sealed class NextResult {
        data object NotRedirect : NextResult()
        data class Follow(val hop: Hop) : NextResult()
        data class Failed(val error: SendError) : NextResult()
    }

    fun nextRequest(
        status: Int,
        location: String?,
        prevUrl: String,
        prevMethod: String,
        prevHeaders: Map<String, String>,
        hopsSoFar: Int,
        picker: CookiePicker
    ): NextResult {
        if (!isRedirect(status) || location.isNullOrBlank()) return NextResult.NotRedirect
        if (hopsSoFar >= MAX_HOPS) return NextResult.Failed(SendError.TooManyHops)
        val from = runCatching { URI(prevUrl) }.getOrNull() ?: return NextResult.Failed(SendError.BadLocation)
        val next = runCatching { URL(URL(prevUrl), location.trim()).toURI() }.getOrNull()
            ?: return NextResult.Failed(SendError.BadLocation)
        val nextScheme = next.scheme?.lowercase()
        if (nextScheme != "http" && nextScheme != "https") {
            return NextResult.Failed(SendError.BadLocation)
        }
        if (from.scheme.equals("https", ignoreCase = true) && nextScheme == "http") {
            return NextResult.Failed(SendError.Downgrade)
        }
        val fromHost = from.host.orEmpty()
        val nextHost = next.host.orEmpty()
        if (!redirectHostAllowed(fromHost, nextHost)) {
            return NextResult.Failed(SendError.LocalNetworkRefused)
        }
        return NextResult.Follow(
            Hop(
                method = hopMethod(status, prevMethod),
                url = next.toString(),
                headers = hopHeaders(prevHeaders, from, next, picker)
            )
        )
    }

    /** True when an HTTP status warrants Maglev's single Origin-header retry. */
    fun shouldRetryWithOrigin(status: Int): Boolean = status == 400 || status == 401 || status == 403
}
