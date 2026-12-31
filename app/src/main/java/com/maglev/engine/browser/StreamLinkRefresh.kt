package com.maglev.engine.browser

import com.maglev.engine.util.Json
import com.maglev.engine.util.OwnNetwork
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Re-reads the page a found stream came from and checks for its selected playlist address.
 *
 * Some hosts sign the playlist link when they serve the player page and tie the signature to the User-Agent that
 * asked for the page. When none of the WebView's UAs gets the link accepted, the app reads the page once itself with
 * one known UA and uses the link that page hands out, together with that same UA. No host is named here: the link is
 * accepted only when the address retains the selected path and query. Taking the page-read-and-unpack idea from a contributor's host-specific version.
 */
object StreamLinkRefresh {
    private const val CONNECT_MS = 10_000
    /** The page is often slow to build its player script, so the read gets longer than a probe. */
    const val MIN_READ_MS = 10_000
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val MAX_REDIRECTS = 3
    private const val MAX_IFRAMES = 3

    private val urlRe = Regex("""https?://[^\s"'<>\\()]+""", RegexOption.IGNORE_CASE)

    /**
     * Reads [frameUrl] with [userAgent] and returns the selected address, or a failure envelope.
     * [cookie] belongs to [frameUrl]'s host. [referer] is the tab's page when [frameUrl] is a frame inside it.
     */
    fun resolve(frameUrl: String, foundUrl: String, userAgent: String, cookie: String?, referer: String?, timeoutMs: Long): Map<String, Any?> {
        val readMs = maxOf(timeoutMs, MIN_READ_MS.toLong()).toInt()
        // A cross-site playlist request carries only the player's origin as Referer (the browsers' default referrer
        // policy). That root address is the site's home page, not the player, so read the tab's page instead and look
        // for the player among its iframes.
        val outer = referer?.takeIf { it.isNotBlank() && originOnly(frameUrl) }
        val page = outer ?: frameUrl
        val sites = listOfNotNull(hostOf(frameUrl), hostOf(page))
        // The page the user has open: the tab's page when [frameUrl] is a frame in it, else [frameUrl] itself. When that
        // page is on the own network (a media server at home, a Tailscale address), it is the user's own choice, so its
        // refresh may read there too, as the rule for feeds and torrent links allows a start at home.
        val homeStart = startsAtHome(referer?.takeIf { it.isNotBlank() } ?: frameUrl)
        val html = try {
            fetch(page, userAgent, cookie, frameUrl, if (outer != null) null else referer, readMs, homeStart)
        } catch (e: IllegalArgumentException) {
            return Json.failure("INVALID_SOURCE", "That page address isn't one Maglev can read.")
        } catch (e: java.net.SocketTimeoutException) {
            return Json.failure("NETWORK", "The page took too long to answer.")
        } catch (e: Exception) {
            return Json.failure("NETWORK", "Couldn't read the page.")
        }
        findFresh(foundUrl, html)?.let { return linkedMapOf("ok" to true, "url" to it, "userAgent" to userAgent) }
        findInFrames(foundUrl, page, html, sites) { src, parent ->
            fetch(src, userAgent, cookie, frameUrl, parent, readMs, homeStart)
        }?.let { return linkedMapOf("ok" to true, "url" to it, "userAgent" to userAgent) }
        return Json.failure("NOT_FOUND", "The page doesn't hold a new link for this stream.")
    }

    /** Breadth first, with the same site allowlist and request budget across the entire frame tree. */
    internal fun findInFrames(found: String, page: String, html: String, sites: List<String>, load: (String, String) -> String): String? {
        val pending = ArrayDeque<Pair<String, String>>()
        val seen = mutableSetOf(page.substringBefore('#'))
        fun enqueue(parent: String, body: String) {
            for (url in iframeSources(body, parent, sites)) {
                if (seen.size > MAX_IFRAMES) break
                val src = url.substringBefore('#')
                if (seen.add(src)) pending.addLast(src to parent)
            }
        }
        enqueue(page, html)
        while (pending.isNotEmpty()) {
            val (src, parent) = pending.removeFirst()
            val inner = try { load(src, parent) } catch (_: Exception) { continue }
            findFresh(found, inner)?.let { return it }
            if (seen.size <= MAX_IFRAMES) enqueue(src, inner)
        }
        return null
    }

