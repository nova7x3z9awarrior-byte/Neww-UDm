package com.maglev.engine.browser

/**
 * When one tab takes cookies from other sites: only on a site with "Allow cookies from other sites" on, or on every site
 * when nothing is blocked. WebView has one switch per tab and reports a page start only after the page's first requests
 * may have left, so the switch moves when a navigation begins and is taken back when no page comes of it.
 *
 * Main thread only, except [lets]. [onChange] sets the tab's switch, [later] runs a task after a number of milliseconds, [now] is the
 * clock it runs by.
 */
internal class SiteCookies(
    private val now: () -> Long,
    private val later: (Long, () -> Unit) -> Unit,
    private val onChange: (Boolean) -> Unit,
) {
    private class Going(val address: String?, val host: String?)
    private class Early(val since: Long)

    // Volatile for [lets]. The list is replaced, never changed.
    @Volatile private var blockAll = true
    @Volatile private var hosts: List<String> = emptyList()
    private var shown: String? = null
    private var going: Going? = null
    // Where the last approved navigation went, kept after its page started.
    private var lastAddress: String? = null

    // Leaving a blocked page for an allowed site opens the switch over the blocked page for a moment. That time is
    // limited, in all until another site is shown, so a site that never answers can't be used to keep it open. Only the
    // time it is open counts: a file or Stop must not use up what the next link needs.
    private var left = LIMIT_MS
    private var early: Early? = null

    /** The tab takes cookies from other sites now. */
    var open = false
        private set

    fun setBlockAll(value: Boolean) {
        blockAll = value
        update()
    }

    fun setHosts(list: List<String>) {
        hosts = list.map { it.trim().lowercase().trim('.') }.filter { it.isNotEmpty() }
        update()
    }

    /** Whether the page at [url] itself may use other sites' cookies, whatever the tab is on its way to. Any thread. */
    fun lets(url: String?): Boolean = !blockAll || allowed(HttpsFirst.hostOf(url))

    /** A navigation Maglev approved is about to start. */
    fun begin(url: String?) {
        lastAddress = url?.let(FoundClassifier::navigationAddress)
        going = Going(lastAddress, HttpsFirst.hostOf(lastAddress))
        update()
    }

    /** The page now in the tab. A navigation begun since then stays on its way. */
    fun shows(url: String?) {
        show(url)
        update()
    }

    /** The page [shows] named is the one the tab was going to, or the page went there by itself. */
    fun started() {
        going = null
        update()
    }

    /** The navigation to [url] is over. When it brought no page, [visible] is the one that stayed. */
    fun ended(url: String?, visible: String?) {
        val address = going?.address ?: return
        if (url != null && address == FoundClassifier.navigationAddress(url)) stopped(visible)
    }

    /** [url] turned out to be a file. Older WebViews report a page start for it all the same, so that is taken back too. */
    fun downloaded(url: String, visible: String?) {
        if (lastAddress == FoundClassifier.navigationAddress(url)) stopped(visible)
    }

    /**
     * Maglev refused the address the server sent the tab on to. WebView reports that end under the refused address, which
     * [ended] doesn't know. Current WebViews report a page start only for a page that came, so the page shown is still
     * the last one [shows] named. Older ones report it before the server answers: there the page that stayed keeps the
     * rule of the site that was refused, without the ten second limit, until the next navigation.
     */
    fun refused() {
        going = null
        update()
    }

    /** Whatever was on its way isn't any more. */
    fun stopped(visible: String?) {
        going = null
        show(visible)
        update()
    }

    private fun show(url: String?) {
        val host = HttpsFirst.hostOf(url)
        if (host == shown) return
        shown = host
        left = LIMIT_MS
        early = null
    }

    /**
     * A site covers itself and everything under it, as in Allowed sites. A host whose subdomains belong to different
     * people (tumblr.com) covers only itself. Mirrors cookieSiteCovers in utils/browser/siteRules.ts.
     */
    private fun allowed(host: String?): Boolean {
        val name = host?.removePrefix("www.") ?: return false
        return hosts.any { name == it || (name.endsWith(".$it") && !RegistrableHost.isShared(it)) }
    }

    private fun update() {
        val to = going
        // On the way from a blocked page to an allowed site.
        val leaving = blockAll && to != null && allowed(to.host) && shown != null && !allowed(shown)
        count(leaving)
        val value = when {
            !blockAll -> true
            to == null -> allowed(shown)
            leaving -> left > 0
            else -> allowed(to.host)
        }
        if (value == open) return
        open = value
        onChange(value)
    }

    /** Runs the clock while the tab is [leaving], and keeps what is left when it isn't. */
    private fun count(leaving: Boolean) {
        val running = early
        if (!leaving) {
            if (running != null) left = (left - (now() - running.since)).coerceAtLeast(0)
            early = null
        } else if (running == null && left > 0) {
            val start = Early(now())
            early = start
            later(left) {
                if (early === start) {
                    early = null
                    left = 0
                    update()
                }
            }
        }
    }

    private companion object {
        const val LIMIT_MS = 10_000L
    }
}
