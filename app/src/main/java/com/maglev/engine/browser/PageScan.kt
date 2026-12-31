package com.maglev.engine.browser

import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject

/**
 * One thing the injected page script found. [type] is `video`, `audio`, `image`, `meta-image`, `meta-video` or `link`.
 * [name] is the row's own name when the page gave one (an embed's title), else null. [mime] is the playlist type the
 * page's own settings name for an address with no ending of its own.
 */
data class ScanEntry(val url: String, val type: String, val width: Int, val height: Int, val name: String? = null, val embedUrl: String? = null, val slot: Int = 0, val playerTitle: String? = null, val mime: String? = null)

/** What one report from the page holds. */
data class ScanReport(val entries: List<ScanEntry>, val eme: Boolean, val blob: Boolean, val userAgent: String? = null, val locked: Boolean = false)

// Use the same title rules before either scanner gives an item its first usable name.
private const val PLAYER_TITLE_JS = """
  // Compare with the document that owns the player, including when it lives in an iframe.
  var titleHost = '';
  try { titleHost = new URL(document.URL || document.baseURI).hostname.toLowerCase().replace(/^www\./, ''); } catch (e) {}
  var titleSite = titleHost.split('.').slice(0, -1).join('.');
  var titleText = /[a-z0-9\u00c0-\u1fff\u3040-\ud7ff]/i;
  try { titleText = new RegExp('[\\p{L}\\p{N}]', 'u'); } catch (e) {}
  function playerTitle(pt){
    pt = typeof pt === 'string' ? pt.slice(0, 120)
      .replace(/[\u200b-\u200f\u202a-\u202e\u2060-\u2064\u2066-\u2069\ufeff]/g, '')
      .replace(/\s+/g, ' ').replace(/^[ .]+|[ .]+${'$'}/g, '') : '';
    // A player often mounts with a control label before it learns the episode name.
    var label = pt.toLowerCase().replace(/^www\./, '');
    if (pt && (label === titleHost || label === titleSite || !titleText.test(pt) || /^(?:[a-z0-9-]+\.)+(?:[a-z0-9-]+[/:?#]|[a-z]{2,}${'$'})/i.test(pt)
        || /^(?:play(?: video| audio)?|(?:video|audio|media)(?: player)?|player|home|downloads?|untitled|loading|redirecting)[\s.!…]*${'$'}/i.test(pt)
        || /^(?:https?:|about:|blob:|data:|file:|just a moment|attention required|checking your browser|one moment|please wait)/i.test(pt)
        || /\.(?:m3u8|mpd)(?:[?#]|${'$'})/i.test(pt))) pt = '';
    return pt;
  }
"""

/**
 * The page scan: the script we inject and the parser for what it sends back.
 * Everything the page sends is untrusted: [parse] checks the nonce, the size and every field.
 */
object PageScan {
    /** The only name the page sees. The bridge has one method. */
    const val BRIDGE_NAME = "MaglevScan"
    const val MAX_REPORT_CHARS = 256 * 1024
    const val MAX_ENTRIES = 300
    const val MAX_URL_CHARS = 2048
    const val MAX_UA_CHARS = 512
    private val types = setOf("video", "audio", "image", "meta-image", "meta-video", "link", "pdf", "more-image")
    const val PDF_MIME = "application/pdf"
    /** What a file is when only its type, not its address, says that it is a PDF. */
    internal val PDF = Classified("document", "pdf", null, false)

    /**
     * Installs the scan: finds media, large images, og tags and file links; reads what the page says about its own
     * video (structured data, player meta tags, lazy media attributes, media addresses in inline scripts and in a
     * player's data- settings, known video embeds); reports on DOM changes at most once a second; wraps
     * `navigator.requestMediaKeySystemAccess` to report DRM once. Placeholder `%NONCE%` is replaced per page load.
     * Running it again with the same nonce only triggers a rescan. Injected into the main frame only
     * (`evaluateJavascript` runs there); [FrameScan] runs the same sources in every other frame.
     */
    private fun mainScript(nonce: String): String = """
(function(){
  var B = window.MaglevScan, N = "$nonce", address = document.URL;
  if (!B) return;
  if (window.__maglevN === N) { if (window.__maglevScanNow) window.__maglevScanNow(false); return; }
  window.__maglevN = N;
  var emeSent = false, lockSent = false;
  // Many players ask which protection the phone has before they load anything, so only lock() warrants a warning.
  function eme(){ if (emeSent) return; emeSent = true; post({ items: [], eme: true }); }
  // Protected media really plays here: the browser met encrypted data, or a player holds keys.
  function lock(){ if (lockSent) return; lockSent = emeSent = true; post({ items: [], eme: true, locked: true }); }
  // The UA this page was served to, reported once per page load. Frames of the page share it.
  setTimeout(function(){ try { post({ items: [], ua: navigator.userAgent }); } catch (e) {} }, 0);
${sources(max = 500, scanExtra = "      if (m.mediaKeys) lock();", after = "    var blob = blobSeen && !blobSent;\n    if (blob) blobSent = true;\n    if (list.length || blob) post({ items: list, blob: blob });")}
  try {
    var nav = navigator, orig = nav.requestMediaKeySystemAccess;
    if (orig && !orig.__mg) {
      var w = function(){ eme(); return orig.apply(this, arguments); };
      w.__mg = 1;
      nav.requestMediaKeySystemAccess = w;
    }
  } catch (e) {}
  try { document.addEventListener('encrypted', lock, true); } catch (e) {}
  window.__maglevScanNow = function(reset){ if (reset) { sent = {}; titled = {}; typed = {}; count = 0; budget = 200000; look = 2000000; scriptsSeen = new WeakMap(); longText = new WeakMap(); } if (timer) { clearTimeout(timer); timer = 0; } scan(); };
  scan();
})();
"""

