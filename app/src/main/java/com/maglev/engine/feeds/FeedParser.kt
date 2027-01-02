/*
 * Ported from Kaos599/Maglev feeds/FeedParser.kt (GPL-3.0).
 * Adapted strictly to skip torrent/magnet sources while preserving RSS 2.0 & Atom parsing
 * and strict http(s)-only link checks.
 */
package com.maglev.engine.feeds

import org.xmlpull.v1.XmlPullParser

/** One feed entry. [source] is an http/https media/enclosure URL, or null when the item has none. */
data class FeedItem(val title: String, val guid: String, val source: String?)

/**
 * RSS 2.0 and Atom parser over XmlPullParser.
 * Names are compared without their namespace prefix, so this works whether or not the parser is namespace aware.
 */
object FeedParser {
    fun parse(p: XmlPullParser): List<FeedItem> {
        val out = ArrayList<FeedItem>()
        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && (local(p.name) == "item" || local(p.name) == "entry")) {
                readItem(p)?.let { out.add(it) }
            }
            event = p.next()
        }
        return out
    }

    private fun local(name: String?): String = (name ?: "").substringAfter(':').lowercase()

    private fun attr(p: XmlPullParser, name: String): String? {
        for (i in 0 until p.attributeCount) {
            if (local(p.getAttributeName(i)) == name) return p.getAttributeValue(i)
        }
        return null
    }

    private fun readItem(p: XmlPullParser): FeedItem? {
        val container = local(p.name)
        var title = ""
        var guid = ""
        var link = ""
        var enclosure: String? = null
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.START_TAG -> {
                    depth++
                    when (local(p.name)) {
                        "title" -> title = text(p).also { depth-- }.trim()
                        "guid", "id" -> guid = text(p).also { depth-- }.trim()
                        "link" -> {
                            val href = attr(p, "href")
                            if (href != null) {
                                if (attr(p, "rel") == "enclosure") enclosure = enclosure ?: href
                                else if (link.isEmpty() || attr(p, "rel") == null || attr(p, "rel") == "alternate") link = href
                            } else {
                                link = text(p).also { depth-- }.trim()
                            }
                        }
                        "enclosure" -> {
                            val url = attr(p, "url")
                            val type = attr(p, "type")?.lowercase() ?: ""
                            // Skip torrent enclosures; accept direct HTTP(S) media/file enclosures.
                            if (url != null && !type.contains("bittorrent") && !url.substringBefore('?').endsWith(".torrent", true)) {
                                enclosure = enclosure ?: url
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> depth = 0
            }
        }
        if (container != "item" && container != "entry") return null
        val source = pickSource(enclosure, link)
        val id = guid.ifEmpty { link }
        if (id.isEmpty() && title.isEmpty()) return null
        return FeedItem(title, id.ifEmpty { title }, source)
    }

    private fun text(p: XmlPullParser): String {
        val sb = StringBuilder()
        var d = 1
        while (d > 0) {
            when (p.next()) {
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> if (d == 1) sb.append(p.text)
                XmlPullParser.START_TAG -> d++
                XmlPullParser.END_TAG -> d--
                XmlPullParser.END_DOCUMENT -> d = 0
            }
        }
        return sb.toString()
    }

    /** Only allow http/https web links: never file:, content:, jar:, magnet:, or .torrent. */
    private fun isFetchableWeb(s: String): Boolean {
        val trimmed = s.trim()
        val isHttp = trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        return isHttp && !trimmed.substringBefore('?').endsWith(".torrent", ignoreCase = true)
    }

    private fun pickSource(enclosure: String?, link: String): String? {
        val enc = enclosure?.trim()
        if (!enc.isNullOrEmpty() && isFetchableWeb(enc)) return enc
        val lnk = link.trim()
        if (lnk.isNotEmpty() && isFetchableWeb(lnk) && looksDirectMedia(lnk)) return lnk
        return null
    }

    private val MEDIA_EXTS = setOf(
        ".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".flv", ".3gp", ".ts", ".m3u8", ".mpd",
        ".mp3", ".m4a", ".aac", ".flac", ".ogg", ".opus", ".wav",
        ".zip", ".rar", ".7z", ".tar", ".gz", ".pdf", ".epub", ".apk"
    )

    private fun looksDirectMedia(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return MEDIA_EXTS.any { path.endsWith(it) }
    }
}
