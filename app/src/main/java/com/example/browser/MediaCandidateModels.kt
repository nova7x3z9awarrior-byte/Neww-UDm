package com.example.browser

enum class MediaCategory(val label: String) {
    VIDEO("Video"),
    IMAGE("Image"),
    AUDIO("Audio"),
    OTHER("Other")
}

enum class DetectionSource {
    NETWORK_INTERCEPT,
    FETCH_XHR_HOOK,
    MEDIA_SOURCE_MSE,
    DOM_MEDIA,
    IFRAME_EMBED,
    MANIFEST_VARIANT,
    RESPONSE_PROBE,
    RESOURCE_TIMING
}

data class SubtitleTrack(
    val url: String,
    val label: String,
    val language: String = "en",
    val mimeType: String = "text/vtt"
)

data class ManifestSummary(
    val isLive: Boolean = false,
    val variantsCount: Int = 0,
    val audioTracksCount: Int = 0,
    val subtitleTracksCount: Int = 0,
    val encryptionMethod: String = "",
    val isDrmProtected: Boolean = false,
    val manifestTitle: String = ""
)

data class PageMediaMetadata(
    val mediaSpecificTitle: String = "",
    val jsonLdTitle: String = "",
    val ogTitle: String = "",
    val playerConfigTitle: String = "",
    val manifestTitle: String = "",
    val responseDispositionName: String = "",
    val elementTitle: String = "",
    val pageTitle: String = "",
    val durationSec: Double = 0.0,
    val playerType: String = "",
    val frameUrl: String = ""
)

data class DetectedMediaItem(
    val id: String,
    val name: String,
    val url: String,
    val pageUrl: String,
    val category: MediaCategory,
    val format: String,
    val resolution: String = "",
    val bandwidth: Long = 0L,
    val sizeBytes: Long = -1L,
    val headers: Map<String, String> = emptyMap(),
    val isHls: Boolean = false,
    val isDash: Boolean = false,
    val subtitles: List<SubtitleTrack> = emptyList(),
    val detectedAt: Long = System.currentTimeMillis(),
    val isActiveStream: Boolean = false,
    val familyKey: String = "",
    val frameUrl: String = "",
    val mimeType: String = "",
    val videoCodec: String = "",
    val audioCodec: String = "",
    val durationSec: Double = 0.0,
    val referer: String = "",
    val userAgent: String = "",
    val playerType: String = "",
    val detectionSource: DetectionSource = DetectionSource.NETWORK_INTERCEPT,
    val confidenceScore: Int = 50,
    val canonicalKey: String = "",
    val language: String = "",
    val hasSeparateAudio: Boolean = false,
    val audioTracks: List<String> = emptyList(),
    val isLive: Boolean = false,
    val variantsCount: Int = 0,
    val mseCorrelated: Boolean = false,
    val tabId: String = ""
)