    /**
     * The scan both scripts run: every source, the per-script cap and the DOM-change triggers. [post] sends one
     * report; [scanExtra] runs inside the media loop (the main frame's DRM note); [after] is what a finished scan
     * does with its list. Shared so the main-frame scan and the every-frame scan can't drift apart.
     */
    internal fun sources(max: Int, scanExtra: String, after: String, frame: Boolean = false, post: String = "function post(o){ try { o.n = N; o.documentUrl = address; B.report(JSON.stringify(o)); } catch (e) {} }"): String {
        // A frame too small to show a player is a tracker: it reports nothing while it is that small (a resize is a
        // rescan), where the main frame always has a real window.
        return """
  var sent = {}, known = {}, revisit = false, count = 0, MAX = $max, timer = 0, last = 0, blobSeen = false, blobSent = false;
  // Where players keep their settings. At most 60 elements are read, and an element inside a link is a preview.
  var DATA = ['data-setup', 'data-config', 'data-player', 'data-stream', 'data-sources', 'data-video', 'data-video-url', 'data-video-src', 'data-file', 'data-hls', 'data-mp4'];
  // How far a page's long scripts are searched for an address, over all of them, and what was found in each.
  var look = 2000000, longText = new WeakMap();
  // Script text rarely changes: one WeakMap keeps a rescan from regexing the same bundles every second.
  var titled = {}, typed = {}, live = {}, forceReport = false, scriptKeys = new WeakMap(), collecting = null;
  var scriptsSeen = new WeakMap(), budget = 200000;
  // Set while a search result inside a web component is read. [eyes] watches the page, [eyed] says for which components.
  var inside = false, eyes = null, eyed = new WeakSet(), roots = [];
  var WATCH = { childList: true, subtree: true, attributes: true, attributeFilter: ['src', 'href', 'srcset', 'data-src', 'data-video-src', 'content', 'title', 'hidden', 'data-maglev-hid', 'data-lazy-src'].concat(DATA) };
  var FILE = /\.(pdf|epub|mobi|djvu|docx?|xlsx?|pptx?|od[tsp]|txt|rtf|csv|md|zip|rar|7z|tar|gz|bz2|xz|iso|apk|exe|msi|dmg|bat|cmd|scr|torrent|srt|vtt|ass|mp4|m4v|webm|mkv|mov|avi|mp3|m4a|aac|flac|ogg|opus|wav|m3u8|mpd)([?#]|${'$'})/i;
  $post
  function abs(u){ try { return new URL(u, document.baseURI).href; } catch (e) { return ''; } }
  function mediaKey(t, u){ return (t === 'meta-video' ? 'video' : t) + ' ' + u; }
  $PLAYER_TITLE_JS
  function push(list, u, t, w, h, nm, embed, pt, mime){
    if (!u || typeof u !== 'string') return;
    if (/^blob:/i.test(u)) { if (!inside && (t === 'video' || t === 'audio')) blobSeen = true; return; }
    if (/^data:/i.test(u)) return;
    // A frame declares media only: its images and file links are the page's own scan's to read.
    if ($frame && t !== 'video' && t !== 'audio' && t !== 'meta-video') return;
    u = abs(u);
    if (u.length > 2048 || !/^https?:/i.test(u)) return;
    var k = mediaKey(t, u);
    // Cache only admitted keys. Reuse them while the same script still declares them.
    if ($frame && collecting && (known[k] || count < MAX)) collecting[k] = true;
    pt = playerTitle(pt);
    // A title or a playlist type may arrive after src. Send each once, without consuming another URL slot.
    if (sent[k]) {
      if ($frame) live[k] = sent[k];
      if ((!pt || titled[k]) && (!mime || typed[k])) return;
    }
    // Frame retries may repeat a known item but never create a second allowance.
    if (!sent[k] && (!$frame || !known[k])) {
      if (count >= MAX) return;
      if ($frame) known[k] = count + 1;
      count++;
    }
    if (pt) titled[k] = true;
    if (mime) typed[k] = true;
    sent[k] = $frame ? (live[k] = known[k]) : 1;
    // Stay below both native report limits, even with long addresses and player titles.
    if (list.length >= 50) post({ items: list.splice(0) });
    list.push({ u: u, slot: known[k], embed: embed, pt: pt || undefined, m: mime, t: t, w: w | 0, h: h | 0, nm: typeof nm === 'string' ? nm.slice(0, 120) : '' });
  }
  function best(s){
    var out = '', bw = 0;
    String(s || '').split(',').forEach(function(p){
      var a = p.trim().split(/\s+/); if (!a[0]) return;
      var v = parseFloat(a[1] || '1') || 1;
      if (v >= bw) { bw = v; out = a[0]; }
    });
    return out;
  }
  function asText(v){ return typeof v === 'string' ? v : (v && typeof v.url === 'string' ? v.url : ''); }
  // A VideoObject in JSON-LD, wherever it sits in the graph: contentUrl is the file, embedUrl the player.
  function structured(o, list, depth){
    if (!o || typeof o !== 'object' || depth > 8) return;
    if (Object.prototype.toString.call(o) === '[object Array]') { for (var i = 0; i < o.length; i++) structured(o[i], list, depth + 1); return; }
    var t = o['@type'];
    if (t === 'VideoObject' || (Object.prototype.toString.call(t) === '[object Array]' && t.indexOf('VideoObject') >= 0)) {
      push(list, asText(o.contentUrl), 'video', 0, 0, null, undefined, o.name);
      var e = embedPage(asText(o.embedUrl));
      if (e) push(list, e, 'video', 0, 0, o.name, abs(asText(o.embedUrl)));
    }
    for (var k in o) if (k !== '@context') structured(o[k], list, depth + 1);
  }
  // A known video embed's player address as the video's own page, so the row reads it like any video link.
  function embedPage(u){
    if (!u) return '';
    u = abs(u);
    if (u.length > 2048) return '';
    var m;
    // videoseries and live_stream are 11 characters too, but they are lists and channels, not one video.
    if ((m = /^https?:\/\/(?:www\.|m\.)?youtube(?:-nocookie)?\.com\/embed\/([A-Za-z0-9_-]{11})(?:[/?#]|${'$'})/i.exec(u)) && m[1] !== 'videoseries' && m[1] !== 'live_stream') return 'https://www.youtube.com/watch?v=' + m[1];
    if ((m = /^https?:\/\/(?:www\.)?dailymotion\.com\/embed\/video\/([A-Za-z0-9]+)(?:[/?#_]|${'$'})/i.exec(u)) ||
        (m = /^https?:\/\/geo\.dailymotion\.com\/player(?:\/[^/?#]+)?\.html\?(?:[^#]*&)?video=([A-Za-z0-9]+)(?:[&#]|${'$'})/i.exec(u))) return 'https://www.dailymotion.com/video/' + m[1];
    if ((m = /^https?:\/\/player\.vimeo\.com\/video\/([0-9]+)(?:[/?#]|${'$'})/i.exec(u))) return 'https://vimeo.com/' + m[1];
    return '';
  }
  // Page data often escapes an address: a slash as \/ or by its character code, a quote as \" inside quoted JSON.
  function plain(s){
    // The optional part makes every run of backslashes match once, so a long run is not tried again from each of its own.
    return s.replace(/\\+(?:(?:u00|x)([2-7][0-9a-f])|(["'\/]))?/gi, function(all, code, c){
      return c || (!code ? all : /5c/i.test(code) ? '' : String.fromCharCode(parseInt(code, 16)));
    });
  }
  // Some pages keep an address in base64 until play. It is one when the text decodes to a whole address of a video or
  // playlist: a page or a picture in base64 is of no use here. Quoted, so [addresses] reads it like any other.
  function decoded(s){
    var out = '', found = 0, tries = 0, at = -1, m, u;
    while (found < 10 && tries++ < 200 && (at = s.indexOf('aHR0c', at + 1)) >= 0) {
      // Inside another address it is that one's business: a picture service names its picture this way.
      if (at && !/["'`=(\s]/.test(s.charAt(at - 1))) continue;
      m = /^([\w+\/-]{16,2800})=*(?:["'`)\s]|$)/.exec(plain(s.slice(at, at + 3000)));
      if (!m) continue;
      try { u = atob(m[1].replace(/-/g, '+').replace(/_/g, '/')); } catch (e) { continue; }
      if (!/^https?:\/\/[^"'\s<>{}\\\x00-\x1f\x7f-\xff]+$/i.test(u) || !/\.(?:m3u8|mpd|mp4|webm)(?:[?#]|$)/i.test(u)) continue;
      out += '\n\0\n"' + u + '"';
      found++;
    }
    return out;
  }
  // A long script is mostly not about the video. Keep the text around each media address or playlist type, so it
  // costs the text budget no more than a short script does.
  function around(s){
    var out = '', end = 0, m, from, to, edge = /["'\s<>]/;
    var re = /\.(?:m3u8|mpd|mp4|webm)\b|\btype\\*["']?\s*:\s*\\*["'](?:hls|dash|application.{1,16}(?:mpegurl|apple\.mpegurl|dash.{1,6}xml))\\*["']/gi;
    while (out.length < 20000 && (m = re.exec(s))) {
      if (m.index < end) continue;
      from = Math.max(end, m.index - 600);
      to = Math.min(s.length, m.index + 600);
      // A signed address can be longer than that. Stop on a character no address holds.
      while (from > end && from > m.index - 2100 && !edge.test(s.charAt(from))) from--;
      while (to < s.length && to < m.index + 2100 && !edge.test(s.charAt(to))) to++;
      to = Math.min(s.length, to + 1);
      // The separator tells addresses() where a piece starts, so two far apart pieces never read as one entry.
      out += (from > end ? '\n\0\n' : '') + s.slice(from, to);
      end = to;
    }
    return out;
  }
  // The text of a script worth reading: all of a short one, the parts about media of a long one.
  function relevant(el, txt){
    var saved = longText.get(el);
    // Once the search limit is used up, a long script is read like any other: its start, out of the text budget.
    if (txt.length <= 20000 || ((!saved || saved.raw !== txt) && look <= 0)) return txt;
    if (!saved || saved.raw !== txt) {
      var part = txt.slice(0, Math.max(20000, look));
      look -= part.length;
      saved = { raw: txt, near: (decoded(part) + '\n\0\n' + around(part)).replace(/^\s*\0\s*|\s*\0\s*${'$'}/g, '') };
      longText.set(el, saved);
    }
    return saved.near;
  }
  // Media addresses in text that is not markup: an inline script or a player's settings.
  function addresses(list, txt){
    var re, hit, guard = 0, open = [entry(null)], o, t;
    function entry(up){ return { key: {}, up: up, inside: 0, kids: [] }; }
    // An address that names a file is that file whatever the entry says. The next pass reads the media ones.
    function add(u, type){
      if (!u || guard >= 20 || !/^(?:https?:)?\/[^"'\s<>{}]{1,2048}${'$'}/i.test(u) ||
        /\.(?:m3u8|mpd|mp4|m4v|webm|mkv|mov|avi|ts|mp3|m4a|aac|flac|ogg|opus|wav|jpe?g|png|gif|webp|avif|svg|vtt|srt|html?|pdf|zip)${'$'}/i.test(u.split(/[?#]/, 1)[0])) return;
      guard++;
      push(list, u, 'video', 0, 0, null, undefined, undefined, /dash/i.test(type) ? 'application/dash+xml' : 'application/vnd.apple.mpegurl');
    }
    txt = plain(txt);
    txt += decoded(txt);
    // An address with no ending counts only when its own entry says it is a playlist, or the player whose source or
    // sources hold that entry does. One pass over the braces and the quoted values: a brace inside a value is text
    // unless the value is JSON. Comments are skipped in short pieces, so text that only looks like one costs little.
    re = /[{}\]\0]|\/\/[^\n"'\0]{0,300}|\/\*[^\0]{0,500}?\*\/|([\w-]{1,64})["']?\s*:\s*(?:"(?![{[])([^"]*)"|'(?![{[])([^']*)')|\bsources?["']?\s*:\s*["']?(?:\[|(?={))/gi;
    while (guard < 20 && (hit = re.exec(txt))) {
      o = open[open.length - 1];
      t = hit[0].charAt(0);
      if (hit[1]) o.key[hit[1].toLowerCase()] = hit[2] || hit[3];
      else if (t === '/') {
        // After any other character it is part of an address or a pattern.
        if (hit.index && !/[\s;,(){}[\]]/.test(txt.charAt(hit.index - 1))) re.lastIndex = hit.index + 2;
      }
      else if (t === '\0') open = [entry(null)];
      else if (t === ']') o.inside = 0;
      else if (t === '{') { open.push(entry(o.inside ? o : null)); if (o.inside === 1) o.inside = 0; }
      else if (t !== '}') o.inside = /\[${'$'}/.test(hit[0]) ? 2 : 1;
      else {
        open.pop();
        // A piece of a long script can start inside an entry.
        if (!open.length) open.push(entry(null));
        t = o.key.type || '';
        if (/^(?:hls|dash|application\/(?:x-mpegurl|vnd\.apple\.mpegurl|dash\+xml))${'$'}/i.test(t)) {
          // A url beside a file or src is usually the video's page.
          add(o.key.file || o.key.src || (o.kids.length ? '' : o.key.url), t);
          for (hit = 0; hit < o.kids.length; hit++) add(o.kids[hit], t);
        } else if (!t && o.up && /^(?:https?:)?\//i.test(t = o.key.file || o.key.src || '')) {
          // Not a url: a source can also name who published the video.
          o.up.kids.push(t);
        }
      }
    }
    // A quoted address is an address; a bare "video.mp4" in code is not, and neither is a template with {braces}.
    re = /["']([^"'\s<>{}]{1,2048}?\.(?:m3u8|mpd|mp4|webm)(?:[?#][^"'\s<>{}]*)?)["']/gi;
    guard = 0;
    while ((hit = re.exec(txt)) && guard++ < 20) if (hit[1].indexOf('/') >= 0) push(list, hit[1], 'video');
  }
  // A poster can keep a real video at zero size until Play. Only measure likely ads.
  function hiddenAd(el, path){
    var label = (el.getAttribute('id') || '') + ' ' + (el.getAttribute('class') || '');
    return (/\b(ads?|advertisement|preroll|beacon|pixel)\b/i.test(label) || /(?:^|\/)(?:ads?|advertisement|preroll|beacon|pixel)(?:[./]|${'$'})/i.test(path)) &&
      (el.hidden || el.offsetWidth < 2 || el.offsetHeight < 2);
  }
  // Whether an element that only describes a player may add to the list. A blocked or hidden one says nothing, and one
  // inside a link previews another page.
  function describes(el){
    return el.getAttribute('data-maglev-hid') === null && !hiddenAd(el, '') && !(el.closest && el.closest('a[href],[data-maglev-hid]'));
  }
  // An open web component keeps its player out of the document's own searches, and no search finds the component. So the
  // first 4,000 elements of the page are asked one by one, for at most 20 components, those inside a component included.
  // One that is blocked, or sits in a link and so previews another page, is left alone.
  function components(){
    var out = [], from = [document], left = 4000, i, j, els, r;
    for (i = 0; i < from.length; i++) {
      els = i ? from[i].querySelectorAll('*') : document.getElementsByTagName ? document.getElementsByTagName('*') : [];
      for (j = 0; left > 0 && out.length < 20 && els[j]; j++) {
        left--;
        // In the page's own world a page can put anything under this name.
        try { r = els[j].shadowRoot; if (!r || r.nodeType !== 11 || !describes(els[j])) continue; } catch (e) { continue; }
        out.push(r);
        from.push(r);
        if (eyes && !eyed.has(r)) { eyed.add(r); eyes.observe(r, WATCH); }
      }
    }
    return out;
  }
  // What the document and its open components hold for [sel], the document's own first: [read] gets each one.
  function each(sel, max, read){
    var n = 0, i, j, els;
    for (i = -1; i < roots.length; i++) {
      els = (i < 0 ? document : roots[i]).querySelectorAll(sel);
      inside = i >= 0;
      // A clip inside a link previews what the link opens.
      for (j = 0; j < els.length && n < max; j++, n++) if (!inside || !els[j].closest || !els[j].closest('a[href]')) read(els[j]);
    }
    inside = false;
  }
  // A card that links to another page of this site previews that page. A player may link to its maker or to help, and
  // the fallback text inside a video element is never shown.
  function previews(el){
    var here = /^https?:\/\/(?:www\.)?([^/?#]+)([^#]*)/i.exec(abs(document.baseURI)), els, i, to;
    if (!here || /^(?:VIDEO|AUDIO)${'$'}/i.test(el.tagName) || !el.querySelectorAll) return false;
    els = el.querySelectorAll('a[href]');
    for (i = 0; i < els.length && i < 20; i++) {
      to = /^https?:\/\/(?:www\.)?([^/?#]+)([^#]*)/i.exec(abs(els[i].getAttribute('href')));
      if (to && to[1] === here[1] && to[2] !== here[2]) return true;
    }
    return false;
  }
  function settings(el){
    var out = '', i, v;
    if (!describes(el) || previews(el)) return out;
    for (i = 0; i < DATA.length; i++) if ((v = el.getAttribute(DATA[i]))) out += '"' + v.trim() + '"\n';
    return out;
  }
  function declared(list, el, url, type){
    if (!url) return;
    var player = el.tagName === 'SOURCE' ? el.parentElement : el;
    if (player && player.tagName === 'VIDEO') {
      if (player.getAttribute('data-maglev-hid') !== null || hiddenAd(player, abs(url).split(/[?#]/, 1)[0])) return;
    }
    var title = player && (player.tagName === 'VIDEO' || player.tagName === 'AUDIO') ? player.getAttribute('title') : '';
    push(list, url, type, 0, 0, null, undefined, title);
  }
  // Only the last batch reconciles the frame. A removal without new URLs needs a report too.
  function finishFrame(list){
    var removed = Object.keys(sent).some(function(k){ return !live[k]; });
    sent = live;
    if (forceReport || removed || list.length) post({ items: list, live: Object.keys(live).map(function(k){ return live[k]; }) });
    forceReport = false;
  }
  function scan(){
    last = Date.now(); timer = 0;
    if ($frame) {
      if (!owner) return;
      live = {};
      if (window.innerWidth < 2 || window.innerHeight < 2) { finishFrame([]); return; }
    }
    var list = [], i, els, m, t, txt, scripts;
    roots = components();
    each('video,audio', Infinity, function(m){
      var t = m.tagName.toLowerCase(), ss, j;
$scanExtra
      declared(list, m, m.currentSrc, t); declared(list, m, m.getAttribute('src'), t);
      ss = m.querySelectorAll('source');
      for (j = 0; j < ss.length; j++) declared(list, ss[j], ss[j].getAttribute('src'), t);
    });
    els = document.querySelectorAll('meta[property="og:video"],meta[property="og:video:url"],meta[property="og:video:secure_url"]');
    for (i = 0; i < els.length; i++) push(list, els[i].getAttribute('content'), 'meta-video');
    els = document.querySelectorAll('meta[name="twitter:player:stream"]');
    for (i = 0; i < els.length; i++) push(list, els[i].getAttribute('content'), 'meta-video');
    // Lazy players keep the real address in a data attribute until they start.
    each('video[data-src],audio[data-src],source[data-src],video[data-video-src],source[data-video-src]', 100, function(m){
      declared(list, m, m.getAttribute('data-src'), m.tagName.toLowerCase() === 'audio' ? 'audio' : 'video');
      declared(list, m, m.getAttribute('data-video-src'), 'video');
    });
    // Structured data, inline scripts and player settings share one text budget per document, in that order.
    els = Array.prototype.slice.call(document.querySelectorAll('script'));
    scripts = els.length;
    each('[' + DATA.join('],[') + ']', 60, function(m){ els.push(m); });
    for (i = 0; i < els.length && ($frame || budget > 0 || revisit); i++) {
      if (i < scripts && els[i].getAttribute('src')) continue;
      txt = i < scripts ? els[i].textContent || '' : settings(els[i]);
      if (!txt) continue;
      var ld = i < scripts && (els[i].getAttribute('type') || '').trim().toLowerCase() === 'application/ld+json';
      // Revisit a matching script even when its first pass used the last of the budget.
      var prior = scriptsSeen.get(els[i]);
      if (!ld && !(txt = relevant(els[i], txt))) continue;
      if (!ld) txt = txt.slice(0, Math.min(20000, Math.max(budget, prior ? prior.length : 0)));
      if (prior === txt) {
        if (!revisit) {
          if (!$frame) continue;
          var keys = Object.keys(scriptKeys.get(els[i]) || {});
          if (keys.every(function(k){ return sent[k]; })) {
            keys.forEach(function(k){ live[k] = sent[k]; });
            continue;
          }
        }
      } else {
        if (!budget || (ld && txt.length > budget)) continue;
        if (!ld) txt = txt.slice(0, budget);
        scriptsSeen.set(els[i], txt);
        budget -= txt.length;
      }
      if ($frame) collecting = {};
      if (ld) {
        try { structured(JSON.parse(txt), list, 0); } catch (e) {}
      } else {
        addresses(list, txt);
      }
      if ($frame) { scriptKeys.set(els[i], collecting); collecting = null; }
    }
    revisit = false;
    each('iframe[src],embed[src]', 50, function(m){
      if (m.getAttribute('data-maglev-hid') !== null || m.offsetWidth < 2 || m.offsetHeight < 2) return;
      var page = embedPage(m.getAttribute('src'));
      if (page) push(list, page, 'video', 0, 0, m.getAttribute('title'), abs(m.getAttribute('src')));
    });
    // Some pages load the player only after a tap or a scroll and keep its address until then. It can have no size yet.
    els = document.querySelectorAll('iframe[data-src],iframe[data-lazy-src],div[data-src]');
    for (i = 0; i < els.length && i < 50; i++) {
      t = els[i].getAttribute('data-src') || els[i].getAttribute('data-lazy-src');
      m = embedPage(t);
      if (m && !els[i].hidden && describes(els[i])) push(list, m, 'video', 0, 0, els[i].getAttribute('title'), abs(t));
    }
    // Discover declared videos before a gallery or a long file list can exhaust the allowance.
    if (!$frame) {
      els = document.images;
      for (i = 0; i < els.length && i < 1000; i++) {
        m = els[i];
        if (m.naturalWidth >= 200 && m.naturalHeight >= 200) push(list, best(m.srcset) || m.currentSrc || m.src, 'image', m.naturalWidth, m.naturalHeight);
      }
      els = document.querySelectorAll('meta[property="og:image"],meta[property="og:image:url"],meta[property="og:image:secure_url"]');
      for (i = 0; i < els.length; i++) push(list, els[i].getAttribute('content'), 'meta-image');
      els = document.querySelectorAll('a[href]');
      for (i = 0; i < els.length && i < 3000; i++) {
        var href = els[i].getAttribute('href');
        if (href && FILE.test(href)) push(list, href, 'link');
      }
      // WebView has no PDF viewer, so an embedded PDF is never asked for: only the page's own word tells it is there.
      els = document.querySelectorAll('embed[type="application/pdf" i],object[type="application/pdf" i],a[type="application/pdf" i]');
      for (i = 0; i < els.length && i < 50; i++) push(list, els[i].getAttribute('src') || els[i].getAttribute('data') || els[i].getAttribute('href'), 'pdf');
      // "Show all images": the pictures left out above as too small, and what the page paints as a background. They come
      // last and take no place in the page's own allowance, so a page full of icons can't push out a file.
      if (window.__maglevAllImages) {
        var more = 0, once = {};
        var extra = function(u, w, h){
          var had = count, k = mediaKey('more-image', abs(u));
          // A page repeats one icon hundreds of times. It takes one place.
          if (!u || once[k] || more >= 200 || sent[mediaKey('image', abs(u))] || sent[mediaKey('meta-image', abs(u))]) return;
          once[k] = true;
          push(list, u, 'more-image', w, h);
          if (sent[k]) more++;
          count = had;
        };
        els = document.images;
        for (i = 0; i < els.length && i < 1000; i++) {
          m = els[i];
          if (m.naturalWidth > 1 && m.naturalHeight > 1 && (m.naturalWidth < 200 || m.naturalHeight < 200)) extra(best(m.srcset) || m.currentSrc || m.src, m.naturalWidth, m.naturalHeight);
        }
        // Looking at every element costs time on each change of the page, so a hidden tab waits until it is shown.
        els = document.hidden ? [] : document.querySelectorAll('body,body *');
        for (i = 0; i < els.length && i < 2000 && more < 200; i++) {
          var bg = getComputedStyle(els[i]).backgroundImage, address = /url\((["']?)(.*?)\1\)/g, hit;
          if (bg && bg !== 'none') while ((hit = address.exec(bg))) extra(hit[2]);
        }
      }
    }
    if ($frame) finishFrame(list);
    else {
$after
    }
  }
  function schedule(){
    if (timer) return;
    timer = setTimeout(scan, Math.max(0, 1000 - (Date.now() - last)));
  }
  function watch(){
    try {
      if (document.documentElement) { eyes = new MutationObserver(schedule); eyes.observe(document.documentElement, WATCH); }
    } catch (e) {}
  }
  try {
    document.addEventListener('loadedmetadata', schedule, true);
    window.addEventListener('load', schedule);
    window.addEventListener('resize', schedule);
    document.addEventListener('visibilitychange', function(){ if (window.__maglevAllImages && !document.hidden) schedule(); });
    // At document start the root may not exist yet: watch from the moment it does.
    if (document.documentElement) watch();
    else document.addEventListener('DOMContentLoaded', function(){ watch(); schedule(); });
  } catch (e) {}
"""
    }
    /** [allImages] is "Show all images": small pictures and backgrounds are reported too. Every scan of the page reads it. */
    fun scanScript(nonce: String, allImages: Boolean = false): String = "window.__maglevAllImages = $allImages;" + mainScript(nonce)

