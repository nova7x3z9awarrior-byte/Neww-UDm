package com.example.browser

import java.net.URI
import java.util.Locale
import kotlin.math.abs

/**
 * Pure, stateless URL, header, title, filename, resolution, and sorting helpers
 * shared by [MediaExtractorEngine] and UI/download layers.
 */
internal object MediaUrlUtils {
    internal val ILLEGAL_FILENAME_CHARS_REGEX = Regex("[\\\\/:*?\"<>|]")
    private val DISPOSITION_PARAM_REGEX = Regex("filename\\*?=(?:UTF-8''|\"?)([^\";\\r\\n]+)", RegexOption.IGNORE_CASE)
    private val PLAYLIST_EXT_REGEX = Regex("\\.(m3u8|mpd)$", RegexOption.IGNORE_CASE)
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val MULTI_SPACE_REGEX = Regex("\\s{2,}")
    private val TITLE_SPLIT_REGEX = Regex("\\s+(?:-|—|\\||::|»)\\s+")
    private val SPAM_WORDS_REGEX = Regex("\\b(watch online|free streaming|online free|full movie download|stream hd)\\b", RegexOption.IGNORE_CASE)
    private val NON_ALNUM_TITLE_REGEX = Regex("[^a-zA-Z0-9._ -]")
    private val PAGE_EXT_REGEX = Regex("\\.(html?|php|aspx?|jsp)$", RegexOption.IGNORE_CASE)
    private val SEP_RUN_REGEX = Regex("[-_+]+")
    private val NON_ALNUM_SLUG_REGEX = Regex("[^a-zA-Z0-9. ]")
    private val RES_P_REGEX = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE)
    private val RES_DIM_REGEX = Regex("\\d{3,4}x(\\d{3,4})", RegexOption.IGNORE_CASE)
    private val QUERY_FILE_KEYS = hashSetOf("filename", "file", "name", "title", "dl", "response-content-disposition")

    private val UNSAFE_REPLAY_HEADERS = setOf(
        "host", "range", "if-range", "if-modified-since", "if-none-match",
        "accept-encoding", "content-length", "connection", "upgrade",
        "transfer-encoding", "keep-alive", "te", "trailer"
    )

    private val GENERIC_STEM_REGEX = Regex(
        "^(index|master|playlist|manifest|chunklist|prog_index|videoplayback|get_video|seg[-_a-z0-9]*|chunk[-_a-z0-9]*|media[-_0-9a-z]{0,8}|play[-_0-9a-z]{0,8}|vod[-_0-9a-z]{0,8}|enc[-_0-9a-z]{0,8}|out[-_0-9a-z]{0,8}|stream[-_a-z0-9]{0,8}|video[-_0-9]{0,6}|download[-_0-9]{0,6}|hls|dash|play|watch|clip|file|source|default|track|main|output|out|v\\d*|hd|sd)$",
        RegexOption.IGNORE_CASE
    )
    private val PURE_DIGITS_REGEX = Regex("^\\d{1,24}$")
    private val HEX_HASH_REGEX = Regex("^[a-f0-9]{8,}$", RegexOption.IGNORE_CASE)
    private val QUALITY_TAG_SUFFIX_REGEX = Regex("[_.-](?:\\d{3,4}p|\\d{2,5}kbps|stream|high|medium|low|hd|sd)$", RegexOption.IGNORE_CASE)
    private val QUALITY_DIR_SEGMENT_REGEX = Regex("^(\\d{3,4}p|4k|uhd|fhd|hd|sd|high|medium|low|\\d{2,5}k)$", RegexOption.IGNORE_CASE)
    private val GENERIC_URL_SEGMENTS = setOf(
        "watch", "video", "videos", "embed", "e", "v", "play", "player", "movie", "movies",
        "episode", "episodes", "stream", "view", "viewkey", "dl", "download", "index",
        "index.html", "index.php", "watch.php", "embed.html", "media", "hls", "dash"
    )
    private val GENERIC_PAGE_TITLES = setOf(
        "watch", "home", "index", "video", "video player", "player", "embed", "embed player",
        "stream", "streaming", "404", "loading", "untitled", "error"
    )

    fun normalizeFrameKey(url: String): String {
        val clean = url.trim().substringBefore('#')
        if (clean.isBlank() || (!clean.startsWith("http://", true) && !clean.startsWith("https://", true))) {
            return ""
        }
        return runCatching {
            val uri = URI(clean)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: ""
            val host = uri.host?.lowercase(Locale.ROOT) ?: ""
            val path = (uri.path ?: "").trimEnd('/')
            "$scheme://$host$path"
        }.getOrDefault(clean.substringBefore('?').lowercase(Locale.ROOT))
    }

    fun isSameFrameOrigin(frameKey: String, candidateKeys: Set<String>): Boolean {
        val host = runCatching { URI(frameKey).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
        if (host.isBlank()) return false
        return candidateKeys.any { cand ->
            runCatching { URI(cand).host?.lowercase(Locale.ROOT) == host }.getOrDefault(false)
        }
    }

    fun sanitizeReplayHeaders(raw: Map<String, String>): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        return buildMap {
            raw.forEach { (k, v) ->
                val lower = k.trim().lowercase(Locale.ROOT)
                if (v.isNotBlank() && lower !in UNSAFE_REPLAY_HEADERS && !lower.startsWith("sec-fetch-")) {
                    put(k.trim(), v.trim())
                }
            }
        }
    }

    fun mediaFamilyKey(url: String): String {
        return runCatching {
            val uri = URI(url)
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            val rawPath = (uri.path ?: "").trimEnd('/')
            val lowerPath = rawPath.lowercase(Locale.ROOT)
            val isPlaylist = lowerPath.endsWith(".m3u8") || lowerPath.endsWith(".mpd") ||
                url.lowercase(Locale.ROOT).contains(".m3u8?") || url.lowercase(Locale.ROOT).contains(".mpd?")
            val segments = rawPath.split('/').filter { it.isNotBlank() }
            if (segments.isEmpty()) return@runCatching host
            if (isPlaylist) {
                val dirSegments = segments.dropLast(1).filterNot { QUALITY_DIR_SEGMENT_REGEX.matches(it) }
                val leafStem = segments.last().substringBeforeLast('.').replace(QUALITY_TAG_SUFFIX_REGEX, "").lowercase(Locale.ROOT)
                val isGenericLeaf = GENERIC_STEM_REGEX.matches(leafStem) || leafStem.isBlank()
                val suffix = if (isGenericLeaf) "" else "/$leafStem"
                "$host/${dirSegments.joinToString("/")}$suffix".lowercase(Locale.ROOT)
            } else {
                val dirSegments = segments.dropLast(1).filterNot { QUALITY_DIR_SEGMENT_REGEX.matches(it) }
                val stem = segments.last().substringBeforeLast('.').replace(QUALITY_TAG_SUFFIX_REGEX, "").lowercase(Locale.ROOT)
                "$host/${dirSegments.joinToString("/")}/$stem".lowercase(Locale.ROOT)
            }
        }.getOrDefault(url.substringBefore('?').lowercase(Locale.ROOT))
    }

    fun cleanPageTitle(rawTitle: String): String {
        val trimmed = rawTitle.replace(WHITESPACE_REGEX, " ").trim()
        if (trimmed.isBlank() || trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return ""
        val primary = trimmed
            .split(TITLE_SPLIT_REGEX)
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?: trimmed
        val cleaned = primary
            .replace(SPAM_WORDS_REGEX, "")
            .replace(NON_ALNUM_TITLE_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim(' ', '-', '_', '.')
        if (cleaned.length < 3) return ""
        if (cleaned.lowercase(Locale.ROOT) in GENERIC_PAGE_TITLES) return ""
        if (MediaMetadataResolver.isLikelyUnrelatedAdOrArticleTitle(cleaned)) return ""
        return cleaned.take(56)
    }

    fun extractReadableTitleFromUrl(pageUrl: String): String {
        if (pageUrl.isBlank()) return ""
        val path = runCatching { URI(pageUrl).path }.getOrNull() ?: return ""
        val segments = path.split('/').filter { it.isNotBlank() }
        for (seg in segments.asReversed()) {
            val decoded = MediaMetadataResolver.percentDecodePathSegment(seg)
            val noExt = decoded.replace(PAGE_EXT_REGEX, "").trim()
            val lower = noExt.lowercase(Locale.ROOT)
            if (lower.isBlank() || lower in GENERIC_URL_SEGMENTS || lower.length <= 2) continue
            if (PURE_DIGITS_REGEX.matches(lower) || HEX_HASH_REGEX.matches(lower)) continue
            val words = noExt
                .replace(SEP_RUN_REGEX, " ")
                .replace(NON_ALNUM_SLUG_REGEX, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
            if (words.length >= 3 && words.any { it.isLetter() } && !MediaMetadataResolver.isGenericOrRandomFileName(words)) {
                return words.split(' ')
                    .filter { it.isNotBlank() }
                    .joinToString(" ") { w ->
                        w.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                    }
                    .take(56)
            }
        }
        return ""
    }

    fun resolveSmartMediaFileName(
        mediaUrl: String,
        pageUrl: String,
        titleHint: String,
        format: String,
        quality: String = "",
        dispositionName: String? = null
    ): String {
        val ext = when (format.uppercase(Locale.ROOT)) {
            "HLS", "DASH" -> "mp4"
            else -> format.substringBefore(' ').lowercase(Locale.ROOT).ifBlank { "mp4" }
        }
        val cleanQuality = quality.trim().takeIf {
            it.isNotBlank() && !it.equals("Stream", ignoreCase = true)
        }.orEmpty()

        fun withQualityAndSanitize(candidate: String, forceMp4ForPlaylist: Boolean): String {
            val safe = candidate.replace(ILLEGAL_FILENAME_CHARS_REGEX, "_").trim()
            val normalized = if (forceMp4ForPlaylist && (safe.endsWith(".m3u8", true) || safe.endsWith(".mpd", true))) {
                safe.replace(PLAYLIST_EXT_REGEX, ".$ext")
            } else safe
            val stem = normalized.substringBeforeLast('.', normalized)
            val finalExt = if (normalized.contains('.')) normalized.substringAfterLast('.') else ext
            val withQual = if (cleanQuality.isNotBlank() && !stem.contains(cleanQuality, ignoreCase = true)) {
                "${stem}_$cleanQuality"
            } else stem
            return "${withQual.take(76)}.$finalExt"
        }

        if (!dispositionName.isNullOrBlank() && !MediaMetadataResolver.isGenericOrRandomFileName(dispositionName)) {
            return withQualityAndSanitize(dispositionName, format == "HLS" || format == "DASH")
        }

        val fromQuery = runCatching {
            val q = URI(mediaUrl).rawQuery ?: return@runCatching null
            for (pair in q.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                if (pair.substring(0, eq).lowercase(Locale.ROOT) !in QUERY_FILE_KEYS) continue
                val rawVal = MediaMetadataResolver.percentDecodePathSegment(pair.substring(eq + 1)).trim()
                val dispMatch = DISPOSITION_PARAM_REGEX.find(rawVal)
                val cand = (dispMatch?.groupValues?.getOrNull(1) ?: rawVal).substringAfterLast('/').trim('"', '\'', ' ')
                if (cand.isNotBlank() && cand.contains('.')) return@runCatching cand
            }
            null
        }.getOrNull()

        val fromPath = runCatching {
            val rawSeg = URI(mediaUrl).path?.substringAfterLast('/') ?: ""
            val decoded = MediaMetadataResolver.percentDecodePathSegment(rawSeg)
            decoded.takeIf { it.isNotBlank() && it.contains('.') }
        }.getOrNull()

        val urlFile = fromQuery ?: fromPath
        if (!urlFile.isNullOrBlank() && !MediaMetadataResolver.isGenericOrRandomFileName(urlFile)) {
            return withQualityAndSanitize(urlFile, format == "HLS" || format == "DASH")
        }

        val fromPageSlug = extractReadableTitleFromUrl(pageUrl)
        val fromTitle = cleanPageTitle(titleHint).takeUnless {
            MediaMetadataResolver.isLikelyUnrelatedAdOrArticleTitle(it)
        }.orEmpty()
        val chosenBase = when {
            fromTitle.isNotBlank() -> fromTitle
            fromPageSlug.isNotBlank() -> fromPageSlug
            else -> "video_${abs(mediaUrl.hashCode()) % 100000}"
        }
        val withQual = if (cleanQuality.isNotBlank() && !chosenBase.contains(cleanQuality, ignoreCase = true)) {
            "${chosenBase}_$cleanQuality"
        } else chosenBase
        return "${withQual.replace(ILLEGAL_FILENAME_CHARS_REGEX, "_").trim().take(76)}.$ext"
    }

    fun parseResolutionScore(item: DetectedMediaItem): Int {
        val fromRes = RES_P_REGEX
            .find(item.resolution)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (fromRes != null) return fromRes
        val fromDim = RES_DIM_REGEX
            .find(item.resolution)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (fromDim != null) return fromDim
        val fromName = RES_P_REGEX
            .find(item.name)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return fromName ?: 0
    }

    fun normalizePageKey(url: String): String {
        val clean = url.trim().substringBefore('#')
        if (clean.isBlank() || (!clean.startsWith("http://", true) && !clean.startsWith("https://", true))) {
            return ""
        }
        return runCatching {
            val uri = URI(clean)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: ""
            val host = uri.host?.lowercase(Locale.ROOT) ?: ""
            val path = (uri.path ?: "").let { if (it == "/") "" else it }
            val query = uri.rawQuery?.let { "?$it" } ?: ""
            "$scheme://$host$path$query"
        }.getOrDefault(clean)
    }

    fun sortDetectedMedia(items: List<DetectedMediaItem>): List<DetectedMediaItem> {
        return items.sortedWith { a, b ->
            if (a.isActiveStream != b.isActiveStream) {
                return@sortedWith if (a.isActiveStream) -1 else 1
            }
            val aSize = a.sizeBytes
            val bSize = b.sizeBytes
            val aRes = parseResolutionScore(a)
            val bRes = parseResolutionScore(b)

            if (aSize > 0L && bSize > 0L) {
                val cmpSize = bSize.compareTo(aSize)
                if (cmpSize != 0) return@sortedWith cmpSize
            }
            if (aRes != bRes) {
                return@sortedWith bRes.compareTo(aRes)
            }
            if (a.bandwidth != b.bandwidth) {
                return@sortedWith b.bandwidth.compareTo(a.bandwidth)
            }
            if (a.confidenceScore != b.confidenceScore) {
                return@sortedWith b.confidenceScore.compareTo(a.confidenceScore)
            }
            val cmpKnown = bSize.compareTo(aSize)
            if (cmpKnown != 0) return@sortedWith cmpKnown
            b.detectedAt.compareTo(a.detectedAt)
        }
    }

    fun resolveUrl(baseUrl: String, relative: String): String? = runCatching {
        URI(baseUrl).resolve(relative).toString()
    }.getOrNull()
}
