/*
 * Ported 1:1 from Kaos599/Maglev (GPL-3.0)
 * Source: native/maglev-core/src/http_dl/stream/hls.rs
 */
package com.maglev.engine.httpdl

import java.math.BigInteger
import java.net.URL

/**
 * A small, line based reader for HLS playlists (RFC 8216).
 *
 * Refuses:
 * - [StreamError.PROTECTED]: any `#EXT-X-KEY` that is not `METHOD=NONE` or plain `METHOD=AES-128`.
 * - [StreamError.LIVE]: a media playlist without `#EXT-X-ENDLIST`.
 * - [StreamError.UNSUPPORTED]: >20,000 segments, no segments, invalid IV, `#EXT-X-I-FRAMES-ONLY`, changed init map.
 */
object MaglevHlsParser {
    const val MAX_SEGMENTS = 20_000

    enum class StreamError { PROTECTED, LIVE, UNSUPPORTED }

    data class SegKey(val uri: String, val iv: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is SegKey && uri == other.uri && iv.contentEquals(other.iv)
        override fun hashCode(): Int = 31 * uri.hashCode() + iv.contentHashCode()
    }

    data class Segment(
        val url: String,
        /** (offset, length) byte range if declared. */
        val range: Pair<Long, Long>? = null,
        val key: SegKey? = null,
        val wholeFile: Boolean = false
    )

    data class MediaPlan(
        val init: Segment?,
        val segments: List<Segment>,
        val durationSec: Double,
        val fmp4: Boolean
    ) {
        fun items(): List<Segment> = if (init != null) listOf(init) + segments else segments
    }

    data class Variant(
        val index: Int,
        val uri: String,
        val bandwidth: Long,
        val avgBandwidth: Long?,
        val width: Int?,
        val height: Int?,
        val codecs: String?,
        val audioGroup: String?,
        val identityAttrs: List<Pair<String, String>>
    )

    data class AudioEntry(
        val index: Int,
        val group: String,
        val name: String?,
        val lang: String?,
        val uri: String?,
        val default: Boolean,
        val identityAttrs: List<Pair<String, String>>
    )

    data class Master(
        val variants: List<Variant>,
        val audio: List<AudioEntry>
    )

    sealed class Doc {
        data class MasterDoc(val master: Master) : Doc()
        data class MediaDoc(val plan: MediaPlan) : Doc()
    }

    sealed class ParseResult {
        data class Ok(val doc: Doc) : ParseResult()
        data class Err(val error: StreamError) : ParseResult()
    }

    /** `KEY=value,KEY="quoted, value"` into upper-case keys and unquoted values. Commas inside quotes stay. */
    fun parseAttrs(s: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var i = 0
        val n = s.length
        while (i < n) {
            while (i < n && (s[i] == ',' || s[i].isWhitespace())) i++
            val ks = i
            while (i < n && s[i] != '=' && s[i] != ',') i++
            val key = s.substring(ks, i)
            if (i >= n || s[i] != '=') {
                if (key.trim().isNotEmpty()) out.add(key.trim().uppercase() to "")
                continue
            }
            i++ // '='
            val value: String
            if (i < n && s[i] == '"') {
                i++
                val vs = i
                while (i < n && s[i] != '"') i++
                value = s.substring(vs, i)
                if (i < n) i++
            } else {
                val vs = i
                while (i < n && s[i] != ',') i++
                value = s.substring(vs, i).trim()
            }
            out.add(key.trim().uppercase() to value)
        }
        return out
    }

    private fun identityAttrs(attrs: List<Pair<String, String>>, omit: Set<String>): List<Pair<String, String>> {
        val filtered = attrs.filter { it.first !in omit }.toMutableList()
        val seen = HashSet<String>()
        val hasRepeat = filtered.any { !seen.add(it.first) }
        if (!hasRepeat) {
            filtered.sortWith(compareBy({ it.first }, { it.second }))
        }
        return filtered
    }

    private fun attr(attrs: List<Pair<String, String>>, key: String): String? =
        attrs.firstOrNull { it.first == key }?.second

    /** `0x...` of up to 32 hex digits as a 16-byte big-endian IV. */
    fun parseIv(s: String): ByteArray? {
        val trimmed = s.trim()
        val hex = when {
            trimmed.startsWith("0x") || trimmed.startsWith("0X") -> trimmed.substring(2)
            else -> return null
        }
        if (hex.isEmpty() || hex.length > 32) return null
        if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        val raw = BigInteger(hex, 16).toByteArray()
        val out = ByteArray(16)
        val copyLen = minOf(raw.size, 16)
        System.arraycopy(raw, raw.size - copyLen, out, 16 - copyLen, copyLen)
        return out
    }

