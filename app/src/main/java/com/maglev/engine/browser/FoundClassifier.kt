package com.maglev.engine.browser

import java.net.IDN
import java.security.MessageDigest

/** One file the page loads or links to (`FoundItem`). */
data class FoundItem(
    val id: String,
    val url: String,
    val kind: String,
    val mime: String?,
    val ext: String?,
    val name: String,
    val size: Long?,
    val width: Int?,
    val height: Int?,
    val source: String,
    val stream: String?,
    val pageUrl: String,
    val pageTitle: String,
    /** Referer header of the intercepted network request (e.g. an embedded player iframe), when captured. */
    val referer: String? = null,
    /** User-Agent header of the intercepted network request (or the active WebView UA), when captured. */
    val userAgent: String? = null,
    /**
     * Every User-Agent worth trying for this item, best first, at most [FoundClassifier.MAX_USER_AGENTS]. The first is
     * [userAgent]. Some hosts bind a playlist token to the exact UA that loaded the player, and the UA on the playlist
     * request is not always that one, so the app tries them in turn.
     */
    val userAgents: List<String> = emptyList(),
    /** Installer types get a warning in the UI. Not part of the JS shape: the UI derives it from [ext]. */
    val installer: Boolean = false,
    /** A typed file address: the download sends no Referer, even though another page was showing. */
    val noReferer: Boolean = false,
    val playerTitle: String? = null,
    /** An idle child declared this playlist. Wait for selection or independent evidence before probing. */
    val provisional: Boolean = false,
    /** Its place among the page's requests, smaller is earlier. Null while no request for it was seen. */
    val asked: Long? = null,
    /** The [id] of the main playlist whose text names this one as a quality, sound or subtitles. Null: none is known to. */
    val partOf: String? = null,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "id" to id, "url" to url, "kind" to kind, "mime" to mime, "ext" to ext, "name" to name,
        "size" to size?.toDouble(), "width" to width, "height" to height, "source" to source, "stream" to stream,
        "pageUrl" to pageUrl, "pageTitle" to pageTitle, "referer" to referer, "userAgent" to userAgent, "userAgents" to userAgents,
        "noReferer" to noReferer, "playerTitle" to playerTitle, "provisional" to provisional,
        "asked" to asked?.toDouble(), "partOf" to partOf,
    )
}

/** What an extension means: the kind, an optional stream type and the installer flag. */
data class Classified(val kind: String, val ext: String?, val stream: String?, val installer: Boolean)

/**
 * Turns URLs into kinds. Pure Kotlin, no Android classes.
 */
object FoundClassifier {
    private val video = setOf("mp4", "m4v", "webm", "mkv", "mov", "avi", "ts")
    private val audio = setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav")
    private val image = setOf("jpg", "jpeg", "png", "gif", "webp", "avif", "bmp", "svg")
    private val document = setOf(
        "pdf", "epub", "mobi", "djvu", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
        "odt", "ods", "odp", "txt", "rtf", "csv", "md",
    )
    private val other = setOf(
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "iso", "apk", "exe", "dmg", "torrent",
        "srt", "vtt", "ass", "msi", "bat", "cmd", "scr",
    )
    /** Installers and scripts: shown as `other` with a warning. */
    val installers = setOf("apk", "exe", "msi", "dmg", "bat", "cmd", "scr")

    const val MAX_ITEMS = 500

    private val urlRe = Regex("^(https?)://([^/?#]*)([^?#]*)(\\?[^#]*)?(#.*)?$", RegexOption.IGNORE_CASE)
    // For ordinary file URLs only. Any of these fields can select or authorize an HLS response.
    private val dropParams = setOf("range", "bytes", "_hls_msn", "_hls_part", "_hls_skip")

    /**
     * The normalized form used for dedupe: lowercase scheme and host, no fragment, none of [dropParams] in the query
     * (other query parameters stay, in order). Null for anything that isn't http or https
     * (so `blob:` and `data:` are skipped).
     */
    fun normalize(url: String?): String? = address(url?.trim(), navigation = false)

    /** Identity of a request: keep its raw query, including delivery parameters and empty fields. */
    internal fun requestAddress(url: String?): String? {
        val m = urlRe.matchEntire(url?.trim() ?: return null) ?: return null
        val authority = m.groupValues[2]
        val at = authority.lastIndexOf('@')
        val user = if (at >= 0) authority.substring(0, at + 1) else ""
        val host = authority.substring(at + 1).lowercase()
        if (host.isEmpty()) return null
        return "${m.groupValues[1].lowercase()}://$user$host${m.groupValues[3].ifEmpty { "/" }}${m.groupValues[4]}"
    }

