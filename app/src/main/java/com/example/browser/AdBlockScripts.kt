package com.example.browser

/**
 * Modularized WebView injection scripts extracted from AdBlockEngine.
 * Keeps AdBlockEngine smaller while preserving all const val aliases on AdBlockEngine.companion.
 */
object AdBlockScripts {
    const val EARLY_SHIELD_JS = """
            (function() {
                try {
                    var hostNow = (window.location && window.location.hostname) ? window.location.hostname.toLowerCase() : '';
                    if (/(accounts\.google\.|login\.microsoftonline|appleid\.apple|stripe\.com|paypal\.com|paypalobjects\.com|razorpay\.com|adyen\.com|klarna\.com|recaptcha\.net|hcaptcha\.com|challenges\.cloudflare\.com)/i.test(hostNow)) return;
                    if (window.UDMBridge && window.UDMBridge.isShieldActiveForUrl) {
                        var activeNow = false;
                        try { activeNow = !!window.UDMBridge.isShieldActiveForUrl(String(window.location.href || '')); } catch (be) { activeNow = true; }
                        if (!activeNow) return;
                    }
                    var adHostRe = /(doubleclick\.net|googlesyndication|googleadservices|adnxs\.com|pubmatic|rubiconproject|openx\.net|criteo|taboola|outbrain|mgid|adsterra|highperformanceformat|profitabledisplaynetwork|topcreativeformat|effectivegatecpm|exoclick|exosrv|popads|popcash|propellerads|propeller-ads|propellerclick|onclkds|deloton|thaudray|grookda|shukriya90|propu\.sh|in-page-push|admaven|trafficjunky|juicyads|hilltopads|clickadu|monetag|alwingulla|acscdn|onclicka|tsyndicate|realsrv|magsrv|pemsrv|galaksion|richads|adcash|clickaine|evadav|rollerads|mondiad|octoclick|daopush|megapu\.sh|zeropark|voluumtrk|rebrandly|cutt\.ly|shorturl\.at|notifysrv|propush\.me|notix\.io)/i;
                    var adUrlPatternRe = /([?&](zoneid|adzone|bannerid|popunder|vast_tag|subid\d*|click_?id|aff_?id|pub_?id|offer_?id|ymid)=|\/(popunder|popads|popcash|adsterra|monetag)\.js|\/400\/\d{5,}|\/[a-f0-9]{10,}\/invoke\.js)/i;
                    var adThirdPartyUrlRe = /(\/(apu|afu|ntfc|pop|popunder|inpage|push|clk)\.php|\/(pop|popunder|popup|inpage|interstitial|vignette|underpop)\.js)/i;
                    var popListenerSigRe = /(popunder|puShown|pUnder|exoNoBlocking|popMagic|aclib|atOptions|adsterra|monetag|propeller|clickadu|hilltopads|popads|popcash|apu\.php|afu\.php|ntfc\.php)/i;
                    var inlineAdScriptRe = /(atOptions\s*=|aclib\s*\.\s*run(Pop|AutoTag|Banner|Interstitial)|puShown|popMagic|exoNoBlocking|profitabledisplaynetwork|highperformanceformat|topcreativeformat|effectivegatecpm)/i;
                    var popOpenCallRe = /window\s*\.\s*open\s*\(/i;
                    var popStoreSigRe = /(_blank|localStorage|sessionStorage|document\.cookie)/i;
                    var frameworkSigRe = /(react|vue|angular|next|nuxt|turbolinks|history\.pushState)/i;
                    var delegationSigRe = /(\.closest\s*\(|\.matches\s*\(|\.target\b|getAttribute\s*\(|\.dataset\b|classList|hasAttribute\s*\(|download|fetch\s*\(|XMLHttpRequest)/i;
                    var pushWorkerRe = /(ntfc|sw-push|push_worker|service-worker-push|propush|notix|izooto|monetag|pushcrew|subscribers|foxpush)/i;

                    function resolveAbsUrl(u) {
                        try { return new URL(String(u || ''), location.href).href; } catch (e) { return String(u || ''); }
                    }
                    function getHost(u) {
                        try { return new URL(u).hostname.replace(/^www\./, '').toLowerCase(); } catch (e) { return ''; }
                    }
                    function getBaseDomain(h) {
                        if (!h) return '';
                        var parts = h.split('.').filter(Boolean);
                        if (parts.length >= 3) {
                            var last2 = parts[parts.length - 2] + '.' + parts[parts.length - 1];
                            if (/^(co\.uk|org\.uk|gov\.uk|ac\.uk|net\.uk|me\.uk|com\.au|net\.au|org\.au|edu\.au|com\.br|net\.br|org\.br|co\.jp|ne\.jp|or\.jp|ac\.jp|co\.in|net\.in|org\.in|com\.pk|net\.pk|org\.pk|edu\.pk|com\.cn|net\.cn|org\.cn|com\.tw|com\.hk|co\.kr|com\.mx|com\.za|co\.za|co\.nz|com\.sg|com\.tr|com\.ar|com\.sa|com\.eg|co\.id|co\.th|com\.my|com\.ph|com\.vn|com\.ua|com\.ng)$/.test(last2)) {
                                return parts[parts.length - 3] + '.' + last2;
                            }
                        }
                        return parts.length >= 2 ? parts.slice(-2).join('.') : h;
                    }
                    function isSameBaseDomain(h1, h2) {
                        if (!h1 || !h2) return false;
                        if (h1 === h2) return true;
                        return getBaseDomain(h1) === getBaseDomain(h2);
                    }
                    function isAdUrl(u) {
                        if (!u) return false;
                        var abs = resolveAbsUrl(u);
                        if (adHostRe.test(abs) || adUrlPatternRe.test(abs)) return true;
                        var h = getHost(abs);
                        var pageH = getHost(location.href);
                        if (h && pageH && !isSameBaseDomain(h, pageH) && adThirdPartyUrlRe.test(abs)) {
                            return true;
                        }
                        return false;
                    }
                    function isSuspiciousGlobalListener(src) {
                        if (!src || frameworkSigRe.test(src)) return false;
                        if (popListenerSigRe.test(src)) return true;
                        if (delegationSigRe.test(src)) return false;
                        return popOpenCallRe.test(src) && popStoreSigRe.test(src);
                    }

                    window.__udmLastTap = window.__udmLastTap || { ts: 0, tapType: 'interactive', href: '', host: '', isLink: false, isButton: false };

                    function createDummyWindow(allowDeferredNav) {
                        var noop = function() {};
                        var reportDeferred = function(nextUrl) {
                            if (!allowDeferredNav || !nextUrl) return;
                            var rawNext = String(nextUrl).trim();
                            if (!rawNext || rawNext === 'about:blank' || /^\s*javascript:/i.test(rawNext)) return;
                            var absNext = resolveAbsUrl(rawNext);
                            if (isAdUrl(absNext)) {
                                if (window.UDMBridge && window.UDMBridge.onPopupAttempt) {
                                    window.UDMBridge.onPopupAttempt(absNext, false);
                                }
                                return;
                            }
                            if (window.UDMBridge && window.UDMBridge.onPopupAttempt) {
                                window.UDMBridge.onPopupAttempt(absNext, true);
                            }
                        };
                        var locHref = '';
                        var locObj = {
                            assign: reportDeferred,
                            replace: reportDeferred
                        };
                        try {
                            Object.defineProperty(locObj, 'href', {
                                configurable: true,
                                enumerable: true,
                                get: function() { return locHref; },
                                set: function(v) {
                                    locHref = String(v || '');
                                    reportDeferred(v);
                                }
                            });
                        } catch (le) {
                            locObj.href = '';
                        }
                        return {
                            closed: false,
                            opener: null,
                            focus: noop,
                            blur: noop,
                            close: noop,
                            postMessage: noop,
                            location: locObj,
                            document: { open: noop, write: noop, writeln: noop, close: noop }
                        };
                    }

                    function hasRecentUserAction(maxAgeMs) {
                        var tap = window.__udmLastTap;
                        if (!tap || !tap.ts) return false;
                        var age = Date.now() - tap.ts;
                        return age >= 0 && age <= (maxAgeMs || 4500) &&
                            (tap.tapType === 'link' || tap.tapType === 'download' || tap.isLink || tap.isButton);
                    }

                    function isHijackPopupUrl(urlStr, activeGesture) {
                        if (!urlStr || urlStr === 'about:blank' || /^\s*javascript:/i.test(urlStr)) return true;
                        if (/^\s*(blob:|data:)/i.test(urlStr)) return false;
                        var abs = resolveAbsUrl(urlStr);
                        if (!abs || abs === 'about:blank' || abs.indexOf('javascript:') === 0) return true;
                        if (/(accounts\.google\.|login\.microsoftonline|appleid\.apple|stripe\.com|paypal\.com|paypalobjects\.com|razorpay\.com|adyen\.com|klarna\.com|auth|login|oauth|sso|checkout|payment)/i.test(abs)) {
                            return false;
                        }
                        if (isAdUrl(abs)) return true;
                        var tap = window.__udmLastTap;
                        var age = Date.now() - (tap ? tap.ts : 0);
                        var isActionTap = hasRecentUserAction(4500);
                        if (!activeGesture && !(isActionTap && (tap.tapType === 'download' || tap.isButton))) return true;
                        var pageHost = getHost(location.href);
                        var targetHost = getHost(abs);
                        if (!tap || age > 4500 || (tap.tapType !== 'link' && tap.tapType !== 'download' && !tap.isButton)) {
                            return true;
                        }
                        if (tap.tapType === 'download' || tap.isButton) {
                            return false;
                        }
                        if (targetHost && !isSameBaseDomain(targetHost, pageHost)) {
                            if (tap.host && isSameBaseDomain(tap.host, pageHost)) {
                                return false;
                            }
                            if (!tap.host || !isSameBaseDomain(targetHost, tap.host)) {
                                return true;
                            }
                        } else if (!matchesCurrentLinkTap(abs)) {
                            return true;
                        }
                        return false;
                    }

                    function lockWindowOpen(targetWin) {
                        var win = targetWin || window;
                        var orig = win.__udmOrigOpen || win.open;
                        win.__udmOrigOpen = orig;
                        var safeOpen = function(u, n, f) {
                            var rawStr = (u === undefined || u === null) ? '' : String(u).trim();
                            var activeGesture = !!(navigator.userActivation && navigator.userActivation.isActive);
                            if (!rawStr || rawStr === 'about:blank' || /^\s*javascript:/i.test(rawStr)) {
                                var allowAsyncBlank = (activeGesture || hasRecentUserAction(4500)) && window.__udmLastTap &&
                                    (window.__udmLastTap.tapType === 'download' || window.__udmLastTap.isButton);
                                if (!allowAsyncBlank && window.UDMBridge && window.UDMBridge.onPopupAttempt) {
                                    window.UDMBridge.onPopupAttempt('about:blank', false);
                                }
                                return createDummyWindow(allowAsyncBlank);
                            }
                            var absUrl = resolveAbsUrl(rawStr);
                            var hijack = isHijackPopupUrl(rawStr, activeGesture);
                            if (window.UDMBridge && window.UDMBridge.onPopupAttempt) {
                                var allowed = (activeGesture || hasRecentUserAction(4500)) && !hijack;
                                window.UDMBridge.onPopupAttempt(absUrl, allowed);
                                return createDummyWindow(false);
                            }
                            if (!hijack && orig) {
                                return orig.apply(this, arguments);
                            }
                            return createDummyWindow(false);
                        };
                        try {
                            if (win.open !== safeOpen) {
                                Object.defineProperty(win, 'open', {
                                    configurable: true,
                                    enumerable: true,
                                    get: function() { return safeOpen; },
                                    set: function() {}
                                });
                            }
                        } catch (err) {
                            try { win.open = safeOpen; } catch (e2) {}
                        }
                    }

                    lockWindowOpen(window);

                    if (window.__udmEarlyShield) return;
                    window.__udmEarlyShield = true;

                    // 1. aeld: filter known popunder listeners on window/document/html/body without breaking app delegation
                    var origAddListener = EventTarget.prototype.addEventListener;
                    EventTarget.prototype.addEventListener = function(type, listener, options) {
                        try {
                            var isGlobalTarget = (this === window || this === document || this === document.documentElement || this === document.body);
                            var t = String(type || '').toLowerCase();
                            if (isGlobalTarget && listener && (t === 'click' || t === 'mousedown' || t === 'mouseup' || t === 'pointerdown' || t === 'pointerup' || t === 'touchstart' || t === 'touchend' || t === 'blur' || t === 'beforeunload')) {
                                var src = typeof listener === 'function' ? Function.prototype.toString.call(listener) : '';
                                if (isSuspiciousGlobalListener(src)) {
                                    return;
                                }
                            }
                        } catch (e) {}
                        return origAddListener.apply(this, arguments);
                    };

                    // 2. Intercept direct property traps on window/document/body safely without mutating generic HTMLElement.prototype
                    function trapInlineEventProp(targetObj, propName) {
                        try {
                            var desc = Object.getOwnPropertyDescriptor(targetObj, propName);
                            if (!desc || !desc.configurable || !desc.set) return;
                            var origSet = desc.set;
                            Object.defineProperty(targetObj, propName, {
                                configurable: true,
                                enumerable: desc.enumerable,
                                get: desc.get,
                                set: function(fn) {
                                    try {
                                        var isGlobalNode = (this === window || this === document || this === document.documentElement || this === document.body);
                                        if (isGlobalNode && typeof fn === 'function') {
                                            var src = Function.prototype.toString.call(fn);
                                            if (isSuspiciousGlobalListener(src)) {
                                                return;
                                            }
                                        }
                                    } catch (err) {}
                                    return origSet.call(this, fn);
                                }
                            });
                        } catch (e) {}
                    }
                    ['onclick', 'onmousedown', 'ontouchstart', 'onpointerdown'].forEach(function(prop) {
                        trapInlineEventProp(Document.prototype, prop);
                        if (window.HTMLBodyElement) trapInlineEventProp(window.HTMLBodyElement.prototype, prop);
                        trapInlineEventProp(window, prop);
                    });

                    // Only hide transparent overlays that are external ad anchors — never hide legitimate player gesture/control overlays
                    function isTransparentOverlayEl(el, vw, vh) {
                        if (!el || el.nodeType !== 1 || el === document.body || el === document.documentElement) return false;
                        try {
                            if (el.tagName !== 'A') return false;
                            if (el.closest && el.closest('nav, header, footer, form')) return false;
                            var st = getComputedStyle(el);
                            if (st.display === 'none' || st.pointerEvents === 'none') return false;
                            if (st.position !== 'fixed' && st.position !== 'absolute') return false;
                            var bgMatch = String(st.backgroundColor || '').match(/rgba\(\s*\d+\s*,\s*\d+\s*,\s*\d+\s*,\s*([0-9.]+)\s*\)/i);
                            var bgAlpha = bgMatch ? parseFloat(bgMatch[1]) : (st.backgroundColor === 'transparent' ? 0 : 1);
                            var isTransparent = parseFloat(st.opacity || '1') <= 0.14 ||
                                bgAlpha <= 0.12 ||
                                st.backgroundColor === 'transparent';
                            if (!isTransparent) return false;
                            if ((el.textContent || '').trim().length > 0) return false;
                            if (el.querySelector('img, video, svg, input, select')) return false;
                            var href0 = el.href || el.getAttribute('href') || '';
                            if (!href0) return false;
                            if (isAdUrl(href0)) return true;
                            var hrefHost = getHost(href0);
                            if (!hrefHost || isSameBaseDomain(hrefHost, getHost(location.href))) return false;
                            var rect = el.getBoundingClientRect();
                            var bigCover = rect.width >= vw * 0.45 && rect.height >= vh * 0.35;
                            var wrap = el.parentElement;
                            var parentWrap = wrap && wrap.parentElement;
                            var nearPlayer = (wrap && wrap.querySelector('video, iframe')) ||
                                (parentWrap && parentWrap.querySelector('video, iframe'));
                            var overVideo = !!nearPlayer && rect.width >= 140 && rect.height >= 90;
                            return bigCover || overVideo || (rect.width >= 180 && rect.height >= 120);
                        } catch (e) {
                            return false;
                        }
                    }

                    function findInteractiveInPath(e, el) {
                        var path = e && e.composedPath ? e.composedPath() : null;
                        var anchor = null;
                        var btn = null;
                        var pageHost = getHost(location.href);
                        if (path && path.length) {
                            for (var p = 0; p < path.length; p++) {
                                var node = path[p];
                                if (!node || node.nodeType !== 1 || node === document.body || node === document.documentElement) continue;
                                if (!anchor && node.tagName === 'A' && node.getAttribute && node.getAttribute('href') !== null) {
                                    anchor = node;
                                }
                                if (!btn && (
                                    node.tagName === 'BUTTON' || node.tagName === 'INPUT' || node.tagName === 'SELECT' ||
                                    node.tagName === 'SUMMARY' || node.tagName === 'LABEL' || node.tagName === 'VIDEO' ||
                                    (node.getAttribute && (
                                        node.getAttribute('role') === 'button' ||
                                        node.getAttribute('role') === 'link' ||
                                        node.hasAttribute('jsaction') ||
                                        node.hasAttribute('data-ved') ||
                                        node.hasAttribute('data-href') ||
                                        node.hasAttribute('onclick')
                                    ))
                                )) {
                                    var nodeRect = node.getBoundingClientRect ? node.getBoundingClientRect() : null;
                                    if (!nodeRect || nodeRect.height < (window.innerHeight || 640) * 0.78) {
                                        btn = node;
                                    }
                                }
                            }
                        }
                        if (!anchor && el && el.closest) anchor = el.closest('a[href]');
                        if (!btn && el && el.closest) {
                            btn = el.closest('button, [role="button"], [role="link"], [jsaction], [data-ved], [data-href], [onclick], input[type="submit"], input[type="button"], select, summary, label, video');
                        }
                        return { anchor: anchor, btn: btn };
                    }

                    // 3. Multi-layer elementsFromPoint overlay purifier & intelligent tap classifier
                    function recordAndCleanTap(e) {
                        try {
                            var vw = window.innerWidth || 360;
                            var vh = window.innerHeight || 640;
                            var el = e.target;
                            var clientPt = (e.touches && e.touches[0]) ? e.touches[0] : e;
                            var x = typeof clientPt.clientX === 'number' ? clientPt.clientX : -1;
                            var y = typeof clientPt.clientY === 'number' ? clientPt.clientY : -1;

                            if (x >= 0 && y >= 0 && document.elementsFromPoint) {
                                var stack = document.elementsFromPoint(x, y) || [];
                                for (var i = 0; i < stack.length; i++) {
                                    var layer = stack[i];
                                    if (isTransparentOverlayEl(layer, vw, vh)) {
                                        layer.style.setProperty('display', 'none', 'important');
                                        layer.style.setProperty('pointer-events', 'none', 'important');
                                        try { if (layer.tagName === 'A') layer.removeAttribute('href'); } catch (ae) {}
                                    } else {
                                        el = layer;
                                        break;
                                    }
                                }
                            } else if (isTransparentOverlayEl(el, vw, vh)) {
                                el.style.setProperty('display', 'none', 'important');
                                el.style.setProperty('pointer-events', 'none', 'important');
                            }

                            var found = findInteractiveInPath(e, el);
                            var anchor = found.anchor;
                            var btn = found.btn;
                            var rawHref = anchor ? (anchor.getAttribute('href') || '') : '';
                            var absHref = anchor ? (anchor.href || '') : '';
                            if (anchor && /^https?:\/\//i.test(absHref)) {
                                if (e.type === 'pointerdown' || e.type === 'mousedown' || e.type === 'touchstart') {
                                    anchor.__udmOrigHref = absHref;
                                } else if (e.type === 'click' && anchor.__udmOrigHref) {
                                    var origH = getHost(anchor.__udmOrigHref);
                                    var nowH = getHost(absHref);
                                    if (origH && nowH && !isSameBaseDomain(origH, nowH) && isAdUrl(absHref)) {
                                        anchor.href = anchor.__udmOrigHref;
                                        if (window.UDMBridge && window.UDMBridge.onPopupAttempt) {
                                            window.UDMBridge.onPopupAttempt(absHref, false);
                                        }
                                        absHref = anchor.__udmOrigHref;
                                    }
                                }
                            }
                            var isRealHttpLink = !!(anchor && /^https?:\/\//i.test(absHref) && rawHref !== '#' && !rawHref.startsWith('#') && !/^javascript:/i.test(rawHref));
                            if (isRealHttpLink && isAdUrl(absHref)) {
                                isRealHttpLink = false;
                            }

                            var isClickableCard = false;
                            if (!isRealHttpLink && !btn && el && el !== document.body && el !== document.documentElement) {
                                var cur = el;
                                for (var d = 0; d < 5 && cur && cur !== document.body && cur !== document.documentElement; d++) {
                                    var cst = getComputedStyle(cur);
                                    var curRect = cur.getBoundingClientRect();
                                    if (cst.cursor === 'pointer' && curRect.height > 0 && curRect.height < vh * 0.72 && !(curRect.width >= vw * 0.98 && curRect.height >= vh * 0.65)) {
                                        if (cur.querySelector('img, video, svg, a, h1, h2, h3, h4') || inRange((cur.textContent || '').trim().length, 1, 240)) {
                                            isClickableCard = true;
                                            break;
                                        }
                                    }
                                    cur = cur.parentElement;
                                }
                            }

                            var isDownloadAction = false;
                            var dlCheckNode = btn || anchor || el;
                            if (anchor && anchor.hasAttribute && anchor.hasAttribute('download')) {
                                isDownloadAction = true;
                            } else if (dlCheckNode && dlCheckNode.tagName && !dlCheckNode.closest('nav, header, form[role="search"]')) {
                                var dlTxt = ((dlCheckNode.innerText || dlCheckNode.textContent || '') + ' ' +
                                    (dlCheckNode.getAttribute ? ((dlCheckNode.getAttribute('aria-label') || '') + ' ' + (dlCheckNode.className || '') + ' ' + (dlCheckNode.id || '')) : '')).trim();
                                if (dlTxt.length > 0 && dlTxt.length <= 100 && /\b(download|generate\s*link|get\s*link|direct\s*link|mirror\s*\d*|free\s*download|i'?m\s*not\s*a\s*robot|not\s*a\s*robot|verify|continue|proceed|human)\b/i.test(dlTxt)) {
                                    isDownloadAction = true;
                                }
                            }

                            var isInteractiveTap = isRealHttpLink || !!btn || isClickableCard || isDownloadAction || (anchor && rawHref);
                            if (e.type !== 'click' && !isInteractiveTap) {
                                return;
                            }

                            var tapType = isDownloadAction ? 'download' : (isRealHttpLink ? 'link' : (isInteractiveTap ? 'interactive' : 'passive'));
                            window.__udmLastTap = {
                                ts: Date.now(),
                                tapType: tapType,
                                href: isRealHttpLink ? absHref : '',
                                host: isRealHttpLink ? getHost(absHref) : '',
                                isLink: isRealHttpLink,
                                isButton: !!(btn || isClickableCard || isDownloadAction)
                            };
                            if (window.UDMBridge && window.UDMBridge.onTapClassified) {
                                window.UDMBridge.onTapClassified(tapType, isRealHttpLink ? absHref : '');
                            } else if (isRealHttpLink && window.UDMBridge && window.UDMBridge.onRealLinkTapped) {
                                window.UDMBridge.onRealLinkTapped(absHref);
                            }
                        } catch (err) {}
                    }

                    function inRange(len, min, max) { return len >= min && len <= max; }

                    origAddListener.call(document, 'pointerdown', recordAndCleanTap, true);
                    origAddListener.call(document, 'mousedown', recordAndCleanTap, true);
                    origAddListener.call(document, 'touchstart', recordAndCleanTap, { capture: true, passive: true });
                    origAddListener.call(document, 'click', recordAndCleanTap, true);
                    origAddListener.call(document, 'pointerup', function() {
                        try {
                            setTimeout(function() { if (window.__udmSweepAdSpaces) window.__udmSweepAdSpaces(); }, 180);
                        } catch (e) {}
                    }, true);

                    // 3b. Report JS location.assign / location.replace initiation to native RedirectProtectionEngine
                    function reportJsNav(urlStr, method, activeGesture) {
                        try {
                            if (window.UDMBridge && window.UDMBridge.onJsNavigationAttempt && urlStr) {
                                window.UDMBridge.onJsNavigationAttempt(resolveAbsUrl(urlStr), method, !!activeGesture);
                            }
                        } catch (err) {}
                    }
                    try {
                        if (window.Location && Location.prototype) {
                            var origAssign = Location.prototype.assign;
                            if (origAssign) {
                                Location.prototype.assign = function(u) {
                                    var activeG = !!(navigator.userActivation && navigator.userActivation.isActive);
                                    reportJsNav(u, 'assign', activeG);
                                    return origAssign.apply(this, arguments);
                                };
                            }
                            var origReplace = Location.prototype.replace;
                            if (origReplace) {
                                Location.prototype.replace = function(u) {
                                    var activeG = !!(navigator.userActivation && navigator.userActivation.isActive);
                                    reportJsNav(u, 'replace', activeG);
                                    return origReplace.apply(this, arguments);
                                };
                            }
                        }
                    } catch (e) {}

                    // 4. Block programmatic synthetic clicks & dispatchEvent popunders
                    function matchesCurrentLinkTap(absHref) {
                        var tap = window.__udmLastTap;
                        if (!tap || !tap.isLink || !tap.host) return false;
                        if ((Date.now() - tap.ts) > 2000) return false;
                        var h = getHost(absHref);
                        return !!(h && isSameBaseDomain(h, tap.host));
                    }

                    var origAnchorClick = HTMLAnchorElement.prototype.click;
                    HTMLAnchorElement.prototype.click = function() {
                        try {
                            var href = this.href || this.getAttribute('href') || '';
                            var hasDownloadAttr = !!(this.hasAttribute && this.hasAttribute('download'));
                            var isBlobOrData = /^\s*(blob:|data:)/i.test(href);
                            if (isBlobOrData || hasDownloadAttr) {
                                return origAnchorClick.apply(this, arguments);
                            }
                            var absHref = href ? resolveAbsUrl(href) : '';
                            var activeGesture = !!(navigator.userActivation && navigator.userActivation.isActive);
                            var actionWindowMs = (this.isConnected === false) ? 4500 : 30000;
                            var recentAction = hasRecentUserAction(actionWindowMs);
                            var isAdTarget = isAdUrl(absHref);
                            var isUnsolicitedCrossSite = !activeGesture && !recentAction && href && (!this.isConnected || !isSameBaseDomain(getHost(href), getHost(location.href)));
                            var tgtHost = href ? getHost(href) : '';
                            var isCrossOrigin = !!(tgtHost && !isSameBaseDomain(tgtHost, getHost(location.href)));
                            var isAuthTarget = /(accounts\.google\.|login\.microsoftonline|appleid\.apple|stripe\.com|paypal\.com|paypalobjects\.com|razorpay\.com|adyen\.com|auth|login|oauth|sso|checkout|payment)/i.test(absHref);
                            var tapMatchesOrAction = matchesCurrentLinkTap(absHref) || recentAction;
                            var isDisconnectedHijack = !this.isConnected && isCrossOrigin && !tapMatchesOrAction;
                            var isTargetBlankHijack = (this.target === '_blank' || !this.isConnected) && !tapMatchesOrAction && !isAuthTarget;
                            var isCrossSiteSyntheticHijack = isCrossOrigin && !tapMatchesOrAction && !isAuthTarget && !hasDownloadAttr;
                            if (isAdTarget || isUnsolicitedCrossSite || isDisconnectedHijack || isTargetBlankHijack || isCrossSiteSyntheticHijack) {
                                if (window.UDMBridge && window.UDMBridge.onPopupAttempt && absHref && !hasDownloadAttr) {
                                    window.UDMBridge.onPopupAttempt(absHref, false);
                                    return;
                                }
                                if (isAdTarget || isDisconnectedHijack || isTargetBlankHijack || isCrossSiteSyntheticHijack) {
                                    return;
                                }
                            }
                        } catch (e) {}
                        return origAnchorClick.apply(this, arguments);
                    };

                    var origDispatch = EventTarget.prototype.dispatchEvent;
                    EventTarget.prototype.dispatchEvent = function(evt) {
                        try {
                            if (evt && (evt.type === 'click' || evt.type === 'mousedown') && this && this.tagName === 'A') {
                                var href = this.href || this.getAttribute('href') || '';
                                var hasDownloadAttr = !!(this.hasAttribute && this.hasAttribute('download'));
                                var isBlobOrData = /^\s*(blob:|data:)/i.test(href);
                                if (isBlobOrData || hasDownloadAttr) {
                                    return origDispatch.apply(this, arguments);
                                }
                                var absHref = href ? resolveAbsUrl(href) : '';
                                var activeGesture = !!(navigator.userActivation && navigator.userActivation.isActive);
                                var actionWindowMs = (this.isConnected === false) ? 4500 : 30000;
                                var recentAction = hasRecentUserAction(actionWindowMs);
                                var tgtHost = href ? getHost(href) : '';
                                var isCrossOrigin = !!(tgtHost && !isSameBaseDomain(tgtHost, getHost(location.href)));
                                var isAuthTarget = /(accounts\.google\.|login\.microsoftonline|appleid\.apple|stripe\.com|paypal\.com|razorpay\.com|auth|login|oauth|sso|checkout|payment)/i.test(absHref);
                                var tapMatchesOrAction = matchesCurrentLinkTap(absHref) || recentAction;
                                var isDisconnectedHijack = !this.isConnected && isCrossOrigin && !tapMatchesOrAction;
                                var isTargetBlankHijack = (this.target === '_blank' || !this.isConnected) && !tapMatchesOrAction && !isAuthTarget;
                                var isCrossSiteSyntheticHijack = isCrossOrigin && !tapMatchesOrAction && !isAuthTarget && !hasDownloadAttr;
                                if (href && (isAdUrl(absHref) || isDisconnectedHijack || isTargetBlankHijack || isCrossSiteSyntheticHijack || (!activeGesture && !recentAction && !this.isConnected && isCrossOrigin))) {
                                    if (window.UDMBridge && window.UDMBridge.onPopupAttempt) {
                                        window.UDMBridge.onPopupAttempt(absHref, false);
                                    }
                                    return false;
                                }
                            }
                        } catch (e) {}
                        return origDispatch.apply(this, arguments);
                    };
                    try {
                        Object.defineProperty(window, 'puShown', { configurable: true, get: function(){ return true; }, set: function(){} });
                    } catch (gErr) {}

                    // 5. Block push-ad service workers (ntfc.php, monetag, push scripts)
                    if (navigator.serviceWorker && navigator.serviceWorker.register) {
                        var origSwReg = navigator.serviceWorker.register.bind(navigator.serviceWorker);
                        navigator.serviceWorker.register = function(scriptURL, options) {
                            try {
                                var u = String(scriptURL || '');
                                if (pushWorkerRe.test(u) || isAdUrl(u)) {
                                    return Promise.reject(new DOMException('Blocked ad service worker', 'SecurityError'));
                                }
                            } catch (e) {}
                            return origSwReg(scriptURL, options);
                        };
                    }

                    // 6. Guard dynamic <script>, <iframe>, <form>.submit(), and <meta http-equiv="refresh"> insertions
                    if (window.HTMLFormElement && HTMLFormElement.prototype.submit) {
                        var origFormSubmit = HTMLFormElement.prototype.submit;
                        HTMLFormElement.prototype.submit = function() {
                            try {
                                var act = this.getAttribute('action') || '';
                                var absAct = act ? resolveAbsUrl(act) : resolveAbsUrl(location.href);
                                var method = String((this.getAttribute && this.getAttribute('method')) || this.method || 'get').toLowerCase();
                                var actHost = absAct ? getHost(absAct) : '';
                                var activeG = !!(navigator.userActivation && navigator.userActivation.isActive);
                                var isAuthForm = /(accounts\.google\.|stripe\.com|paypal\.com|razorpay\.com|adyen\.com|auth|login|oauth|sso|checkout|payment)/i.test(absAct);
                                if (act && absAct) reportJsNav(absAct, 'form_submit', activeG);
                                if (method === 'post' && absAct && !isAdUrl(absAct)) {
                                    return origFormSubmit.apply(this, arguments);
                                }
                                if (absAct && (isAdUrl(absAct) ||
                                    ((this.target === '_blank' || (!activeG && !hasRecentUserAction(30000))) && actHost && !isSameBaseDomain(actHost, getHost(location.href)) && !isAuthForm))) {
                                    if (this.target === '_blank' && window.UDMBridge && window.UDMBridge.onPopupAttempt) {
                                        window.UDMBridge.onPopupAttempt(absAct, false);
                                    }
                                    return;
                                }
                            } catch (e) {}
                            return origFormSubmit.apply(this, arguments);
                        };
                    }

                    try {
                        if (window.Element && Element.prototype.attachShadow && !window.__udmShadowHooked) {
                            window.__udmShadowHooked = true;
                            window.__udmShadowHosts = window.__udmShadowHosts || [];
                            var origAttachShadow = Element.prototype.attachShadow;
                            Element.prototype.attachShadow = function(init) {
                                var sr = origAttachShadow.call(this, init);
                                try {
                                    window.__udmShadowHosts.push({ host: this, shadow: sr });
                                    setTimeout(function() {
                                        try { if (window.__udmSweepAdSpaces) window.__udmSweepAdSpaces(); } catch (se) {}
                                    }, 120);
                                } catch (trackErr) {}
                                return sr;
                            };
                        }
                    } catch (shErr) {}

                    if (window.__udmDomGuardObs && typeof window.__udmDomGuardObs.disconnect === 'function') {
                        try { window.__udmDomGuardObs.disconnect(); } catch (oldDe) {}
                    }
                    var domGuard = new MutationObserver(function(muts) {
                        if (document.hidden || window.__udmTabActive === false) return;
                        try {
                            for (var m = 0; m < muts.length; m++) {
                                var added = muts[m].addedNodes;
                                for (var n = 0; n < added.length; n++) {
                                    var node = added[n];
                                    if (!node || node.nodeType !== 1) continue;
                                    if (node.tagName === 'META') {
                                        var eq = (node.getAttribute('http-equiv') || '').toLowerCase();
                                        var content = node.getAttribute('content') || '';
                                        if (eq === 'refresh' && /url\s*=/i.test(content)) {
                                            var mUrl = content.replace(/^.*?url\s*=\s*['"]?/i, '').replace(/['"]?\s*$/,'');
                                            var absMetaUrl = resolveAbsUrl(mUrl);
                                            reportJsNav(absMetaUrl, 'meta_refresh', false);
                                            if (isAdUrl(absMetaUrl)) {
                                                node.remove();
                                            }
                                        }
                                    } else if (node.tagName === 'SCRIPT') {
                                        var sSrc = node.getAttribute('src') || '';
                                        if (sSrc && isAdUrl(sSrc)) {
                                            node.type = 'javascript/blocked';
                                            node.remove();
                                        } else if (!sSrc) {
                                            var sTxt = node.textContent || '';
                                            var looksLikePlayerInit = /(jwplayer|videojs|hls\.js|new\s+hls|m3u8|sources\s*:|file\s*:|\.setup\s*\(|clappr|plyr|shaka|artplayer|dplayer|fluidplayer)/i.test(sTxt);
                                            if (sTxt && !looksLikePlayerInit && inlineAdScriptRe.test(sTxt)) {
                                                node.type = 'javascript/blocked';
                                                node.textContent = '';
                                                node.remove();
                                            }
                                        }
                                    } else if (node.tagName === 'IFRAME') {
                                        var fSrc = node.getAttribute('src') || node.src || '';
                                        if (fSrc && isAdUrl(fSrc)) {
                                            node.removeAttribute('src');
                                            node.style.setProperty('display', 'none', 'important');
                                            node.remove();
                                        } else {
                                            try {
                                                if (node.contentWindow && node.contentWindow.open) {
                                                    lockWindowOpen(node.contentWindow);
                                                }
                                            } catch (cwErr) {}
                                        }
                                    }
                                }
                            }
                        } catch (e) {}
                    });
                    window.__udmDomGuardObs = domGuard;
                    window.__udmSetDomGuardActive = function(active) {
                        try {
                            if (!active || document.hidden || window.__udmTabActive === false) {
                                domGuard.disconnect();
                            } else {
                                var root = document.documentElement || document;
                                if (root) domGuard.observe(root, { childList: true, subtree: true });
                            }
                        } catch (dgErr) {}
                    };
                    if (window.__udmTabActive === undefined) window.__udmTabActive = true;
                    window.__udmSetDomGuardActive(!document.hidden && window.__udmTabActive !== false);
                } catch (e) {}
            })();
        """

