package com.example.network

import android.util.Log
import android.webkit.CookieManager
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody

/**
 * Shared HTTP compatibility, domain-scoped cookie transfer, cross-domain redirect header
 * guarding, HTTP 403/401/410 classification, and secret-safe diagnostic logging helpers.
 */
object HttpCompatibility {

    private const val TAG = "UdmHttpCompat"
    private const val MAX_FALLBACK_COOKIE_HOSTS = 64
    private const val MAX_DIAG_BODY_BYTES = 4096

    /** Standard headers that should never leak across different registrable domains on redirect. */
    private val SENSITIVE_CROSS_DOMAIN_HEADERS = setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "x-auth-token",
        "x-access-token",
        "x-csrf-token",
        "x-xsrf-token"
    )

    private val TWO_PART_PUBLIC_SUFFIXES = setOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk",
        "com.au", "net.au", "org.au",
        "co.in", "net.in", "org.in",
        "co.jp", "ne.jp", "or.jp",
        "com.br", "com.mx", "co.nz", "co.za", "com.pk", "com.tr", "com.sg"
    )

    private val SIGNED_URL_PARAM_KEYS = setOf(
        "signature", "sig", "x-amz-signature", "x-amz-credential", "x-amz-expires",
        "x-amz-security-token", "x-goog-signature", "x-goog-expires", "googleaccessid",
        "expires", "expire", "exp", "token", "auth", "policy", "key-pair-id", "md5", "hdnts", "hmac"
    )

    private val EXPIRY_PARAM_KEYS = setOf("expires", "expire", "exp", "e")

    enum class HttpAccessCategory {
        EXPIRED_SIGNED_URL,
        INVALID_SIGNATURE,
        MISSING_REFERER_OR_HOTLINK,
        MISSING_COOKIES_OR_SESSION,
        RANGE_NOT_ALLOWED,
        CONCURRENT_LIMIT,
        WAF_OR_BOT_CHALLENGE,
        GEO_OR_ACCESS_RESTRICTED,
        RESOURCE_GONE,
        FORBIDDEN_GENERIC
    }

    data class HttpAccessDiagnosis(
        val httpCode: Int,
        val category: HttpAccessCategory,
        val userMessage: String,
        val shouldOfferRefresh: Boolean,
        val shouldTryPlainGet: Boolean = false
    )

    data class RequestContextTag(
        val originHost: String,
        val originRegistrableDomain: String,
        val hadExplicitOrigin: Boolean,
        val hadExplicitReferer: Boolean,
        val hadInitialAuth: Boolean,
        val hadInitialCookie: Boolean
    )

    /**
     * Thread-safe, bounded CookieJar that synchronizes with Android WebView's CookieManager
     * strictly per request URL so session cookies set during redirects or browsing work
     * without ever leaking cookies to unrelated domains.
     */
    class WebViewCookieJar : CookieJar {
        private val fallbackStore = ConcurrentHashMap<String, MutableList<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val urlStr = url.toString()
            val cm = getCookieManagerSafely()
            if (cm != null) {
                runCatching {
                    for (cookie in cookies) {
                        cm.setCookie(urlStr, cookie.toString())
                    }
                    cm.flush()
                }
            }
            val hostKey = url.host.lowercase(Locale.US)
            if (fallbackStore.size > MAX_FALLBACK_COOKIE_HOSTS && !fallbackStore.containsKey(hostKey)) {
                fallbackStore.keys.firstOrNull()?.let { fallbackStore.remove(it) }
            }
            val bucket = fallbackStore.getOrPut(hostKey) { mutableListOf() }
            synchronized(bucket) {
                val now = System.currentTimeMillis()
                bucket.removeAll { it.expiresAt < now }
                for (c in cookies) {
                    bucket.removeAll { it.name == c.name && it.domain == c.domain && it.path == c.path }
                    if (c.expiresAt >= now && c.matches(url)) {
                        bucket.add(c)
                    }
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val merged = LinkedHashMap<String, Cookie>()
            val cmCookieHeader = getLiveWebViewCookie(url.toString())
            if (cmCookieHeader.isNotBlank()) {
                parseCookieHeaderForUrl(url, cmCookieHeader).forEach { c ->
                    merged[c.name] = c
                }
            }
            val now = System.currentTimeMillis()
            val hostKey = url.host.lowercase(Locale.US)
            fallbackStore[hostKey]?.let { bucket ->
                synchronized(bucket) {
                    bucket.removeAll { it.expiresAt < now }
                    bucket.filter { it.matches(url) }.forEach { c ->
                        merged.putIfAbsent(c.name, c)
                    }
                }
            }
            return merged.values.toList()
        }

        fun clearFallback() {
            fallbackStore.clear()
        }

        private fun parseCookieHeaderForUrl(url: HttpUrl, header: String): List<Cookie> {
            val out = mutableListOf<Cookie>()
            header.split(';').forEach { part ->
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) return@forEach
                val name = trimmed.substring(0, eq).trim()
                val value = trimmed.substring(eq + 1).trim()
                if (name.isBlank()) return@forEach
                runCatching {
                    Cookie.Builder()
                        .name(name)
                        .value(value)
                        .domain(url.host)
                        .path("/")
                        .build()
                }.getOrNull()?.let { out.add(it) }
            }
            return out
        }
    }

    /**
     * Application interceptor that tags the originating request context and ensures safe
     * baseline browser headers (Accept, Accept-Language) without altering signed URLs.
     */
    class RequestContextEnrichInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val original = chain.request()
            val host = original.url.host.lowercase(Locale.US)
            val tag = RequestContextTag(
                originHost = host,
                originRegistrableDomain = extractRegistrableDomain(host),
                hadExplicitOrigin = !original.header("Origin").isNullOrBlank(),
                hadExplicitReferer = !original.header("Referer").isNullOrBlank(),
                hadInitialAuth = !original.header("Authorization").isNullOrBlank(),
                hadInitialCookie = !original.header("Cookie").isNullOrBlank()
            )
            val builder = original.newBuilder().tag(RequestContextTag::class.java, tag)
            if (original.header("Accept").isNullOrBlank()) {
                builder.header("Accept", "*/*")
            }
            if (original.header("Accept-Language").isNullOrBlank()) {
                val lang = Locale.getDefault().toLanguageTag().takeIf { it.isNotBlank() && it != "und" } ?: "en-US"
                builder.header("Accept-Language", "$lang,en;q=0.9")
            }
            if (original.header("Cookie").isNullOrBlank()) {
                val live = getLiveWebViewCookie(original.url.toString())
                if (live.isNotBlank()) {
                    builder.header("Cookie", live)
                }
            }
            return chain.proceed(builder.build())
        }
    }

    /**
     * Network interceptor that runs on every redirect hop (301/302/303/307/308).
     * Strips Cookie, Authorization, and custom auth headers when redirected across unrelated
     * domains, while attaching only cookies legitimately belonging to the target redirect host.
     */
    class CrossDomainRedirectGuardInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            val tag = req.tag(RequestContextTag::class.java) ?: return chain.proceed(req)
            val currentHost = req.url.host.lowercase(Locale.US)
            val currentDomain = extractRegistrableDomain(currentHost)
            val sameSite = currentHost == tag.originHost ||
                (tag.originRegistrableDomain.isNotBlank() && currentDomain == tag.originRegistrableDomain)

            val updatedReq = if (!sameSite) {
                val b = req.newBuilder()
                for (h in SENSITIVE_CROSS_DOMAIN_HEADERS) {
                    b.removeHeader(h)
                }
                val targetCookies = getLiveWebViewCookie(req.url.toString())
                if (targetCookies.isNotBlank()) {
                    b.header("Cookie", targetCookies)
                }
                val origin = req.header("Origin")
                if (!origin.isNullOrBlank() && isSignedMediaUrl(req.url.toString())) {
                    val originHost = extractHost(origin)
                    if (originHost != currentHost && extractRegistrableDomain(originHost) != currentDomain) {
                        b.removeHeader("Origin")
                    }
                }
                b.build()
            } else {
                req
            }

            val resp = chain.proceed(updatedReq)
            logSafeHttpEvent(
                method = updatedReq.method,
                url = updatedReq.url.toString(),
                status = resp.code,
                contentType = resp.header("Content-Type"),
                contentLength = resp.header("Content-Length"),
                contentRange = resp.header("Content-Range"),
                hasCookie = !updatedReq.header("Cookie").isNullOrBlank(),
                hasReferer = !updatedReq.header("Referer").isNullOrBlank(),
                hasOrigin = !updatedReq.header("Origin").isNullOrBlank(),
                hasAuth = !updatedReq.header("Authorization").isNullOrBlank(),
                hasRange = !updatedReq.header("Range").isNullOrBlank(),
                isRedirect = resp.isRedirect
            )
            return resp
        }
    }

    /**
     * Fetches cookies from Android WebView's CookieManager safely for the exact target URL.
     * Returns empty string in non-WebView / unit-test environments without throwing.
     */
    fun getLiveWebViewCookie(url: String): String {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return ""
        return getCookieManagerSafely()?.let { cm ->
            runCatching { cm.getCookie(url) }.getOrNull().orEmpty().trim()
        }.orEmpty()
    }

    /**
     * Merges a live cookie string into an existing header map strictly for the same URL domain.
     * By default, explicit Cookie values already supplied by the caller take precedence over stale
     * WebView cookies unless [preferLiveOverrides] is true.
     */
    fun mergeLiveCookiesForUrl(
        url: String,
        headers: Map<String, String>,
        preferLiveOverrides: Boolean = false
    ): Map<String, String> {
        val liveCookie = getLiveWebViewCookie(url)
        if (liveCookie.isBlank()) return LinkedHashMap(headers)
        val out = LinkedHashMap<String, String>(headers)
        val existingKey = out.keys.firstOrNull { it.equals("Cookie", ignoreCase = true) }
        if (existingKey == null || out[existingKey].isNullOrBlank()) {
            out["Cookie"] = liveCookie
            return out
        }
        val combined = if (preferLiveOverrides) {
            mergeCookieStrings(older = out[existingKey].orEmpty(), newer = liveCookie)
        } else {
            mergeCookieStrings(older = liveCookie, newer = out[existingKey].orEmpty())
        }
        out.remove(existingKey)
        out["Cookie"] = combined
        return out
    }

    /**
     * Merges two semicolon-delimited Cookie header strings, letting [newer] override matching keys.
     */
    fun mergeCookieStrings(older: String, newer: String): String {
        val map = LinkedHashMap<String, String>()
        for (src in listOf(older, newer)) {
            src.split(';').forEach { pair ->
                val trimmed = pair.trim()
                val eq = trimmed.indexOf('=')
                if (eq > 0) {
                    val k = trimmed.substring(0, eq).trim()
                    val v = trimmed.substring(eq + 1).trim()
                    if (k.isNotBlank()) map[k] = v
                }
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun isSameSite(urlA: String, urlB: String): Boolean {
        val hostA = extractHost(urlA)
        val hostB = extractHost(urlB)
        if (hostA.isBlank() || hostB.isBlank()) return false
        if (hostA == hostB) return true
        val regA = extractRegistrableDomain(hostA)
        val regB = extractRegistrableDomain(hostB)
        return regA.isNotBlank() && regA == regB
    }

    fun extractHost(url: String): String {
        if (url.isBlank()) return ""
        return runCatching {
            val uri = URI(url.trim())
            uri.host?.lowercase(Locale.US)?.removePrefix("[")?.removeSuffix("]").orEmpty()
        }.getOrDefault("")
    }

    fun extractRegistrableDomain(host: String): String {
        val clean = host.trim().lowercase(Locale.US).trimEnd('.')
        if (clean.isBlank() || clean.all { it.isDigit() || it == '.' } || clean.contains(':')) return clean
        val parts = clean.split('.').filter { it.isNotBlank() }
        if (parts.size <= 2) return clean
        val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        return if (lastTwo in TWO_PART_PUBLIC_SUFFIXES && parts.size >= 3) {
            "${parts[parts.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    fun isSignedMediaUrl(url: String): Boolean {
        val q = url.substringAfter('?', "").substringBefore('#').lowercase(Locale.US)
        if (q.isBlank()) return false
        return q.split('&').any { pair ->
            val key = pair.substringBefore('=').trim()
            key in SIGNED_URL_PARAM_KEYS
        }
    }

    fun hasExpiredTimestampInUrl(url: String, nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        val q = url.substringAfter('?', "").substringBefore('#')
        if (q.isBlank()) return false
        for (pair in q.split('&')) {
            val key = pair.substringBefore('=').trim().lowercase(Locale.US)
            if (key in EXPIRY_PARAM_KEYS) {
                val rawVal = pair.substringAfter('=', "").trim()
                val exp = rawVal.toLongOrNull() ?: continue
                val expSec = if (exp > 10_000_000_000L) exp / 1000L else exp
                if (expSec in 1_000_000_000L until nowEpochSec) {
                    return true
                }
            }
        }
        return false
    }

    fun stripCrossDomainSensitiveHeaders(
        oldUrl: String,
        newUrl: String,
        oldHeaders: Map<String, String>
    ): Map<String, String> {
        if (isSameSite(oldUrl, newUrl)) return oldHeaders
        return oldHeaders.filterKeys { k -> k.trim().lowercase(Locale.US) !in SENSITIVE_CROSS_DOMAIN_HEADERS }
    }

    fun readBoundedErrorSnippet(body: ResponseBody?, maxBytes: Int = MAX_DIAG_BODY_BYTES): String {
        val stream = body?.byteStream() ?: return ""
        return runCatching {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            var readTotal = 0
            stream.use { input ->
                while (readTotal < maxBytes) {
                    val r = input.read(buf, 0, minOf(buf.size, maxBytes - readTotal))
                    if (r <= 0) break
                    out.write(buf, 0, r)
                    readTotal += r
                }
            }
            out.toString(Charsets.UTF_8.name())
        }.getOrDefault("")
    }

    fun classifyHttpForbidden(
        httpCode: Int,
        requestUrl: String,
        hadRange: Boolean,
        hadCookie: Boolean,
        hadReferer: Boolean,
        hadOrigin: Boolean,
        responseHeaders: Map<String, String> = emptyMap(),
        bodySnippet: String = "",
        preservedBytes: Long = 0L
    ): HttpAccessDiagnosis {
        val headersLower = responseHeaders.entries.associate {
            it.key.lowercase(Locale.US) to it.value.lowercase(Locale.US)
        }
        val bodyLower = bodySnippet.lowercase(Locale.US)
        val isSigned = isSignedMediaUrl(requestUrl)
        val urlExpired = hasExpiredTimestampInUrl(requestUrl)
        val wwwAuth = headersLower["www-authenticate"].orEmpty()
        val cfMitigated = headersLower["cf-mitigated"].orEmpty()
        val amzErrorCode = headersLower["x-amz-error-code"].orEmpty()
        val preservedSuffix = if (preservedBytes > 0L) {
            " Existing ${preservedBytes / 1024L} KB preserved."
        } else {
            ""
        }

        if (httpCode == 410) {
            return HttpAccessDiagnosis(
                httpCode = httpCode,
                category = HttpAccessCategory.RESOURCE_GONE,
                userMessage = "Download link expired or removed (HTTP 410).$preservedSuffix Tap Refresh link to get a new URL.",
                shouldOfferRefresh = true
            )
        }

        if (httpCode == 401 || wwwAuth.isNotBlank()) {
            return HttpAccessDiagnosis(
                httpCode = httpCode,
                category = HttpAccessCategory.MISSING_COOKIES_OR_SESSION,
                userMessage = "Sign-in or session required (HTTP $httpCode).$preservedSuffix Open the page, log in, then tap Refresh link.",
                shouldOfferRefresh = true
            )
        }

        if (urlExpired ||
            amzErrorCode.contains("expired") ||
            bodyLower.contains("request has expired") ||
            bodyLower.contains("link expired") ||
            bodyLower.contains("url expired") ||
            bodyLower.contains("token expired") ||
            bodyLower.contains("expiredtoken")
        ) {
            return HttpAccessDiagnosis(
                httpCode = httpCode,
                category = HttpAccessCategory.EXPIRED_SIGNED_URL,
                userMessage = "Signed link expired (HTTP $httpCode).$preservedSuffix Tap Refresh link to fetch a fresh URL.",
                shouldOfferRefresh = true
            )
        }

        if (amzErrorCode.contains("signature") ||
            bodyLower.contains("signaturedoesnotmatch") ||
            bodyLower.contains("invalid signature") ||
            bodyLower.contains("invalid token")
        ) {
            return HttpAccessDiagnosis(
                httpCode = httpCode,
                category = HttpAccessCategory.INVALID_SIGNATURE,
                userMessage = "Server rejected URL signature (HTTP $httpCode).$preservedSuffix Tap Refresh link to re-capture the URL.",
                shouldOfferRefresh = true
            )
        }

        if (cfMitigated.contains("challenge") ||
            bodyLower.contains("cf-browser-verification") ||
            bodyLower.contains("checking your browser") ||
            bodyLower.contains("attention required! | cloudflare") ||
            bodyLower.contains("captcha")
        ) {
            return HttpAccessDiagnosis(
                httpCode = httpCode,
                category = HttpAccessCategory.WAF_OR_BOT_CHALLENGE,
                userMessage = "Blocked by site verification/anti-bot check (HTTP $httpCode).$preservedSuffix Open the page in Browser to verify, then tap Refresh link.",
                shouldOfferRefresh = true
            )
        }

        if (bodyLower.contains("hotlink") ||
            bodyLower.contains("referer") ||
            bodyLower.contains("referrer") ||
            (!hadReferer && isSigned.not() && bodyLower.contains("direct access"))
        ) {
            return HttpAccessDiagnosis(
                httpCode = httpCode,
                category = HttpAccessCategory.MISSING_REFERER_OR_HOTLINK,
                userMessage = "Blocked by hotlink/Referer protection (HTTP $httpCode).$preservedSuffix Tap Refresh link or set Referer in Redownload options.",
                shouldOfferRefresh = true
            )
        }

        if (bodyLower.contains("geo") ||
            bodyLower.contains("country") ||
            bodyLower.contains("region") ||
            bodyLower.contains("not available in your")
        ) {
            return HttpAccessDiagnosis(
                httpCode = httpCode,
                category = HttpAccessCategory.GEO_OR_ACCESS_RESTRICTED,
                userMessage = "Access restricted by region or network policy (HTTP $httpCode).$preservedSuffix",
                shouldOfferRefresh = false
            )
        }

        val retryAfterHeader = headersLower["retry-after"].orEmpty()
        if (httpCode == 429 ||
            retryAfterHeader.isNotBlank() ||
            bodyLower.contains("concurrent") ||
            bodyLower.contains("too many connections") ||
            bodyLower.contains("too many requests") ||
            bodyLower.contains("connection limit") ||
            bodyLower.contains("max connections") ||
            bodyLower.contains("simultaneous") ||
            bodyLower.contains("rate limit") ||
            bodyLower.contains("throttl")
        ) {
            return HttpAccessDiagnosis(
                httpCode = httpCode,
                category = HttpAccessCategory.CONCURRENT_LIMIT,
                userMessage = "Server rejected concurrent requests (HTTP $httpCode).$preservedSuffix Switching to sequential/single-stream mode or tap Resume.",
                shouldOfferRefresh = false,
                shouldTryPlainGet = preservedBytes == 0L
            )
        }

        if (hadRange && (bodyLower.contains("range") || headersLower["accept-ranges"] == "none")) {
            return HttpAccessDiagnosis(
                httpCode = httpCode,
                category = HttpAccessCategory.RANGE_NOT_ALLOWED,
                userMessage = "Server rejected byte-range request (HTTP $httpCode).$preservedSuffix Try Single-stream Redownload.",
                shouldOfferRefresh = false,
                shouldTryPlainGet = true
            )
        }

        if (bodyLower.contains("cookie") || bodyLower.contains("session") || bodyLower.contains("unauthorized") || (!hadCookie && bodyLower.contains("login"))) {
            return HttpAccessDiagnosis(
                httpCode = httpCode,
                category = HttpAccessCategory.MISSING_COOKIES_OR_SESSION,
                userMessage = "Missing or expired browser cookies (HTTP $httpCode).$preservedSuffix Open the site in Browser, sign in if needed, then tap Refresh link.",
                shouldOfferRefresh = true
            )
        }

        val originHint = if (hadOrigin && isSigned) " (sent Origin on signed URL)" else ""
        return HttpAccessDiagnosis(
            httpCode = httpCode,
            category = HttpAccessCategory.FORBIDDEN_GENERIC,
            userMessage = "Access denied by server (HTTP $httpCode)$originHint.$preservedSuffix Open the page in Browser to verify access or tap Refresh link.",
            shouldOfferRefresh = true,
            shouldTryPlainGet = hadRange && preservedBytes == 0L
        )
    }

    fun redactUrlForLog(url: String): String = runCatching {
        val parsed = url.toHttpUrlOrNull()
        if (parsed != null) {
            "${parsed.scheme}://${parsed.host}${parsed.encodedPath}"
        } else {
            url.substringBefore('?').substringBefore('#')
        }
    }.getOrDefault("(invalid-url)")

    fun logSafeHttpEvent(
        method: String,
        url: String,
        status: Int,
        contentType: String? = null,
        contentLength: String? = null,
        contentRange: String? = null,
        hasCookie: Boolean = false,
        hasReferer: Boolean = false,
        hasOrigin: Boolean = false,
        hasAuth: Boolean = false,
        hasRange: Boolean = false,
        isRedirect: Boolean = false
    ) {
        val safeUrl = redactUrlForLog(url)
        val msg = "method=$method status=$status redirect=$isRedirect url=$safeUrl " +
            "type=${contentType ?: "-"} len=${contentLength ?: "-"} cr=${contentRange ?: "-"} " +
            "headers=[cookie=$hasCookie,referer=$hasReferer,origin=$hasOrigin,auth=$hasAuth,range=$hasRange]"
        runCatching {
            if (status in 400..599) Log.w(TAG, msg) else Log.d(TAG, msg)
        }
    }

    fun countRedirectHops(response: Response): Int {
        var hops = 0
        var prior = response.priorResponse
        while (prior != null && hops < 32) {
            hops++
            prior = prior.priorResponse
        }
        return hops
    }

    /**
     * Secret-safe diagnostic log for individual multipart part requests and assembly state.
     * Never logs full cookies, authorization headers, tokens, or signed URL query strings.
     */
    fun logSafePartEvent(
        url: String,
        partIndex: Int,
        totalParts: Int,
        requestedRange: String,
        status: Int,
        contentRange: String? = null,
        contentLength: String? = null,
        redirects: Int = 0,
        attempt: Int = 1,
        concurrencyCap: Int = 1,
        multipartMode: Boolean = true,
        resourceValid: Boolean? = null,
        assemblyStatus: String? = null,
        hasCookie: Boolean = false,
        hasReferer: Boolean = false,
        hasOrigin: Boolean = false,
        hasAuth: Boolean = false,
        hasIfRange: Boolean = false,
        note: String? = null
    ) {
        val safeUrl = redactUrlForLog(url)
        val msg = "part=${partIndex + 1}/$totalParts range=$requestedRange status=$status " +
            "cr=${contentRange ?: "-"} len=${contentLength ?: "-"} redirects=$redirects " +
            "attempt=$attempt cap=$concurrencyCap multipart=$multipartMode " +
            "resourceValid=${resourceValid ?: "-"} assembly=${assemblyStatus ?: "-"} " +
            "url=$safeUrl headers=[cookie=$hasCookie,referer=$hasReferer,origin=$hasOrigin,auth=$hasAuth,ifRange=$hasIfRange]" +
            (if (!note.isNullOrBlank()) " note=$note" else "")
        runCatching {
            if (status in 400..599) Log.w(TAG, msg) else Log.d(TAG, msg)
        }
    }

    private fun getCookieManagerSafely(): CookieManager? =
        runCatching { CookieManager.getInstance() }.getOrNull()
}
