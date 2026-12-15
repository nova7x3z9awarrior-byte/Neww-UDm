package com.example.browser

import java.net.URI

enum class BlockVerdict {
    ALLOW,
    BLOCK_AD,
    BLOCK_TRACKER,
    BLOCK_POPUP
}

class AdBlockEngine {

    private val adDomains: Set<String> = hashSetOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
        "pagead2.googlesyndication.com", "tpc.googlesyndication.com", "imasdk.googleapis.com",
        "ads.youtube.com", "ad.doubleclick.net", "stats.g.doubleclick.net",
        "amazon-adsystem.com", "aax.amazon-adsystem.com", "c.amazon-adsystem.com",
        "adnxs.com", "ib.adnxs.com", "acdn.adnxs.com", "pubmatic.com", "ads.pubmatic.com",
        "rubiconproject.com", "fastlane.rubiconproject.com", "openx.net", "rtb.openx.net",
        "criteo.com", "criteo.net", "bidder.criteo.com", "casalemedia.com", "indexww.com",
        "smartadserver.com", "ww251.smartadserver.com", "taboola.com", "cdn.taboola.com",
        "trc.taboola.com", "outbrain.com", "widgets.outbrain.com", "mgid.com", "servicer.mgid.com",
        "revcontent.com", "trends.revcontent.com", "adblade.com", "bidswitch.net",
        "sharethrough.com", "triplelift.com", "teads.tv", "a.teads.tv", "spotxchange.com",
        "lkqd.net", "springserve.com", "connatix.com", "aniview.com", "media.net",
        "contextual.media.net", "adroll.com", "advertising.com", "adtech.de", "adtechus.com",
        "appnexus.com", "bidvertiser.com", "buysellads.com", "carbonads.com", "chitika.com",
        "exponential.com", "infolinks.com", "lijit.com", "sovrn.com", "yieldmo.com",
        "33across.com", "undertone.com", "zemanta.com", "adcolony.com", "applovin.com",
        "chartboost.com", "inmobi.com", "ironsrc.com", "unityads.unity3d.com", "vungle.com",
        "fyber.com", "tapjoy.com", "mopub.com", "smaato.net", "startappservice.com",
        "kargo.com", "gumgum.com", "nativo.com", "skimresources.com", "viglink.com",
        "adform.net", "adition.com", "adocean.pl", "adserver.org", "adserverplus.com",
        "zedo.com", "turn.com", "serving-sys.com", "sizmek.com", "flashtalking.com",
        "innovid.com", "extreme-dm.com", "admarketplace.net", "yieldmanager.com",
        "2mdn.net", "admob.com", "adsafeprotected.com", "doubleverify.com", "moatads.com"
    )

    private val trackerDomains: Set<String> = hashSetOf(
        "google-analytics.com", "ssl.google-analytics.com", "www.google-analytics.com",
        "googletagmanager.com", "www.googletagmanager.com", "analytics.google.com",
        "connect.facebook.net", "pixel.facebook.com", "an.facebook.com",
        "scorecardresearch.com", "b.scorecardresearch.com", "quantserve.com", "pixel.quantserve.com",
        "hotjar.com", "static.hotjar.com", "script.hotjar.com", "clarity.ms", "www.clarity.ms",
        "mixpanel.com", "api.mixpanel.com", "segment.io", "api.segment.io", "cdn.segment.com",
        "amplitude.com", "api.amplitude.com", "branch.io", "app.link", "appsflyer.com",
        "adjust.com", "app.adjust.com", "kochava.com", "singular.net", "tenjin.io",
        "mc.yandex.ru", "metrika.yandex.ru", "bat.bing.com", "c.bing.com", "analytics.twitter.com",
        "static.ads-twitter.com", "ads-api.twitter.com", "px.ads.linkedin.com", "snap.licdn.com",
        "sc-static.net", "tr.snapchat.com", "analytics.tiktok.com", "business-api.tiktok.com",
        "newrelic.com", "bam.nr-data.net", "js-agent.newrelic.com", "sentry.io",
        "bugsnag.com", "rollbar.com", "fullstory.com", "rs.fullstory.com", "mouseflow.com",
        "crazyegg.com", "luckyorange.com", "chartbeat.com", "static.chartbeat.com",
        "omtrdc.net", "2o7.net", "demdex.net", "krxd.net", "bluekai.com", "exelator.com",
        "rlcdn.com", "mathtag.com", "agkn.com", "narrativ.com", "pippio.com", "tapad.com",
        "crwdcntrl.net", "eyeota.net", "jwpltx.com", "ping.chartbeat.net", "heapanalytics.com"
    )

    private val popupDomains: Set<String> = hashSetOf(
        "popads.net", "c1.popads.net", "c2.popads.net", "popcash.net", "cdn.popcash.net",
        "propellerads.com", "ad.propellerads.com", "go.propellerads.com", "onclkds.com",
        "adsterra.com", "highperformanceformat.com", "profitabledisplaynetwork.com",
        "exoclick.com", "main.exoclick.com", "a.exoclick.com", "syndication.exoclick.com",
        "juicyads.com", "adserver.juicyads.com", "trafficjunky.net", "trafficjunky.com",
        "clickadu.com", "hilltopads.net", "admaven.com", "d11o9o02y3g7r1.cloudfront.net",
        "onclicka.com", "monetag.com", "galaksion.com", "richads.com", "lospollos.com",
        "acscdn.com", "alwingulla.com", "pushub.net", "pushame.com", "notix.io",
        "adcash.com", "acint.net", "revrtb.com", "tsyndicate.com", "realsrv.com",
        "magsrv.com", "pemsrv.com", "trackwilltrk.com", "trk.ad", "ad-maven.com",
        "popunder.net", "popmyads.com", "adspyglass.com", "traficfactory.com",
        "ero-advertising.com", "plugrush.com", "trafficstars.com", "twinred.com",
        "clickaine.com", "evadav.com", "rollerads.com", "mondiad.com", "kadam.net",
        "octoclick.com", "daopush.com", "megapu.sh", "zeropark.com", "redirectvoluum.com"
    )

    private val adUrlPatterns = listOf(
        "/pagead/", "/adserver", "/adserv", "/ad_banner", "/ads/banner", "/banner_ad",
        "/popunder", "/pop_under", "/vast.xml", "/vmap.xml", "/prebid", "vast_tag=",
        "doubleclick.net", "googlesyndication", "/adsense/", "/adsystem/", "/aff_c?",
        "/click.php?", "ad_type=", "ad_slot=", "/track/pixel", "/pixel.gif", "/beacon.gif",
        "interstitial_ad", "rewarded_ad", "/sponsored-content/"
    )

    val totalRuleCount: Int
        get() = adDomains.size + trackerDomains.size + popupDomains.size + adUrlPatterns.size

    fun evaluateRequest(
        requestUrl: String,
        pageHost: String?,
        adBlockingEnabled: Boolean,
        siteDisabled: Boolean,
        allowedSites: List<String>
    ): BlockVerdict {
        if (!adBlockingEnabled || siteDisabled) return BlockVerdict.ALLOW
        val normalizedPageHost = pageHost?.lowercase()?.removePrefix("www.") ?: ""
        if (normalizedPageHost.isNotBlank() && allowedSites.any {
                val clean = it.lowercase().removePrefix("www.")
                normalizedPageHost == clean || normalizedPageHost.endsWith(".$clean")
            }
        ) {
            return BlockVerdict.ALLOW
        }

        val host = extractHost(requestUrl) ?: return BlockVerdict.ALLOW
        if (matchesDomainSet(host, popupDomains)) return BlockVerdict.BLOCK_POPUP
        if (matchesDomainSet(host, adDomains)) return BlockVerdict.BLOCK_AD
        if (matchesDomainSet(host, trackerDomains)) return BlockVerdict.BLOCK_TRACKER

        val lower = requestUrl.lowercase()
        // Avoid blocking actual media files even if a path contains generic words
        if (lower.endsWith(".mp4") || lower.endsWith(".m3u8") || lower.endsWith(".mpd") || lower.endsWith(".mkv")) {
            return BlockVerdict.ALLOW
        }
        if (adUrlPatterns.any { lower.contains(it) }) {
            return if (lower.contains("popunder") || lower.contains("pop_under")) {
                BlockVerdict.BLOCK_POPUP
            } else {
                BlockVerdict.BLOCK_AD
            }
        }
        return BlockVerdict.ALLOW
    }

    fun isPopupOrAdNavigation(url: String): Boolean {
        val host = extractHost(url) ?: return false
        if (matchesDomainSet(host, popupDomains) || matchesDomainSet(host, adDomains)) return true
        val lower = url.lowercase()
        return lower.contains("popunder") ||
            lower.contains("pop_under") ||
            lower.contains("click.php?") ||
            lower.contains("/aff_c?") ||
            lower.contains("clickadu") ||
            lower.contains("propeller") ||
            lower.contains("adsterra")
    }

    fun isCrossDomainRedirect(fromUrl: String?, toUrl: String): Boolean {
        if (fromUrl.isNullOrBlank()) return false
        val fromHost = extractBaseDomain(extractHost(fromUrl) ?: return false)
        val toHost = extractBaseDomain(extractHost(toUrl) ?: return false)
        return fromHost != toHost
    }

    fun extractHost(url: String): String? = runCatching {
        URI(url).host?.lowercase()?.removePrefix("www.")
    }.getOrNull()

    fun extractBaseDomain(host: String): String {
        val parts = host.split('.').filter { it.isNotBlank() }
        return if (parts.size >= 2) "${parts[parts.size - 2]}.${parts[parts.size - 1]}" else host
    }

    private fun matchesDomainSet(host: String, set: Set<String>): Boolean {
        if (set.contains(host)) return true
        var idx = host.indexOf('.')
        while (idx != -1) {
            val parent = host.substring(idx + 1)
            if (set.contains(parent)) return true
            idx = host.indexOf('.', idx + 1)
        }
        return false
    }

    companion object {
        const val COSMETIC_ADBLOCK_JS = """
            (function() {
                try {
                    if (!document.getElementById('udm-adblock-css')) {
                        var style = document.createElement('style');
                        style.id = 'udm-adblock-css';
                        style.textContent = [
                            '.adsbygoogle', 'ins.adsbygoogle', '[id^="google_ads_"]', '[id^="div-gpt-ad"]',
                            '[class*="ad-banner"]', '[class*="ad_banner"]', '[class*="ad-slot"]', '[class*="ad_slot"]',
                            '[class*="ad-wrapper"]', '[class*="ad_wrapper"]', '[class*="ad-container"]', '[id*="ad-container"]',
                            '[class*="ad-placeholder"]', '[class*="ad-unit"]', '[class*="adunit"]',
                            '[class*="popup-overlay"]', '[class*="popunder"]', '[data-ad-slot]', '[data-ad-client]',
                            '[data-google-query-id]', '[aria-label="Advertisement"]', '[aria-label="advertisement"]',
                            '.taboola-widget', '.OUTBRAIN', '#taboola-below-article-thumbnails', '.mgbox',
                            '.udm-collapsed-ad'
                        ].join(', ') + ' { display: none !important; visibility: hidden !important; width: 0 !important; height: 0 !important; min-height: 0 !important; max-height: 0 !important; margin: 0 !important; padding: 0 !important; border: 0 !important; overflow: hidden !important; pointer-events: none !important; }';
                        (document.head || document.documentElement).appendChild(style);
                    }

                    var adHostRe = /(doubleclick\.net|googlesyndication|googleadservices|adnxs\.com|pubmatic|rubiconproject|openx\.net|criteo|taboola|outbrain|mgid|adsterra|exoclick|popads|popcash|propellerads|admaven|trafficjunky|juicyads|hilltopads|clickadu|monetag|onclicka)/i;
                    var adClassRe = /(^|[-_\s])(ad|ads|advert|advertisement|adslot|adbox|adunit|adwrapper|banner-ad|sponsor|sponsored|taboola|outbrain)([-_\s]|$)/i;

                    function collapseNode(el) {
                        if (!el || el === document.body || el === document.documentElement) return;
                        el.classList.add('udm-collapsed-ad');
                        el.style.setProperty('display', 'none', 'important');
                        el.style.setProperty('height', '0px', 'important');
                        el.style.setProperty('min-height', '0px', 'important');
                        el.style.setProperty('margin', '0px', 'important');
                        el.style.setProperty('padding', '0px', 'important');
                        el.style.setProperty('pointer-events', 'none', 'important');
                    }

                    function hasRealMediaOrText(el) {
                        if (!el) return false;
                        if (el.querySelector('video, audio, input, textarea, button, form')) return true;
                        var imgs = el.querySelectorAll('img');
                        for (var i = 0; i < imgs.length; i++) {
                            var st = getComputedStyle(imgs[i]);
                            if (st.display !== 'none' && imgs[i].naturalWidth > 20) return true;
                        }
                        var txt = (el.innerText || '').trim();
                        if (txt.length > 0 && !/^(advertisement|sponsored|ad)$/i.test(txt)) return true;
                        return false;
                    }

                    function collapseEmptyParents(startEl) {
                        var cur = startEl ? startEl.parentElement : null;
                        for (var depth = 0; depth < 3 && cur && cur !== document.body && cur !== document.documentElement; depth++) {
                            if (cur.tagName === 'MAIN' || cur.tagName === 'ARTICLE' || cur.tagName === 'HEADER' || cur.tagName === 'NAV') break;
                            if (!hasRealMediaOrText(cur)) {
                                var nextParent = cur.parentElement;
                                collapseNode(cur);
                                cur = nextParent;
                            } else {
                                break;
                            }
                        }
                    }

                    function sweepClickHijackOverlays() {
                        try {
                            var vw = window.innerWidth || 360;
                            var vh = window.innerHeight || 640;
                            var candidates = document.querySelectorAll('div, a, section, aside');
                            for (var k = 0; k < candidates.length; k++) {
                                var el = candidates[k];
                                if (el.classList.contains('udm-collapsed-ad')) continue;
                                var st = getComputedStyle(el);
                                if (st.position !== 'fixed' && st.position !== 'absolute') continue;
                                var z = parseInt(st.zIndex, 10);
                                if (isNaN(z) || z < 500) continue;
                                var rect = el.getBoundingClientRect();
                                if (rect.width >= vw * 0.75 && rect.height >= vh * 0.5) {
                                    var isTransparent = parseFloat(st.opacity || '1') <= 0.08 || st.backgroundColor === 'rgba(0, 0, 0, 0)' || st.backgroundColor === 'transparent';
                                    var textLen = (el.innerText || '').trim().length;
                                    if (isTransparent && textLen === 0 && !el.querySelector('video, audio, input, button')) {
                                        collapseNode(el);
                                    }
                                }
                            }
                        } catch (e) {}
                    }

                    function sweepAdSpaces() {
                        try {
                            var iframes = document.querySelectorAll('iframe');
                            for (var i = 0; i < iframes.length; i++) {
                                var f = iframes[i];
                                if (f.classList.contains('udm-collapsed-ad')) continue;
                                var src = f.getAttribute('src') || '';
                                var idCls = (f.id || '') + ' ' + (f.className || '');
                                var blockedEmpty = false;
                                try {
                                    if (f.contentDocument && f.contentDocument.body && f.contentDocument.body.innerHTML.trim() === '' && (src === '' || adHostRe.test(src))) {
                                        blockedEmpty = true;
                                    }
                                } catch (crossErr) {}
                                if (adHostRe.test(src) || adClassRe.test(idCls) || blockedEmpty) {
                                    collapseNode(f);
                                    collapseEmptyParents(f);
                                }
                            }

                            var slots = document.querySelectorAll('.adsbygoogle, [data-ad-slot], [id^="div-gpt-ad"], [id^="google_ads_"], [class*="ad-container"], [class*="ad-banner"], [class*="ad-wrapper"], [class*="ad-slot"], [aria-label="Advertisement"]');
                            for (var j = 0; j < slots.length; j++) {
                                collapseNode(slots[j]);
                                collapseEmptyParents(slots[j]);
                            }
                            sweepClickHijackOverlays();
                        } catch (e) {}
                    }

                    sweepAdSpaces();

                    if (!window.__udmCosmeticApplied) {
                        window.__udmCosmeticApplied = true;
                        var sweepTimer = null;
                        var obs = new MutationObserver(function() {
                            if (sweepTimer) return;
                            sweepTimer = setTimeout(function() {
                                sweepTimer = null;
                                sweepAdSpaces();
                            }, 220);
                        });
                        if (document.documentElement) {
                            obs.observe(document.documentElement, { childList: true, subtree: true });
                        }
                        var origOpen = window.open;
                        window.open = function(u, n, f) {
                            var urlStr = u ? String(u) : '';
                            var activeGesture = !!(navigator.userActivation && navigator.userActivation.isActive);
                            if (window.UDMBridge && urlStr) {
                                window.UDMBridge.onPopupAttempt(urlStr, activeGesture);
                                return null;
                            }
                            return activeGesture && !adHostRe.test(urlStr) ? origOpen.apply(this, arguments) : null;
                        };
                    }
                } catch (e) {}
            })();
        """

        const val ELEMENT_HIDE_PICKER_JS = """
            (function() {
                if (window.__udmPickerActive) {
                    window.__udmPickerActive = false;
                    return 'off';
                }
                window.__udmPickerActive = true;
                var handler = function(e) {
                    if (!window.__udmPickerActive) {
                        document.removeEventListener('click', handler, true);
                        return;
                    }
                    e.preventDefault();
                    e.stopPropagation();
                    var el = e.target;
                    if (el && el !== document.body && el !== document.documentElement) {
                        el.style.setProperty('display', 'none', 'important');
                        window.__udmPickerActive = false;
                        document.removeEventListener('click', handler, true);
                        if (window.UDMBridge) window.UDMBridge.onElementHidden(el.tagName || 'element');
                    }
                };
                document.addEventListener('click', handler, true);
                return 'on';
            })();
        """

        const val DARK_PAGE_CSS_JS = """
            (function() {
                try {
                    var existing = document.getElementById('udm-dark-page-css');
                    if (existing) return;
                    var bg = getComputedStyle(document.body).backgroundColor;
                    if (!bg || bg === 'rgba(0, 0, 0, 0)' || bg === 'rgb(255, 255, 255)' || bg.indexOf('255, 255, 255') !== -1) {
                        var s = document.createElement('style');
                        s.id = 'udm-dark-page-css';
                        s.textContent = 'html { filter: invert(0.92) hue-rotate(180deg); background: #0a0a0a !important; } img, video, picture, canvas, iframe { filter: invert(1) hue-rotate(180deg) !important; }';
                        (document.head || document.documentElement).appendChild(s);
                    }
                } catch (e) {}
            })();
        """
    }
}
