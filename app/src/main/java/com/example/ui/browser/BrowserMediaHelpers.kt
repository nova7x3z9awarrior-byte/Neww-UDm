package com.example.ui.browser

import android.content.Context
import android.graphics.Bitmap
import android.webkit.WebSettings

/**
 * Shared browser media/playback helpers extracted from BrowserScreen to keep
 * WebView configuration modular and aligned with the device's real Chromium version.
 */
object BrowserMediaHelpers {
    const val FALLBACK_MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    const val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    val defaultVideoPosterBitmap: Bitmap by lazy {
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    }

    val TRANSPARENT_GIF_BYTES: ByteArray = byteArrayOf(
        0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00,
        0x80.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        0x21, 0xF9.toByte(), 0x04, 0x01, 0x00, 0x00, 0x00, 0x00, 0x2C,
        0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x02,
        0x02, 0x44, 0x01, 0x00, 0x3B
    )

    private val UNSAFE_REPLAY_HEADERS = setOf(
        "host",
        "range",
        "if-range",
        "if-modified-since",
        "if-none-match",
        "accept-encoding",
        "content-length",
        "connection",
        "upgrade",
        "transfer-encoding",
        "keep-alive",
        "te",
        "trailer"
    )

    private val WV_TOKEN_REGEX = Regex(";\\s*wv(?=\\)|;)")
    private val VERSION_TOKEN_REGEX = Regex("Version/\\d+(?:\\.\\d+)*\\s+")
    private val MULTI_SPACE_REGEX = Regex("\\s{2,}")

    @Volatile
    private var cachedMobileUa: String? = null

    fun getCachedOrFallbackMobileUa(): String = cachedMobileUa ?: FALLBACK_MOBILE_UA

    /**
     * Derives a real Chrome Mobile UA matching this device's actual WebView Chromium version
     * (removing only the `; wv` token and `Version/x.x` marker) so Sec-CH-UA matches User-Agent.
     */
    fun getMobileUserAgent(context: Context): String {
        cachedMobileUa?.let { return it }
        synchronized(this) {
            cachedMobileUa?.let { return it }
            val resolved = runCatching {
                val raw = WebSettings.getDefaultUserAgent(context)
                raw.replace(WV_TOKEN_REGEX, "")
                    .replace(VERSION_TOKEN_REGEX, "")
                    .replace(MULTI_SPACE_REGEX, " ")
                    .trim()
                    .takeIf { it.isNotBlank() }
            }.getOrNull() ?: FALLBACK_MOBILE_UA
            cachedMobileUa = resolved
            return resolved
        }
    }

