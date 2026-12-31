/*
 * Ported 1:1 from Kaos599/Maglev (GPL-3.0)
 * Source: native/maglev-core/src/http_dl/rules.rs
 */
package com.maglev.engine.httpdl

import java.net.URI
import kotlin.math.min

/**
 * Pure download protocol rules from Maglev:
 * - Content-Range parsing & whole-body 206 detection
 * - Retry-After & exponential backoff with jitter
 * - Stall thresholds & floor calculation
 * - Overlap slice calculation for safe link refresh verification
 * - Fresh/secret query parameter detection (`sameButFresh`, `sameButSecrets`)
 * - Non-file response filtering (`isPage`, `notAFile`, `isPlaylist`)
 */
object MaglevRules {
    const val STALL_FLAG_AFTER_MS = 30_000L
    const val STALL_SILENCE_ABORT_MS = 40_000L
    const val STALL_WINDOW_MS = 60_000L
    const val STALL_MIN_BPS = 1024L
    const val SPEED_QUIET_MS = 2_000L
    const val OVERLAP_SLICE = 64L * 1024L
    const val OVERLAP_MAX_SLICES = 6

    private val CONTENT_RANGE_REGEX = Regex("^bytes\\s+(?:(\\d+)-(\\d+)|\\*)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)
    private val SECRET_KEY_NAMES = hashSetOf(
        "key", "apikey", "api_key", "passkey", "pass", "password", "auth", "authorization",
        "token", "access_token", "auth_token", "session", "sessionid", "sid", "sig", "signature",
        "hmac", "hm", "jwt", "secret", "cookie", "ticket", "code", "nonce", "digest"
    )
    private val FRESH_KEY_NAMES = hashSetOf(
        "token", "access_token", "auth_token", "sig", "hm", "jwt", "expires", "expire", "expiry", "exp"
    )
    private val MAY_NAME_FILE_KEYS = hashSetOf("ts", "timestamp", "st", "se", "is", "ex", "policy")

    data class ContentRange(val start: Long?, val end: Long?, val total: Long?)

    fun parseContentRange(v: String?): ContentRange? {
        if (v.isNullOrBlank()) return null
        val m = CONTENT_RANGE_REGEX.matchEntire(v.trim()) ?: return null
        val start = m.groupValues[1].takeIf { it.isNotEmpty() }?.toLongOrNull()
        val end = m.groupValues[2].takeIf { it.isNotEmpty() }?.toLongOrNull()
        val total = m.groupValues[3].takeIf { it.isNotEmpty() && it != "*" }?.toLongOrNull()
        return ContentRange(start, end, total)
    }

    /** True when a 206 answer covers the entire resource (e.g. bytes 0-99/100). */
    fun isWholeBody206(contentRange: String?, contentLength: Long?): Boolean {
        val cr = parseContentRange(contentRange) ?: return false
        val start = cr.start ?: return false
        val end = cr.end ?: return false
        val total = cr.total ?: contentLength ?: return false
        return start == 0L && total > 0L && end + 1L == total
    }

    fun pickValidator(etag: String?, lastModified: String?): String? {
        val e = etag?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/", ignoreCase = true) }
        return e ?: lastModified?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun isPage(contentType: String?): Boolean {
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return ct == "text/html" || ct == "application/xhtml+xml"
    }

    fun notAFile(contentType: String?): Boolean {
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return true
        return ct.isEmpty() ||
            isPage(ct) ||
            ct.startsWith("text/") ||
            ct == "application/json" ||
            ct.endsWith("+json") ||
            ct == "application/xml" ||
            ct.endsWith("+xml")
    }

    fun isPlaylist(contentType: String?, url: String): Boolean {
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (ct in setOf(
                "application/vnd.apple.mpegurl",
                "application/x-mpegurl",
                "audio/mpegurl",
                "audio/x-mpegurl",
                "application/dash+xml"
            )
        ) {
            return true
        }
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".m3u8") || path.endsWith(".mpd")
    }

    fun parseRetryAfterSecondsMs(v: String?): Long? {
        val secs = v?.trim()?.toLongOrNull() ?: return null
        return secs.coerceIn(0L, 600L) * 1000L
    }

    /** Exponential backoff: 1s, 2s, 4s... capped at 60s + up to 25% jitter. Longer Retry-After wins. */
    fun backoffDelayMs(attempt: Int, retryAfterMs: Long?, jitter: Double = 0.0): Long {
        val shift = attempt.coerceIn(0, 6)
        val baseMs = min(1000L shl shift, 60_000L)
        val j = jitter.coerceIn(0.0, 1.0)
        val computed = baseMs + (baseMs.toDouble() * 0.25 * j).toLong()
        return if (retryAfterMs != null && retryAfterMs > computed) retryAfterMs else computed
    }

    fun waitingForServer(sinceLastByteMs: Long): Boolean = sinceLastByteMs >= STALL_FLAG_AFTER_MS

    fun shownSpeed(smoothBps: Double, sinceLastByteMs: Long): Long =
        if (sinceLastByteMs >= SPEED_QUIET_MS || !smoothBps.isFinite() || smoothBps <= 0.0) 0L
        else smoothBps.toLong()

    fun stallFloor(limitBps: Long): Long =
        if (limitBps <= 0L) STALL_MIN_BPS else min(STALL_MIN_BPS, limitBps / 2L)

    enum class StallCheck { FINE, HEALTHY, STALLED }

    fun checkStall(
        sinceLastByteMs: Long,
        windowElapsedMs: Long,
        windowBytes: Long,
        floorBps: Long
    ): StallCheck {
        if (sinceLastByteMs >= STALL_SILENCE_ABORT_MS) return StallCheck.STALLED
        if (windowElapsedMs < STALL_WINDOW_MS) return StallCheck.FINE
        val avgBps = (windowBytes * 1000L) / windowElapsedMs.coerceAtLeast(1L)
        return if (avgBps >= floorBps) StallCheck.HEALTHY else StallCheck.STALLED
    }

    /**
     * Up to 6 non-overlapping `(offset, length)` slices spread over already-written byte ranges
     * to verify a refreshed link serves the exact same file before resuming.
     */
    fun overlapSlices(ranges: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
        val runs = ranges.filter { it.second > it.first }
        val last = runs.lastOrNull() ?: return emptyList()
        val main = runs.firstOrNull { it.first == 0L } ?: last
        val written = runs.sumOf { it.second - it.first }
        val usable = (written - OVERLAP_SLICE).coerceAtLeast(0L)
        val tail = (main.second - OVERLAP_SLICE).coerceAtLeast(main.first)
        val candidates = ArrayList<Pair<Long, Long>>(OVERLAP_MAX_SLICES + 1)
        candidates.add(tail to (main.second - tail))
        for (k in 0 until OVERLAP_MAX_SLICES) {
            val virt = (usable * k) / (OVERLAP_MAX_SLICES - 1)
            var before = 0L
            for ((lo, hi) in runs) {
                val len = hi - lo
                if (virt < before + len) {
                    val off = lo + (virt - before)
                    candidates.add(off to min(hi - off, OVERLAP_SLICE))
                    break
                }
                before += len
            }
        }
        val picks = ArrayList<Pair<Long, Long>>(OVERLAP_MAX_SLICES)
        for ((off, len) in candidates) {
            if (picks.none { (o, l) -> off < o + l && o < off + len }) {
                picks.add(off to len)
                if (picks.size >= OVERLAP_MAX_SLICES) break
            }
        }
        return picks
    }

    fun isSecretKey(key: String): Boolean {
        val k = key.lowercase()
        return k in SECRET_KEY_NAMES ||
            k.startsWith("x-amz-") ||
            k.startsWith("x-goog-") ||
            k.endsWith("signature") ||
            k.endsWith("token")
    }

    fun isFreshKey(key: String): Boolean {
        val k = key.lowercase()
        return k.startsWith("x-amz-") ||
            k.startsWith("x-goog-") ||
            k.endsWith("signature") ||
            k in FRESH_KEY_NAMES
    }

    private fun mayNameTheFile(key: String): Boolean = key.lowercase() in MAY_NAME_FILE_KEYS

    fun sameButFresh(a: String, b: String): Boolean = sameButFor(a, b, ::isFreshKey)

    fun sameButSecrets(a: String, b: String): Boolean =
        sameButFor(a, b) { k -> isFreshKey(k) || isSecretKey(k) || mayNameTheFile(k) }

    fun holdsSecret(url: String): Boolean {
        val q = runCatching { URI(url).rawQuery }.getOrNull() ?: return false
        return q.split('&').any { pair ->
            val eq = pair.indexOf('=')
            if (eq <= 0) false
            else isSecretKey(pair.substring(0, eq)) && pair.substring(eq + 1).isNotEmpty()
        }
    }

    private fun safeUrl(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url.substringBefore('?').substringBefore('#')
        val scheme = uri.scheme?.lowercase().orEmpty()
        val auth = uri.rawAuthority.orEmpty().lowercase()
        val path = uri.rawPath.orEmpty()
        return "$scheme://$auth$path"
    }

    private fun sameButFor(a: String, b: String, may: (String) -> Boolean): Boolean {
        fun parts(url: String): Pair<String, List<Pair<String, String?>>>? {
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            val qList = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.map { pair ->
                val eq = pair.indexOf('=')
                val k = if (eq >= 0) pair.substring(0, eq) else pair
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                k to if (may(k) && v.isNotEmpty()) null else v
            }
            return safeUrl(url) to qList
        }
        val pa = parts(a) ?: return false
        val pb = parts(b) ?: return false
        return pa == pb
    }
}
