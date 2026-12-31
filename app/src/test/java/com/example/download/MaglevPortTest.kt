package com.example.download

import com.maglev.engine.browser.FoundClassifier
import com.maglev.engine.browser.MediaHosts
import com.maglev.engine.browser.RegistrableHost
import com.maglev.engine.httpdl.MaglevContentDisposition
import com.maglev.engine.httpdl.MaglevCookies
import com.maglev.engine.httpdl.MaglevDashParser
import com.maglev.engine.httpdl.MaglevHlsParser
import com.maglev.engine.httpdl.MaglevRedirect
import com.maglev.engine.httpdl.MaglevRules
import com.maglev.engine.httpdl.MaglevShareLink
import com.maglev.engine.storage.FreeName
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

/**
 * Verifies the ported Kaos599/Maglev non-torrent modules (naming, cookie scoping,
 * redirect rules, share-link parsing, HLS/DASH parsers, protocol rules, classifier).
 */
class MaglevPortTest {

    @Test
    fun contentDispositionFollowsRfc6266AndPrecedence() {
        assertEquals("report 2024.pdf", MaglevContentDisposition.parseFilename("""attachment; filename="report 2024.pdf""""))
        assertEquals("movie.mkv", MaglevContentDisposition.parseFilename("attachment; filename=movie.mkv"))
        assertEquals("""a"b;c.txt""", MaglevContentDisposition.parseFilename("""attachment; filename="a\"b;c.txt""""))
        assertEquals(
            "naïve café.txt",
            MaglevContentDisposition.parseFilename("""attachment; filename="fallback.txt"; filename*=UTF-8''na%C3%AFve%20caf%C3%A9.txt""")
        )
        assertEquals(
            "été.txt",
            MaglevContentDisposition.parseFilename("attachment; filename*=iso-8859-1'en'%E9t%E9.txt")
        )
        // Bad extended value falls back to plain filename
        assertEquals(
            "ok.txt",
            MaglevContentDisposition.parseFilename("""attachment; filename*=UTF-8''%FF%FE.txt; filename="ok.txt"""")
        )
        assertNull(MaglevContentDisposition.parseFilename("inline"))
    }

    @Test
    fun sanitizeFilenameStripsPathsBidiAndReservedNames() {
        assertEquals("passwd", MaglevContentDisposition.sanitizeFilename("../../etc/passwd"))
        assertEquals("evil.exe", MaglevContentDisposition.sanitizeFilename("C:\\Windows\\evil.exe"))
        assertEquals("a_b_c_d_e_f_g_h.txt", MaglevContentDisposition.sanitizeFilename("a:b*c?d\"e<f>g|h.txt"))
        assertEquals("photogpj.exe", MaglevContentDisposition.sanitizeFilename("photo\u202Egpj.exe"))
        assertEquals("ab.txt", MaglevContentDisposition.sanitizeFilename("a\u200Bb.txt"))
        assertEquals("_CON.txt", MaglevContentDisposition.sanitizeFilename("CON.txt"))
        assertEquals("_nul", MaglevContentDisposition.sanitizeFilename("nul"))
        assertEquals("console.txt", MaglevContentDisposition.sanitizeFilename("console.txt"))

        val longName = "é".repeat(300) + ".mkv"
        val sanitized = MaglevContentDisposition.sanitizeFilename(longName)
        assertTrue(sanitized.toByteArray(Charsets.UTF_8).size <= MaglevContentDisposition.MAX_NAME_BYTES)
        assertTrue(sanitized.endsWith(".mkv"))
    }

    @Test
    fun sniffExtensionIdentifiesCommonContainersAndImages() {
        val mp4 = byteArrayOf(0, 0, 0, 0x18) + "ftypisom".toByteArray()
        assertEquals("mp4", MaglevContentDisposition.sniffExtension(mp4))
        val m4a = byteArrayOf(0, 0, 0, 0x18) + "ftypM4A ".toByteArray()
        assertEquals("m4a", MaglevContentDisposition.sniffExtension(m4a))
        val avif = byteArrayOf(0, 0, 0, 0x18) + "ftypavif".toByteArray()
        assertEquals("avif", MaglevContentDisposition.sniffExtension(avif))

        val ts = ByteArray(400)
        ts[0] = 0x47
        ts[188] = 0x47
        ts[376] = 0x47
        assertEquals("ts", MaglevContentDisposition.sniffExtension(ts))
        assertEquals("mp3", MaglevContentDisposition.sniffExtension("ID3\u0004\u0000\u0000".toByteArray()))
        assertEquals("aac", MaglevContentDisposition.sniffExtension(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte())))
        assertEquals("webm", MaglevContentDisposition.sniffExtension(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "webm".toByteArray()))
        assertEquals("pdf", MaglevContentDisposition.sniffExtension("%PDF-1.7".toByteArray()))
        assertEquals("m3u8", MaglevContentDisposition.sniffExtension("#EXTM3U\n".toByteArray()))
    }

    @Test
    fun freeNamePicksFirstAvailableSuffix() {
        val taken = setOf("a.zip", "a (1).zip")
        assertEquals("a (2).zip", FreeName.pick("a.zip") { it in taken })
        assertEquals("b.zip", FreeName.pick("b.zip") { it in taken })
        assertEquals("noext (1)", FreeName.pick("noext") { it == "noext" })
    }

    @Test
    fun cookiesRespectHostOnlyDomainPathAndSecure() {
        val jar = listOf(
            MaglevCookies.HostCookie(host = "www.site.test", cookie = "only=1", hostOnly = true, path = "/", secure = false),
            MaglevCookies.HostCookie(host = "site.test", cookie = "all=2", hostOnly = false, path = "/", secure = false),
            MaglevCookies.HostCookie(host = "site.test", cookie = "sid=3", hostOnly = false, path = "/v", secure = true)
        )
        assertEquals("sid=3; only=1; all=2", MaglevCookies.pickCookie(jar, null, "", false, "https://www.site.test/v/1.mp4"))
        assertEquals("all=2", MaglevCookies.pickCookie(jar, null, "", false, "http://cdn.site.test/v/1.mp4"))
        assertNull(MaglevCookies.pickCookie(jar, null, "", false, "https://evilsite.test/"))
    }

    @Test
    fun redirectStripsSensitiveHeadersAndBlocksDowngradeAndLan() {
        val picker = MaglevRedirect.CookiePicker.forLink(
            linkUrl = "https://origin.example/video.mp4",
            linkCookie = "session=abc"
        )
        val crossOrigin = MaglevRedirect.nextRequest(
            status = 302,
            location = "https://cdn.other.example/file.mp4",
            prevUrl = "https://origin.example/video.mp4",
            prevMethod = "GET",
            prevHeaders = mapOf(
                "Cookie" to "session=abc",
                "Authorization" to "Bearer secret",
                "Origin" to "https://origin.example",
                "User-Agent" to "UDM"
            ),
            hopsSoFar = 0,
            picker = picker
        )
        assertTrue(crossOrigin is MaglevRedirect.NextResult.Follow)
        val hop = (crossOrigin as MaglevRedirect.NextResult.Follow).hop
        assertNull(hop.headers["Cookie"])
        assertNull(hop.headers["Authorization"])
        assertNull(hop.headers["Origin"])
        assertEquals("UDM", hop.headers["User-Agent"])

        val downgrade = MaglevRedirect.nextRequest(
            status = 302,
            location = "http://origin.example/plain.mp4",
            prevUrl = "https://origin.example/video.mp4",
            prevMethod = "GET",
            prevHeaders = emptyMap(),
            hopsSoFar = 0,
            picker = picker
        )
        assertEquals(MaglevRedirect.NextResult.Failed(MaglevRedirect.SendError.Downgrade), downgrade)

        val lanJump = MaglevRedirect.nextRequest(
            status = 302,
            location = "http://192.168.1.1/admin",
            prevUrl = "http://public.example/go",
            prevMethod = "GET",
            prevHeaders = emptyMap(),
            hopsSoFar = 0,
            picker = picker
        )
        assertEquals(MaglevRedirect.NextResult.Failed(MaglevRedirect.SendError.LocalNetworkRefused), lanJump)
    }

    @Test
    fun shareLinkRecognisesDriveAndMediaFireAndRejectsFolders() {
        val drive = MaglevShareLink.recognise("https://drive.google.com/file/d/1AbCdEfGhIjKlMnOp/view?usp=sharing")
        assertTrue(drive is MaglevShareLink.ShareLink.DriveFile)
        assertTrue(MaglevShareLink.startUrl(drive!!)?.contains("drive.usercontent.google.com/download?id=1AbCdEfGhIjKlMnOp") == true)

        val folder = MaglevShareLink.recognise("https://drive.google.com/drive/folders/1AbCdEfGhIjKlMnOp")
        assertTrue(folder is MaglevShareLink.ShareLink.NoFile)

        val mf = MaglevShareLink.recognise("https://www.mediafire.com/file/abc123def/movie.zip/file")
        assertTrue(mf is MaglevShareLink.ShareLink.MediaFire)
        val mfHtml = """<a id="downloadButton" href="https://download123.mediafire.com/xyz/movie.zip">Download</a>"""
        val step = MaglevShareLink.readMediafirePage("https://www.mediafire.com/file/abc123def/movie.zip/file", mfHtml)
        assertEquals(MaglevShareLink.Step.Next("https://download123.mediafire.com/xyz/movie.zip"), step)
    }

    @Test
    fun hlsParserReadsMasterAndMediaPlaylists() {
        val masterText = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English, main",LANGUAGE="en",DEFAULT=YES,URI="audio/en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2",AUDIO="aud"
            720/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=640x360
            https://other.test/360.m3u8
        """.trimIndent()
        val parsedMaster = MaglevHlsParser.parse(masterText, "https://cdn.test/v/index.m3u8")
        assertTrue(parsedMaster is MaglevHlsParser.ParseResult.Ok)
        val master = ((parsedMaster as MaglevHlsParser.ParseResult.Ok).doc as MaglevHlsParser.Doc.MasterDoc).master
        assertEquals(2, master.variants.size)
        assertEquals("https://cdn.test/v/720/index.m3u8", master.variants[0].uri)
        assertEquals(720, master.variants[0].height)
        assertEquals(1, master.audio.size)
        assertEquals("English, main", master.audio[0].name)

        val iv = MaglevHlsParser.ivFromSequence(1L)
        assertEquals(16, iv.size)
        assertEquals(1.toByte(), iv[15])
        assertArrayEquals(iv, MaglevHlsParser.parseIv("0x00000000000000000000000000000001"))

        val liveText = "#EXTM3U\n#EXTINF:2.0,\na.ts\n"
        assertEquals(
            MaglevHlsParser.ParseResult.Err(MaglevHlsParser.StreamError.LIVE),
            MaglevHlsParser.parse(liveText, "https://cdn.test/live.m3u8")
        )
    }

    @Test
    fun dashParserHandlesIsoDurationTemplatesAndDrm() {
        assertEquals(3723.5, MaglevDashParser.parseIsoDuration("PT1H2M3.5S")!!, 0.001)
        assertEquals(
            "chunk-v1-00005.m4s",
            MaglevDashParser.expandTemplate("chunk-\$RepresentationID\$-\$Number%05d\$.m4s", "v1", 1000L, 5L, 0L)
        )
        val mpd = """
            <MPD type="static" mediaPresentationDuration="PT10S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v1" bandwidth="1000000" width="1280" height="720">
                    <SegmentTemplate timescale="1" duration="5" startNumber="1" initialization="init.m4s" media="seg-${'$'}Number${'$'}.m4s"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val res = MaglevDashParser.parse(mpd, "https://cdn.test/manifest.mpd")
        assertTrue(res is MaglevDashParser.ParseResult.Ok)
        val dash = (res as MaglevDashParser.ParseResult.Ok).dash
        assertEquals(1, dash.video.size)
        val (plan, err) = dash.video[0].plan()
        assertNull(err)
        assertNotNull(plan)
        assertEquals(2, plan!!.segments.size)
        assertEquals("https://cdn.test/seg-1.m4s", plan.segments[0].url)
    }

    @Test
    fun rulesAndBrowserClassifierWorkCorrectly() {
        assertTrue(MaglevRules.isWholeBody206("bytes 0-99/100", 100L))
        assertFalse(MaglevRules.isWholeBody206("bytes 0-49/100", 50L))
        assertEquals(4000L, MaglevRules.backoffDelayMs(attempt = 2, retryAfterMs = null, jitter = 0.0))
        assertEquals(15000L, MaglevRules.backoffDelayMs(attempt = 1, retryAfterMs = 15000L, jitter = 0.0))
        assertTrue(MaglevRules.sameButFresh("https://cdn.test/v.mp4?id=1&token=aaa", "https://cdn.test/v.mp4?id=1&token=bbb"))
        assertFalse(MaglevRules.sameButFresh("https://cdn.test/v.mp4?id=1&token=aaa", "https://cdn.test/v.mp4?id=2&token=bbb"))

        val videoClass = FoundClassifier.classifyNetwork("https://cdn.test/video.mp4")
        assertNotNull(videoClass)
        assertEquals("video", videoClass!!.kind)
        assertTrue(RegistrableHost.sameSite("www.example.co.uk", "cdn.example.co.uk"))
        MediaHosts.note("https://example.com/watch", "https://cdn.example.com/vid.m3u8")
        assertTrue(MediaHosts.seenOn("https://example.com/watch").isNotEmpty())
        MediaHosts.clear()
    }

    @Test
    fun streamLinkRefreshStallRulesAdmissionAndStagingCleanupWork() {
        // StreamLinkRefresh
        val selected = "https://cdn.test/stream/master.m3u8?sig=xyz"
        assertTrue(com.maglev.engine.browser.StreamLinkRefresh.originOnly("https://player.test/"))
        assertFalse(com.maglev.engine.browser.StreamLinkRefresh.originOnly("https://player.test/embed/1"))
        val html = """<script>var src = "https:\/\/cdn.test\/stream\/master.m3u8?sig=xyz";</script>"""
        assertEquals(selected, com.maglev.engine.browser.StreamLinkRefresh.findFresh(selected, html))
        assertNull(com.maglev.engine.browser.StreamLinkRefresh.findFresh("https://cdn.test/other.m3u8", html))

        // MaglevRules stall & speed rules
        assertFalse(MaglevRules.waitingForServer(MaglevRules.STALL_FLAG_AFTER_MS - 1L))
        assertTrue(MaglevRules.waitingForServer(MaglevRules.STALL_FLAG_AFTER_MS))
        assertEquals(0L, MaglevRules.shownSpeed(5000.0, MaglevRules.SPEED_QUIET_MS))
        assertEquals(5000L, MaglevRules.shownSpeed(5000.0, 500L))
        assertEquals(MaglevRules.STALL_MIN_BPS, MaglevRules.stallFloor(0L))
        assertEquals(400L, MaglevRules.stallFloor(800L))
        assertEquals(
            MaglevRules.StallCheck.STALLED,
            MaglevRules.checkStall(MaglevRules.STALL_SILENCE_ABORT_MS, 10_000L, 1_000_000L, 1024L)
        )
        assertEquals(
            MaglevRules.StallCheck.HEALTHY,
            MaglevRules.checkStall(100L, MaglevRules.STALL_WINDOW_MS, MaglevRules.STALL_WINDOW_MS * 2L, 1024L)
        )
        assertEquals(
            MaglevRules.StallCheck.FINE,
            MaglevRules.checkStall(100L, MaglevRules.STALL_WINDOW_MS - 1L, 0L, 1024L)
        )

        // Admission space & FAT32 rules
        val gb = 1024L * 1024L * 1024L
        assertEquals(
            com.maglev.engine.storage.Admission.Result.Fits,
            com.maglev.engine.storage.Admission.admit(freeBytes = 5 * gb, pendingNeed = 0L, stagingFactor = 1, selectionBytes = 1 * gb).result
        )
        assertEquals(
            com.maglev.engine.storage.Admission.Result.Tight,
            com.maglev.engine.storage.Admission.admit(freeBytes = 2 * gb, pendingNeed = 0L, stagingFactor = 1, selectionBytes = 1500L * 1024L * 1024L).result
        )
        assertEquals(
            com.maglev.engine.storage.Admission.Result.DoesntFit,
            com.maglev.engine.storage.Admission.admit(freeBytes = 1 * gb, pendingNeed = 0L, stagingFactor = 1, selectionBytes = 1 * gb).result
        )
        val mounts = "/dev/block/mmcblk1p1 /mnt/media_rw/ABCD-1234 vfat rw 0 0\n"
        assertTrue(com.maglev.engine.storage.Admission.cardIsFat("/storage/ABCD-1234/Download", mounts))
        assertTrue(com.maglev.engine.storage.Admission.tooBigForCard(com.maglev.engine.storage.Admission.FAT32_MAX_FILE + 1L, fatCard = true))
        assertFalse(com.maglev.engine.storage.Admission.tooBigForCard(com.maglev.engine.storage.Admission.FAT32_MAX_FILE, fatCard = true))

        // StagingCleanup bounds check & deletion
        val root = java.nio.file.Files.createTempDirectory("maglev_staging_test").toFile()
        val outside = java.nio.file.Files.createTempFile("maglev_outside", ".tmp").toFile()
        try {
            val subDir = java.io.File(root, "dl_123").apply { mkdirs() }
            val insideFile = java.io.File(subDir, "part.tmp").apply { writeBytes(ByteArray(128)) }
            assertTrue(com.maglev.engine.storage.StagingCleanup.isInside(root, insideFile))
            assertFalse(com.maglev.engine.storage.StagingCleanup.isInside(root, outside))
            val freed = com.maglev.engine.storage.StagingCleanup.free(root, subDir, listOf("part.tmp", "../" + outside.name)) { _, _ -> true }
            assertEquals(128L, freed)
            assertFalse(insideFile.exists())
            assertFalse(subDir.exists())
            assertTrue(outside.exists())
        } finally {
            outside.delete()
            root.deleteRecursively()
        }

        // PageScan & FrameScan scripts reference Maglev bridge names
        val mainJs = com.maglev.engine.browser.PageScan.scanScript("testnonce")
        assertTrue(mainJs.contains(com.maglev.engine.browser.PageScan.BRIDGE_NAME))
        assertTrue(mainJs.contains("testnonce"))
        assertTrue(com.maglev.engine.browser.FrameScan.SCRIPT.contains(com.maglev.engine.browser.FrameScan.WORLD_OBJECT))
    }
}
