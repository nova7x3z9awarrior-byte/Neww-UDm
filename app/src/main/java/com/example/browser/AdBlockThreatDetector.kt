package com.example.browser

import java.net.URI
import java.net.URLDecoder

internal object AdBlockThreatDetector {
    val MEDIA_SAFE_EXTENSIONS: Set<String> = hashSetOf(
        ".mp4", ".m3u8", ".mpd", ".mkv", ".webm", ".ts", ".m4s", ".init", ".key",
        ".cmfv", ".cmfa", ".f4v", ".m2ts", ".mov", ".m4v", ".avi", ".flv", ".ogv", ".wmv",
        ".mp3", ".aac", ".m4a", ".ogg", ".opus", ".flac", ".wav", ".vtt", ".srt", ".ass", ".ttml"
    )

    val DOWNLOAD_SAFE_EXTENSIONS: Set<String> = hashSetOf(
        ".zip", ".rar", ".7z", ".tar", ".gz", ".pdf", ".apk", ".iso", ".epub", ".doc", ".docx"
    )

    private val SCRIPT_RESOURCE_EXTS: Set<String> = hashSetOf(".js", ".mjs")
    private val FONT_RESOURCE_EXTS: Set<String> = hashSetOf(".woff2", ".woff", ".ttf", ".otf", ".eot")
    private val IMAGE_RESOURCE_EXTS: Set<String> = hashSetOf(".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg")
    private val MEDIA_RESOURCE_EXTS: Set<String> = hashSetOf(".mp4", ".m3u8", ".mpd", ".webm", ".mp3", ".aac", ".m4a")

    val SEARCH_ENGINE_HOSTS: Set<String> = hashSetOf(
        "google.com", "google.co.uk", "google.co.in", "google.com.pk", "google.ca",
        "google.com.au", "google.de", "google.fr", "google.es", "google.it", "google.nl",
        "google.com.br", "google.co.jp", "google.ru", "google.ae", "google.com.sa",
        "google.com.tr", "bing.com", "duckduckgo.com", "search.brave.com", "brave.com",
        "search.yahoo.com", "yahoo.com", "startpage.com", "ecosia.org", "qwant.com",
        "yandex.com", "yandex.ru", "baidu.com", "kagi.com", "mojeek.com", "searx.be"
    )

    val DEFAULT_TRACKING_PARAMS: Set<String> = hashSetOf(
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id",
        "utm_name", "utm_reader", "utm_viz_id", "utm_pubreferrer", "utm_swu",
        "fbclid", "fb_action_ids", "fb_action_types", "fb_source",
        "gclid", "dclid", "gbraid", "wbraid", "gclsrc", "yclid", "ysclid", "msclkid",
        "mc_cid", "mc_eid", "igshid", "igsh", "_hsenc", "_hsmi", "hsctatracking",
        "twclid", "ttclid", "li_fat_id", "mkt_tok", "vero_id", "oly_anon_id",
        "oly_enc_id", "wickedid", "spm", "scm", "s_cid", "gs_lcp",
        "rb_clickid", "epik", "irclickid", "cjevent", "sscid", "zanpid", "_ga", "_gl"
    )

    val PROTECTED_FUNCTIONAL_QUERY_PARAMS: Set<String> = hashSetOf(
        "id", "go", "u", "url", "to", "link", "target", "dest", "destination", "next", "goto", "out",
        "redir", "redirect", "redirect_uri", "redirect_url", "return", "return_url", "callback",
        "token", "key", "hash", "sig", "signature", "code", "state", "nonce", "data", "payload",
        "post", "p", "s", "v", "r", "q", "query", "search", "ref", "ref_url", "ref_src",
        "si", "feature", "pp", "wpsafelink", "safelink", "verify", "captcha", "step", "page",
        "file", "download", "dl", "get", "action", "type", "mode", "lang", "locale", "t", "ts"
    )

    val DISPOSABLE_AD_TLDS: Set<String> = hashSetOf(
        "top", "xyz", "click", "bid", "loan", "win", "vip", "icu", "cfd", "sbs",
        "buzz", "gdn", "work", "monster", "cam", "rest", "quest", "pw", "tk",
        "ml", "ga", "cf", "fit", "pics", "surf", "beauty", "hair", "lol", "bond",
        "shop", "club", "online", "site", "live", "fun", "space", "world", "men"
    )

    val AD_ATTRIB_PARAMS: Set<String> = hashSetOf(
        "zoneid", "adzone", "bannerid", "popunder", "vast_tag", "subid", "subid1",
        "subid2", "sub_id", "clickid", "click_id", "aff_id", "pub_id", "offer_id",
        "ymid", "p_id", "b_id", "s_id", "z_id", "campaign_id", "landing_id"
    )