    /** A fixed-size in-memory key; addresses, including signatures, do not become map keys. */
    internal fun boundedKey(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /**
     * WebView can rewrite the authority. Navigation still needs the exact path and query. A typed address can hold
     * letters outside ASCII; it is written close to the way WebView reports it, or the two would never match. Two cases still
     * don't: ASCII that WebView rewrites itself (`/a/../b.zip`, a `{` in the path), and a host whose letters the newer
     * rules for names keep (WebView goes to `xn--strae-oqa.example` for `straße.example`, [IDN] makes it `strasse.example`).
     */
    internal fun navigationAddress(url: String): String =
        address(url, navigation = true) ?: url.substringBefore('#')

    private fun address(url: String?, navigation: Boolean): String? {
        val m = urlRe.matchEntire(url ?: return null) ?: return null
        val scheme = m.groupValues[1].lowercase()
        val authority = m.groupValues[2]
        if (authority.isEmpty()) return null
        val at = authority.lastIndexOf('@')
        val userinfo = if (at >= 0) authority.substring(0, at + 1) else ""
        val hostPort = authority.substring(at + 1).lowercase()
        if (hostPort.isEmpty()) return null
        val path = m.groupValues[3].ifEmpty { "/" }
        if (navigation) {
            val host = asciiHost(hostPort.removeSuffix(if (scheme == "https") ":443" else ":80"))
            return "$scheme://${escaped(userinfo)}$host${escaped(path)}${escaped(m.groupValues[4])}"
        }
        val query = m.groupValues[4].removePrefix("?")
        val kept = if (query.isEmpty()) emptyList() else query.split('&').filter { part ->
            part.isNotEmpty() && part.substringBefore('=').lowercase() !in dropParams
        }
        val q = if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
        return "$scheme://$userinfo$hostPort$path$q"
    }

    private val notAscii = Regex("[^\\x00-\\x7F]+")

    private fun escaped(part: String): String = notAscii.replace(part) { m ->
        m.value.toByteArray(Charsets.UTF_8).joinToString("") { "%%%02X".format(it) }
    }

    private fun asciiHost(host: String): String {
        if (!notAscii.containsMatchIn(host)) return host
        return try {
            IDN.toASCII(host, IDN.ALLOW_UNASSIGNED)
        } catch (_: IllegalArgumentException) {
            host
        }
    }

    /** A stable id for a normalized URL: the first 16 hex digits of its SHA-256. */
    fun idOf(normalized: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        return d.take(8).joinToString("") { "%02x".format(it) }
    }

    /** The lowercase extension of the last path segment ("tar.gz" gives "gz"), or null. */
    fun extensionOf(url: String): String? {
        val path = pathOf(url)
        val seg = path.substringAfterLast('/')
        val dot = seg.lastIndexOf('.')
        if (dot < 0 || dot == seg.length - 1) return null
        val ext = seg.substring(dot + 1).lowercase()
        return if (ext.length in 1..7 && ext.all { it.isLetterOrDigit() }) ext else null
    }

    private fun pathOf(url: String): String {
        val m = urlRe.matchEntire(url.trim())
        return m?.groupValues?.get(3) ?: url.substringBefore('#').substringBefore('?')
    }

    /** The file name: the last path segment, percent-decoded, or the host when the path is empty. */
    fun nameOf(url: String): String {
        val m = urlRe.matchEntire(url.trim())
        val seg = pathOf(url).trimEnd('/').substringAfterLast('/')
        val decoded = percentDecode(seg)
        if (decoded.isNotEmpty()) return decoded
        return m?.groupValues?.get(2)?.substringAfterLast('@')?.substringBefore(':') ?: url
    }

    private fun percentDecode(s: String): String {
        if (!s.contains('%')) return s
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        val bytes = s.toByteArray(Charsets.UTF_8)
        while (i < bytes.size) {
            val b = bytes[i].toInt()
            if (b == '%'.code && i + 2 < bytes.size) {
                val hi = Character.digit(bytes[i + 1].toInt().toChar(), 16)
                val lo = Character.digit(bytes[i + 2].toInt().toChar(), 16)
                if (hi >= 0 && lo >= 0) {
                    out.write(hi * 16 + lo)
                    i += 3
                    continue
                }
            }
            out.write(b)
            i++
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun byExtension(ext: String?): Classified? {
        if (ext == null) return null
        return when (ext) {
            "m3u8" -> Classified("video", ext, "hls", false)
            "mpd" -> Classified("video", ext, "dash", false)
            in video -> Classified("video", ext, null, false)
            in audio -> Classified("audio", ext, null, false)
            in image -> Classified("image", ext, null, false)
            in document -> Classified("document", ext, null, false)
            in other -> Classified("other", ext, null, ext in installers)
            else -> null
        }
    }

    /**
     * A request the WebView made. Video, audio and streams only: images are not taken from
     * the network. A numbered `.ts` after an HLS playlist is held back as a possible segment: even a whole-range request
     * can be a segment. For a path with no known extension, a ranged video/ or audio/ Accept decides.
     */
    fun classifyNetwork(url: String, accept: String? = null, hasRange: Boolean = false, hlsSeen: Boolean = false): Classified? {
        if (normalize(url) == null) return null
        val ext = extensionOf(url)
        val c = byExtension(ext)
        if (c != null) {
            if (c.kind != "video" && c.kind != "audio") return null
            if (ext == "ts" && hlsSeen && StreamPieces.isNumbered(url)) return null
            return c
        }
        if (hasRange && accept != null) {
            val a = accept.trim().lowercase()
            if (a.startsWith("video/")) return Classified("video", ext, null, false)
            if (a.startsWith("audio/")) return Classified("audio", ext, null, false)
        }
        return null
    }

    /**
     * Whether a request's [range] asks for a whole file, the way a video or audio element does. A script that fetches a
     * stream asks for each piece without a range, or for a part with an end.
     */
    fun asksForAll(range: String?): Boolean = range?.trim().equals("bytes=0-", ignoreCase = true)

    /**
     * An address the page lists as loaded by a [media] element ("video" or "audio"). Only one without an ending the
     * browser knows: [classifyNetwork] already judged the rest by their request. Once a playlist was seen on the page
     * ([hlsSeen]) an unnamed load is most likely a piece of it.
     */
    fun classifyLoaded(url: String, media: String, hlsSeen: Boolean): Classified? {
        if (hlsSeen || normalize(url) == null) return null
        val ext = extensionOf(url)
        return if (byExtension(ext) == null) Classified(media, ext, null, false) else null
    }

    private val wholeTypes = mapOf(
        "video/mp4" to "mp4", "video/quicktime" to "mov", "video/webm" to "webm", "video/x-matroska" to "mkv",
        "audio/mp4" to "m4a", "audio/webm" to "webm", "audio/mpeg" to "mp3", "audio/flac" to "flac", "audio/ogg" to "ogg", "audio/wav" to "wav",
    )

    /**
     * A whole file a script loaded for a player, named [mime] after its first bytes. Only one without an ending the
     * browser knows: [classifyNetwork] already judged the rest by their request.
     */
    fun classifyWhole(url: String, mime: String): Classified? {
        val ext = wholeTypes[mime] ?: return null
        if (normalize(url) == null || byExtension(extensionOf(url)) != null) return null
        return Classified(mime.substringBefore('/'), ext, null, false)
    }

    private val hlsMimes = setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl")

    /**
     * A response the page's own player fetched, judged by its `Content-Type` instead of its address. Players on
     * streaming sites load playlists from addresses ending in `.txt`, `.jpg` or nothing at all, but the server still
     * names the type honestly. Only HLS and DASH playlists count: the engine reads a playlist by its content, so the
     * fake extension doesn't matter, and the item takes the playlist's real one.
     */
    fun classifyByMime(url: String, mime: String?): Classified? {
        if (normalize(url) == null) return null
        val m = mime?.substringBefore(';')?.trim()?.lowercase() ?: return null
        return when (m) {
            in hlsMimes -> Classified("video", "m3u8", "hls", false)
            "application/dash+xml" -> Classified("video", "mpd", "dash", false)
            else -> null
        }
    }

    /** The query-free address is used for segment placement heuristics, never to identify a stream. */
    fun streamKey(url: String): String? = normalize(url)?.substringBefore('?')

    /** A media address can carry credentials in any component, including its path and host. */
    fun forLog(url: String?): String = if (url.isNullOrEmpty()) "" else "<media address>"

    /**
     * A URL the page scan found. [hint] is the kind the tag implies (`video`, `audio`, `image`);
     * with a hint an unknown extension still gives that kind. Without one (an `<a href>`) only known extensions count.
     */
    fun classifyPage(url: String, hint: String? = null): Classified? {
        if (normalize(url) == null) return null
        val ext = extensionOf(url)
        val c = byExtension(ext)
        if (c != null) return c
        return if (hint == "video" || hint == "audio" || hint == "image") Classified(hint, ext, null, false) else null
    }

    private fun httpHeaderUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            trimmed
        } else {
            null
        }
    }

    /** Builds an item, or null when the URL is not http(s) or not classifiable for [source]. */
    fun item(
        url: String,
        c: Classified,
        source: String,
        pageUrl: String,
        pageTitle: String,
        mime: String? = null,
        size: Long? = null,
        width: Int? = null,
        height: Int? = null,
        referer: String? = null,
        userAgent: String? = null,
        noReferer: Boolean = false,
        name: String? = null,
        playerTitle: String? = null,
        asked: Long? = null,
    ): FoundItem? {
        val n = normalize(url) ?: return null
        // A file may prove to be HLS. Its id can remember the exact request without keeping a second URL.
        val identity = requestAddress(url) ?: return null
        return FoundItem(
            id = idOf(identity), url = if (c.stream == "hls") url else n, kind = c.kind, mime = mime, ext = c.ext, name = name?.takeIf { it.isNotBlank() } ?: nameOf(n),
            size = size, width = width, height = height, source = source, stream = c.stream,
            pageUrl = pageUrl, pageTitle = pageTitle, playerTitle = playerTitle,
            referer = httpHeaderUrl(referer),
            userAgent = userAgent?.trim()?.takeIf { it.isNotEmpty() },
            userAgents = listOfNotNull(userAgent?.trim()?.takeIf { it.isNotEmpty() }),
            installer = c.installer,
            noReferer = noReferer,
            asked = asked,
        )
    }

    const val MAX_USER_AGENTS = 3

    /**
     * Orders the candidates: the frame's own `navigator.userAgent` first (the UA the page was served to), then the
     * UAs seen on the item's requests in the order they arrived, then the WebView setting. Deduped, capped.
     */
    fun orderUserAgents(requestUas: List<String>, frameUa: String?, settingsUa: String?): List<String> =
        (listOfNotNull(frameUa) + requestUas + listOfNotNull(settingsUa))
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_USER_AGENTS)
}

