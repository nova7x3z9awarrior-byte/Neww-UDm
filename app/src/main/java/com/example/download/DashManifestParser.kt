package com.example.download

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.URI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Pure-Kotlin MPEG-DASH MPD parser using Android's built-in XmlPullParser (zero extra dependencies).
 *
 * Supports:
 * - Static (VOD) and dynamic (live) MPD manifests
 * - Multi-level BaseURL inheritance
 * - SegmentTemplate + SegmentTimeline (including r="-1" repeats)
 * - SegmentTemplate with $Number$, $Time$, $RepresentationID$, $Bandwidth$, printf zero-padding
 * - SegmentList (Initialization + SegmentURL media/mediaRange)
 * - SegmentBase (single-file byte-range MP4/WebM representations)
 * - Separate video and audio AdaptationSets / Representations with language & quality selection
 * - ContentProtection DRM detection (reports honestly instead of writing unreadable encrypted bytes)
 */
object DashManifestParser {

    data class DashSegment(
        val index: Long,
        val url: String,
        val byteRangeHeader: String? = null,
        val durationSec: Double = 0.0
    )

    data class DashRepresentation(
        val id: String,
        val contentType: String, // "video" or "audio"
        val mimeType: String,
        val codecs: String,
        val width: Int,
        val height: Int,
        val bandwidth: Long,
        val language: String,
        val isDrmProtected: Boolean,
        val initUrl: String?,
        val initRangeHeader: String?,
        val segments: List<DashSegment>
    )

    data class ParsedMpd(
        val isLive: Boolean,
        val durationSec: Double,
        val minUpdatePeriodSec: Double,
        val timeShiftBufferDepthSec: Double,
        val videoRepresentations: List<DashRepresentation>,
        val audioRepresentations: List<DashRepresentation>,
        val title: String = "",
        val locationUrl: String = "",
        val drmSchemes: List<String> = emptyList()
    ) {
        val isDynamic: Boolean get() = isLive
        val durationSeconds: Double get() = durationSec
        val videoReps: List<DashRepresentation> get() = videoRepresentations
        val audioReps: List<DashRepresentation> get() = audioRepresentations

        val estimatedTotalBytes: Long
            get() {
                if (isLive || durationSec <= 0.0) return -1L
                val vBw = videoRepresentations.maxOfOrNull { it.bandwidth } ?: 0L
                val aBw = audioRepresentations.maxOfOrNull { it.bandwidth } ?: 0L
                val totalBw = vBw + aBw
                if (totalBw <= 0L) return -1L
                return (durationSec * (totalBw / 8.0)).toLong().coerceAtLeast(1024L)
            }
    }

    private data class ParsedPeriod(
        val durationSec: Double,
        val videoReps: List<DashRepresentation>,
        val audioReps: List<DashRepresentation>
    )

    private data class TimelineEntry(val startTime: Long?, val duration: Long, val repeat: Int)

    private data class SegmentTemplateSpec(
        val timescale: Long = 1L,
        val duration: Long = 0L,
        val startNumber: Long = 1L,
        val presentationTimeOffset: Long = 0L,
        val initialization: String? = null,
        val media: String? = null,
        val timeline: List<TimelineEntry> = emptyList()
    )

    private data class SegmentListSpec(
        val timescale: Long = 1L,
        val duration: Long = 0L,
        val startNumber: Long = 1L,
        val initUrl: String? = null,
        val initRange: String? = null,
        val urls: List<Pair<String?, String?>> = emptyList() // (media, mediaRange)
    )

    private data class SegmentBaseSpec(
        val indexRange: String? = null,
        val initSourceUrl: String? = null,
        val initRange: String? = null
    )

    private data class RawAdaptationSet(
        val contentType: String,
        val mimeType: String,
        val codecs: String,
        val language: String,
        val baseUrl: String,
        val isDrm: Boolean,
        val template: SegmentTemplateSpec?,
        val list: SegmentListSpec?,
        val base: SegmentBaseSpec?,
        val representations: MutableList<RawRepresentation> = mutableListOf()
    )

