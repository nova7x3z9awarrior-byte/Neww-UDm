package com.maglev.engine.storage

/**
 * Admission check for adding a torrent or link download. Pure JVM, no android.* imports.
 * Port of `utils/admission.ts`; `scripts/fixtures/admission-vectors.json` drives both.
 *
 * The rule (handbook/engine-boundary.md, "Free space and admission"): let in when need <= free - reserve - pending,
 * where reserve is [com.maglev.engine.service.StorageGuard.reserve], the line the guard pauses every download under.
 * Callers pass free space through [com.maglev.engine.service.StorageGuard.shareCardFree], which takes off the part of
 * the reserve above [RESERVE_BYTES]; [admit] takes off [RESERVE_BYTES]. Together that is the reserve, once.
 */
object Admission {
    /** The part of the storage reserve [admit] keeps itself; `StorageGuard.shareCardFree` takes off the rest. */
    const val RESERVE_BYTES = 200L * 1024 * 1024

    /**
     * `paused_by` of a download or torrent the person paused: it holds no space until they resume it, since the
     * engine checks that resume for space (`storage_guard::resume_fits`) and holds it as Storage full without room.
     */
    const val PAUSED_BY_USER = "user"

    /** Tight is the band of less than this left over the budget. */
    const val TIGHT_BAND_BYTES = 1024L * 1024 * 1024

    enum class Result { Fits, Tight, DoesntFit }

    data class Outcome(val result: Result, val need: Long, val budget: Long, val leftAfter: Long)

    /**
     * Fits: need <= budget - 1 GB. Tight: need <= budget. Else DoesntFit.
     * [freeBytes] is the smaller of the folder and the SAF target when staged, [pendingNeed] is what unfinished
     * torrents and link downloads still have to write ([pendingNeedFromList]), [stagingFactor] is [stagingFactorOf].
     */
    fun admit(freeBytes: Long, pendingNeed: Long, stagingFactor: Int, selectionBytes: Long): Outcome {
        val need = selectionBytes * stagingFactor
        val budget = freeBytes - pendingNeed - RESERVE_BYTES
        val result = when {
            need <= budget - TIGHT_BAND_BYTES -> Result.Fits
            need <= budget -> Result.Tight
            else -> Result.DoesntFit
        }
        return Outcome(result, need, budget, budget - need)
    }

    /**
     * How many times a new download's size has to fit in the smaller free space of the folder and the SAF target.
     * A staged download is written in the staging folder on the phone and copied to the chosen folder when it
     * finishes. On another drive (an SD card) each drive needs the file once, and the smaller free space already
     * stands for both: 1. On one drive the file and its copy sit there together: 2, and so does a chosen folder whose
     * drive or free space can't be told. Not staged: 1. Port of `stagingFactorOf` in `utils/admission.ts`.
     */
    fun stagingFactor(mode: String?, stagingRoot: String?, targetPath: String?, targetFreeKnown: Boolean): Int {
        if (mode != "staging") return 1
        if (!targetFreeKnown) return 2
        val own = driveOf(stagingRoot)
        val target = driveOf(targetPath)
        return if (own != null && target != null && own != target) 1 else 2
    }

    /** [stagingFactor] of a `freeSpace()` answer (`mode`, `stagingRoot` or `path`, `targetPath`, `targetFreeBytes`). */
    fun stagingFactorOf(space: Map<String, Any?>): Int = stagingFactor(
        space["mode"] as? String,
        (space["stagingRoot"] as? String) ?: (space["path"] as? String),
        space["targetPath"] as? String,
        space["targetFreeBytes"] is Number,
    )