/**
 * Tells the pieces of a stream (init files, segments) from files of their own. The playlist itself is never read, so a
 * piece needs both its place, at or below the folder of a stream asked for earlier, and the look of one. Anything else
 * stays a file: a row too many is better than a file nobody can reach.
 */
internal object StreamPieces {
    /** Where an address is served from, and its last path segment without the ending. */
    private class Place(val origin: String, val dir: String, val stem: String)

    private val digits = Regex("\\d+")
    private val initWord = Regex("(?:^|[^a-z])init(?![a-z])")
    private val pieceWord = Regex("(?:^|[^a-z])(?:seg|segment|frag|fragment|chunk)(?![a-z])")
    private const val MAX_RUNS = 6

    private fun place(url: String): Place? {
        val key = FoundClassifier.streamKey(url) ?: return null
        val path = key.indexOf('/', key.indexOf("://") + 3)
        val file = key.substringAfterLast('/')
        return Place(key.substring(0, path), key.substring(path, key.length - file.length), file.substringBeforeLast('.').lowercase())
    }

    fun isNumbered(url: String): Boolean = place(url)?.stem?.any { it.isDigit() } == true

    /** The name says it: an init file, or a numbered segment. */
    private fun named(stem: String): Boolean =
        initWord.containsMatchIn(stem) || (stem.any { it.isDigit() } && pieceWord.containsMatchIn(stem))

    /**
     * Each number in the name as a pair: the address with that number blanked, and the number. Two pieces of one stream
     * share the first and count on in the second, while 720.mp4 and 1080.mp4 don't. A .ts file is mostly a piece, so
     * there the numbers of its folders count too: some servers give every piece one name in a folder of its own. Any
     * other file in such folders can be an episode.
     */
    private fun runs(place: Place, ext: String?): List<Pair<String, Long>> {
        val names = digits.findAll(place.stem).take(MAX_RUNS).map { m -> m.value to place.dir + place.stem.replaceRange(m.range, "#") }.toList()
        val folders = if (ext != "ts") emptyList<Pair<String, String>>()
            else digits.findAll(place.dir).toList().takeLast(MAX_RUNS).map { m -> m.value to place.dir.replaceRange(m.range, "#") + place.stem }
        return (names + folders).mapNotNull { (number, path) -> number.toLongOrNull()?.let { "${place.origin}$path.$ext" to it } }
    }