    private data class RawRepresentation(
        val id: String,
        val mimeType: String,
        val codecs: String,
        val width: Int,
        val height: Int,
        val bandwidth: Long,
        val baseUrl: String,
        val isDrm: Boolean,
        val template: SegmentTemplateSpec?,
        val list: SegmentListSpec?,
        val base: SegmentBaseSpec?
    )

    fun parse(mpdUrl: String, xmlText: String, nowMs: Long = System.currentTimeMillis()): ParsedMpd {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xmlText))

        var seenMpd = false
        var isLive = false
        var mpdDurationSec = 0.0
        var minUpdateSec = 4.0
        var timeShiftSec = 30.0
        var availabilityStartMs = 0L
        var mpdBaseUrl = mpdUrl
        var mpdTitle = ""
        var mpdLocationUrl = ""
        val drmSchemes = LinkedHashSet<String>()

        var currentPeriodBase = mpdBaseUrl
        var periodDurationSec = 0.0
        var periodTemplate: SegmentTemplateSpec? = null
        var periodList: SegmentListSpec? = null
        var periodBase: SegmentBaseSpec? = null

        val collectedPeriods = mutableListOf<ParsedPeriod>()

        var inPeriod = false
        var inAdaptation = false
        var inRepresentation = false
        var inSegmentTemplate = false
        var inSegmentTimeline = false
        var inSegmentList = false
        var inSegmentBase = false
        var inProgramInfo = false
        var collectingTitle = false
        var collectingLocation = false
        var collectingBaseUrl = false
        var baseUrlTarget = ""
        val baseUrlBuf = StringBuilder()
        val textBuf = StringBuilder()

        var currentAdaptation: RawAdaptationSet? = null
        var currentRep: RawRepresentation? = null

        var activeTemplate: SegmentTemplateSpec? = null
        var activeTimeline = mutableListOf<TimelineEntry>()
        var activeList: SegmentListSpec? = null
        var activeListUrls = mutableListOf<Pair<String?, String?>>()
        var activeBase: SegmentBaseSpec? = null

        fun applyBaseUrl(urlText: String) {
            val trimmed = urlText.trim()
            if (trimmed.isBlank()) return
            when (baseUrlTarget) {
                "MPD" -> mpdBaseUrl = resolveUrl(mpdUrl, trimmed)
                "Period" -> currentPeriodBase = resolveUrl(mpdBaseUrl, trimmed)
                "AdaptationSet" -> currentAdaptation = currentAdaptation?.copy(baseUrl = resolveUrl(currentPeriodBase, trimmed))
                "Representation" -> currentRep = currentRep?.copy(
                    baseUrl = resolveUrl(currentAdaptation?.baseUrl ?: currentPeriodBase, trimmed)
                )
            }
        }

        fun finalizePeriodAdaptations(adaptations: List<RawAdaptationSet>) {
            val effectiveDuration = if (periodDurationSec > 0.0) periodDurationSec else mpdDurationSec
            val periodVideo = mutableListOf<DashRepresentation>()
            val periodAudio = mutableListOf<DashRepresentation>()
            for (asSet in adaptations) {
                val effectiveType = inferContentType(asSet.contentType, asSet.mimeType, asSet.representations.firstOrNull()?.mimeType.orEmpty())
                if (effectiveType != "video" && effectiveType != "audio") continue

                for (rep in asSet.representations) {
                    val repBase = rep.baseUrl.ifBlank { asSet.baseUrl.ifBlank { currentPeriodBase } }
                    val repMime = rep.mimeType.ifBlank { asSet.mimeType }
                    val repCodecs = rep.codecs.ifBlank { asSet.codecs }
                    val mergedTemplate = mergeTemplates(rep.template, asSet.template ?: periodTemplate)
                    val mergedList = rep.list ?: asSet.list ?: periodList
                    val mergedBase = rep.base ?: asSet.base ?: periodBase

                    val resolved = buildRepresentationSegments(
                        repId = rep.id,
                        bandwidth = rep.bandwidth,
                        baseUrl = repBase,
                        template = mergedTemplate,
                        list = mergedList,
                        base = mergedBase,
                        isLive = isLive,
                        durationSec = effectiveDuration,
                        availabilityStartMs = availabilityStartMs,
                        timeShiftSec = timeShiftSec,
                        nowMs = nowMs
                    )
                    val parsedRep = DashRepresentation(
                        id = rep.id,
                        contentType = effectiveType,
                        mimeType = repMime,
                        codecs = repCodecs,
                        width = rep.width,
                        height = rep.height,
                        bandwidth = rep.bandwidth,
                        language = asSet.language,
                        isDrmProtected = asSet.isDrm || rep.isDrm,
                        initUrl = resolved.initUrl,
                        initRangeHeader = resolved.initRangeHeader,
                        segments = resolved.segments
                    )
                    if (effectiveType == "video") periodVideo.add(parsedRep) else periodAudio.add(parsedRep)
                }
            }
            if (periodVideo.isNotEmpty() || periodAudio.isNotEmpty()) {
                collectedPeriods.add(ParsedPeriod(periodDurationSec, periodVideo, periodAudio))
            }
        }

        val periodAdaptations = mutableListOf<RawAdaptationSet>()
        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                val tag = parser.name?.substringAfter(':') ?: ""
                when (event) {
                    XmlPullParser.START_TAG -> {
                        when (tag) {
                            "MPD" -> {
                                seenMpd = true
                                isLive = parser.getAttributeValue(null, "type").equals("dynamic", ignoreCase = true)
                                mpdDurationSec = parseIsoDurationSec(parser.getAttributeValue(null, "mediaPresentationDuration"))
                                minUpdateSec = parseIsoDurationSec(parser.getAttributeValue(null, "minimumUpdatePeriod"))
                                    .takeIf { it > 0.0 } ?: 4.0
                                timeShiftSec = parseIsoDurationSec(parser.getAttributeValue(null, "timeShiftBufferDepth"))
                                    .takeIf { it > 0.0 } ?: 30.0
                                availabilityStartMs = parseIsoDateTimeMs(parser.getAttributeValue(null, "availabilityStartTime"))
                            }
                            "ProgramInformation" -> inProgramInfo = true
                            "Title" -> if (inProgramInfo) {
                                collectingTitle = true
                                textBuf.setLength(0)
                            }
                            "Location" -> if (!inPeriod) {
                                collectingLocation = true
                                textBuf.setLength(0)
                            }
                            "Period" -> {
                                inPeriod = true
                                currentPeriodBase = mpdBaseUrl
                                periodDurationSec = parseIsoDurationSec(parser.getAttributeValue(null, "duration"))
                                periodTemplate = null
                                periodList = null
                                periodBase = null
                                periodAdaptations.clear()
                            }
                        "AdaptationSet" -> {
                            inAdaptation = true
                            currentAdaptation = RawAdaptationSet(
                                contentType = parser.getAttributeValue(null, "contentType").orEmpty(),
                                mimeType = parser.getAttributeValue(null, "mimeType").orEmpty(),
                                codecs = parser.getAttributeValue(null, "codecs").orEmpty(),
                                language = parser.getAttributeValue(null, "lang").orEmpty(),
                                baseUrl = currentPeriodBase,
                                isDrm = false,
                                template = null,
                                list = null,
                                base = null
                            )
                        }
                        "Representation" -> {
                            inRepresentation = true
                            currentRep = RawRepresentation(
                                id = parser.getAttributeValue(null, "id").orEmpty(),
                                mimeType = parser.getAttributeValue(null, "mimeType").orEmpty(),
                                codecs = parser.getAttributeValue(null, "codecs").orEmpty(),
                                width = parser.getAttributeValue(null, "width")?.toIntOrNull() ?: 0,
                                height = parser.getAttributeValue(null, "height")?.toIntOrNull() ?: 0,
                                bandwidth = parser.getAttributeValue(null, "bandwidth")?.toLongOrNull() ?: 0L,
                                baseUrl = currentAdaptation?.baseUrl ?: currentPeriodBase,
                                isDrm = false,
                                template = null,
                                list = null,
                                base = null
                            )
                        }
                        "ContentProtection" -> {
                            val scheme = parser.getAttributeValue(null, "schemeIdUri").orEmpty().trim()
                            val schemeLower = scheme.lowercase()
                            // Clear DRM schemes that require Widevine/PlayReady/CENC decryption keys
                            val isEncrypted = schemeLower.contains("mp4protection") ||
                                schemeLower.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed") || // Widevine
                                schemeLower.contains("9a04f079-9840-4286-ab92-e65be0885f95") || // PlayReady
                                schemeLower.contains("94ce86fb-07ff-4f43-adb8-93d2fa968ca2") || // FairPlay
                                schemeLower.contains("1077efec-c0b2-4d02-ace3-3c1e52e2fb4b")    // ClearKey CENC
                            if (isEncrypted) {
                                if (scheme.isNotBlank()) drmSchemes.add(scheme)
                                if (inRepresentation) currentRep = currentRep?.copy(isDrm = true)
                                else if (inAdaptation) currentAdaptation = currentAdaptation?.copy(isDrm = true)
                            }
                        }
                        "BaseURL" -> {
                            collectingBaseUrl = true
                            baseUrlBuf.setLength(0)
                            baseUrlTarget = when {
                                inRepresentation -> "Representation"
                                inAdaptation -> "AdaptationSet"
                                inPeriod -> "Period"
                                else -> "MPD"
                            }
                        }
                        "SegmentTemplate" -> {
                            inSegmentTemplate = true
                            activeTimeline = mutableListOf()
                            activeTemplate = SegmentTemplateSpec(
                                timescale = parser.getAttributeValue(null, "timescale")?.toLongOrNull()?.coerceAtLeast(1L) ?: 1L,
                                duration = parser.getAttributeValue(null, "duration")?.toLongOrNull() ?: 0L,
                                startNumber = parser.getAttributeValue(null, "startNumber")?.toLongOrNull() ?: 1L,
                                presentationTimeOffset = parser.getAttributeValue(null, "presentationTimeOffset")?.toLongOrNull() ?: 0L,
                                initialization = parser.getAttributeValue(null, "initialization"),
                                media = parser.getAttributeValue(null, "media")
                            )
                        }
                        "SegmentTimeline" -> inSegmentTimeline = true
                        "S" -> if (inSegmentTimeline) {
                            val t = parser.getAttributeValue(null, "t")?.toLongOrNull()
                            val d = parser.getAttributeValue(null, "d")?.toLongOrNull() ?: 0L
                            val r = parser.getAttributeValue(null, "r")?.toIntOrNull() ?: 0
                            if (d > 0L) {
                                activeTimeline.add(TimelineEntry(startTime = t, duration = d, repeat = r))
                            }
                        }
                        "SegmentList" -> {
                            inSegmentList = true
                            activeListUrls = mutableListOf()
                            activeList = SegmentListSpec(
                                timescale = parser.getAttributeValue(null, "timescale")?.toLongOrNull()?.coerceAtLeast(1L) ?: 1L,
                                duration = parser.getAttributeValue(null, "duration")?.toLongOrNull() ?: 0L,
                                startNumber = parser.getAttributeValue(null, "startNumber")?.toLongOrNull() ?: 1L
                            )
                        }
                        "SegmentURL" -> if (inSegmentList) {
                            activeListUrls.add(
                                parser.getAttributeValue(null, "media") to parser.getAttributeValue(null, "mediaRange")
                            )
                        }
                        "SegmentBase" -> {
                            inSegmentBase = true
                            activeBase = SegmentBaseSpec(
                                indexRange = parser.getAttributeValue(null, "indexRange")
                            )
                        }
                        "Initialization" -> {
                            val src = parser.getAttributeValue(null, "sourceURL")
                            val range = parser.getAttributeValue(null, "range")
                            if (inSegmentList) {
                                activeList = activeList?.copy(initUrl = src, initRange = range)
                            } else if (inSegmentBase) {
                                activeBase = activeBase?.copy(initSourceUrl = src, initRange = range)
                            }
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    if (collectingBaseUrl) baseUrlBuf.append(parser.text.orEmpty())
                    if (collectingTitle || collectingLocation) textBuf.append(parser.text.orEmpty())
                }
                XmlPullParser.END_TAG -> {
                    when (tag) {
                        "Title" -> if (collectingTitle) {
                            collectingTitle = false
                            val t = textBuf.toString().trim()
                            if (t.isNotBlank() && mpdTitle.isBlank()) mpdTitle = t
                        }
                        "ProgramInformation" -> inProgramInfo = false
                        "Location" -> if (collectingLocation) {
                            collectingLocation = false
                            val loc = textBuf.toString().trim()
                            if (loc.isNotBlank()) mpdLocationUrl = resolveUrl(mpdUrl, loc)
                        }
                        "BaseURL" -> {
                            collectingBaseUrl = false
                            applyBaseUrl(baseUrlBuf.toString())
                        }
                        "SegmentTimeline" -> inSegmentTimeline = false
                        "SegmentTemplate" -> {
                            inSegmentTemplate = false
                            val completed = activeTemplate?.copy(timeline = activeTimeline.toList())
                            when {
                                inRepresentation -> currentRep = currentRep?.copy(template = completed)
                                inAdaptation -> currentAdaptation = currentAdaptation?.copy(template = completed)
                                inPeriod -> periodTemplate = completed
                            }
                            activeTemplate = null
                        }
                        "SegmentList" -> {
                            inSegmentList = false
                            val completed = activeList?.copy(urls = activeListUrls.toList())
                            when {
                                inRepresentation -> currentRep = currentRep?.copy(list = completed)
                                inAdaptation -> currentAdaptation = currentAdaptation?.copy(list = completed)
                                inPeriod -> periodList = completed
                            }
                            activeList = null
                        }
                        "SegmentBase" -> {
                            inSegmentBase = false
                            when {
                                inRepresentation -> currentRep = currentRep?.copy(base = activeBase)
                                inAdaptation -> currentAdaptation = currentAdaptation?.copy(base = activeBase)
                                inPeriod -> periodBase = activeBase
                            }
                            activeBase = null
                        }
                        "Representation" -> {
                            inRepresentation = false
                            currentRep?.let { currentAdaptation?.representations?.add(it) }
                            currentRep = null
                        }
                        "AdaptationSet" -> {
                            inAdaptation = false
                            currentAdaptation?.let { periodAdaptations.add(it) }
                            currentAdaptation = null
                        }
                        "Period" -> {
                            inPeriod = false
                            finalizePeriodAdaptations(periodAdaptations)
                            periodAdaptations.clear()
                        }
                    }
                }
            }
            event = parser.next()
        }
        } catch (e: Exception) {
            throw IllegalStateException("Malformed DASH MPD manifest: ${e.message ?: "parse error"}", e)
        }

        if (!seenMpd) {
            throw IllegalStateException("Invalid DASH MPD manifest (missing <MPD> root element)")
        }

        val chosenPeriod = when {
            collectedPeriods.size <= 1 -> collectedPeriods.firstOrNull()
            isLive -> collectedPeriods.firstOrNull()
            else -> {
                // Skip short ad pre-rolls (<= 30s) when a longer main content period is present
                collectedPeriods
                    .filter { it.durationSec > 30.0 }
                    .maxByOrNull { it.durationSec }
                    ?: collectedPeriods.firstOrNull { it.durationSec <= 0.0 }
                    ?: collectedPeriods.maxByOrNull { it.durationSec }
                    ?: collectedPeriods.firstOrNull()
            }
        }
        val effectiveMpdDuration = if (mpdDurationSec > 0.0) mpdDurationSec else (chosenPeriod?.durationSec ?: 0.0)

        return ParsedMpd(
            isLive = isLive,
            durationSec = effectiveMpdDuration,
            minUpdatePeriodSec = minUpdateSec.coerceIn(1.5, 15.0),
            timeShiftBufferDepthSec = timeShiftSec.coerceIn(6.0, 3600.0),
            videoRepresentations = chosenPeriod?.videoReps ?: emptyList(),
            audioRepresentations = chosenPeriod?.audioReps ?: emptyList(),
            title = mpdTitle,
            locationUrl = mpdLocationUrl,
            drmSchemes = drmSchemes.toList()
        )
    }

    fun selectVideoRepresentation(
        reps: List<DashRepresentation>,
        preferredQuality: String
    ): DashRepresentation? {
        if (reps.isEmpty()) return null
        val targetHeight = preferredQuality.replace(Regex("[^0-9]"), "").toIntOrNull() ?: 1080
        val usable = reps.filter { !it.isDrmProtected }.ifEmpty { reps }
        return usable.minWithOrNull(
            compareBy<DashRepresentation>(
                { if (it.height > 0) abs(it.height - targetHeight) else Int.MAX_VALUE },
                { -it.bandwidth }
            )
        ) ?: usable.first()
    }

    fun selectAudioRepresentation(
        reps: List<DashRepresentation>,
        preferredLanguage: String
    ): DashRepresentation? {
        if (reps.isEmpty()) return null
        val usable = reps.filter { !it.isDrmProtected }.ifEmpty { reps }
        val langMatch = usable.filter {
            StreamContainerMuxer.languageMatches(it.language, null, preferredLanguage)
        }
        val pool = langMatch.ifEmpty { usable }
        return pool.maxByOrNull { it.bandwidth } ?: pool.first()
    }

    /**
     * Pairs video and audio representations ensuring matching container/codec compatibility
     * (MP4+AAC/AC-3 with MP4 video; WebM+Opus/Vorbis with WebM/VP9 video) while honoring quality & language.
     */
    fun selectCompatibleVideoAudioPair(
        videoReps: List<DashRepresentation>,
        audioReps: List<DashRepresentation>,
        preferredQuality: String = "Best",
        preferredLanguage: String = "English"
    ): Pair<DashRepresentation?, DashRepresentation?> {
        val video = selectVideoRepresentation(videoReps, preferredQuality)
        if (audioReps.isEmpty()) return video to null
        val usableAudio = audioReps.filter { !it.isDrmProtected }.ifEmpty { audioReps }
        val langAudio = usableAudio.filter {
            StreamContainerMuxer.languageMatches(it.language, null, preferredLanguage)
        }.ifEmpty { usableAudio }

        if (video == null) {
            return null to (langAudio.maxByOrNull { it.bandwidth } ?: langAudio.firstOrNull())
        }
        val isVideoWebm = video.mimeType.contains("webm", ignoreCase = true) ||
            video.codecs.startsWith("vp", ignoreCase = true)
        val containerMatched = langAudio.filter { audio ->
            val isAudioWebm = audio.mimeType.contains("webm", ignoreCase = true) ||
                audio.codecs.contains("opus", ignoreCase = true) ||
                audio.codecs.contains("vorbis", ignoreCase = true)
            isAudioWebm == isVideoWebm
        }
        val bestAudio = containerMatched.maxByOrNull { it.bandwidth }
            ?: langAudio.maxByOrNull { it.bandwidth }
            ?: langAudio.firstOrNull()
        return video to bestAudio
    }

    private data class ResolvedSegments(
        val initUrl: String?,
        val initRangeHeader: String?,
        val segments: List<DashSegment>
    )

    private fun buildRepresentationSegments(
        repId: String,
        bandwidth: Long,
        baseUrl: String,
        template: SegmentTemplateSpec?,
        list: SegmentListSpec?,
        base: SegmentBaseSpec?,
        isLive: Boolean,
        durationSec: Double,
        availabilityStartMs: Long,
        timeShiftSec: Double,
        nowMs: Long
    ): ResolvedSegments {
        if (template != null && (!template.media.isNullOrBlank() || !template.initialization.isNullOrBlank())) {
            val initUrl = template.initialization?.let {
                resolveUrl(baseUrl, substituteTemplate(it, repId, bandwidth, number = template.startNumber, time = 0L))
            }
            val segments = mutableListOf<DashSegment>()
            val timescale = template.timescale.coerceAtLeast(1L).toDouble()
            val mediaPattern = template.media.orEmpty()

            if (template.timeline.isNotEmpty() && mediaPattern.isNotBlank()) {
                var currentTime = 0L
                var seqNum = template.startNumber
                for (entry in template.timeline) {
                    if (entry.startTime != null) currentTime = entry.startTime
                    val repeatCount = when {
                        entry.repeat >= 0 -> entry.repeat
                        durationSec > 0.0 -> {
                            val totalTicks = (durationSec * timescale).toLong()
                            val remaining = ((totalTicks - currentTime) / entry.duration.coerceAtLeast(1L)).toInt()
                            (remaining - 1).coerceAtLeast(0)
                        }
                        else -> 0
                    }
                    repeat(repeatCount + 1) {
                        val rendered = substituteTemplate(mediaPattern, repId, bandwidth, seqNum, currentTime)
                        segments.add(
                            DashSegment(
                                index = seqNum,
                                url = resolveUrl(baseUrl, rendered),
                                durationSec = entry.duration / timescale
                            )
                        )
                        currentTime += entry.duration
                        seqNum++
                    }
                }
            } else if (template.duration > 0L && mediaPattern.isNotBlank()) {
                val segDurSec = template.duration / timescale
                if (!isLive && durationSec > 0.0) {
                    val count = ceil(durationSec / segDurSec).toLong().coerceAtLeast(1L)
                    for (i in 0 until count) {
                        val num = template.startNumber + i
                        val time = i * template.duration
                        val rendered = substituteTemplate(mediaPattern, repId, bandwidth, num, time)
                        segments.add(
                            DashSegment(
                                index = num,
                                url = resolveUrl(baseUrl, rendered),
                                durationSec = segDurSec
                            )
                        )
                    }
                } else if (isLive && availabilityStartMs > 0L) {
                    val elapsedSec = ((nowMs - availabilityStartMs) / 1000.0).coerceAtLeast(segDurSec)
                    val latestIdx = floor(elapsedSec / segDurSec).toLong().coerceAtLeast(0L)
                    val windowCount = floor(timeShiftSec / segDurSec).toLong().coerceIn(3L, 20L)
                    val firstIdx = (latestIdx - windowCount + 1L).coerceAtLeast(0L)
                    for (i in firstIdx..latestIdx) {
                        val num = template.startNumber + i
                        val time = i * template.duration
                        val rendered = substituteTemplate(mediaPattern, repId, bandwidth, num, time)
                        segments.add(
                            DashSegment(
                                index = num,
                                url = resolveUrl(baseUrl, rendered),
                                durationSec = segDurSec
                            )
                        )
                    }
                } else {
                    val rendered = substituteTemplate(mediaPattern, repId, bandwidth, template.startNumber, 0L)
                    segments.add(DashSegment(template.startNumber, resolveUrl(baseUrl, rendered), durationSec = segDurSec))
                }
            }
            return ResolvedSegments(initUrl, null, segments)
        }

        if (list != null && list.urls.isNotEmpty()) {
            val initUrl = list.initUrl?.let { resolveUrl(baseUrl, it) }
            val initRange = formatByteRangeHeader(list.initRange)
            val segDurSec = if (list.duration > 0L) list.duration / list.timescale.coerceAtLeast(1L).toDouble() else 0.0
            val segments = list.urls.mapIndexedNotNull { idx, (media, range) ->
                val url = if (!media.isNullOrBlank()) resolveUrl(baseUrl, media) else baseUrl
                if (url.isBlank()) null
                else DashSegment(
                    index = list.startNumber + idx,
                    url = url,
                    byteRangeHeader = formatByteRangeHeader(range),
                    durationSec = segDurSec
                )
            }
            return ResolvedSegments(initUrl, initRange, segments)
        }

        if (base != null && baseUrl.isNotBlank()) {
            val initUrl = base.initSourceUrl?.let { resolveUrl(baseUrl, it) } ?: baseUrl
            val initRange = formatByteRangeHeader(base.initRange)
            val dataRange = if (!base.initRange.isNullOrBlank()) {
                val initEnd = base.initRange.substringAfter('-').trim().toLongOrNull()
                if (initEnd != null) "bytes=${initEnd + 1L}-" else null
            } else null
            val single = listOf(DashSegment(index = 0L, url = baseUrl, byteRangeHeader = dataRange, durationSec = durationSec))
            return ResolvedSegments(initUrl, initRange, single)
        }

        return if (baseUrl.isNotBlank()) {
            ResolvedSegments(null, null, listOf(DashSegment(0L, baseUrl, durationSec = durationSec)))
        } else {
            ResolvedSegments(null, null, emptyList())
        }
    }

    private fun mergeTemplates(child: SegmentTemplateSpec?, parent: SegmentTemplateSpec?): SegmentTemplateSpec? {
        if (child == null) return parent
        if (parent == null) return child
        return SegmentTemplateSpec(
            timescale = if (child.timescale != 1L) child.timescale else parent.timescale,
            duration = if (child.duration > 0L) child.duration else parent.duration,
            startNumber = if (child.startNumber != 1L) child.startNumber else parent.startNumber,
            presentationTimeOffset = if (child.presentationTimeOffset != 0L) child.presentationTimeOffset else parent.presentationTimeOffset,
            initialization = child.initialization ?: parent.initialization,
            media = child.media ?: parent.media,
            timeline = if (child.timeline.isNotEmpty()) child.timeline else parent.timeline
        )
    }

    private fun substituteTemplate(
        pattern: String,
        repId: String,
        bandwidth: Long,
        number: Long,
        time: Long
    ): String {
        var out = pattern
            .replace("\$RepresentationID\$", repId)
            .replace("\$Bandwidth\$", bandwidth.toString())
            .replace("\$\$", "\$")
        out = Regex("\\\$Number(%0?(\\d+)d)?\\\$").replace(out) { m ->
            val width = m.groupValues[2].toIntOrNull()
            if (width != null && width > 0) number.toString().padStart(width, '0') else number.toString()
        }
        out = Regex("\\\$Time(%0?(\\d+)d)?\\\$").replace(out) { m ->
            val width = m.groupValues[2].toIntOrNull()
            if (width != null && width > 0) time.toString().padStart(width, '0') else time.toString()
        }
        return out
    }

    private fun formatByteRangeHeader(range: String?): String? {
        val clean = range?.trim()?.takeIf { it.contains('-') } ?: return null
        return "bytes=$clean"
    }

    private fun inferContentType(contentType: String, mimeType: String, childMime: String): String {
        val ct = contentType.lowercase()
        val m = mimeType.ifBlank { childMime }.lowercase()
        return when {
            ct == "video" || m.startsWith("video/") -> "video"
            ct == "audio" || m.startsWith("audio/") -> "audio"
            else -> ""
        }
    }

    private fun resolveUrl(baseUrl: String, ref: String): String {
        if (ref.startsWith("http://", true) || ref.startsWith("https://", true)) return ref
        return runCatching { URI(baseUrl).resolve(ref).toString() }.getOrDefault(ref)
    }

    fun parseIsoDurationSec(raw: String?): Double {
        if (raw.isNullOrBlank()) return 0.0
        val m = Regex("^P(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:([0-9.]+)S)?)?$", RegexOption.IGNORE_CASE)
            .find(raw.trim()) ?: return 0.0
        val days = m.groupValues[1].toDoubleOrNull() ?: 0.0
        val hours = m.groupValues[2].toDoubleOrNull() ?: 0.0
        val mins = m.groupValues[3].toDoubleOrNull() ?: 0.0
        val secs = m.groupValues[4].toDoubleOrNull() ?: 0.0
        return days * 86400.0 + hours * 3600.0 + mins * 60.0 + secs
    }

    private fun parseIsoDateTimeMs(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val clean = raw.trim().replace(Regex("\\.\\d+"), "")
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ssXXX"
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                val sdf = java.text.SimpleDateFormat(pattern, java.util.Locale.US)
                sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
                sdf.parse(clean)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return 0L
    }
}