    val REDIRECT_TARGET_PARAMS: Set<String> = hashSetOf(
        "url", "u", "dest", "destination", "target", "redirect", "redir", "to", "link", "next", "goto", "out"
    )

    val COMPAT_SAFE_HOSTS: Set<String> = hashSetOf(
        "accounts.google.com", "appleid.apple.com", "login.microsoftonline.com", "login.live.com",
        "oauth.vk.com", "auth0.com", "okta.com", "duosecurity.com",
        "stripe.com", "js.stripe.com", "checkout.stripe.com", "paypal.com", "paypalobjects.com",
        "razorpay.com", "checkout.razorpay.com", "adyen.com", "braintreegateway.com",
        "klarna.com", "squareup.com", "pay.google.com", "paddle.com", "lemonsqueezy.com",
        "recaptcha.net", "hcaptcha.com", "challenges.cloudflare.com", "arkoselabs.com", "funcaptcha.com"
    )

    private val AUTH_OR_CHECKOUT_REGEX = Regex(
        "(?:^|[^a-z0-9])(?:oauth|oauth2|login|signin|sign-in|sso|auth|authorize|openid|saml|checkout|payment|paypal|stripe|razorpay|adyen|klarna|recaptcha|hcaptcha|turnstile)(?:$|[^a-z0-9])|[?&]pay=|challenges\\.cloudflare|accounts\\.google|appleid\\.apple|login\\.microsoftonline|github\\.com/login",
        RegexOption.IGNORE_CASE
    )

    private val MULTI_PART_PUBLIC_SUFFIXES: Set<String> = hashSetOf(
        "co.uk", "org.uk", "gov.uk", "ac.uk", "net.uk", "me.uk",
        "com.au", "net.au", "org.au", "edu.au",
        "com.br", "net.br", "org.br",
        "co.jp", "ne.jp", "or.jp", "ac.jp",
        "co.in", "net.in", "org.in", "firm.in", "gen.in", "ind.in",
        "com.pk", "net.pk", "org.pk", "edu.pk",
        "com.cn", "net.cn", "org.cn", "gov.cn",
        "com.tw", "org.tw", "com.hk",
        "co.kr", "or.kr", "com.mx", "org.mx",
        "com.za", "co.za", "co.nz", "net.nz", "org.nz",
        "com.sg", "edu.sg", "com.tr", "com.ar", "com.sa", "com.eg",
        "co.id", "co.th", "com.my", "com.ph", "com.vn", "com.ua", "com.ng"
    )

    val TDS_PATH_REGEX = Regex(
        "^/(?:[a-z0-9]{1,3}/)?(?:c|r|go|out|clk|s|p|v|pop|afu|apu|ntfc|track|redirect|offer|land|visit|jump)(?:\\.php)?$",
        RegexOption.IGNORE_CASE
    )

    val HEX_PAYLOAD_PATH_REGEX = Regex("/[a-f0-9]{16,}")

    fun hasExtension(pathOnlyLower: String, extensions: Set<String>): Boolean {
        val slash = pathOnlyLower.lastIndexOf('/')
        val dot = pathOnlyLower.lastIndexOf('.')
        if (dot == -1 || dot < slash) return false
        return pathOnlyLower.substring(dot) in extensions
    }

    fun extractHost(url: String): String? = runCatching {
        URI(url).host?.lowercase()?.removePrefix("www.")
    }.getOrNull()

    fun extractBaseDomain(host: String): String {
        val clean = host.trim().lowercase().removePrefix("www.")
        val parts = clean.split('.').filter { it.isNotBlank() }
        if (parts.size >= 3) {
            val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
            if (MULTI_PART_PUBLIC_SUFFIXES.contains(lastTwo)) {
                return "${parts[parts.size - 3]}.$lastTwo"
            }
        }
        return if (parts.size >= 2) "${parts[parts.size - 2]}.${parts[parts.size - 1]}" else clean
    }

    fun matchesDomainSet(host: String, set: Set<String>): Boolean =
        longestMatchingDomainLength(host, set) >= 0

    fun longestMatchingDomainLength(host: String, set: Set<String>): Int {
        if (host.isBlank() || set.isEmpty()) return -1
        if (set.contains(host)) return host.length
        var idx = host.indexOf('.')
        while (idx != -1) {
            val parent = host.substring(idx + 1)
            if (set.contains(parent)) return parent.length
            idx = host.indexOf('.', idx + 1)
        }
        return -1
    }

    fun isSearchEngineHost(url: String): Boolean {
        val host = extractHost(url) ?: return false
        if (matchesDomainSet(host, SEARCH_ENGINE_HOSTS)) return true
        return host.startsWith("google.") || host.contains(".google.")
    }