    /** Runs the scan again and resends everything (new items only reach JS; the tracker dedupes). */
    const val RESCAN_JS = "if (window.__maglevScanNow) window.__maglevScanNow(true);"

    private fun clamp(n: Int): Int = if (n < 0) 0 else if (n > 100_000) 100_000 else n

    /** Validates one report. Null when it is too big, not JSON, has a wrong nonce or holds nothing usable. */
    fun parse(json: String?, nonce: String, expectedUrl: String?): ScanReport? {
        if (json == null || json.length > MAX_REPORT_CHARS || nonce.isEmpty()) return null
        val o = try { JSONObject(json) } catch (_: Exception) { return null }
        if (o.optString("n", "") != nonce) return null
        val address = o.opt("documentUrl") as? String ?: return null
        if (expectedUrl.isNullOrEmpty() || address.substringBefore('#') != expectedUrl.substringBefore('#')) return null
        val ua = o.optString("ua", "").trim().takeIf { it.isNotEmpty() && it.length <= MAX_UA_CHARS }
        return ScanReport(entriesOf(o), o.optBoolean("eme", false), o.optBoolean("blob", false), ua, o.optBoolean("locked", false))
    }

    /** The items of one report object, each field checked and capped. Shared by the main-frame and frame reports. */
    internal fun entriesOf(o: JSONObject): List<ScanEntry> {
        val out = ArrayList<ScanEntry>()
        val arr = o.optJSONArray("items") ?: return out
        var i = 0
        while (i < arr.length() && out.size < MAX_ENTRIES) {
            val e = arr.optJSONObject(i++) ?: continue
            val url = e.optString("u", "")
            val type = e.optString("t", "")
            if (url.isEmpty() || url.length > MAX_URL_CHARS || type !in types) continue
            if (FoundClassifier.normalize(url) == null) continue
            // The row's own name (an embed's title), cleaned like every other text the tray shows.
            val name = (e.opt("nm") as? String)?.trim()?.replace(Regex("\\s+"), " ")?.take(120)?.takeIf { it.isNotEmpty() }
            val embed = e.opt("embed") as? String
            if (embed != null && (embed.length > MAX_URL_CHARS || FoundClassifier.normalize(embed) == null)) continue
            val title = if (type == "video" || type == "audio") {
                (e.opt("pt") as? String)?.take(120)?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotBlank() }
            } else null
            // The page's word never turns an address that names another file into a playlist. Text is what many servers
            // call a playlist, so it is no other file.
            val mime = (e.opt("m") as? String)?.takeIf {
                type == "video" && FoundClassifier.classifyPage(url).let { c -> c == null || c.ext == "txt" } && FoundClassifier.classifyByMime(url, it) != null
            }
            out.add(ScanEntry(url, type, clamp(e.optInt("w", 0)), clamp(e.optInt("h", 0)), name, embed, e.optInt("slot", 0), title, mime))
        }
        return out
    }

    /** A response type can identify an opaque or text playlist, but cannot override a known file type. */
    internal fun classifyDownload(url: String, mime: String?): Classified? {
        val named = FoundClassifier.classifyPage(url)
        if (named == null || named.ext == "txt") {
            val playlist = FoundClassifier.classifyByMime(url, mime)?.takeIf { it.stream == "hls" }
            if (playlist != null) return playlist
        }
        return named
    }

    /**
     * Turns a scan entry into an item, or null when it doesn't qualify. [referer] is the origin of the frame that
     * declared it: a player inside another site's frame fetches its file with that frame as Referer, not the top page.
     */
    fun toItem(e: ScanEntry, pageUrl: String, pageTitle: String, referer: String? = null): FoundItem? {
        val c = when (e.type) {
            "video", "meta-video" -> FoundClassifier.classifyByMime(e.url, e.mime) ?: FoundClassifier.classifyPage(e.url, "video")
            "audio" -> FoundClassifier.classifyPage(e.url, "audio")
            "image" -> if (e.width >= 200 && e.height >= 200) FoundClassifier.classifyPage(e.url, "image") else null
            "meta-image" -> FoundClassifier.classifyPage(e.url, "image")
            "more-image" -> FoundClassifier.classifyPage(e.url, "image")
            "pdf" -> FoundClassifier.classifyPage(e.url) ?: PDF
            else -> FoundClassifier.classifyPage(e.url, null)
        } ?: return null
        return FoundClassifier.item(
            e.url, c, if (e.type == "more-image") "page-more" else "page", pageUrl, pageTitle, mime = e.mime ?: PDF_MIME.takeIf { e.type == "pdf" && c.ext == "pdf" },
            width = e.width.takeIf { it > 0 }, height = e.height.takeIf { it > 0 },
            referer = referer, name = e.name, playerTitle = e.playerTitle,
        )
    }
}

