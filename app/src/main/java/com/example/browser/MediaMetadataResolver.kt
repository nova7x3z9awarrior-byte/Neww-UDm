package com.example.browser

import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

internal data class MagicMediaSignature(
    val format: String,
    val mimeType: String,
    val category: MediaCategory,
    val isHls: Boolean = false,
    val isDash: Boolean = false,
    val isSegmentOnly: Boolean = false,
    val isHtmlOrError: Boolean = false
)

internal object MediaMetadataResolver {

    private val VOLATILE_SIGNING_PARAMS = setOf(
        "token", "sig", "signature", "exp", "expires", "expire",
        "hdnts", "hdnea", "policy", "key-pair-id", "hmac", "auth", "authtoken",
        "x-amz-signature", "x-amz-credential", "x-amz-date", "x-amz-expires",
        "x-amz-security-token", "x-amz-algorithm", "x-amz-signedheaders",
        "x-goog-signature", "x-goog-credential", "x-goog-date", "x-goog-expires",
        "md5", "e", "s", "t", "ts", "timestamp", "hash", "nva", "nvb", "verify",
        "_", "cb", "cachebuster", "rnd", "rand", "nonce", "utm_source", "utm_medium",
        "utm_campaign", "utm_term", "utm_content", "fbclid", "gclid"
    )

    private val DISCRIMINATOR_QUERY_KEYS = setOf(
        "itag", "quality", "q", "res", "resolution", "height", "fmt", "format",
        "lang", "language", "audio", "track", "variant", "rendition", "bitrate",
        "id", "vid", "v", "stream", "file", "filename", "name", "type", "mime"
    )

    private val TRACKING_OR_AD_HOSTS_OR_PATH = listOf(
        "/pagead/", "/aclk", "doubleclick.", "googlesyndication.", "adservice.google",
        "imasdk.googleapis.", "/vast", "/vmap", "preroll", "midroll", "postroll",
        "/ad_break", "/adbreak", "/ads/", "/adserver", "/analytics", "/telemetry",
        "/beacon", "/pixel", "1x1.", "favicon.", "/ping?", "/collect?", "/tr?",
        "google-analytics", "googletagmanager", "facebook.com/tr", "scorecardresearch",
        "quantserve", "taboola", "outbrain", "moatads", "criteo"
    )

    private val THUMBNAIL_OR_SPRITE_HINTS = listOf(
        "storyboard", "sprite", "thumb", "thumbnail", "poster", "preview_img",
        "preview.jpg", "preview.webp", "tiles", "vtt_thumb", "mosaic"
    )

    private val STREAM_SEGMENT_EXTENSIONS = setOf(
        "ts", "m4s", "cmfv", "cmfa", "cmft", "styp", "init"
    )

    private val SITE_NAME_SEPARATORS = listOf(" | ", " - ", " — ", " – ", " :: ", " • ", " · ")

    private val GARBAGE_SITE_SUFFIX_REGEX = Regex(
        "(?i)\\s*(?:[-|—–•·:]\\s*)?(?:watch(?:\\s+online|\\s+free)?|stream(?:ing)?\\s+online|full\\s+(?:movie|episode|video)\\s+free|free\\s+download|hd\\s+online|official\\s+site|youtube|vimeo|dailymotion|twitch|bilibili|rumble|ok\\.ru|vk\\s+video|xvideos|pornhub|123movies|fmovies|soap2day|aniwave|hianime|crunchyroll)\\s*$"
    )

    private val LEADING_SITE_PREFIX_REGEX = Regex(
        "(?i)^(?:watch|stream|download)\\s+(?:free\\s+)?(?:online\\s+)?(?:hd\\s+)?[:\\-–—]?\\s*"
    )

    private val INVALID_FILENAME_CHARS_REGEX = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")
    private val HEX_OR_RANDOM_NAME_REGEX = Regex("^[a-f0-9_-]{8,}$", RegexOption.IGNORE_CASE)
    private val GENERIC_STREAM_STEMS = setOf(
        "video", "audio", "media", "stream", "playlist", "master", "index", "manifest",
        "chunklist", "source", "play", "player", "file", "download", "blob", "output",
        "segment", "clip", "track", "cdn", "watch", "get_file", "get_video", "unknown"
    )

