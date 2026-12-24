package com.turbodm.downloader.adblock

import java.util.Locale

/**
 * Parses standard EasyList, Adblock Plus, uBlock Origin, and Hosts-file filter syntax
 * into compiled [NetworkRule] and [CosmeticRule] entries.
 */
object FilterListParser {

    data class ParseResult(
        val networkRules: List<NetworkRule>,
        val cosmeticRules: List<CosmeticRule>
    )

    private val HOSTS_LINE_REGEX = Regex("^(?:0\\.0\\.0\\.0|127\\.0\\.0\\.1)\\s+([a-zA-Z0-9.-]+)")
    private val SIMPLE_DOMAIN_REGEX = Regex("^[a-z0-9][a-z0-9.-]*\\.[a-z]{2,}$")

    fun parse(content: String, maxNetworkRules: Int = 120_000, maxCosmeticRules: Int = 25_000): ParseResult {
        val network = ArrayList<NetworkRule>(1024)
        val cosmetic = ArrayList<CosmeticRule>(512)

        content.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("!") || line.startsWith("[")) return@forEach

            // Cosmetic rule: ##selector, domain##selector, domain#@#selector
            val cosIdx = line.indexOf("##")
            val cosExcIdx = if (cosIdx < 0) line.indexOf("#@#") else -1
            if (cosIdx >= 0 || cosExcIdx >= 0) {
                if (cosmetic.size >= maxCosmeticRules) return@forEach
                // Skip extended scriptlet/procedural selectors that aren't valid standard CSS.
                if (line.contains("#?#") || line.contains("#$#") || line.contains("##+js(") ||
                    line.contains(":has(") || line.contains(":has-text(") ||
                    line.contains(":xpath(") || line.contains(":upward(") ||
                    line.contains(":style(") || line.contains(":remove(")
                ) {
                    return@forEach
                }
                parseCosmeticRule(line, cosIdx, cosExcIdx)?.let { cosmetic.add(it) }
                return@forEach
            }

            if (network.size >= maxNetworkRules) return@forEach

            // Hosts file syntax: `0.0.0.0 ad.example.com`
            if (line.startsWith("#")) return@forEach
            if (line.startsWith("0.0.0.0") || line.startsWith("127.0.0.1")) {
                val match = HOSTS_LINE_REGEX.find(line) ?: return@forEach
                val host = match.groupValues[1].lowercase(Locale.US).removePrefix("www.")
                if (host != "localhost" && host.contains('.')) {
                    network.add(
                        NetworkRule(raw = line, isException = false, domainAnchor = host)
                    )
                }
                return@forEach
            }

            // Skip unsupported scriptlet / HTML / header modifiers.
            if (line.contains("#\$#") || line.contains("#%#") || line.contains("##^") || line.contains("\$redirect=")) {
                return@forEach
            }

