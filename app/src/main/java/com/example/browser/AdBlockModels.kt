package com.example.browser

enum class BlockVerdict {
    ALLOW,
    BLOCK_AD,
    BLOCK_TRACKER,
    BLOCK_POPUP
}

enum class NavigationVerdict {
    ALLOW,
    BLOCK,
    ASK
}

enum class ResourceType {
    DOCUMENT,
    SCRIPT,
    SUBDOCUMENT,
    IMAGE,
    XHR,
    STYLESHEET,
    FONT,
    MEDIA,
    OTHER
}

data class ThreatAssessment(
    val score: Int,
    val reasons: List<String> = emptyList(),
    val unwrappedUrl: String? = null
) {
    val isHighRisk: Boolean get() = score >= 70
}

data class FilterUpdateState(
    val isUpdating: Boolean = false,
    val lastUpdatedMs: Long = 0L,
    val statusText: String = "Bundled offline rules"
)

internal data class UrlPatternRule(
    val pattern: String,
    val regex: Regex? = null,
    val literalHint: String? = null,
    val hostRule: String? = null,
    val thirdPartyOnly: Boolean = false,
    val firstPartyOnly: Boolean = false,
    val popupAllowed: Boolean = false,
    val allowedTypes: Set<ResourceType> = emptySet(),
    val excludedTypes: Set<ResourceType> = emptySet(),
    val domainsInclude: Set<String> = emptySet(),
    val domainsExclude: Set<String> = emptySet()
)

internal data class BadfilterRule(
    val pattern: String,
    val hostRule: String? = null,
    val isSimpleHost: Boolean = false,
    val thirdPartyOnly: Boolean = false,
    val firstPartyOnly: Boolean = false,
    val popupAllowed: Boolean = false,
    val allowedTypes: Set<ResourceType> = emptySet(),
    val excludedTypes: Set<ResourceType> = emptySet(),
    val domainsInclude: Set<String> = emptySet(),
    val domainsExclude: Set<String> = emptySet()
)

internal class FilterBucket {
    val domains: MutableSet<String> = hashSetOf()
    val thirdPartyDomains: MutableSet<String> = hashSetOf()
    val popupDomains: MutableSet<String> = hashSetOf()
    val thirdPartyPopupDomains: MutableSet<String> = hashSetOf()
    val documentDomains: MutableSet<String> = hashSetOf()
    val exceptionDomains: MutableSet<String> = hashSetOf()
    val cosmeticExceptionHosts: MutableSet<String> = hashSetOf()
    val urlRules: MutableList<UrlPatternRule> = mutableListOf()
    val exceptionUrlRules: MutableList<UrlPatternRule> = mutableListOf()
    val badfilterRules: MutableList<BadfilterRule> = mutableListOf()
    val cosmeticSelectors: MutableSet<String> = linkedSetOf()
    val cosmeticExceptions: MutableSet<String> = linkedSetOf()
    val domainCosmetics: MutableMap<String, MutableSet<String>> = hashMapOf()
    val cosmeticDomainExceptions: MutableMap<String, MutableSet<String>> = hashMapOf()
    val cosmeticNegatedSelectors: MutableMap<String, MutableSet<String>> = hashMapOf()
    val removeParams: MutableSet<String> = hashSetOf()
    val domainRemoveParams: MutableMap<String, MutableSet<String>> = hashMapOf()
    val removeParamExceptions: MutableSet<String> = hashSetOf()
    val domainRemoveParamExceptions: MutableMap<String, MutableSet<String>> = hashMapOf()

    fun totalRules(): Int =
        domains.size +
            thirdPartyDomains.size +
            popupDomains.size +
            thirdPartyPopupDomains.size +
            documentDomains.size +
            exceptionDomains.size +
            cosmeticExceptionHosts.size +
            urlRules.size +
            exceptionUrlRules.size +
            cosmeticSelectors.size +
            cosmeticExceptions.size +
            domainCosmetics.values.sumOf { it.size } +
            cosmeticDomainExceptions.values.sumOf { it.size } +
            removeParams.size +
            domainRemoveParams.values.sumOf { it.size }
}

internal data class CompiledSnapshot(
    val buckets: Map<String, FilterBucket>,
    val compiledAtMs: Long = System.currentTimeMillis()
)
