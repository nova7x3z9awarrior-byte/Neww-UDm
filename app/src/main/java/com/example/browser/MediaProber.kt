package com.example.browser

import android.util.Log
import com.example.download.DownloadHelpers
import com.example.download.DownloadNetworkProber
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class MediaProbeResult(
    val finalUrl: String,
    val httpCode: Int = 0,
    val mimeType: String = "",
    val format: String = "",
    val category: MediaCategory = MediaCategory.OTHER,
    val contentLength: Long = -1L,
    val acceptRanges: Boolean = false,
    val suggestedFileName: String? = null,
    val isHls: Boolean = false,
    val isDash: Boolean = false,
    val isSegmentOnly: Boolean = false,
    val isHtmlOrError: Boolean = false,
    val textSnippet: String = "",
    val headersUsed: Map<String, String> = emptyMap()
) {
    val isPlayableMedia: Boolean
        get() = !isHtmlOrError && !isSegmentOnly && (
            isHls || isDash || category == MediaCategory.VIDEO || category == MediaCategory.AUDIO
            )
}

internal object MediaProber {
    private const val TAG = "MediaProber"
    private const val MAX_PROBE_BYTES = 8192

    suspend fun probeMedia(
        url: String,
        rawHeaders: Map<String, String>,
        clientProvider: () -> OkHttpClient,
        forceSignatureSniff: Boolean = false
    ): MediaProbeResult? = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext null
        }

        val probeClient = runCatching {
            clientProvider().newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }.getOrElse { return@withContext null }

        val headers = DownloadNetworkProber.sanitizeHeaders(rawHeaders)
        var headCode = 0
        var headFinalUrl = cleanUrl
        var headMime = ""
        var headLength = -1L
        var headRanges = false
        var headDispName: String? = null

        runCatching {
            val headReq = Request.Builder().url(cleanUrl).head().apply {
                headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            }.build()
            probeClient.newCall(headReq).execute().use { resp ->
                headCode = resp.code
                headFinalUrl = resp.request.url.toString()
                if (resp.isSuccessful) {
                    headMime = normalizeMime(resp.header("Content-Type"))
                    headLength = parseTotalBytes(resp)
                    headRanges = hasRangeSupport(resp)
                    headDispName = MediaMetadataResolver.parseContentDispositionFileName(
                        resp.header("Content-Disposition")
                    )
                }
            }
        }

        val lowerMime = headMime.lowercase(Locale.ROOT)
        val mimeLooksConclusiveVideoAudio =
            lowerMime.startsWith("video/") ||
                lowerMime.startsWith("audio/") ||
                lowerMime.contains("mpegurl") ||
                lowerMime.contains("dash+xml")

        val mimeNeedsSniff = forceSignatureSniff ||
            headCode == 0 ||
            headCode == 403 ||
            headCode == 405 ||
            headCode == 501 ||
            lowerMime.isBlank() ||
            lowerMime == "application/octet-stream" ||
            lowerMime == "binary/octet-stream" ||
            lowerMime == "application/download" ||
            lowerMime.startsWith("text/plain") ||
            lowerMime.startsWith("application/json") ||
            (!mimeLooksConclusiveVideoAudio && !lowerMime.startsWith("image/") && !lowerMime.contains("javascript") && !lowerMime.contains("css"))

        if (!mimeNeedsSniff && headCode in 200..299) {
            val mapped = mapMimeToMedia(headMime, headDispName ?: headFinalUrl)
            return@withContext MediaProbeResult(
                finalUrl = headFinalUrl,
                httpCode = headCode,
                mimeType = headMime,
                format = mapped.first,
                category = mapped.second,
                contentLength = headLength,
                acceptRanges = headRanges,
                suggestedFileName = headDispName,
                isHls = mapped.first == "HLS",
                isDash = mapped.first == "DASH",
                isHtmlOrError = lowerMime.contains("text/html"),
                headersUsed = headers
            )
        }

        // Bounded Range probe: request bytes 0..8191 and never read beyond MAX_PROBE_BYTES even if server sends 200 OK
        val sniffResult = runCatching {
            val getReq = Request.Builder().url(cleanUrl).get().apply {
                headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
                header("Range", "bytes=0-${MAX_PROBE_BYTES - 1}")
                header("Accept-Encoding", "identity")
            }.build()
            probeClient.newCall(getReq).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                if (!resp.isSuccessful && resp.code != 206) {
                    return@use MediaProbeResult(
                        finalUrl = finalUrl,
                        httpCode = resp.code,
                        mimeType = normalizeMime(resp.header("Content-Type")),
                        isHtmlOrError = resp.code >= 400,
                        headersUsed = headers
                    )
                }

                val respMime = normalizeMime(resp.header("Content-Type")).ifBlank { headMime }
                val totalLen = parseTotalBytes(resp).takeIf { it > 0L } ?: headLength
                val acceptRanges = resp.code == 206 || headRanges || hasRangeSupport(resp)
                val dispName = MediaMetadataResolver.parseContentDispositionFileName(resp.header("Content-Disposition"))
                    ?: headDispName

                val body = resp.body
                val bytes = if (body != null) readUpTo(body.byteStream(), MAX_PROBE_BYTES) else ByteArray(0)
                val signature = MediaMetadataResolver.inspectMediaSignature(bytes, bytes.size)

                val snippet = if (signature?.isHls == true || signature?.isDash == true) {
                    String(bytes, Charsets.UTF_8)
                } else ""

                if (signature != null) {
                    MediaProbeResult(
                        finalUrl = finalUrl,
                        httpCode = resp.code,
                        mimeType = signature.mimeType.ifBlank { respMime },
                        format = signature.format,
                        category = signature.category,
                        contentLength = totalLen,
                        acceptRanges = acceptRanges,
                        suggestedFileName = dispName,
                        isHls = signature.isHls,
                        isDash = signature.isDash,
                        isSegmentOnly = signature.isSegmentOnly,
                        isHtmlOrError = signature.isHtmlOrError,
                        textSnippet = snippet,
                        headersUsed = headers
                    )
                } else {
                    val mapped = mapMimeToMedia(respMime, dispName ?: finalUrl)
                    MediaProbeResult(
                        finalUrl = finalUrl,
                        httpCode = resp.code,
                        mimeType = respMime,
                        format = mapped.first,
                        category = mapped.second,
                        contentLength = totalLen,
                        acceptRanges = acceptRanges,
                        suggestedFileName = dispName,
                        isHls = mapped.first == "HLS",
                        isDash = mapped.first == "DASH",
                        isHtmlOrError = respMime.lowercase(Locale.ROOT).contains("text/html"),
                        headersUsed = headers
                    )
                }
            }
        }.onFailure { err ->
            Log.d(TAG, "Probe failed for ${MediaMetadataResolver.redactSensitiveUrl(cleanUrl)}: ${err.message}")
        }.getOrNull()

        sniffResult
    }

    private fun readUpTo(stream: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArray(maxBytes)
        var offset = 0
        try {
            while (offset < maxBytes) {
                val read = stream.read(out, offset, maxBytes - offset)
                if (read <= 0) break
                offset += read
            }
        } catch (_: Throwable) {
        }
        return if (offset == maxBytes) out else out.copyOf(offset)
    }

    private fun parseTotalBytes(resp: Response): Long {
        val cr = DownloadHelpers.parseContentRangeDetails(resp.header("Content-Range"))
        if (cr.total != null && cr.total > 0L) return cr.total
        if (resp.code != 206) {
            val cl = resp.header("Content-Length")?.trim()?.toLongOrNull()
            if (cl != null && cl > 0L) return cl
        }
        return -1L
    }

    private fun hasRangeSupport(resp: Response): Boolean {
        val accept = resp.header("Accept-Ranges").orEmpty().lowercase(Locale.ROOT)
        return resp.code == 206 || accept.contains("bytes")
    }

    private fun normalizeMime(raw: String?): String =
        raw?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()

    private fun mapMimeToMedia(mime: String, urlOrNameHint: String): Pair<String, MediaCategory> {
        val m = mime.lowercase(Locale.ROOT)
        val path = urlOrNameHint.lowercase(Locale.ROOT).substringBefore('?').substringBefore('#')
        return when {
            m.contains("mpegurl") || path.endsWith(".m3u8") -> "HLS" to MediaCategory.VIDEO
            m.contains("dash+xml") || path.endsWith(".mpd") -> "DASH" to MediaCategory.VIDEO
            m == "video/webm" -> "WEBM" to MediaCategory.VIDEO
            m == "video/x-matroska" -> "MKV" to MediaCategory.VIDEO
            m == "video/quicktime" -> "MOV" to MediaCategory.VIDEO
            m == "video/x-m4v" -> "M4V" to MediaCategory.VIDEO
            m.startsWith("video/") -> when {
                path.endsWith(".webm") -> "WEBM" to MediaCategory.VIDEO
                path.endsWith(".mkv") -> "MKV" to MediaCategory.VIDEO
                path.endsWith(".mov") -> "MOV" to MediaCategory.VIDEO
                path.endsWith(".m4v") -> "M4V" to MediaCategory.VIDEO
                else -> "MP4" to MediaCategory.VIDEO
            }
            m == "audio/mpeg" || path.endsWith(".mp3") -> "MP3" to MediaCategory.AUDIO
            m == "audio/aac" || m == "audio/x-aac" || path.endsWith(".aac") -> "AAC" to MediaCategory.AUDIO
            m == "audio/mp4" || path.endsWith(".m4a") -> "M4A" to MediaCategory.AUDIO
            m == "audio/opus" || path.endsWith(".opus") -> "OPUS" to MediaCategory.AUDIO
            m == "audio/ogg" || path.endsWith(".ogg") -> "OGG" to MediaCategory.AUDIO
            m == "audio/flac" || path.endsWith(".flac") -> "FLAC" to MediaCategory.AUDIO
            m == "audio/wav" || m == "audio/x-wav" || path.endsWith(".wav") -> "WAV" to MediaCategory.AUDIO
            m.startsWith("audio/") -> "AUDIO" to MediaCategory.AUDIO
            m.startsWith("image/") -> "IMAGE" to MediaCategory.IMAGE
            else -> "MEDIA" to MediaCategory.OTHER
        }
    }
}