/**
 * One message from [StreamSniff.SCRIPT]: a playlist the frame fetched ([url], [mime]), a `blob:` video ([blob]), an
 * address the page lists as loaded by a video or audio element ([url], [media] says which), a PDF it fetched ([media] is
 * "pdf"), what the frame's players play now ([playing]), the playlists that the one at [url] names ([names]), or a whole
 * file a script loaded for a player ([url], [mime], and in [whole] its size, 0 when nobody said or its bytes don't
 * agree), or that a look found a piece of a stream ([piece]), or with [locked] that the frame plays something protected.
 */
data class SniffMessage(
    val url: String?,
    val mime: String?,
    val blob: Boolean,
    val media: String? = null,
    val playing: Playing? = null,
    val names: Set<String>? = null,
    val whole: Long? = null,
    val piece: Boolean = false,
    val locked: Boolean = false,
)

/**
 * Finds the playlists a player fetches in any frame, by the type the server answered with. The WebView only shows
 * Maglev the request, never the response, and players on streaming sites hide playlists behind addresses like
 * `/s/deeznuts.txt` or `/uwu/v1.<opaque>`. The page's own Resource Timing entries carry the response type, so this
 * reads them with a `PerformanceObserver` (`buffered`, so a playlist fetched before the script ran still counts).
 * If the type is misleading, a blob player can trigger bounded prefix checks after native approval. The same checks tell
 * a whole film or song a script loaded for the player.
 * The same entries name what a video or audio element loaded, wherever the element is. An entry appears only once its
 * load ends: a long file can play for minutes before it is listed, or until the player moves on.
 * The script leaves the player's fetch and XMLHttpRequest functions intact.
 *
 * It runs at document start in every frame. In Maglev's isolated world the page can neither see [WORLD_OBJECT] nor
 * send through it. A WebView without isolated worlds runs the same code in the page's world as [PAGE_SCRIPT]: the
 * script copies the message object into its own closure and deletes the global before any page script runs. It also reports a `<video>` playing from a `blob:` address, which the main-frame page scan
 * cannot see inside a cross-origin player frame.
 */
object StreamSniff {
    /** Keep a prefix check out of the player's own request history. */
    const val INSPECTION_ACCEPT = "application/vnd.apple.mpegurl, application/dash+xml, */*;q=0.1"
    /** The web-message object in the isolated world. */
    const val WORLD_OBJECT = "maglevSniff"
    /** The web-message object in the page's world. Not a name a page would look for; the script removes it at once. */
    const val PAGE_OBJECT = "_mgq7Zk3x9"
    /** Playlists one frame reports at most. A player that refetches with new tokens can't flood the bridge. */
    const val MAX_PER_FRAME = 50
    /** Currently playing direct media URLs one frame reports at most. */
    const val MAX_PLAYING_URLS = 10

    /** Room for the addresses of one playback report, below [MAX_MESSAGE_CHARS]. */
    const val MAX_PLAYING_CHARS = 7 * 1024

    /** A frame reports playback, and the tray hears of it, at most once in this time. */
    const val PLAYING_WAIT_MS = 1000L
    /** Addresses one frame asks about when the WebView can't tell the response type itself. */
    const val MAX_PROBES = 40
    /** Probes in flight at once. The rest wait, so a page that fires many fetches can't open dozens of connections. */
    const val PROBE_CONCURRENCY = 3
    /** A probe that has not answered by then is dropped, so a slow server can't hold a slot or a connection open. */
    const val PROBE_TIMEOUT_MS = 4000
    const val MAX_MESSAGE_CHARS = 8 * 1024
    /** Qualities, sounds and subtitles taken from one main playlist at most. */
    const val MAX_NAMES = 64

    /** The script for the isolated world. */
    val SCRIPT = script(WORLD_OBJECT)

    /** The same script for a WebView that has no isolated worlds. */
    val PAGE_SCRIPT = script(PAGE_OBJECT)