    /**
     * Absolute http(s) addresses of the iframes in [html] whose site is one of [sites] (default: [base]'s), ordered
     * by [sites] so the player's own site comes first.
     */
    fun iframeSources(html: CharSequence, base: String, sites: List<String> = emptyList()): List<String> {
        val baseUrl = try { URL(base) } catch (_: Exception) { return emptyList() }
        val wanted = sites.ifEmpty { listOf(baseUrl.host) }
        return srcValues(html).mapNotNull { src ->
            try {
                val u = URL(baseUrl, unescape(src).trim())
                val rank = wanted.indexOfFirst { RegistrableHost.same(u.host, it) }
                if ((u.protocol == "http" || u.protocol == "https") && rank >= 0) rank to u.toString() else null
            } catch (_: Exception) { null }
        }.sortedBy { it.first }.map { it.second }.distinct()
    }

    /**
     * The `src` values of the iframes written in [html], as `<iframe[^>]+?src\s*=\s*["']([^"']+)["']` finds them. Read by
     * hand: that regex searches on from every `<iframe`, so a page full of unfinished ones is read over and over.
     */
    private fun srcValues(html: CharSequence): List<String> {
        val out = ArrayList<String>()
        var from = 0
        while (true) {
            val start = html.indexOf("<iframe", from, ignoreCase = true)
            if (start < 0) break
            // At least one character stands between the tag name and `src`, and none of them is `>`.
            var at = start + "<iframe".length + 1
            var value: IntRange? = null
            while (at < html.length && html[at - 1] != '>') {
                value = srcAt(html, at)
                if (value != null) break
                at++
            }
            // Where nothing was found, a tag starting before [at] would only try the same places again.
            if (value == null) {
                from = at
            } else {
                out.add(html.substring(value.first, value.last + 1))
                from = value.last + 2
            }
        }
        return out
    }

    /** Where the value stands when `src = "value"`, in either kind of quote, starts at [at]; else null. */
    private fun srcAt(s: CharSequence, at: Int): IntRange? {
        if (!s.startsWith("src", at, ignoreCase = true)) return null
        var i = at + "src".length
        fun skipSpaces() {
            while (i < s.length && s[i].isWhitespace()) i++
        }
        fun isQuote(c: Char) = c == '"' || c == '\''
        skipSpaces()
        if (i >= s.length || s[i] != '=') return null
        i++
        skipSpaces()
        if (i >= s.length || !isQuote(s[i])) return null
        val start = ++i
        while (i < s.length && !isQuote(s[i])) i++
        return if (i > start && i < s.length) start until i else null
    }

    /** True for an address with no path beyond "/" and no query, such as a Referer cut down to its origin. */
    fun originOnly(url: String): Boolean = try {
        val u = URI(url)
        u.host != null && (u.rawPath.isNullOrEmpty() || u.rawPath == "/") && u.rawQuery == null
    } catch (_: Exception) { false }

    /** A link in [page] (or a packed script) that is exactly the selected address, apart from its fragment. */
    fun findFresh(foundUrl: String, page: String): String? {
        val selected = foundUrl.substringBefore('#')
        if (pathOf(selected) == null || hostOf(selected) == null) return null
        val texts = ArrayList<String>()
        texts.add(page)
        texts.addAll(PackedScript.unpackAll(page))
        for (t in texts) {
            for (m in urlRe.findAll(unescape(t))) {
                val u = m.value
                // Punctuation can be part of a signed query. Never turn a different candidate into the selected URL.
                if (u.substringBefore('#') == selected) return foundUrl
            }
        }
        return null
    }