            parseNetworkRule(line)?.let { network.add(it) }
        }

        return ParseResult(network, cosmetic)
    }

    private fun parseCosmeticRule(line: String, cosIdx: Int, cosExcIdx: Int): CosmeticRule? {
        val isException = cosExcIdx >= 0
        val sepIdx = if (isException) cosExcIdx else cosIdx
        val sepLen = if (isException) 3 else 2

        val domainsPart = line.substring(0, sepIdx).trim()
        val selector = line.substring(sepIdx + sepLen).trim()
        if (selector.isEmpty() || selector.length > 260) return null
        // Reject selectors containing quotes that could break CSS injection safety or unmatched braces.
        if (selector.contains('{') || selector.contains('}') || selector.contains('\n')) return null

        val include = mutableSetOf<String>()
        val exclude = mutableSetOf<String>()
        if (domainsPart.isNotEmpty()) {
            domainsPart.split(',').forEach { raw ->
                val d = raw.trim().lowercase(Locale.US).removePrefix("www.")
                if (d.startsWith("~") && d.length > 2) {
                    exclude.add(d.substring(1))
                } else if (d.length > 2) {
                    include.add(d)
                }
            }
        }
        return CosmeticRule(
            selector = selector,
            isException = isException,
            includeDomains = include,
            excludeDomains = exclude
        )
    }

    private fun parseNetworkRule(line: String): NetworkRule? {
        var rule = line
        val isException = rule.startsWith("@@")
        if (isException) rule = rule.substring(2)
        if (rule.isEmpty()) return null

        // Skip regex literal rules /.../ for predictability and speed.
        if (rule.startsWith("/") && rule.endsWith("/") && rule.length > 2) return null

        // Split pattern and options on last unescaped '$'
        var optionsStr = ""
        val dollarIdx = rule.lastIndexOf('$')
        if (dollarIdx > 0) {
            val candidateOpts = rule.substring(dollarIdx + 1)
            // Only treat as options if it looks like ABP options (no slashes).
            if (!candidateOpts.contains('/') && !candidateOpts.contains(' ')) {
                optionsStr = candidateOpts
                rule = rule.substring(0, dollarIdx)
            }
        }
        if (rule.length < 3) return null

        var thirdParty: Boolean? = null
        val includeTypes = mutableSetOf<ResourceType>()
        val excludeTypes = mutableSetOf<ResourceType>()
        val includeDomains = mutableSetOf<String>()
        val excludeDomains = mutableSetOf<String>()
        var isPopup = false

        if (optionsStr.isNotEmpty()) {
            for (rawOpt in optionsStr.split(',')) {
                val opt = rawOpt.trim().lowercase(Locale.US)
                if (opt.isEmpty()) continue
                when {
                    opt == "third-party" || opt == "3p" -> thirdParty = true
                    opt == "~third-party" || opt == "first-party" || opt == "1p" -> thirdParty = false
                    opt == "popup" -> {
                        isPopup = true
                        includeTypes.add(ResourceType.POPUP)
                    }
                    opt == "important" || opt == "match-case" || opt == "all" || opt == "badfilter" -> {
                        if (opt == "badfilter") return null
                    }
                    opt.startsWith("domain=") -> {
                        val domainSpec = opt.removePrefix("domain=")
                        for (rawD in domainSpec.split('|')) {
                            val d = rawD.trim().removePrefix("www.")
                            if (d.startsWith("~") && d.length > 2) {
                                excludeDomains.add(d.substring(1))
                            } else if (d.length > 2) {
                                includeDomains.add(d)
                            }
                        }
                    }
                    opt.startsWith("~") -> mapResourceType(opt.substring(1))?.let { excludeTypes.add(it) }
                    opt.contains('=') -> {
                        // Ignore unsupported modifier rules like $csp=, $removeparam=, $rewrite=
                        return null
                    }
                    else -> mapResourceType(opt)?.let { includeTypes.add(it) }
                }
            }
        }

        val endAnchored = rule.endsWith("|") && !rule.endsWith("||")
        if (endAnchored) rule = rule.dropLast(1)

        var domainAnchor: String? = null
        var startAnchored = false
        var pattern = rule

        if (pattern.startsWith("||")) {
            val rest = pattern.substring(2)
            // Extract domain anchor up to first '/', '^', '*', '?', or ':'
            val sepIdx = rest.indexOfFirst { it == '/' || it == '^' || it == '*' || it == '?' || it == ':' }
            val candidateDomain = (if (sepIdx >= 0) rest.substring(0, sepIdx) else rest).lowercase(Locale.US).removePrefix("www.")
            if (SIMPLE_DOMAIN_REGEX.matches(candidateDomain)) {
                domainAnchor = candidateDomain
                val tail = if (sepIdx >= 0) rest.substring(sepIdx) else ""
                // `||example.com^` has zero extra path requirement!
                pattern = if (tail.isEmpty() || tail == "^") "" else tail
            } else {
                pattern = rest
            }
        } else if (pattern.startsWith("|")) {
            startAnchored = true
            pattern = pattern.substring(1)
        }

        pattern = pattern.lowercase(Locale.US)
        val needsRegex = pattern.contains('*') || pattern.contains('^') || startAnchored || endAnchored
        val compiledRegex = if (needsRegex && pattern.isNotEmpty()) {
            compileAbpPatternToRegex(pattern, startAnchored, endAnchored)
        } else {
            null
        }

        return NetworkRule(
            raw = line,
            isException = isException,
            domainAnchor = domainAnchor,
            startAnchored = startAnchored,
            endAnchored = endAnchored,
            pattern = pattern,
            regex = compiledRegex,
            thirdPartyOnly = thirdParty,
            resourceTypes = includeTypes,
            excludedTypes = excludeTypes,
            includeDomains = includeDomains,
            excludeDomains = excludeDomains,
            isPopupRule = isPopup
        )
    }

    private fun mapResourceType(name: String): ResourceType? = when (name) {
        "script" -> ResourceType.SCRIPT
        "image" -> ResourceType.IMAGE
        "stylesheet" -> ResourceType.STYLESHEET
        "subdocument", "frame" -> ResourceType.SUBDOCUMENT
        "xmlhttprequest", "xhr" -> ResourceType.XMLHTTPREQUEST
        "media" -> ResourceType.MEDIA
        "font" -> ResourceType.FONT
        "document", "doc" -> ResourceType.DOCUMENT
        "popup" -> ResourceType.POPUP
        "other" -> ResourceType.OTHER
        else -> null
    }

    private fun compileAbpPatternToRegex(
        pattern: String,
        startAnchored: Boolean,
        endAnchored: Boolean
    ): Regex? {
        return runCatching {
            val sb = StringBuilder()
            if (startAnchored) sb.append('^')
            for (ch in pattern) {
                when (ch) {
                    '*' -> sb.append(".*")
                    '^' -> sb.append("(?:[^a-zA-Z0-9_.%-]|$)")
                    '.', '+', '?', '(', ')', '[', ']', '{', '}', '|', '\\', '$' -> {
                        sb.append('\\').append(ch)
                    }
                    else -> sb.append(ch)
                }
            }
            if (endAnchored) sb.append('$')
            Regex(sb.toString())
        }.getOrNull()
    }
}
