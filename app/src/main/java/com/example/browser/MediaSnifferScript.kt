package com.example.browser

/**
 * Modularized media sniffer script extracted from MediaExtractorEngine.
 * Keeps MediaExtractorEngine smaller while preserving MediaExtractorEngine.MEDIA_SNIFFER_JS alias.
 */
object MediaSnifferScript {
    const val MEDIA_SNIFFER_JS = """
            (function() {
                if (window.__udmSnifferInstalled) return;
                window.__udmSnifferInstalled = true;
                var seen = {};
                var isTopFrame = true;
                try { isTopFrame = (window === window.top); } catch (e) { isTopFrame = false; }
                var lastHref = String((window.location && window.location.href) || '');
                function syncUrlChange() {
                    if (!isTopFrame) return;
                    try {
                        var nowHref = String((window.location && window.location.href) || '');
                        if (nowHref && nowHref !== lastHref) {
                            lastHref = nowHref;
                            seen = {};
                            if (window.UDMBridge && window.UDMBridge.onPageUrlChanged) {
                                window.UDMBridge.onPageUrlChanged(nowHref);
                            }
                        }
                    } catch (e) {}
                }
                var genericTitleRe = /^(watch|home|index|video|video player|player|embed|embed player|stream|streaming|404|loading|untitled|error)$/i;
                function cleanTitleCandidate(val) {
                    var s = String(val || '').replace(/\s+/g, ' ').trim();
                    if (!s || s.length < 3 || /^https?:\/\//i.test(s) || genericTitleRe.test(s)) return '';
                    return s;
                }
                function getJsonLdTitle() {
                    try {
                        var scripts = document.querySelectorAll('script[type="application/ld+json"]');
                        for (var i = 0; i < scripts.length; i++) {
                            var raw = scripts[i].textContent || '';
                            if (!raw || raw.length > 60000) continue;
                            var data = JSON.parse(raw);
                            var items = Array.isArray(data) ? data : (data && data['@graph'] ? data['@graph'] : [data]);
                            for (var j = 0; j < items.length; j++) {
                                var node = items[j];
                                if (!node || typeof node !== 'object') continue;
                                var t = String(node['@type'] || '');
                                if (/VideoObject|Movie|TVEpisode|Episode|Clip|MediaObject/i.test(t)) {
                                    var cand = cleanTitleCandidate(node.name || node.headline || '');
                                    if (cand) return cand;
                                }
                            }
                        }
                    } catch (e) {}
                    return '';
                }
                function getMetaTitle() {
                    try {
                        var vid = document.querySelector('video[title], video[aria-label]');
                        if (vid) {
                            var vTitle = cleanTitleCandidate(vid.getAttribute('title') || vid.getAttribute('aria-label') || '');
                            if (vTitle) return vTitle;
                        }
                        var ldTitle = getJsonLdTitle();
                        if (ldTitle) return ldTitle;
                        var og = document.querySelector('meta[property="og:title"], meta[name="twitter:title"], meta[itemprop="name"], meta[name="title"]');
                        if (og && og.getAttribute) {
                            var ogCand = cleanTitleCandidate(og.getAttribute('content') || '');
                            if (ogCand) return ogCand;
                        }
                        var h1s = document.querySelectorAll('h1');
                        for (var k = 0; k < Math.min(h1s.length, 3); k++) {
                            var hCand = cleanTitleCandidate(h1s[k].textContent || '');
                            if (hCand) return hCand;
                        }
                        return cleanTitleCandidate(document.title || '');
                    } catch (e) { return cleanTitleCandidate(document.title || ''); }
                }
                function resolveAbs(url) {
                    try { return new URL(String(url), window.location.href).href; } catch (e) { return String(url || ''); }
                }
                function isMediaContentType(ct) {
                    if (!ct) return false;
                    var low = String(ct).toLowerCase();
                    return low.indexOf('mpegurl') !== -1 ||
                        low.indexOf('dash+xml') !== -1 ||
                        low.indexOf('video/') === 0 ||
                        low.indexOf('audio/') === 0;
                }
                function report(url, mime, isNetworkHook, isPlaying) {
                    if (!url || typeof url !== 'string') return;
                    var abs = resolveAbs(url);
                    if (!abs || abs.indexOf('blob:') === 0 || abs.indexOf('data:') === 0) return;
                    if (!/^https?:\/\//i.test(abs)) return;
                    if (seen[abs] && !isPlaying && !mime) return;
                    seen[abs] = true;
                    try {
                        var frameUrl = String((window.location && window.location.href) || '');
                        if (window.UDMBridge && window.UDMBridge.onMediaDetectedFromFrameV2) {
                            window.UDMBridge.onMediaDetectedFromFrameV2(abs, mime || '', getMetaTitle(), !!isNetworkHook, frameUrl, !!isPlaying, !!isTopFrame);
                        } else if (window.UDMBridge && window.UDMBridge.onMediaDetectedFromFrame) {
                            window.UDMBridge.onMediaDetectedFromFrame(abs, mime || '', getMetaTitle(), !!isNetworkHook, frameUrl, !!isPlaying);
                        } else if (window.UDMBridge && window.UDMBridge.onMediaDetected) {
                            window.UDMBridge.onMediaDetected(abs, mime || '', getMetaTitle(), !!isNetworkHook);
                        }
                    } catch (e) {}
                }
                var mediaRe = /(\.(m3u8|mpd|mp4|m4v|mkv|webm|mov|avi|flv|3gp|wmv|ts|m2ts|ogv|mpeg|mpg|mp3|m4a|aac|ogg|opus|flac|wav|vtt|srt)(\?|#|$)|mime=(video|audio)|\/(manifest|playlist|master\.m3u8|master\.txt|index\.txt|playlist\.txt|stream\.txt|get_video|get_file|videoplayback|hls\/|dash\/))/i;
                function scanPerfEntries() {
                    try {
                        if (!window.performance || !window.performance.getEntriesByType) return;
                        var entries = window.performance.getEntriesByType('resource') || [];
                        for (var i = 0; i < entries.length; i++) {
                            var nm = entries[i] && entries[i].name;
                            if (nm && mediaRe.test(nm)) {
                                report(nm, '', true, false);
                            }
                        }
                    } catch (e) {}
                }
                var lastActiveIframesKey = '';
                var lastIframeSrcSig = '';
                function reportActiveIframes(force) {
                    if (!isTopFrame || !window.UDMBridge || !window.UDMBridge.onActiveIframesChanged) return;
                    try {
                        var frames = document.querySelectorAll('iframe');
                        var sigParts = [];
                        for (var s = 0; s < frames.length; s++) {
                            var sf = frames[s];
                            sigParts.push(((sf.getAttribute && sf.getAttribute('src')) || sf.src || '') + '|' + (sf.hasAttribute && sf.hasAttribute('hidden') ? '1' : '0'));
                        }
                        var sig = sigParts.join('\n');
                        if (!force && sig === lastIframeSrcSig) return;
                        lastIframeSrcSig = sig;
                        var visibleUrls = [];
                        for (var i = 0; i < frames.length; i++) {
                            var f = frames[i];
                            if (f.hasAttribute && f.hasAttribute('hidden')) continue;
                            var rawSrc = (f.getAttribute && f.getAttribute('src')) || f.src || '';
                            if (!rawSrc || /^(about|javascript|data|blob):/i.test(rawSrc)) continue;
                            var st = window.getComputedStyle ? window.getComputedStyle(f) : null;
                            if (st && (st.display === 'none' || st.visibility === 'hidden')) continue;
                            var absSrc = resolveAbs(rawSrc);
                            if (/^https?:\/\//i.test(absSrc)) visibleUrls.push(absSrc);
                        }
                        var key = visibleUrls.join('\n');
                        if (key !== lastActiveIframesKey) {
                            lastActiveIframesKey = key;
                            window.UDMBridge.onActiveIframesChanged(key);
                        }
                    } catch (e) {}
                }
                function notifyFramePlaybackActive() {
                    try {
                        var frameUrl = String((window.location && window.location.href) || '');
                        if (frameUrl && /^https?:\/\//i.test(frameUrl) && window.UDMBridge && window.UDMBridge.onFramePlaybackActive) {
                            window.UDMBridge.onFramePlaybackActive(frameUrl, getMetaTitle());
                        }
                    } catch (e) {}
                }
                function scanDom(playingUrl) {
                    try {
                        syncUrlChange();
                        reportActiveIframes();
                        var activeMediaUrls = [];
                        var detectedPlaying = playingUrl || '';
                        var vids = document.querySelectorAll('video, audio, source, track');
                        for (var i = 0; i < vids.length; i++) {
                            var el = vids[i];
                            var src = el.currentSrc || el.src || (el.getAttribute && el.getAttribute('src'));
                            if (src) {
                                var hint = el.type || (el.tagName === 'TRACK' ? 'text/vtt' : (el.tagName === 'AUDIO' ? 'audio/mpeg' : 'video/mp4'));
                                var isElPlaying = (el.tagName === 'VIDEO' || el.tagName === 'AUDIO') && !el.paused && !el.ended;
                                if (isElPlaying && !detectedPlaying) detectedPlaying = src;
                                if (el.tagName !== 'TRACK' && src.indexOf('blob:') !== 0 && src.indexOf('data:') !== 0) {
                                    activeMediaUrls.push(resolveAbs(src));
                                }
                                report(src, hint, false, isElPlaying);
                            }
                        }
                        if (isTopFrame && window.UDMBridge && window.UDMBridge.onDomMediaSnapshot) {
                            window.UDMBridge.onDomMediaSnapshot(
                                activeMediaUrls.join('\n'),
                                detectedPlaying ? resolveAbs(detectedPlaying) : '',
                                getMetaTitle()
                            );
                        }
                    } catch (e) {}
                }
                scanDom('');
                scanPerfEntries();
                try {
                    var onPlayEvent = function(ev) {
                        var t = ev && ev.target;
                        if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
                            if (ev.type === 'play' || ev.type === 'playing') {
                                notifyFramePlaybackActive();
                            }
                            var s = t.currentSrc || t.src || (t.getAttribute && t.getAttribute('src')) || '';
                            if (s && s.indexOf('blob:') !== 0 && s.indexOf('data:') !== 0) {
                                report(s, t.type || (t.tagName === 'AUDIO' ? 'audio/mpeg' : 'video/mp4'), false, true);
                            }
                            scanDom(s);
                            scanPerfEntries();
                        }
                    };
                    document.addEventListener('loadstart', onPlayEvent, true);
                    document.addEventListener('loadedmetadata', onPlayEvent, true);
                    document.addEventListener('play', onPlayEvent, true);
                    document.addEventListener('playing', onPlayEvent, true);
                    if (isTopFrame) {
                        window.addEventListener('popstate', function() { scanDom(''); scanPerfEntries(); }, true);
                    }
                } catch (e) {}
                try {
                    if (window.HTMLMediaElement && HTMLMediaElement.prototype.play) {
                        var origPlay = HTMLMediaElement.prototype.play;
                        HTMLMediaElement.prototype.play = function() {
                            try {
                                notifyFramePlaybackActive();
                                var s = this.currentSrc || this.src || (this.getAttribute && this.getAttribute('src')) || '';
                                if (s && s.indexOf('blob:') !== 0 && s.indexOf('data:') !== 0) {
                                    report(s, this.type || '', false, true);
                                }
                                scanPerfEntries();
                            } catch (e) {}
                            return origPlay.apply(this, arguments);
                        };
                    }
                } catch (e) {}
                try {
                    var scanTimer = null;
                    var obs = new MutationObserver(function(muts) {
                        if (scanTimer || !muts || muts.length === 0) return;
                        scanTimer = setTimeout(function() {
                            scanTimer = null;
                            scanDom('');
                        }, 250);
                    });
                    var root = document.documentElement || document;
                    if (root) {
                        obs.observe(root, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
                    }
                } catch (e) {}
                try {
                    if (window.fetch) {
                        var origFetch = window.fetch;
                        window.fetch = function(input, init) {
                            var u = (typeof input === 'string') ? input : (input && input.url);
                            if (u && mediaRe.test(u)) {
                                report(u, '', true, false);
                            }
                            var p = origFetch.apply(this, arguments);
                            if (p && typeof p.then === 'function') {
                                p.then(function(resp) {
                                    try {
                                        if (!resp || !resp.headers) return;
                                        var ct = resp.headers.get('content-type') || '';
                                        var respUrl = resp.url || u || '';
                                        if (respUrl && isMediaContentType(ct)) {
                                            report(respUrl, ct.split(';')[0].trim(), true, false);
                                        }
                                    } catch (e) {}
                                }).catch(function() {});
                            }
                            return p;
                        };
                    }
                } catch (e) {}
                try {
                    var origOpen = XMLHttpRequest.prototype.open;
                    XMLHttpRequest.prototype.open = function(method, url) {
                        try {
                            this.__udmReqUrl = (url && typeof url === 'string') ? url : '';
                            if (this.__udmReqUrl && mediaRe.test(this.__udmReqUrl)) {
                                report(this.__udmReqUrl, '', true, false);
                            }
                        } catch (e) {}
                        return origOpen.apply(this, arguments);
                    };
                    var origSend = XMLHttpRequest.prototype.send;
                    XMLHttpRequest.prototype.send = function() {
                        try {
                            var xhr = this;
                            if (!xhr.__udmHooked && xhr.addEventListener) {
                                xhr.__udmHooked = true;
                                xhr.addEventListener('readystatechange', function() {
                                    try {
                                        if (xhr.readyState === 2 || xhr.readyState === 4) {
                                            var ct = xhr.getResponseHeader && xhr.getResponseHeader('content-type');
                                            var finalUrl = xhr.responseURL || xhr.__udmReqUrl || '';
                                            if (finalUrl && isMediaContentType(ct)) {
                                                report(finalUrl, String(ct).split(';')[0].trim(), true, false);
                                            }
                                        }
                                    } catch (e) {}
                                });
                            }
                        } catch (e) {}
                        return origSend.apply(this, arguments);
                    };
                } catch (e) {}
            })();
        """
}