    /**
     * Which of the frame's players play, and the file or playlist each one holds. It reports after a player's event,
     * never after a request: a request only helps to name what a new player holds, and that name then stays with the
     * player's address. With a second media-source player in the frame it can't tell whose request it saw, so it says
     * nothing for a player it has not named yet. It polls nothing and searches nothing.
     */
    private const val PLAYING_JS = """
    playing = (function(){
    var players = new Set(), started = new WeakMap(), told = '[[],[]]', waiting = false, timer = 0, lookedAt = -$PLAYING_WAIT_MS;
    var lists = [], crowded = false, extra = new Set();
    // One entry per media-source address: when it was first seen, the playlist it was named after, and the evidence.
    var opened = new Map();
    function addressOf(el){
      // A camera or a worker's stream plays instead of any address the element still carries.
      if (el.srcObject) return '';
      var raw = el.currentSrc || (el.getAttribute && el.getAttribute('src')) || el.src || '';
      var sources = !raw && el.querySelectorAll ? el.querySelectorAll('source') : [];
      for (var i = 0; i < sources.length && !raw; i++) raw = sources[i].getAttribute('src');
      try { return raw ? new URL(raw, document.baseURI).href : ''; } catch (e) { return ''; }
    }
    function isBlob(u){ return u.slice(0, 5) === 'blob:'; }
    function plays(el, u){
      return !el.paused && !el.ended && !el.error && (el.readyState >= 3 || started.get(el) === u);
    }
    function forget(el){
      players.delete(el);
      extra.delete(el);
      ['pause', 'ended', 'emptied', 'error'].forEach(function(k){ el.removeEventListener(k, follow); });
    }
    /** A media source, whose address says nothing about what it plays. */
    function isSource(el, u){ return isBlob(u) || !!el.srcObject; }
    /** A paused file can be forgotten: it is followed again when it plays. A source still counts for telling players apart. */
    function matters(el){
      var u = addressOf(el);
      return plays(el, u) || (isSource(el, u) && el.isConnected !== false);
    }
    function admit(el){
      if (players.has(el)) return true;
      if (players.size >= 32) players.forEach(function(p){ if (!matters(p)) forget(p); });
      if (players.size >= 32) {
        if (extra.size < 32) extra.add(el);
        else crowded = true;
        return false;
      }
      extra.delete(el);
      players.add(el);
      // A player taken off the page still pauses, but the document no longer hears it.
      ['pause', 'ended', 'emptied', 'error'].forEach(function(k){ el.addEventListener(k, follow); });
      return true;
    }
    function follow(ev){
      var el = ev.target;
      if (!ev.isTrusted || !el || (el.tagName !== 'VIDEO' && el.tagName !== 'AUDIO')) return;
      var u = addressOf(el);
      // A page can hold a wall of clips that never play.
      if (!players.has(el) && !isSource(el, u) && ev.type !== 'play' && ev.type !== 'playing') return;
      if (ev.type === 'playing') started.set(el, u);
      if (!admit(el)) return;
      if (isBlob(u) && !opened.has(u)) {
        if (opened.size >= 50) opened.delete(opened.keys().next().value);
        opened.set(u, { since: performance.now(), list: null, proof: null, mixed: false });
      }
      if (ev.type !== 'loadstart' && ev.type !== 'loadedmetadata') later();
    }
    /** The media sources the frame's players hold now. */
    function sources(){
      var held = [];
      players.forEach(function(el){
        var u = addressOf(el);
        if (isSource(el, u) && (el.isConnected !== false || plays(el, u))) held.push(u);
      });
      return held;
    }
    /**
     * Whether a segment can be one of this playlist's. Below a folder everything counts. A playlist at the root of its
     * host has the whole host below it, so there only a numbered media file that carries the playlist's name does:
     * /live.m3u8 owns /live0.ts and /live/12.ts, not /other0.ts. After a name that ends in a digit the number has to
     * stand apart, or /cam12.m3u8 could prove /cam1.m3u8.
     */
    function ownsSegment(l, at){
      if (l.dir) return at.indexOf(l.dir) === 0;
      if (!l.stem || at.indexOf(l.stem) !== 0) return false;
      var rest = at.slice(l.stem.length);
      return /^[-_.\/]?\d+\.(?:ts|m4s|mp4|m4v|m4a|aac|cmf[av])$/i.test(rest) && (/^\D/.test(rest) || !/\d$/.test(l.stem));
    }
    function heard(u, t, start){
      var p;
      try { p = new URL(u); } catch (e) { return; }
      var dash = t === 'application/dash+xml' || /\.mpd$/i.test(p.pathname);
      var list = dash || !!TYPES[t] || /\.m3u8$/i.test(p.pathname);
      if (!list && !lists.length) return;
      var at = p.origin + p.pathname, full = u.split('#', 1)[0];
      var owned = null;
      if (!list) {
        // A segment counts only when one playlist can own it.
        var owners = lists.filter(function(l){ return l.at !== at && ownsSegment(l, at); });
        if (owners.length === 1) owned = owners[0];
      } else if (!dash) {
        // An HLS playlist below another is taken for one of its qualities, but never below one at the root of a host.
        // That is a guess, so the app marks nothing when the tray shows another film there.
        owned = lists.filter(function(l){ return !l.dash && l.dir && l.at !== at && at.indexOf(l.dir) === 0; })[0];
      }
      if (list && !owned) {
        var same = lists.findIndex(function(l){ return l.at === at; });
        if (same >= 0 && lists[same].u === full) return;
        if (same < 0 && lists.length >= 50) { crowded = true; return; }
        // A new query can name a different playlist. A segment at this path cannot choose between requests.
        // A previous request already attributed to a player can give way to a new one, such as after a token renewal.
        var previous = lists[same];
        var ambiguous = !!previous && !Array.from(opened.values()).some(function(o){ return o.list === previous; });
        var root = p.pathname.lastIndexOf('/') <= 0, stem = at.replace(/\.(?:m3u8|mpd)$/i, '');
        lists[same < 0 ? lists.length : same] = {
          u: full, at: at, dash: dash, ambiguous: ambiguous,
          dir: root ? '' : at.slice(0, at.lastIndexOf('/') + 1),
          stem: root && stem.slice(-1) !== '/' ? stem : ''
        };
      } else if (!owned || start === undefined || !note(owned, start)) return;
      if (waiting) later();
    }
    /** A request made after a player opened, under one playlist, says that player holds it. Two players make it a guess. */
    function note(l, start){
      var held = sources(), news = false;
      held.forEach(function(u){
        var o = opened.get(u);
        if (!o || o.list || o.mixed || start < o.since) return;
        if (held.length > 1 || (!o.proof && l.ambiguous) || (o.proof && o.proof.at !== l.at)) o.mixed = true;
        // The first address stays: a page can fetch its next video from the same path.
        else if (!o.proof) o.proof = l;
        else return;
        news = true;
      });
      return news;
    }
    function requested(e){
      var u = e.name;
      if (typeof u !== 'string' || u.length > 2048 || !/^https?:/i.test(u) || e.responseStatus >= 400) return;
      // The script's own look at a playlist is no sign of a player. It marks the address first.
      if (seen[u] || (e.initiatorType !== 'fetch' && e.initiatorType !== 'xmlhttprequest')) return;
      heard(u, String(e.contentType || '').split(';')[0].trim().toLowerCase(), e.startTime);
    }
    function claimed(l){
      var by = false;
      opened.forEach(function(o){
        var own = o.list || (o.mixed ? null : o.proof);
        if (own && own.at === l.at) by = true;
      });
      return by;
    }
    /**
     * The playlist a source is named after, decided once, when it first plays. Until then the page may fetch other
     * playlists, and one that no source claims could be the one that plays: then there is no name. No mark is better
     * than a mark on the wrong file.
     */
    function listOf(u, alone){
      var o = opened.get(u);
      if (!o) return null;
      if (!o.list && alone && !crowded && !extra.size && o.proof && !o.mixed && lists.every(claimed)) o.list = o.proof;
      return o.list;
    }
    /** A page can start and stop players as fast as it likes. Everything within one wait is one look at the players. */
    function later(){
      if (timer || !owner || detached) return;
      timer = setTimeout(tellPlaying, Math.max(150, lookedAt + $PLAYING_WAIT_MS - performance.now()));
    }
    function tellPlaying(){
      timer = 0;
      if (!owner || detached) return;
      lookedAt = performance.now();
      waiting = false;
      // Requests that ended just before the player's event may not have been handed over yet.
      if (observer && observer.takeRecords) check(observer.takeRecords(), owner);
      // Players over the limit get their turn when others are gone. A list, because admit puts them back when they don't fit.
      Array.from(extra).forEach(function(el){
        extra.delete(el);
        if (matters(el)) admit(el);
      });
      var urls = [], streams = [], size = 0, alone = sources().length === 1;
      players.forEach(function(el){
        var u = addressOf(el), into = urls;
        if (!plays(el, u)) return;
        if (isBlob(u)) {
          var l = listOf(u, alone);
          if (!l) { waiting = true; return; }
          u = l.u;
          if (!l.dash) into = streams;
        }
        if (!/^https?:/i.test(u) || u.length > 2048 || into.indexOf(u) >= 0) return;
        // The app refuses a message over MAX_MESSAGE_CHARS, so an address that does not fit is left out.
        var room = stringify.call(J, u).length + 1;
        if (urls.length + streams.length >= $MAX_PLAYING_URLS || size + room > $MAX_PLAYING_CHARS) return;
        size += room;
        into.push(u);
      });
      var now = stringify.call(J, [urls, streams]);
      if (now === told) return;
      told = now;
      send({ t: 'p', n: owner, u: urls, s: streams });
    }
    ['loadstart', 'playing', 'pause', 'ended', 'emptied', 'error'].forEach(function(k){ document.addEventListener(k, follow, true); });
    return {
      follow: follow,
      heard: heard,
      requested: requested,
      again: function(){
        told = '[[],[]]';
        if (players.size) later();
      }
    };
    })();
"""

    private fun playing(obj: String) = if (obj == WORLD_OBJECT) PLAYING_JS else ""

