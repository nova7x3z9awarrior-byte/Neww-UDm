package com.example.download

import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.PostQueueAction
import com.example.data.preferences.UdmSettings
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QueueAndFfmpegEngineTest {

    @Test
    fun detectsFfmpegProtocolsAndSmoothStreaming() {
        assertTrue(FfmpegMediaEngine.isFfmpegProtocolUrl("rtmp://live.example.com/app/stream"))
        assertTrue(FfmpegMediaEngine.isFfmpegProtocolUrl("rtmps://live.example.com/app/stream"))
        assertTrue(FfmpegMediaEngine.isFfmpegProtocolUrl("rtsp://cam.example.com:554/h264"))
        assertTrue(FfmpegMediaEngine.isFfmpegProtocolUrl("rtsps://cam.example.com/stream"))
        assertTrue(FfmpegMediaEngine.isFfmpegProtocolUrl("mms://media.example.com/radio"))
        assertTrue(FfmpegMediaEngine.isFfmpegProtocolUrl("mmst://media.example.com/tv"))
        assertTrue(FfmpegMediaEngine.isFfmpegProtocolUrl("https://cdn.example.com/video.ism/Manifest"))
        assertTrue(FfmpegMediaEngine.isFfmpegProtocolUrl("https://cdn.example.com/live.isml/manifest(format=m3u8)"))
        assertTrue(FfmpegMediaEngine.isFfmpegProtocolUrl("https://cdn.example.com/movie.ismc"))

        assertFalse(FfmpegMediaEngine.isFfmpegProtocolUrl("https://cdn.example.com/video.mp4"))
        assertFalse(FfmpegMediaEngine.isFfmpegProtocolUrl("https://cdn.example.com/index.m3u8"))
        assertFalse(FfmpegMediaEngine.isFfmpegProtocolUrl("https://cdn.example.com/manifest.mpd"))
    }

    @Test
    fun validatesAllowedDownloadUrlSchemes() {
        assertTrue(FfmpegMediaEngine.isSupportedDownloadUrl("https://example.com/a.mp4"))
        assertTrue(FfmpegMediaEngine.isSupportedDownloadUrl("http://example.com/a.mp4"))
        assertTrue(FfmpegMediaEngine.isSupportedDownloadUrl("rtmp://example.com/live/1"))
        assertTrue(FfmpegMediaEngine.isSupportedDownloadUrl("rtsp://example.com/live/1"))
        assertTrue(FfmpegMediaEngine.isSupportedDownloadUrl("mms://example.com/stream"))

        assertFalse(FfmpegMediaEngine.isSupportedDownloadUrl("file:///etc/passwd"))
        assertFalse(FfmpegMediaEngine.isSupportedDownloadUrl("javascript:alert(1)"))
        assertFalse(FfmpegMediaEngine.isSupportedDownloadUrl("content://media/external/video/1"))
        assertFalse(FfmpegMediaEngine.isSupportedDownloadUrl(""))
    }

    @Test
    fun normalizesOutputContainersAndMimeTypes() {
        assertEquals("", FfmpegMediaEngine.normalizeOutputContainer("auto"))
        assertEquals("", FfmpegMediaEngine.normalizeOutputContainer("  "))
        assertEquals("mkv", FfmpegMediaEngine.normalizeOutputContainer(".MKV"))
        assertEquals("mkv", FfmpegMediaEngine.normalizeOutputContainer("matroska"))
        assertEquals("ts", FfmpegMediaEngine.normalizeOutputContainer("mpegts"))
        assertEquals("mp3", FfmpegMediaEngine.normalizeOutputContainer("MP3"))
        assertEquals("", FfmpegMediaEngine.normalizeOutputContainer("exe"))

        assertEquals("video/x-matroska", FfmpegMediaEngine.containerMimeType("mkv"))
        assertEquals("video/quicktime", FfmpegMediaEngine.containerMimeType("mov"))
        assertEquals("audio/mpeg", FfmpegMediaEngine.containerMimeType("mp3"))
        assertEquals("video/mp2t", FfmpegMediaEngine.containerMimeType("ts"))
    }

    @Test
    fun stripsCrlfAndRestrictedHeaders() {
        val block = FfmpegMediaEngine.sanitizeHeaderBlock(
            mapOf(
                "Referer" to "https://example.com\r\nX-Injected: evil",
                "Host" to "evil.com",
                "Content-Length" to "123",
                "Cookie" to "sid=abc"
            )
        )
        assertTrue(block.contains("Referer: https://example.comX-Injected: evil\r\n"))
        assertTrue(block.contains("Cookie: sid=abc\r\n"))
        assertFalse(block.contains("Host:"))
        assertFalse(block.contains("Content-Length:"))
    }

    @Test
    fun buildsSafeRecordArgumentsForRtspAndHttp() {
        val rtspArgs = FfmpegMediaEngine.buildRecordArgs(
            url = "rtsp://cam.example.com/live",
            headers = emptyMap(),
            outputPath = "/tmp/out.mkv",
            outputContainer = "mkv"
        )
        assertTrue(rtspArgs.contains("-rtsp_transport"))
        assertTrue(rtspArgs.contains("tcp"))
        assertTrue(rtspArgs.contains("-c"))
        assertTrue(rtspArgs.contains("copy"))
        assertEquals("/tmp/out.mkv", rtspArgs.last())

        val httpAudioArgs = FfmpegMediaEngine.buildRecordArgs(
            url = "https://cdn.example.com/stream.m3u8",
            headers = mapOf("User-Agent" to "UDM/1.0"),
            outputPath = "/tmp/audio.mp3",
            outputContainer = "mp3"
        )
        assertTrue(httpAudioArgs.contains("-reconnect"))
        assertTrue(httpAudioArgs.contains("-vn"))
        assertTrue(httpAudioArgs.contains("libmp3lame"))
        assertEquals("/tmp/audio.mp3", httpAudioArgs.last())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedSchemeWhenBuildingRecordArgs() {
        FfmpegMediaEngine.buildRecordArgs(
            url = "file:///data/data/com.example/secret",
            headers = emptyMap(),
            outputPath = "/tmp/out.mp4"
        )
    }

    @Test
    fun buildsRemuxArgsWithSubtitlesAndFaststart() {
        val video = File.createTempFile("vid", ".mp4")
        val audio = File.createTempFile("aud", ".m4a")
        val sub = File.createTempFile("sub", ".srt").apply { writeText("1\n00:00:00,000 --> 00:00:01,000\nHi\n") }
        try {
            val mp4Args = FfmpegMediaEngine.buildRemuxArgs(
                inputFiles = listOf(video, audio),
                outputPath = "/tmp/merged.mp4",
                targetContainer = "mp4",
                subtitleFile = sub
            )
            assertTrue(mp4Args.contains("mov_text"))
            assertTrue(mp4Args.contains("+faststart"))
            assertTrue(mp4Args.contains("0:v:0?"))
            assertTrue(mp4Args.contains("1:a:0?"))
            assertTrue(mp4Args.contains("2:s:0?"))

            val mkvArgs = FfmpegMediaEngine.buildRemuxArgs(
                inputFiles = listOf(video, audio),
                outputPath = "/tmp/merged.mkv",
                targetContainer = "mkv",
                subtitleFile = sub
            )
            assertTrue(mkvArgs.contains("matroska"))
            assertFalse(mkvArgs.contains("mov_text"))
        } finally {
            video.delete()
            audio.delete()
            sub.delete()
        }
    }

    @Test
    fun ffmpegUnavailableGracefullyOnRobolectric() {
        assertFalse(FfmpegMediaEngine.isAvailable())
    }

    @Test
    fun computesEffectiveSpeedLimitProperly() {
        assertEquals(0L, DownloadHelpers.effectiveSpeedLimitBytes(0L, 0L))
        assertEquals(512L * 1024L, DownloadHelpers.effectiveSpeedLimitBytes(0L, 512L * 1024L))
        assertEquals(2L * 1024L * 1024L, DownloadHelpers.effectiveSpeedLimitBytes(2L * 1024L * 1024L, 0L))
        assertEquals(1024L * 1024L, DownloadHelpers.effectiveSpeedLimitBytes(5L * 1024L * 1024L, 1024L * 1024L))
        assertEquals(512L * 1024L, DownloadHelpers.effectiveSpeedLimitBytes(512L * 1024L, 1024L * 1024L))
        assertEquals("Global", DownloadHelpers.formatSpeedCapLabel(0L))
        assertEquals("512 KB/s", DownloadHelpers.formatSpeedCapLabel(512L * 1024L))
        assertEquals("2 MB/s", DownloadHelpers.formatSpeedCapLabel(2L * 1024L * 1024L))
    }

    @Test
    fun sortsQueueByPriorityThenNewestCreatedAt() {
        val lowOld = DownloadEntity(id = "a", fileName = "a.mp4", url = "https://e.com/a", status = DownloadStatus.QUEUED, queuePriority = 0, createdAt = 100L)
        val lowNew = DownloadEntity(id = "b", fileName = "b.mp4", url = "https://e.com/b", status = DownloadStatus.QUEUED, queuePriority = 0, createdAt = 200L)
        val highOld = DownloadEntity(id = "c", fileName = "c.mp4", url = "https://e.com/c", status = DownloadStatus.QUEUED, queuePriority = 5, createdAt = 50L)

        val sorted = listOf(lowOld, lowNew, highOld)
            .sortedWith(compareByDescending<DownloadEntity> { it.queuePriority }.thenByDescending { it.createdAt })

        assertEquals(listOf("c", "b", "a"), sorted.map { it.id })
    }

    @Test
    fun defaultPostQueueAndFfmpegSettingsMatchExpectations() {
        val defaults = UdmSettings()
        assertEquals(PostQueueAction.NOTIFY_ONLY, defaults.postQueueAction)
        assertTrue(defaults.ffmpegEngineEnabled)
        assertEquals("auto", defaults.defaultRemuxContainer)
    }
}