    private val RESOLUTION_TOKEN_REGEX = Regex("\\b(2160p|1440p|1080p|720p|480p|360p|240p|4k|8k)\\b", RegexOption.IGNORE_CASE)
    private val EPISODE_TAG_REGEX = Regex("(?i)\\b(?:S\\d{1,2}E\\d{1,3}|E\\d{1,3}|Ep\\.?\\s*\\d{1,3}|Episode\\s*\\d{1,3}|Season\\s*\\d{1,2})\\b")
    private val REDUNDANT_CODEC_SPAM_REGEX = Regex("(?i)\\b(?:x264|x265|h264|h265|hevc|avc1|aac2\\.0|ddp5\\.1|web-dl|webrip|bluray|hdrip|yify|rarbg|etrg)\\b")
    private val RES_ONLY_P_REGEX = Regex("^\\d{3,4}p$", RegexOption.IGNORE_CASE)
    private val RES_FIND_P_REGEX = Regex("(?:^|[^0-9])(144|240|360|480|540|576|720|1080|1440|2160|4320)p(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE)
    private val RES_HEIGHT_ANY_REGEX = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE)
    private val RES_DIM_REGEX = Regex("(?:^|[^0-9])(\\d{3,4})x(\\d{3,4})(?:$|[^0-9])", RegexOption.IGNORE_CASE)
    private val AUDIO_KBPS_REGEX = Regex("(?:^|[^0-9])(64|96|112|128|160|192|224|256|320|448|512)\\s?(?:kbps|k\\b)", RegexOption.IGNORE_CASE)
    private val QUALITY_HINT_REGEX = Regex("(?:[?&_/.-](?:quality|q|res)=|[\\[_.-])(4k|8k|uhd|fhd|fullhd|qhd|2k|hd|sd|high|medium|med|low)(?:[\\]&_/.-]|$)", RegexOption.IGNORE_CASE)
    private val MEDIA_EXT_SUFFIX_REGEX = Regex("\\.(mp4|m4v|mov|mkv|webm|mp3|m4a|aac|ogg|opus|flac|wav|m3u8|mpd|ts|avi|flv)$", RegexOption.IGNORE_CASE)
    private val TITLE_SEPARATOR_SPLIT_REGEX = Regex("\\s+(?:[-|—–:]|\\|)\\s+")
    private val MULTI_SPACE_REGEX = Regex("\\s{2,}")
    private val MULTI_UNDERSCORE_SPACE_REGEX = Regex("[_\\s]{2,}")
    private val CONTENT_DISP_RFC5987_REGEX = Regex("filename\\*\\s*=\\s*(?:UTF-8|utf-8)''([^;]+)", RegexOption.IGNORE_CASE)
    private val CONTENT_DISP_PLAIN_REGEX = Regex("filename\\s*=\\s*\"([^\"]+)\"|filename\\s*=\\s*([^;\\s]+)", RegexOption.IGNORE_CASE)
    private val NUMBERED_TS_SEG_REGEX = Regex("[-_/]\\d{1,6}\\.ts$")
    private val DURATION_ONLY_REGEX = Regex("^\\d+s$", RegexOption.IGNORE_CASE)
    private val QUALITY_4K_TOKEN_REGEX = Regex("(?:^|[^a-z0-9])(2160p|4k|uhd)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE)
    private val QUALITY_8K_TOKEN_REGEX = Regex("(?:^|[^a-z0-9])(4320p|8k)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE)

    /**
     * Inspects up to first ~8KB of an HTTP response to determine true media type
     * independent of URL extension or misconfigured Content-Type headers.
     */
    fun inspectMediaSignature(bytes: ByteArray, length: Int = bytes.size): MagicMediaSignature? {
        val len = length.coerceAtMost(bytes.size)
        if (len <= 0) return null

        // Text manifests (HLS / DASH / HTML error detection)
        val textPrefixLen = len.coerceAtMost(2048)
        val textRaw = decodeAsciiSafe(bytes, textPrefixLen)
        val trimmedText = textRaw.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        val lowerText = trimmedText.lowercase(Locale.ROOT)

        if (lowerText.startsWith("<!doctype html") ||
            lowerText.startsWith("<html") ||
            lowerText.startsWith("<head") ||
            lowerText.startsWith("<body") ||
            lowerText.startsWith("<script")
        ) {
            return MagicMediaSignature(
                format = "HTML",
                mimeType = "text/html",
                category = MediaCategory.OTHER,
                isHtmlOrError = true
            )
        }

        if (trimmedText.startsWith("#EXTM3U")) {
            return MagicMediaSignature(
                format = "HLS",
                mimeType = "application/vnd.apple.mpegurl",
                category = MediaCategory.VIDEO,
                isHls = true
            )
        }

        if (lowerText.startsWith("<mpd") ||
            ((lowerText.startsWith("<?xml") || lowerText.startsWith("<")) && lowerText.contains("<mpd"))
        ) {
            return MagicMediaSignature(
                format = "DASH",
                mimeType = "application/dash+xml",
                category = MediaCategory.VIDEO,
                isDash = true
            )
        }

        // ISO Base Media File Format: ftyp / styp
        if (len >= 12) {
            val boxType = asciiAt(bytes, 4, 4)
            if (boxType == "ftyp") {
                val brand = asciiAt(bytes, 8, 4).lowercase(Locale.ROOT)
                val hasMoov = indexOfAscii(bytes, len, "moov") >= 0
                val hasMoof = indexOfAscii(bytes, len, "moof") >= 0
                val isSegmentOnly = (brand == "cmfv" || brand == "cmfa" || brand == "dash" || brand == "msdh") && !hasMoov && hasMoof
                return when (brand) {
                    "qt  " -> MagicMediaSignature("MOV", "video/quicktime", MediaCategory.VIDEO, isSegmentOnly = isSegmentOnly)
                    "m4a " -> MagicMediaSignature("M4A", "audio/mp4", MediaCategory.AUDIO, isSegmentOnly = isSegmentOnly)
                    "m4v " -> MagicMediaSignature("M4V", "video/x-m4v", MediaCategory.VIDEO, isSegmentOnly = isSegmentOnly)
                    "3gp4", "3gp5", "3gp6", "3g2a" -> MagicMediaSignature("3GP", "video/3gpp", MediaCategory.VIDEO)
                    else -> MagicMediaSignature("MP4", "video/mp4", MediaCategory.VIDEO, isSegmentOnly = isSegmentOnly)
                }
            }
            if (boxType == "styp" || boxType == "sidx" || boxType == "moof") {
                return MagicMediaSignature("M4S", "video/iso.segment", MediaCategory.VIDEO, isSegmentOnly = true)
            }
        }

        // EBML: WebM / Matroska MKV (1A 45 DF A3)
        if (len >= 4 &&
            (bytes[0].toInt() and 0xFF) == 0x1A &&
            (bytes[1].toInt() and 0xFF) == 0x45 &&
            (bytes[2].toInt() and 0xFF) == 0xDF &&
            (bytes[3].toInt() and 0xFF) == 0xA3
        ) {
            val scanLen = len.coerceAtMost(128)
            val isWebm = indexOfAscii(bytes, scanLen, "webm") >= 0
            val isMkv = indexOfAscii(bytes, scanLen, "matroska") >= 0
            return if (isWebm && !isMkv) {
                MagicMediaSignature("WEBM", "video/webm", MediaCategory.VIDEO)
            } else {
                MagicMediaSignature("MKV", "video/x-matroska", MediaCategory.VIDEO)
            }
        }

        // OGG / Opus (OggS)
        if (len >= 4 && asciiAt(bytes, 0, 4) == "OggS") {
            val scanLen = len.coerceAtMost(128)
            return when {
                indexOfAscii(bytes, scanLen, "OpusHead") >= 0 ->
                    MagicMediaSignature("OPUS", "audio/opus", MediaCategory.AUDIO)
                indexOfAscii(bytes, scanLen, "theora") >= 0 ->
                    MagicMediaSignature("OGV", "video/ogg", MediaCategory.VIDEO)
                else ->
                    MagicMediaSignature("OGG", "audio/ogg", MediaCategory.AUDIO)
            }
        }

        // FLAC (fLaC)
        if (len >= 4 && asciiAt(bytes, 0, 4) == "fLaC") {
            return MagicMediaSignature("FLAC", "audio/flac", MediaCategory.AUDIO)
        }

        // WAV / AVI (RIFF....WAVE / AVI )
        if (len >= 12 && asciiAt(bytes, 0, 4) == "RIFF") {
            val sub = asciiAt(bytes, 8, 4)
            if (sub == "WAVE") {
                return MagicMediaSignature("WAV", "audio/wav", MediaCategory.AUDIO)
            }
            if (sub == "AVI ") {
                return MagicMediaSignature("AVI", "video/x-msvideo", MediaCategory.VIDEO)
            }
            if (sub == "WEBP") {
                return MagicMediaSignature("WEBP", "image/webp", MediaCategory.IMAGE)
            }
        }

        // FLV
        if (len >= 3 && asciiAt(bytes, 0, 3) == "FLV") {
            return MagicMediaSignature("FLV", "video/x-flv", MediaCategory.VIDEO)
        }

        // MP3 with ID3v2 header
        if (len >= 3 && asciiAt(bytes, 0, 3) == "ID3") {
            return MagicMediaSignature("MP3", "audio/mpeg", MediaCategory.AUDIO)
        }

        // Raw MPEG-1/2 Audio Layer III or ADTS AAC sync header
        if (len >= 2 && (bytes[0].toInt() and 0xFF) == 0xFF) {
            val b1 = bytes[1].toInt() and 0xFF
            if ((b1 and 0xF6) == 0xF0 && len >= 7) {
                return MagicMediaSignature("AAC", "audio/aac", MediaCategory.AUDIO)
            }
            if ((b1 and 0xE6) == 0xE2 && len >= 4) {
                val b2 = bytes[2].toInt() and 0xFF
                val bitrateIdx = (b2 shr 4) and 0x0F
                val sampleIdx = (b2 shr 2) and 0x03
                if (bitrateIdx != 0x0F && bitrateIdx != 0x00 && sampleIdx != 0x03) {
                    return MagicMediaSignature("MP3", "audio/mpeg", MediaCategory.AUDIO)
                }
            }
        }

        // MPEG-TS sync bytes (0x47 every 188 bytes)
        if (len >= 189 && bytes[0] == 0x47.toByte() && bytes[188] == 0x47.toByte()) {
            return MagicMediaSignature("TS", "video/mp2t", MediaCategory.VIDEO, isSegmentOnly = true)
        }

        // PNG / JPEG / GIF checks so mislabeled thumbnails never classify as video
        if (len >= 8 &&
            (bytes[0].toInt() and 0xFF) == 0x89 && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) {
            return MagicMediaSignature("PNG", "image/png", MediaCategory.IMAGE)
        }
        if (len >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xFF &&
            (bytes[1].toInt() and 0xFF) == 0xD8 &&
            (bytes[2].toInt() and 0xFF) == 0xFF
        ) {
            return MagicMediaSignature("JPG", "image/jpeg", MediaCategory.IMAGE)
        }
        if (len >= 6 && (asciiAt(bytes, 0, 6) == "GIF87a" || asciiAt(bytes, 0, 6) == "GIF89a")) {
            return MagicMediaSignature("GIF", "image/gif", MediaCategory.IMAGE)
        }

        return null
    }

    /**
     * Canonicalizes a URL by preserving resource path and meaningful stream parameters
     * while removing volatile signing tokens, CDN expiry timestamps, and tracking noise.
     */
    fun canonicalizeMediaUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return ""
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: "https"
            val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: return@runCatching trimmed.substringBefore('#')
            val portSuffix = if (uri.port > 0 && !((scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80))) {
                ":${uri.port}"
            } else {
                ""
            }
            val path = uri.rawPath?.takeIf { it.isNotBlank() } ?: "/"
            val query = uri.rawQuery.orEmpty()
            if (query.isBlank()) {
                return@runCatching "$scheme://$host$portSuffix$path"
            }
            val kept = query.split('&')
                .mapNotNull { part ->
                    if (part.isBlank()) return@mapNotNull null
                    val key = part.substringBefore('=').lowercase(Locale.ROOT)
                    val value = part.substringAfter('=', "")
                    if (key in VOLATILE_SIGNING_PARAMS ||
                        key.startsWith("x-amz-") ||
                        key.startsWith("x-goog-") ||
                        key.startsWith("utm_")
                    ) {
                        return@mapNotNull null
                    }
                    // Strip pure base64/hex signed payloads > 48 chars unless they are known selectors
                    if (value.length > 48 && key !in DISCRIMINATOR_QUERY_KEYS && !key.contains("url")) {
                        return@mapNotNull null
                    }
                    "$key=$value"
                }
                .sorted()
            if (kept.isEmpty()) "$scheme://$host$portSuffix$path"
            else "$scheme://$host$portSuffix$path?${kept.joinToString("&")}"
        }.getOrDefault(trimmed.substringBefore('?').substringBefore('#'))
    }

