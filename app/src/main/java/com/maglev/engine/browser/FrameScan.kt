package com.maglev.engine.browser

import org.json.JSONObject

/**
 * The page scan in every frame but the main one, at document start: media a page only shows inside an embedded player
 * (a video in another site's iframe, a JSON-LD `VideoObject`, a playlist address in a script) is known before it plays.
 *
 * Only installed in an isolated world. The main frame keeps its own nonce bridge.
 * A tiny frame can report after a resize. Each document has one item allowance.
 */
object FrameScan {
    /** The web-message object in the isolated world. */
    const val WORLD_OBJECT = "maglevFrameScan"
    /** Items one frame reports. A player that keeps changing its addresses can't flood the bridge. */
    const val MAX_PER_FRAME = 100
    const val MAX_MESSAGE_CHARS = PageScan.MAX_REPORT_CHARS

    private val media = setOf("video", "audio", "meta-video")
    val SCRIPT = script(WORLD_OBJECT)

    private fun script(obj: String) = """
(function(){
  try {
    // The main frame's scan is PageScan's own: it also reports the UA, DRM and blob notes.
    if (window.top === window) return;
    var h = window.$obj;
    if (!h || window.__maglevFrameScan) return;
    window.__maglevFrameScan = 1;
    var send = h.postMessage, J = JSON, stringify = J.stringify, owner = '';
    function report(o) {
      o.n = owner;
      try { send.call(h, stringify.call(J, o)); } catch (e) {}
    }
${PageScan.sources(MAX_PER_FRAME, "", "", frame = true, post = "function post(o){ report(o); }")}
    // A removed iframe cannot report a later DOM mutation. Release its reply channel
    // even if native has already rotated the page nonce for a history change.
    var detached = false;
    window.addEventListener('pagehide', function(event) {
      if (!event.isTrusted || detached) return;
      detached = true;
      owner = '';
      send.call(h, '{"gone":true}');
    }, true);
    window.addEventListener('pageshow', function(event) {
      if (!event.isTrusted || !event.persisted || !detached) return;
      detached = false;
      send.call(h, '{"ready":true}');
    }, true);
    h.onmessage = function(event) {
      if (detached) return;
      var msg = event.data;
      if (!msg || typeof msg !== 'string') return;
      var manual = msg.indexOf('rescan:') === 0;
      if (manual) {
        if (!owner || msg.slice(7) !== owner) return;
      } else {
        if (owner === msg) return;
        owner = msg;
      }
      // The native tracker has been cleared. Rebuild it from the live DOM only.
      // Keep known, count and the script budget for the lifetime of this frame.
      // An older report may still arrive under this nonce. Close a manual scan
      // with the current slots even when no declaration survived.
      forceReport = manual;
      sent = {};
      titled = {};
      typed = {};
      revisit = true;
      scan();
    };
    send.call(h, '{"ready":true}');
  } catch (e) {}
})();
"""

    /** Main-thread registry. Only the WebView reply channel that declared an item can withdraw it. */
    internal class Channels<T : Any>(private val tracker: FoundTracker) : Iterable<T> {
        private val active = mutableSetOf<T>()

        override fun iterator(): Iterator<T> = active.iterator()
        operator fun contains(channel: T): Boolean = channel in active
        fun add(channel: T): Boolean = active.size < 128 && active.add(channel)
        fun clear() = active.clear()

        /** A departing frame can remove a row or change its surviving Referer. */
        fun detach(channel: T): Boolean = active.remove(channel) && tracker.reconcile(channel, emptySet())
    }

    /** Intermediate batches omit live. An empty live set withdraws all of this frame's declarations. */
    data class Report(val entries: List<ScanEntry>, val live: Set<Int>?)

    fun parse(data: String?, nonce: String): Report? {
        if (data == null || data.length > MAX_MESSAGE_CHARS) return null
        val o = try { JSONObject(data) } catch (_: Exception) { return null }
        if (nonce.isEmpty() || o.optString("n") != nonce) return null
        val entries = PageScan.entriesOf(o).take(MAX_PER_FRAME).filter { it.type in media }
        val live = if (o.has("live")) {
            val slots = o.optJSONArray("live") ?: return null
            if (slots.length() > MAX_PER_FRAME) return null
            (0 until slots.length()).map { slots.optInt(it, 0) }.toSet().also { ids ->
                if (ids.any { it !in 1..MAX_PER_FRAME }) return null
            }
        } else null
        if (entries.isEmpty() && live == null) return null
        if (entries.any { it.slot !in 1..MAX_PER_FRAME }) return null
        return Report(entries, live)
    }
}
