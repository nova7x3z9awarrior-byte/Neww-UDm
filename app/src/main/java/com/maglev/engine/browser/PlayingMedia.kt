package com.maglev.engine.browser

/** What plays: files a player opened by address ([urls]), and the HLS playlists its media-source players hold ([streams]). */
data class Playing(val urls: Set<String> = emptySet(), val streams: Set<String> = emptySet())

/**
 * What each frame of the page said last. Only a frame's own message changes its entry, so a request, or a player in
 * another frame, can neither move a mark nor clear it. Main thread.
 */
internal class PlayingFrames<F : Any> {
    private val frames = LinkedHashMap<F, Playing>()
    private var handedOver = Playing()

    fun report(frame: F, now: Playing) {
        if (now == Playing()) frames.remove(frame) else frames[frame] = now
    }

    /** The frame was removed or opened another document. What it played went with it. */
    fun gone(frame: F) {
        frames.remove(frame)
    }

    /** The document was replaced. The app drops marks of another document itself. */
    fun clear() {
        frames.clear()
        handedOver = Playing()
    }

    /** Everything that plays, or null when that is what the app was told last. */
    fun change(): Playing? {
        val all = Playing(
            frames.values.flatMap { it.urls }.take(MAX_TOLD).toSet(),
            frames.values.flatMap { it.streams }.take(MAX_TOLD).toSet(),
        )
        if (all == handedOver) return null
        handedOver = all
        return all
    }

    private companion object {
        const val MAX_TOLD = 40
    }
}