    private fun claims(stream: FoundItem, at: Place, file: FoundItem, below: Place): Boolean {
        val asked = file.asked ?: return false
        if (stream.pageUrl != file.pageUrl || (stream.asked ?: 0L) >= asked || at.origin != below.origin) return false
        // A playlist at the top of a server would otherwise claim everything on it.
        return if (at.dir == "/") below.dir == "/" else below.dir.startsWith(at.dir)
    }

    /**
     * The ids among [items] that are pieces of a stream there. [own] holds the ids known to be files of their own.
     * [counted] keeps the numberings seen counting on, so the last piece left of a long run is still one.
     */
    fun of(items: Collection<FoundItem>, own: Set<String>, counted: MutableSet<String>): Set<String> {
        val streams = items.filter { it.stream != null }.mapNotNull { s -> place(s.url)?.let { s to it } }
        if (streams.isEmpty()) return emptySet()
        val files = items.filter { it.stream == null && it.asked != null && it.id !in own && (it.kind == "video" || it.kind == "audio") }
            .mapNotNull { f -> place(f.url)?.let { f to it } }
        val numbers = HashMap<String, MutableSet<Long>>()
        val runsOf = files.associate { (f, p) -> f.id to runs(p, f.ext) }
        for (run in runsOf.values.flatten()) {
            val seen = numbers.getOrPut(run.first) { hashSetOf() }
            if (run.second - 1 in seen || run.second + 1 in seen) counted.add(run.first)
            seen.add(run.second)
        }
        return files.filter { (f, p) ->
            val run = runsOf.getValue(f.id).any { it.first in counted }
            val claimed = streams.any { (s, at) -> claims(s, at, f, p) }
            if (f.ext == "ts") claimed || (run && streams.any { (s, _) -> s.stream == "hls" && (s.asked ?: 0L) < (f.asked ?: 0L) })
            else claimed && (run || named(p.stem))
        }.mapTo(hashSetOf()) { it.first.id }
    }
}

/**
 * Per page load: dedupes by id, keeps [FoundClassifier.MAX_ITEMS] (streams first, then the newest files), and hands out
 * only items not yet sent. Thread-safe (network callbacks arrive on WebView's threads, the page scan on the main thread).
 *
 * [askedAt] tells when an address was requested, for one the page names after its request went by unrecognised.
 */