    const val PRIVACY_SHIELD_JS = """
            (function() {
                try {
                    var pings = document.querySelectorAll('a[ping]');
                    for (var i = 0; i < pings.length; i++) pings[i].removeAttribute('ping');
                    if (window.__udmPrivacyShield) return;
                    window.__udmPrivacyShield = true;
                    if (navigator.sendBeacon) {
                        var origBeacon = navigator.sendBeacon.bind(navigator);
                        var trackerRe = /(google-analytics|googletagmanager|doubleclick|facebook\.com\/tr|connect\.facebook\.net|analytics\.|pixel\.|telemetry|\/g\/collect|\/beacon|\/track\/pixel|hotjar|clarity\.ms|mixpanel|amplitude|segment\.io|sentry\.io)/i;
                        navigator.sendBeacon = function(url, data) {
                            try {
                                if (url && trackerRe.test(String(url))) return true;
                            } catch (e) {}
                            return origBeacon(url, data);
                        };
                    }
                } catch (e) {}
            })();
        """

    const val QUICK_FIXES_JS = """
            (function() {
                try {
                    window.canRunAds = true;
                    window.isAdBlockActive = false;
                    window.adBlockDetected = false;
                    window.__adblock = false;
                    var noop = function() {};
                    if (!window.fuckAdBlock) {
                        window.fuckAdBlock = { onDetected: noop, onNotDetected: function(cb){ if (cb) cb(); }, check: noop };
                    }
                    if (!window.blockAdBlock) {
                        window.blockAdBlock = window.fuckAdBlock;
                    }
                } catch (e) {}
            })();
        """