    private fun script(obj: String) = """
(function(){
  try {
    var h = window.$obj;
    if (!h || window.__maglevSniff) return;
    window.__maglevSniff = 1;
    // Keep what the script needs now, before page code can change it: in the page's world the message object and
    // the JSON functions are the page's to reach, so the object leaves the global and only this closure holds it.
    var post = h.postMessage, J = JSON, stringify = J.stringify;
    try { delete window.$obj; } catch (e) {}
    try { if (window.$obj) window.$obj = undefined; } catch (e) {}
    var TYPES = { 'application/vnd.apple.mpegurl': 1, 'application/x-mpegurl': 1, 'audio/mpegurl': 1, 'audio/x-mpegurl': 1, 'application/dash+xml': 1 };
    // Filled in by [PLAYING_JS], which only Maglev's own world gets.
    var playing = null;
    var seen = {}, n = 0, probes = 0, blobSent = false;
    // Older WebViews (before Chrome 145) leave contentType off resource timing, so there the type is read from a
    // header-only fetch of the few requests that could be playlists (a script's own data fetches, not files with a known kind).
    var HAS_TYPE = typeof PerformanceResourceTiming === 'function' && 'contentType' in PerformanceResourceTiming.prototype;
    var NOT_LIST = /\.(?:m3u8|mpd|js|mjs|css|json|html?|wasm|woff2?|ttf|otf|ico|mp4|m4s|m4a|ts|aac|mp3|vtt|srt)$/i;
    function send(o){ try { post.call(h, stringify.call(J, o)); } catch (e) {} }
    var owner = '', observer = null, detached = false, first = true, earlyBlob = false;
    function report(u, t, generation){
      if (!generation || generation !== owner) return;
      if (t === 'application/pdf') {
        if (!reported[u] && docs < 20) { reported[u] = true; docs++; send({ t: 'c', u: u, n: generation }); }
        return;
      }
      if (playing && TYPES[t]) playing.heard(u, t);
      if (TYPES[t] && t !== 'application/dash+xml') track(u);
      if (!TYPES[t] || reported[u] || n >= $MAX_PER_FRAME) return;
      reported[u] = true;
      n++;
      send({ t: 'm', u: u, m: t, n: generation });
    }
    var queue = [], pendingHeaders = [], inFlight = 0, active = new Set();
    // A blob player can fetch a playlist whose address and response type both look like page assets.
    // Reserve only a handful of small, script-requested resources. Native approval is per document.
    var candidates = [], reserved = 0, assets = 0, inspect = false, since = 0, reported = {};
    // A history update reaches this frame before Android can return its next binding.
    var visit = 0, pending = '';
    var routeStart = null, styles = 0, pages = 0, xmls = 0;
    // Whole files a script loads for a player: how many were looked at, and whether one turned out to be a piece.
    var wholes = 0, pieced = false, told = false, locked = false;
    // Media a page plays from an element the scan cannot reach (never added to the page, or inside a web component).
    // Which playlists belong together is written in the main one only: the order a page asks for them in proves nothing.
    // Reads for that have eight places of their own, or a live player's many playlists would use up those of `reserved`.
    var lists = [], listed = {}, total = 0, named = {}, reading = false, nameReads = 0;
    var NOT_FILE = /\.(?:ts|m3u8|mpd|jpe?g|png|gif|webp|avif|svg)$/i;
    var MEDIA = /\.(?:mp4|m4v|webm|mkv|mov|avi|mp3|m4a|aac|flac|ogg|opus|wav)$/i;
    var played = {}, loads = 0, files = 0, docs = 0;
    // The browser lists a poster as loaded by the video too, so this is only a hint: the app checks it against the
    // request it saw. A request already says what an address with a media ending is, but not that it is a whole file
    // and no piece of a stream. Those have a cap of their own, so a wall of clips leaves room for the unnamed ones.
    function loaded(u, by, t, generation){
      var path = u.split(/[?#]/)[0], named = MEDIA.test(path);
      if (played[u] || (named ? files : loads) >= $MAX_PER_FRAME || /^(?:image|text)\//.test(t) || NOT_FILE.test(path)) return;
      played[u] = true;
      if (named) files++;
      else loads++;
      send({ t: by === 'audio' ? 'a' : 'v', u: u, n: generation });
    }
    function route(url){
      var address = new URL(url);
      return address.pathname + address.search;
    }
    if (window === window.top && window.navigation && window.navigation.addEventListener) {
      window.navigation.addEventListener('currententrychange', function(event){
        if (event.isTrusted === false || detached) return;
        if (event.from && event.from.url && route(event.from.url) === route(window.location.href)) return;
        routeStart = performance.now();
        visit++;
        release();
      });
    }
    /** Whether one more address may be read: eight for a page, within the frame's forty requests. */
    function room(){
      return n < $MAX_PER_FRAME && reserved < 8 && probes < $MAX_PROBES && typeof AbortController === 'function' &&
        typeof fetch === 'function' && typeof TextDecoder === 'function';
    }
    /**
     * A script can load a whole film, or its sound, for a player from an address with no ending. The
     * type of the reply, or its size when the type says nothing, makes it worth a look. Pieces of a stream look the
     * same from here, so there are three looks for a page, and none once it has a playlist or a look found a piece.
     */
    function wholeFile(e, u, t){
      var size = e.decodedBodySize || 0, path = u.split(/[?#]/)[0];
      if (pieced || locked || wholes >= 3 || n || total || (e.responseStatus && e.responseStatus !== 200 && e.responseStatus !== 206)) return;
      if (/^(?:video|audio)\/(?!mp2t|iso\.segment)/.test(t) ? size && size <= 131072 : size <= 131072 || (t && !/^(?:application|binary)\/octet-stream$/.test(t))) return;
      if (/\.[a-z][a-z0-9]{1,4}$/i.test(path) && !/\.(?:php|aspx?|jsp|cgi|bin|dat)$/i.test(path)) return;
      if (!publicUrl(u) || oneUse(u)) return;
      seen[u] = 1;
      reserved++;
      wholes++;
      candidates.push({ url: u, body: true, file: true, type: t, size: size });
      if (inspect) drain();
    }
    function remember(e, u, t){
      if (!room()) return;
      if (e.initiatorType !== 'fetch' && e.initiatorType !== 'xmlhttprequest') return;
      wholeFile(e, u, t);
      if (e.decodedBodySize > 131072 || (e.responseStatus && e.responseStatus !== 200)) return;
      if (!/^(?:text\/(?:plain|css|html|javascript|xml)|application\/(?:javascript|octet-stream|xml)|image\/(?:jpeg|png))?$/.test(t)) return;
      var url = publicUrl(u);
      if (!url) return;
      if (/\.(?:m3u8|mpd|mp4|m4s|ts|aac|webm|vtt|srt|woff2?|ttf|otf)$/i.test(url.pathname)) return;
      // Leave room for later playlists even when a framework loads many scripts or images via fetch.
      if (/^(?:image\/|(?:application|text)\/javascript)/.test(t) || /\.(?:m?js|png|jpe?g|webp)$/i.test(url.pathname)) {
        if (assets >= 2) return;
        assets++;
      }
      if (t === 'text/css' || /\.css$/i.test(url.pathname)) {
        if (styles >= 2) return;
        styles++;
      } else if (t === 'text/html' || /\.html?$/i.test(url.pathname)) {
        if (pages >= 1) return;
        pages++;
      } else if (/xml$/.test(t)) {
        // Newer WebViews report a DASH list as plain XML, the type of every feed and advert too. The body decides.
        if (xmls >= 2) return;
        xmls++;
      }
      seen[u] = 1;
      reserved++;
      candidates.push({ url: u, body: true });
      if (inspect) drain();
    }
    /** A playlist by its address alone, or ''. */
    function listType(u){
      var end = /\.(m3u8|mpd)$/i.exec(u.split(/[?#]/)[0]);
      return !end ? '' : end[1].toLowerCase() === 'mpd' ? 'application/dash+xml' : 'application/vnd.apple.mpegurl';
    }
    /** The address, when it is one an inspection may ask: public, encrypted and with nothing private in it. */
    function publicUrl(u){
      var url;
      try { url = new URL(u); } catch (_) { return null; }
      return url.protocol !== 'https:' || url.port || url.username || url.password ||
        !/^[a-z0-9.-]+\.[a-z]{2,}$/i.test(url.hostname) || /\.(?:localhost|local|internal|lan|home|arpa)$/i.test(url.hostname) ? null : url;
    }
    /** The address a playlist is known by: without the directives a low-latency player adds to every reload. */
    function plain(u){
      var at = u.indexOf('?');
      if (at < 0) return u;
      var kept = u.slice(at + 1).split('&').filter(function(p){ return !/^_HLS_(?:msn|part|skip)(?:=|$)/i.test(p); });
      return u.slice(0, at) + (kept.length ? '?' + kept.join('&') : '');
    }
    /** Only Maglev's own world reads playlists for what they name. What the page's world sends, the page could have made up. */
    function track(u){
      if (!playing || listed[plain(u)] || total >= $MAX_PER_FRAME) return;
      listed[plain(u)] = true;
      total++;
      if (publicUrl(u)) lists.push(u);
      read();
    }
    /**
     * Reads the playlists in the order the page asked for them, one at a time: the main one mostly comes first, and
     * then what it names needs no request. A playlist with no other beside it has nothing to be told apart from.
     */
    function read(){
      if (!inspect || reading || total < 2 || typeof AbortController !== 'function' || typeof fetch !== 'function' || typeof TextDecoder !== 'function') return;
      while (lists.length && nameReads < 8 && probes < $MAX_PROBES) {
        var u = lists.shift();
        if (named[plain(u)]) continue;
        seen[u] = 1;
        nameReads++;
        probes++;
        reading = true;
        queue.push({ url: u, body: true, list: true });
        pump();
        return;
      }
    }
    /** The start of a body, at most [max] bytes. [whole] tells whether that was all of it. */
    async function start(r, max){
      var reader = r.body.getReader(), prefix = new Uint8Array(max), used = 0, chunk = { done: false };
      try {
        while (used < max) {
          chunk = await reader.read();
          if (chunk.done || !chunk.value.length) break;
          var part = chunk.value.subarray(0, max - used);
          prefix.set(part, used);
          used += part.length;
        }
        var range = r.status === 206 && /^bytes 0-(\d+)\/(\d+)$/i.exec(r.headers.get('content-range') || '');
        var all = r.status !== 206 || (range && Number(range[1]) + 1 === used && Number(range[2]) === used);
        return { text: new TextDecoder().decode(prefix.subarray(0, used)), whole: !!(chunk.done && all), bytes: prefix.subarray(0, used) };
      } finally { reader.cancel().catch(function(){}); }
    }
    /** Tells the app which playlists the one at [u] names. A live playlist also points at its siblings, which counts for nothing. */
    function names(u, body, generation){
      if (!playing || generation !== owner || !/^#EXTM3U[ \t]*(?:\r?\n|$)/.test(body.text)) return;
      var lines = body.text.split(/\r?\n/), found = [], next = false;
      if (!body.whole) lines.pop();
      function add(raw){
        var url;
        try { url = new URL(raw, u).href.split('#')[0]; } catch (e) { return; }
        if (/^https?:/.test(url) && url.length <= 2048 && url !== u && found.length < $MAX_NAMES && found.indexOf(url) < 0) found.push(url);
      }
      lines.forEach(function(raw){
        var line = raw.trim();
        if (!line) return;
        if (line[0] !== '#') {
          if (next) add(line);
          next = false;
        } else if (/^#EXT-X-STREAM-INF:/.test(line)) next = true;
        else if (/^#EXT-X-(?:MEDIA|I-FRAME-STREAM-INF):/.test(line)) {
          var field = /([A-Z0-9-]+)=(?:"([^"]*)"|[^",]*)(?:,\s*|$)/y, pair;
          field.lastIndex = line.indexOf(':') + 1;
          while (field.lastIndex < line.length && (pair = field.exec(line))) if (pair[1] === 'URI' && pair[2]) add(pair[2]);
        }
      });
      // The app refuses a message over MAX_MESSAGE_CHARS, and one address alone can take a quarter of that.
      var part = [], base = stringify.call(J, u).length + 100, size = base;
      found.forEach(function(url){
        named[plain(url)] = true;
        var room = stringify.call(J, url).length + 1;
        if (part.length && size + room > $MAX_PLAYING_CHARS) {
          send({ t: 'l', n: generation, u: u, l: part });
          part = [];
          size = base;
        }
        part.push(url);
        size += room;
      });
      if (part.length) send({ t: 'l', n: generation, u: u, l: part });
    }
    function busy(url){
      return Array.from(active).some(function(f){ return f.url === url; });
    }
    function drain(){
      // Wait for an outstanding header before charging the fallback. It can already prove the playlist.
      var waiting = [];
      for (var i = 0; i < candidates.length && probes < $MAX_PROBES && n < $MAX_PER_FRAME; i++) {
        var job = candidates[i];
        if (reported[job.url]) continue;
        if (busy(job.url)) waiting.push(job);
        else {
          probes++;
          queue.push(job);
        }
      }
      candidates = waiting;
      pump();
    }
    function probe(u){
      // A burst of timing entries can precede the player signal. Admit headers only as workers become free.
      if (probes + pendingHeaders.length >= $MAX_PROBES || typeof fetch !== 'function') return;
      pendingHeaders.push(u);
      pump();
    }
    function pump(){
      while (inFlight < $PROBE_CONCURRENCY) {
        if (queue.length) run(queue.shift());
        else if (pendingHeaders.length && probes < $MAX_PROBES) {
          var next = pendingHeaders.findIndex(function(url){ return !busy(url); });
          if (next < 0) break;
          var url = pendingHeaders.splice(next, 1)[0];
          if (reported[url]) continue;
          probes++;
          run({ url: url, body: false });
        } else break;
      }
    }
    /** An address that calls itself good for one use. Reading it again would be the second. */
    function oneUse(u){
      return /(?:^|[?&\/_.-])(?:once|one[-_]?time|single[-_]?use|otp|nonce|ticket|sid)(?=[=&\/_.?-]|$)/i.test(u.replace(/^https?:\/\/[^\/]*/i, ''));
    }
    /**
     * What a film or song says about itself in its first bytes. [m] is its type and [sure] whether the bytes agree that
     * [size] is all of it: the first piece of a stream can carry the same start. '' for anything else, for a protected
     * file and for one that does not get as far as telling, and null for a piece of a stream.
     */
    function fileType(bytes, t, size){
      var s = '', sound = /^audio\//.test(t), at = 0, kind = '', sure = true, i;
      // One character a byte. TextDecoder turns some bytes into other characters.
      for (i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
      function number(from){ return bytes[from] * 16777216 + bytes[from + 1] * 65536 + bytes[from + 2] * 256 + bytes[from + 3]; }
      if (/^(?:styp|moof|sidx|emsg|prft)$/.test(s.slice(4, 8)) || (bytes[0] === 71 && bytes[188] === 71) || /^\x1f\x43\xb6\x75/.test(s)) return null;
      if (s.slice(4, 8) === 'ftyp') {
        if (/^M4P|^(?:avif|avis|heic|heix|mif1|msf1)/.test(s.slice(8, 12)) || /pssh|encv|enca/.test(s)) return '';
        for (at = number(0); at + 8 <= bytes.length && at >= 8; at += Math.max(8, number(at))) {
          kind = s.slice(at + 4, at + 8);
          if (kind === 'moof' || kind === 'styp') return null;
          if (kind === 'sidx') sure = false;
          else if (!/^(?:free|skip|wide|uuid|pdin)$/.test(kind)) break;
          kind = '';
        }
        // The description comes last in some files. It is what tells a protected one, and it is out of reach there.
        if (kind !== 'moov' || s.indexOf('stsd', at) < 0) return '';
        return { m: sound || /^M4[AB]/.test(s.slice(8, 12)) ? 'audio/mp4' : /^qt/.test(s.slice(8, 12)) ? 'video/quicktime' : 'video/mp4', sure: sure && !/mvex|moof/.test(s.slice(at)) };
      }
      if (/^\x1a\x45\xdf\xa3/.test(s)) {
        var webm = /webm/.test(s.slice(0, 80)), head = s.split('\x1f\x43\xb6\x75')[0];
        // The track list tells protection: an entry for encryption inside the one for encodings.
        if ((!webm && !/matroska/.test(s.slice(0, 80))) || head.indexOf('\x16\x54\xae\x6b') < 0 || /\x6d\x80[\s\S]*\x50\x35/.test(head)) return '';
        at = s.indexOf('\x18\x53\x80\x67') + 4;
        var width = 1, first = bytes[at], length;
        while (width < 8 && !(first & (256 >> width))) width++;
        length = first & ((256 >> width) - 1);
        var open = length === (256 >> width) - 1;
        for (i = 1; i < width; i++) {
          length = length * 256 + bytes[at + i];
          open = open && bytes[at + i] === 255;
        }
        return { m: !webm ? 'video/x-matroska' : sound ? 'audio/webm' : 'video/webm', sure: at > 3 && !open && at + width + length === size };
      }
      // The pieces of a sound-only stream start with a tag of their own.
      if (/^ID3/.test(s)) return /com\.apple\.streaming/.test(s) ? null : !t || /^audio\/mp(?:eg|3)$/.test(t) ? { m: 'audio/mpeg', sure: true } : '';
      if (bytes[0] === 255 && (bytes[1] & 230) === 226 && /^audio\/mp(?:eg|3)$/.test(t)) return { m: 'audio/mpeg', sure: false };
      if (/^fLaC/.test(s)) return { m: 'audio/flac', sure: true };
      if (/^OggS/.test(s)) return sound || /OpusHead|vorbis/.test(s.slice(0, 80)) ? { m: 'audio/ogg', sure: false } : '';
      return /^RIFF[\s\S]{4}WAVE/.test(s) ? { m: 'audio/wav', sure: bytes[4] + bytes[5] * 256 + bytes[6] * 65536 + bytes[7] * 16777216 + 8 === size } : '';
    }
    /** The frame plays something protected, so a file its script loads could not be watched. */
    function lock(){
      if (locked) return;
      locked = true;
      candidates = candidates.filter(function(j){ return !j.file; });
      queue = queue.filter(function(j){ return !j.file; });
      if (told && owner) send({ t: 'd', x: 1, n: owner });
    }
    // Only in Maglev's own world: a page could notice a listener in its own.
    if ('$obj' !== '$PAGE_OBJECT') document.addEventListener('encrypted', lock, true);
    /** Tells the app of a whole file. Size 0 leaves the answer to what the player asked for, which only the app saw. */
    function tellFile(job, r, body, generation){
      if (generation !== owner || n || total || pieced || locked) return;
      var part = /\/(\d+)$/.exec(r.headers.get('content-range') || '');
      var size = job.size || Number(part ? part[1] : r.status === 200 ? r.headers.get('content-length') : 0) || 0;
      var is = fileType(body.bytes, job.type, size);
      if (is === null) {
        pieced = true;
        candidates = candidates.filter(function(j){ return !j.file; });
        queue = queue.filter(function(j){ return !j.file; });
        // The files told before were most likely the first pieces.
        if (told) send({ t: 'd', n: generation });
      } else if (is && (!size || size > 131072)) {
        told = true;
        send({ t: 'f', u: job.url, m: is.m, z: is.sure ? size : 0, n: generation });
      }
    }
    /** What the start of a response proves it to be, or ''. */
    function manifest(body){
      var text = body.text;
      // A truncated prefix can end inside a URI. Only trust a complete line or a known end of body.
      if (/^#EXTM3U[ \t]*\r?\n/.test(text)) {
        var lines = text.split(/\r?\n/);
        if (!body.whole) lines.pop();
        var duration = false, segment = false, variant = false;
        for (var i = 1; i < lines.length; i++) {
          var line = lines[i].trim();
          if (!line) continue;
          if (line[0] !== '#') {
            if ((variant || (duration && segment)) && !/[<>\s]/.test(line)) return 'application/vnd.apple.mpegurl';
            variant = segment = false;
          } else if (/^#EXT-X-TARGETDURATION:[1-9]\d*$/.test(line)) duration = true;
          else if (/^#EXTINF:\d+(?:\.\d+)?,/.test(line)) segment = true;
          else if (/^#EXT-X-(?:I-FRAME-)?STREAM-INF:/.test(line)) {
            // CODECS can contain commas. A bandwidth inside a quoted value is not an attribute.
            var fields = line.slice(line.indexOf(':') + 1);
            var field = /([A-Z0-9-]+)=("[^"]*"|[^",]+)(?:,|$)/y;
            var rate = false, uri = false, parsed = 0, pair, names = new Set();
            while (parsed < fields.length && (pair = field.exec(fields))) {
              if (names.has(pair[1])) break;
              names.add(pair[1]);
              parsed = field.lastIndex;
              if (pair[1] === 'BANDWIDTH') rate = /^[1-9]\d*$/.test(pair[2]);
              if (pair[1] === 'URI') uri = /^"[^"<>\s]+"$/.test(pair[2]);
            }
            variant = rate && parsed === fields.length && !fields.endsWith(',');
            if (line.indexOf('#EXT-X-I-FRAME-') === 0) {
              if (variant && uri) return 'application/vnd.apple.mpegurl';
              variant = false;
            }
          }
        }
      }
      // Consume the root's complete attributes. An unrelated data-xmlns or a quoted example isn't evidence.
      var root = /^\s*(?:<\?xml[^>]*>\s*)?<MPD((?:\s+[\w.:-]+\s*=\s*(?:"[^"<]*"|'[^'<]*'))*)\s*>/.exec(text);
      if (root) {
        var content = text.slice(root[0].length).replace(/<!--[\s\S]*?(?:-->|$)|<!\[CDATA\[[\s\S]*?(?:\]\]>|$)|<\?[\s\S]*?(?:\?>|$)/g, ' ');
        // Inspect direct children only. A prefix can stop before the closing MPD tag.
        function namespace(attributes) {
          var attrs = /\s+([\w.:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g, attr, ns;
          while ((attr = attrs.exec(attributes))) {
            if (attr[1] === 'xmlns') {
              if (ns !== undefined) return '';
              ns = attr[2] === undefined ? attr[3] : attr[2];
            }
          }
          return ns;
        }
        var dash = 'urn:mpeg:dash:schema:mpd:2011';
        if (namespace(root[1]) !== dash) return '';
        var tags = /[^<]*<(\/?)([\w.:-]+)((?:\s+[\w.:-]+\s*=\s*(?:"[^"<]*"|'[^'<]*'))*)\s*(\/?)>/y;
        var stack = [], tag;
        while ((tag = tags.exec(content))) {
          if (tag[1]) {
            if (stack.pop() !== tag[2]) break;
          } else {
            if (!stack.length && tag[2] === 'Period') {
              var ns = namespace(tag[3]);
              if (ns === undefined || ns === dash) return 'application/dash+xml';
            }
            if (!tag[4]) stack.push(tag[2]);
          }
        }
      }
      return '';
    }
    function run(job){
      var u = job.url;
      var generation = owner;
      if (!job.list && (reported[u] || n >= $MAX_PER_FRAME)) return;
      inFlight++;
      finish.url = u;
      finish.body = job.body;
      active.add(finish);
      var c = typeof AbortController === 'function' ? new AbortController() : null, done = false, timer;
      // Frees the slot once, whichever of answer, failure or timeout comes first.
      function finish(){
        if (done) return;
        done = true;
        active.delete(finish);
        clearTimeout(timer);
        if (c) c.abort();
        inFlight--;
        if (job.list) reading = false;
        // After any job: a check may just have proved the second playlist, the one the first waits for.
        read();
        if (inspect && candidates.length) drain();
        else pump();
      }
      timer = setTimeout(finish, $PROBE_TIMEOUT_MS);
      try {
        var options = c ? { signal: c.signal } : {};
        // Both paths are inspections. Neither should replace the player's original request metadata.
        options.referrerPolicy = 'no-referrer';
        options.headers = { Accept: '$INSPECTION_ACCEPT' };
        if (job.body) {
          options.credentials = 'omit';
          options.redirect = 'error';
          options.cache = 'force-cache';
          // A main playlist with many sounds and subtitles is longer than what proves a playlist.
          if (!job.list) options.headers.Range = 'bytes=0-4095';
        }
        fetch(u, options).then(function(r){
          if (done) return '';
          if (!job.body) return String(r.headers.get('content-type') || '').split(';')[0].trim().toLowerCase();
          if (!r.ok || !r.body || r.redirected) return '';
          return start(r, job.list ? 65536 : 4096).then(function(body){
            if (done) return '';
            if (job.list) {
              names(u, body, generation);
              return '';
            }
            if (job.file) {
              tellFile(job, r, body, generation);
              return '';
            }
            var t = manifest(body);
            // What it names is in the same text, unless the check ended too early to have all of it.
            if (t === 'application/vnd.apple.mpegurl' && body.whole) {
              if (!listed[plain(u)]) total++;
              listed[plain(u)] = true;
              names(u, body, generation);
            }
            return t;
          });
        }).then(function(t){
          if (!done) report(u, t, generation);
          finish();
        }).catch(finish);
      } catch (e) { finish(); }
    }
    function check(list, generation){
      if (owner !== generation) return;
      for (var i = 0; i < list.length; i++) {
        var e = list[i], u = e.name;
        if (playing) playing.requested(e);
        if (typeof u !== 'string' || u.length > 2048 || !/^https?:/i.test(u) || reported[u]) continue;
        // A previous route's request can finish after the new observer starts.
        if (since && typeof e.startTime === 'number' && e.startTime < since) continue;
        var t = String(e.contentType || '').split(';')[0].trim().toLowerCase();
        if (TYPES[t] || t === 'application/pdf') {
          report(u, t, generation);
          continue;
        }
        if (e.initiatorType === 'video' || e.initiatorType === 'audio') {
          loaded(u, e.initiatorType, t, generation);
          continue;
        }
        if (seen[u] || (e.initiatorType !== 'fetch' && e.initiatorType !== 'xmlhttprequest')) continue;
        // What a service worker answered never passes the app as a request of the page, so the ending is told from here.
        if (e.workerStart > 0 && listType(u) && !(e.responseStatus >= 400)) {
          report(u, listType(u), generation);
          continue;
        }
        if (/\.m3u8$/i.test(u.split(/[?#]/)[0]) && !(e.responseStatus >= 400)) track(u);
        if (!HAS_TYPE && !NOT_LIST.test(u.split(/[?#]/)[0])) {
          seen[u] = 1;
          probe(u);
        }
        remember(e, u, t);
      }
    }
    // Only a granted legacy child lacks FrameScan. Read explicit DOM attributes, never resource timing or bodies.
    var stopDeclarations = null;
    function declare(grant){
      if (stopDeclarations) stopDeclarations();
      var timer = 0, changes, previous = '';
      $PLAYER_TITLE_JS
      function scan(){
        if (stopDeclarations !== stop) return;
        timer = 0;
        var items = [], urls = new Map(), limit = 8, remaining = 64;
        // Once full, allow a bounded look ahead for titles on duplicate sources.
        function canRead(){ return items.length < limit || remaining-- > 0; }
        function add(player, raw){
          if (!raw || raw.length > 2048) return;
          var link;
          try { link = new URL(raw, document.baseURI); } catch (e) { return; }
          var url = link.href, path = link.pathname.toLowerCase();
          if ((link.protocol !== 'https:' && link.protocol !== 'http:') || link.username || link.password || url.length > 2048 ||
              !(path.endsWith('.m3u8') || path.endsWith('.mpd'))) return;
          // Like the main scan, allow a zero-size player waiting for Play unless it looks like an ad.
          var label = (player.getAttribute('id') || '') + ' ' + (player.getAttribute('class') || '');
          if ((/\b(ads?|advertisement|preroll|beacon|pixel)\b/i.test(label) ||
               /\/(ads?|advertisement|preroll|beacon|pixel)[./]/i.test(path)) &&
              (player.hidden || player.offsetWidth < 2 || player.offsetHeight < 2)) return;
          // Multiple players can declare the same source before the titled one appears.
          var row = urls.get(url);
          if (!row) {
            if (items.length >= limit) return;
            row = { url: url, title: '' };
            urls.set(url, row);
            items.push(row);
          }
          if (!row.title) row.title = playerTitle(player.getAttribute('title'));
        }
        if (window.innerWidth >= 2 && window.innerHeight >= 2) {
          var players = document.querySelectorAll('video,audio');
          for (var i = 0; i < players.length && canRead(); i++) {
            var player = players[i];
            if (player.getAttribute('data-maglev-hid') !== null) continue;
            add(player, player.getAttribute('src'));
            var sources = player.querySelectorAll('source');
            for (var j = 0; j < sources.length && canRead(); j++) add(player, sources[j].getAttribute('src'));
          }
        }
        var snapshot = stringify.call(J, items);
        if (stopDeclarations !== stop || snapshot === previous) return;
        previous = snapshot;
        send({ declarations: grant, items: items });
      }
      function schedule(){
        if (stopDeclarations === stop && !timer) timer = setTimeout(scan, 500);
      }
      function stop(){
        stopDeclarations = null;
        if (timer) clearTimeout(timer);
        if (changes) changes.disconnect();
        window.removeEventListener('resize', schedule);
      }
      stopDeclarations = stop;
      changes = new MutationObserver(schedule);
      changes.observe(document, { childList: true, subtree: true, attributes: true,
        attributeFilter: ['src', 'title', 'hidden', 'data-maglev-hid', 'id', 'class', 'style', 'href'] });
      window.addEventListener('resize', schedule);
      scan();
    }
    function release(){
      if (stopDeclarations) stopDeclarations();
      pending = '';
      owner = '';
      queue = [];
      pendingHeaders = [];
      candidates = [];
      reserved = 0;
      assets = styles = pages = xmls = loads = files = wholes = docs = 0;
      pieced = told = locked = false;
      inspect = false;
      active.forEach(function(finish){ finish(); });
      if (observer && observer.disconnect) observer.disconnect();
      observer = null;
      seen = {};
      reported = {};
      played = {};
      lists = [];
      listed = {};
      named = {};
      total = nameReads = 0;
      reading = false;
      blobSent = false;
      earlyBlob = false;
    }
    h.onmessage = function(event){
      var generation = event.data;
      if (typeof generation !== 'string') return;
      if (generation.indexOf('withdraw:') === 0) {
        if (generation === 'withdraw:' + owner && stopDeclarations) stopDeclarations();
        return;
      }
      if (generation.indexOf('declare:') === 0) {
        var prefix = 'declare:' + owner + ':';
        if (detached || !owner || '$obj' !== '$PAGE_OBJECT' || window === window.top || generation.indexOf(prefix) !== 0) return;
        var grant = generation.slice(prefix.length);
        if (grant.length === 36 && /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}/i.test(grant)) declare(grant);
        return;
      }
      if (owner && generation === 'suspend:' + owner) {
        inspect = false;
        queue = queue.filter(function(job){ return !job.body; });
        active.forEach(function(finish){ if (finish.body) finish(); });
        reading = false;
        return;
      }
      if (typeof generation === 'string' && generation.indexOf('history:') === 0) {
        // A surviving child cannot observe the parent's change. Do not trust pre-bind evidence.
        if (first && routeStart === null) {
          first = false;
          earlyBlob = false;
        }
        generation = generation.slice(8);
      }
      if (typeof generation === 'string' && generation.indexOf('bind:') === 0) {
        var end = generation.indexOf(':', 5);
        if (window !== window.top || end < 6 || generation.slice(end + 1) !== route(window.location.href)) return;
        var proposed = generation.slice(5, end);
        if (detached || proposed === owner) return;
        // Addresses repeat. Both Android's document and this frame's visit must still match.
        pending = 'confirm:' + proposed + ':' + visit;
        try { post.call(h, pending); } catch (_) { pending = ''; }
        return;
      }
      if (typeof generation === 'string' && generation.indexOf('confirm:') === 0) {
        if (generation !== pending) return;
        generation = pending.split(':')[1];
        pending = '';
      }
      if (typeof generation === 'string' && generation.indexOf('inspect:') === 0) {
        if (owner && blobSent && generation === 'inspect:' + owner) { inspect = true; drain(); read(); }
        return;
      }
      if (detached || typeof generation !== 'string' || !generation || generation === owner) return;
      var pendingBlob = first && earlyBlob;
      release();
      owner = generation;
      var recover = routeStart !== null;
      since = recover ? routeStart : (first ? 0 : performance.now());
      routeStart = null;
      // Resource timing spans SPA routes. Replay the buffer only on the initial binding.
      if (typeof PerformanceObserver === 'function') {
        observer = new PerformanceObserver(function(l){ check(l.getEntries(), generation); });
        observer.observe({ type: 'resource', buffered: first });
      }
      first = false;
      // Only the top frame knows the route boundary. Recover loads completed before the new binding.
      if (recover && window.performance && window.performance.getEntriesByType) {
        check(window.performance.getEntriesByType('resource').filter(function(e){
          return e.startTime >= since;
        }), generation);
      }
      if (pendingBlob) notifyBlob();
      // A player goes on through an address change. The app forgot it, so this frame says so again.
      if (playing) playing.again();
    };
    window.addEventListener('pagehide', function(event){
      if (!event.isTrusted || detached) return;
      detached = true;
      visit++;
      routeStart = null;
      release();
      send({ gone: true });
    }, true);
    window.addEventListener('pageshow', function(event){
      if (!event.isTrusted || !event.persisted || !detached) return;
      detached = false;
      send({ ready: true });
    }, true);
    send({ ready: true });
    function notifyBlob(){
      blobSent = true;
      send({ t: 'b', n: owner });
    }
    function media(ev){
      if (playing) playing.follow(ev);
      var v = ev.target;
      if (detached || blobSent || !v || (v.tagName !== 'VIDEO' && v.tagName !== 'AUDIO')) return;
      if (!/^blob:/i.test(String(v.currentSrc || v.src || ''))) return;
      if (owner) notifyBlob();
      else if (first) earlyBlob = true;
    }
    document.addEventListener('loadedmetadata', media, true);
    document.addEventListener('play', media, true);
    ${playing(obj)}
  } catch (e) {}
})();
"""