class FoundTracker(
    private val cap: Int = FoundClassifier.MAX_ITEMS,
    private val askedAt: (String) -> Long? = { null },
) {
    private val items = LinkedHashMap<String, FoundItem>()
    private val pending = ArrayList<FoundItem>()
    // An id has owners here only while frames are its sole evidence. A network or main page hit is durable.
    private val frameOwners = mutableMapOf<String, MutableMap<Pair<Any, Int>, String?>>()
    // Files that made room for newer ones. Scan again reports them once more, and taking one back would push out
    // another, so on a full page a scan would swap files the person can see.
    private val madeRoom = LinkedHashSet<String>()
    private val removed = mutableSetOf<String>()
    // Whether the last row sent for this id was a file. Only a row the app holds needs withdrawing.
    private val sentAsFile = mutableMapOf<String, Boolean>()
    // Files the page itself names or a media element loaded: never a piece of a stream.
    private val own = mutableSetOf<String>()
    // Pieces of a stream, kept out of the list. Worked out again for every batch, so they return if their stream goes.
    private val pieces = mutableSetOf<String>()
    private val counted = mutableSetOf<String>()
    // Playlist to the main playlist that names it. Only an exact address counts: one path can serve many films.
    private val mainOf = HashMap<String, String>()
    // UAs seen on each item's own requests, in arrival order. The item's candidate list is built from these.
    private val requestUas = HashMap<String, List<String>>()
    private var frameUa: String? = null
    private var settingsUa: String? = null

    private fun candidates(id: String) = FoundClassifier.orderUserAgents(requestUas[id].orEmpty(), frameUa, settingsUa)

    /** Records the page's own UA and the WebView setting UA. Items already held pick them up and are queued again. */
    @Synchronized
    fun setPageUserAgents(frame: String?, settings: String?): Boolean {
        val f = frame?.trim()?.takeIf { it.isNotEmpty() } ?: frameUa
        val s = settings?.trim()?.takeIf { it.isNotEmpty() } ?: settingsUa
        if (f == frameUa && s == settingsUa) return false
        frameUa = f
        settingsUa = s
        var changed = false
        for ((id, prev) in items.entries.toList()) {
            val list = candidates(id)
            if (list == prev.userAgents) continue
            val merged = prev.copy(userAgent = list.firstOrNull() ?: prev.userAgent, userAgents = list)
            items[id] = merged
            pending.removeAll { it.id == id }
            pending.add(merged)
            changed = true
        }
        return changed
    }

    /**
     * Adds [hit] unless its id is already known. When a known item lacks `referer` or `userAgent` (for example from
     * an earlier page scan) and the new hit brings them, merges them into the stored entry and queues it for flush.
     */
    @Synchronized
    fun add(hit: FoundItem, frame: Any? = null, slot: Int = 0): Boolean {
        // A normalized file URL can point at a different request with its own place in the queue.
        val item = if (hit.asked != null) hit else hit.copy(asked = askedAt(hit.url)?.takeIf {
            hit.stream == "hls" || FoundClassifier.idOf(hit.url) == hit.id
        })
        val prev = items[item.id]
        if (prev == null && item.source != "network" && item.stream == null && items.size >= cap && item.id in madeRoom) return false
        // A small picture that only "Show all images" lists never takes a file's place, and one page adds only so many.
        if (prev == null && item.source == MORE && (items.size >= cap || items.values.count { it.source == MORE } >= MAX_MORE)) return false
        val returns = (item.source != "network" || frame != null) && own.add(item.id) && item.id in pieces
        val owners = frameOwners[item.id]
        if (frame == null) frameOwners.remove(item.id)
        else if (prev == null || owners != null) {
            frameOwners.getOrPut(item.id) { linkedMapOf() }[frame to slot] = item.referer
        }
        if (prev != null) {
            // A response that proved this address is a playlist (an earlier hit took it for a file by its address)
            // turns the entry into a stream, so it lands under Video and opens the stream sheet.
            val promote = item.stream != null && prev.stream == null
            // A real request or the main document supersedes provisional frame evidence, even without a Referer.
            val nextReferer = when {
                frame != null -> if (owners == null) prev.referer else owners.values.first()
                owners != null -> item.referer
                else -> prev.referer ?: item.referer
            }
            val seen = requestUas[item.id].orEmpty()
            requestUas[item.id] = (seen + item.userAgents).distinct().take(FoundClassifier.MAX_USER_AGENTS)
            val list = candidates(item.id)
            val nextUserAgent = list.firstOrNull() ?: prev.userAgent ?: item.userAgent
            val nextNoReferer = prev.noReferer || item.noReferer
            val playerTitle = prev.playerTitle ?: item.playerTitle
            // A later idle declaration cannot undo independent confirmation of this URL.
            val provisional = prev.provisional && item.provisional
            val asked = listOfNotNull(prev.asked, item.asked).minOrNull()
            // A picture that was only a background is now on the page itself, so it stays when "Show all images" goes off.
            val shown = prev.source == MORE && item.source != MORE
            if (!promote && !shown && provisional == prev.provisional && playerTitle == prev.playerTitle &&
                nextNoReferer == prev.noReferer && nextReferer == prev.referer && asked == prev.asked &&
                list == prev.userAgents && nextUserAgent == prev.userAgent) return returns
            val base = if (promote) prev.copy(url = item.url, kind = item.kind, ext = item.ext, stream = item.stream, mime = item.mime ?: prev.mime, source = item.source)
                else if (shown) prev.copy(source = item.source, width = item.width ?: prev.width, height = item.height ?: prev.height)
                else prev
            val merged = base.copy(
                provisional = provisional, playerTitle = playerTitle, noReferer = nextNoReferer,
                referer = nextReferer, userAgent = nextUserAgent, userAgents = list, asked = asked,
            )
            items[item.id] = merged
            pending.removeAll { it.id == item.id }
            pending.add(merged)
            return true
        }
        requestUas[item.id] = item.userAgents
        val list = candidates(item.id)
        val stored = if (list.isEmpty()) item else item.copy(userAgent = list.first(), userAgents = list)
        items[item.id] = stored
        pending.add(stored)
        while (items.size > cap) makeRoom()
        return true
    }

    /**
     * A main playlist is found before the hundreds of pictures or pieces a long page goes on to load. Dropping it as the
     * oldest would leave one of its qualities in its place, so pieces go first, then the small pictures that only
     * "Show all images" lists, then files.
     */
    private fun makeRoom() {
        val id = pieces.firstOrNull() ?: (items.values.firstOrNull { it.source == MORE }
            ?: items.values.firstOrNull { it.stream == null } ?: items.values.first()).id
        items.remove(id)
        own.remove(id)
        pieces.remove(id)
        frameOwners.remove(id)
        madeRoom.remove(id)
        madeRoom.add(id)
        if (madeRoom.size > MAX_NAMED) madeRoom.remove(madeRoom.first())
        requestUas.remove(id)
        pending.removeAll { it.id == id }
        if (sentAsFile.remove(id) != null) removed.add(id)
    }

    /** Drops files that turned out to be pieces. One the page itself names or a player loaded stays. True when a row goes. */
    @Synchronized
    fun takeBack(ids: Collection<String>): Boolean {
        val gone = ids.filter { it in items && it !in own && items[it]?.stream == null }
        for (id in gone) {
            items.remove(id)
            requestUas.remove(id)
            pieces.remove(id)
            if (sentAsFile.remove(id) != null) removed.add(id)
        }
        pending.removeAll { it.id in gone }
        return gone.isNotEmpty()
    }

    /** Whether the file with this [id] is still in the list. */
    @Synchronized
    operator fun contains(id: String): Boolean = id in items

    /** A video or audio element loaded this address by itself, so it is a whole file. True when a row returns. */
    @Synchronized
    fun loadedAlone(url: String): Boolean {
        val id = FoundClassifier.requestAddress(url)?.let(FoundClassifier::idOf) ?: return false
        return id in items && own.add(id) && id in pieces
    }

    /** The playlist at [main] names those at [parts]. The first main playlist to do so stands. True when a row learns of it. */
    @Synchronized
    fun names(main: String, parts: Collection<String>): Boolean {
        val mainId = FoundClassifier.requestAddress(main)?.let(FoundClassifier::idOf) ?: return false
        var changed = false
        for (part in parts) {
            val id = FoundClassifier.requestAddress(part)?.let(FoundClassifier::idOf) ?: continue
            if (id == mainId || id in mainOf || mainOf.size >= MAX_NAMED) continue
            mainOf[id] = mainId
            val item = items[id] ?: continue
            if (pending.none { it.id == id }) pending.add(item)
            changed = true
        }
        return changed
    }

    /** Takes the pieces of the page's streams out of the next batch, and out of the list if they were sent before. */
    private fun sortOutPieces() {
        val now = StreamPieces.of(items.values, own, counted)
        val back = pieces.filter { it !in now }
        pieces.clear()
        pieces.addAll(now)
        pending.removeAll { it.id in now }
        for (id in now) if (sentAsFile.remove(id) != null) removed.add(id)
        for (id in back) items[id]?.let { if (pending.none { p -> p.id == id }) pending.add(it) }
    }

    /** Withdraw a row only after the last frame and slot that declared it have gone. */
    @Synchronized
    fun reconcile(frame: Any, live: Set<Int>): Boolean {
        val gone = mutableSetOf<String>()
        var updated = false
        val owners = frameOwners.iterator()
        while (owners.hasNext()) {
            val (id, slots) = owners.next()
            if (!slots.keys.removeAll { (owner, slot) -> owner == frame && slot !in live }) continue
            if (slots.isEmpty()) {
                owners.remove()
                items.remove(id)
                requestUas.remove(id)
                sentAsFile.remove(id)
                own.remove(id)
                pieces.remove(id)
                gone.add(id)
            } else {
                val current = items.getValue(id)
                val referer = slots.values.first()
                if (current.referer == referer) continue
                val replacement = current.copy(referer = referer)
                items[id] = replacement
                pending.removeAll { it.id == id }
                pending.add(replacement)
                updated = true
            }
        }
        if (gone.isEmpty()) return updated
        pending.removeAll { it.id in gone }
        removed.addAll(gone)
        return true
    }

    /** Apply removals before additions, including when an id returned before the flush. */
    @Synchronized
    fun drainRemoved(): List<String> = removed.toList().also { removed.clear() }

    /** The items added since the last call, oldest first. Call it before [drainRemoved]: it finds what to withdraw. */
    @Synchronized
    fun drain(): List<FoundItem> {
        sortOutPieces()
        if (pending.isEmpty()) return emptyList()
        val out = pending.map { if (it.id in mainOf) it.copy(partOf = mainOf[it.id]) else it }
        pending.clear()
        // The list retains a row's URL on update. Withdraw the file with its replacement, even when
        // the response arrived between the previous drain and drainRemoved.
        for (item in out) {
            val wasFile = sentAsFile.put(item.id, item.stream == null)
            if (wasFile == true && item.stream == "hls") removed.add(item.id)
        }
        return out
    }

    @Synchronized
    fun size(): Int = items.size

    /** Every item held, oldest first (the pull request build's state dump). */
    @Synchronized
    fun snapshot(): List<FoundItem> = items.values.toList()

    /**
     * Scan again: every row held goes out once more, so the app's list is whole even when no script answers. Nothing is
     * forgotten: a row a frame declared is still withdrawn when that frame goes. True when there is something to send.
     */
    @Synchronized
    fun rescan(): Boolean {
        pending.clear()
        pending.addAll(items.values)
        return pending.isNotEmpty()
    }

    /** Another document: nothing of the last one stays. */
    @Synchronized
    fun clear() {
        items.clear()
        requestUas.clear()
        madeRoom.clear()
        mainOf.clear()
        frameUa = null
        settingsUa = null
        frameOwners.clear()
        removed.clear()
        sentAsFile.clear()
        pieces.clear()
        counted.clear()
        own.clear()
        pending.clear()
    }

    private companion object {
        const val MAX_NAMED = 2048
        /** The source of what only "Show all images" lists, and how many of those one page adds (PageScan.toItem). */
        const val MORE = "page-more"
        const val MAX_MORE = 200
    }
}

