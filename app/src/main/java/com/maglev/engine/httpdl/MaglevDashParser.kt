/*
 * Ported 1:1 from Kaos599/Maglev (GPL-3.0)
 * Source: native/maglev-core/src/http_dl/stream/dash.rs
 */
package com.maglev.engine.httpdl

import java.io.StringReader
import java.net.URL
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

/**
 * A reader for DASH manifests (MPD), for video on demand only.
 * Disables DTDs and external entities to match Maglev's `roxmltree` security guarantees.
 */
object MaglevDashParser {
    const val MAX_SEGMENTS = 20_000

    enum class StreamError { PROTECTED, LIVE, UNSUPPORTED }

    data class Segment(
        val url: String,
        val range: Pair<Long, Long>? = null,
        val wholeFile: Boolean = false
    )

    data class MediaPlan(
        val init: Segment?,
        val segments: List<Segment>,
        val durationSec: Double,
        val fmp4: Boolean = true
    )

    sealed class SegSource {
        data class Template(val tpl: Tpl) : SegSource()
        data class ListSrc(val init: Segment?, val items: List<Segment>) : SegSource()
        data class Single(val url: String) : SegSource()
    }

    data class Tpl(
        val init: String?,
        val media: String,
        val start: Long,
        val timescale: Double,
        val presentationTimeOffset: Long,
        val duration: Long?,
        val timeline: List<Triple<Long?, Long, Long>>,
        val repId: String,
        val bandwidth: Long,
        val base: String
    )

    data class DashRep(
        val id: String,
        val representationId: String,
        val lang: String?,
        val bandwidth: Long,
        val width: Int?,
        val height: Int?,
        val codecs: String?,
        val src: SegSource,
        private val periodDur: Double
    ) {
        fun plan(): Pair<MediaPlan?, StreamError?> {
            return when (src) {
                is SegSource.Single -> MediaPlan(
                    init = null,
                    segments = listOf(Segment(src.url, null, wholeFile = true)),
                    durationSec = periodDur
                ) to null
                is SegSource.ListSrc -> MediaPlan(
                    init = src.init,
                    segments = src.items,
                    durationSec = periodDur
                ) to null
                is SegSource.Template -> {
                    val t = src.tpl
                    val segments = ArrayList<Segment>()
                    if (t.timeline.isNotEmpty()) {
                        val endTicks = (periodDur * t.timescale).toLong() + t.presentationTimeOffset
                        var cursor = 0L
                        var number = t.start
                        for (i in t.timeline.indices) {
                            val (tt, d, r) = t.timeline[i]
                            if (tt != null) cursor = tt
                            if (d <= 0L) return null to StreamError.UNSUPPORTED
                            val reps = if (r >= 0L) {
                                r + 1L
                            } else {
                                val limit = t.timeline.getOrNull(i + 1)?.first ?: endTicks
                                if (limit > cursor) (limit - cursor + d - 1L) / d else 1L
                            }
                            for (k in 0L until reps) {
                                if (segments.size >= MAX_SEGMENTS) return null to StreamError.UNSUPPORTED
                                val u = resolveUrl(t.base, expandTemplate(t.media, t.repId, t.bandwidth, number, cursor))
                                    ?: return null to StreamError.UNSUPPORTED
                                segments.add(Segment(u))
                                cursor += d
                                number++
                            }
                        }
                    } else {
                        val d = t.duration?.takeIf { it > 0L } ?: return null to StreamError.UNSUPPORTED
                        val count = kotlin.math.ceil((periodDur * t.timescale) / d.toDouble())
                        if (!count.isFinite() || count < 1.0 || count > MAX_SEGMENTS.toDouble()) {
                            return null to StreamError.UNSUPPORTED
                        }
                        for (n in 0L until count.toLong()) {
                            val u = resolveUrl(t.base, expandTemplate(t.media, t.repId, t.bandwidth, t.start + n, n * d))
                                ?: return null to StreamError.UNSUPPORTED
                            segments.add(Segment(u))
                        }
                    }
                    if (segments.isEmpty()) return null to StreamError.UNSUPPORTED
                    val init = t.init?.let {
                        val u = resolveUrl(t.base, expandTemplate(it, t.repId, t.bandwidth, 0L, 0L))
                            ?: return null to StreamError.UNSUPPORTED
                        Segment(u)
                    }
                    MediaPlan(init, segments, periodDur) to null
                }
            }
        }
    }