    /** Validates one message. Null when it is too big, not JSON or holds nothing usable. */
    fun parse(data: String?, documentId: String): SniffMessage? {
        if (data == null || data.length > MAX_MESSAGE_CHARS) return null
        val o = try { JSONObject(data) } catch (_: Exception) { return null }
        if (documentId.isEmpty() || o.opt("n") != documentId) return null
        return when (o.optString("t")) {
            "b" -> SniffMessage(null, null, true)
            "v", "a" -> {
                val url = o.optString("u", "")
                if (url.length > PageScan.MAX_URL_CHARS || FoundClassifier.normalize(url) == null) return null
                SniffMessage(url, null, false, if (o.optString("t") == "a") "audio" else "video")
            }
            "c" -> {
                val url = o.optString("u", "")
                if (url.length > PageScan.MAX_URL_CHARS || FoundClassifier.normalize(url) == null) return null
                SniffMessage(url, PageScan.PDF_MIME, false, "pdf")
            }
            "p" -> {
                val urls = o.optJSONArray("u") ?: return null
                val streams = o.optJSONArray("s") ?: return null
                if (urls.length() + streams.length() > MAX_PLAYING_URLS) return null
                SniffMessage(null, null, false, playing = Playing(addresses(urls) ?: return null, addresses(streams) ?: return null))
            }
            "l" -> {
                val url = o.optString("u", "")
                val names = o.optJSONArray("l") ?: return null
                if (url.length > PageScan.MAX_URL_CHARS || FoundClassifier.normalize(url) == null || names.length() > MAX_NAMES) return null
                SniffMessage(url, null, false, names = addresses(names) ?: return null)
            }
            "m" -> {
                val url = o.optString("u", "")
                val mime = o.optString("m", "")
                if (url.isEmpty() || url.length > PageScan.MAX_URL_CHARS || mime.isEmpty() || mime.length > 100) return null
                if (FoundClassifier.classifyByMime(url, mime) == null) return null
                SniffMessage(url, mime, false)
            }
            "d" -> SniffMessage(null, null, false, piece = true, locked = o.optInt("x") == 1)
            "f" -> {
                val url = o.optString("u", "")
                val mime = o.optString("m", "")
                val size = o.optLong("z", -1L)
                if (url.length > PageScan.MAX_URL_CHARS || size < 0 || FoundClassifier.classifyWhole(url, mime) == null) return null
                SniffMessage(url, mime, false, whole = size)
            }
            else -> null
        }
    }

