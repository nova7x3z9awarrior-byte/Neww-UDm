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
    fun sanitizeFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "download_${System.currentTimeMillis()}.bin" }

    fun cleanSmartFileName(raw: String): String {
        val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        val dot = decoded.lastIndexOf('.')
        val baseRaw = if (dot > 0) decoded.substring(0, dot) else decoded
        val extRaw = if (dot > 0) decoded.substring(dot) else ""
        val cleanedBase = baseRaw
            .replace('+', ' ')
            .replace(Regex("\\s{2,}"), " ")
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
            val keys = setOf("filename", "file", "name", "title", "dl", "response-content-disposition")
            for (pair in q.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val k = pair.substring(0, eq).lowercase()
                if (k !in keys) continue
                val rawVal = URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim()
                val dispMatch = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";]+)", RegexOption.IGNORE_CASE).find(rawVal)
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
            val decoded = runCatching { URLDecoder.decode(seg, "UTF-8") }.getOrDefault(seg)
            decoded.takeIf { it.isNotBlank() && it.contains('.') }
        }.getOrNull()

        val chosen = fromQuery ?: fromPath
        if (!chosen.isNullOrBlank() && !MediaExtractorEngine.isGenericOrRandomFileName(chosen)) {
            return if (isHls && (chosen.endsWith(".m3u8", true) || chosen.endsWith(".mpd", true))) {
                chosen.replace(Regex("\\.(m3u8|mpd)$", RegexOption.IGNORE_CASE), ".mp4")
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
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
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
        val match = Regex("^bytes\\s+(?:(\\d+)-(\\d+)|\\*)/(\\d+|\\*)$", RegexOption.IGNORE_CASE).find(header.trim())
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

    fun computeSha256(file: java.io.File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        java.io.FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