    /**
     * What the chosen folder's drive still has to take when staged downloads are copied to another drive (an SD card),
     * from a list with Kotlin's copy flags (`EngineHost.listTorrents`). Admission credit is separate from the
     * displayed progress. A temp-file copy may still need a full write if rename fails. Failed copies owe
     * their full size unless the drive can never hold them (`too_big`). Direct downloads owe their remaining bytes.
     * Returns 0 when the chosen folder's drive can't be told. Port of `cardOwedOf` in `utils/admission.ts`.
     */
    fun cardOwedFromList(list: Map<String, Any?>, stagingRoot: String?, targetPath: String?): Long {
        val root = stagingRoot?.trimEnd('/')
        val target = driveOf(targetPath)
        if (target == null) return 0L
        fun copiedHere(row: Map<String, Any?>, folder: String?): Boolean {
            if (row.containsKey("copy_target_path")) return (driveOf(row["copy_target_path"] as? String) ?: target) == target
            return !root.isNullOrEmpty() && folder != null && (folder == root || folder.startsWith("$root/"))
        }
        fun copyOwed(r: Map<String, Any?>) =
            (r["copy_pending"] == true || r["copy_failed"] == true) && r["copy_failed_reason"] != "too_big"
        var owed = 0L
        for (t in maps(list["torrents"])) {
            val folder = t["output_folder"] as? String
            val total = num(t["total_bytes"]) ?: 0L
            val progress = num(t["progress_bytes"]) ?: 0L
            val finished = (t["finished"] as? Boolean) ?: (total > 0 && progress >= total)
            val pausedBy = t["paused_by"] as? String
            if ((driveOf(folder) ?: target) == target) owed += torrentNeed(finished, total, progress, pausedBy)
            if (copiedHere(t, folder)) {
                val comes = if (finished) copyOwed(t) else pausedBy != PAUSED_BY_USER
                if (comes) owed += total.coerceAtLeast(0L)
            }
        }
        for (d in maps(list["downloads"])) {
            val folder = d["folder"] as? String
            val state = d["state"] as? String
            val size = num(d["size"])
            val err = d["error"] as? Map<*, *>
            val code = err?.get("code") as? String
            val status = (err?.get("http_status") as? Number)?.toInt()
            val pausedBy = d["paused_by"] as? String
            if ((driveOf(folder) ?: target) == target) owed += downloadNeed(state, size, num(d["downloaded"]) ?: 0L, code, status, pausedBy)
            if (copiedHere(d, folder)) {
                val comes = if (state == "finished") copyOwed(d) else state == "verifying" || downloadStillWrites(state, code, status, pausedBy)
                if (comes && size != null && size > 0L) {
                    val rawCredit = if (d.containsKey("copy_admission_progress")) d["copy_admission_progress"]
                        else d["copy_progress"] // Older snapshots have only one progress field.
                    val progress = (rawCredit as? Number)?.toDouble()
                    val active = state == "finished" && d["copy_pending"] == true && d["copy_failed"] != true
                    val knownDestination = !d.containsKey("copy_target_path") || driveOf(d["copy_target_path"] as? String) == target
                    val written = if (active && knownDestination && progress != null && progress in 0.0..1.0) {
                        (size * progress).toLong()
                    } else 0L
                    owed += size - written
                }
            }
        }
        return owed
    }

    /** A torrent's combined size says nothing about whether any one file exceeds the volume limit. */
    fun largestFile(files: List<Map<String, Any?>>): Long? =
        files.mapNotNull { num(it["length"]) }.maxOrNull()

    /** The biggest file FAT32 can hold: 4 GiB less one byte. */
    const val FAT32_MAX_FILE = 4294967295L

    /**
     * The real file system type of the removable card holding [path], from the mount table (`/proc/self/mounts`): an
     * app sees the card through FUSE at `/storage/<id>`, and its own type is on the `/mnt/media_rw/<id>` line. Null when
     * [path] is not on a card or the card is not found. Port of `card_fs_type` in Rust's `http_dl/rules.rs`.
     */
    fun cardFsType(path: String?, mounts: String): String? {
        val parts = path?.takeIf { it.startsWith("/") }?.split('/')?.filter { it.isNotEmpty() } ?: return null
        val volume = when {
            parts.size >= 2 && parts[0] == "storage" && parts[1] != "emulated" && parts[1] != "self" -> parts[1]
            parts.size >= 3 && parts[0] == "mnt" && parts[1] == "media_rw" -> parts[2]
            else -> return null
        }
        val real = "/mnt/media_rw/$volume"
        val shown = "/storage/$volume"
        for (line in mounts.lineSequence()) {
            val f = line.trim().split(Regex("\\s+"))
            if (f.size < 3) continue
            if ((f[1] == real || f[1] == shown) && f[2] != "fuse" && f[2] != "sdcardfs") return f[2]
        }
        return null
    }

    /** Samsung’s sdfat driver can also mount exFAT, so its name alone cannot establish a size limit. */
    fun isFatType(kind: String?): Boolean = kind == "vfat" || kind == "msdos" || kind == "fat"

    fun cardIsFat(path: String?, mounts: String): Boolean = isFatType(cardFsType(path, mounts))

    /**
     * A file of [largestFile] bytes can never be written to a FAT32 card ([fatCard]), so a selection holding one is
     * refused before it starts. Port of `tooBigForCard` in `utils/admission.ts`.
     */
    fun tooBigForCard(largestFile: Long?, fatCard: Boolean): Boolean = fatCard && largestFile != null && largestFile > FAT32_MAX_FILE

    /** What [admit] is handed: free space, pending need and staging factor. */
    data class Space(val free: Long, val pending: Long, val factor: Int)