    const val COSMETIC_ADBLOCK_JS = """
            (function() {
                try {
                    var dynamicCss = '__UDM_DYNAMIC_COSMETIC_CSS__';
                    if (!document.getElementById('udm-adblock-css')) {
                        var style = document.createElement('style');
                        style.id = 'udm-adblock-css';
                        style.textContent = (dynamicCss.indexOf('__UDM_DYNAMIC_') === -1 && dynamicCss.length > 0)
                            ? dynamicCss + ' .udm-collapsed-ad { display: none !important; visibility: hidden !important; height: 0 !important; pointer-events: none !important; }'
                            : '.adsbygoogle, ins.adsbygoogle, [id^="google_ads_"], [id^="div-gpt-ad"], [class^="ad-banner"], [class*=" ad-banner"], [class^="ad_banner"], [class*=" ad_banner"], [class^="ad-slot"], [class*=" ad-slot"], [class^="ad_slot"], [class*=" ad_slot"], [class^="ad-wrapper"], [class*=" ad-wrapper"], [class^="ad_wrapper"], [class*=" ad_wrapper"], [class^="ad-container"], [class*=" ad-container"], [class^="ad_container"], [class*=" ad_container"], [id^="ad-container"], [id^="ad_container"], [id^="ad-banner"], [id^="ad-wrapper"], [id^="ad-slot"], [class^="popup-overlay"], [class*=" popup-overlay"], [class^="popunder"], [class*=" popunder"], .popup-ad, [class^="popup-ad-"], [class*=" popup-ad-"], .interstitial-ad, [class^="interstitial-ad-"], [class*=" interstitial-ad-"], [data-ad-slot], ins[data-zone], .taboola-widget, .OUTBRAIN, .mgbox, .udm-collapsed-ad { display: none !important; visibility: hidden !important; width: 0 !important; height: 0 !important; min-height: 0 !important; max-height: 0 !important; margin: 0 !important; padding: 0 !important; border: 0 !important; overflow: hidden !important; pointer-events: none !important; }';
                        (document.head || document.documentElement).appendChild(style);
                    }

                    var adHostRe = /(doubleclick\.net|googlesyndication|googleadservices|adnxs\.com|pubmatic|rubiconproject|openx\.net|criteo|taboola|outbrain|mgid|adsterra|highperformanceformat|profitabledisplaynetwork|topcreativeformat|effectivegatecpm|exoclick|exosrv|popads|popcash|propellerads|onclkds|admaven|trafficjunky|juicyads|hilltopads|clickadu|monetag|alwingulla|acscdn|onclicka|tsyndicate|realsrv|magsrv|pemsrv|galaksion|richads|adcash|clickaine|evadav|rollerads|mondiad)/i;
                    var adClassRe = /(^|[-_\s])(ad|ads|advert|advertisement|adslot|adbox|adunit|adwrapper|banner-ad|sponsor|sponsored|taboola|outbrain|popunder|adsterra)([-_\s]|$)/i;

                    var protectedPlayerRe = /(jwplayer|video-js|vjs-|plyr|shaka|dplayer|artplayer|flowplayer|clappr|hlsjs|mediaelement|bitmovin|theoplayer|player-container|video-player|video-wrapper|player-controls)/i;
                    var protectedSafelinkRe = /(wpsafe|safelink|robot|captcha|recaptcha|hcaptcha|turnstile|countdown|timer|verify|human|generate|get[-_]?link|continue|proceed)/i;
                    var protectedSafelinkTextRe = /(i'?m\s*not\s*a\s*robot|not\s*a\s*robot|verify\s*(?:you\s*are\s*)?human|generate\s*link|get\s*link|please\s*wait|seconds?\s*remaining)/i;

                    function isProtectedUiElement(el) {
                        if (!el || el === document.body || el === document.documentElement) return true;
                        var tag = el.tagName;
                        if (tag === 'VIDEO' || tag === 'AUDIO' || tag === 'NAV' || tag === 'HEADER' || tag === 'FOOTER' || tag === 'MAIN' || tag === 'FORM' || tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || tag === 'BUTTON' || tag === 'LABEL' || tag === 'SUMMARY' || tag === 'DIALOG') return true;
                        if (el.getAttribute) {
                            var role = (el.getAttribute('role') || '').toLowerCase();
                            if (role === 'button' || role === 'dialog' || el.getAttribute('aria-modal') === 'true') return true;
                            if (el.hasAttribute('onclick') || el.hasAttribute('data-href') || el.hasAttribute('data-link') || el.hasAttribute('data-url')) return true;
                        }
                        if (tag === 'A') {
                            if (el.hasAttribute && el.hasAttribute('download')) return true;
                            var aHref = el.href || (el.getAttribute && el.getAttribute('href')) || '';
                            if (!aHref || !adHostRe.test(aHref)) {
                                var aTxt = String(el.textContent || '').trim().slice(0, 80);
                                var aCls = String(el.id || '') + ' ' + String(el.className || '') + ' ' + aTxt;
                                if (/\b(btn|button|download|generate|get\s*link|direct\s*link|mirror)\b/i.test(aCls) || protectedSafelinkRe.test(aCls) || protectedSafelinkTextRe.test(aTxt)) return true;
                            }
                        }
                        var idCls = String(el.id || '') + ' ' + String(el.className || '');
                        if (protectedPlayerRe.test(idCls) || protectedSafelinkRe.test(idCls)) return true;
                        var elTxt = String(el.textContent || '').replace(/\s+/g, ' ').trim();
                        if (elTxt.length > 0 && elTxt.length <= 120 && protectedSafelinkTextRe.test(elTxt) && !adHostRe.test(String(el.innerHTML || ''))) return true;
                        if (el.closest && el.closest('.jwplayer, .video-js, .plyr, .shaka-video-container, .dplayer, .artplayer-app, [class*="wpsafe"], [id*="wpsafe"], [class*="safelink"], [id*="safelink"], [class*="captcha"], [id*="captcha"], [class*="countdown"], [id*="countdown"], video, audio, form, nav')) return true;
                        if (el.querySelector && el.querySelector('video, audio, input, textarea, select, form, button, [role="button"], label, summary, dialog, [data-href], [data-link], [data-url], a[download], .jwplayer, .video-js, .plyr, .shaka-video-container, .dplayer, .artplayer-app, [class*="wpsafe"], [id*="wpsafe"], [class*="safelink"], [id*="safelink"], [class*="countdown"], [id*="countdown"], [class*="captcha"], [id*="captcha"]')) return true;
                        return false;
                    }

                    function collapseNode(el) {
                        if (isProtectedUiElement(el)) return;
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
                        if (el.querySelector('video, audio, input, textarea, button, [role="button"], [onclick], label, summary, form, select, a[download]')) return true;
                        var links = el.querySelectorAll('a[href]');
                        for (var li = 0; li < links.length && li < 8; li++) {
                            var lh = links[li].href || links[li].getAttribute('href') || '';
                            var lt = (links[li].textContent || '').trim();
                            if (lh && !adHostRe.test(lh) && lt.length > 0 && !/^(advertisement|sponsored|ad|close|skip)$/i.test(lt)) {
                                return true;
                            }
                        }
                        var imgs = el.querySelectorAll('img');
                        for (var i = 0; i < imgs.length && i < 8; i++) {
                            if (imgs[i].naturalWidth > 20) return true;
                        }
                        var txt = (el.textContent || '').trim();
                        if (txt.length > 0 && !/^(advertisement|sponsored|ad|close|skip)$/i.test(txt)) return true;
                        return false;
                    }

                    function collapseEmptyParents(startEl) {
                        var cur = startEl ? startEl.parentElement : null;
                        for (var depth = 0; depth < 3 && cur && cur !== document.body && cur !== document.documentElement; depth++) {
                            if (cur.tagName === 'MAIN' || cur.tagName === 'ARTICLE' || cur.tagName === 'HEADER' || cur.tagName === 'NAV' || cur.tagName === 'SECTION' || cur.tagName === 'FORM') break;
                            var curIdCls = String(cur.id || '') + ' ' + String(cur.className || '');
                            if (protectedSafelinkRe.test(curIdCls)) break;
                            if (!hasRealMediaOrText(cur) && !isProtectedUiElement(cur)) {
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
                            var pageHost = (window.location && window.location.hostname ? window.location.hostname.replace(/^www\./, '').toLowerCase() : '');
                            var candidates = document.querySelectorAll('a[target="_blank"], a[href*="zoneid"], a[href*="afu.php"], a[href*="apu.php"], div[style*="fixed"], div[style*="z-index"], ins[style*="fixed"], [class*="popup-overlay"], [class*="popunder"]');
                            var limit = Math.min(candidates.length, 100);
                            for (var k = 0; k < limit; k++) {
                                var el = candidates[k];
                                if (el.classList.contains('udm-collapsed-ad')) continue;
                                var href = el.tagName === 'A' ? (el.href || el.getAttribute('href') || '') : '';
                                if (href && adHostRe.test(href)) {
                                    collapseNode(el);
                                    continue;
                                }
                                if (el.tagName !== 'A') continue;
                                if (!href) continue;
                                var hrefHost = '';
                                try { hrefHost = new URL(href, location.href).hostname.replace(/^www\./, '').toLowerCase(); } catch (ue) {}
                                if (!hrefHost || (pageHost && (hrefHost === pageHost || hrefHost.endsWith('.' + pageHost) || pageHost.endsWith('.' + hrefHost)))) continue;
                                var st = getComputedStyle(el);
                                if (st.position !== 'fixed' && st.position !== 'absolute') continue;
                                var z = parseInt(st.zIndex, 10);
                                if (isNaN(z) || z < 2) continue;
                                var bgMatch = String(st.backgroundColor || '').match(/rgba\(\s*\d+\s*,\s*\d+\s*,\s*\d+\s*,\s*([0-9.]+)\s*\)/i);
                                var bgAlpha = bgMatch ? parseFloat(bgMatch[1]) : (st.backgroundColor === 'transparent' ? 0 : 1);
                                var isTransparent = parseFloat(st.opacity || '1') <= 0.14 ||
                                    bgAlpha <= 0.12 ||
                                    st.backgroundColor === 'transparent';
                                if (!isTransparent || hasRealMediaOrText(el)) continue;

                                var rect = el.getBoundingClientRect();
                                var coversViewport = st.position === 'fixed' && z >= 50 && rect.width >= vw * 0.65 && rect.height >= vh * 0.55;
                                var wrap = el.parentElement;
                                var nearPlayer = (wrap && wrap.querySelector('img, picture, video, iframe')) ||
                                    (wrap && wrap.parentElement && wrap.parentElement.querySelector('video, iframe'));
                                var coversMediaSibling = st.position === 'absolute' && rect.width >= 120 && rect.height >= 90 &&
                                    !!nearPlayer && el.children.length === 0 && !el.querySelector('img, video');

                                if (coversViewport || coversMediaSibling) {
                                    collapseNode(el);
                                }
                            }
                        } catch (e) {}
                    }

                    function sweepFloatingOfferCards() {
                        try {
                            var vw = window.innerWidth || 360;
                            var vh = window.innerHeight || 640;
                            var pushSelectors = '[class*="in-page-push"], [id*="in-page-push"], [class*="inpagepush"], [class*="notix"], [id*="notix"], [class*="propush"], [id*="propush"], [class*="monetag"], [id*="monetag"], [class*="rollerads"], [id*="rollerads"], [class*="evadav"], [id*="evadav"], [id*="ipp-"], [class*="ipp-"], [class*="vpn-banner"], [class*="offer-banner"], [class*="promo-popup"]';
                            var explicitPush = document.querySelectorAll(pushSelectors);
                            for (var pIdx = 0; pIdx < explicitPush.length; pIdx++) {
                                var pe = explicitPush[pIdx];
                                if (!isProtectedUiElement(pe)) {
                                    collapseNode(pe);
                                    collapseEmptyParents(pe);
                                }
                            }

                            var offerRe = /(a special offer for you|today.?s best deal|tap to see today|tap to claim|claim your reward|enable push notifications|allow notifications to continue|special offer.{0,30}get started|use vpn|vpn to watch|watch anything|streaming\s*&\s*video|install vpn|free vpn|fast vpn|recommended vpn|download vpn|turbo download|you have \d+ (new )?message|unread message|system warning|browser update required|clean your phone|tap to watch|unlock hd|exclusive deal|install our app|download faster)/i;
                            var consentRe = /(cookie|consent|gdpr|privacy preference|manage cookies|accept all|sign in|log in|checkout|password)/i;

                            function hasCloseTrigger(root) {
                                try {
                                    if (!root || !root.querySelectorAll) return false;
                                    var btns = root.querySelectorAll('button, span, div, a, i, svg');
                                    var cap = Math.min(btns.length, 32);
                                    for (var b = 0; b < cap; b++) {
                                        var bn = btns[b];
                                        var ar = ((bn.getAttribute && (bn.getAttribute('aria-label') || bn.getAttribute('class'))) || '');
                                        if (/close|dismiss/i.test(ar)) return true;
                                        var bTxt = (bn.textContent || '').trim();
                                        if (/^[×✕✖x]$/i.test(bTxt)) return true;
                                    }
                                } catch (e) {}
                                return false;
                            }

                            function checkOfferContainer(el, textSource) {
                                if (!el || (el.classList && el.classList.contains('udm-collapsed-ad'))) return false;
                                if (isProtectedUiElement(el)) return false;
                                var txt = (textSource || el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                                if (txt.length < 6 || txt.length > 320 || consentRe.test(txt)) return false;
                                if (offerRe.test(txt)) return true;
                                var st = getComputedStyle(el);
                                var isFixedCard = st.position === 'fixed';
                                if (!isFixedCard) return false;
                                var rect = el.getBoundingClientRect();
                                var nearEdge = rect.bottom >= vh * 0.50 || rect.top <= vh * 0.35;
                                if (!nearEdge || rect.height < 40 || rect.height > vh * 0.45 || rect.width < vw * 0.42) return false;
                                if (hasCloseTrigger(el)) {
                                    var hasAdMarkup = adHostRe.test(el.innerHTML || '');
                                    var hasPromoWord = /(vpn|bonus|prize|notification|reward|gift|promo|special offer|best deal|tap to claim|claim your reward)/i.test(txt);
                                    var hasExternalAdLink = false;
                                    var blankLinks = el.querySelectorAll ? el.querySelectorAll('a[target="_blank"]') : [];
                                    for (var bl = 0; bl < blankLinks.length; bl++) {
                                        var blHref = blankLinks[bl].href || blankLinks[bl].getAttribute('href') || '';
                                        if (blHref && adHostRe.test(blHref)) {
                                            hasExternalAdLink = true;
                                            break;
                                        }
                                    }
                                    if (hasExternalAdLink || hasAdMarkup || hasPromoWord) return true;
                                }
                                return false;
                            }

                            var promoNodes = document.querySelectorAll('div, aside, section, ins');
                            var maxCheck = Math.min(promoNodes.length, 360);
                            for (var m = 0; m < maxCheck; m++) {
                                var el = promoNodes[m];
                                if (el.classList.contains('udm-collapsed-ad') || isProtectedUiElement(el)) continue;
                                var st = getComputedStyle(el);
                                if (st.position !== 'fixed' && st.position !== 'sticky') continue;
                                var z = parseInt(st.zIndex, 10);
                                if (st.position === 'sticky' && (isNaN(z) || z < 10)) continue;
                                var rect = el.getBoundingClientRect();
                                if (rect.height <= 0 || rect.height > vh * 0.72 || rect.width < vw * 0.42) continue;
                                if (checkOfferContainer(el, null)) {
                                    collapseNode(el);
                                    collapseEmptyParents(el);
                                }
                            }

                            var checkedShadows = [];
                            if (window.__udmShadowHosts && window.__udmShadowHosts.length) {
                                for (var sIdx = 0; sIdx < window.__udmShadowHosts.length; sIdx++) {
                                    checkedShadows.push(window.__udmShadowHosts[sIdx]);
                                }
                            }
                            if (document.body && document.body.children) {
                                for (var bIdx = 0; bIdx < document.body.children.length; bIdx++) {
                                    var child = document.body.children[bIdx];
                                    if (child && child.shadowRoot) {
                                        checkedShadows.push({ host: child, shadow: child.shadowRoot });
                                    }
                                }
                            }
                            for (var sh = 0; sh < checkedShadows.length; sh++) {
                                var pair = checkedShadows[sh];
                                if (!pair || !pair.host || !pair.shadow) continue;
                                var hostEl = pair.host;
                                if ((hostEl.classList && hostEl.classList.contains('udm-collapsed-ad')) || isProtectedUiElement(hostEl)) continue;
                                var shTxt = (pair.shadow.textContent || '').replace(/\s+/g, ' ').trim();
                                if (!shTxt || shTxt.length > 340 || consentRe.test(shTxt)) continue;
                                if (pair.shadow.querySelector && pair.shadow.querySelector('video, audio, input, form, a[download]')) continue;
                                var shMatches = offerRe.test(shTxt);
                                if (!shMatches && hasCloseTrigger(pair.shadow)) {
                                    var hostRect = hostEl.getBoundingClientRect();
                                    var shadowBox = pair.shadow.querySelector ? pair.shadow.querySelector('div, aside, section') : null;
                                    var boxFixed = shadowBox ? getComputedStyle(shadowBox).position === 'fixed' : false;
                                    var shHtml = pair.shadow.innerHTML || '';
                                    if ((boxFixed || (hostRect.height > 40 && hostRect.height < vh * 0.45)) &&
                                        (/(vpn|streaming|offer|deal|get started|install|claim|reward|notification|watch|gift|promo)/i.test(shTxt) || adHostRe.test(shHtml))) {
                                        shMatches = true;
                                    }
                                }
                                if (shMatches) {
                                    collapseNode(hostEl);
                                    try { hostEl.remove(); } catch (remErr) {}
                                }
                            }
                        } catch (e) {}
                    }

                    function isPureVideoPlayerDoc() {
                        try {
                            return !!document.querySelector('video') &&
                                document.body &&
                                document.body.children.length <= 6;
                        } catch (e) { return false; }
                    }

                    function sweepAdSpaces() {
                        try {
                            if (document.hidden || window.__udmTabActive === false) return;
                            if (isPureVideoPlayerDoc()) {
                                sweepClickHijackOverlays();
                                return;
                            }
                            var iframes = document.querySelectorAll('iframe');
                            for (var i = 0; i < iframes.length; i++) {
                                var f = iframes[i];
                                if (f.classList.contains('udm-collapsed-ad')) continue;
                                var src = f.getAttribute('src') || '';
                                if (/player|embed|youtube|vimeo|dailymotion|twitch|stream|video/i.test(src) && !adHostRe.test(src)) continue;
                                var idCls = (f.id || '') + ' ' + (f.className || '');
                                var blockedEmpty = false;
                                try {
                                    if (f.contentDocument && f.contentDocument.body && f.contentDocument.body.innerHTML.trim() === '' &&
                                        (adHostRe.test(src) || f.hasAttribute('data-ad-slot') || f.hasAttribute('data-zone'))) {
                                        blockedEmpty = true;
                                    }
                                } catch (crossErr) {}
                                if (adHostRe.test(src) || adClassRe.test(idCls) || blockedEmpty) {
                                    collapseNode(f);
                                    collapseEmptyParents(f);
                                }
                            }

                            var slots = document.querySelectorAll('.adsbygoogle, [data-ad-slot], ins[data-zone], [id^="div-gpt-ad"], [id^="google_ads_"], [class^="ad-container"], [class*=" ad-container"], [class^="ad-banner"], [class*=" ad-banner"], [class^="ad-wrapper"], [class*=" ad-wrapper"], [class^="ad-slot"], [class*=" ad-slot"], .sticky-ad, [class^="sticky-ad-"], [class*=" sticky-ad-"], #sticky-ad, [id^="sticky-ad-"], [aria-label="Advertisement"]');
                            for (var j = 0; j < slots.length; j++) {
                                collapseNode(slots[j]);
                                collapseEmptyParents(slots[j]);
                            }
                            sweepClickHijackOverlays();
                            sweepFloatingOfferCards();
                        } catch (e) {}
                    }

                    window.__udmSweepAdSpaces = sweepAdSpaces;
                    if (window.__udmTabActive === undefined) window.__udmTabActive = true;
                    sweepAdSpaces();

                    if (!window.__udmCosmeticApplied) {
                        window.__udmCosmeticApplied = true;
                        setTimeout(sweepAdSpaces, 350);
                        setTimeout(sweepAdSpaces, 1000);
                        setTimeout(sweepAdSpaces, 2400);
                        var sweepTimer = null;
                        if (window.__udmCosmeticObs && typeof window.__udmCosmeticObs.disconnect === 'function') {
                            try { window.__udmCosmeticObs.disconnect(); } catch (oldCe) {}
                        }
                        var obs = new MutationObserver(function(muts) {
                            if (document.hidden || window.__udmTabActive === false) return;
                            if (sweepTimer || !muts || muts.length === 0) return;
                            sweepTimer = setTimeout(function() {
                                sweepTimer = null;
                                sweepAdSpaces();
                            }, 550);
                        });
                        window.__udmCosmeticObs = obs;
                        function attachObs() {
                            if (document.documentElement && !document.hidden && window.__udmTabActive !== false) {
                                try { obs.observe(document.documentElement, { childList: true, subtree: true }); } catch (oe) {}
                            }
                        }
                        attachObs();
                        function pauseActiveMedia() {
                            try {
                                var mediaEls = document.querySelectorAll('video, audio');
                                for (var mi = 0; mi < mediaEls.length; mi++) {
                                    var m = mediaEls[mi];
                                    if (m && !m.paused) {
                                        m.pause();
                                    }
                                }
                            } catch (ve) {}
                        }
                        function disconnectAllObservers(pauseMedia) {
                            if (sweepTimer) { clearTimeout(sweepTimer); sweepTimer = null; }
                            if (window.__udmFindTimer) { clearTimeout(window.__udmFindTimer); window.__udmFindTimer = null; }
                            try { obs.disconnect(); } catch (de) {}
                            try { if (window.__udmSetDomGuardActive) window.__udmSetDomGuardActive(false); else if (window.__udmDomGuardObs) window.__udmDomGuardObs.disconnect(); } catch (dge) {}
                            try { if (window.__udmSetVideoObsActive) window.__udmSetVideoObsActive(false); else if (window.__udmVideoObs) window.__udmVideoObs.disconnect(); } catch (voe) {}
                            try { if (window.__udmFindObs) window.__udmFindObs.disconnect(); } catch (foe) {}
                            if (pauseMedia) pauseActiveMedia();
                        }
                        window.__udmCleanupObservers = function() {
                            window.__udmTabActive = false;
                            window.__udmFindActive = false;
                            disconnectAllObservers(true);
                        };
                        window.__udmSetTabActive = function(active) {
                            window.__udmTabActive = !!active;
                            if (!active) {
                                disconnectAllObservers(true);
                            } else {
                                attachObs();
                                try { if (window.__udmSetDomGuardActive) window.__udmSetDomGuardActive(true); } catch (dge) {}
                                try { if (window.__udmSetVideoObsActive) window.__udmSetVideoObsActive(true); } catch (voe) {}
                                try {
                                    if (window.__udmFindActive && window.__udmFindObs && (document.body || document.documentElement)) {
                                        window.__udmFindObs.observe(document.body || document.documentElement, { childList: true, subtree: true, characterData: true });
                                    }
                                } catch (foe) {}
                                sweepAdSpaces();
                            }
                        };
                        document.addEventListener('visibilitychange', function() {
                            if (document.hidden) {
                                disconnectAllObservers(true);
                            } else if (window.__udmTabActive !== false) {
                                attachObs();
                                try { if (window.__udmSetDomGuardActive) window.__udmSetDomGuardActive(true); } catch (dge) {}
                                try { if (window.__udmSetVideoObsActive) window.__udmSetVideoObsActive(true); } catch (voe) {}
                                try {
                                    if (window.__udmFindActive && window.__udmFindObs && (document.body || document.documentElement)) {
                                        window.__udmFindObs.observe(document.body || document.documentElement, { childList: true, subtree: true, characterData: true });
                                    }
                                } catch (foe) {}
                                sweepAdSpaces();
                            }
                        });
                    }
                } catch (e) {}
            })();
        """

