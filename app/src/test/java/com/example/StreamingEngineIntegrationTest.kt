package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.DownloadChunkEntity
import com.example.data.local.DownloadDao
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.data.preferences.SettingsRepository
import com.example.download.DashManifestParser
import com.example.download.DashMuxer
import com.example.download.DownloadEngine
import com.example.download.DownloadPartStore
import com.example.download.HlsMuxer
import com.example.download.StreamContainerMuxer
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StreamingEngineIntegrationTest {

    private lateinit var context: Context
    private lateinit var tempDir: File
    private lateinit var okHttpClient: OkHttpClient
    private val servers = mutableListOf<HttpServer>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        okHttpClient = OkHttpClient.Builder().build()
        tempDir = Files.createTempDirectory("udm_stream_test").toFile()
    }

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop(0) } }
        servers.clear()
        runCatching { tempDir.deleteRecursively() }
    }

    private fun startRootServer(handler: (com.sun.net.httpserver.HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { ex ->
            try {
                handler(ex)
            } catch (_: Exception) {
                runCatching { ex.close() }
            }
        }
        server.start()
        servers.add(server)
        return server
    }

    private fun fakeMp4Bytes(tag: Byte, length: Int = 2048): ByteArray {
        val out = ByteArray(length) { i -> ((i * 17 + tag.toInt()) and 0xFF).toByte() }
        // ISO BMFF ftyp header
        out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 0x18
        out[4] = 'f'.code.toByte(); out[5] = 't'.code.toByte(); out[6] = 'y'.code.toByte(); out[7] = 'p'.code.toByte()
        return out
    }

    private fun fakeWebmBytes(tag: Byte, length: Int = 2048): ByteArray {
        val out = ByteArray(length) { i -> ((i * 19 + tag.toInt()) and 0xFF).toByte() }
        out[0] = 0x1A.toByte(); out[1] = 0x45.toByte(); out[2] = 0xDF.toByte(); out[3] = 0xA3.toByte()
        return out
    }

    private fun fakeTsBytes(tag: Byte, packets: Int = 4): ByteArray {
        val out = ByteArray(packets * 188) { i -> ((i * 13 + tag.toInt()) and 0xFF).toByte() }
        for (p in 0 until packets) {
            out[p * 188] = 0x47.toByte()
        }
        return out
    }

    // -------------------------------------------------------------------------
    // 1. StreamContainerMuxer validation & language helpers
    // -------------------------------------------------------------------------

    @Test
    fun containerValidationDetectsMagicBytesAndRejectsHtmlErrorPages() {
        val mp4 = File(tempDir, "sample.mp4").apply { writeBytes(fakeMp4Bytes(1)) }
        val webm = File(tempDir, "sample.webm").apply { writeBytes(fakeWebmBytes(2)) }
        val ts = File(tempDir, "sample.ts").apply { writeBytes(fakeTsBytes(3)) }
        val htmlAsMp4 = File(tempDir, "broken.mp4").apply {
            writeText("<!DOCTYPE html><html><body>403 Forbidden</body></html>")
        }
        val htmlAsMov = File(tempDir, "broken.mov").apply {
            writeText("<html><body>Access Denied</body></html>")
        }
        val xmlAsWebm = File(tempDir, "broken.webm").apply {
            writeText("<?xml version=\"1.0\"?><Error><Code>ExpiredToken</Code></Error>")
        }

        assertTrue(StreamContainerMuxer.looksLikeMp4(mp4))
        assertTrue(StreamContainerMuxer.looksLikeWebmOrMkv(webm))
        assertTrue(StreamContainerMuxer.looksLikeMpegTs(ts))
        assertTrue(StreamContainerMuxer.looksLikeHtmlError(htmlAsMp4))

        assertTrue(StreamContainerMuxer.isPlausibleMediaOutput(mp4, "sample.mp4"))
        assertTrue(StreamContainerMuxer.isPlausibleMediaOutput(webm, "sample.webm"))
        assertTrue(StreamContainerMuxer.isPlausibleMediaOutput(ts, "sample.ts"))
        assertFalse(StreamContainerMuxer.isPlausibleMediaOutput(htmlAsMp4, "broken.mp4"))
        assertFalse(StreamContainerMuxer.isPlausibleMediaOutput(htmlAsMov, "broken.mov"))
        assertFalse(StreamContainerMuxer.isPlausibleMediaOutput(xmlAsWebm, "broken.webm"))
    }

    @Test
    fun languagePreferenceNormalizationAndMatching() {
        assertEquals("en", StreamContainerMuxer.normalizeLanguagePreference("English (EN)"))
        assertEquals("ur", StreamContainerMuxer.normalizeLanguagePreference("Urdu (UR)"))
        assertEquals("hi", StreamContainerMuxer.normalizeLanguagePreference("hi-IN"))
        assertTrue(StreamContainerMuxer.languageMatches("ur", "Urdu", "Urdu (UR)"))
        assertTrue(StreamContainerMuxer.languageMatches("en-US", "Main Audio", "English (EN)"))
        assertTrue(StreamContainerMuxer.languageMatches("", "Hindi Stereo", "hi"))
        assertFalse(StreamContainerMuxer.languageMatches("fr", "French", "English (EN)"))
    }

    // -------------------------------------------------------------------------
    // 2. DashManifestParser tests
    // -------------------------------------------------------------------------

    @Test
    fun dashParserSupportsIsoDurations() {
        assertEquals(3723.5, DashManifestParser.parseIsoDurationSec("PT1H2M3.5S"), 0.001)
        assertEquals(86410.0, DashManifestParser.parseIsoDurationSec("P1DT0H0M10S"), 0.001)
        assertEquals(2.0, DashManifestParser.parseIsoDurationSec("PT2.0S"), 0.001)
        assertEquals(0.0, DashManifestParser.parseIsoDurationSec(""), 0.001)
    }

    @Test
    fun dashParserParsesSegmentTimelineAndSelectsQualityAndLanguage() {
        val mpd = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT12S">
              <BaseURL>https://cdn.example.com/vod/</BaseURL>
              <Period>
                <AdaptationSet mimeType="video/mp4" contentType="video">
                  <Representation id="v360" bandwidth="800000" width="640" height="360" codecs="avc1.4d401e">
                    <SegmentTemplate timescale="1000" initialization="init_${'$'}RepresentationID${'$'}.m4s" media="seg_${'$'}RepresentationID${'$'}_${'$'}Time${'$'}.m4s">
                      <SegmentTimeline>
                        <S t="0" d="4000" r="2"/>
                      </SegmentTimeline>
                    </SegmentTemplate>
                  </Representation>
                  <Representation id="v720" bandwidth="2500000" width="1280" height="720" codecs="avc1.64001f">
                    <SegmentTemplate timescale="1000" initialization="init_${'$'}RepresentationID${'$'}.m4s" media="seg_${'$'}RepresentationID${'$'}_${'$'}Time${'$'}.m4s">
                      <SegmentTimeline>
                        <S t="0" d="4000" r="2"/>
                      </SegmentTimeline>
                    </SegmentTemplate>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet mimeType="audio/mp4" contentType="audio" lang="en">
                  <Representation id="a_en" bandwidth="128000" codecs="mp4a.40.2">
                    <SegmentTemplate timescale="1000" initialization="audio_en_init.m4s" media="audio_en_${'$'}Number%05d${'$'}.m4s" duration="4000" startNumber="1"/>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet mimeType="audio/mp4" contentType="audio" lang="ur">
                  <Representation id="a_ur" bandwidth="128000" codecs="mp4a.40.2">
                    <SegmentTemplate timescale="1000" initialization="audio_ur_init.m4s" media="audio_ur_${'$'}Number%05d${'$'}.m4s" duration="4000" startNumber="1"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        val parsed = DashManifestParser.parse("https://origin.example.com/manifest.mpd", mpd)
        assertFalse(parsed.isLive)
        assertEquals(12.0, parsed.durationSec, 0.01)
        assertEquals(2, parsed.videoRepresentations.size)
        assertEquals(2, parsed.audioRepresentations.size)

        val bestVideo = DashManifestParser.selectVideoRepresentation(parsed.videoRepresentations, "Best")
        assertEquals("v720", bestVideo?.id)
        assertEquals("https://cdn.example.com/vod/init_v720.m4s", bestVideo?.initUrl)
        assertEquals(3, bestVideo?.segments?.size)
        assertEquals("https://cdn.example.com/vod/seg_v720_0.m4s", bestVideo?.segments?.get(0)?.url)
        assertEquals("https://cdn.example.com/vod/seg_v720_8000.m4s", bestVideo?.segments?.get(2)?.url)

        val lowVideo = DashManifestParser.selectVideoRepresentation(parsed.videoRepresentations, "360p")
        assertEquals("v360", lowVideo?.id)

        val urduAudio = DashManifestParser.selectAudioRepresentation(parsed.audioRepresentations, "Urdu (UR)")
        assertEquals("a_ur", urduAudio?.id)
        assertEquals("https://cdn.example.com/vod/audio_ur_00001.m4s", urduAudio?.segments?.get(0)?.url)
        assertEquals("https://cdn.example.com/vod/audio_ur_00003.m4s", urduAudio?.segments?.get(2)?.url)
    }

    @Test
    fun dashParserSupportsSegmentListSegmentBaseDynamicAndDrmDetection() {
        val listMpd = """
            <MPD type="static" mediaPresentationDuration="PT6S">
              <Period>
                <AdaptationSet mimeType="video/webm">
                  <Representation id="vp9" bandwidth="1500000" width="1280" height="720" codecs="vp9">
                    <SegmentList duration="3000" timescale="1000">
                      <Initialization sourceURL="vp9_init.webm"/>
                      <SegmentURL media="vp9_1.webm"/>
                      <SegmentURL media="vp9_2.webm" mediaRange="100-500"/>
                    </SegmentList>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val parsedList = DashManifestParser.parse("https://host/list/main.mpd", listMpd)
        val vp9 = parsedList.videoRepresentations.single()
        assertEquals("https://host/list/vp9_init.webm", vp9.initUrl)
        assertEquals(2, vp9.segments.size)
        assertEquals("bytes=100-500", vp9.segments[1].byteRangeHeader)

        val baseMpd = """
            <MPD type="static" mediaPresentationDuration="PT10S">
              <Period>
                <AdaptationSet mimeType="video/mp4">
                  <Representation id="sb" bandwidth="900000" width="640" height="360">
                    <BaseURL>https://host/video_full.mp4</BaseURL>
                    <SegmentBase indexRange="800-1200">
                      <Initialization range="0-799"/>
                    </SegmentBase>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val parsedBase = DashManifestParser.parse("https://host/base.mpd", baseMpd)
        val sb = parsedBase.videoRepresentations.single()
        assertEquals("https://host/video_full.mp4", sb.initUrl)
        assertEquals("bytes=0-799", sb.initRangeHeader)
        assertEquals(1, sb.segments.size)
        assertEquals("bytes=800-", sb.segments[0].byteRangeHeader)

        val drmMpd = """
            <MPD type="dynamic" minimumUpdatePeriod="PT2S" timeShiftBufferDepth="PT30S">
              <Period>
                <AdaptationSet mimeType="video/mp4">
                  <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
                  <Representation id="enc" bandwidth="1200000" width="1280" height="720">
                    <SegmentTemplate media="seg_${'$'}Number${'$'}.m4s" duration="2000" timescale="1000" startNumber="1"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val parsedDrm = DashManifestParser.parse("https://host/live/drm.mpd", drmMpd)
        assertTrue(parsedDrm.isLive)
        assertEquals(2.0, parsedDrm.minUpdatePeriodSec, 0.01)
        assertTrue(parsedDrm.videoRepresentations.single().isDrmProtected)
    }

    // -------------------------------------------------------------------------
    // 3. End-to-end DASH VOD + Token Rotation Resume + DRM rejection + Live Recording
    // -------------------------------------------------------------------------

    @Test
    fun dashVodDownloadsM4sSegmentsInOrderAndResumesAcrossTokenRotation() = runBlocking {
        val initData = fakeMp4Bytes(0x10, 512)
        val seg1 = fakeMp4Bytes(0x20, 1024)
        val seg2 = fakeMp4Bytes(0x30, 1024)
        val requestedPaths = CopyOnWriteArrayList<String>()

        val server = startRootServer { ex ->
            val path = ex.requestURI.path
            requestedPaths.add(ex.requestURI.toString())
            val token = ex.requestURI.query.orEmpty()
            when (path) {
                "/vod/stream.mpd" -> {
                    val xml = """
                        <MPD type="static" mediaPresentationDuration="PT8S">
                          <Period>
                            <AdaptationSet mimeType="video/mp4">
                              <Representation id="v1" bandwidth="500000" width="1280" height="720">
                                <SegmentTemplate timescale="1000" initialization="init.m4s?$token" media="seg_${'$'}Number${'$'}.m4s?$token" duration="4000" startNumber="1"/>
                              </Representation>
                            </AdaptationSet>
                          </Period>
                        </MPD>
                    """.trimIndent().toByteArray()
                    ex.responseHeaders.set("Content-Type", "application/dash+xml")
                    ex.sendResponseHeaders(200, xml.size.toLong())
                    ex.responseBody.use { it.write(xml) }
                }
                "/vod/init.m4s" -> {
                    ex.sendResponseHeaders(200, initData.size.toLong())
                    ex.responseBody.use { it.write(initData) }
                }
                "/vod/seg_1.m4s" -> {
                    ex.sendResponseHeaders(200, seg1.size.toLong())
                    ex.responseBody.use { it.write(seg1) }
                }
                "/vod/seg_2.m4s" -> {
                    ex.sendResponseHeaders(200, seg2.size.toLong())
                    ex.responseBody.use { it.write(seg2) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }

        val workDir = File(tempDir, "dash_vod")
        val outFile = File(tempDir, "dash_out.mp4")
        val dashMuxer = DashMuxer { okHttpClient }

        // First run with token=old: verify full ordered assembly
        val res1 = dashMuxer.downloadAndMux(
            mpdUrl = "http://127.0.0.1:${server.address.port}/vod/stream.mpd?token=old",
            headers = emptyMap(),
            workDir = workDir,
            outputBaseFile = outFile,
            preferredQuality = "Best",
            preferredLanguage = "",
            concurrency = 2,
            onProgress = {},
            onMuxing = {}
        )
        assertTrue(res1.file.exists())
        assertEquals("mp4", res1.extension)
        assertArrayEquals(initData + seg1 + seg2, res1.file.readBytes())

        // Second run with rotated token=new while workDir segments remain:
        // pinned manifest should skip re-downloading init, seg_1, and seg_2
        requestedPaths.clear()
        val res2 = dashMuxer.downloadAndMux(
            mpdUrl = "http://127.0.0.1:${server.address.port}/vod/stream.mpd?token=new",
            headers = emptyMap(),
            workDir = workDir,
            outputBaseFile = outFile,
            preferredQuality = "Best",
            preferredLanguage = "",
            concurrency = 2,
            onProgress = {},
            onMuxing = {}
        )
        assertTrue(res2.file.exists())
        val segmentRefetches = requestedPaths.filter { it.endsWith("m4s?token=new") || it.contains(".m4s") }
        assertTrue("Expected zero segment refetches after resume with rotated token, got: $segmentRefetches", segmentRefetches.isEmpty())
    }

    @Test
    fun dashDrmStreamFailsWithClearMessage() = runBlocking {
        val server = startRootServer { ex ->
            val xml = """
                <MPD type="static" mediaPresentationDuration="PT8S">
                  <Period>
                    <AdaptationSet mimeType="video/mp4">
                      <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
                      <Representation id="v1" bandwidth="500000" width="1280" height="720">
                        <SegmentTemplate timescale="1000" media="seg_${'$'}Number${'$'}.m4s" duration="4000" startNumber="1"/>
                      </Representation>
                    </AdaptationSet>
                  </Period>
                </MPD>
            """.trimIndent().toByteArray()
            ex.sendResponseHeaders(200, xml.size.toLong())
            ex.responseBody.use { it.write(xml) }
        }
        val dashMuxer = DashMuxer { okHttpClient }
        try {
            dashMuxer.downloadAndMux(
                mpdUrl = "http://127.0.0.1:${server.address.port}/drm.mpd",
                headers = emptyMap(),
                workDir = File(tempDir, "dash_drm"),
                outputBaseFile = File(tempDir, "drm.mp4"),
                preferredQuality = "Best",
                preferredLanguage = "",
                concurrency = 1,
                onProgress = {},
                onMuxing = {}
            )
            fail("Expected DRM DASH stream to throw")
        } catch (e: IllegalStateException) {
            assertTrue("Expected DRM message, got: ${e.message}", e.message.orEmpty().contains("DRM", ignoreCase = true))
        }
    }

    @Test
    fun dashLiveRecordingRefreshesAndFinalizesOnGracefulStop() = runBlocking {
        val initData = fakeMp4Bytes(0x01, 256)
        val segs = (1..4).associateWith { fakeMp4Bytes(it.toByte(), 512) }
        val manifestHits = AtomicInteger(0)
        val stopFlag = AtomicBoolean(false)

        val server = startRootServer { ex ->
            when (val path = ex.requestURI.path) {
                "/live/stream.mpd" -> {
                    val hit = manifestHits.incrementAndGet()
                    val lastSeg = if (hit <= 1) 2 else 3
                    val sXml = (1..lastSeg).joinToString("\n") { n ->
                        """<S t="${(n - 1) * 1000}" d="1000"/>"""
                    }
                    val xml = """
                        <MPD type="dynamic" minimumUpdatePeriod="PT0.2S">
                          <Period>
                            <AdaptationSet mimeType="video/mp4">
                              <Representation id="lv1" bandwidth="500000" width="1280" height="720">
                                <SegmentTemplate timescale="1000" initialization="init.m4s" media="seg_${'$'}Time${'$'}.m4s">
                                  <SegmentTimeline>
                                    $sXml
                                  </SegmentTimeline>
                                </SegmentTemplate>
                              </Representation>
                            </AdaptationSet>
                          </Period>
                        </MPD>
                    """.trimIndent().toByteArray()
                    ex.responseHeaders.set("Content-Type", "application/dash+xml")
                    ex.sendResponseHeaders(200, xml.size.toLong())
                    ex.responseBody.use { it.write(xml) }
                }
                "/live/init.m4s" -> {
                    ex.sendResponseHeaders(200, initData.size.toLong())
                    ex.responseBody.use { it.write(initData) }
                }
                "/live/seg_0.m4s" -> { ex.sendResponseHeaders(200, segs[1]!!.size.toLong()); ex.responseBody.use { it.write(segs[1]!!) } }
                "/live/seg_1000.m4s" -> { ex.sendResponseHeaders(200, segs[2]!!.size.toLong()); ex.responseBody.use { it.write(segs[2]!!) } }
                "/live/seg_2000.m4s" -> {
                    ex.sendResponseHeaders(200, segs[3]!!.size.toLong())
                    ex.responseBody.use { it.write(segs[3]!!) }
                    stopFlag.set(true) // stop gracefully right after picking up the new live segment
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }

        val liveDetected = AtomicBoolean(false)
        val dashMuxer = DashMuxer { okHttpClient }
        val res = withTimeout(10_000L) {
            dashMuxer.downloadAndMux(
                mpdUrl = "http://127.0.0.1:${server.address.port}/live/stream.mpd",
                headers = emptyMap(),
                workDir = File(tempDir, "dash_live"),
                outputBaseFile = File(tempDir, "dash_live.mp4"),
                preferredQuality = "Best",
                preferredLanguage = "",
                concurrency = 1,
                onLiveDetected = { liveDetected.set(true) },
                shouldStopLive = { stopFlag.get() },
                onProgress = {},
                onMuxing = {}
            )
        }
        assertTrue(liveDetected.get())
        assertTrue(res.isLiveRecording)
        assertTrue(res.recordedDurationSec >= 3.0)
        assertArrayEquals(initData + segs[1]!! + segs[2]!! + segs[3]!!, res.file.readBytes())
    }

    // -------------------------------------------------------------------------
    // 4. End-to-end HLS tests (TS, fMP4, language selection, DRM, Live)
    // -------------------------------------------------------------------------

    @Test
    fun hlsFmp4AndLanguageSelectionWorkEndToEnd() = runBlocking {
        val initData = fakeMp4Bytes(0x41, 256)
        val seg1 = fakeMp4Bytes(0x42, 512)
        val seg2 = fakeMp4Bytes(0x43, 512)
        val audioRequests = CopyOnWriteArrayList<String>()

        val server = startRootServer { ex ->
            when (ex.requestURI.path) {
                "/hls/master.m3u8" -> {
                    val body = """
                        #EXTM3U
                        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",LANGUAGE="en",DEFAULT=YES,URI="audio_en.m3u8"
                        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Urdu",LANGUAGE="ur",DEFAULT=NO,URI="audio_ur.m3u8"
                        #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720,AUDIO="aud"
                        video_720.m3u8
                    """.trimIndent().toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/hls/video_720.m3u8" -> {
                    val body = """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:4
                        #EXT-X-MAP:URI="init.mp4"
                        #EXTINF:4.0,
                        s1.m4s
                        #EXTINF:4.0,
                        s2.m4s
                        #EXT-X-ENDLIST
                    """.trimIndent().toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/hls/audio_en.m3u8", "/hls/audio_ur.m3u8" -> {
                    audioRequests.add(ex.requestURI.path)
                    // Intentionally return empty playlist with ENDLIST so test verifies language selection
                    // without requiring hardware MediaMuxer in Robolectric JVM
                    val body = "#EXTM3U\n#EXT-X-ENDLIST\n".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/hls/init.mp4" -> { ex.sendResponseHeaders(200, initData.size.toLong()); ex.responseBody.use { it.write(initData) } }
                "/hls/s1.m4s" -> { ex.sendResponseHeaders(200, seg1.size.toLong()); ex.responseBody.use { it.write(seg1) } }
                "/hls/s2.m4s" -> { ex.sendResponseHeaders(200, seg2.size.toLong()); ex.responseBody.use { it.write(seg2) } }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }

        val hlsMuxer = HlsMuxer { okHttpClient }
        val result = hlsMuxer.downloadAndMuxToMp4(
            playlistUrl = "http://127.0.0.1:${server.address.port}/hls/master.m3u8",
            headers = emptyMap(),
            workDir = File(tempDir, "hls_fmp4"),
            outputFile = File(tempDir, "hls_fmp4.mp4"),
            preferredQuality = "720p",
            concurrency = 2,
            preferredLanguage = "Urdu (UR)",
            onProgress = {},
            onMuxing = {}
        )
        assertTrue("Expected Urdu audio playlist to be selected, saw: $audioRequests", audioRequests.contains("/hls/audio_ur.m3u8"))
        assertFalse("Did not expect English audio playlist to be picked", audioRequests.contains("/hls/audio_en.m3u8"))
        assertTrue(result.isMp4Container)
        assertArrayEquals(initData + seg1 + seg2, result.file.readBytes())
    }

    @Test
    fun hlsSampleAesDrmIsRejectedClearly() = runBlocking {
        val server = startRootServer { ex ->
            val body = """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://key"
                #EXTINF:4.0,
                seg0.ts
                #EXT-X-ENDLIST
            """.trimIndent().toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        val hlsMuxer = HlsMuxer { okHttpClient }
        try {
            hlsMuxer.downloadAndMuxToMp4(
                playlistUrl = "http://127.0.0.1:${server.address.port}/drm.m3u8",
                headers = emptyMap(),
                workDir = File(tempDir, "hls_drm"),
                outputFile = File(tempDir, "drm.mp4"),
                preferredQuality = "Best",
                concurrency = 1,
                onProgress = {},
                onMuxing = {}
            )
            fail("Expected SAMPLE-AES DRM playlist to throw")
        } catch (e: IllegalStateException) {
            assertTrue("Expected DRM/encryption message, got: ${e.message}", e.message.orEmpty().contains("DRM", ignoreCase = true) || e.message.orEmpty().contains("SAMPLE-AES", ignoreCase = true))
        }
    }

    @Test
    fun hlsLiveRecordingRefreshesAndStopsGracefully() = runBlocking {
        val ts1 = fakeTsBytes(1, 2)
        val ts2 = fakeTsBytes(2, 2)
        val ts3 = fakeTsBytes(3, 2)
        val hits = AtomicInteger(0)
        val stopFlag = AtomicBoolean(false)

        val server = startRootServer { ex ->
            when (ex.requestURI.path) {
                "/live.m3u8" -> {
                    val hit = hits.incrementAndGet()
                    val body = if (hit <= 1) {
                        """
                            #EXTM3U
                            #EXT-X-TARGETDURATION:2
                            #EXTINF:2.0,
                            t1.ts
                            #EXTINF:2.0,
                            t2.ts
                        """.trimIndent()
                    } else {
                        """
                            #EXTM3U
                            #EXT-X-TARGETDURATION:2
                            #EXTINF:2.0,
                            t2.ts
                            #EXTINF:2.0,
                            t3.ts
                        """.trimIndent()
                    }.toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/t1.ts" -> { ex.sendResponseHeaders(200, ts1.size.toLong()); ex.responseBody.use { it.write(ts1) } }
                "/t2.ts" -> { ex.sendResponseHeaders(200, ts2.size.toLong()); ex.responseBody.use { it.write(ts2) } }
                "/t3.ts" -> {
                    ex.sendResponseHeaders(200, ts3.size.toLong())
                    ex.responseBody.use { it.write(ts3) }
                    stopFlag.set(true)
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }

        val liveSeen = AtomicBoolean(false)
        val hlsMuxer = HlsMuxer { okHttpClient }
        val result = withTimeout(10_000L) {
            hlsMuxer.downloadAndMuxToMp4(
                playlistUrl = "http://127.0.0.1:${server.address.port}/live.m3u8",
                headers = emptyMap(),
                workDir = File(tempDir, "hls_live"),
                outputFile = File(tempDir, "hls_live.mp4"),
                preferredQuality = "Best",
                concurrency = 1,
                onLiveDetected = { liveSeen.set(true) },
                shouldStopLive = { stopFlag.get() },
                onProgress = {},
                onMuxing = {}
            )
        }
        assertTrue(liveSeen.get())
        assertTrue(result.isLiveRecording)
        assertTrue(result.recordedDurationSec >= 6.0)
        // t2 must NOT be duplicated even though it appeared in both playlist refreshes
        assertArrayEquals(ts1 + ts2 + ts3, result.file.readBytes())
    }

    // -------------------------------------------------------------------------
    // 5. DownloadEngine DASH metadata probe + Direct MP4/WebM + non-contiguous range safeguard
    // -------------------------------------------------------------------------

    @Test
    fun engineProbesDashVodAndLiveManifestsCorrectly() = runBlocking {
        val server = startRootServer { ex ->
            val xml = when (ex.requestURI.path) {
                "/static.mpd" -> """
                    <MPD type="static" mediaPresentationDuration="PT10S">
                      <Period>
                        <AdaptationSet mimeType="video/mp4">
                          <Representation id="v1" bandwidth="800000" width="1280" height="720">
                            <SegmentTemplate timescale="1000" media="s_${'$'}Number${'$'}.m4s" duration="5000" startNumber="1"/>
                          </Representation>
                        </AdaptationSet>
                      </Period>
                    </MPD>
                """.trimIndent()
                else -> """
                    <MPD type="dynamic" minimumUpdatePeriod="PT2S">
                      <Period>
                        <AdaptationSet mimeType="video/mp4">
                          <Representation id="v1" bandwidth="800000" width="1280" height="720">
                            <SegmentTemplate timescale="1000" media="s_${'$'}Number${'$'}.m4s" duration="2000" startNumber="1"/>
                          </Representation>
                        </AdaptationSet>
                      </Period>
                    </MPD>
                """.trimIndent()
            }.toByteArray()
            ex.responseHeaders.set("Content-Type", "application/dash+xml")
            ex.sendResponseHeaders(200, xml.size.toLong())
            ex.responseBody.use { it.write(xml) }
        }

        val dao = FakeDao()
        val repo = SettingsRepository(context)
        val engine = DownloadEngine(context, dao, repo) { okHttpClient }

        val vodProbe = engine.probeDownloadMetadata("http://127.0.0.1:${server.address.port}/static.mpd")
        assertTrue(vodProbe.isHls)
        assertTrue(vodProbe.acceptRanges)
        assertTrue(vodProbe.contentLength > 0L)

        val liveProbe = engine.probeDownloadMetadata("http://127.0.0.1:${server.address.port}/live.mpd")
        assertTrue(liveProbe.isHls)
        assertFalse(liveProbe.acceptRanges)
        assertEquals(-1L, liveProbe.contentLength)
    }

    @Test
    fun nonContiguousSavedPartsArePreservedWhenServerDropsRangeSupport() = runBlocking {
        val totalSize = 512 * 1024
        val server = startRootServer { ex ->
            val payload = fakeMp4Bytes(9, totalSize)
            ex.responseHeaders.set("Accept-Ranges", "bytes")
            ex.responseHeaders.set("ETag", "\"v1\"")
            if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                ex.responseHeaders.set("Content-Length", totalSize.toString())
                ex.sendResponseHeaders(200, -1)
            } else {
                // Deliberately ignore Range header and reply 200 to simulate server dropping range support
                ex.responseHeaders.set("Content-Length", totalSize.toString())
                ex.sendResponseHeaders(200, totalSize.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }

        val dao = FakeDao()
        val repo = SettingsRepository(context)
        val engine = DownloadEngine(context, dao, repo) { okHttpClient }
        val activeDir = File(context.filesDir, "udm_active").apply { mkdirs() }
        val id = "dl_noncontig"
        val partsDir = DownloadPartStore.partsDirFor(activeDir, id).apply { mkdirs() }

        // Chunk 0 has 0 bytes on disk; chunk 1 already saved 128 KB
        val savedChunk1Bytes = fakeMp4Bytes(5, 128 * 1024)
        DownloadPartStore.partFileInDir(partsDir, 1).writeBytes(savedChunk1Bytes)
        dao.upsert(
            DownloadEntity(
                id = id,
                fileName = "movie.mp4",
                url = "http://127.0.0.1:${server.address.port}/movie.mp4",
                mimeType = "video/mp4",
                totalBytes = totalSize.toLong(),
                downloadedBytes = savedChunk1Bytes.size.toLong(),
                supportsRange = true,
                etag = "\"v1\"",
                partsCount = 2,
                status = DownloadStatus.QUEUED
            )
        )
        dao.upsertChunks(
            listOf(
                DownloadChunkEntity(id, 0, 0L, 262_143L, 0L, false),
                DownloadChunkEntity(id, 1, 262_144L, totalSize - 1L, 262_144L + savedChunk1Bytes.size, false)
            )
        )

        // Ensure Robolectric reports active internet capability for DownloadEngine.isAnyNetworkConnected()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val activeNet = cm.activeNetwork
        if (activeNet != null) {
            val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
            org.robolectric.Shadows.shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            org.robolectric.Shadows.shadowOf(cm).setNetworkCapabilities(activeNet, caps)
        }

        engine.resumeDownload(id)
        val after = try {
            withTimeout(10_000L) {
                while (true) {
                    val cur = dao.getById(id)
                    if (cur != null && (cur.status == DownloadStatus.ERROR || cur.status == DownloadStatus.FINISHED || cur.status == DownloadStatus.PAUSED)) {
                        break
                    }
                    kotlinx.coroutines.delay(50L)
                }
                dao.getById(id)
            }
        } catch (t: Throwable) {
            val cur = dao.getById(id)
            throw AssertionError("Timed out waiting for download; last status=${cur?.status}, err=${cur?.errorMessage}", t)
        }
        assertNotNull(after)
        assertEquals("Expected ERROR, got ${after!!.status} (${after.errorMessage})", DownloadStatus.ERROR, after.status)
        assertTrue("Expected partsDir to be preserved", DownloadPartStore.partFileInDir(partsDir, 1).exists())
        assertEquals(savedChunk1Bytes.size.toLong(), DownloadPartStore.partFileInDir(partsDir, 1).length())
        assertTrue("Expected message about preserved bytes, got: ${after.errorMessage}", after.errorMessage.contains("preserved", ignoreCase = true))

        // Cleanup test artifact
        partsDir.deleteRecursively()
        Unit
    }

    private class FakeDao : DownloadDao {
        private val items = MutableStateFlow<Map<String, DownloadEntity>>(emptyMap())
        private val chunks = mutableMapOf<String, MutableMap<Int, DownloadChunkEntity>>()

        override fun observeAll(): Flow<List<DownloadEntity>> = items.map { it.values.toList() }
        override suspend fun getAllOnce(): List<DownloadEntity> = items.value.values.toList()
        override suspend fun getPausedDownloads(): List<DownloadEntity> =
            items.value.values.filter { it.status == DownloadStatus.PAUSED }
        override suspend fun countScheduledPaused(): Int =
            items.value.values.count { it.status == DownloadStatus.PAUSED && it.errorMessage.startsWith("Scheduled for", ignoreCase = true) }
        override suspend fun getActiveAndQueuedIds(): List<String> =
            items.value.values.filter {
                it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.MUXING
            }.map { it.id }
        override suspend fun getFinishedIds(): List<String> =
            items.value.values.filter { it.status == DownloadStatus.FINISHED }.map { it.id }
        override suspend fun getPerItemSpeedLimit(id: String): Long? = items.value[id]?.perItemSpeedLimitBytesPerSec
        override suspend fun findByFileNameAndHidden(fileName: String, hiddenFile: Boolean): List<DownloadEntity> =
            items.value.values.filter { it.fileName.equals(fileName, ignoreCase = true) && it.hiddenFile == hiddenFile }
        override suspend fun getQueuedDownloads(): List<DownloadEntity> =
            items.value.values.filter { it.status == DownloadStatus.QUEUED }
        override suspend fun getFileNamesInFolder(saveFolder: String, hiddenFile: Boolean): List<String> =
            items.value.values.filter { it.saveFolder.equals(saveFolder, ignoreCase = true) && it.hiddenFile == hiddenFile }.map { it.fileName }
        override suspend fun getById(id: String): DownloadEntity? = items.value[id]
        override suspend fun upsert(item: DownloadEntity) { items.value = items.value + (item.id to item) }
        override suspend fun updateProgress(
            id: String,
            downloadedBytes: Long,
            totalBytes: Long,
            speed: Long,
            status: DownloadStatus,
            error: String
        ) {
            val cur = items.value[id] ?: return
            items.value = items.value + (id to cur.copy(
                downloadedBytes = downloadedBytes,
                totalBytes = totalBytes,
                speedBytesPerSec = speed,
                status = status,
                errorMessage = error
            ))
        }
        override suspend fun updateStatus(id: String, status: DownloadStatus, error: String) {
            val cur = items.value[id] ?: return
            items.value = items.value + (id to cur.copy(status = status, speedBytesPerSec = 0L, errorMessage = error))
        }
        override suspend fun updateDownloadedBytesOnly(id: String, downloadedBytes: Long) {
            val cur = items.value[id] ?: return
            items.value = items.value + (id to cur.copy(downloadedBytes = downloadedBytes, speedBytesPerSec = 0L))
        }
        override suspend fun updateValidators(id: String, etag: String, lastModified: String) {
            val cur = items.value[id] ?: return
            items.value = items.value + (id to cur.copy(etag = etag, lastModified = lastModified))
        }
        override suspend fun updateRetryCount(id: String, retryCount: Int) {
            val cur = items.value[id] ?: return
            items.value = items.value + (id to cur.copy(retryCount = retryCount))
        }
        override suspend fun refreshUrl(
            id: String,
            newUrl: String,
            headersJson: String,
            isHls: Boolean,
            mimeType: String,
            newPageUrl: String,
            status: DownloadStatus
        ) {
            val cur = items.value[id] ?: return
            items.value = items.value + (
                id to cur.copy(
                    url = newUrl,
                    headersJson = headersJson,
                    isHls = isHls,
                    mimeType = mimeType,
                    pageUrl = if (newPageUrl.isNotBlank()) newPageUrl else cur.pageUrl,
                    etag = "",
                    lastModified = "",
                    retryCount = 0,
                    speedBytesPerSec = 0L,
                    status = status,
                    errorMessage = ""
                )
            )
        }
        override suspend fun updateFileLocation(id: String, fileName: String, localPath: String, contentUri: String) {
            val cur = items.value[id] ?: return
            items.value = items.value + (id to cur.copy(fileName = fileName, localPath = localPath, contentUri = contentUri))
        }
        override suspend fun updateQueuePriority(id: String, priority: Int) {
            val cur = items.value[id] ?: return
            items.value = items.value + (id to cur.copy(queuePriority = priority))
        }
        override suspend fun getMaxQueuePriority(): Int = items.value.values.maxOfOrNull { it.queuePriority } ?: 0
        override suspend fun updatePerItemSpeedLimit(id: String, bytesPerSec: Long) {
            val cur = items.value[id] ?: return
            items.value = items.value + (id to cur.copy(perItemSpeedLimitBytesPerSec = bytesPerSec))
        }
        override suspend fun updateOutputContainer(id: String, container: String) {
            val cur = items.value[id] ?: return
            items.value = items.value + (id to cur.copy(outputContainer = container))
        }
        override suspend fun resumeAllPaused() {
            items.value = items.value.mapValues { (_, v) ->
                if (v.status == DownloadStatus.PAUSED) v.copy(status = DownloadStatus.QUEUED, speedBytesPerSec = 0L, errorMessage = "") else v
            }
        }
        override suspend fun deleteFinished() {
            items.value = items.value.filterValues { it.status != DownloadStatus.FINISHED }
        }
        override suspend fun deleteById(id: String) { items.value = items.value - id }
        override suspend fun getChunks(downloadId: String): List<DownloadChunkEntity> =
            chunks[downloadId]?.values?.sortedBy { it.startByte }.orEmpty()
        override fun observeChunks(downloadId: String): Flow<List<DownloadChunkEntity>> =
            MutableStateFlow(chunks[downloadId]?.values?.sortedBy { it.startByte }.orEmpty())
        override suspend fun upsertChunks(chunks: List<DownloadChunkEntity>) {
            chunks.forEach { c -> this.chunks.getOrPut(c.downloadId) { mutableMapOf() }[c.chunkIndex] = c }
        }
        override suspend fun updateChunk(downloadId: String, chunkIndex: Int, currentByte: Long, completed: Boolean) {
            val map = chunks[downloadId] ?: return
            val existing = map[chunkIndex] ?: return
            map[chunkIndex] = existing.copy(currentByte = currentByte, completed = completed)
        }
        override suspend fun deleteChunks(downloadId: String) { chunks.remove(downloadId) }
    }
}