    data class AudioSet(
        val index: Int,
        val manifestId: String?,
        val lang: String?,
        val label: String?,
        val reps: List<DashRep>
    ) {
        fun best(): DashRep? = reps.maxByOrNull { it.bandwidth }
    }

    data class Dash(
        val durationSec: Double,
        val title: String?,
        val video: List<DashRep>,
        val audio: List<AudioSet>
    )

    sealed class ParseResult {
        data class Ok(val dash: Dash) : ParseResult()
        data class Err(val error: StreamError) : ParseResult()
    }

    /** `PT1H2M3.5S` and friends, in seconds. Years and months count as 365 and 30 days. */
    fun parseIsoDuration(s: String): Double? {
        val trimmed = s.trim()
        if (!trimmed.startsWith('P')) return null
        val rest = trimmed.substring(1)
        val tIdx = rest.indexOf('T')
        val date = if (tIdx >= 0) rest.substring(0, tIdx) else rest
        val time = if (tIdx >= 0) rest.substring(tIdx + 1) else ""
        var total = 0.0
        val num = StringBuilder()

        for (c in date) {
            if (c in '0'..'9' || c == '.') {
                num.append(c)
            } else {
                val v = num.toString().toDoubleOrNull() ?: return null
                num.clear()
                total += when (c) {
                    'Y' -> v * 31_536_000.0
                    'M' -> v * 2_592_000.0
                    'W' -> v * 604_800.0
                    'D' -> v * 86_400.0
                    else -> return null
                }
            }
        }
        if (num.isNotEmpty()) return null
        for (c in time) {
            if (c in '0'..'9' || c == '.') {
                num.append(c)
            } else {
                val v = num.toString().toDoubleOrNull() ?: return null
                num.clear()
                total += when (c) {
                    'H' -> v * 3600.0
                    'M' -> v * 60.0
                    'S' -> v
                    else -> return null
                }
            }
        }
        if (num.isNotEmpty()) return null
        return total
    }

    private fun parseWidth(fmt: String): Int? {
        if (!fmt.endsWith('d')) return null
        val f = fmt.removeSuffix("d").trimStart('0')
        return f.toIntOrNull()?.coerceAtMost(255)
    }

    /** Fills `$RepresentationID$`, `$Number$`, `$Time$` and `$Bandwidth$` (supports `%05d` padding). */
    fun expandTemplate(t: String, repId: String, bandwidth: Long, number: Long, time: Long): String {
        val out = StringBuilder()
        var i = 0
        while (i < t.length) {
            val d = t.indexOf('$', i)
            if (d < 0) {
                out.append(t.substring(i))
                break
            }
            out.append(t.substring(i, d))
            val end = t.indexOf('$', d + 1)
            if (end < 0) {
                out.append(t.substring(d))
                break
            }
            val spec = t.substring(d + 1, end)
            if (spec.isEmpty()) {
                out.append('$')
            } else {
                val pct = spec.indexOf('%')
                val name = if (pct >= 0) spec.substring(0, pct) else spec
                val fmt = if (pct >= 0) spec.substring(pct + 1) else null
                val width = fmt?.let(::parseWidth)
                fun fmtNum(v: Long): String =
                    if (width != null && width > 0) v.toString().padStart(width, '0') else v.toString()
                when (name) {
                    "RepresentationID" -> out.append(repId)
                    "Number" -> out.append(fmtNum(number))
                    "Time" -> out.append(fmtNum(time))
                    "Bandwidth" -> out.append(fmtNum(bandwidth))
                    else -> out.append('$').append(spec).append('$')
                }
            }
            i = end + 1
        }
        return out.toString()
    }

    private fun resolveUrl(base: String, ref: String): String? =
        runCatching { URL(URL(base), ref.trim()).toString() }.getOrNull()

    private fun Element.attr(name: String): String? =
        if (hasAttribute(name)) getAttribute(name) else null