    private fun unescape(s: String): String =
        s.replace("\\/", "/").replace("\\u002F", "/", ignoreCase = true).replace("\\u0026", "&", ignoreCase = true)
            .replace("&amp;", "&")

    private fun pathOf(url: String): String? = try { URI(url).rawPath?.takeIf { it.isNotEmpty() } } catch (_: Exception) { null }
    private fun hostOf(url: String): String? = try { URI(url).host?.lowercase() } catch (_: Exception) { null }

    /**
     * True when [page]'s host is written as an own-network address: a private or loopback literal, a Tailscale 100.64/10
     * address or a local name. A public name is never a home start, even if it answers with a home address now: that is
     * how an outside page would send the re-read inside, and fetch() judges its answer on every hop.
     */
    internal fun startsAtHome(page: String): Boolean = try {
        OwnNetwork.isOwn(OwnNetwork.hostOf(URL(page)), resolve = false)
    } catch (_: Exception) {
        false
    }

    /**
     * Asked on every hop. The header may hold cookies of [owner]'s host alone, and two hosts under one name (customers of
     * one CDN) can belong to different people, so no other host receives it. Neither does a plain http address when the
     * page is https, where anyone on the network could read it.
     */
    internal fun cookieGoesTo(owner: URL?, to: URL): Boolean =
        owner != null && to.host.equals(owner.host, ignoreCase = true) && (to.protocol == "https" || owner.protocol == "http")

    /**
     * Reads [start], following redirects. [cookie] is the one the browser holds for [cookieUrl]. [homeStart] lets the first
     * address be on the own network; after that, as in OwnNetwork.open, no outside hop may lead there.
     */
    private fun fetch(start: String, ua: String, cookie: String?, cookieUrl: String, referer: String?, readMs: Int, homeStart: Boolean): String {
        var url = start
        var own = homeStart
        // An address that isn't a web page's owns no cookie; the page itself can still be read.
        val owner = try { URL(cookieUrl) } catch (_: Exception) { null }
        for (hop in 0..MAX_REDIRECTS) {
            val u = URL(url)
            require(u.protocol == "http" || u.protocol == "https")
            // An outside page never leads to the local network or this phone, whether an address says so or a public-looking
            // name answers with such an address. Asked again on every hop, so a redirect cannot lead there either. An
            // address two URL parsers could read as different hosts is refused: the host judged must be the one reached.
            val host = try {
                OwnNetwork.hostOf(u)
            } catch (e: java.net.MalformedURLException) {
                throw IllegalArgumentException("unclear host", e)
            }
            val hopOwn = OwnNetwork.isOwn(host, resolve = true)
            require(own || !hopOwn)
            own = hopOwn
            val conn = u.openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = CONNECT_MS
                conn.readTimeout = readMs
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", ua)
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                if (!referer.isNullOrBlank()) conn.setRequestProperty("Referer", referer)
                if (cookieGoesTo(owner, u) && !cookie.isNullOrBlank()) conn.setRequestProperty("Cookie", cookie)
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: throw IllegalStateException("redirect without target")
                    url = URL(u, loc).toString()
                    continue
                }
                if (code !in 200..299) throw IllegalStateException("status $code")
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                conn.inputStream.use { input ->
                    while (out.size() < MAX_BYTES) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
                return out.toString(Charsets.UTF_8.name())
            } finally {
                conn.disconnect()
            }
        }
        throw IllegalStateException("too many redirects")
    }
}

/**
 * Unpacks scripts made by the common Dean Edwards packer: `eval(function(p,a,c,k,e,d){...}('payload',base,count,'w|o|r|d|s'.split('|'),0,{}))`.
 * The payload is the real script with every word swapped for its index in the word list, written in base [a].
 */