    /**
     * Staged to another drive ([factor] 1 with a [cardUsable] figure), the phone and the card are judged apart: the
     * phone's usable space against [pending], the card's against [cardOwed], and the one with less room left decides.
     * Otherwise the smaller usable space with [pending]. Both usable figures are already less the reserve's share
     * (`StorageGuard.shareCardFree`). Port of `admissionSpace` in `utils/admission.ts`.
     */
    fun spaceFor(factor: Int, phoneUsable: Long, cardUsable: Long?, pending: Long, cardOwed: Long): Space = when {
        cardUsable == null -> Space(phoneUsable, pending, factor)
        factor != 1 -> Space(minOf(phoneUsable, cardUsable), pending, factor)
        cardUsable - cardOwed < phoneUsable - pending -> Space(cardUsable, cardOwed, 1)
        else -> Space(phoneUsable, pending, 1)
    }

    private val INTERNAL_PATH = Regex("^/(data|sdcard|storage/(emulated|self))(/|$)")
    private val VOLUME_PATH = Regex("^/(?:storage|mnt/media_rw)/([^/]+)")

    /** The drive a path is on: `internal`, an SD card's or USB drive's name, or null. Port of `driveOf`. */
    fun driveOf(path: String?): String? {
        if (path.isNullOrEmpty()) return null
        if (INTERNAL_PATH.containsMatchIn(path)) return "internal"
        return VOLUME_PATH.find(path)?.groupValues?.get(1)?.lowercase(java.util.Locale.ROOT)
    }

    /** Same set as `AutoRetry.RETRY_STATUSES`: an HTTP error worth another try. */
    private val RETRYABLE_STATUSES = setOf(408, 429, 500, 502, 503, 504)

    /**
     * An unfinished torrent still needs (included - downloaded), never below 0. One the person paused needs nothing:
     * its resume is checked for space by the engine. Port of `torrentNeedOf` in `utils/admission.ts`.
     */
    fun torrentNeed(finished: Boolean, includedBytes: Long, downloadedBytes: Long, pausedBy: String? = null): Long =
        if (finished || pausedBy == PAUSED_BY_USER) 0L else (includedBytes - downloadedBytes).coerceAtLeast(0L)

    /**
     * Will a link download write bytes without the person doing anything? queued, resolving, downloading, and paused
     * by a rule (any `paused_by` but `user`) will. Paused by the user will not: a resume is checked for space again
     * by the engine. `error` only when auto-retry would retry it. finished, verifying, needs_link and other errors
     * will not. Port of `downloadStillWrites` in `utils/admission.ts`.
     */
    fun downloadStillWrites(state: String?, errorCode: String?, httpStatus: Int?, pausedBy: String? = null): Boolean = when (state) {
        "queued", "resolving", "downloading" -> true
        "paused" -> pausedBy != PAUSED_BY_USER
        "error" -> errorCode == "NETWORK" || errorCode == "STALLED" ||
            (errorCode == "HTTP_STATUS" && httpStatus != null && httpStatus in RETRYABLE_STATUSES)
        else -> false
    }

    /** A link download still needs (size - downloaded) when it will write and the size is known (> 0); else 0. */
    fun downloadNeed(state: String?, size: Long?, downloaded: Long, errorCode: String?, httpStatus: Int?, pausedBy: String? = null): Long {
        if (!downloadStillWrites(state, errorCode, httpStatus, pausedBy) || size == null || size <= 0L) return 0L
        return (size - downloaded).coerceAtLeast(0L)
    }

    /**
     * Pending need from a native list (`nativeListTorrents()` result): unfinished torrents plus link
     * downloads, in the raw snake_case shape. No staging factor: only the new selection is multiplied.
     */
    fun pendingNeedFromList(list: Map<String, Any?>, path: String? = null): Long {
        if (driveOf(path) != null) return cardOwedFromList(list, null, path)
        var need = 0L
        for (t in maps(list["torrents"])) {
            val total = num(t["total_bytes"]) ?: 0L
            val progress = num(t["progress_bytes"]) ?: 0L
            val finished = (t["finished"] as? Boolean) ?: (total > 0 && progress >= total)
            need += torrentNeed(finished, total, progress, t["paused_by"] as? String)
        }
        for (d in maps(list["downloads"])) {
            val err = d["error"] as? Map<*, *>
            need += downloadNeed(
                d["state"] as? String, num(d["size"]), num(d["downloaded"]) ?: 0L,
                err?.get("code") as? String, (err?.get("http_status") as? Number)?.toInt(), d["paused_by"] as? String,
            )
        }
        return need
    }

    private fun num(v: Any?): Long? = (v as? Number)?.toLong()

    @Suppress("UNCHECKED_CAST")
    private fun maps(v: Any?): List<Map<String, Any?>> =
        (v as? List<*>)?.filterIsInstance<Map<*, *>>()?.map { it as Map<String, Any?> } ?: emptyList()
}
