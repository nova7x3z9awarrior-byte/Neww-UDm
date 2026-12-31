/*
 * Ported 1:1 from Kaos599/Maglev (GPL-3.0)
 * Source: native/maglev-core/src/http_dl/share_link.rs
 */
package com.maglev.engine.httpdl

import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Recognises and parses Google Drive, MediaFire, and OneDrive share links into direct download steps.
 */
object MaglevShareLink {
    const val PRIVATE_MSG = "This file is private or requires permission to download."
    const val QUOTA_MSG = "Download quota exceeded on Google Drive. Try again later."
    const val DOCS_MSG = "Google Docs link isn't a downloadable file."
    const val SHEETS_MSG = "Google Sheets link isn't a downloadable file."
    const val SLIDES_MSG = "Google Slides link isn't a downloadable file."
    const val FORMS_MSG = "Google Forms link isn't a downloadable file."
    const val FOLDER_MSG = "Folder links cannot be downloaded as a single file."
    const val GONE_MSG = "This shared link was removed or doesn't exist."
    const val OPEN_GONE_MSG = "This old Drive link isn't a downloadable file (folder, Docs file, or deleted)."
    const val CHANGED_MSG = "Couldn't find the direct file on this page. Try again later."
    const val CHECK_MSG = "MediaFire asked for a browser check. Try again later."
    const val ONEDRIVE_PRIVATE_MSG = "This OneDrive link is private or was removed."

    enum class ShareProblem(val code: String, val message: String) {
        PRIVATE("SHARE_PRIVATE", PRIVATE_MSG),
        QUOTA("SHARE_QUOTA", QUOTA_MSG),
        NOT_A_FILE("SHARE_NOT_A_FILE", "Google Docs/Sheets/Slides/Forms links aren't files."),
        FOLDER("SHARE_FOLDER", FOLDER_MSG),
        GONE("SHARE_GONE", GONE_MSG),
        CHANGED("SHARE_CHANGED", CHANGED_MSG)
    }

    sealed class ShareLink {
        data class DriveFile(val id: String, val resourceKey: String?, val fromOpen: Boolean) : ShareLink()
        data class MediaFire(val url: String) : ShareLink()
        data class OneDrive(val url: String) : ShareLink()
        data class NoFile(val problem: ShareProblem, val message: String) : ShareLink()
    }

    sealed class Step {
        data class Next(val url: String) : Step()
        data class Fail(val problem: ShareProblem, val message: String) : Step()
    }

    private fun driveIdOk(id: String): Boolean =
        id.length >= 10 && id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

