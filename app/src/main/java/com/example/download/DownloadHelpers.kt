package com.example.download

import android.webkit.MimeTypeMap
import com.example.browser.MediaExtractorEngine
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

/**
 * Pure static helpers extracted from DownloadEngine for file naming, categorization,
 * MIME inference, folder normalization, and HTTP header serialization.
 */
object DownloadHelpers {
    private val SANITIZE_FILE_REGEX = Regex("[\\u0000-\\u001F\\u007F\\\\/:*?\"<>|]")
    private val RENAME_SUFFIX_REGEX = Regex("\\s*\\(\\d+\\)$")
    private val IPV4_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val MULTI_SPACE_REGEX = Regex("\\s{2,}")
    private val DISPOSITION_FILE_REGEX = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";]+)", RegexOption.IGNORE_CASE)
    private val PLAYLIST_EXT_REGEX = Regex("\\.(m3u8|mpd)$", RegexOption.IGNORE_CASE)
    private val CONTENT_RANGE_REGEX = Regex("^bytes\\s+(?:(\\d+)-(\\d+)|\\*)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)
    private val QUERY_FILE_KEYS = hashSetOf("filename", "file", "name", "title", "dl", "response-content-disposition")

    fun sanitizeFileName(name: String): String {
        val cleaned = name
            .replace(SANITIZE_FILE_REGEX, "_")
            .trim()
            .trimStart('.')
            .trimEnd('.', ' ')
        if (cleaned.isBlank() || cleaned == "." || cleaned == "..") {
            return "download_${System.currentTimeMillis()}.bin"
        }
        return trimFileNameToMaxBytes(cleaned, 240)
    }

    private fun trimFileNameToMaxBytes(name: String, maxBytes: Int): String {
        if (name.toByteArray(Charsets.UTF_8).size <= maxBytes) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && dot >= name.length - 12) name.substring(dot) else ""
        val base = if (ext.isNotEmpty()) name.substring(0, dot) else name
        val budget = (maxBytes - ext.toByteArray(Charsets.UTF_8).size).coerceAtLeast(16)
        val sb = StringBuilder()
        var used = 0
        for (ch in base) {
            val bytes = ch.toString().toByteArray(Charsets.UTF_8).size
            if (used + bytes > budget) break
            sb.append(ch)
            used += bytes
        }
        return sb.toString().trimEnd('.', ' ') + ext
    }

    fun suggestRenamedFileName(fileName: String, existingNamesLower: Set<String>): String {
        val safe = sanitizeFileName(fileName)
        if (safe.lowercase() !in existingNamesLower) return safe
        val dot = safe.lastIndexOf('.')
        val baseRaw = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        val base = baseRaw.replace(RENAME_SUFFIX_REGEX, "").ifBlank { baseRaw }
        var i = 1
        while (true) {
            val candidate = "$base ($i)$ext"
            if (candidate.lowercase() !in existingNamesLower) return candidate
            i++
        }
    }

    fun deriveOrigin(url: String): String? {
        if (url.isBlank()) return null
        return runCatching {
            val uri = URI(url.trim())
            val scheme = uri.scheme?.lowercase() ?: return@runCatching null
            if (scheme != "http" && scheme != "https") return@runCatching null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val portPart = if (uri.port > 0 &&
                !((scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80))
            ) ":${uri.port}" else ""
            "$scheme://$host$portPart"
        }.getOrNull()
    }

    fun isDisallowedPlaylistSubUrl(subUrl: String, manifestUrl: String): Boolean {
        return runCatching {
            val subUri = URI(subUrl.trim())
            val scheme = subUri.scheme?.lowercase() ?: return@runCatching true
            if (scheme != "http" && scheme != "https") return@runCatching true
            val subHost = subUri.host?.lowercase()?.trim('[', ']') ?: return@runCatching true
            val manifestHost = runCatching { URI(manifestUrl.trim()).host?.lowercase()?.trim('[', ']') }.getOrNull()
            // Allow same-host URLs (e.g., local test server / LAN media player explicitly opened by user)
            if (manifestHost != null && subHost == manifestHost) return@runCatching false
            isPrivateOrLoopbackHost(subHost)
        }.getOrDefault(true)
    }

    fun isPrivateOrLoopbackHost(host: String): Boolean {
        val h = host.trim().lowercase().trim('[', ']')
        if (h.isBlank() || h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local")) return true
        if (h == "::1" || h == "0:0:0:0:0:0:0:1" || h == "0.0.0.0") return true
        val ipv4 = IPV4_REGEX.matchEntire(h)
        if (ipv4 != null) {
            val a = ipv4.groupValues[1].toIntOrNull() ?: return true
            val b = ipv4.groupValues[2].toIntOrNull() ?: return true
            if (a == 127 || a == 10 || a == 0) return true
            if (a == 169 && b == 254) return true
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
        }
        return false
    }

    fun cleanSmartFileName(raw: String): String {
        val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        val dot = decoded.lastIndexOf('.')
        val baseRaw = if (dot > 0) decoded.substring(0, dot) else decoded
        val extRaw = if (dot > 0) decoded.substring(dot) else ""
        val cleanedBase = baseRaw
            .replace('+', ' ')
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .ifBlank { "download_${System.currentTimeMillis() % 10000}" }
        return sanitizeFileName("$cleanedBase$extRaw")
    }

    fun resolveCategoryForFile(fileName: String, isHls: Boolean = false): String {
        if (isHls) return "Video"
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4", "m4v", "mkv", "webm", "mov", "avi", "flv", "3gp", "wmv", "ts", "m2ts", "ogv", "mpeg", "mpg", "m3u8", "mpd" -> "Video"
            "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav", "wma" -> "Audio"
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "svg", "heic" -> "Images"
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "epub", "srt", "vtt" -> "Documents"
            "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> "Compressed"
            "apk", "xapk", "apkm", "aab" -> "Apps"
            else -> "Others"
        }
    }

    fun resolveCategorizedFolder(
        requestedFolder: String,
        fileName: String,
        isHls: Boolean = false
    ): String {
        val trimmed = normalizeDisplayFolder(requestedFolder)
        val category = resolveCategoryForFile(fileName, isHls)
        return if (
            trimmed.equals("Download/UDM", ignoreCase = true) ||
            trimmed.equals("UDM", ignoreCase = true) ||
            trimmed.isBlank()
        ) {
            "Download/UDM/$category"
        } else {
            trimmed
        }
    }

    fun normalizeDisplayFolder(raw: String): String {
        val cleaned = raw.trim()
            .removePrefix("/storage/emulated/0/")
            .removePrefix("SDCard/")
            .trim('/')
        return when {
            cleaned.isBlank() -> "Download/UDM"
            cleaned.equals("Download", ignoreCase = true) -> "Download/UDM"
            cleaned.startsWith("Download/", ignoreCase = true) -> "Download/" + cleaned.substringAfter('/')
            else -> "Download/UDM/$cleaned"
        }
    }

    fun toMediaStoreRelativeSubfolder(folder: String): String {
        val stripped = folder.trim()
            .removePrefix("/storage/emulated/0/")
            .removePrefix("SDCard/")
            .removePrefix("Download/")
            .removePrefix("Downloads/")
            .trim('/')
        return when {
            stripped.isBlank() -> "UDM"
            stripped.equals("UDM", ignoreCase = true) || stripped.startsWith("UDM/", ignoreCase = true) -> stripped
            else -> "UDM/$stripped"
        }
    }

    fun inferFileName(
        url: String,
        isHls: Boolean,
        pageUrl: String = "",
        titleHint: String = ""
    ): String {
        val fromQuery = runCatching {
            val q = URI(url).rawQuery ?: return@runCatching null
            for (pair in q.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val k = pair.substring(0, eq).lowercase()
                if (k !in QUERY_FILE_KEYS) continue
                val rawVal = com.example.browser.MediaMetadataResolver.percentDecodePathSegment(pair.substring(eq + 1)).trim()
                val dispMatch = DISPOSITION_FILE_REGEX.find(rawVal)
                val candidate = (dispMatch?.groupValues?.getOrNull(1) ?: rawVal)
                    .substringAfterLast('/')
                    .trim('"', '\'', ' ')
                if (candidate.isNotBlank() && candidate.contains('.')) {
                    return@runCatching candidate
                }
            }
            null
        }.getOrNull()

        val fromPath = runCatching {
            val seg = URI(url).path?.substringAfterLast('/') ?: ""
            val decoded = com.example.browser.MediaMetadataResolver.percentDecodePathSegment(seg)
            decoded.takeIf { it.isNotBlank() && it.contains('.') }
        }.getOrNull()

        val chosen = fromQuery ?: fromPath
        if (!chosen.isNullOrBlank() && !MediaExtractorEngine.isGenericOrRandomFileName(chosen)) {
            return if (isHls && (chosen.endsWith(".m3u8", true) || chosen.endsWith(".mpd", true))) {
                chosen.replace(PLAYLIST_EXT_REGEX, ".mp4")
            } else chosen
        }

        if (titleHint.isNotBlank() || pageUrl.isNotBlank() || !chosen.isNullOrBlank()) {
            val smart = MediaExtractorEngine.resolveSmartMediaFileName(
                mediaUrl = url,
                pageUrl = pageUrl,
                titleHint = titleHint,
                format = if (isHls) "HLS" else chosen?.substringAfterLast('.', "")?.uppercase().orEmpty()
            )
            if (!MediaExtractorEngine.isGenericOrRandomFileName(smart)) return smart
        }

        return if (isHls) "stream_${System.currentTimeMillis() % 100000}.mp4"
        else "download_${System.currentTimeMillis() % 100000}.bin"
    }

    fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }.getOrNull() ?: when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "ts", "m2ts" -> "video/mp2t"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "flv" -> "video/x-flv"
            "3gp" -> "video/3gpp"
            "wmv" -> "video/x-ms-wmv"
            "ogv" -> "video/ogg"
            "mpeg", "mpg" -> "video/mpeg"
            "mp3" -> "audio/mpeg"
            "aac" -> "audio/aac"
            "m4a" -> "audio/mp4"
            "flac" -> "audio/flac"
            "ac3" -> "audio/ac3"
            "eac3" -> "audio/eac3"
            "opus" -> "audio/opus"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }

    fun guessExtensionForMime(mimeType: String?): String? {
        val clean = mimeType?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        return when (clean) {
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            "video/x-matroska" -> "mkv"
            "video/quicktime" -> "mov"
            "video/mp2t" -> "ts"
            "video/x-flv" -> "flv"
            "video/x-msvideo" -> "avi"
            "video/3gpp" -> "3gp"
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/mp4", "audio/x-m4a" -> "m4a"
            "audio/aac" -> "aac"
            "audio/ogg", "application/ogg" -> "ogg"
            "audio/opus" -> "opus"
            "audio/wav", "audio/x-wav" -> "wav"
            "audio/flac" -> "flac"
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "application/pdf" -> "pdf"
            "application/zip", "application/x-zip-compressed" -> "zip"
            "application/vnd.android.package-archive" -> "apk"
            else -> runCatching { MimeTypeMap.getSingleton().getExtensionFromMimeType(clean) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() && it != "bin" && it != "html" && it != "htm" }
        }
    }

    fun isHtmlExpectedFileName(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext == "html" || ext == "htm" || ext == "xhtml" || ext == "mhtml"
    }

    fun isLikelyHtmlResponse(buf: ByteArray, length: Int): Boolean {
        if (length <= 0) return false
        var start = 0
        val limit = minOf(length, buf.size, 512)
        // Skip UTF-8 BOM and leading ASCII whitespace
        if (limit >= 3 && buf[0] == 0xEF.toByte() && buf[1] == 0xBB.toByte() && buf[2] == 0xBF.toByte()) {
            start = 3
        }
        while (start < limit && (buf[start] == ' '.code.toByte() || buf[start] == '\n'.code.toByte() ||
                buf[start] == '\r'.code.toByte() || buf[start] == '\t'.code.toByte())
        ) {
            start++
        }
        if (start >= limit) return false
        val head = String(buf, start, minOf(128, limit - start), Charsets.ISO_8859_1).lowercase()
        return head.startsWith("<!doctype html") ||
            head.startsWith("<html") ||
            head.startsWith("<head") ||
            head.startsWith("<!--") && head.contains("<html")
    }

    fun encodeHeaders(headers: Map<String, String>): String =
        JSONObject().apply { headers.forEach { (k, v) -> put(k, v) } }.toString()

    fun decodeHeaders(json: String): Map<String, String> = runCatching {
        val o = JSONObject(json)
        buildMap {
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                put(k, o.optString(k))
            }
        }
    }.getOrDefault(emptyMap())

    fun isDashUrl(url: String): Boolean =
        url.lowercase().substringBefore('?').substringBefore('#').endsWith(".mpd")

    fun isHlsOrDashUrl(url: String): Boolean {
        val lower = url.lowercase().substringBefore('?').substringBefore('#')
        return lower.endsWith(".m3u8") || lower.endsWith(".mpd")
    }

    fun isSupportedDownloadUrl(url: String): Boolean =
        FfmpegMediaEngine.isSupportedDownloadUrl(url)

    /**
     * Returns the strictest active speed limit (in bytes/sec) across global and per-item caps.
     * Returns 0L when both are unlimited.
     */
    fun effectiveSpeedLimitBytes(globalLimitBytesPerSec: Long, perItemLimitBytesPerSec: Long): Long {
        val g = globalLimitBytesPerSec.coerceAtLeast(0L)
        val p = perItemLimitBytesPerSec.coerceAtLeast(0L)
        return when {
            g > 0L && p > 0L -> minOf(g, p)
            g > 0L -> g
            p > 0L -> p
            else -> 0L
        }
    }

    fun formatSpeedCapLabel(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "Global"
        val mb = bytesPerSec / (1024.0 * 1024.0)
        return if (mb >= 1.0) {
            if (mb % 1.0 == 0.0) "${mb.toInt()} MB/s" else "%.1f MB/s".format(mb)
        } else {
            "${(bytesPerSec / 1024L).coerceAtLeast(1L)} KB/s"
        }
    }

    data class ContentRangeHeader(
        val start: Long?,
        val end: Long?,
        val total: Long?
    )

    // Parses Content-Range response headers:
    // - "bytes 1024-2047/4096" -> ContentRangeHeader(start=1024, end=2047, total=4096)
    // - "bytes */4096" -> ContentRangeHeader(start=null, end=null, total=4096)
    fun parseContentRangeDetails(header: String?): ContentRangeHeader {
        if (header.isNullOrBlank()) return ContentRangeHeader(null, null, null)
        val match = CONTENT_RANGE_REGEX.find(header.trim())
            ?: return ContentRangeHeader(null, null, null)
        val start = match.groupValues[1].takeIf { it.isNotBlank() }?.toLongOrNull()
        val end = match.groupValues[2].takeIf { it.isNotBlank() }?.toLongOrNull()
        val total = match.groupValues[3].takeIf { it.isNotBlank() && it != "*" }?.toLongOrNull()
        return ContentRangeHeader(start = start, end = end, total = total)
    }

    // Backward-compatible wrapper returning (start, total).
    fun parseContentRange(header: String?): Pair<Long?, Long?> {
        val details = parseContentRangeDetails(header)
        return details.start to details.total
    }

    fun isStrongEtag(etag: String?): Boolean {
        val trimmed = etag?.trim().orEmpty()
        return trimmed.isNotEmpty() && !trimmed.startsWith("W/", ignoreCase = true)
    }

    /**
     * Parses RFC 7231 Retry-After headers (either delta-seconds or HTTP-date).
     */
    fun parseRetryAfterMillis(
        header: String?,
        nowMs: Long = System.currentTimeMillis(),
        maxMs: Long = 30_000L
    ): Long? {
        val raw = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        raw.toLongOrNull()?.let { seconds ->
            return (seconds * 1000L).coerceIn(0L, maxMs)
        }
        return runCatching {
            val sdf = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
            val targetMs = sdf.parse(raw)?.time ?: return@runCatching null
            (targetMs - nowMs).coerceIn(0L, maxMs)
        }.getOrNull()
    }

    const val CLEARTEXT_BLOCKED_MESSAGE =
        "Blocked insecure HTTP link. Use an HTTPS link for this site."

    fun formatUserFacingError(
        rawMessage: String?,
        fallback: String = "Download failed"
    ): String {
        val raw = rawMessage.orEmpty().trim()
        return when {
            raw.contains("CLEARTEXT", ignoreCase = true) &&
                raw.contains("not permitted", ignoreCase = true) -> CLEARTEXT_BLOCKED_MESSAGE
            raw.contains("cleartext", ignoreCase = true) &&
                raw.contains("http", ignoreCase = true) -> CLEARTEXT_BLOCKED_MESSAGE
            raw.contains("ENOSPC", ignoreCase = true) ||
                raw.contains("No space left", ignoreCase = true) ||
                raw.contains("Not enough storage", ignoreCase = true) ->
                "Not enough storage space to continue download. Existing parts preserved."
            else -> raw.ifBlank { fallback }
        }
    }

    fun computeSha256(
        file: java.io.File,
        onProgress: ((readBytes: Long, totalBytes: Long) -> Unit)? = null
    ): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val total = file.length().coerceAtLeast(0L)
        val buf = ByteArray(512 * 1024)
        var readTotal = 0L
        var lastReported = 0L
        val step = (total / 100L).coerceIn(512L * 1024L, 4L * 1024L * 1024L)
        onProgress?.invoke(0L, total)
        java.io.FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                digest.update(buf, 0, read)
                readTotal += read
                if (onProgress != null && (readTotal - lastReported >= step || readTotal == total)) {
                    lastReported = readTotal
                    onProgress.invoke(readTotal, total)
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
