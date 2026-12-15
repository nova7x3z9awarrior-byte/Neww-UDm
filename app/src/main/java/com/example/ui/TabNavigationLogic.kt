package com.example.ui

object TabNavigationLogic {

    /**
     * Resolves the remaining tab IDs and the next active tab ID after closing [closingTabId].
     * - Closing the last tab activates the previous tab.
     * - Closing a middle tab activates the next tab.
     * - Closing the first tab activates the next available tab.
     * - Closing the sole tab returns empty list + null active ID so a fresh tab can be created.
     */
    fun resolveTabAfterClose(
        tabIds: List<String>,
        activeTabId: String,
        closingTabId: String
    ): Pair<List<String>, String?> {
        val closingIndex = tabIds.indexOf(closingTabId)
        if (closingIndex == -1) return tabIds to activeTabId
        val remaining = tabIds.filterNot { it == closingTabId }
        if (remaining.isEmpty()) return emptyList<String>() to null

        val nextActiveId = if (activeTabId == closingTabId) {
            val targetIdx = closingIndex.coerceAtMost(remaining.lastIndex)
            remaining[targetIdx]
        } else {
            activeTabId.takeIf { remaining.contains(it) } ?: remaining.first()
        }
        return remaining to nextActiveId
    }

    /**
     * Resolves the next tab ID when the current tab has no backward webpage history left.
     * Priority:
     * 1. Next tab in sequence (activeIndex + 1 .. lastIndex) not yet exhausted.
     * 2. Previous available tab (activeIndex - 1 downTo 0) not yet exhausted.
     * 3. Null if no unvisited tab exists.
     */
    fun resolveNextTabOnBack(
        tabIds: List<String>,
        activeTabId: String,
        exhaustedTabIds: Set<String>
    ): String? {
        if (tabIds.size <= 1) return null
        val currentIdx = tabIds.indexOf(activeTabId)
        if (currentIdx == -1) return null

        for (i in (currentIdx + 1)..tabIds.lastIndex) {
            val candidate = tabIds[i]
            if (!exhaustedTabIds.contains(candidate)) return candidate
        }
        for (i in (currentIdx - 1) downTo 0) {
            val candidate = tabIds[i]
            if (!exhaustedTabIds.contains(candidate)) return candidate
        }
        return null
    }
}