    /**
     * Builds a composite deduplication key that merges identical signed/re-requested streams
     * while strictly keeping distinct resolutions, codecs, audio languages, and media items separate.
     */
    fun computeDuplicateKey(item: DetectedMediaItem): String {
        val baseUrl = item.canonicalKey.ifBlank { canonicalizeMediaUrl(item.url) }
        val resTag = item.resolution.trim().lowercase(Locale.ROOT)
        val langTag = item.language.trim().lowercase(Locale.ROOT)
        val codecTag = listOf(item.videoCodec, item.audioCodec)
            .filter { it.isNotBlank() }
            .joinToString("+")
            .lowercase(Locale.ROOT)
        val durationTag = if (item.durationSec > 0.0) item.durationSec.toLong().toString() else ""
        val variantTag = listOf(item.format.lowercase(Locale.ROOT), resTag, langTag, codecTag, durationTag)
            .joinToString("|")
        return "$baseUrl#$variantTag"
    }

    fun areDuplicates(a: DetectedMediaItem, b: DetectedMediaItem): Boolean {
        if (a.url == b.url) return true
        if (a.category != b.category) return false

        // Never merge distinct variants of resolution, bitrate (significant difference), language, codec, or duration
        if (a.resolution.isNotBlank() && b.resolution.isNotBlank() &&
            !a.resolution.equals(b.resolution, ignoreCase = true)
        ) {
            return false
        }
        if (a.language.isNotBlank() && b.language.isNotBlank() &&
            !a.language.equals(b.language, ignoreCase = true)
        ) {
            return false
        }
        if (a.bandwidth > 0L && b.bandwidth > 0L) {
            val ratio = maxOf(a.bandwidth, b.bandwidth).toDouble() / minOf(a.bandwidth, b.bandwidth).coerceAtLeast(1L)
            if (ratio > 1.2) return false
        }
        if (a.videoCodec.isNotBlank() && b.videoCodec.isNotBlank() &&
            !a.videoCodec.equals(b.videoCodec, ignoreCase = true)
        ) {
            return false
        }
        if (a.audioCodec.isNotBlank() && b.audioCodec.isNotBlank() &&
            !a.audioCodec.equals(b.audioCodec, ignoreCase = true)
        ) {
            return false
        }
        if (a.durationSec > 0.0 && b.durationSec > 0.0) {
            val minDur = minOf(a.durationSec, b.durationSec)
            val diffDur = kotlin.math.abs(a.durationSec - b.durationSec)
            if (diffDur > maxOf(2.0, minDur * 0.05)) {
                return false
            }
        }

        val canonA = a.canonicalKey.ifBlank { canonicalizeMediaUrl(a.url) }
        val canonB = b.canonicalKey.ifBlank { canonicalizeMediaUrl(b.url) }
        if (canonA.isNotBlank() && canonA == canonB) {
            // If both know their size and sizes differ significantly, treat as distinct media
            if (a.sizeBytes > 0L && b.sizeBytes > 0L) {
                val diff = kotlin.math.abs(a.sizeBytes - b.sizeBytes)
                if (diff > maxOf(4096L, minOf(a.sizeBytes, b.sizeBytes) / 20L)) {
                    return false
                }
            }
            return true
        }

        // Only merge across different CDN edge hosts when they belong to the same base domain
        // (e.g. cdn1.example.com vs cdn2.example.com), never across independent websites/hosts.
        val uriA = runCatching { URI(a.url) }.getOrNull()
        val uriB = runCatching { URI(b.url) }.getOrNull()
        if (uriA != null && uriB != null) {
            val hostA = uriA.host?.lowercase(Locale.ROOT).orEmpty()
            val hostB = uriB.host?.lowercase(Locale.ROOT).orEmpty()
            if (hostA.isBlank() || hostB.isBlank()) return false
            val baseA = extractRegistrableDomain(hostA)
            val baseB = extractRegistrableDomain(hostB)
            if (baseA.isBlank() || baseA != baseB) return false

            val pathA = percentDecodePathSegment(uriA.rawPath.orEmpty())
            val pathB = percentDecodePathSegment(uriB.rawPath.orEmpty())
            val lastSegA = pathA.substringAfterLast('/', "")
            val isNonGenericPath = lastSegA.isNotBlank() && !isGenericOrRandomFileName(lastSegA)
            val samePath = pathA.length > 12 && pathA == pathB && isNonGenericPath && a.format.equals(b.format, ignoreCase = true)
            val sameKnownSize = a.sizeBytes > 64_000L && a.sizeBytes == b.sizeBytes
            val pageMismatch = a.pageUrl.isNotBlank() && b.pageUrl.isNotBlank() &&
                MediaUrlUtils.normalizePageKey(a.pageUrl) != MediaUrlUtils.normalizePageKey(b.pageUrl)
            if (pageMismatch) return false
            val nameA = a.name.substringBeforeLast('.').trim()
            val nameB = b.name.substringBeforeLast('.').trim()
            val distinctRealNames = nameA.isNotBlank() && nameB.isNotBlank() &&
                !isGenericOrRandomFileName(a.name) && !isGenericOrRandomFileName(b.name) &&
                !nameA.equals(nameB, ignoreCase = true)
            if (distinctRealNames) return false
            if (samePath && sameKnownSize) return true
        }
        return false
    }

