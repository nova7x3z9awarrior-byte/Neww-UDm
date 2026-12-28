package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.DownloadEntity
import com.example.data.local.DownloadStatus
import com.example.download.DownloadFileManager
import com.example.download.DownloadMediaStore
import com.example.download.DownloadNetworkProber
import com.example.download.DownloadPartStore
import com.example.network.HttpCompatibility
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Http403AndDeleteFixesTest {

    private lateinit var context: Context
    private val servers = mutableListOf<HttpServer>()
    private val tempDirs = mutableListOf<File>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop(0) } }
        servers.clear()
        tempDirs.forEach { runCatching { it.deleteRecursively() } }
        tempDirs.clear()
    }

    private fun startServer(configure: HttpServer.() -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.configure()
        server.start()
        servers.add(server)
        return server
    }

    @Test
    fun classifyHttpForbidden_distinguishesRootCausesAccurately() {
        val expiredUrl = "https://cdn.example.com/v.mp4?Expires=1600000000&Signature=secret"
        val expired = HttpCompatibility.classifyHttpForbidden(
            httpCode = 403, requestUrl = expiredUrl,
            hadRange = false, hadCookie = false, hadReferer = true, hadOrigin = false
        )
        assertEquals(HttpCompatibility.HttpAccessCategory.EXPIRED_SIGNED_URL, expired.category)

        val hotlink = HttpCompatibility.classifyHttpForbidden(
            httpCode = 403, requestUrl = "https://cdn.example.com/video.mp4",
            hadRange = false, hadCookie = false, hadReferer = false, hadOrigin = false,
            bodySnippet = "Hotlink protection: invalid referer"
        )
        assertEquals(HttpCompatibility.HttpAccessCategory.MISSING_REFERER_OR_HOTLINK, hotlink.category)

        val session = HttpCompatibility.classifyHttpForbidden(
            httpCode = 401, requestUrl = "https://site.example.com/private.mp4",
            hadRange = false, hadCookie = false, hadReferer = true, hadOrigin = false
        )
        assertEquals(HttpCompatibility.HttpAccessCategory.MISSING_COOKIES_OR_SESSION, session.category)

        val waf = HttpCompatibility.classifyHttpForbidden(
            httpCode = 403, requestUrl = "https://site.example.com/file.zip",
            hadRange = false, hadCookie = true, hadReferer = true, hadOrigin = false,
            responseHeaders = mapOf("cf-mitigated" to "challenge")
        )
        assertEquals(HttpCompatibility.HttpAccessCategory.WAF_OR_BOT_CHALLENGE, waf.category)

        val rangeBlocked = HttpCompatibility.classifyHttpForbidden(
            httpCode = 403, requestUrl = "https://cdn.example.com/file.bin",
            hadRange = true, hadCookie = true, hadReferer = true, hadOrigin = false,
            bodySnippet = "Range requests are not supported"
        )
        assertEquals(HttpCompatibility.HttpAccessCategory.RANGE_NOT_ALLOWED, rangeBlocked.category)
        assertTrue(rangeBlocked.shouldTryPlainGet)

        val geo = HttpCompatibility.classifyHttpForbidden(
            httpCode = 403, requestUrl = "https://cdn.example.com/clip.mp4",
            hadRange = false, hadCookie = false, hadReferer = true, hadOrigin = false,
            bodySnippet = "Not available in your country"
        )
        assertEquals(HttpCompatibility.HttpAccessCategory.GEO_OR_ACCESS_RESTRICTED, geo.category)
        assertFalse(geo.shouldOfferRefresh)

        val gone = HttpCompatibility.classifyHttpForbidden(
            httpCode = 410, requestUrl = "https://cdn.example.com/old.mp4",
            hadRange = false, hadCookie = false, hadReferer = true, hadOrigin = false
        )
        assertEquals(HttpCompatibility.HttpAccessCategory.RESOURCE_GONE, gone.category)
    }

    @Test
    fun probeServer_fallsBackToPlainGetWhenRangeReturns403OnFreshDownload() {
        val payload = ByteArray(1024) { (it % 127).toByte() }
        val plainHits = AtomicInteger(0)
        val server = startServer {
            createContext("/no-range.mp4") { ex ->
                if (ex.requestMethod.equals("HEAD", true) || ex.requestHeaders.getFirst("Range") != null) {
                    ex.responseHeaders.add("Content-Type", "text/plain")
                    val msg = "Range request denied".toByteArray()
                    ex.sendResponseHeaders(403, msg.size.toLong())
                    ex.responseBody.use { it.write(msg) }
                } else {
                    plainHits.incrementAndGet()
                    ex.responseHeaders.add("Content-Length", payload.size.toString())
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                }
            }
        }
        val url = "http://127.0.0.1:${server.address.port}/no-range.mp4"
        val client = OkHttpClient.Builder().build()

        val probe = DownloadNetworkProber.probeServer(
            url = url,
            headers = mapOf("Referer" to "https://example.com/watch"),
            httpClient = client,
            allowPlainGetFallbackOn403 = true
        )
        assertFalse("Expected plain GET fallback to succeed", probe.probeFailed)
        assertEquals(200, probe.httpCode)
        assertFalse(probe.acceptRanges)
        assertEquals(payload.size.toLong(), probe.contentLength)
        assertTrue(plainHits.get() > 0)
    }

    @Test
    fun probeServer_doesNotSynthesizeOriginOnSignedUrlAndPreservesQueryExactly() {
        val seenOrigin = mutableListOf<String?>()
        val seenQuery = mutableListOf<String?>()
        val server = startServer {
            createContext("/signed.mp4") { ex ->
                seenOrigin.add(ex.requestHeaders.getFirst("Origin"))
                seenQuery.add(ex.requestURI.rawQuery)
                val body = ByteArray(16) { 1 }
                ex.responseHeaders.add("Content-Range", "bytes 0-15/16")
                ex.responseHeaders.add("Content-Length", body.size.toString())
                ex.sendResponseHeaders(206, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        val rawQuery = "X-Amz-Signature=abc%2B123&Expires=2000000000&token=a+b"
        val url = "http://127.0.0.1:${server.address.port}/signed.mp4?$rawQuery"
        val probe = DownloadNetworkProber.probeServer(
            url = url,
            headers = mapOf("Referer" to "https://other-site.example.com/player"),
            httpClient = OkHttpClient.Builder().build()
        )
        assertFalse(probe.probeFailed)
        assertTrue("Origin must not be synthesized on signed URLs: $seenOrigin", seenOrigin.all { it == null })
        assertTrue("Signed URL query must remain untouched: $seenQuery", seenQuery.any { it == rawQuery })
    }

    @Test
    fun crossDomainRedirectAndCookieJar_neverLeakSensitiveHeadersOrCookies() {
        val stripped = HttpCompatibility.stripCrossDomainSensitiveHeaders(
            oldUrl = "https://site-a.example.com/watch",
            newUrl = "https://cdn-b.otherdomain.net/video.mp4",
            oldHeaders = mapOf(
                "Cookie" to "sid=secret",
                "Authorization" to "Bearer topsecret",
                "X-CSRF-Token" to "csrf123",
                "Referer" to "https://site-a.example.com/watch"
            )
        )
        assertNull(stripped["Cookie"])
        assertNull(stripped["Authorization"])
        assertNull(stripped["X-CSRF-Token"])
        assertEquals("https://site-a.example.com/watch", stripped["Referer"])

        val jar = HttpCompatibility.WebViewCookieJar()
        val urlA = "https://site-a.example.com/login".toHttpUrl()
        val urlB = "https://other.example.org/file.mp4".toHttpUrl()
        val cookieA = Cookie.Builder()
            .name("session")
            .value("tokA")
            .domain("site-a.example.com")
            .path("/")
            .build()
        jar.saveFromResponse(urlA, listOf(cookieA))
        assertEquals(1, jar.loadForRequest(urlA).size)
        assertEquals(0, jar.loadForRequest(urlB).size)

        val redacted = HttpCompatibility.redactUrlForLog("https://cdn.example.com/file.mp4?Signature=SUPERSECRET&token=xyz#frag")
        assertEquals("https://cdn.example.com/file.mp4", redacted)
        assertFalse(redacted.contains("SUPERSECRET"))

        val merged = HttpCompatibility.mergeCookieStrings("a=1; b=old", "b=fresh; c=3")
        assertEquals("a=1; b=fresh; c=3", merged)
    }

    @Test
    fun crossDomainRedirectGuardInterceptor_stripsAuthAndCookieOnCrossDomainHop() {
        val seenCdnCookie = mutableListOf<String?>()
        val seenCdnAuth = mutableListOf<String?>()
        val server = startServer {
            createContext("/start") { ex ->
                ex.responseHeaders.add("Location", "http://localhost:${ex.localAddress.port}/target")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            createContext("/target") { ex ->
                seenCdnCookie.add(ex.requestHeaders.getFirst("Cookie"))
                seenCdnAuth.add(ex.requestHeaders.getFirst("Authorization"))
                val data = "ok".toByteArray()
                ex.sendResponseHeaders(200, data.size.toLong())
                ex.responseBody.use { it.write(data) }
            }
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(HttpCompatibility.RequestContextEnrichInterceptor())
            .addNetworkInterceptor(HttpCompatibility.CrossDomainRedirectGuardInterceptor())
            .build()

        val req = Request.Builder()
            .url("http://127.0.0.1:${server.address.port}/start")
            .header("Cookie", "sid=secret")
            .header("Authorization", "Bearer secret")
            .build()
        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertTrue("Cookie must be stripped on cross-domain redirect: $seenCdnCookie", seenCdnCookie.all { it == null })
        assertTrue("Authorization must be stripped on cross-domain redirect: $seenCdnAuth", seenCdnAuth.all { it == null })
    }

    @Test
    fun deleteAllCopiesForDownload_removesLocalFolderHiddenAndWorkingFiles() {
        val activeDir = Files.createTempDirectory("udm_del_active").toFile().also { tempDirs.add(it) }
        val hiddenDir = Files.createTempDirectory("udm_del_hidden").toFile().also { tempDirs.add(it) }
        val fallbackDir = Files.createTempDirectory("udm_del_fallback").toFile().also { tempDirs.add(it) }
        val saveDir = Files.createTempDirectory("udm_del_save").toFile().also { tempDirs.add(it) }

        val id = "del_test_42"
        val fileName = "movie_copy.mp4"
        val localFile = File(saveDir, fileName).apply { writeText("main") }
        val hiddenCopy = File(hiddenDir, fileName).apply { writeText("hidden") }
        val fallbackCopy = File(fallbackDir, fileName).apply { writeText("fallback") }
        val partFile = File(activeDir, "$id.part").apply { writeText("partial") }
        val muxTemp = File(activeDir, "${id}_remux.mp4").apply { writeText("remux") }
        val partsDir = DownloadPartStore.partsDirFor(activeDir, id).apply { mkdirs() }
        val chunkFile = File(partsDir, "0.bin").apply { writeText("chunk") }

        val store = DownloadMediaStore(
            context = context,
            activeDirProvider = { activeDir },
            hiddenDownloadsDirProvider = { hiddenDir },
            fallbackDownloadsDirProvider = { fallbackDir }
        )
        val item = DownloadEntity(
            id = id,
            fileName = fileName,
            url = "https://example.com/$fileName",
            pageUrl = "https://example.com",
            saveFolder = saveDir.absolutePath,
            localPath = localFile.absolutePath,
            mimeType = "video/mp4",
            status = DownloadStatus.FINISHED
        )

        val outcome = store.deleteAllCopiesForDownload(item)
        assertTrue(outcome.allRemoved)
        assertFalse(localFile.exists())
        assertFalse(hiddenCopy.exists())
        assertFalse(fallbackCopy.exists())
        assertFalse(partFile.exists())
        assertFalse(muxTemp.exists())
        assertFalse(chunkFile.exists())
        assertFalse(partsDir.exists())

        val fm = DownloadFileManager(
            context = context,
            downloadDao = AppDatabase.getInstance(context).downloadDao(),
            mediaStore = store,
            activeDirProvider = { activeDir },
            fallbackDownloadsDirProvider = { fallbackDir }
        )
        assertTrue(fm.isPermanentHttpErrorMessage("Blocked by hotlink/Referer protection (HTTP 403)."))
        assertTrue(fm.isPermanentHttpErrorMessage("Sign-in or session required (HTTP 401)."))
        assertTrue(fm.isPermanentHttpErrorMessage("Signed link expired (HTTP 403)."))
    }
}
