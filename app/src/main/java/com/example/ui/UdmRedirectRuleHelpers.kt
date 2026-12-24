package com.example.ui

import com.example.data.preferences.UdmSettings

/**
 * Pure helper functions for normalizing redirect rule domains, merging persisted
 * and session redirect maps, and producing updated [UdmSettings] snapshots.
 */
internal object UdmRedirectRuleHelpers {
    fun normalizeRuleDomain(
        raw: String,
        allowWildcard: Boolean = false,
        extractBaseDomain: (String) -> String
    ): String? {
        val trimmed = raw.trim().lowercase()
        if (trimmed.isBlank()) return if (allowWildcard) "*" else null
        if (allowWildcard && trimmed == "*") return "*"
        val noScheme = trimmed.removePrefix("https://").removePrefix("http://")
            .substringBefore('/').substringBefore('?').substringBefore(':')
            .removePrefix("www.")
        if (noScheme.isBlank() || !noScheme.contains('.')) return null
        return extractBaseDomain(noScheme).ifBlank { noScheme }
    }

    fun mergePairs(
        persisted: Map<String, Set<String>>,
        session: Map<String, Set<String>>
    ): Map<String, Set<String>> {
        if (session.isEmpty()) return persisted
        val merged = persisted.mapValues { it.value.toMutableSet() }.toMutableMap()
        session.forEach { (src, targets) ->
            merged.getOrPut(src) { mutableSetOf() }.addAll(targets)
        }
        return merged
    }

    fun applyAddRule(
        settings: UdmSettings,
        src: String,
        dst: String,
        allow: Boolean
    ): UdmSettings {
        return if (src == "*") {
            val newAllowed = (settings.allowedRedirectDomains.filterNot { it == dst } +
                if (allow) listOf(dst) else emptyList()).distinct()
            val newBlocked = (settings.blockedRedirectDomains.filterNot { it == dst } +
                if (!allow) listOf(dst) else emptyList()).distinct()
            settings.copy(allowedRedirectDomains = newAllowed, blockedRedirectDomains = newBlocked)
        } else {
            val allowedMap = settings.allowedRedirectPairs.mapValues { it.value.toMutableSet() }.toMutableMap()
            val blockedMap = settings.blockedRedirectPairs.mapValues { it.value.toMutableSet() }.toMutableMap()
            if (allow) {
                blockedMap[src]?.remove(dst)
                if (blockedMap[src]?.isEmpty() == true) blockedMap.remove(src)
                allowedMap.getOrPut(src) { mutableSetOf() }.add(dst)
            } else {
                allowedMap[src]?.remove(dst)
                if (allowedMap[src]?.isEmpty() == true) allowedMap.remove(src)
                blockedMap.getOrPut(src) { mutableSetOf() }.add(dst)
            }
            settings.copy(
                allowedRedirectPairs = allowedMap.mapValues { it.value.toSet() },
                blockedRedirectPairs = blockedMap.mapValues { it.value.toSet() }
            )
        }
    }

    fun applyRemoveRule(
        settings: UdmSettings,
        src: String,
        target: String,
        allow: Boolean
    ): UdmSettings {
        return if (src == "*") {
            if (allow) settings.copy(allowedRedirectDomains = settings.allowedRedirectDomains - target)
            else settings.copy(blockedRedirectDomains = settings.blockedRedirectDomains - target)
        } else {
            val map = (if (allow) settings.allowedRedirectPairs else settings.blockedRedirectPairs)
                .mapValues { it.value.toMutableSet() }.toMutableMap()
            map[src]?.remove(target)
            if (map[src]?.isEmpty() == true) map.remove(src)
            if (allow) settings.copy(allowedRedirectPairs = map.mapValues { it.value.toSet() })
            else settings.copy(blockedRedirectPairs = map.mapValues { it.value.toSet() })
        }
    }
}