/**
 * What a page request carried, kept so a playlist found later by its type gets the request's real headers and place.
 * [whole] says that one of the requests asked for everything ([FoundClassifier.asksForAll]), and [byGet] that one was a
 * GET, which is how a download asks.
 */
data class SeenHeaders(
    val referer: String?, val userAgent: String?, val asked: Long? = null, val whole: Boolean = false, val byGet: Boolean = true,
)

/**
 * The headers of the last [cap] page requests that weren't classified, by normalized address. A playlist with a fake
 * extension is only recognised after its response arrives (by its type, in the page), and by then the request is
 * gone; this is where its Referer and User-Agent are looked up. Thread-safe: requests arrive on WebView's threads.
 *
 * Requests with a Range header are kept a second time, up to [rangedCap]: a media element asks for its file that way
 * and a poster does not, and the page may list a long song only after hundreds of other requests.
 */
class RecentRequestHeaders(cap: Int = 256, rangedCap: Int = 64) {
    private class Recent(private val cap: Int) : LinkedHashMap<String, SeenHeaders>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SeenHeaders>?) = size > cap
    }

    private val map = Recent(cap)
    private val ranged = Recent(rangedCap)

    /** Kept even with no Referer: a request seen without one must not get one made up later. */
    @Synchronized
    fun put(url: String, referer: String?, userAgent: String?, hasRange: Boolean = false, asked: Long? = null, whole: Boolean = false, byGet: Boolean = true) {
        val key = FoundClassifier.requestAddress(url)?.let(FoundClassifier::boundedKey) ?: return
        // A player asks for a live playlist again and again. Its first request is the one that says what came first.
        val first = map[key]?.asked ?: ranged[key]?.asked ?: asked
        val all = whole || ranged[key]?.whole == true
        val headers = SeenHeaders(referer?.trim()?.takeIf { it.isNotEmpty() }, userAgent?.trim()?.takeIf { it.isNotEmpty() }, first, all, byGet || map[key]?.byGet == true)
        map[key] = headers
        if (hasRange) ranged[key] = headers
    }

    @Synchronized
    fun get(url: String): SeenHeaders? = FoundClassifier.requestAddress(url)?.let(FoundClassifier::boundedKey)?.let { map[it] }

    /** Null unless this address was requested with a Range header. */
    @Synchronized
    fun getRanged(url: String): SeenHeaders? = FoundClassifier.requestAddress(url)?.let(FoundClassifier::boundedKey)?.let { ranged[it] }

    @Synchronized
    fun clear() {
        map.clear()
        ranged.clear()
    }
}

/**
 * The last [cap] addresses the page asked for with something sent along (a form), by normalized address. Asking for one
 * again without that gives another file. Thread-safe: requests arrive on WebView's threads.
 */
class SentRequests(private val cap: Int = 256) {
    private val keys = LinkedHashSet<String>()