    private fun parseQuery(uri: URI): Map<String, String> {
        val q = uri.rawQuery ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in q.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            val v = if (eq >= 0) pair.substring(eq + 1) else ""
            val dk = runCatching { URLDecoder.decode(k, "UTF-8") }.getOrDefault(k)
            val dv = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
            if (dk !in out) out[dk] = dv
        }
        return out
    }

    private fun withQueryParam(url: String, key: String, value: String): String {
        val uri = URI(url)
        val existing = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.toMutableList()
        val encKey = URLEncoder.encode(key, "UTF-8")
        val encVal = URLEncoder.encode(value, "UTF-8")
        val replaced = existing.indexOfFirst { it.substringBefore('=') == encKey || it.substringBefore('=') == key }
        if (replaced >= 0) {
            existing[replaced] = "$encKey=$encVal"
        } else {
            existing.add("$encKey=$encVal")
        }
        val query = existing.joinToString("&")
        val scheme = uri.scheme ?: "https"
        val auth = uri.rawAuthority ?: ""
        val path = uri.rawPath.orEmpty()
        return "$scheme://$auth$path?$query"
    }

    private fun withDownload(url: String): String = withQueryParam(url, "download", "1")

    private fun idAfterD(segs: List<String>): String? {
        val at = segs.indexOf("d")
        if (at < 0 || at + 1 >= segs.size) return null
        return segs[at + 1].takeIf(::driveIdOk)
    }

    fun recognise(url: String): ShareLink? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "https" && scheme != "http") return null
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
        val segs = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        val first = segs.firstOrNull().orEmpty()
        val query = parseQuery(uri)

        return when {
            host == "drive.google.com" || host == "docs.google.com" || host == "drive.usercontent.google.com" -> {
                if ("folders" in segs || first == "folderview" || first == "embeddedfolderview") {
                    return ShareLink.NoFile(ShareProblem.FOLDER, FOLDER_MSG)
                }
                val exported = "export" in segs || "gviz" in segs ||
                    (segs.lastOrNull() == "pub" && query["output"] != null)
                if (host == "docs.google.com" && !exported) {
                    val msg = when (first) {
                        "document" -> DOCS_MSG
                        "spreadsheets" -> SHEETS_MSG
                        "presentation" -> SLIDES_MSG
                        "forms" -> FORMS_MSG
                        else -> null
                    }
                    if (msg != null) return ShareLink.NoFile(ShareProblem.NOT_A_FILE, msg)
                }
                val key = query["resourcekey"]?.takeIf { it.isNotEmpty() }
                when (first) {
                    "file" -> idAfterD(segs)?.let { ShareLink.DriveFile(it, key, false) }
                    "open", "uc", "download" -> query["id"]?.takeIf(::driveIdOk)?.let {
                        ShareLink.DriveFile(it, key, first == "open")
                    }
                    else -> null
                }
            }
            host == "mediafire.com" || host == "www.mediafire.com" -> {
                if (first == "folder") return ShareLink.NoFile(ShareProblem.FOLDER, FOLDER_MSG)
                val keyOk = { k: String -> k.length >= 6 && k.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
                val isPage = when (first) {
                    "file", "file_premium", "download", "view" -> segs.getOrNull(1)?.let(keyOk) == true
                    "" -> uri.rawQuery?.substringBefore('&')?.let(keyOk) == true
                    else -> false
                }
                if (!isPage) return null
                val httpsUrl = "https://${uri.rawAuthority}${uri.rawPath.orEmpty()}" +
                    (uri.rawQuery?.let { "?$it" }.orEmpty())
                ShareLink.MediaFire(httpsUrl)
            }
            host == "1drv.ms" -> {
                if (first == "f") ShareLink.NoFile(ShareProblem.FOLDER, FOLDER_MSG)
                else if (segs.size >= 2) ShareLink.OneDrive(withDownload(url)) else null
            }
            host == "onedrive.live.com" -> {
                if (first == ":f:" || query["id"]?.equals("root", ignoreCase = true) == true) {
                    return ShareLink.NoFile(ShareProblem.FOLDER, FOLDER_MSG)
                }
                val shared = first.startsWith(':') || first in setOf("download", "redir", "embed") || query["resid"] != null
                if (!shared) return null
                val base = if (first == "redir" || first == "embed") {
                    "https://${uri.rawAuthority}/download" + (uri.rawQuery?.let { "?$it" }.orEmpty())
                } else url
                ShareLink.OneDrive(withDownload(base))
            }
            host.endsWith(".sharepoint.com") -> {
                if (!(first.length == 3 && first.startsWith(':') && first.endsWith(':'))) return null
                if (first == ":f:") ShareLink.NoFile(ShareProblem.FOLDER, FOLDER_MSG)
                else ShareLink.OneDrive(withDownload(url))
            }
            else -> null
        }
    }

    fun isShareLink(url: String): Boolean = recognise(url) != null

    /** First URL to fetch for a recognised share link. */
    fun startUrl(link: ShareLink): String? = when (link) {
        is ShareLink.DriveFile -> {
            val base = "https://drive.usercontent.google.com/download?id=${URLEncoder.encode(link.id, "UTF-8")}&export=download&confirm=t"
            if (!link.resourceKey.isNullOrEmpty()) "$base&resourcekey=${URLEncoder.encode(link.resourceKey, "UTF-8")}" else base
        }
        is ShareLink.MediaFire -> link.url
        is ShareLink.OneDrive -> link.url
        is ShareLink.NoFile -> null
    }

    fun readHop(toUrl: String): Step? {
        val uri = runCatching { URI(toUrl) }.getOrNull() ?: return null
        val host = uri.host?.lowercase().orEmpty()
        if (host in setOf("accounts.google.com", "login.live.com", "login.microsoftonline.com")) {
            return Step.Fail(ShareProblem.PRIVATE, PRIVATE_MSG)
        }
        if ((host == "www.mediafire.com" || host == "mediafire.com") && uri.rawPath == "/error.php") {
            val errno = parseQuery(uri)["errno"]
            return if (errno == "999") Step.Fail(ShareProblem.PRIVATE, PRIVATE_MSG)
            else Step.Fail(ShareProblem.GONE, GONE_MSG)
        }
        return null
    }

    fun isFileAnswer(contentType: String?, contentDisposition: String?): Boolean {
        if (contentDisposition != null) {
            val d = contentDisposition.lowercase()
            if ("attachment" in d || "filename" in d) return true
        }
        if (contentType == null) return false
        val c = contentType.trim().lowercase()
        return !(c.isEmpty() || c.startsWith("text/html") || c.startsWith("application/xhtml") || c.startsWith("text/plain"))
    }

    fun readPage(link: ShareLink, atUrl: String, body: String): Step = when (link) {
        is ShareLink.DriveFile -> readDrivePage(atUrl, body)
        is ShareLink.MediaFire -> readMediafirePage(atUrl, body)
        is ShareLink.OneDrive -> Step.Fail(ShareProblem.CHANGED, CHANGED_MSG)
        is ShareLink.NoFile -> Step.Fail(link.problem, link.message)
    }

    private fun isGoogleHost(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val h = uri.host?.lowercase().orEmpty()
        return uri.scheme.equals("https", ignoreCase = true) &&
            (h == "google.com" || h.endsWith(".google.com") || h.endsWith(".googleusercontent.com"))
    }

    fun readDrivePage(atUrl: String, body: String): Step {
        val next = driveNext(atUrl, body)
        if (next != null) {
            val atKey = runCatching { parseQuery(URI(atUrl))["resourcekey"] }.getOrNull()
            val finalUrl = if (!atKey.isNullOrEmpty() &&
                runCatching { parseQuery(URI(next))["resourcekey"] }.getOrNull() == null
            ) withQueryParam(next, "resourcekey", atKey) else next
            return Step.Next(finalUrl)
        }
        return driveFail(body)
    }

    private fun driveNext(atUrl: String, body: String): String? {
        val formAt = body.indexOf("id=\"download-form\"")
        if (formAt >= 0) {
            val open = body.lastIndexOf("<form", formAt).takeIf { it >= 0 } ?: formAt
            val end = body.indexOf("</form>", formAt).takeIf { it >= 0 } ?: body.length
            val form = body.substring(open, end)
            val tagEnd = form.indexOf('>').takeIf { it >= 0 } ?: form.length
            val action = attr(form.substring(0, tagEnd), "action")?.let(::unescape)
            val resolved = action?.let { runCatching { URL(URL(atUrl), it).toString() }.getOrNull() }
                ?.takeIf(::isGoogleHost)
            if (resolved != null) {
                var target = resolved.substringBefore('?')
                val pairs = ArrayList<String>()
                var rest = form.substring(tagEnd)
                while (true) {
                    val i = rest.indexOf("<input")
                    if (i < 0) break
                    val tail = rest.substring(i)
                    val close = tail.indexOf('>').takeIf { it >= 0 } ?: tail.length
                    val tag = tail.substring(0, close)
                    if (attr(tag, "type")?.equals("hidden", ignoreCase = true) == true) {
                        val n = attr(tag, "name")?.let(::unescape)
                        val v = attr(tag, "value")?.let(::unescape)
                        if (n != null && v != null) {
                            pairs.add("${URLEncoder.encode(n, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}")
                        }
                    }
                    rest = tail.substring(close)
                }
                if (pairs.isNotEmpty()) target = "$target?${pairs.joinToString("&")}"
                return target
            }
        }
        val ucIdx = body.indexOf("href=\"/uc?export=download")
        if (ucIdx >= 0) {
            val start = ucIdx + "href=\"".length
            val end = body.indexOf('"', start)
            if (end > start) {
                val raw = unescape(body.substring(start, end))
                val resolved = runCatching { URL(URL(atUrl), raw).toString() }.getOrNull()
                if (resolved != null && isGoogleHost(resolved)) return resolved
            }
        }
        val dlIdx = body.indexOf("\"downloadUrl\":\"")
        if (dlIdx >= 0) {
            val start = dlIdx + "\"downloadUrl\":\"".length
            val end = body.indexOf('"', start)
            if (end > start) {
                val raw = body.substring(start, end)
                    .replace("\\u003d", "=")
                    .replace("\\u0026", "&")
                    .replace("\\/", "/")
                if (isGoogleHost(raw)) return raw
            }
        }
        return null
    }

    private fun driveFail(body: String): Step {
        val lower = body.lowercase()
        if ("too many users have viewed or downloaded this file" in lower ||
            "download quota is exceeded" in lower ||
            "quota exceeded" in lower
        ) {
            return Step.Fail(ShareProblem.QUOTA, QUOTA_MSG)
        }
        val title = pageTitle(lower)
        if ("you need access" in title || "request access" in title || "need permission" in title) {
            return Step.Fail(ShareProblem.PRIVATE, PRIVATE_MSG)
        }
        return Step.Fail(ShareProblem.CHANGED, CHANGED_MSG)
    }

    private fun pageTitle(lower: String): String {
        val open = lower.indexOf("<title")
        if (open < 0) return ""
        val start = lower.indexOf('>', open).takeIf { it >= 0 }?.plus(1) ?: return ""
        val end = lower.indexOf("</title", start).takeIf { it >= 0 } ?: lower.length
        return lower.substring(start, end)
    }

    fun readMediafirePage(atUrl: String, body: String): Step {
        if ("<title>Just a moment...</title>" in body || "_cf_chl_opt" in body) {
            return Step.Fail(ShareProblem.CHANGED, CHECK_MSG)
        }
        val btnIdx = body.indexOf("id=\"downloadButton\"")
        if (btnIdx >= 0) {
            val open = body.lastIndexOf('<', btnIdx).takeIf { it >= 0 } ?: btnIdx
            val close = body.indexOf('>', btnIdx).takeIf { it >= 0 } ?: body.length
            val tag = body.substring(open, close)
            val scrambled = attr(tag, "data-scrambled-url")?.trim()?.let(::base64Decode)
                ?.let { String(it, StandardCharsets.UTF_8) }
            val href = attr(tag, "href")?.let(::unescape)
            val atPath = runCatching { URI(atUrl).rawPath }.getOrNull()
            for (cand in listOfNotNull(scrambled, href)) {
                val next = runCatching { URL(URL(atUrl), cand.trim()).toURI() }.getOrNull() ?: continue
                val h = next.host?.lowercase()?.trimEnd('.').orEmpty()
                val isMf = next.scheme.equals("https", ignoreCase = true) &&
                    (h == "mediafire.com" || h.endsWith(".mediafire.com"))
                if (isMf && next.rawPath != atPath) {
                    return Step.Next(next.toString())
                }
            }
        }
        if ("this file is private" in body.lowercase()) {
            return Step.Fail(ShareProblem.PRIVATE, PRIVATE_MSG)
        }
        return Step.Fail(ShareProblem.CHANGED, CHANGED_MSG)
    }

    private fun attr(tag: String, name: String): String? {
        val lower = tag.lowercase()
        val needle = "${name.lowercase()}="
        var from = 0
        while (true) {
            val i = lower.indexOf(needle, from)
            if (i < 0) return null
            if (i > 0 && lower[i - 1].isWhitespace()) {
                val rest = tag.substring(i + needle.length)
                if (rest.isEmpty()) return null
                val q = rest[0]
                return if (q == '"' || q == '\'') {
                    val end = rest.indexOf(q, 1)
                    if (end >= 1) rest.substring(1, end) else null
                } else {
                    val end = rest.indexOfFirst { it.isWhitespace() || it == '>' }.takeIf { it >= 0 } ?: rest.length
                    rest.substring(0, end)
                }
            }
            from = i + needle.length
        }
    }

    private fun unescape(s: String): String = s
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    /** Standard or URL-safe base64, padding optional. Returns null for invalid input. */
    private fun base64Decode(s: String): ByteArray? {
        val out = ArrayList<Byte>(s.length * 3 / 4)
        var acc = 0
        var bits = 0
        for (ch in s) {
            if (ch == '=') continue
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> return null
            }
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((acc ushr bits) and 0xFF).toByte())
                acc = acc and ((1 shl bits) - 1)
            }
        }
        return out.toByteArray()
    }
}
