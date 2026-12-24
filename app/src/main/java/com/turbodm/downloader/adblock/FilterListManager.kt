package com.turbodm.downloader.adblock

import android.content.Context
import android.content.SharedPreferences
import com.turbodm.downloader.sniffer.AdBlocker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

/**
 * Manages built-in bundled filter rules (Peter Lowe's List, uBlock Quick Fixes, Popups & Cosmetic)
 * plus live-updating official EasyList, EasyPrivacy, and uBlock Origin filter subscriptions.
 */
class FilterListManager(
    private val context: Context,
    private val client: OkHttpClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheDir = File(context.filesDir, "adblock").apply { mkdirs() }
    private val prefs: SharedPreferences = context.getSharedPreferences("turbodm_adblock_lists", Context.MODE_PRIVATE)

    private val defaultSources = listOf(
        FilterListSource(
            id = "builtin_popups",
            name = "TurboDM Popups & Cosmetic",
            description = "Bundled pop-under, click-ad, video-ad & banner rules",
            url = "",
            enabled = true,
            builtIn = true
        ),
        FilterListSource(
            id = "peter_lowe",
            name = "Peter Lowe's Ad & Tracking List",
            description = "Classic Opera / uBOL core ad & tracker domain blocklist",
            url = "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=0",
            enabled = true
        ),
        FilterListSource(
            id = "ubo_quick_fixes",
            name = "uBlock Origin Quick Fixes",
            description = "Official uBO rapid fixes for video & pop-up ads",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/quick-fixes.txt",
            enabled = true
        ),
        FilterListSource(
            id = "easylist",
            name = "EasyList",
            description = "Primary Opera/Adblock/uBO global ad & cosmetic filter list",
            url = "https://easylist.to/easylist/easylist.txt",
            enabled = true
        ),
        FilterListSource(
            id = "easyprivacy",
            name = "EasyPrivacy",
            description = "Blocks invisible trackers, beacons & click-tracking scripts",
            url = "https://easylist.to/easylist/easyprivacy.txt",
            enabled = true
        ),
        FilterListSource(
            id = "ubo_filters",
            name = "uBlock Origin Filters",
            description = "Official uBO anti-adblock, popup & nuisance filter rules",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters.txt",
            enabled = true
        ),
        FilterListSource(
            id = "ubo_badware",
            name = "uBlock Origin Badware Risks",
            description = "Blocks malicious redirectors & deceptive download popups",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/badware.txt",
            enabled = true
        )
    )

    private val _lists = MutableStateFlow(loadInitialSources())
    val lists: StateFlow<List<FilterListSource>> = _lists.asStateFlow()

    private val _totalRules = MutableStateFlow(0)
    val totalRules: StateFlow<Int> = _totalRules.asStateFlow()

    private val _isUpdating = MutableStateFlow(false)
    val isUpdating: StateFlow<Boolean> = _isUpdating.asStateFlow()

    private val _lastUpdateMessage = MutableStateFlow<String?>(null)
    val lastUpdateMessage: StateFlow<String?> = _lastUpdateMessage.asStateFlow()

    init {
        scope.launch {
            compileActiveEngine()
            // Automatically refresh remote subscriptions if never updated or older than 24 hours.
            val lastGlobalUpdate = prefs.getLong("last_global_update", 0L)
            val stale = System.currentTimeMillis() - lastGlobalUpdate > UPDATE_INTERVAL_MS
            if (stale) {
                updateAllLists()
            }
        }
    }

    private fun loadInitialSources(): List<FilterListSource> = defaultSources.map { src ->
        val enabled = prefs.getBoolean("enabled_${src.id}", src.enabled)
        val updated = prefs.getLong("updated_${src.id}", 0L)
        val count = prefs.getInt("count_${src.id}", 0)
        src.copy(enabled = enabled, lastUpdatedAt = updated, ruleCount = count)
    }

    fun toggleList(id: String, enabled: Boolean) {
        prefs.edit().putBoolean("enabled_$id", enabled).apply()
        _lists.value = _lists.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
        scope.launch { compileActiveEngine() }
    }

    suspend fun updateAllLists(): Int = withContext(Dispatchers.IO) {
        if (_isUpdating.value) return@withContext _totalRules.value
        _isUpdating.value = true
        _lastUpdateMessage.value = "Updating filter lists..."
        var updatedLists = 0
        var failedLists = 0

        try {
            val current = _lists.value.toMutableList()
            for (i in current.indices) {
                val src = current[i]
                if (!src.enabled || src.builtIn || src.url.isBlank()) continue
                val ok = downloadList(src.id, src.url)
                if (ok) {
                    val now = System.currentTimeMillis()
                    prefs.edit().putLong("updated_${src.id}", now).apply()
                    current[i] = src.copy(lastUpdatedAt = now)
                    updatedLists++
                } else {
                    failedLists++
                }
            }
            _lists.value = current
            val total = compileActiveEngine()
            prefs.edit().putLong("last_global_update", System.currentTimeMillis()).apply()
            _lastUpdateMessage.value = when {
                updatedLists > 0 && failedLists == 0 -> "Updated $updatedLists lists ($total rules)"
                updatedLists > 0 -> "Updated $updatedLists lists ($failedLists failed) • $total rules"
                else -> "Using cached/bundled lists ($total rules)"
            }
            total
        } finally {
            _isUpdating.value = false
        }
    }

    private fun downloadList(id: String, url: String): Boolean {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "TurboDM/1.3.0 (Android AdBlock Engine)")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val body = resp.body?.string() ?: return@use false
                if (body.length < 200) return@use false
                val target = File(cacheDir, "$id.txt")
                val tmp = File(cacheDir, "$id.txt.tmp")
                tmp.writeText(body, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(body, Charsets.UTF_8)
                    tmp.delete()
                }
                true
            }
        }.getOrDefault(false)
    }

    private fun readListContent(id: String): String {
        val cached = File(cacheDir, "$id.txt")
        if (cached.exists() && cached.length() > 100L) {
            return runCatching { cached.readText(Charsets.UTF_8) }.getOrDefault("")
        }
        // Fallback to bundled assets for instant offline blocking on first launch.
        val assetPath = when (id) {
            "builtin_popups" -> "adblock/popups_cosmetic.txt"
            "peter_lowe" -> "adblock/peter_lowe.txt"
            "ubo_quick_fixes" -> "adblock/ubo_quick_fixes.txt"
            else -> return ""
        }
        return runCatching {
            context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("")
    }

    private fun compileActiveEngine(): Int {
        val allNetwork = ArrayList<NetworkRule>(16_384)
        val allCosmetic = ArrayList<CosmeticRule>(4_096)
        val updatedSources = _lists.value.toMutableList()

        for (i in updatedSources.indices) {
            val src = updatedSources[i]
            if (!src.enabled) continue
            val content = readListContent(src.id)
            if (content.isEmpty()) continue

            val parsed = FilterListParser.parse(content)
            val count = parsed.networkRules.size + parsed.cosmeticRules.size
            allNetwork.addAll(parsed.networkRules)
            allCosmetic.addAll(parsed.cosmeticRules)

            prefs.edit().putInt("count_${src.id}", count).apply()
            updatedSources[i] = src.copy(ruleCount = count)
        }

        val engine = AdBlockEngine(allNetwork, allCosmetic)
        AdBlocker.installEngine(engine)
        _lists.value = updatedSources
        _totalRules.value = engine.totalRules
        return engine.totalRules
    }

    companion object {
        private const val UPDATE_INTERVAL_MS = 24L * 60L * 60L * 1000L // 24 hours
    }
}