    @Synchronized
    fun note(method: String?, url: String) {
        // A viewer can ask how big a file is (HEAD) before it gets it, and WebView asks another site whether the page may
        // get it at all (OPTIONS). A form that follows is noted by itself.
        if (method == null || method.uppercase() in SENDS_NOTHING) return
        val key = FoundClassifier.normalize(url) ?: return
        keys.remove(key)
        keys.add(key)
        if (keys.size > cap) keys.remove(keys.first())
    }

    @Synchronized
    operator fun contains(url: String): Boolean = FoundClassifier.normalize(url)?.let { it in keys } ?: false

    @Synchronized
    fun clear() = keys.clear()

    private companion object {
        val SENDS_NOTHING = setOf("GET", "HEAD", "OPTIONS")
    }
}

/**
 * Which playlists found by their type become items, per page load. Exact request identities are distinct; the group
 * limit reserves room for other candidates without claiming that rotating addresses are the same stream. Thread-safe.
 */
class StreamSniffGate(private val perHost: Int = MAX_PER_HOST) {
    private val keys = HashSet<String>()
    private val hosts = HashMap<String, Int>()
    private val groups = HashMap<String, Int>()

    // This limits admission only. A matching bucket does not establish that its addresses name the same stream.
    private fun fairnessGroup(url: String): String? {
        val address = url.trim().substringBefore('#')
        if ('?' !in address) return null
        val base = FoundClassifier.normalize(address.substringBefore('?')) ?: return null
        val parts = address.substringAfter('?').split('&')
        val names = parts.map { it.substringBefore('=') }
        // Duplicate or encoded names have ambiguous meaning; do not guess which values can vary.
        if (names.any { it.isEmpty() || '%' in it } || names.map { it.lowercase() }.toSet().size != names.size) return null
        if (names.none { it.lowercase() in VOLATILE_FIELDS }) return null
        val group = buildString {
            append(base.length).append(':').append(base)
            for (part in parts) {
                val name = part.substringBefore('=')
                val value = if (name.lowercase() in VOLATILE_FIELDS && '=' in part) name + "=" else part
                append(value.length).append(':').append(value)
            }
        }
        return FoundClassifier.boundedKey(group)
    }

    @Synchronized
    fun admit(url: String): Boolean {
        val address = FoundClassifier.requestAddress(url) ?: return false
        val key = FoundClassifier.boundedKey(address)
        if (key in keys) return false
        if (keys.size >= MAX_PER_PAGE) return false
        val host = try { java.net.URI(address).host?.lowercase() } catch (_: Exception) { null }
            ?: address.substringAfter("://").substringBefore('/').substringAfterLast('@').substringBefore(':')
        if (host.isEmpty()) return false
        val hostKey = FoundClassifier.boundedKey(host)
        val n = hosts[hostKey] ?: 0
        if (n >= perHost) return false
        val group = fairnessGroup(url)
        if (group != null && (groups[group] ?: 0) >= MAX_PER_GROUP) return false
        keys.add(key)
        hosts[hostKey] = n + 1
        if (group != null) groups[group] = (groups[group] ?: 0) + 1
        return true
    }

    @Synchronized
    fun clear() {
        keys.clear()
        hosts.clear()
        groups.clear()
    }

    companion object {
        const val MAX_PER_HOST = 8
        const val MAX_PER_PAGE = 100
        const val MAX_PER_GROUP = 4
        private val VOLATILE_FIELDS = setOf("token", "signature", "_hls_msn", "_hls_part", "_hls_skip")
    }
}

/** One approved main navigation. The view holds its tracker lock for every operation. */
internal class MainRequests {
    class Navigation(val address: String) {
        var started = false
        var early: Hit? = null
        var approvedReload = false
    }

    data class Hit(val url: String, val headers: Map<String, String>)

    var current: Navigation? = null
        private set

    /** Even two consecutive loads of the same address have different owners. */
    fun expect(url: String?) {
        current = url?.let { Navigation(FoundClassifier.navigationAddress(it)) }
    }

    /** The view calls both methods under its tracker lock. A new visit has no permission. */
    fun allowReload(url: String) {
        current?.takeIf { it.address == FoundClassifier.navigationAddress(url) }?.approvedReload = true
    }

    fun consumeReload(owner: Navigation?, url: String): Boolean {
        if (owner == null || owner !== current || !owner.approvedReload) return false
        if (owner.address != FoundClassifier.navigationAddress(url)) return false
        owner.approvedReload = false
        return true
    }

    /** A main request may finish filtering before its page starts, or during the reset. */
    fun filtered(owner: Navigation?, url: String, headers: Map<String, String>?, samePage: Boolean, failed: Boolean): Boolean {
        if (owner !== current) return false
        if (owner == null || owner.address != FoundClassifier.navigationAddress(url)) return samePage && !failed
        if (owner.started) return !failed
        // A direct download may never start a page. Publish normally on a healthy
        // document, and retain only discovery headers for the matching start.
        owner.early = Hit(url, headers.orEmpty().filterKeys {
            it.equals("Referer", true) || it.equals("User-Agent", true) || it.equals("Accept", true) || it.equals("Range", true)
        })
        return samePage && !failed
    }

    /** Return a filtered request once, after the old document and headers are gone. */
    fun start(url: String?): Hit? {
        val owner = current ?: return null
        if (owner.started || url == null || owner.address != FoundClassifier.navigationAddress(url)) {
            current = null
            return null
        }
        owner.started = true
        return owner.early.also { owner.early = null }
    }
}

/** Main-thread callbacks can outlive their document even when the WebView is reused. */
internal class PageCallbacks {
    private var target: String? = null
    private var route: String? = null
    private var committed = false
    private var started = false
    private var outgoing = emptySet<String>()
    class FilterVisit(val generation: Long, val address: String) {
        @Volatile var replaced = false
    }
    // Only the interceptor and queued callbacks keep requests alive. Do not retain browsing history.
    private val filtering = java.util.WeakHashMap<FilterVisit, Unit>()
    private val pendingForms = mutableMapOf<String, () -> Unit>()
    private var refusedAddress: String? = null
    private var archiveReturned = false
    private var implicitFrom: Long? = null
    private var archiveSource: String? = null
    private var archiveIndex = -1
    // Request interception snapshots this on the IO thread. Only the main thread advances it.
    @Volatile var generation = 0L
        private set

