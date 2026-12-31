/*
 * Ported 1:1 from Kaos599/Maglev (GPL-3.0)
 * Source: native/maglev-core/src/http_dl/content_disposition.rs
 */
package com.maglev.engine.httpdl

import java.nio.charset.StandardCharsets

/**
 * File names for URL downloads: a small RFC 6266 `Content-Disposition` reader, the URL path fallback and a
 * sanitiser that makes any name safe to create inside the download folder.
 *
 * Precedence: `filename*` > `filename` > last URL path segment > `download`.
 */
object MaglevContentDisposition {
    /** Longest file name we create, in bytes. Android file systems allow 255; `.part` and the sidecar suffix are added on top. */
    const val MAX_NAME_BYTES = 200
    const val FALLBACK_NAME = "download"

    /** Names Windows reserves. Android does not care, but the file is often copied to a PC. */
    private val RESERVED = hashSetOf(
        "con", "prn", "aux", "nul",
        "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
        "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    )

    /** Percent-decodes bytes. A bad escape is kept as is. */
    fun percentDecode(s: String): ByteArray {
        val b = s.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArray(b.size)
        var outLen = 0
        var i = 0
        while (i < b.size) {
            if (b[i] == '%'.code.toByte() && i + 2 < b.size) {
                val hi = hex(b[i + 1])
                val lo = hex(b[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out[outLen++] = (hi * 16 + lo).toByte()
                    i += 3
                    continue
                }
            }
            out[outLen++] = b[i]
            i++
        }
        return if (outLen == out.size) out else out.copyOf(outLen)
    }

    private fun hex(c: Byte): Int {
        val u = c.toInt() and 0xFF
        return when (u) {
            in '0'.code..'9'.code -> u - '0'.code
            in 'a'.code..'f'.code -> u - 'a'.code + 10
            in 'A'.code..'F'.code -> u - 'A'.code + 10
            else -> -1
        }
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? {
        val decoder = StandardCharsets.UTF_8.newDecoder()
        return try {
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /** Decodes an RFC 5987 value such as `UTF-8''na%C3%AFve.txt`. Only UTF-8 and ISO-8859-1 are understood. */
    private fun decodeExtValue(v: String): String? {
        val first = v.indexOf('\'')
        if (first < 0) return null
        val second = v.indexOf('\'', first + 1)
        if (second < 0) return null
        val charset = v.substring(0, first).trim().lowercase()
        val encoded = v.substring(second + 1)
        val bytes = percentDecode(encoded)
        return when (charset) {
            "utf-8", "utf8" -> decodeUtf8Strict(bytes)
            "iso-8859-1", "latin1" -> String(bytes, StandardCharsets.ISO_8859_1)
            else -> null
        }
    }

    /** Splits a header into `(name, value)` parameters. Handles quoted strings with `\` escapes and `;` inside quotes. */
    private fun params(header: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val len = header.length
        var i = 0
        // Skip the disposition type.
        while (i < len && header[i] != ';') i++
        while (i < len) {
            // At ';'
            i++
            while (i < len && (header[i] == ' ' || header[i] == '\t')) i++
            val nameStart = i
            while (i < len && header[i] != '=' && header[i] != ';') i++
            val name = header.substring(nameStart, i).trim().lowercase()
            if (i >= len || header[i] == ';') continue
            i++ // '='
            while (i < len && (header[i] == ' ' || header[i] == '\t')) i++
            val value = StringBuilder()
            if (i < len && header[i] == '"') {
                i++
                while (i < len && header[i] != '"') {
                    if (header[i] == '\\' && i + 1 < len) i++
                    value.append(header[i])
                    i++
                }
                i++ // closing quote
                while (i < len && header[i] != ';') i++
            } else {
                while (i < len && header[i] != ';') {
                    value.append(header[i])
                    i++
                }
            }
            out.add(name to value.toString().trim())
        }
        return out
    }

    /**
     * A plain `filename` value with its `%XX` escapes decoded once. A value with no valid escape (`100% done.mp4`) or one
     * that does not decode to UTF-8 is returned as it is. `+` is never a space here.
     */
    private fun decodePlainValue(v: String): String {
        if ('%' !in v) return v
        val bytes = percentDecode(v)
        val rawBytes = v.toByteArray(StandardCharsets.UTF_8)
        if (bytes.contentEquals(rawBytes)) return v
        return decodeUtf8Strict(bytes) ?: v
    }

    /** The raw file name from a `Content-Disposition` value (`filename*` wins over `filename`). Not sanitised. */
    fun parseFilename(header: String): String? {
        val ps = params(header)
        ps.firstOrNull { it.first == "filename*" }?.let { (_, v) ->
            val n = decodeExtValue(v)
            if (n != null && n.trim().isNotEmpty()) return n
        }
        ps.firstOrNull { it.first == "filename" }?.let { (_, v) ->
            if (v.trim().isNotEmpty()) return decodePlainValue(v)
        }
        return null
    }

    /** The last path segment of a URL, percent-decoded. Query and fragment are ignored. */
    fun filenameFromUrl(url: String): String? {
        val schemeIdx = url.indexOf("://")
        val afterScheme = if (schemeIdx >= 0) url.substring(schemeIdx + 3) else url
        val pathStart = afterScheme.indexOf('/')
        if (pathStart < 0) return null
        val rawPath = afterScheme.substring(pathStart)
        val qIdx = rawPath.indexOfAny(charArrayOf('?', '#'))
        val path = if (qIdx >= 0) rawPath.substring(0, qIdx) else rawPath
        val seg = path.split('/').lastOrNull { it.isNotEmpty() } ?: return null
        val decoded = decodeUtf8Strict(percentDecode(seg)) ?: return null
        return decoded.takeIf { it.trim().isNotEmpty() }
    }

    /**
     * Makes `raw` a safe single file name: no path parts, no control or reserved characters, no leading dots,
     * at most [MAX_NAME_BYTES] bytes with the extension kept. Never returns an empty string.
     */
    fun sanitizeFilename(raw: String): String {
        val lastSep = maxOf(raw.lastIndexOf('/'), raw.lastIndexOf('\\'))
        val last = if (lastSep >= 0) raw.substring(lastSep + 1) else raw
        val sb = StringBuilder(last.length)
        var i = 0
        while (i < last.length) {
            val cp = last.codePointAt(i)
            val charCount = Character.charCount(cp)
            val c = last[i]
            when {
                Character.isISOControl(cp) || cp == 0 ||
                    c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|' ->
                    sb.append('_')
                isInvisible(c) -> Unit
                else -> sb.appendCodePoint(cp)
            }
            i += charCount
        }
        var s = sb.toString().trim { it == ' ' || it == '.' }
        if (s.isEmpty()) return FALLBACK_NAME
        val stemLower = s.substringBefore('.').lowercase()
        if (stemLower in RESERVED) {
            s = "_$s"
        }
        return truncateKeepingExtension(s, MAX_NAME_BYTES)
    }

    /** Zero-width and bidi control characters hide the real extension of a file. */
    private fun isInvisible(c: Char): Boolean {
        val code = c.code
        return code in 0x200B..0x200F ||
            code in 0x202A..0x202E ||
            code in 0x2060..0x2064 ||
            code in 0x2066..0x2069 ||
            code == 0xFEFF
    }

    private fun truncateKeepingExtension(name: String, max: Int): String {
        val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
        if (nameBytes.size <= max) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && name.length - dot <= 16) name.substring(dot) else ""
        val stem = if (ext.isNotEmpty()) name.substring(0, dot) else name
        val room = (max - ext.toByteArray(StandardCharsets.UTF_8).size).coerceAtLeast(0)
        val out = StringBuilder()
        var used = 0
        var i = 0
        while (i < stem.length) {
            val cp = stem.codePointAt(i)
            val charCount = Character.charCount(cp)
            val chunk = stem.substring(i, i + charCount)
            val chunkLen = chunk.toByteArray(StandardCharsets.UTF_8).size
            if (used + chunkLen > room) break
            out.append(chunk)
            used += chunkLen
            i += charCount
        }
        return out.toString() + ext
    }

    /** Picks the name for a download. `finalUrl` is the URL after redirects. */
    fun chooseName(contentDisposition: String?, finalUrl: String): String {
        if (contentDisposition != null) {
            val n = parseFilename(contentDisposition)
            if (n != null) {
                val s = sanitizeFilename(n)
                if (s != FALLBACK_NAME || n.trim().equals(FALLBACK_NAME, ignoreCase = true)) {
                    return s
                }
            }
        }
        filenameFromUrl(finalUrl)?.let { return sanitizeFilename(it) }
        return FALLBACK_NAME
    }

    /**
     * True when `name` already ends in a short letters-and-digits extension (`a.mp4`, `Live at 3.30pm`). A leading dot
     * alone (`.hidden`) is not an extension.
     */
    fun hasExtension(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return false
        val e = name.substring(dot + 1)
        return e.length in 1..5 && e.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    }

    /** The extension for a `Content-Type`. The generic types (`application/octet-stream`, `text/plain`) say nothing. */
    fun extensionForContentType(contentType: String): String? {
        val ct = contentType.substringBefore(';').trim().lowercase()
        return when (ct) {
            "video/mp4", "video/x-m4v" -> "mp4"
            "video/mp2t", "video/mpeg2" -> "ts"
            "video/webm", "audio/webm" -> "webm"
            "video/x-matroska" -> "mkv"
            "video/quicktime" -> "mov"
            "video/x-flv" -> "flv"
            "video/3gpp" -> "3gp"
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/mp4", "audio/x-m4a", "audio/m4a" -> "m4a"
            "audio/aac", "audio/aacp" -> "aac"
            "audio/ogg", "application/ogg" -> "ogg"
            "audio/opus" -> "opus"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/avif" -> "avif"
            "application/pdf" -> "pdf"
            "application/zip" -> "zip"
            "application/vnd.android.package-archive" -> "apk"
            else -> null
        }
    }

    /** `name` with the extension of its `Content-Type` added when it has none. A name that has an extension is never changed. */
    fun withTypeExtension(name: String, contentType: String?): String {
        if (hasExtension(name)) return name
        val ext = contentType?.let { extensionForContentType(it) } ?: return name
        return "$name.$ext"
    }

    /**
     * The extension of a file, read from its first bytes (a few hundred are enough). `null` when the start is not a type
     * we know, so the name stays as it is.
     */
    fun sniffExtension(b: ByteArray): String? {
        fun starts(p: ByteArray): Boolean {
            if (b.size < p.size) return false
            for (i in p.indices) if (b[i] != p[i]) return false
            return true
        }
        fun within(n: Int, p: ByteArray): Boolean {
            val end = minOf(n, b.size)
            if (end < p.size) return false
            outer@ for (i in 0..(end - p.size)) {
                for (j in p.indices) if (b[i + j] != p[j]) continue@outer
                return true
            }
            return false
        }
        fun ascii(offset: Int, s: String): Boolean {
            if (offset + s.length > b.size) return false
            for (i in s.indices) if ((b[offset + i].toInt() and 0xFF) != s[i].code) return false
            return true
        }
        fun imageBrand(offset: Int): String? {
            return when {
                ascii(offset, "avif") || ascii(offset, "avis") -> "avif"
                ascii(offset, "heic") || ascii(offset, "heix") || ascii(offset, "heim") ||
                    ascii(offset, "heis") || ascii(offset, "hevc") || ascii(offset, "hevx") -> "heic"
                else -> null
            }
        }

        if (b.size >= 12 && ascii(4, "ftyp")) {
            val rawBoxEnd = ((b[0].toLong() and 0xFF) shl 24) or
                ((b[1].toLong() and 0xFF) shl 16) or
                ((b[2].toLong() and 0xFF) shl 8) or
                (b[3].toLong() and 0xFF)
            val boxEnd = rawBoxEnd.coerceIn(16L, maxOf(b.size.toLong(), 16L)).toInt()
            val compatLimit = minOf(boxEnd, b.size)
            fun compatible(): String? {
                var off = 16
                while (off + 4 <= compatLimit) {
                    imageBrand(off)?.let { return it }
                    off += 4
                }
                return null
            }
            return when {
                ascii(8, "qt  ") -> "mov"
                ascii(8, "M4A ") || ascii(8, "M4B ") || ascii(8, "M4P ") -> "m4a"
                ascii(8, "3gp") -> "3gp"
                ascii(8, "mif1") || ascii(8, "msf1") -> compatible() ?: "heif"
                ascii(8, "crx ") -> null // A camera raw file, not a video.
                else -> imageBrand(8) ?: "mp4"
            }
        }
        // MPEG-TS: a sync byte every 188 bytes.
        if (b.size > 188 && (b[0].toInt() and 0xFF) == 0x47 && (b[188].toInt() and 0xFF) == 0x47 &&
            (b.size <= 376 || (b[376].toInt() and 0xFF) == 0x47)
        ) {
            return "ts"
        }
        if (starts("ID3".toByteArray(StandardCharsets.US_ASCII))) return "mp3"
        if (b.size >= 2 && (b[0].toInt() and 0xFF) == 0xFF && ((b[1].toInt() and 0xE0) == 0xE0)) {
            val b1 = b[1].toInt() and 0xFF
            if (b1 == 0xF1 || b1 == 0xF9) return "aac"
            // Layer bits 00 are not MP3; version bits 01 are reserved.
            if (((b1 shr 1) and 3) != 0 && ((b1 shr 3) and 3) != 1) return "mp3"
        }
        if (starts(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()))) {
            return if (within(64, "webm".toByteArray(StandardCharsets.US_ASCII))) "webm" else "mkv"
        }
        if (starts("OggS".toByteArray(StandardCharsets.US_ASCII))) {
            return if (within(64, "OpusHead".toByteArray(StandardCharsets.US_ASCII))) "opus" else "ogg"
        }
        if (starts("fLaC".toByteArray(StandardCharsets.US_ASCII))) return "flac"
        if (b.size >= 12 && starts("RIFF".toByteArray(StandardCharsets.US_ASCII))) {
            when {
                ascii(8, "WAVE") -> return "wav"
                ascii(8, "WEBP") -> return "webp"
            }
        }
        if (starts(byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 0x01))) return "flv"
        if (starts(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))) return "jpg"
        if (starts(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()))) return "png"
        if (starts("GIF8".toByteArray(StandardCharsets.US_ASCII))) return "gif"
        if (starts("%PDF".toByteArray(StandardCharsets.US_ASCII))) return "pdf"
        if (starts(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4))) return "zip"
        if (starts("#EXTM3U".toByteArray(StandardCharsets.US_ASCII))) return "m3u8"
        return null
    }

    /** `name`, then `name (1).ext`, `name (2).ext` ... until `taken` says the name is free. */
    fun uniqueName(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.')
        val hasExt = dot > 0
        val stem = if (hasExt) name.substring(0, dot) else name
        val ext = if (hasExt) name.substring(dot) else ""
        for (n in 1 until 10_000) {
            val candidate = "$stem ($n)$ext"
            if (!taken(candidate)) return candidate
        }
        return "$stem (${System.nanoTime()})$ext"
    }
}