    /**
     * Strips hop-by-hop, range, conditional, and encoding headers captured from WebView
     * so Downloader chunks never overwrite Range/Accept-Encoding or corrupt resumed files.
     */
    fun sanitizeReplayHeaders(raw: Map<String, String>): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        return buildMap {
            raw.forEach { (k, v) ->
                val lower = k.trim().lowercase()
                if (v.isNotBlank() && lower !in UNSAFE_REPLAY_HEADERS && !lower.startsWith("sec-fetch-")) {
                    put(k.trim(), v.trim())
                }
            }
        }
    }

    fun deriveOriginFromUrl(url: String): String? {
        if (url.isBlank()) return null
        return runCatching {
            val uri = java.net.URI(url.trim())
            val scheme = uri.scheme?.lowercase() ?: return@runCatching null
            if (scheme != "http" && scheme != "https") return@runCatching null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val portPart = if (uri.port > 0 &&
                !((scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80))
            ) ":${uri.port}" else ""
            "$scheme://$host$portPart"
        }.getOrNull()
    }

    fun sanitizeAndEnrichMediaHeaders(raw: Map<String, String>, fallbackReferer: String = ""): Map<String, String> {
        val cleaned = sanitizeReplayHeaders(raw).toMutableMap()
        val hasReferer = cleaned.keys.any { it.equals("Referer", ignoreCase = true) }
        if (!hasReferer && fallbackReferer.isNotBlank()) {
            cleaned["Referer"] = fallbackReferer
        }
        val ref = cleaned.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value.orEmpty()
        val hasOrigin = cleaned.keys.any { it.equals("Origin", ignoreCase = true) }
        if (!hasOrigin && ref.isNotBlank()) {
            deriveOriginFromUrl(ref)?.let { cleaned["Origin"] = it }
        }
        return cleaned
    }

    const val VIDEO_PLAYBACK_SHIELD_JS = """
        (function() {
            if (window.__udmVideoHelperInstalled) return;
            window.__udmVideoHelperInstalled = true;

            var hlsLoading = false;
            var hlsCallbacks = [];
            var HLS_CDN = 'https://cdn.jsdelivr.net/npm/hls.js@1.5.17/dist/hls.min.js';

            function isHlsUrl(url) {
                if (!url || typeof url !== 'string') return false;
                if (url.indexOf('blob:') === 0 || url.indexOf('data:') === 0) return false;
                return /\.m3u8(\?|#|$)/i.test(url) || /mime=application%2F(x-mpegurl|vnd\.apple\.mpegurl)/i.test(url);
            }

            function isManagedByWebPlayer(v) {
                try {
                    if (!v || !v.closest) return false;
                    return !!v.closest('.jwplayer, .video-js, .plyr, .shaka-video-container, .clappr-player, .artplayer-app, .dplayer, .fp-engine, media-player');
                } catch (e) { return false; }
            }

            function ensureHlsJs(cb) {
                try {
                    if (window.Hls && typeof window.Hls.isSupported === 'function') {
                        cb(window.Hls);
                        return;
                    }
                    hlsCallbacks.push(cb);
                    if (hlsLoading) return;
                    hlsLoading = true;
                    var s = document.createElement('script');
                    s.src = HLS_CDN;
                    s.async = true;
                    s.crossOrigin = 'anonymous';
                    s.onload = function() {
                        var list = hlsCallbacks.slice();
                        hlsCallbacks = [];
                        if (window.Hls && typeof window.Hls.isSupported === 'function') {
                            for (var i = 0; i < list.length; i++) {
                                try { list[i](window.Hls); } catch (e) {}
                            }
                        }
                    };
                    s.onerror = function() {
                        hlsLoading = false;
                        hlsCallbacks = [];
                    };
                    (document.head || document.documentElement || document.body).appendChild(s);
                } catch (e) {
                    hlsLoading = false;
                }
            }

            // Only attach HLS.js fallback after a raw <video> element actually fails to decode an .m3u8 source
            function attachHlsFallback(v) {
                try {
                    if (!v || v.tagName !== 'VIDEO' || v.__udmHlsAttached || v.readyState > 0) return;
                    if (isManagedByWebPlayer(v)) return;
                    var candidate = v.getAttribute('src') || v.currentSrc || '';
                    if (!isHlsUrl(candidate)) {
                        var sources = v.querySelectorAll ? v.querySelectorAll('source') : [];
                        for (var i = 0; i < sources.length; i++) {
                            var sSrc = sources[i].getAttribute('src') || sources[i].src || '';
                            var sType = (sources[i].getAttribute('type') || sources[i].type || '').toLowerCase();
                            if (isHlsUrl(sSrc) || sType.indexOf('mpegurl') !== -1) {
                                candidate = sSrc;
                                break;
                            }
                        }
                    }
                    if (!isHlsUrl(candidate)) return;
                    v.__udmHlsAttached = true;
                    ensureHlsJs(function(HlsLib) {
                        if (!HlsLib.isSupported() || v.__udmHlsInstance || v.readyState > 0) return;
                        var hls = new HlsLib({ enableWorker: true, lowLatencyMode: false });
                        v.__udmHlsInstance = hls;
                        hls.loadSource(candidate);
                        hls.attachMedia(v);
                    });
                } catch (e) {}
            }

            function elevatePlayerIframes() {
                try {
                    var iframes = document.querySelectorAll('iframe');
                    for (var i = 0; i < iframes.length; i++) {
                        var f = iframes[i];
                        var allow = f.getAttribute('allow') || '';
                        var needed = ['autoplay *', 'fullscreen *', 'encrypted-media *', 'picture-in-picture *'];
                        var missing = needed.filter(function(n) { return allow.indexOf(n.split(' ')[0]) === -1; });
                        if (missing.length > 0) {
                            var combined = (allow ? allow + '; ' : '') + missing.join('; ');
                            f.setAttribute('allow', combined);
                        }
                        if (!f.hasAttribute('allowfullscreen')) f.setAttribute('allowfullscreen', 'true');
                        if (!f.hasAttribute('webkitallowfullscreen')) f.setAttribute('webkitallowfullscreen', 'true');
                    }
                } catch (e) {}
            }

            function elevateVideos() {
                try {
                    var vids = document.querySelectorAll('video');
                    for (var j = 0; j < vids.length; j++) {
                        var v = vids[j];
                        if (!v.hasAttribute('playsinline')) v.setAttribute('playsinline', '');
                        if (!v.hasAttribute('webkit-playsinline')) v.setAttribute('webkit-playsinline', '');
                        if (v.style && v.style.pointerEvents === 'none') v.style.pointerEvents = 'auto';
                    }
                } catch (e) {}
            }

            elevatePlayerIframes();
            elevateVideos();

            try {
                document.addEventListener('error', function(ev) {
                    var t = ev && ev.target;
                    if (t && t.tagName === 'VIDEO') {
                        attachHlsFallback(t);
                    }
                }, true);
            } catch (e) {}

            try {
                var scanTimer = null;
                var mo = new MutationObserver(function() {
                    if (scanTimer) return;
                    scanTimer = setTimeout(function() {
                        scanTimer = null;
                        elevatePlayerIframes();
                        elevateVideos();
                    }, 450);
                });
                var root = document.documentElement || document.body;
                if (root) {
                    mo.observe(root, { childList: true, subtree: true });
                }
            } catch (e) {}
        })();
    """
}