    const val ANTI_ADBLOCK_DETECT_JS = """
            (function() {
                try {
                    var curUrl = String(window.location.href || '');
                    if (!curUrl || !/^https?:/i.test(curUrl)) return;
                    if (window.__udmAntiAdblockReportedUrl === curUrl) return;
                    var excludeRe = /(cookie|gdpr|privacy preference|manage cookies|accept all|reject all|verify your age|are you 18|are you 21|sign in|log in|create account|two-factor|2fa|captcha|verify you are human)/i;
                    var detectRe = /(ad\s*blocker\s*(detected|enabled|on)|disable\s*(your\s*)?ad\s*block(er|ing)?|turn\s*off\s*(your\s*)?ad\s*block(er|ing)?|please\s*whitelist|whitelist\s*(this|our)\s*(site|domain)|using\s*an\s*ad\s*block(er|ing)|ads\s*keep\s*(this|our)\s*site\s*free|we\s*noticed\s*you.?re\s*using\s*an\s*ad)/i;
                    var vw = window.innerWidth || 360;
                    var vh = window.innerHeight || 640;
                    var candidates = document.querySelectorAll('[role="dialog"], [aria-modal="true"], dialog, [class*="adblock"], [id*="adblock"], [class*="anti-ad"], [id*="anti-ad"], div, section, aside');
                    var limit = Math.min(candidates.length, 220);
                    for (var i = 0; i < limit; i++) {
                        var el = candidates[i];
                        if (!el || el === document.body || el === document.documentElement) continue;
                        if (el.querySelector && el.querySelector('video, audio')) continue;
                        var st = getComputedStyle(el);
                        if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.08) continue;
                        var isOverlay = st.position === 'fixed' || st.position === 'sticky' ||
                            el.getAttribute('role') === 'dialog' || el.getAttribute('aria-modal') === 'true' ||
                            el.tagName === 'DIALOG' || /adblock|anti-ad/i.test((el.id || '') + ' ' + (el.className || ''));
                        if (!isOverlay) continue;
                        var rect = el.getBoundingClientRect();
                        if (rect.width < Math.min(200, vw * 0.55) || rect.height < 64) continue;
                        var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                        if (txt.length < 18 || txt.length > 900) continue;
                        if (excludeRe.test(txt)) continue;
                        if (detectRe.test(txt)) {
                            window.__udmAntiAdblockReportedUrl = curUrl;
                            if (window.UDMBridge && window.UDMBridge.onAntiAdblockDetected) {
                                window.UDMBridge.onAntiAdblockDetected(txt.slice(0, 140));
                            }
                            return;
                        }
                    }
                } catch (e) {}
            })();
        """