    private fun extractRegistrableDomain(host: String): String {
        val clean = host.trim().lowercase(Locale.ROOT).removePrefix("www.")
        val parts = clean.split('.').filter { it.isNotBlank() }
        if (parts.size <= 2) return clean
        val lastTwo = "${parts[parts.size - 2]}.${parts.last()}"
        val multiPartTlds = setOf("co.uk", "org.uk", "ac.uk", "com.au", "net.au", "co.in", "co.jp", "com.br")
        return if (lastTwo in multiPartTlds && parts.size >= 3) {
            "${parts[parts.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    /**
     * Resolves the cleanest media filename prioritizing actual media response/URL identity first,
     * then genuinely media-bound metadata, and only using webpage title as a safe last resort
     * (never allowing unrelated ad, article, or interstitial titles to override media names).
     */
    fun resolveSmartFileName(
        url: String,
        metadata: PageMediaMetadata,
        fallbackExt: String,
        resolution: String = "",
        language: String = ""
    ): String {
        val ext = fallbackExt.trim().trimStart('.').lowercase(Locale.ROOT).ifBlank { "mp4" }
        val rawUrlName = extractFileNameFromUrl(url)

        val candidates = listOf(
            metadata.responseDispositionName,
            rawUrlName.takeIf { !isGenericOrRandomFileName(it) }.orEmpty(),
            metadata.mediaSpecificTitle,
            metadata.manifestTitle,
            metadata.jsonLdTitle,
            metadata.playerConfigTitle,
            metadata.ogTitle,
            metadata.elementTitle,
            metadata.pageTitle.takeIf { !isLikelyUnrelatedAdOrArticleTitle(it) }.orEmpty()
        )

        var chosenStem = ""
        for (rawCandidate in candidates) {
            if (rawCandidate.isBlank() || isLikelyUnrelatedAdOrArticleTitle(rawCandidate)) continue
            val cleaned = cleanTitleToStem(rawCandidate)
            if (cleaned.isNotBlank() &&
                !isLikelyUnrelatedAdOrArticleTitle(cleaned) &&
                !isGenericOrRandomFileName("$cleaned.$ext")
            ) {
                chosenStem = cleaned
                break
            }
        }
        if (chosenStem.isBlank()) {
            chosenStem = "media_${shortStableHash(url)}"
        }

        // Preserve meaningful language or resolution labels cleanly if not already present in the stem
        val lowerStem = chosenStem.lowercase(Locale.ROOT)
        val suffixParts = mutableListOf<String>()
        if (language.isNotBlank() &&
            language.length in 2..12 &&
            !lowerStem.contains(language.lowercase(Locale.ROOT))
        ) {
            suffixParts.add(language.uppercase(Locale.ROOT))
        }
        val cleanRes = resolution.trim()
        if (cleanRes.matches(RES_ONLY_P_REGEX) &&
            !lowerStem.contains(cleanRes.lowercase(Locale.ROOT))
        ) {
            suffixParts.add(cleanRes.lowercase(Locale.ROOT))
        }

        val combined = if (suffixParts.isNotEmpty()) {
            "$chosenStem [${suffixParts.joinToString(" ")}]"
        } else {
            chosenStem
        }
        val bounded = combined.take(120).trim(' ', '.', '_', '-')
        return "$bounded.$ext"
    }

    /**
     * Strict RFC 3986 percent-decoding for URL path segments and RFC 5987 filenames.
     * Preserves literal '+' characters, decodes valid %XX UTF-8 sequences, and leaves
     * malformed '%' escapes untouched without throwing.
     */
    fun percentDecodePathSegment(raw: String): String {
        if (raw.isEmpty() || raw.indexOf('%') == -1) return raw
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        val len = raw.length
        while (i < len) {
            val ch = raw[i]
            if (ch == '%' && i + 2 < len) {
                val hi = hexDigitValue(raw[i + 1])
                val lo = hexDigitValue(raw[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val charStr = if (Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(raw[i + 1])) {
                val pair = raw.substring(i, i + 2)
                i += 2
                pair
            } else {
                i += 1
                ch.toString()
            }
            out.write(charStr.toByteArray(Charsets.UTF_8))
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun hexDigitValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private val UNRELATED_TITLE_REGEX = Regex(
        "\\b(sponsored|advertisement|advertorial|promoted|ad\\s+content|click\\s+here|buy\\s+now|limited\\s+time\\s+offer|you\\s+won'?t\\s+believe|i'?m\\s+not\\s+a\\s+robot|verify\\s+you\\s+are\\s+human|just\\s+a\\s+moment|attention\\s+required|access\\s+denied|generate\\s+link|please\\s+wait|redirecting|loading\\.{0,3}|cookie\\s+policy|privacy\\s+policy|terms\\s+of\\s+service|subscribe\\s+now|sign\\s+in|log\\s+in|404\\s+not\\s+found|error\\s+\\d{3}|checking\\s+your\\s+browser)\\b",
        RegexOption.IGNORE_CASE
    )
    private val BARE_DOMAIN_TITLE_REGEX = Regex("^(?:www\\.)?[a-z0-9-]+\\.(?:com|net|org|io|co|in|tv|me|xyz|info|site|online|app)$", RegexOption.IGNORE_CASE)

    fun isLikelyUnrelatedAdOrArticleTitle(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return true
        if (UNRELATED_TITLE_REGEX.containsMatchIn(trimmed)) return true
        if (BARE_DOMAIN_TITLE_REGEX.matches(trimmed)) return true
        return false
    }

    fun cleanTitleToStem(raw: String): String {
        if (raw.isBlank()) return ""
        var text = percentDecodePathSegment(raw).trim()
        // Drop known extensions if present at end
        text = text.replace(MEDIA_EXT_SUFFIX_REGEX, "")
        text = text.replace(LEADING_SITE_PREFIX_REGEX, "")
        text = text.replace(GARBAGE_SITE_SUFFIX_REGEX, "")

        // Split on site-name separators when trailing part looks like a site brand
        for (sep in SITE_NAME_SEPARATORS) {
            val idx = text.lastIndexOf(sep)
            if (idx > 6) {
                val tail = text.substring(idx + sep.length).trim()
                val head = text.substring(0, idx).trim()
                if (tail.length <= 28 && !EPISODE_TAG_REGEX.containsMatchIn(tail) && !RESOLUTION_TOKEN_REGEX.containsMatchIn(tail)) {
                    text = head
                }
            }
        }

        // Collapse duplicate repeated title fragments e.g. "My Movie - My Movie" (keep hyphenated words intact)
        val halfParts = text.split(TITLE_SEPARATOR_SPLIT_REGEX).filter { it.isNotBlank() }
        if (halfParts.size >= 2) {
            val deduped = mutableListOf<String>()
            val seenLower = HashSet<String>()
            for (part in halfParts) {
                val key = part.trim().lowercase(Locale.ROOT)
                if (seenLower.add(key)) deduped.add(part.trim())
            }
            text = deduped.joinToString(" - ")
        }

        // Remove redundant codec/rip spam when meaningful episode/title already exists
        val episodeMatch = EPISODE_TAG_REGEX.find(text)?.value
        val withoutSpam = text.replace(REDUNDANT_CODEC_SPAM_REGEX, " ").replace(MULTI_SPACE_REGEX, " ").trim()
        if (withoutSpam.length >= 6 || episodeMatch != null) {
            text = withoutSpam
        }

        text = text.replace(INVALID_FILENAME_CHARS_REGEX, " ")
            .replace(MULTI_UNDERSCORE_SPACE_REGEX, " ")
            .trim(' ', '.', '-', '_')

        return text
    }

    private val FULL_GENERIC_STEM_REGEX = Regex(
        "^(index|master|playlist|manifest|chunklist|prog_index|videoplayback|get_video|seg[-_a-z0-9]*|chunk[-_a-z0-9]*|media[-_0-9a-z]{0,8}|play[-_0-9a-z]{0,8}|vod[-_0-9a-z]{0,8}|enc[-_0-9a-z]{0,8}|out[-_0-9a-z]{0,8}|stream[-_a-z0-9]{0,8}|video[-_0-9]{0,6}|download[-_0-9]{0,6}|hls|dash|play|watch|clip|file|source|default|track|main|output|out|v\\d*|hd|sd|unknown|blob)$",
        RegexOption.IGNORE_CASE
    )
    private val FULL_QUALITY_SUFFIX_REGEX = Regex("[_.-](?:\\d{3,4}p|\\d{2,5}kbps|stream|high|medium|low|hd|sd)$", RegexOption.IGNORE_CASE)
    private val FULL_PURE_DIGITS_REGEX = Regex("^\\d{1,24}$")
    private val FULL_UUID_REGEX = Regex("^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$", RegexOption.IGNORE_CASE)

    fun isGenericOrRandomFileName(name: String): Boolean {
        val baseRaw = name.trim().substringAfterLast('/').substringBefore('?')
        if (baseRaw.isBlank()) return true
        val stemNoExt = baseRaw.substringBeforeLast('.').trim()
        val coreStem = stemNoExt.replace(FULL_QUALITY_SUFFIX_REGEX, "").trim('_', '-', '.', ' ')
        if (coreStem.isBlank() || coreStem.length <= 2) return true
        if (FULL_GENERIC_STEM_REGEX.matches(coreStem) || coreStem.lowercase(Locale.ROOT) in GENERIC_STREAM_STEMS) return true
        if (FULL_PURE_DIGITS_REGEX.matches(coreStem)) return true
        if (FULL_UUID_REGEX.matches(coreStem)) return true
        if (HEX_OR_RANDOM_NAME_REGEX.matches(coreStem) && coreStem.any { it.isDigit() }) return true
        if (coreStem.length >= 12 && !coreStem.contains(' ') && !coreStem.contains('.') && !coreStem.contains('-')) {
            val digitCount = coreStem.count { it.isDigit() }
            val hasUpperAndLower = coreStem.any { it.isUpperCase() } && coreStem.any { it.isLowerCase() }
            if ((hasUpperAndLower && digitCount >= 3 && !coreStem.contains('_')) || digitCount >= coreStem.length / 2) {
                return true
            }
        }
        return false
    }

    fun extractFileNameFromUrl(url: String): String {
        val clean = url.substringBefore('#').substringBefore('?')
        val lastSeg = clean.substringAfterLast('/', "")
        val decoded = percentDecodePathSegment(lastSeg)
        if (decoded.contains('.') && decoded.length in 4..140) {
            return decoded.replace(INVALID_FILENAME_CHARS_REGEX, "_")
        }
        val query = url.substringAfter('?', "").substringBefore('#')
        if (query.isNotBlank()) {
            for (pair in query.split('&')) {
                val k = pair.substringBefore('=').lowercase(Locale.ROOT)
                val v = pair.substringAfter('=', "")
                if (k in setOf("filename", "file", "name", "title", "dl", "response-content-disposition") && v.isNotBlank()) {
                    val dv = percentDecodePathSegment(v)
                    val inner = if (dv.contains("filename=", ignoreCase = true)) {
                        parseContentDispositionFileName(dv) ?: dv
                    } else dv
                    val sanitized = inner.replace(INVALID_FILENAME_CHARS_REGEX, "_").trim()
                    if (sanitized.isNotBlank()) return sanitized
                }
            }
        }
        return decoded.replace(INVALID_FILENAME_CHARS_REGEX, "_")
    }

    fun parseContentDispositionFileName(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val rfc5987 = CONTENT_DISP_RFC5987_REGEX
            .find(header)?.groupValues?.getOrNull(1)
        if (!rfc5987.isNullOrBlank()) {
            val decoded = percentDecodePathSegment(rfc5987.trim().trim('"', '\''))
                .replace(INVALID_FILENAME_CHARS_REGEX, "_")
                .trim()
            if (decoded.isNotBlank()) return decoded
        }
        val plain = CONTENT_DISP_PLAIN_REGEX.find(header)
        val raw = plain?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: plain?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }
        return raw?.trim('"', '\'')?.replace(INVALID_FILENAME_CHARS_REGEX, "_")?.trim()?.takeIf { it.isNotBlank() }
    }

    fun isLikelyAdOrTrackingOrThumbnail(url: String, mimeType: String = ""): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (lower.startsWith("data:") || lower.startsWith("blob:") || lower.startsWith("about:")) return true
        val lowerMime = mimeType.lowercase(Locale.ROOT)
        if (lowerMime.startsWith("image/") || lowerMime.contains("javascript") ||
            lowerMime.contains("text/css") || lowerMime.contains("font/")
        ) {
            return lowerMime.startsWith("image/") && THUMBNAIL_OR_SPRITE_HINTS.any { lower.contains(it) }
        }
        if (TRACKING_OR_AD_HOSTS_OR_PATH.any { lower.contains(it) }) return true
        val pathOnly = lower.substringBefore('?')
        if (THUMBNAIL_OR_SPRITE_HINTS.any { pathOnly.contains(it) } &&
            !lowerMime.startsWith("video/") && !lowerMime.startsWith("audio/")
        ) {
            return true
        }
        return false
    }

    fun isStreamSegmentUrl(url: String, mimeType: String = ""): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        val path = lower.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('/', "").substringAfterLast('.', "")
        if (ext in STREAM_SEGMENT_EXTENSIONS) {
            // Standalone large .ts files > 5 MB can be direct transport recordings, but small/numbered .ts/.m4s segments are chunks
            if (ext == "m4s" || ext == "cmfv" || ext == "cmfa" || ext == "cmft" || ext == "styp" || ext == "init") {
                return true
            }
            if (ext == "ts" && (path.contains("seg") || path.contains("chunk") || path.contains("frag") ||
                    NUMBERED_TS_SEG_REGEX.containsMatchIn(path))
            ) {
                return true
            }
        }
        if (path.contains("/seg-") || path.contains("/segment-") || path.contains("/chunk-") || path.contains("/frag-")) {
            return true
        }
        if (mimeType.equals("video/iso.segment", ignoreCase = true)) return true
        return false
    }

    fun scoreCandidate(
        url: String,
        category: MediaCategory,
        isHls: Boolean,
        isDash: Boolean,
        sizeBytes: Long,
        bandwidth: Long,
        resolution: String,
        mseCorrelated: Boolean,
        detectionSource: DetectionSource,
        mimeType: String,
        name: String
    ): Int {
        var score = 40
        if (isLikelyAdOrTrackingOrThumbnail(url, mimeType)) return 0
        if (isStreamSegmentUrl(url, mimeType)) return 5

        when (category) {
            MediaCategory.VIDEO -> score += 25
            MediaCategory.AUDIO -> score += 22 // Legitimate small audio files keep strong priority!
            MediaCategory.IMAGE -> score -= 20
            MediaCategory.OTHER -> score -= 5
        }
        if (isHls || isDash) score += 20
        if (mseCorrelated || detectionSource == DetectionSource.MEDIA_SOURCE_MSE) score += 16
        if (detectionSource == DetectionSource.MANIFEST_VARIANT || detectionSource == DetectionSource.RESPONSE_PROBE) score += 12
        if (detectionSource == DetectionSource.IFRAME_EMBED) score += 8
        if (mimeType.startsWith("video/") || mimeType.startsWith("audio/")) score += 10
        if (resolution.isNotBlank()) {
            val h = RES_HEIGHT_ANY_REGEX.find(resolution)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            score += when {
                h >= 2160 -> 14
                h >= 1080 -> 12
                h >= 720 -> 10
                h >= 480 -> 6
                h > 0 -> 3
                else -> 0
            }
        }
        if (bandwidth > 500_000L) score += 5
        if (sizeBytes >= 1_000_000L) score += 8
        else if (category == MediaCategory.AUDIO && sizeBytes > 4_096L) score += 6
        if (!isGenericOrRandomFileName(name)) score += 5
        return score.coerceIn(1, 100)
    }

    fun inferQualityFromHints(
        url: String,
        name: String,
        category: MediaCategory,
        format: String = ""
    ): String {
        val sources = sequenceOf(name, url)
        for (src in sources) {
            if (src.isBlank()) continue
            if (category == MediaCategory.AUDIO) {
                AUDIO_KBPS_REGEX.find(src)?.groupValues?.getOrNull(1)?.let { return "$it kbps" }
            }
            if (QUALITY_8K_TOKEN_REGEX.containsMatchIn(src)) return "8K"
            if (QUALITY_4K_TOKEN_REGEX.containsMatchIn(src)) return "4K"
            RES_FIND_P_REGEX.find(src)?.groupValues?.getOrNull(1)?.let { h ->
                return if (h == "2160") "4K" else if (h == "4320") "8K" else "${h}p"
            }
            RES_DIM_REGEX.find(src)?.let { m ->
                val w = m.groupValues[1].toIntOrNull() ?: 0
                val h = m.groupValues[2].toIntOrNull() ?: 0
                if (w >= 160 && h >= 120) {
                    return if (category == MediaCategory.IMAGE) "${w}x$h"
                    else if (h >= 4320) "8K"
                    else if (h >= 2160) "4K"
                    else "${h}p"
                }
            }
            QUALITY_HINT_REGEX.find(src)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)?.let { hint ->
                return when (hint) {
                    "8k" -> "8K"
                    "4k", "uhd" -> "4K"
                    "fhd", "fullhd" -> "1080p"
                    "qhd", "2k" -> "1440p"
                    "hd" -> "HD"
                    "sd" -> "SD"
                    "high" -> "HQ"
                    "medium", "med" -> "MQ"
                    "low" -> "LQ"
                    else -> ""
                }
            }
        }
        if (category == MediaCategory.AUDIO) {
            val fmt = format.uppercase(Locale.ROOT)
            if (fmt == "FLAC" || fmt == "WAV") return "Lossless"
        }
        return ""
    }

    fun resolveDisplayQualityLabel(item: DetectedMediaItem): String {
        if (item.isLive || item.resolution.equals("LIVE", ignoreCase = true)) return "LIVE"
        val rawRes = item.resolution.trim()
        if (rawRes.isNotBlank() && !DURATION_ONLY_REGEX.matches(rawRes)) {
            val h = RES_HEIGHT_ANY_REGEX.find(rawRes)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (h != null && h > 0) {
                return when {
                    h >= 4320 -> "8K"
                    h >= 2160 -> "4K"
                    else -> "${h}p"
                }
            }
            RES_DIM_REGEX.find(rawRes)?.let { m ->
                val w = m.groupValues[1].toIntOrNull() ?: 0
                val hh = m.groupValues[2].toIntOrNull() ?: 0
                if (w >= 160 && hh >= 120) {
                    return if (item.category == MediaCategory.IMAGE) "${w}x$hh"
                    else if (hh >= 4320) "8K"
                    else if (hh >= 2160) "4K"
                    else "${hh}p"
                }
            }
            return rawRes
        }
        val inferred = inferQualityFromHints(
            url = item.url,
            name = item.name,
            category = item.category,
            format = item.format
        )
        if (inferred.isNotBlank()) return inferred
        if (item.bandwidth > 0L) {
            return if (item.category == MediaCategory.AUDIO || item.bandwidth < 500_000L) {
                "${(item.bandwidth / 1000L).coerceAtLeast(1L)} kbps"
            } else {
                String.format(Locale.US, "%.1f Mbps", item.bandwidth / 1_000_000.0)
            }
        }
        if (item.isHls || item.isDash) return "Auto"
        return ""
    }

    fun redactSensitiveUrl(url: String): String {
        val qIdx = url.indexOf('?')
        if (qIdx == -1) return url
        return url.substring(0, qIdx) + "?<redacted>"
    }

    private fun shortStableHash(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }

    private fun decodeAsciiSafe(bytes: ByteArray, len: Int): String {
        val sb = StringBuilder(len)
        for (i in 0 until len) {
            val c = bytes[i].toInt() and 0xFF
            if (c == 0x09 || c == 0x0A || c == 0x0D || c in 0x20..0x7E) {
                sb.append(c.toChar())
            } else {
                sb.append(' ')
            }
        }
        return sb.toString()
    }

    private fun asciiAt(bytes: ByteArray, offset: Int, len: Int): String {
        if (offset + len > bytes.size) return ""
        val chars = CharArray(len) { (bytes[offset + it].toInt() and 0xFF).toChar() }
        return String(chars)
    }

    private fun indexOfAscii(bytes: ByteArray, limit: Int, needle: String): Int {
        if (needle.isEmpty() || limit < needle.length) return -1
        val maxStart = limit - needle.length
        outer@ for (i in 0..maxStart) {
            for (j in needle.indices) {
                if ((bytes[i + j].toInt() and 0xFF) != needle[j].code) continue@outer
            }
            return i
        }
        return -1
    }
}