    /** The IV of a segment with no `IV` attribute: its media sequence number as a 128-bit big-endian integer. */
    fun ivFromSequence(seq: Long): ByteArray {
        val out = ByteArray(16)
        for (i in 0 until 8) {
            out[15 - i] = ((seq ushr (i * 8)) and 0xFFL).toByte()
        }
        return out
    }

    private fun parseByterange(s: String): Pair<Long, Long?>? {
        val t = s.trim()
        val at = t.indexOf('@')
        return if (at >= 0) {
            val len = t.substring(0, at).trim().toLongOrNull() ?: return null
            val off = t.substring(at + 1).trim().toLongOrNull() ?: return null
            len to off
        } else {
            val len = t.toLongOrNull() ?: return null
            len to null
        }
    }

    private fun resolveUrl(base: String, ref: String): String? =
        runCatching { URL(URL(base), ref.trim()).toString() }.getOrNull()

    private fun isHttp(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun isFmp4Name(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".m4s") || path.endsWith(".mp4") || path.endsWith(".m4a") ||
            path.endsWith(".m4v") || path.endsWith(".cmfv") || path.endsWith(".cmfa") || path.endsWith(".cmf")
    }

    private data class KeyState(val uri: String, val iv: ByteArray?) {
        override fun equals(other: Any?): Boolean {
            if (other !is KeyState || uri != other.uri) return false
            return when {
                iv == null && other.iv == null -> true
                iv != null && other.iv != null -> iv.contentEquals(other.iv)
                else -> false
            }
        }
        override fun hashCode(): Int = 31 * uri.hashCode() + (iv?.contentHashCode() ?: 0)
    }

    private fun parseKey(attrs: List<Pair<String, String>>, base: String): Pair<KeyState?, StreamError?> {
        return when (attr(attrs, "METHOD")) {
            "NONE" -> null to null
            "AES-128" -> {
                val kf = attr(attrs, "KEYFORMAT")
                if (kf != null && !kf.equals("identity", ignoreCase = true)) return null to StreamError.PROTECTED
                val raw = attr(attrs, "URI") ?: return null to StreamError.UNSUPPORTED
                val abs = resolveUrl(base, raw) ?: return null to StreamError.UNSUPPORTED
                if (!isHttp(abs)) return null to StreamError.PROTECTED
                val iv = attr(attrs, "IV")?.let { parseIv(it) ?: return null to StreamError.UNSUPPORTED }
                KeyState(abs, iv) to null
            }
            null -> null to StreamError.UNSUPPORTED
            else -> null to StreamError.PROTECTED
        }
    }

