package com.maglev.engine.browser

import com.maglev.engine.videosites.signin.SignInSites

/**
 * Where the browser loaded media from while it showed a page: one address per host, in memory only. A stream's pieces and
 * keys often lie on hosts its playlist's address says nothing about, and such a host may want the cookie it set itself.
 * [DownloadCookies] asks the jar for these addresses too, so each host gets its own cookies and no other host's.
 *
 * What a private tab loads is kept under its private session and forgotten when that session closes ([forget]). The lists are short: a page's player keeps asking, so the hosts it uses now stay in.
 */
object MediaHosts {
    private const val MAX_PAGES = 20
    private const val MAX_HOSTS = 8
    /** Playlists, pieces and keys by name; a player also asks for a byte range, whatever the name says. */
    private val EXTENSIONS = setOf("m3u8", "mpd", "ts", "m4s", "mp4", "m4v", "m4a", "aac", "mp3", "webm", "cmfv", "cmfa", "key")

    /** [others]: the page could use other sites' cookies when it asked for [url], so the browser may have sent it that site's. */
    data class Seen(val url: String, val others: Boolean)

    private class Lru<V>(private val max: Int) : LinkedHashMap<String, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean = size > max
    }

    private val byPage = Lru<Lru<Seen>>(MAX_PAGES)

    /** True for a request a player makes. [kind] is what the address was classified as, or null. */
    fun isMedia(url: String, hasRange: Boolean, kind: String?): Boolean =
        hasRange || kind == "video" || kind == "audio" || extensionOf(url) in EXTENSIONS

    private fun extensionOf(url: String): String =
        url.substringBefore('#').substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase()

    // A private page never shares an entry with the same page in a normal tab. No address holds a line break.
    private fun keyOf(page: String, session: String?): String = (if (session == null) "" else session + "\n") + page.trim().substringBefore('#')

    /** Any thread. */
    fun note(page: String, url: String, others: Boolean = false, session: String? = null) {
        val host = SignInSites.hostOf(url) ?: return
        if (page.isBlank()) return
        synchronized(byPage) { byPage.getOrPut(keyOf(page, session)) { Lru(MAX_HOSTS) }.put(host, Seen(url, others)) }
    }

    /** One address per host, or none for a page the browser didn't show or one it left long ago. */
    fun seenOn(page: String?, session: String? = null): List<Seen> =
        if (page.isNullOrBlank()) emptyList() else synchronized(byPage) { byPage[keyOf(page, session)]?.values?.toList() ?: emptyList() }

    /** The private session closed. */
    fun forget(session: String) = synchronized(byPage) { byPage.keys.removeAll { it.startsWith(session + "\n") } }

    /** "Clear browsing data": the addresses are browsing data too. */
    fun clear() = synchronized(byPage) { byPage.clear() }
}
