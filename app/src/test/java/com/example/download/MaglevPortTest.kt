package com.example.download

import com.maglev.engine.RestartDecision
import com.maglev.engine.RestartEntryKind
import com.maglev.engine.RestartEntryPolicy
import com.maglev.engine.RestartInput
import com.maglev.engine.RestartPolicy
import com.maglev.engine.feeds.FeedEpisodes
import com.maglev.engine.feeds.FeedRule
import com.maglev.engine.feeds.FeedRuleMatcher
import com.maglev.engine.feeds.PendingAdd
import com.maglev.engine.service.DownloadBatch
import com.maglev.engine.service.DownloadNoticeText
import com.maglev.engine.stats.DailyBucket
import com.maglev.engine.stats.MaglevStats
import com.maglev.engine.util.UndoWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaglevPortTest {

    @Test
    fun restartPolicyRespectsUserIntent() {
        assertEquals(
            RestartDecision.StayStopped,
            RestartPolicy.decide(RestartInput(userShutdown = true, userPausedAll = false, scheduleHeld = false, activeTorrents = 3))
        )
        assertEquals(
            RestartDecision.StayStopped,
            RestartPolicy.decide(RestartInput(userShutdown = false, userPausedAll = true, scheduleHeld = false, activeTorrents = 3))
        )
        assertEquals(
            RestartDecision.StayStopped,
            RestartPolicy.decide(RestartInput(userShutdown = false, userPausedAll = false, scheduleHeld = true, activeTorrents = 3))
        )
        assertEquals(
            RestartDecision.StayStopped,
            RestartPolicy.decide(RestartInput(userShutdown = false, userPausedAll = false, scheduleHeld = false, activeTorrents = 0))
        )
        assertEquals(
            RestartDecision.Resume,
            RestartPolicy.decide(RestartInput(userShutdown = false, userPausedAll = false, scheduleHeld = false, activeTorrents = 2))
        )
    }

    @Test
    fun restartEntryPolicyHandlesAndroid15BootRule() {
        val active = RestartInput(userShutdown = false, userPausedAll = false, scheduleHeld = false, activeTorrents = 2)
        val plan34 = RestartEntryPolicy.plan(RestartEntryKind.BootCompleted, active, resumeAfterRestart = true, useSpecialUse = false, sdk = 34)
        assertTrue(plan34.start)
        assertTrue(plan34.remind)

        val plan35 = RestartEntryPolicy.plan(RestartEntryKind.BootCompleted, active, resumeAfterRestart = true, useSpecialUse = false, sdk = 35)
        assertFalse(plan35.start)
        assertTrue(plan35.remind)

        assertEquals("Tap to continue 1 download", RestartEntryPolicy.reminderTitle(1))
        assertEquals("Tap to continue 4 downloads", RestartEntryPolicy.reminderTitle(4))
        assertTrue(RestartEntryPolicy.shouldShowStoppedNotice(nowMs = 300_000L, heartbeatAtMs = 10_000L, wasRunning = true, serviceRunning = false))
        assertFalse(RestartEntryPolicy.shouldShowStoppedNotice(nowMs = 60_000L, heartbeatAtMs = 10_000L, wasRunning = true, serviceRunning = false))
    }

    @Test
    fun downloadBatchEmitsCalmSingleSummary() {
        val batch = DownloadBatch()
        val active = DownloadBatch.Item("d:1", "one.mp4", DownloadBatch.Kind.VIDEO, DownloadBatch.Phase.DOWNLOADING)
        val active2 = DownloadBatch.Item("d:2", "two.mp4", DownloadBatch.Kind.VIDEO, DownloadBatch.Phase.DOWNLOADING)
        assertNull(batch.observe(listOf(active, active2), 1_000L))
        batch.recordSaved("d:1", "one.mp4", 1024L * 1024L * 10L, DownloadBatch.Kind.VIDEO, 2_000L)
        assertNull(batch.observe(listOf(active2), 3_000L))
        batch.recordSaved("d:2", "two.mp4", 1024L * 1024L * 20L, DownloadBatch.Kind.VIDEO, 4_000L)
        val done = batch.observe(emptyList(), 5_000L)
        assertNotNull(done)
        assertEquals(2, done!!.saved.size)
        assertEquals("All saved · 2 files", DownloadNoticeText.batchTitle(done.saved.map { it.name }, done.stopped, done.paused))
        val afterForget = done.without("d:1")
        assertEquals(1, afterForget.saved.size)
        assertEquals("two.mp4", DownloadNoticeText.batchTitle(afterForget.saved.map { it.name }, afterForget.stopped, afterForget.paused))
    }

    @Test
    fun feedRuleMatcherAndEpisodesWork() {
        val rule = FeedRule(
            id = "r1",
            name = "Show 1080p",
            feedIds = emptySet(),
            include = "planet 1080p",
            exclude = "cam",
            episodes = "new_only",
            startPaused = false,
            enabled = true,
        )
        assertEquals("planet earth|s1e2", FeedRuleMatcher.episodeIdentity("Planet.Earth.S01E02.1080p.WEB-DL"))
        assertTrue(FeedRuleMatcher.matches(rule, "Planet.Earth.S01E02.1080p.WEB-DL", emptySet()))
        assertFalse(FeedRuleMatcher.matches(rule, "Planet.Earth.S01E02.1080p.CAM", emptySet()))
        assertFalse(FeedRuleMatcher.matches(rule, "Planet.Earth.S01E02.1080p.WEB-DL", setOf("planet earth|s1e2")))
        assertTrue(FeedRuleMatcher.matches(rule, "Planet.Earth.S01E03.1080p.WEB-DL", setOf("planet earth|s1e2")))

        val pending = listOf(PendingAdd("f1", "r1", "Show", "Planet.Earth.S01E03.1080p", "https://example.com/e3.mp4", false))
        assertEquals(setOf("planet earth|s1e3"), FeedEpisodes.inFlight(pending, "r1"))
    }

    @Test
    fun maglevStatsStreaksAndMilestones() {
        val daily = listOf(
            DailyBucket("2027-01-01", 60L * MaglevStats.GB, 600, 3600),
            DailyBucket("2027-01-02", 50L * MaglevStats.GB, 450, 3600),
            DailyBucket("2027-01-04", 1L * MaglevStats.GB, 1, 60),
        )
        assertEquals(2, MaglevStats.longestStreak(daily))
        assertEquals(1, MaglevStats.currentStreak(daily, "2027-01-04"))
        assertEquals(0, MaglevStats.currentStreak(daily, "2027-01-06"))

        val hits = MaglevStats.checkMilestones(daily, emptyList(), emptySet(), tzOffsetMins = 0)
        val keys = hits.map { it.key }.toSet()
        assertTrue("gb100" in keys)
        assertTrue("dl1000" in keys)
        assertFalse("tb1" in keys)
        assertEquals("2 min 5 s", MaglevStats.fmtTook(125))
    }

    @Test
    fun undoWindowRespectsBaseAndAccessibility() {
        UndoWindow.setRecommendedUndoTimeout(null)
        assertEquals(5_000L, UndoWindow.singleUndoWindowMs())
        assertEquals(8_000L, UndoWindow.batchUndoWindowMs())
        assertEquals(5_000L, UndoWindow.undoWindowMs(2_000L))
        assertEquals(12_000L, UndoWindow.undoWindowMs(12_000L))
        UndoWindow.setRecommendedUndoTimeout(10_000L)
        assertEquals(10_000L, UndoWindow.singleUndoWindowMs())
        assertEquals(10_000L, UndoWindow.batchUndoWindowMs())
        UndoWindow.setRecommendedUndoTimeout(null)
    }
}
