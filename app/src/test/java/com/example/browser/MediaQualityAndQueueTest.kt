package com.example.browser

import com.example.download.DownloadRequestOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaQualityAndQueueTest {

    @Test
    fun resolveDisplayQualityLabel_prefersExplicitResolution() {
        val item = DetectedMediaItem(
            id = "1",
            name = "movie.mp4",
            url = "https://example.com/v/stream.m3u8",
            pageUrl = "https://example.com/watch",
            category = MediaCategory.VIDEO,
            format = "HLS",
            resolution = "1080p",
            isHls = true
        )
        assertEquals("1080p", MediaMetadataResolver.resolveDisplayQualityLabel(item))
    }

    @Test
    fun resolveDisplayQualityLabel_normalizes4kAndDimensions() {
        val fourK = DetectedMediaItem(
            id = "2",
            name = "clip.mp4",
            url = "https://example.com/clip.mp4",
            pageUrl = "https://example.com",
            category = MediaCategory.VIDEO,
            format = "MP4",
            resolution = "3840x2160"
        )
        assertEquals("4K", MediaMetadataResolver.resolveDisplayQualityLabel(fourK))

        val hd = fourK.copy(id = "3", resolution = "1280x720")
        assertEquals("720p", MediaMetadataResolver.resolveDisplayQualityLabel(hd))
    }

    @Test
    fun resolveDisplayQualityLabel_infersFromFilenameAndUrl() {
        val fromName = DetectedMediaItem(
            id = "4",
            name = "tutorial_720p.mp4",
            url = "https://cdn.example.com/file/123",
            pageUrl = "https://example.com",
            category = MediaCategory.VIDEO,
            format = "MP4"
        )
        assertEquals("720p", MediaMetadataResolver.resolveDisplayQualityLabel(fromName))

        val fromQuery = fromName.copy(
            id = "5",
            name = "audio.mp3",
            url = "https://cdn.example.com/track_320kbps.mp3",
            category = MediaCategory.AUDIO,
            format = "MP3"
        )
        assertEquals("320 kbps", MediaMetadataResolver.resolveDisplayQualityLabel(fromQuery))

        val lossless = fromQuery.copy(
            id = "6",
            name = "song.flac",
            url = "https://cdn.example.com/song.flac",
            format = "FLAC"
        )
        assertEquals("Lossless", MediaMetadataResolver.resolveDisplayQualityLabel(lossless))
    }

    @Test
    fun resolveDisplayQualityLabel_handlesBandwidthLiveAndSkipsDuration() {
        val live = DetectedMediaItem(
            id = "7",
            name = "stream.m3u8",
            url = "https://cdn.example.com/live.m3u8",
            pageUrl = "https://example.com",
            category = MediaCategory.VIDEO,
            format = "HLS",
            isHls = true,
            isLive = true
        )
        assertEquals("LIVE", MediaMetadataResolver.resolveDisplayQualityLabel(live))

        val bwFallback = live.copy(
            id = "8",
            isLive = false,
            resolution = "45s",
            bandwidth = 2_400_000L
        )
        assertEquals("2.4 Mbps", MediaMetadataResolver.resolveDisplayQualityLabel(bwFallback))

        val autoHls = live.copy(id = "9", isLive = false, resolution = "", bandwidth = 0L)
        assertEquals("Auto", MediaMetadataResolver.resolveDisplayQualityLabel(autoHls))
    }

    @Test
    fun downloadRequestOptions_queueOnlyFlagIsIndependent() {
        val defaultOpts = DownloadRequestOptions(url = "https://example.com/a.mp4")
        assertTrue(defaultOpts.startImmediately)
        assertFalse(defaultOpts.addToQueueOnly)

        val queueOpts = DownloadRequestOptions(
            url = "https://example.com/a.mp4",
            startImmediately = false,
            addToQueueOnly = true
        )
        assertFalse(queueOpts.startImmediately)
        assertTrue(queueOpts.addToQueueOnly)
    }
}