    /** A redirect replaces the target. A view replacement retires it. */
    fun begin(url: String?) {
        pendingForms.clear()
        refusedAddress = null
        implicitFrom = null
        archiveReturned = false
        archiveSource = null
        generation++
        val next = url?.let(FoundClassifier::navigationAddress)
        // Posting a rewrite and dispatching it approve the same target twice.
        if (next != target || committed) outgoing = setOfNotNull(target, route)
        target = next
        started = false
        route = null
        committed = false
    }

    /** An outgoing start cannot replace an approved rewrite still waiting on the main queue. */
    fun start(url: String?): Boolean {
        val address = url?.let(FoundClassifier::navigationAddress) ?: return false
        if (!committed && address != target && address in outgoing) return false
        val pending = pendingForms[address]
        pendingForms.clear()
        if (address != target || committed) {
            val previous = generation
            begin(url)
            implicitFrom = previous
        }
        started = true
        pending?.invoke()
        return true
    }

    /** Called after a matching commit or successful finish on providers without a commit callback. */
    fun commit() {
        committed = true
    }

    /** Stopping the network load does not disable the visible page's history API. */
    fun stop() {
        pendingForms.clear()
        refusedAddress = null
        implicitFrom = null
        archiveReturned = false
        archiveSource = null
        generation++
        outgoing = setOfNotNull(target, route)
        target = null
        started = false
        route = null
    }

    /** A document may finish under its original address after pushState changed the visible URL. */
    fun owns(url: String?): Boolean {
        val address = url?.let(FoundClassifier::navigationAddress) ?: return false
        return address == target || address == route
    }

    /** Keep the history position even if filtering has already disposed of the retry ticket. */
    fun armArchive(source: String, index: Int) {
        archiveSource = source
        archiveIndex = index
    }

    /** Even two main requests intercepted before the same start have distinct identities. */
    @Synchronized
    fun captureFilter(url: String): FilterVisit {
        val address = FoundClassifier.navigationAddress(url)
        for (prior in filtering.keys) {
            if (prior.address == address) prior.replaced = true
        }
        return FilterVisit(generation, address).also { filtering[it] = Unit }
    }

    /** Back retires the overlay permanently for this visit, even if Forward follows. */
    fun archiveHistory(visible: String?, index: Int) {
        if (archiveSource != null && visible == archiveSource && index in 0 until archiveIndex) archiveReturned = true
    }

    /** A POST may reach the filter before its first WebView start. Wait for a matching start. */
    fun deferForm(visit: FilterVisit, url: String, publish: () -> Unit): Boolean {
        if (visit.replaced || visit.generation != generation) return false
        if (started && !committed && owns(url)) return false
        pendingForms[visit.address] = {
            if (!visit.replaced && owns(url) && !archiveReturned &&
                (visit.generation == generation || visit.generation == implicitFrom)) publish()
        }
        return true
    }

    /** Check on the main queue, where the displayed document may have changed during filtering. */
    fun acceptsRefusal(
        visit: FilterVisit, url: String, visible: String?, original: String?, redirected: Boolean,
        form: Boolean = false, index: Int = -1
    ): Boolean {
        if (visit.replaced) return false
        archiveHistory(visible, index)
        if (archiveReturned) return false
        if (visit.generation != generation) return form && visit.generation == implicitFrom && owns(url)
        return owns(url) || matchesRedirect(url, visible, original, redirected)
    }

    /** A progress event may still report the outgoing URL after a refusal was published. */
    fun refused(url: String) {
        refusedAddress = FoundClassifier.navigationAddress(url)
    }

    /** Only the visible blocked document can request a one-time reload. */
    fun canReopen(url: String, visible: String?): Boolean {
        val refused = refusedAddress ?: return false
        return !archiveReturned && visible != null && FoundClassifier.navigationAddress(visible) == refused &&
            FoundClassifier.navigationAddress(url) == refused
    }

    fun canReportPage(url: String): Boolean {
        val refused = refusedAddress ?: return true
        return FoundClassifier.navigationAddress(url) == refused || (committed && owns(url))
    }

    /** WebView may follow a redirect without an override callback, for instance after POST.
     * Require both the visible destination and the original request for this page.
     * https://developer.android.com/reference/android/webkit/WebView#getOriginalUrl()
     */
    fun matchesRedirect(url: String?, visible: String?, original: String?, redirectedFailure: Boolean = false): Boolean {
        if (committed || target == null || url == null || visible == null || original == null) return false
        val address = FoundClassifier.navigationAddress(url)
        if (address == target || target != FoundClassifier.navigationAddress(original)) return false
        val shown = FoundClassifier.navigationAddress(visible)
        // A redirected request may fail while the initial address is still visible.
        return address == shown || (redirectedFailure && started && shown == target && address !in outgoing)
    }

    /** Only a successful document replaces the original target. History may change again before finish. */
    fun confirmRedirect(url: String?, visible: String?, original: String?): Boolean {
        if (!matchesRedirect(url, visible, original)) return false
        target = url?.let(FoundClassifier::navigationAddress)
        route = null
        return true
    }

    /** A late history callback cannot make an old address current again. */
    fun history(url: String?, visible: String?): Boolean {
        if (url == null || visible == null) return false
        val address = FoundClassifier.navigationAddress(url)
        if (address != FoundClassifier.navigationAddress(visible)) return false
        // The outgoing page can still be visible while a different document is pending.
        if (!committed && address != target && (!started || address in outgoing)) return false
        // Back and Forward may deliver only this event for an already displayed document.
        if (!started && address == target) committed = true
        if (target != null) route = address
        return true
    }
}
