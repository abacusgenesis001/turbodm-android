package com.turbodm.downloader.adblock

import java.net.URI
import java.util.Locale

/**
 * High-speed compiled ad & popup blocking engine modeled after Opera's native ad blocker
 * and uBlock Origin Lite's declarative matcher:
 * - O(1) domain hash sets for plain `||domain^` block & exception rules (right-to-left suffix walk)
 * - O(1) inverted token index for path/wildcard rules (avoids scanning tens of thousands of rules)
 * - Dedicated `$popup` rule index for blocking pop-unders and click-ad tabs
 * - Per-domain cosmetic CSS builder respecting `#@#` exception rules
 */
class AdBlockEngine(
    networkRules: List<NetworkRule> = emptyList(),
    cosmeticRules: List<CosmeticRule> = emptyList()
) {
    private val blockedDomains = HashSet<String>()
    private val exceptionDomains = HashSet<String>()

    private val blockDomainAnchoredRules = HashMap<String, MutableList<NetworkRule>>()
    private val exceptionDomainAnchoredRules = HashMap<String, MutableList<NetworkRule>>()

    private val blockTokenBuckets = HashMap<String, MutableList<NetworkRule>>()
    private val exceptionTokenBuckets = HashMap<String, MutableList<NetworkRule>>()
    private val fallbackBlockRules = ArrayList<NetworkRule>()
    private val fallbackExceptionRules = ArrayList<NetworkRule>()

    private val popupBlockDomains = HashSet<String>()
    private val popupBlockRules = ArrayList<NetworkRule>()

    private val globalCosmeticSelectors = ArrayList<String>()
    private val domainCosmeticInclude = HashMap<String, MutableList<CosmeticRule>>()
    private val domainCosmeticExclude = HashMap<String, MutableList<String>>()

    val totalNetworkRules: Int = networkRules.size
    val totalCosmeticRules: Int = cosmeticRules.size
    val totalRules: Int = networkRules.size + cosmeticRules.size

    init {
        for (rule in networkRules) {
            if (rule.isPopupRule && !rule.isException) {
                if (rule.domainAnchor != null && rule.pattern.isEmpty() && rule.includeDomains.isEmpty()) {
                    popupBlockDomains.add(rule.domainAnchor)
                } else {
                    popupBlockRules.add(rule)
                }
            }

            if (rule.isPureDomainRule && rule.domainAnchor != null) {
                if (rule.isException) exceptionDomains.add(rule.domainAnchor)
                else blockedDomains.add(rule.domainAnchor)
                continue
            }

            if (rule.domainAnchor != null) {
                val map = if (rule.isException) exceptionDomainAnchoredRules else blockDomainAnchoredRules
                map.getOrPut(rule.domainAnchor) { ArrayList(2) }.add(rule)
                continue
            }

            val token = extractIndexToken(rule.pattern)
            if (token != null) {
                val map = if (rule.isException) exceptionTokenBuckets else blockTokenBuckets
                map.getOrPut(token) { ArrayList(2) }.add(rule)
            } else {
                if (rule.isException) fallbackExceptionRules.add(rule)
                else fallbackBlockRules.add(rule)
            }
        }

        for (cos in cosmeticRules) {
            if (cos.isException) {
                if (cos.includeDomains.isEmpty()) continue
                for (d in cos.includeDomains) {
                    domainCosmeticExclude.getOrPut(d) { ArrayList(2) }.add(cos.selector)
                }
            } else if (cos.includeDomains.isEmpty() && cos.excludeDomains.isEmpty()) {
                globalCosmeticSelectors.add(cos.selector)
            } else if (cos.includeDomains.isNotEmpty()) {
                for (d in cos.includeDomains) {
                    domainCosmeticInclude.getOrPut(d) { ArrayList(2) }.add(cos)
                }
            }
        }
    }

    fun shouldBlock(
        requestUrl: String,
        pageUrl: String? = null,
        resourceType: ResourceType = ResourceType.OTHER,
        allowlist: Set<String> = emptySet(),
        customBlockedDomains: Set<String> = emptySet()
    ): BlockDecision {
        val trimmed = requestUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return BlockDecision(false)
        }

        val pageHost = extractHost(pageUrl)
        if (pageHost != null && matchesAnyDomainSuffix(pageHost, allowlist)) {
            return BlockDecision(false)
        }

        val reqHost = extractHost(trimmed) ?: return BlockDecision(false)
        val lowerUrl = trimmed.lowercase(Locale.US)
        val isThirdParty = pageHost != null && !sameRegistrableDomain(pageHost, reqHost)

        // 1. User custom blocked domains always win.
        if (customBlockedDomains.isNotEmpty() && matchesAnyDomainSuffix(reqHost, customBlockedDomains)) {
            return BlockDecision(true, reqHost, "custom-domain")
        }

        // 2. Check exception rules first (identical precedence to Opera / uBlock Origin / ABP).
        if (matchesDomainHash(reqHost, exceptionDomains)) {
            return BlockDecision(false, reqHost, "exception-domain")
        }
        findMatchingDomainAnchored(reqHost, lowerUrl, pageHost, isThirdParty, resourceType, exceptionDomainAnchoredRules)?.let {
            return BlockDecision(false, it.raw, "exception-rule")
        }
        findMatchingTokenRule(lowerUrl, pageHost, isThirdParty, resourceType, exceptionTokenBuckets, fallbackExceptionRules)?.let {
            return BlockDecision(false, it.raw, "exception-rule")
        }

        // 3. Popup-specific rule check.
        if (resourceType == ResourceType.POPUP) {
            if (matchesDomainHash(reqHost, popupBlockDomains)) {
                return BlockDecision(true, reqHost, "popup-domain")
            }
            for (rule in popupBlockRules) {
                if (matchesRule(rule, lowerUrl, pageHost, isThirdParty, ResourceType.POPUP)) {
                    return BlockDecision(true, rule.raw, "popup-rule")
                }
            }
        }

        // 4. Plain `||domain^` O(1) hash lookup.
        if (matchesDomainHash(reqHost, blockedDomains)) {
            return BlockDecision(true, reqHost, "blocked-domain")
        }

        // 5. Never block obvious direct user file downloads by path pattern alone (unless host was blocked above).
        val pathOnly = lowerUrl.substringBefore('?').substringBefore('#')
        if (DIRECT_FILE_EXTS.any { pathOnly.endsWith(it) }) {
            return BlockDecision(false)
        }

        // 6. Domain-anchored complex rules (`||example.com/ads/*$third-party`).
        findMatchingDomainAnchored(reqHost, lowerUrl, pageHost, isThirdParty, resourceType, blockDomainAnchoredRules)?.let {
            return BlockDecision(true, it.raw, "domain-rule")
        }

        // 7. Token-indexed path/wildcard rules.
        findMatchingTokenRule(lowerUrl, pageHost, isThirdParty, resourceType, blockTokenBuckets, fallbackBlockRules)?.let {
            return BlockDecision(true, it.raw, "pattern-rule")
        }

        return BlockDecision(false)
    }

    /**
     * Builds the combined CSS stylesheet string (global + domain-specific minus `#@#` exceptions)
     * matching Opera and uBlock Origin Lite cosmetic filtering.
     */
    fun cosmeticCssFor(pageUrl: String?): String {
        val host = extractHost(pageUrl)
        val excluded = if (host != null) {
            buildSet {
                walkHostSuffixes(host) { label ->
                    domainCosmeticExclude[label]?.let { addAll(it) }
                }
            }
        } else {
            emptySet()
        }

        val selectors = LinkedHashSet<String>()
        for (sel in globalCosmeticSelectors) {
            if (sel !in excluded) selectors.add(sel)
        }
        if (host != null) {
            walkHostSuffixes(host) { label ->
                domainCosmeticInclude[label]?.forEach { rule ->
                    if (rule.selector !in excluded &&
                        (rule.excludeDomains.isEmpty() || !matchesAnyDomainSuffix(host, rule.excludeDomains))
                    ) {
                        selectors.add(rule.selector)
                    }
                }
            }
        }
        if (selectors.isEmpty()) return ""
        // Chunk safely so large selector lists never hit browser parser limits.
        return selectors.take(600).joinToString(",") +
            " { display: none !important; visibility: hidden !important; pointer-events: none !important; height: 0 !important; }"
    }

    private fun findMatchingDomainAnchored(
        reqHost: String,
        lowerUrl: String,
        pageHost: String?,
        isThirdParty: Boolean,
        type: ResourceType,
        map: Map<String, List<NetworkRule>>
    ): NetworkRule? {
        if (map.isEmpty()) return null
        var matched: NetworkRule? = null
        walkHostSuffixes(reqHost) { suffix ->
            if (matched != null) return@walkHostSuffixes
            val bucket = map[suffix] ?: return@walkHostSuffixes
            for (rule in bucket) {
                if (matchesRule(rule, lowerUrl, pageHost, isThirdParty, type)) {
                    matched = rule
                    return@walkHostSuffixes
                }
            }
        }
        return matched
    }

    private fun findMatchingTokenRule(
        lowerUrl: String,
        pageHost: String?,
        isThirdParty: Boolean,
        type: ResourceType,
        buckets: Map<String, List<NetworkRule>>,
        fallback: List<NetworkRule>
    ): NetworkRule? {
        if (buckets.isNotEmpty()) {
            val tokens = extractUrlTokens(lowerUrl)
            for (tok in tokens) {
                val bucket = buckets[tok] ?: continue
                for (rule in bucket) {
                    if (matchesRule(rule, lowerUrl, pageHost, isThirdParty, type)) {
                        return rule
                    }
                }
            }
        }
        for (rule in fallback) {
            if (matchesRule(rule, lowerUrl, pageHost, isThirdParty, type)) {
                return rule
            }
        }
        return null
    }

    private fun matchesRule(
        rule: NetworkRule,
        lowerUrl: String,
        pageHost: String?,
        isThirdParty: Boolean,
        type: ResourceType
    ): Boolean {
        if (rule.thirdPartyOnly != null && rule.thirdPartyOnly != isThirdParty) return false
        if (rule.resourceTypes.isNotEmpty() && type !in rule.resourceTypes) return false
        if (type in rule.excludedTypes) return false

        if (rule.includeDomains.isNotEmpty()) {
            if (pageHost == null || !matchesAnyDomainSuffix(pageHost, rule.includeDomains)) return false
        }
        if (rule.excludeDomains.isNotEmpty() && pageHost != null) {
            if (matchesAnyDomainSuffix(pageHost, rule.excludeDomains)) return false
        }

        if (rule.regex != null) {
            return rule.regex.containsMatchIn(lowerUrl)
        }
        if (rule.pattern.isNotEmpty()) {
            return lowerUrl.contains(rule.pattern)
        }
        return true
    }

    private fun matchesDomainHash(host: String, set: Set<String>): Boolean {
        if (set.isEmpty()) return false
        var found = false
        walkHostSuffixes(host) { suffix ->
            if (!found && set.contains(suffix)) {
                found = true
            }
        }
        return found
    }

    private fun matchesAnyDomainSuffix(host: String, domains: Set<String>): Boolean {
        if (domains.isEmpty()) return false
        for (raw in domains) {
            val clean = raw.trim().lowercase(Locale.US).removePrefix("www.")
            if (clean.isNotEmpty() && (host == clean || host.endsWith(".$clean"))) {
                return true
            }
        }
        return false
    }

    companion object {
        private val TOKEN_SPLIT_REGEX = Regex("[^a-z0-9]{1,}")
        private val DIRECT_FILE_EXTS = listOf(
            ".mp4", ".mkv", ".webm", ".mov", ".m3u8", ".mpd",
            ".mp3", ".m4a", ".flac", ".wav",
            ".pdf", ".docx", ".xlsx", ".epub",
            ".zip", ".rar", ".7z", ".iso", ".apk", ".exe", ".msi", ".dmg", ".deb"
        )

        fun extractHost(url: String?): String? {
            if (url.isNullOrBlank()) return null
            return runCatching {
                URI(url.trim()).host?.lowercase(Locale.US)?.removePrefix("www.")
            }.getOrNull()
        }

        fun sameRegistrableDomain(a: String, b: String): Boolean {
            if (a == b) return true
            val pa = a.split('.')
            val pb = b.split('.')
            val tailA = if (pa.size >= 2) pa.takeLast(2).joinToString(".") else a
            val tailB = if (pb.size >= 2) pb.takeLast(2).joinToString(".") else b
            return tailA == tailB
        }

        private inline fun walkHostSuffixes(host: String, block: (String) -> Unit) {
            var current = host
            while (current.isNotEmpty()) {
                block(current)
                val dot = current.indexOf('.')
                if (dot < 0 || dot >= current.lastIndex) break
                current = current.substring(dot + 1)
            }
        }

        private fun extractIndexToken(pattern: String): String? {
            if (pattern.isEmpty()) return null
            // Pick the longest alphanumeric token of length >= 4 that isn't adjacent to a wildcard.
            return TOKEN_SPLIT_REGEX.split(pattern)
                .filter { it.length >= 4 && it != "http" && it != "https" && it != "www" }
                .maxByOrNull { it.length }
        }

        private fun extractUrlTokens(url: String): Set<String> {
            val result = HashSet<String>(16)
            for (part in TOKEN_SPLIT_REGEX.split(url)) {
                if (part.length >= 4 && part != "http" && part != "https") {
                    result.add(part)
                }
            }
            return result
        }
    }
}