    private fun Element.childElements(name: String? = null): List<Element> {
        val out = ArrayList<Element>()
        val children = childNodes
        for (i in 0 until children.length) {
            val n = children.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) {
                val el = n as Element
                if (name == null || el.localName == name || el.tagName == name) out.add(el)
            }
        }
        return out
    }

    private fun Element.firstChild(name: String): Element? = childElements(name).firstOrNull()

    private fun hasDescendant(el: Element, name: String): Boolean {
        val children = el.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) {
                val child = n as Element
                if (child.localName == name || child.tagName == name || hasDescendant(child, name)) {
                    return true
                }
            }
        }
        return false
    }

    private fun baseOf(el: Element, current: String): Pair<String, Boolean> {
        val text = el.firstChild("BaseURL")?.textContent?.trim()?.takeIf { it.isNotEmpty() }
            ?: return current to false
        val resolved = resolveUrl(current, text) ?: return current to false
        return resolved to true
    }

    private fun parseRange(s: String): Pair<Long, Long>? {
        val t = s.trim()
        val dash = t.indexOf('-')
        if (dash <= 0) return null
        val a = t.substring(0, dash).trim().toLongOrNull() ?: return null
        val b = t.substring(dash + 1).trim().toLongOrNull() ?: return null
        if (b < a) return null
        return a to (b - a + 1L)
    }

    private enum class Kind { VIDEO, AUDIO, OTHER }

    private fun kindOf(adapt: Element, rep: Element): Kind {
        val ct = adapt.attr("contentType")
        val mime = rep.attr("mimeType") ?: adapt.attr("mimeType")
        val codecs = rep.attr("codecs") ?: adapt.attr("codecs") ?: ""
        if (ct == "video" || mime?.startsWith("video/") == true) return Kind.VIDEO
        if (ct == "audio" || mime?.startsWith("audio/") == true) return Kind.AUDIO
        if (ct != null || mime != null) return Kind.OTHER
        val c = codecs.lowercase()
        if (listOf("avc", "hvc", "hev", "vp0", "vp9", "av01").any { c.startsWith(it) }) return Kind.VIDEO
        if (listOf("mp4a", "ac-3", "ec-3", "opus", "flac").any { c.startsWith(it) }) return Kind.AUDIO
        if ((rep.attr("height") ?: adapt.attr("height")) != null) return Kind.VIDEO
        return Kind.OTHER
    }

    fun parse(text: String, base: String): ParseResult {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        }
        val doc = runCatching { factory.newDocumentBuilder().parse(InputSource(StringReader(text))) }.getOrNull()
            ?: return ParseResult.Err(StreamError.UNSUPPORTED)
        val root = doc.documentElement ?: return ParseResult.Err(StreamError.UNSUPPORTED)
        if ((root.localName ?: root.tagName) != "MPD") return ParseResult.Err(StreamError.UNSUPPORTED)
        if (hasDescendant(root, "ContentProtection")) return ParseResult.Err(StreamError.PROTECTED)
        if (root.attr("type") == "dynamic") return ParseResult.Err(StreamError.LIVE)

        val periods = root.childElements("Period")
        if (periods.size != 1) return ParseResult.Err(StreamError.UNSUPPORTED)
        val period = periods[0]
        val durationSec = (period.attr("duration") ?: root.attr("mediaPresentationDuration"))
            ?.let(::parseIsoDuration)
            ?.takeIf { it > 0.0 }
            ?: return ParseResult.Err(StreamError.UNSUPPORTED)
        val title = root.firstChild("ProgramInformation")
            ?.firstChild("Title")
            ?.textContent?.trim()?.takeIf { it.isNotEmpty() }

        val (mpdBase, mpdHas) = baseOf(root, base)
        val (periodBase, periodHas) = baseOf(period, mpdBase)
        val video = ArrayList<DashRep>()
        val audio = ArrayList<AudioSet>()

        val adapts = period.childElements("AdaptationSet")
        adapts.forEachIndexed { ai, adapt ->
            val (adaptBase, adaptHas) = baseOf(adapt, periodBase)
            val setReps = ArrayList<DashRep>()
            var setKind = Kind.OTHER
            adapt.childElements("Representation").forEachIndexed { ri, rep ->
                val kind = kindOf(adapt, rep)
                if (kind == Kind.OTHER) return@forEachIndexed
                setKind = kind
                val (repBase, repHas) = baseOf(rep, adaptBase)
                val prefix = if (kind == Kind.VIDEO) "v" else "a"
                val id = "$prefix$ai.$ri"
                val built = buildRep(
                    rep, adapt, period, repBase,
                    hasBase = mpdHas || periodHas || adaptHas || repHas,
                    id = id, periodDur = durationSec
                ) ?: return@forEachIndexed
                setReps.add(built)
            }
            if (setReps.isNotEmpty()) {
                if (setKind == Kind.VIDEO) {
                    video.addAll(setReps)
                } else if (setKind == Kind.AUDIO) {
                    audio.add(
                        AudioSet(
                            index = audio.size,
                            manifestId = adapt.attr("id"),
                            lang = adapt.attr("lang"),
                            label = adapt.firstChild("Label")?.textContent?.trim()?.takeIf { it.isNotEmpty() },
                            reps = setReps
                        )
                    )
                }
            }
        }
        return ParseResult.Ok(Dash(durationSec, title, video, audio))
    }

    private fun buildRep(
        rep: Element,
        adapt: Element,
        period: Element,
        base: String,
        hasBase: Boolean,
        id: String,
        periodDur: Double
    ): DashRep? {
        val nodes = listOf(rep, adapt, period)
        val bandwidth = rep.attr("bandwidth")?.trim()?.toLongOrNull() ?: 0L
        val repId = rep.attr("id").orEmpty()
        val tpls = nodes.mapNotNull { it.firstChild("SegmentTemplate") }
        val lists = nodes.mapNotNull { it.firstChild("SegmentList") }
        val src = when {
            tpls.isNotEmpty() -> {
                val media = tpls.firstNotNullOfOrNull { it.attr("media") } ?: return null
                val tlNode = tpls.firstNotNullOfOrNull { it.firstChild("SegmentTimeline") }
                val timeline = ArrayList<Triple<Long?, Long, Long>>()
                if (tlNode != null) {
                    for (s in tlNode.childElements("S")) {
                        val d = s.attr("d")?.trim()?.toLongOrNull() ?: return null
                        val t = s.attr("t")?.trim()?.toLongOrNull()
                        val r = s.attr("r")?.trim()?.toLongOrNull() ?: 0L
                        timeline.add(Triple(t, d, r))
                        if (timeline.size > MAX_SEGMENTS) return null
                    }
                }
                SegSource.Template(
                    Tpl(
                        init = tpls.firstNotNullOfOrNull { it.attr("initialization") },
                        media = media,
                        start = tpls.firstNotNullOfOrNull { it.attr("startNumber") }?.trim()?.toLongOrNull() ?: 1L,
                        timescale = tpls.firstNotNullOfOrNull { it.attr("timescale") }?.trim()?.toDoubleOrNull()
                            ?.takeIf { it > 0.0 } ?: 1.0,
                        presentationTimeOffset = tpls.firstNotNullOfOrNull { it.attr("presentationTimeOffset") }
                            ?.trim()?.toLongOrNull() ?: 0L,
                        duration = tpls.firstNotNullOfOrNull { it.attr("duration") }?.trim()?.toLongOrNull(),
                        timeline = timeline,
                        repId = repId,
                        bandwidth = bandwidth,
                        base = base
                    )
                )
            }
            lists.isNotEmpty() -> {
                val initEl = lists.firstNotNullOfOrNull { it.firstChild("Initialization") }
                val init = initEl?.let {
                    val u = it.attr("sourceURL")?.let { s -> resolveUrl(base, s) ?: return null } ?: base
                    Segment(u, it.attr("range")?.let(::parseRange))
                }
                val listEl = lists.firstOrNull { it.childElements("SegmentURL").isNotEmpty() } ?: return null
                val items = ArrayList<Segment>()
                for (s in listEl.childElements("SegmentURL")) {
                    if (items.size >= MAX_SEGMENTS) return null
                    val u = s.attr("media")?.let { m -> resolveUrl(base, m) ?: return null } ?: base
                    items.add(Segment(u, s.attr("mediaRange")?.let(::parseRange)))
                }
                if (items.isEmpty()) return null
                SegSource.ListSrc(init, items)
            }
            hasBase -> SegSource.Single(base)
            else -> return null
        }
        return DashRep(
            id = id,
            representationId = repId,
            lang = rep.attr("lang") ?: adapt.attr("lang"),
            bandwidth = bandwidth,
            width = (rep.attr("width") ?: adapt.attr("width"))?.trim()?.toIntOrNull(),
            height = (rep.attr("height") ?: adapt.attr("height"))?.trim()?.toIntOrNull(),
            codecs = rep.attr("codecs") ?: adapt.attr("codecs"),
            src = src,
            periodDur = periodDur
        )
    }
}
