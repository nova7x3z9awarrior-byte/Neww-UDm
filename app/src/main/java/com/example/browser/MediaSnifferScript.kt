package com.example.browser

/**
 * Modularized 1DM-grade media sniffer script extracted from MediaExtractorEngine.
 * Detects direct media, MSE/Blob underlying streams, extensionless fetch/XHR streams,
 * dynamic iframes, and 8-tier structured page metadata with throttled observers.
 */
object MediaSnifferScript {
    const val MEDIA_SNIFFER_JS = """
            (function() {
                if (window.__udmSnifferInstalled) return;
                window.__udmSnifferInstalled = true;
                var seen = {};
                var recentNetUrls = [];
                var mseCodecs = [];
                var lastMetaSig = '';
                var lastMseSentTs = 0;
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
                            recentNetUrls = [];
                            mseCodecs = [];
                            lastMetaSig = '';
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
                function resolveAbs(url) {
                    try { return new URL(String(url), window.location.href).href; } catch (e) { return String(url || ''); }
                }
                function recordRecentNet(absUrl) {
                    try {
                        if (!absUrl || !/^https?:\/\//i.test(absUrl)) return;
                        if (/\.(js|mjs|css|png|jpe?g|gif|webp|svg|woff2?|ttf|ico)(\?|#|$)/i.test(absUrl)) return;
                        if (recentNetUrls.indexOf(absUrl) !== -1) return;
                        recentNetUrls.push(absUrl);
                        if (recentNetUrls.length > 20) recentNetUrls.shift();
                    } catch (e) {}
                }
                function detectPlayerType(el) {
                    try {
                        if (el && el.closest) {
                            if (el.closest('.jwplayer')) return 'JWPlayer';
                            if (el.closest('.video-js')) return 'Video.js';
                            if (el.closest('.plyr')) return 'Plyr';
                            if (el.closest('.shaka-video-container')) return 'Shaka';
                            if (el.closest('.clappr-player')) return 'Clappr';
                            if (el.closest('.artplayer-app')) return 'Artplayer';
                            if (el.closest('.dplayer')) return 'DPlayer';
                        }
                        if (window.jwplayer) return 'JWPlayer';
                        if (window.videojs) return 'Video.js';
                        if (window.Hls) return 'HLS.js';
                        if (window.dashjs) return 'dash.js';
                        if (window.shaka) return 'Shaka';
                    } catch (e) {}
                    return '';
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
                                if (/VideoObject|Movie|TVEpisode|Episode|Clip|MediaObject|AudioObject|MusicRecording/i.test(t)) {
                                    var baseName = cleanTitleCandidate(node.name || node.headline || '');
                                    var season = (node.partOfSeason && node.partOfSeason.seasonNumber) || node.seasonNumber || '';
                                    var ep = node.episodeNumber || '';
                                    if (baseName && ep) {
                                        var epTag = season ? ('S' + String(season).padStart(2, '0') + 'E' + String(ep).padStart(2, '0')) : ('E' + String(ep).padStart(2, '0'));
                                        if (baseName.toUpperCase().indexOf(epTag) === -1) return baseName + ' ' + epTag;
                                    }
                                    if (baseName) return baseName;
                                }
                            }
                        }
                    } catch (e) {}
                    return '';
                }
                function getOgTitle() {
                    try {
                        var ogVid = document.querySelector('meta[property="og:video:title"]');
                        if (ogVid && ogVid.getAttribute) {
                            var v = cleanTitleCandidate(ogVid.getAttribute('content') || '');
                            if (v) return v;
                        }
                        var og = document.querySelector('meta[property="og:title"], meta[name="twitter:title"], meta[itemprop="name"], meta[name="title"]');
                        if (og && og.getAttribute) {
                            var c = cleanTitleCandidate(og.getAttribute('content') || '');
                            if (c) return c;
                        }
                    } catch (e) {}
                    return '';
                }
                function getPlayerConfigTitle() {
                    try {
                        if (window.ytInitialPlayerResponse && window.ytInitialPlayerResponse.videoDetails) {
                            var yt = cleanTitleCandidate(window.ytInitialPlayerResponse.videoDetails.title);
                            if (yt) return yt;
                        }
                        if (typeof window.jwplayer === 'function') {
                            var pl = window.jwplayer();
                            var item = pl && pl.getPlaylistItem ? pl.getPlaylistItem() : null;
                            var jwTitle = item && cleanTitleCandidate(item.title || '');
                            if (jwTitle) return jwTitle;
                        }
                        if (window.__INITIAL_DATA__ && window.__INITIAL_DATA__.title) {
                            var initTitle = cleanTitleCandidate(window.__INITIAL_DATA__.title);
                            if (initTitle) return initTitle;
                        }
                    } catch (e) {}
                    return '';
                }
                function getElementTitleAndDuration() {
                    try {
                        var els = document.querySelectorAll('video, audio');
                        for (var i = 0; i < els.length; i++) {
                            var el = els[i];
                            var t = cleanTitleCandidate(
                                (el.getAttribute && (el.getAttribute('title') || el.getAttribute('aria-label') || el.getAttribute('data-title') || el.getAttribute('data-name'))) || ''
                            );
                            var dur = (typeof el.duration === 'number' && isFinite(el.duration) && el.duration > 0) ? el.duration : 0;
                            if (t || dur > 0) {
                                return { title: t, duration: dur, player: detectPlayerType(el) };
                            }
                        }
                    } catch (e) {}
                    return { title: '', duration: 0, player: detectPlayerType(null) };
                }
                function getMetaTitle() {
                    var elMeta = getElementTitleAndDuration();
                    if (elMeta.title) return elMeta.title;
                    var ld = getJsonLdTitle();
                    if (ld) return ld;
                    var og = getOgTitle();
                    if (og) return og;
                    var p = getPlayerConfigTitle();
                    if (p) return p;
                    try {
                        var h1s = document.querySelectorAll('h1');
                        for (var k = 0; k < Math.min(h1s.length, 3); k++) {
                            var hCand = cleanTitleCandidate(h1s[k].textContent || '');
                            if (hCand) return hCand;
                        }
                    } catch (e) {}
                    return cleanTitleCandidate(document.title || '');
                }
                function sendStructuredMetadata() {
                    try {
                        if (!window.UDMBridge || !window.UDMBridge.onPageMetadataExtractedJson) return;
                        var elMeta = getElementTitleAndDuration();
                        var payload = {
                            jsonLdTitle: getJsonLdTitle(),
                            ogTitle: getOgTitle(),
                            playerConfigTitle: getPlayerConfigTitle(),
                            elementTitle: elMeta.title,
                            pageTitle: cleanTitleCandidate(document.title || ''),
                            durationSec: elMeta.duration || 0,
                            playerType: elMeta.player || '',
                            frameUrl: String((window.location && window.location.href) || '')
                        };
                        var sig = payload.jsonLdTitle + '|' + payload.ogTitle + '|' + payload.playerConfigTitle + '|' + payload.elementTitle + '|' + payload.pageTitle;
                        if (sig === lastMetaSig) return;
                        lastMetaSig = sig;
                        window.UDMBridge.onPageMetadataExtractedJson(JSON.stringify(payload));
                    } catch (e) {}
                }
                function isMediaContentType(ct) {
                    if (!ct) return false;
                    var low = String(ct).toLowerCase();
                    return low.indexOf('mpegurl') !== -1 ||
                        low.indexOf('dash+xml') !== -1 ||
                        low.indexOf('video/') === 0 ||
                        low.indexOf('audio/') === 0;
                }
                function report(url, mime, isNetworkHook, isPlaying, dispName) {
                    if (!url || typeof url !== 'string') return;
                    var abs = resolveAbs(url);
                    if (!abs || abs.indexOf('blob:') === 0 || abs.indexOf('data:') === 0) return;
                    if (!/^https?:\/\//i.test(abs)) return;
                    recordRecentNet(abs);
                    if (seen[abs] && !isPlaying && !mime && !dispName) return;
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
                function notifyMseActivity(force) {
                    try {
                        if (!window.UDMBridge || !window.UDMBridge.onMseActivityJson) return;
                        var now = Date.now();
                        if (!force && (now - lastMseSentTs) < 1200) return;
                        lastMseSentTs = now;
                        var elMeta = getElementTitleAndDuration();
                        var payload = {
                            frameUrl: String((window.location && window.location.href) || ''),
                            mimeCodecs: mseCodecs.slice(0, 8),
                            recentUrls: recentNetUrls.slice(-8),
                            playerType: elMeta.player || '',
                            elementTitle: elMeta.title || getMetaTitle(),
                            durationSec: elMeta.duration || 0
                        };
                        window.UDMBridge.onMseActivityJson(JSON.stringify(payload));
                    } catch (e) {}
                }
                var mediaRe = /(\.(m3u8|mpd|mp4|m4v|mkv|webm|mov|avi|flv|3gp|wmv|ts|m2ts|ogv|mpeg|mpg|mp3|m4a|aac|ogg|opus|flac|wav|vtt|srt)(\?|#|$)|mime=(video|audio)|\/(manifest|playlist|master\.m3u8|master\.txt|index\.txt|playlist\.txt|stream\.txt|get_video|get_file|videoplayback|hls\/|dash\/))/i;
                function scanPerfEntries() {
                    try {
                        if (!window.performance || !window.performance.getEntriesByType) return;
                        var entries = window.performance.getEntriesByType('resource') || [];
                        for (var i = 0; i < entries.length; i++) {
                            var nm = entries[i] && entries[i].name;
                            if (nm) {
                                recordRecentNet(nm);
                                if (mediaRe.test(nm)) {
                                    report(nm, '', true, false);
                                }
                            }
                        }
                    } catch (e) {}
                }
                try {
                    if (window.PerformanceObserver) {
                        var perfObs = new PerformanceObserver(function(list) {
                            try {
                                var entries = list.getEntries() || [];
                                for (var i = 0; i < entries.length; i++) {
                                    var nm = entries[i] && entries[i].name;
                                    if (nm) {
                                        recordRecentNet(nm);
                                        if (mediaRe.test(nm)) {
                                            report(nm, '', true, false);
                                        }
                                    }
                                }
                            } catch (e) {}
                        });
                        perfObs.observe({ entryTypes: ['resource'] });
                    }
                } catch (e) {}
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
                        sendStructuredMetadata();
                        var activeMediaUrls = [];
                        var detectedPlaying = playingUrl || '';
                        var hasBlobPlayer = false;
                        var vids = document.querySelectorAll('video, audio, source, track');
                        for (var i = 0; i < vids.length; i++) {
                            var el = vids[i];
                            var src = el.currentSrc || el.src || (el.getAttribute && el.getAttribute('src'));
                            if (src) {
                                if (src.indexOf('blob:') === 0) {
                                    hasBlobPlayer = true;
                                    continue;
                                }
                                var hint = el.type || (el.tagName === 'TRACK' ? 'text/vtt' : (el.tagName === 'AUDIO' ? 'audio/mpeg' : 'video/mp4'));
                                var isElPlaying = (el.tagName === 'VIDEO' || el.tagName === 'AUDIO') && !el.paused && !el.ended;
                                if (isElPlaying && !detectedPlaying) detectedPlaying = src;
                                if (el.tagName !== 'TRACK' && src.indexOf('data:') !== 0) {
                                    activeMediaUrls.push(resolveAbs(src));
                                }
                                report(src, hint, false, isElPlaying);
                            }
                        }
                        if (hasBlobPlayer && (mseCodecs.length > 0 || recentNetUrls.length > 0)) {
                            notifyMseActivity(false);
                        }
                        if (isTopFrame && window.UDMBridge && window.UDMBridge.onDomMediaSnapshot) {
                            window.UDMBridge.onDomMediaSnapshot(
                                activeMediaUrls.join('\n'),
                                (detectedPlaying && detectedPlaying.indexOf('blob:') !== 0) ? resolveAbs(detectedPlaying) : '',
                                getMetaTitle()
                            );
                        }
                    } catch (e) {}
                }
                // Hook MediaSource / SourceBuffer / URL.createObjectURL to uncover blob-backed stream URLs
                try {
                    if (window.MediaSource && MediaSource.prototype.addSourceBuffer) {
                        var origAddSb = MediaSource.prototype.addSourceBuffer;
                        MediaSource.prototype.addSourceBuffer = function(mimeType) {
                            try {
                                var mStr = String(mimeType || '').trim();
                                if (mStr && mseCodecs.indexOf(mStr) === -1) mseCodecs.push(mStr);
                                notifyMseActivity(false);
                            } catch (e) {}
                            return origAddSb.apply(this, arguments);
                        };
                    }
                    if (window.SourceBuffer && SourceBuffer.prototype.appendBuffer) {
                        var origAppend = SourceBuffer.prototype.appendBuffer;
                        SourceBuffer.prototype.appendBuffer = function() {
                            try {
                                if (!this.__udmAppendSeen) {
                                    this.__udmAppendSeen = true;
                                    notifyMseActivity(true);
                                }
                            } catch (e) {}
                            return origAppend.apply(this, arguments);
                        };
                    }
                    if (window.URL && URL.createObjectURL) {
                        var origCreateObj = URL.createObjectURL;
                        URL.createObjectURL = function(obj) {
                            var blobUrl = origCreateObj.apply(this, arguments);
                            try {
                                if (window.MediaSource && obj instanceof window.MediaSource) {
                                    notifyMseActivity(false);
                                }
                            } catch (e) {}
                            return blobUrl;
                        };
                    }
                } catch (e) {}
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
                            if (s && s.indexOf('blob:') === 0) {
                                notifyMseActivity(true);
                            } else if (s && s.indexOf('data:') !== 0) {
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
                                if (s && s.indexOf('blob:') === 0) {
                                    notifyMseActivity(true);
                                } else if (s && s.indexOf('data:') !== 0) {
                                    report(s, this.type || '', false, true);
                                }
                                scanPerfEntries();
                            } catch (e) {}
                            return origPlay.apply(this, arguments);
                        };
                    }
                } catch (e) {}
                try {
                    function isRelevantMutation(muts) {
                        for (var i = 0; i < muts.length; i++) {
                            var m = muts[i];
                            if (m.type === 'attributes') {
                                var tag = (m.target && m.target.tagName) || '';
                                if (tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE' || tag === 'IFRAME' || tag === 'TRACK') return true;
                            } else if (m.addedNodes && m.addedNodes.length > 0) {
                                for (var j = 0; j < m.addedNodes.length; j++) {
                                    var n = m.addedNodes[j];
                                    if (!n || n.nodeType !== 1) continue;
                                    var nt = n.tagName || '';
                                    if (nt === 'VIDEO' || nt === 'AUDIO' || nt === 'SOURCE' || nt === 'IFRAME' || nt === 'TRACK') return true;
                                    if (n.querySelector && n.querySelector('video, audio, iframe')) return true;
                                }
                            } else if (m.removedNodes && m.removedNodes.length > 0) {
                                for (var r = 0; r < m.removedNodes.length; r++) {
                                    var rn = m.removedNodes[r];
                                    if (rn && rn.nodeType === 1 && (rn.tagName === 'IFRAME' || rn.tagName === 'VIDEO')) return true;
                                }
                            }
                        }
                        return false;
                    }
                    var scanTimer = null;
                    var obs = new MutationObserver(function(muts) {
                        if (scanTimer || !muts || muts.length === 0) return;
                        if (!isRelevantMutation(muts)) return;
                        scanTimer = setTimeout(function() {
                            scanTimer = null;
                            scanDom('');
                        }, 300);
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
                            if (u) {
                                recordRecentNet(resolveAbs(u));
                                if (mediaRe.test(u)) report(u, '', true, false);
                            }
                            var p = origFetch.apply(this, arguments);
                            if (p && typeof p.then === 'function') {
                                p.then(function(resp) {
                                    try {
                                        if (!resp || !resp.headers) return;
                                        var ct = resp.headers.get('content-type') || '';
                                        var cd = resp.headers.get('content-disposition') || '';
                                        var respUrl = resp.url || u || '';
                                        recordRecentNet(resolveAbs(respUrl));
                                        if (respUrl && (isMediaContentType(ct) || /attachment|filename=/i.test(cd))) {
                                            report(respUrl, ct.split(';')[0].trim(), true, false, cd);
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
                            if (this.__udmReqUrl) {
                                recordRecentNet(resolveAbs(this.__udmReqUrl));
                                if (mediaRe.test(this.__udmReqUrl)) {
                                    report(this.__udmReqUrl, '', true, false);
                                }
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
                                            var cd = xhr.getResponseHeader && xhr.getResponseHeader('content-disposition');
                                            var finalUrl = xhr.responseURL || xhr.__udmReqUrl || '';
                                            recordRecentNet(resolveAbs(finalUrl));
                                            if (finalUrl && (isMediaContentType(ct) || /attachment|filename=/i.test(cd || ''))) {
                                                report(finalUrl, String(ct || '').split(';')[0].trim(), true, false, cd || '');
                                            } else if (xhr.readyState === 4 && finalUrl && (!xhr.responseType || xhr.responseType === 'text')) {
                                                var txt = (typeof xhr.responseText === 'string') ? xhr.responseText.slice(0, 512).trim() : '';
                                                if (txt.indexOf('#EXTM3U') === 0) {
                                                    report(finalUrl, 'application/vnd.apple.mpegurl', true, false);
                                                } else if (txt.indexOf('<MPD') !== -1) {
                                                    report(finalUrl, 'application/dash+xml', true, false);
                                                }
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