    fun buildLongPressInspectJs(cssX: Float, cssY: Float): String = """
            (function() {
                try {
                    var x = $cssX;
                    var y = $cssY;
                    var isHttp = function(u) {
                        return !!u && /^https?:\/\//i.test(String(u).trim());
                    };
                    var cleanUrl = function(u) {
                        if (!u) return '';
                        var s = String(u).trim();
                        if (!s || /^javascript:|^about:|^data:|^blob:/i.test(s)) return '';
                        try {
                            var abs = new URL(s, location.href).href;
                            return isHttp(abs) ? abs : '';
                        } catch (e) {
                            return isHttp(s) ? s : '';
                        }
                    };
                    var extractBgUrl = function(el) {
                        try {
                            var bg = getComputedStyle(el).backgroundImage || '';
                            var m = bg.match(/url\(\s*["']?([^"')]+)["']?\s*\)/i);
                            return m && m[1] ? cleanUrl(m[1]) : '';
                        } catch (e) { return ''; }
                    };
                    var stack = (x >= 0 && y >= 0 && document.elementsFromPoint)
                        ? (document.elementsFromPoint(x, y) || [])
                        : (x >= 0 && y >= 0 && document.elementFromPoint ? [document.elementFromPoint(x, y)] : []);
                    var linkUrl = '';
                    var imageUrl = '';
                    var videoUrl = '';
                    var posterUrl = '';
                    var title = '';
                    var hasBlobVideo = false;

                    for (var i = 0; i < stack.length; i++) {
                        var el = stack[i];
                        if (!el || el.nodeType !== 1) continue;
                        if (!title) {
                            var alt = el.getAttribute ? (el.getAttribute('alt') || el.getAttribute('title') || el.getAttribute('aria-label') || '') : '';
                            if (alt && alt.trim()) title = alt.trim().slice(0, 100);
                        }
                        if (!linkUrl) {
                            var anchor = el.tagName === 'A' ? el : (el.closest ? el.closest('a[href]') : null);
                            if (anchor) {
                                var lu = cleanUrl(anchor.href || anchor.getAttribute('href') || '');
                                if (lu) {
                                    linkUrl = lu;
                                    if (!title) {
                                        var atxt = (anchor.textContent || anchor.getAttribute('title') || '').replace(/\s+/g, ' ').trim();
                                        if (atxt) title = atxt.slice(0, 100);
                                    }
                                }
                            }
                        }
                        if (!videoUrl) {
                            var vid = el.tagName === 'VIDEO' ? el : (el.closest ? el.closest('video') : null);
                            if (!vid && el.querySelector) {
                                var r = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                                if (!r || (r.width <= (window.innerWidth || 400) * 0.98 && r.height <= (window.innerHeight || 800) * 0.7)) {
                                    vid = el.querySelector('video');
                                }
                            }
                            if (vid) {
                                var rawV = vid.currentSrc || vid.getAttribute('src') || '';
                                if (/^blob:/i.test(rawV)) hasBlobVideo = true;
                                var cv = cleanUrl(rawV);
                                if (!cv && vid.querySelectorAll) {
                                    var srcs = vid.querySelectorAll('source');
                                    for (var s = 0; s < srcs.length; s++) {
                                        var sv = srcs[s].getAttribute('src') || '';
                                        if (/^blob:/i.test(sv)) hasBlobVideo = true;
                                        cv = cleanUrl(sv);
                                        if (cv) break;
                                    }
                                }
                                if (cv) videoUrl = cv;
                                if (!posterUrl && vid.poster) posterUrl = cleanUrl(vid.poster);
                            }
                        }
                        if (!imageUrl) {
                            if (el.tagName === 'IMG') {
                                imageUrl = cleanUrl(el.currentSrc || el.getAttribute('src') || el.getAttribute('data-src') || '');
                            } else if (el.tagName === 'PICTURE' && el.querySelector) {
                                var picImg = el.querySelector('img');
                                if (picImg) imageUrl = cleanUrl(picImg.currentSrc || picImg.getAttribute('src') || '');
                            } else {
                                var bgUrl = extractBgUrl(el);
                                if (bgUrl) imageUrl = bgUrl;
                            }
                        }
                        if (linkUrl && (imageUrl || videoUrl)) break;
                    }
                    return JSON.stringify({
                        linkUrl: linkUrl,
                        imageUrl: imageUrl,
                        videoUrl: videoUrl,
                        posterUrl: posterUrl,
                        title: title,
                        hasBlobVideo: hasBlobVideo
                    });
                } catch (e) {
                    return JSON.stringify({ linkUrl: '', imageUrl: '', videoUrl: '', posterUrl: '', title: '', hasBlobVideo: false });
                }
            })();
        """.trimIndent()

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
                    if (!document.documentElement || !document.body) return;
                    var existing = document.getElementById('udm-dark-page-css');
                    if (existing) return;
                    var isLightColor = function(c) {
                        if (!c || c === 'rgba(0, 0, 0, 0)' || c === 'transparent') return false;
                        var m = c.match(/\d+/g);
                        if (!m || m.length < 3) return false;
                        var lum = (0.299 * parseInt(m[0], 10)) + (0.587 * parseInt(m[1], 10)) + (0.114 * parseInt(m[2], 10));
                        return lum > 170;
                    };
                    var bg = getComputedStyle(document.body).backgroundColor;
                    var htmlBg = getComputedStyle(document.documentElement).backgroundColor;
                    var bodyTransparent = !bg || bg === 'rgba(0, 0, 0, 0)' || bg === 'transparent';
                    var htmlTransparent = !htmlBg || htmlBg === 'rgba(0, 0, 0, 0)' || htmlBg === 'transparent';
                    if (isLightColor(bg) || (bodyTransparent && (isLightColor(htmlBg) || htmlTransparent))) {
                        var s = document.createElement('style');
                        s.id = 'udm-dark-page-css';
                        s.textContent = 'html { filter: invert(0.92) hue-rotate(180deg); background: #0a0a0a !important; } img, video, picture, canvas, iframe { filter: invert(1) hue-rotate(180deg) !important; }';
                        (document.head || document.documentElement).appendChild(s);
                    }
                } catch (e) {}
            })();
        """

    const val FIND_IN_PAGE_START_JS = """
            (function() {
                try {
                    window.__udmFindActive = true;
                    if (window.__udmFindObs && typeof window.__udmFindObs.disconnect === 'function') {
                        try { window.__udmFindObs.disconnect(); } catch (oldErr) {}
                    }
                    if (window.__udmFindTimer) {
                        clearTimeout(window.__udmFindTimer);
                        window.__udmFindTimer = null;
                    }
                    var obs = new MutationObserver(function(muts) {
                        if (!window.__udmFindActive || document.hidden || window.__udmTabActive === false) return;
                        if (!muts || muts.length === 0) return;
                        if (window.__udmFindTimer) return;
                        window.__udmFindTimer = setTimeout(function() {
                            window.__udmFindTimer = null;
                            if (!window.__udmFindActive || document.hidden || window.__udmTabActive === false) return;
                            try {
                                if (window.UDMBridge && window.UDMBridge.onFindDomChanged) {
                                    window.UDMBridge.onFindDomChanged();
                                }
                            } catch (cbErr) {}
                        }, 450);
                    });
                    window.__udmFindObs = obs;
                    var root = document.body || document.documentElement;
                    if (root && !document.hidden && window.__udmTabActive !== false) {
                        obs.observe(root, { childList: true, subtree: true, characterData: true });
                    }
                } catch (e) {}
            })();
        """

    const val FIND_IN_PAGE_STOP_JS = """
            (function() {
                try {
                    window.__udmFindActive = false;
                    if (window.__udmFindTimer) {
                        clearTimeout(window.__udmFindTimer);
                        window.__udmFindTimer = null;
                    }
                    if (window.__udmFindObs && typeof window.__udmFindObs.disconnect === 'function') {
                        window.__udmFindObs.disconnect();
                    }
                    window.__udmFindObs = null;
                } catch (e) {}
            })();
        """
}