object PackedScript {
    // Read by hand, not with a regex. One over the quoted payload recurses once per character in java.util.regex and
    // overflows the stack on a real player script (tens of KB); a search for the arguments runs on to the end of the page
    // for every script that has none; and on Android each new match takes the whole text again.
    private const val SPLIT = ".split('|')"
    /** Characters all scripts of one page may unpack to. A few long words used often grow without end; a player script is far smaller. */
    private const val MAX_UNPACKED = 4_000_000

    /** The packed scripts found in [text], unpacked, up to [MAX_UNPACKED] characters in all. Each part of [text] is read a fixed number of times. Never throws. */
    fun unpackAll(text: CharSequence): List<String> {
        val out = ArrayList<String>()
        var left = MAX_UNPACKED
        var from = 0
        while (out.size < 8) {
            val start = text.indexOf("}('", from)
            if (start < 0) break
            from = start + 3
            val payloadEnd = quoteEnd(text, start + 3) ?: continue
            val (base, count, wordsStart) = argsAt(text, payloadEnd + 1) ?: continue
            val wordsEnd = quoteEnd(text, wordsStart) ?: continue
            if (!text.startsWith(SPLIT, wordsEnd + 1)) continue
            if (base !in 2..95 || count !in 0..200_000) continue
            val words = unescapeJs(text.substring(wordsStart, wordsEnd)).split('|')
            // Past the limit the rest of the page's scripts are left packed too, so many such scripts cost no more than one.
            val script = unpack(unescapeJs(text.substring(start + 3, payloadEnd)), base, count, words, left) ?: break
            left -= script.length
            out.add(script)
            from = wordsEnd
        }
        return out
    }

    /** The index of the `'` that closes a single-quoted JS string whose body starts at [from], skipping `\` escapes. */
    private fun quoteEnd(s: CharSequence, from: Int): Int? {
        var i = from
        while (i < s.length) {
            when (s[i]) {
                '\\' -> i += 2
                '\'' -> return i
                else -> i++
            }
        }
        return null
    }

    /** The base, the count and where the word list starts, when `, base, count, '` stands at [from]; else null. */
    private fun argsAt(s: CharSequence, from: Int): Triple<Int, Int, Int>? {
        var i = from
        fun skipSpaces() {
            while (i < s.length && s[i].isWhitespace()) i++
        }
        fun take(c: Char): Boolean {
            skipSpaces()
            if (i >= s.length || s[i] != c) return false
            i++
            return true
        }
        fun number(): Int? {
            skipSpaces()
            val start = i
            while (i < s.length && s[i] in '0'..'9') i++
            return s.substring(start, i).toIntOrNull()
        }
        if (!take(',')) return null
        val base = number() ?: return null
        if (!take(',')) return null
        val count = number() ?: return null
        return if (take(',') && take('\'')) Triple(base, count, i) else null
    }

    private fun isWordChar(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    /** Index in the packer's alphabet: digits, then lowercase, then (from 36 up) the characters from code 65 on. */
    private fun encode(n: Int, base: Int): String {
        val head = if (n < base) "" else encode(n / base, base)
        val c = n % base
        return head + if (c > 35) (c + 29).toChar().toString() else c.toString(36)
    }

    /** The script [payload] stands for, or null when it is longer than [max]. Measured as it grows, before the memory is used. */
    private fun unpack(payload: String, base: Int, count: Int, words: List<String>, max: Int): String? {
        val dict = HashMap<String, String>(count * 2)
        for (i in 0 until minOf(count, words.size)) {
            val w = words[i]
            dict[encode(i, base)] = if (w.isEmpty()) encode(i, base) else w
        }
        val out = StringBuilder()
        var i = 0
        while (i < payload.length) {
            val start = i
            val inWord = isWordChar(payload[i])
            while (i < payload.length && isWordChar(payload[i]) == inWord) i++
            val run = payload.substring(start, i)
            val piece = if (inWord) dict[run] ?: run else run
            if (out.length + piece.length > max) return null
            out.append(piece)
        }
        return out.toString()
    }

    private fun unescapeJs(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                val n = s[i + 1]
                sb.append(when (n) { 'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; else -> n })
                i += 2
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }
}
