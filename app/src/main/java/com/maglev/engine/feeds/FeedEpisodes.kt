/*
 * Ported verbatim from Kaos599/Maglev feeds/FeedEpisodes.kt (GPL-3.0).
 */
package com.maglev.engine.feeds

/**
 * Episode bookkeeping for "new_only" rules. Pure Kotlin, no android.* imports.
 */
object FeedEpisodes {
    /** Episode keys of queued adds for [ruleId]. */
    fun inFlight(pending: Collection<PendingAdd>, ruleId: String): Set<String> =
        pending.filter { it.ruleId == ruleId }.mapNotNull { FeedRuleMatcher.episodeIdentity(it.title) }.toSet()

    /** Episode keys of completed adds, grouped by rule. */
    fun byRule(done: Collection<PendingAdd>): Map<String, Set<String>> =
        done.groupBy { it.ruleId }
            .mapValues { (_, adds) -> adds.mapNotNull { FeedRuleMatcher.episodeIdentity(it.title) }.toSet() }
            .filterValues { it.isNotEmpty() }
}