    fun isSearchClickRedirect(url: String): Boolean {
        val lower = url.lowercase()
        val host = extractHost(url) ?: return false
        if ((host.startsWith("google.") || host.contains(".google.")) &&
            (lower.contains("/url?") || lower.contains("/goto?") || lower.contains("/aclk?"))
        ) {
            return !lower.contains("/aclk?")
        }
        return (host.endsWith("bing.com") && lower.contains("/ck/a")) ||
            (host.endsWith("duckduckgo.com") && lower.contains("/l/?")) ||
            (host.endsWith("yahoo.com") && lower.contains("/r.search.yahoo.com")) ||
            (host.contains("yandex.") && lower.contains("/clck/"))
    }

    fun isCompatProtectedUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val lower = url.lowercase()
        val host = extractHost(url)
        if (host != null && matchesDomainSet(host, COMPAT_SAFE_HOSTS)) return true
        if (lower.contains("google.com/recaptcha") || lower.contains("gstatic.com/recaptcha")) return true
        return AUTH_OR_CHECKOUT_REGEX.containsMatchIn(lower)
    }

    fun isDgaLikeHostnameLabel(label: String): Boolean {
        if (label.length < 10) return false
        var digits = 0
        var vowels = 0
        var consonants = 0
        var transitions = 0
        var prevIsDigit = false
        for (i in label.indices) {
            val c = label[i]
            val isDigit = c in '0'..'9'
            if (i > 0 && isDigit != prevIsDigit) transitions++
            prevIsDigit = isDigit
            when {
                isDigit -> digits++
                c in "aeiou" -> vowels++
                c in 'a'..'z' -> consonants++
            }
        }
        val isMixedRandom = digits >= 3 && (digits + consonants + vowels) >= 10 && transitions >= 3
        val isHexLike = label.length >= 12 && label.all { it in '0'..'9' || it in 'a'..'f' }
        val isLowVowelConsonantSoup = label.length >= 12 && vowels <= 1 && consonants >= 9
        return isMixedRandom || isHexLike || isLowVowelConsonantSoup
    }

    fun unwrapSearchClickUrl(url: String): String? {
        if (url.isBlank()) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        val path = uri.path.orEmpty().lowercase()
        val query = uri.rawQuery.orEmpty()
        val lower = url.lowercase()

        if ((host.startsWith("google.") || host.contains(".google.")) && (path == "/url" || path == "/goto")) {
            for (pair in query.split('&')) {
                val k = pair.substringBefore('=').lowercase()
                val v = pair.substringAfter('=', "")
                if ((k == "q" || k == "url") && v.isNotBlank()) {
                    val decoded = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
                    if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) {
                        return decoded
                    }
                }
            }
        } else if (host.endsWith("duckduckgo.com") && (path == "/l/" || path == "/l")) {
            for (pair in query.split('&')) {
                val k = pair.substringBefore('=').lowercase()
                val v = pair.substringAfter('=', "")
                if (k == "uddg" && v.isNotBlank()) {
                    val decoded = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
                    if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) {
                        return decoded
                    }
                }
            }
        } else if (host.endsWith("bing.com") && path.startsWith("/ck/a")) {
            for (pair in query.split('&')) {
                val k = pair.substringBefore('=').lowercase()
                val v = pair.substringAfter('=', "")
                if (k == "u" && v.isNotBlank()) {
                    val rawU = if (v.startsWith("a1", ignoreCase = true) && v.length > 2) v.substring(2) else v
                    val decodedBytes = decodeBase64Flexible(rawU)
                    if (decodedBytes != null) {
                        val target = String(decodedBytes, Charsets.UTF_8)
                        if (target.startsWith("http://", true) || target.startsWith("https://", true)) {
                            return target
                        }
                    }
                }
            }
        } else if (host.endsWith("yahoo.com") && lower.contains("/r.search.yahoo.com")) {
            val ruIdx = lower.indexOf("ru=")
            if (ruIdx != -1) {
                val part = url.substring(ruIdx + 3).substringBefore('&')
                val decoded = runCatching { URLDecoder.decode(part, "UTF-8") }.getOrDefault(part)
                if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) {
                    return decoded
                }
            }
        }
        return null
    }

    private fun decodeBase64Flexible(input: String): ByteArray? {
        runCatching {
            return android.util.Base64.decode(
                input,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
            )
        }
        runCatching {
            return android.util.Base64.decode(input, android.util.Base64.DEFAULT)
        }
        val clean = input.replace('-', '+').replace('_', '/').trimEnd('=')
        if (clean.isEmpty()) return null
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = ByteArray((clean.length * 3) / 4)
        var buffer = 0
        var bitsLeft = 0
        var outIdx = 0
        for (ch in clean) {
            val value = alphabet.indexOf(ch)
            if (value < 0) return null
            buffer = (buffer shl 6) or value
            bitsLeft += 6
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                if (outIdx < out.size) {
                    out[outIdx++] = ((buffer shr bitsLeft) and 0xFF).toByte()
                }
            }
        }
        return out.copyOf(outIdx)
    }

    fun isLikelyVideoStreamOrPlayerEmbed(lowerUrl: String, pathOnly: String, resourceType: ResourceType): Boolean {
        if (AD_ATTRIB_PARAMS.any { p -> lowerUrl.contains("$p=") }) return false
        if (resourceType == ResourceType.MEDIA) return true
        if (lowerUrl.contains("videoplayback") || lowerUrl.contains("mime=video") || lowerUrl.contains("mime=audio") ||
            pathOnly.contains("/hls/") || pathOnly.contains("/dash/") || pathOnly.contains("/hls") || pathOnly.contains("/dash") ||
            pathOnly.contains("/manifest") || pathOnly.contains("/playlist") ||
            pathOnly.endsWith("/master.txt") || pathOnly.endsWith("/index.txt") ||
            pathOnly.endsWith("/playlist.txt") || pathOnly.endsWith("/stream.txt") ||
            pathOnly.contains("/chunk") || pathOnly.contains("/seg-") ||
            pathOnly.contains("jwplayer") || pathOnly.contains("videojs") || pathOnly.contains("video-js") ||
            pathOnly.contains("hls.min.js") || pathOnly.contains("hls.js") || pathOnly.contains("dash.all") ||
            pathOnly.contains("shaka-player") || pathOnly.contains("clappr") || pathOnly.contains("artplayer") ||
            pathOnly.contains("fluidplayer") || pathOnly.contains("dplayer") || pathOnly.contains("vidstack") ||
            pathOnly.contains("/plyr")
        ) {
            return true
        }
        if ((resourceType == ResourceType.SUBDOCUMENT || resourceType == ResourceType.XHR || resourceType == ResourceType.SCRIPT || resourceType == ResourceType.OTHER) &&
            (pathOnly.contains("/embed") || pathOnly.contains("/player") || pathOnly.contains("/sources") ||
                pathOnly.contains("/get_video") || pathOnly.contains("/get_file") || pathOnly.contains("/get_link") ||
                pathOnly.contains("/api/") || pathOnly.contains("/ajax/") || pathOnly.contains("/token") ||
                pathOnly.contains("/config") || pathOnly.contains("/master") || pathOnly.contains("/m3u8") ||
                pathOnly.contains("/mpd") || pathOnly.contains("/media/") || pathOnly.contains("/dl/") ||
                pathOnly.contains("/cdn/") || pathOnly.startsWith("/e/") || pathOnly.contains("/e/") || pathOnly.contains("/v/"))
        ) {
            return true
        }
        if (resourceType == ResourceType.SUBDOCUMENT &&
            (pathOnly.contains("/video") || pathOnly.contains("/watch") || pathOnly.contains("/stream") || pathOnly.contains("/play"))
        ) {
            return true
        }
        return false
    }

    fun inferResourceType(url: String, headers: Map<String, String>?, isMainFrame: Boolean): ResourceType {
        if (isMainFrame) return ResourceType.DOCUMENT
        val dest = headers?.entries?.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value?.lowercase()
        when (dest) {
            "script" -> return ResourceType.SCRIPT
            "iframe", "frame", "fencedframe" -> return ResourceType.SUBDOCUMENT
            "image" -> return ResourceType.IMAGE
            "style" -> return ResourceType.STYLESHEET
            "font" -> return ResourceType.FONT
            "video", "audio" -> return ResourceType.MEDIA
            "document" -> return ResourceType.DOCUMENT
            "empty" -> return ResourceType.XHR
        }
        val accept = headers?.entries?.firstOrNull { it.key.equals("Accept", true) }?.value?.lowercase().orEmpty()
        val path = url.lowercase().substringBefore('?')
        val slash = path.lastIndexOf('/')
        val dot = path.lastIndexOf('.')
        val ext = if (dot > slash) path.substring(dot) else ""
        return when {
            ext in SCRIPT_RESOURCE_EXTS || accept.contains("javascript") -> ResourceType.SCRIPT
            ext == ".css" || accept.contains("text/css") -> ResourceType.STYLESHEET
            ext in FONT_RESOURCE_EXTS || accept.contains("font/") -> ResourceType.FONT
            ext in IMAGE_RESOURCE_EXTS || accept.startsWith("image/") -> ResourceType.IMAGE
            ext in MEDIA_RESOURCE_EXTS || accept.startsWith("video/") || accept.startsWith("audio/") -> ResourceType.MEDIA
            else -> ResourceType.OTHER
        }
    }
}