    /** Null when something in [list] is not text. An address no row can have is left out. */
    private fun addresses(list: JSONArray): Set<String>? {
        val out = LinkedHashSet<String>()
        for (i in 0 until list.length()) {
            val raw = list.opt(i) as? String ?: return null
            if (raw.length <= PageScan.MAX_URL_CHARS && FoundClassifier.normalize(raw) != null) out.add(raw)
        }
        return out
    }

    /**
     * The Referer a found playlist is fetched with. When Maglev saw the playlist's own request ([seen] not null) it is
     * exactly what that request carried, and null when it carried none (a no-referrer page): nothing is made up.
     * Otherwise only the origin of the frame that fetched it ([senderOrigin], as the WebView reported it), never the
     * frame's full address: the page's referrer policy is unknown here, and the origin is the least any policy
     * but no-referrer sends. With no usable origin it is the page.
     */
    fun refererFor(seen: SeenHeaders?, senderOrigin: String?, pageUrl: String): String? {
        if (seen != null) return seen.referer
        val origin = senderOrigin?.trim()?.trimEnd('/')?.lowercase()?.takeIf { FoundClassifier.normalize(it) != null }
            ?: return pageUrl
        return "$origin/"
    }
}

/**
 * The one object the page can call. It has ONE method that takes a JSON string and hands it to [sink]; the sink
 * validates it with [PageScan.parse]. Nothing else is exposed.
 */
class PageScanBridge(private val sink: (String) -> Unit) {
    @JavascriptInterface
    fun report(json: String?) {
        if (json == null || json.length > PageScan.MAX_REPORT_CHARS) return
        sink(json)
    }
}
