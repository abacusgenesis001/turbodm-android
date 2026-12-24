package com.turbodm.downloader.adblock

enum class ResourceType {
    DOCUMENT,
    SUBDOCUMENT,
    SCRIPT,
    IMAGE,
    STYLESHEET,
    XMLHTTPREQUEST,
    MEDIA,
    FONT,
    POPUP,
    OTHER
}

data class NetworkRule(
    val raw: String,
    val isException: Boolean,
    val domainAnchor: String? = null, // e.g. from `||example.com^`
    val startAnchored: Boolean = false,
    val endAnchored: Boolean = false,
    val pattern: String = "", // lowercased pattern (empty if pure domain rule)
    val regex: Regex? = null,
    val thirdPartyOnly: Boolean? = null, // true=$third-party, false=$~third-party, null=any
    val resourceTypes: Set<ResourceType> = emptySet(), // empty = all types
    val excludedTypes: Set<ResourceType> = emptySet(),
    val includeDomains: Set<String> = emptySet(),
    val excludeDomains: Set<String> = emptySet(),
    val isPopupRule: Boolean = false
) {
    val isPureDomainRule: Boolean
        get() = domainAnchor != null &&
            pattern.isEmpty() &&
            regex == null &&
            thirdPartyOnly == null &&
            resourceTypes.isEmpty() &&
            excludedTypes.isEmpty() &&
            includeDomains.isEmpty() &&
            excludeDomains.isEmpty() &&
            !isPopupRule
}

data class CosmeticRule(
    val selector: String,
    val isException: Boolean = false,
    val includeDomains: Set<String> = emptySet(),
    val excludeDomains: Set<String> = emptySet()
)

data class FilterListSource(
    val id: String,
    val name: String,
    val description: String,
    val url: String,
    val enabled: Boolean = true,
    val ruleCount: Int = 0,
    val lastUpdatedAt: Long = 0L,
    val builtIn: Boolean = false
)

data class BlockDecision(
    val blocked: Boolean,
    val matchedRule: String? = null,
    val reason: String? = null
)