    fun parse(text: String, base: String): ParseResult {
        val lines = text.trimStart('\uFEFF').lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.firstOrNull()?.startsWith("#EXTM3U") != true) {
            return ParseResult.Err(StreamError.UNSUPPORTED)
        }
        return if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
            parseMaster(lines, base)
        } else {
            parseMedia(lines, base)
        }
    }

    private fun parseMaster(lines: List<String>, base: String): ParseResult {
        val variants = ArrayList<Variant>()
        val audio = ArrayList<AudioEntry>()
        var i = 0
        while (i < lines.size) {
            val l = lines[i]
            if (l.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = parseAttrs(l.removePrefix("#EXT-X-STREAM-INF:"))
                var j = i + 1
                while (j < lines.size && lines[j].startsWith('#')) j++
                val raw = lines.getOrNull(j) ?: break
                val uri = resolveUrl(base, raw) ?: return ParseResult.Err(StreamError.UNSUPPORTED)
                val res = attr(attrs, "RESOLUTION")?.split('x', 'X')
                val width = res?.getOrNull(0)?.trim()?.toIntOrNull()
                val height = res?.getOrNull(1)?.trim()?.toIntOrNull()
                variants.add(
                    Variant(
                        index = variants.size,
                        uri = uri,
                        bandwidth = attr(attrs, "BANDWIDTH")?.toLongOrNull() ?: 0L,
                        avgBandwidth = attr(attrs, "AVERAGE-BANDWIDTH")?.toLongOrNull(),
                        width = width,
                        height = height,
                        codecs = attr(attrs, "CODECS")?.takeIf { it.isNotEmpty() },
                        audioGroup = attr(attrs, "AUDIO"),
                        identityAttrs = identityAttrs(attrs, emptySet())
                    )
                )
                if (variants.size > 200) return ParseResult.Err(StreamError.UNSUPPORTED)
                i = j + 1
                continue
            }
            if (l.startsWith("#EXT-X-MEDIA:")) {
                val attrs = parseAttrs(l.removePrefix("#EXT-X-MEDIA:"))
                if (attr(attrs, "TYPE") == "AUDIO") {
                    val uri = attr(attrs, "URI")?.takeIf { it.isNotEmpty() }?.let {
                        resolveUrl(base, it) ?: return ParseResult.Err(StreamError.UNSUPPORTED)
                    }
                    audio.add(
                        AudioEntry(
                            index = audio.size,
                            group = attr(attrs, "GROUP-ID").orEmpty(),
                            name = attr(attrs, "NAME"),
                            lang = attr(attrs, "LANGUAGE"),
                            uri = uri,
                            default = attr(attrs, "DEFAULT") == "YES",
                            identityAttrs = identityAttrs(attrs, setOf("DEFAULT", "URI"))
                        )
                    )
                }
            }
            i++
        }
        return if (variants.isEmpty()) ParseResult.Err(StreamError.UNSUPPORTED)
        else ParseResult.Ok(Doc.MasterDoc(Master(variants, audio)))
    }

    private data class MapSpec(val uri: String, val range: Pair<Long, Long>?, val key: KeyState?)

    private fun parseMedia(lines: List<String>, base: String): ParseResult {
        var mediaSeq = 0L
        var key: KeyState? = null
        var map: MapSpec? = null
        var mapKeySeq: Long? = null
        var pendingDur = 0.0
        var pendingRange: Pair<Long, Long?>? = null
        var lastRangeEnd: Pair<String, Long>? = null
        var endlist = false
        var duration = 0.0
        val segments = ArrayList<Segment>()

        for (l in lines) {
            when {
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSeq = l.removePrefix("#EXT-X-MEDIA-SEQUENCE:").trim().toLongOrNull()
                        ?: return ParseResult.Err(StreamError.UNSUPPORTED)
                }
                l.startsWith("#EXT-X-KEY:") -> {
                    val (parsed, err) = parseKey(parseAttrs(l.removePrefix("#EXT-X-KEY:")), base)
                    if (err != null) return ParseResult.Err(err)
                    key = parsed
                }
                l.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttrs(l.removePrefix("#EXT-X-MAP:"))
                    val raw = attr(attrs, "URI") ?: return ParseResult.Err(StreamError.UNSUPPORTED)
                    val uri = resolveUrl(base, raw) ?: return ParseResult.Err(StreamError.UNSUPPORTED)
                    val range = attr(attrs, "BYTERANGE")?.let {
                        val (len, off) = parseByterange(it) ?: return ParseResult.Err(StreamError.UNSUPPORTED)
                        (off ?: 0L) to len
                    }
                    val next = MapSpec(uri, range, key)
                    if (segments.isNotEmpty() && map != next) {
                        return ParseResult.Err(StreamError.UNSUPPORTED)
                    }
                    if (map != next) {
                        map = next
                        mapKeySeq = mediaSeq + segments.size.toLong()
                    }
                }
                l.startsWith("#EXTINF:") -> {
                    pendingDur = l.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                }
                l.startsWith("#EXT-X-BYTERANGE:") -> {
                    pendingRange = parseByterange(l.removePrefix("#EXT-X-BYTERANGE:"))
                        ?: return ParseResult.Err(StreamError.UNSUPPORTED)
                }
                l.startsWith("#EXT-X-ENDLIST") -> endlist = true
                l.startsWith("#EXT-X-I-FRAMES-ONLY") -> return ParseResult.Err(StreamError.UNSUPPORTED)
                l.startsWith('#') -> Unit
                else -> {
                    if (segments.size >= MAX_SEGMENTS) return ParseResult.Err(StreamError.UNSUPPORTED)
                    val url = resolveUrl(base, l) ?: return ParseResult.Err(StreamError.UNSUPPORTED)
                    val seq = mediaSeq + segments.size.toLong()
                    val pr = pendingRange
                    pendingRange = null
                    val range = if (pr != null) {
                        val (len, off) = pr
                        when {
                            off != null -> off to len
                            lastRangeEnd != null && lastRangeEnd.first == url -> lastRangeEnd.second to len
                            else -> return ParseResult.Err(StreamError.UNSUPPORTED)
                        }
                    } else null
                    if (range != null) lastRangeEnd = url to (range.first + range.second)
                    val segKey = key?.let { k -> SegKey(k.uri, k.iv ?: ivFromSequence(seq)) }
                    segments.add(Segment(url, range, segKey, wholeFile = false))
                    duration += pendingDur
                    pendingDur = 0.0
                }
            }
        }
        if (segments.isEmpty()) return ParseResult.Err(StreamError.UNSUPPORTED)
        if (!endlist) return ParseResult.Err(StreamError.LIVE)
        val init = map?.let { m ->
            val seq = mapKeySeq ?: mediaSeq
            val segKey = m.key?.let { k -> SegKey(k.uri, k.iv ?: ivFromSequence(seq)) }
            Segment(m.uri, m.range, segKey, wholeFile = false)
        }
        val fmp4 = init != null || isFmp4Name(segments.first().url)
        return ParseResult.Ok(Doc.MediaDoc(MediaPlan(init, segments, duration, fmp4)))
    }
}
