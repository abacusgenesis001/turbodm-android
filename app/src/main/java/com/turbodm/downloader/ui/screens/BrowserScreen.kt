package com.turbodm.downloader.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.ChromeReaderMode
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FindInPage
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.turbodm.downloader.adblock.AdBlockScriptlets
import com.turbodm.downloader.adblock.FilterListManager
import com.turbodm.downloader.adblock.ResourceType
import com.turbodm.downloader.browser.BrowserBookmark
import com.turbodm.downloader.browser.BrowserRepository
import com.turbodm.downloader.browser.BrowserTab
import com.turbodm.downloader.browser.HistoryEntry
import com.turbodm.downloader.browser.ReaderArticle
import com.turbodm.downloader.data.AppSettings
import com.turbodm.downloader.data.DetectedMedia
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.sniffer.AdBlocker
import com.turbodm.downloader.sniffer.MediaSniffer
import com.turbodm.downloader.ui.components.BookmarksSheet
import com.turbodm.downloader.ui.components.HistorySheet
import com.turbodm.downloader.ui.components.ReaderModeSheet
import com.turbodm.downloader.ui.components.ShieldProtectionSheet
import com.turbodm.downloader.ui.components.TabSwitcherSheet
import com.turbodm.downloader.ui.theme.AmberPause
import com.turbodm.downloader.ui.theme.CoralError
import com.turbodm.downloader.ui.theme.CyanPrimary
import com.turbodm.downloader.ui.theme.EmeraldDone
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private val PrivatePurple = Color(0xFFA855F7)

@OptIn(ExperimentalLayoutApi::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    isVisible: Boolean,
    settings: AppSettings,
    browserRepository: BrowserRepository,
    filterListManager: FilterListManager,
    detectedMedia: List<DetectedMedia>,
    pendingExternalUrl: String? = null,
    onExternalUrlConsumed: () -> Unit = {},
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onMediaDetected: (DetectedMedia) -> Unit,
    onDownloadIntercepted: (url: String, fileName: String?, mimeType: String?, contentLength: Long, headers: Map<String, String>) -> Unit,
    onOpenDetectedSheet: () -> Unit
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val latestSettings by rememberUpdatedState(settings)

    val filterLists by filterListManager.lists.collectAsState()
    val activeRuleCount by filterListManager.totalRules.collectAsState()
    val isUpdatingLists by filterListManager.isUpdating.collectAsState()
    val updateMessage by filterListManager.lastUpdateMessage.collectAsState()

    // Tab management state (each tab owns a kept-alive WebView instance).
    val tabs = remember { mutableStateListOf(BrowserTab()) }
    var activeTabId by remember { mutableStateOf(tabs.first().id) }
    val webViews = remember { mutableStateMapOf<String, WebView>() }

    // Persistent bookmarks & history.
    var bookmarks by remember { mutableStateOf(browserRepository.loadBookmarks()) }
    var history by remember { mutableStateOf(browserRepository.loadHistory()) }

    // Address bar & UI sheets state.
    var addressText by remember { mutableStateOf("") }
    var menuExpanded by remember { mutableStateOf(false) }
    var showTabSheet by remember { mutableStateOf(false) }
    var showBookmarksSheet by remember { mutableStateOf(false) }
    var showHistorySheet by remember { mutableStateOf(false) }
    var showShieldSheet by remember { mutableStateOf(false) }
    var readerArticle by remember { mutableStateOf<ReaderArticle?>(null) }

    // Find in page state.
    var showFindBar by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var findActiveIndex by remember { mutableIntStateOf(0) }
    var findTotalMatches by remember { mutableIntStateOf(0) }

    // Fullscreen HTML5 video view.
    var fullscreenVideoView by remember { mutableStateOf<View?>(null) }
    var fullscreenCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }

    val activeTab = tabs.firstOrNull { it.id == activeTabId } ?: tabs.first()
    val activeWebView = webViews[activeTab.id]
    val isBookmarked = activeTab.url.startsWith("http") && bookmarks.any { it.url == activeTab.url }
    val isSiteAllowlisted = AdBlocker.isAllowlisted(activeTab.url, settings.adBlockAllowlist)

    fun updateTab(tabId: String, transform: (BrowserTab) -> BrowserTab) {
        val idx = tabs.indexOfFirst { it.id == tabId }
        if (idx >= 0) {
            tabs[idx] = transform(tabs[idx])
        }
    }

    fun persistBrowserData(nextBookmarks: List<BrowserBookmark> = bookmarks, nextHistory: List<HistoryEntry> = history) {
        bookmarks = nextBookmarks
        history = nextHistory
        browserRepository.save(nextBookmarks, nextHistory)
    }

    fun recordHistory(tab: BrowserTab, url: String, title: String) {
        if (tab.isPrivate || !url.startsWith("http")) return
        val existingTop = history.firstOrNull()
        if (existingTop != null && existingTop.url == url) return
        val next = listOf(HistoryEntry(title = title.ifBlank { url }, url = url)) +
            history.filterNot { it.url == url }
        persistBrowserData(nextHistory = next.take(300))
    }

    fun resolveNavigationInput(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return latestSettings.searchEngine.queryUrlPrefix.substringBefore('?')
        return when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.contains('.') && !trimmed.contains(' ') -> "https://$trimmed"
            else -> latestSettings.searchEngine.queryUrlPrefix +
                URLEncoder.encode(trimmed, StandardCharsets.UTF_8.name())
        }
    }

    fun buildHeadersFor(
        targetUrl: String,
        referer: String?,
        origin: String? = null
    ): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val ua = if (latestSettings.desktopMode) AppSettings.DESKTOP_USER_AGENT else latestSettings.defaultUserAgent
        map["User-Agent"] = ua
        if (!referer.isNullOrBlank() && referer.startsWith("http", ignoreCase = true)) {
            map["Referer"] = referer
        }
        val resolvedOrigin = MediaSniffer.extractOrigin(origin) ?: MediaSniffer.extractOrigin(referer)
        if (!resolvedOrigin.isNullOrBlank()) {
            map["Origin"] = resolvedOrigin
        }
        val cookies = runCatching { CookieManager.getInstance().getCookie(targetUrl) }.getOrNull()
        if (!cookies.isNullOrBlank()) {
            map["Cookie"] = cookies
        }
        return map
    }

    fun reportIfDownloadable(
        tabId: String,
        url: String,
        mime: String? = null,
        title: String? = null,
        forcedFileName: String? = null,
        pageUrl: String? = null,
        allowDisguised: Boolean = false,
        origin: String? = null
    ) {
        if (!latestSettings.autoSniffer) return
        val tab = tabs.firstOrNull { it.id == tabId }
        val ref = pageUrl?.takeIf { it.startsWith("http") } ?: tab?.url
        // Fast check first so we NEVER call CookieManager.getCookie on every JS/CSS/image request!
        val candidate = MediaSniffer.inspect(
            url = url,
            mimeType = mime,
            pageTitle = title?.ifBlank { tab?.title } ?: tab?.title,
            sourcePageUrl = ref,
            headers = emptyMap(),
            suggestedFileName = forcedFileName?.takeIf { it.isNotBlank() },
            forceDownload = !forcedFileName.isNullOrBlank(),
            allowDisguised = allowDisguised,
            checkAdBlock = latestSettings.adBlockEnabled,
            allowlist = latestSettings.adBlockAllowlist
        ) ?: return
        val headers = buildHeadersFor(url, ref, origin)
        mainHandler.post { onMediaDetected(candidate.copy(headers = headers)) }
    }

    fun openNewTab(isPrivate: Boolean, initialUrl: String? = null): BrowserTab {
        val newTab = BrowserTab(
            isPrivate = isPrivate,
            showHome = initialUrl.isNullOrBlank(),
            url = initialUrl.orEmpty(),
            title = if (isPrivate) "Private Tab" else "New Tab"
        )
        tabs.add(newTab)
        activeTabId = newTab.id
        addressText = newTab.url
        return newTab
    }

    fun closeTab(tabId: String) {
        val removedTab = tabs.firstOrNull { it.id == tabId }
        webViews.remove(tabId)?.let { wv ->
            if (removedTab?.isPrivate == true) {
                wv.clearCache(true)
                wv.clearHistory()
                wv.clearFormData()
            }
            wv.destroy()
        }
        tabs.removeAll { it.id == tabId }
        if (tabs.isEmpty()) {
            val replacement = BrowserTab()
            tabs.add(replacement)
            activeTabId = replacement.id
            addressText = ""
        } else if (activeTabId == tabId) {
            val next = tabs.last()
            activeTabId = next.id
            addressText = if (next.showHome) "" else next.url
        }
    }

    fun navigate(input: String, tabId: String = activeTab.id) {
        val url = resolveNavigationInput(input)
        updateTab(tabId) { it.copy(url = url, showHome = false, title = url) }
        if (tabId == activeTabId) addressText = url
        focusManager.clearFocus()
        webViews[tabId]?.loadUrl(url)
    }

    fun createWebViewForTab(tab: BrowserTab): WebView {
        val tabId = tab.id
        return WebView(context).apply {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, !tab.isPrivate)

            this.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                builtInZoomControls = true
                displayZoomControls = false
                setSupportZoom(true)
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = false
                saveFormData = !tab.isPrivate
                useWideViewPort = latestSettings.desktopMode
                loadWithOverviewMode = latestSettings.desktopMode
                userAgentString = if (latestSettings.desktopMode) {
                    AppSettings.DESKTOP_USER_AGENT
                } else {
                    latestSettings.defaultUserAgent
                }
            }

            setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                findActiveIndex = if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0
                findTotalMatches = numberOfMatches
            }

            // Document-start Opera/uBOL scriptlets AND cross-origin iframe video sniffer run
            // BEFORE any page/player script executes (matching desktop IDM's all-frames hook!).
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        this,
                        AdBlockScriptlets.DOCUMENT_START_JS,
                        setOf("*")
                    )
                }
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        this,
                        MediaSniffer.INJECTED_SNIFFER_JS,
                        setOf("*")
                    )
                }
            }

            addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun onMediaFound(url: String, mime: String, title: String, forcedName: String) {
                        reportIfDownloadable(tabId, url, mime, title, forcedName)
                    }

                    @JavascriptInterface
                    fun onMediaFoundEx(
                        url: String,
                        mime: String,
                        title: String,
                        forcedName: String,
                        frameUrl: String,
                        allowDisguised: Boolean
                    ) {
                        reportIfDownloadable(
                            tabId = tabId,
                            url = url,
                            mime = mime,
                            title = title,
                            forcedFileName = forcedName,
                            pageUrl = frameUrl.ifBlank { null },
                            allowDisguised = allowDisguised
                        )
                    }

                    @JavascriptInterface
                    fun onAdBlocked(reason: String, detail: String) {
                        mainHandler.post {
                            updateTab(tabId) { it.copy(blockedCount = it.blockedCount + 1) }
                        }
                    }
                },
                "TurboDMBridge"
            )

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    updateTab(tabId) { it.copy(loadProgress = newProgress) }
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    if (!title.isNullOrBlank()) {
                        updateTab(tabId) { it.copy(title = title) }
                        val live = tabs.firstOrNull { it.id == tabId }
                        if (live != null && live.url.startsWith("http")) {
                            recordHistory(live, live.url, title)
                        }
                    }
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view != null) {
                        fullscreenVideoView = view
                        fullscreenCallback = callback
                    }
                }

                override fun onHideCustomView() {
                    fullscreenVideoView = null
                    fullscreenCallback?.onCustomViewHidden()
                    fullscreenCallback = null
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val liveTab = tabs.firstOrNull { it.id == tabId }
                    val sourceUrl = view?.url ?: liveTab?.url
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false

                    // Inspect popup target URL safely via a lightweight temporary WebView.
                    val popupInspector = WebView(context)
                    popupInspector.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                            val target = req?.url?.toString().orEmpty()
                            val blocked = AdBlocker.shouldBlockPopupNavigation(
                                targetUrl = target,
                                sourcePageUrl = sourceUrl,
                                popupBlockEnabled = latestSettings.popupBlockEnabled,
                                adBlockEnabled = latestSettings.adBlockEnabled,
                                allowlist = latestSettings.adBlockAllowlist,
                                customBlockedDomains = latestSettings.customBlockedDomains
                            )
                            if (blocked) {
                                mainHandler.post {
                                    updateTab(tabId) { it.copy(blockedCount = it.blockedCount + 1) }
                                }
                            } else if (MediaSniffer.inspect(target) != null) {
                                reportIfDownloadable(tabId, target, pageUrl = sourceUrl)
                                mainHandler.post {
                                    onDownloadIntercepted(
                                        target,
                                        FormatUtils.inferFileName(target),
                                        null,
                                        -1L,
                                        buildHeadersFor(target, sourceUrl)
                                    )
                                }
                            } else if (target.startsWith("http")) {
                                mainHandler.post {
                                    val newTab = openNewTab(liveTab?.isPrivate == true, target)
                                    val newWv = createWebViewForTab(newTab)
                                    webViews[newTab.id] = newWv
                                    newWv.loadUrl(target)
                                }
                            }
                            popupInspector.destroy()
                            return true
                        }
                    }
                    transport.webView = popupInspector
                    resultMsg.sendToTarget()
                    return true
                }
            }

            val hasDocStartScript = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

            fun applyCosmeticRules(view: WebView?, pageUrl: String) {
                if (!latestSettings.adBlockEnabled) return
                if (AdBlocker.isAllowlisted(pageUrl, latestSettings.adBlockAllowlist)) return
                if (!hasDocStartScript) {
                    view?.evaluateJavascript(AdBlocker.INJECTED_ADBLOCK_JS, null)
                }
                val css = AdBlocker.cosmeticCssFor(pageUrl)
                if (css.isNotEmpty()) {
                    val escaped = JSONObject.quote(css)
                    view?.evaluateJavascript(
                        "if(window.__turboDmApplyCosmeticCss){window.__turboDmApplyCosmeticCss($escaped);}",
                        null
                    )
                }
            }

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (!url.isNullOrBlank() && url.startsWith("http")) {
                        updateTab(tabId) {
                            it.copy(
                                url = url,
                                showHome = false,
                                canGoBack = view?.canGoBack() == true,
                                canGoForward = view?.canGoForward() == true
                            )
                        }
                        if (tabId == activeTabId) addressText = url
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    updateTab(tabId) {
                        it.copy(
                            canGoBack = view?.canGoBack() == true,
                            canGoForward = view?.canGoForward() == true
                        )
                    }
                    val pageUrl = url ?: return
                    applyCosmeticRules(view, pageUrl)
                    if (latestSettings.autoSniffer && !hasDocStartScript) {
                        view?.evaluateJavascript(MediaSniffer.INJECTED_SNIFFER_JS, null)
                    }
                    tabs.firstOrNull { it.id == tabId }?.let { live ->
                        recordHistory(live, pageUrl, view?.title ?: pageUrl)
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString().orEmpty()
                    if (target.isBlank()) return true

                    val sourceUrl = view?.url
                    val isAdOrRedirect = request?.isForMainFrame == true &&
                        AdBlocker.shouldBlockRequest(
                            requestUrl = target,
                            pageUrl = sourceUrl,
                            enabled = latestSettings.adBlockEnabled,
                            allowlist = latestSettings.adBlockAllowlist,
                            customBlockedDomains = latestSettings.customBlockedDomains,
                            resourceType = ResourceType.DOCUMENT
                        )
                    val isSpamScheme = target.substringBefore(':', "").lowercase() in
                        setOf("intent", "market", "itms", "itms-apps")

                    if (isAdOrRedirect || isSpamScheme) {
                        mainHandler.post {
                            updateTab(tabId) { it.copy(blockedCount = it.blockedCount + 1) }
                        }
                        return true
                    }

                    // Let http/https links navigate normally; downloads hit DownloadListener automatically.
                    return !(target.startsWith("http://") || target.startsWith("https://"))
                }

                override fun onLoadResource(view: WebView?, url: String?) {
                    if (!url.isNullOrBlank()) {
                        reportIfDownloadable(tabId, url, pageUrl = view?.url)
                    }
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val reqUrl = request?.url?.toString() ?: return null
                    val liveTab = tabs.firstOrNull { it.id == tabId }
                    val reqHeaders = request.requestHeaders.orEmpty()
                    val referer = reqHeaders["Referer"] ?: reqHeaders["referer"]
                    val effectivePageUrl = referer?.takeIf { it.startsWith("http") } ?: liveTab?.url

                    val secDest = (reqHeaders["Sec-Fetch-Dest"] ?: reqHeaders["sec-fetch-dest"]).orEmpty().lowercase()
                    val accept = (reqHeaders["Accept"] ?: reqHeaders["accept"]).orEmpty().lowercase()
                    val pathLower = reqUrl.substringBefore('?').substringBefore('#').lowercase()
                    val resType = when {
                        request.isForMainFrame -> ResourceType.DOCUMENT
                        secDest == "iframe" || secDest == "frame" -> ResourceType.SUBDOCUMENT
                        secDest == "script" || pathLower.endsWith(".js") || pathLower.endsWith(".mjs") -> ResourceType.SCRIPT
                        secDest == "image" || accept.startsWith("image/") -> ResourceType.IMAGE
                        secDest == "style" || pathLower.endsWith(".css") -> ResourceType.STYLESHEET
                        secDest == "video" || secDest == "audio" || pathLower.endsWith(".m3u8") || pathLower.endsWith(".mp4") -> ResourceType.MEDIA
                        secDest == "font" || pathLower.endsWith(".woff2") -> ResourceType.FONT
                        reqHeaders["X-Requested-With"] != null || secDest == "empty" -> ResourceType.XMLHTTPREQUEST
                        else -> ResourceType.OTHER
                    }

                    // Layer 1: Compiled Opera/uBOL EasyList + EasyPrivacy + Peter Lowe blocking.
                    if (AdBlocker.shouldBlockRequest(
                            requestUrl = reqUrl,
                            pageUrl = effectivePageUrl,
                            enabled = latestSettings.adBlockEnabled,
                            allowlist = latestSettings.adBlockAllowlist,
                            customBlockedDomains = latestSettings.customBlockedDomains,
                            resourceType = resType
                        )
                    ) {
                        mainHandler.post {
                            updateTab(tabId) { it.copy(blockedCount = it.blockedCount + 1) }
                        }
                        return AdBlocker.emptyBlockedResponse(reqUrl)
                    }

                    // Layer 2: IDM-style universal sniffer checking extensions, Sec-Fetch-Dest, and Accept headers.
                    val hintMime = when {
                        secDest == "video" || accept.contains("video/") -> "video/mp4"
                        secDest == "audio" || accept.contains("audio/") -> "audio/mpeg"
                        else -> null
                    }
                    val originHeader = reqHeaders["Origin"] ?: reqHeaders["origin"]
                    val allowDisguised = secDest == "video" || secDest == "audio"
                    reportIfDownloadable(
                        tabId = tabId,
                        url = reqUrl,
                        mime = hintMime,
                        pageUrl = effectivePageUrl,
                        allowDisguised = allowDisguised,
                        origin = originHeader
                    )
                    return null
                }
            }

            setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
                val liveTab = tabs.firstOrNull { it.id == tabId }
                val headers = buildHeadersFor(url, liveTab?.url).toMutableMap()
                if (!userAgent.isNullOrBlank()) headers["User-Agent"] = userAgent
                val fileName = contentDisposition
                    ?.let { FormatUtils.parseContentDispositionFileName(it) }
                    ?: FormatUtils.inferFileName(url, contentDisposition, mimeType)

                // Also log into universal grabber sheet for convenience.
                reportIfDownloadable(
                    tabId = tabId,
                    url = url,
                    mime = mimeType,
                    forcedFileName = fileName,
                    pageUrl = liveTab?.url
                )
                mainHandler.post {
                    onDownloadIntercepted(url, fileName, mimeType, contentLength, headers)
                }
            }

            if (tab.url.startsWith("http")) {
                loadUrl(tab.url)
            }
        }
    }

    // Open a URL sent from the Add Download dialog's "Open in Browser" button.
    LaunchedEffect(pendingExternalUrl) {
        val extUrl = pendingExternalUrl
        if (!extUrl.isNullOrBlank() && extUrl.startsWith("http")) {
            navigate(extUrl)
            onExternalUrlConsumed()
        }
    }

    // Ensure the active tab always has a WebView ready.
    LaunchedEffect(activeTab.id) {
        if (!webViews.containsKey(activeTab.id)) {
            webViews[activeTab.id] = createWebViewForTab(activeTab)
        }
        addressText = if (activeTab.showHome) "" else activeTab.url
    }

    // Apply desktop mode changes across all open WebViews.
    LaunchedEffect(settings.desktopMode) {
        webViews.values.forEach { wv ->
            wv.settings.userAgentString = if (settings.desktopMode) {
                AppSettings.DESKTOP_USER_AGENT
            } else {
                settings.defaultUserAgent
            }
            wv.settings.useWideViewPort = settings.desktopMode
            wv.settings.loadWithOverviewMode = settings.desktopMode
        }
        if (!activeTab.showHome && activeTab.url.startsWith("http")) {
            activeWebView?.reload()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViews.values.forEach { it.destroy() }
            webViews.clear()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Find-in-page bar (when active)
            if (showFindBar && !activeTab.showHome) {
                Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 4.dp) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = findQuery,
                            onValueChange = { q ->
                                findQuery = q
                                if (q.isNotEmpty()) activeWebView?.findAllAsync(q)
                                else {
                                    activeWebView?.clearMatches()
                                    findActiveIndex = 0
                                    findTotalMatches = 0
                                }
                            },
                            placeholder = { Text("Find in page", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (findTotalMatches > 0) "$findActiveIndex/$findTotalMatches" else "0/0",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 6.dp)
                        )
                        IconButton(onClick = { activeWebView?.findNext(false) }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.KeyboardArrowUp, "Previous match", modifier = Modifier.size(18.dp))
                        }
                        IconButton(onClick = { activeWebView?.findNext(true) }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.KeyboardArrowDown, "Next match", modifier = Modifier.size(18.dp))
                        }
                        IconButton(
                            onClick = {
                                showFindBar = false
                                findQuery = ""
                                activeWebView?.clearMatches()
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(Icons.Default.Close, "Close find", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }

            // Loading progress line at top
            if (!activeTab.showHome && activeTab.loadProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { activeTab.loadProgress / 100f },
                    color = if (activeTab.isPrivate) PrivatePurple else CyanPrimary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.5.dp)
                )
            }

            // Main content viewport (keeps each tab's WebView alive)
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                tabs.forEach { tab ->
                    val wv = webViews[tab.id]
                    if (wv != null) {
                        val showThisWebView = isVisible && tab.id == activeTab.id && !tab.showHome
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { wv },
                            update = { view ->
                                view.visibility = if (showThisWebView) View.VISIBLE else View.GONE
                            }
                        )
                    }
                }

                // Firefox-inspired Home / New Tab screen
                if (activeTab.showHome) {
                    Surface(
                        color = MaterialTheme.colorScheme.background,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(
                                        text = if (activeTab.isPrivate) "Private Browsing" else "TurboDM Browser",
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = if (activeTab.isPrivate) PrivatePurple else MaterialTheme.colorScheme.onBackground
                                    )
                                    Text(
                                        text = "Firefox-style tabs • Ad & click-popup shield • Universal grabber",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = { openNewTab(isPrivate = !activeTab.isPrivate) }) {
                                    Icon(
                                        imageVector = Icons.Default.VisibilityOff,
                                        contentDescription = "New Private Tab",
                                        tint = PrivatePurple
                                    )
                                }
                            }

                            // Home protection status card
                            Surface(
                                color = MaterialTheme.colorScheme.surface,
                                shape = RoundedCornerShape(14.dp),
                                tonalElevation = 1.dp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { showShieldSheet = true }
                            ) {
                                Row(
                                    modifier = Modifier.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Default.Shield,
                                        contentDescription = null,
                                        tint = if (settings.adBlockEnabled) EmeraldDone else CoralError,
                                        modifier = Modifier.size(28.dp)
                                    )
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = if (settings.adBlockEnabled) "Ad & Click-Popup Blocker Active" else "Ad Blocker Paused",
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 13.sp
                                        )
                                        Text(
                                            text = "Blocks ad networks, pop-unders & overlay traps while fetching videos, audio, EXEs/APKs, docs & archives.",
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }

                            // Bookmarks shortcuts grid
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Bookmarks & Shortcuts",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    "Manage",
                                    fontSize = 12.sp,
                                    color = CyanPrimary,
                                    modifier = Modifier.clickable { showBookmarksSheet = true }
                                )
                            }

                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                maxItemsInEachRow = 2
                            ) {
                                bookmarks.take(8).forEach { bm ->
                                    val host = AdBlocker.extractHost(bm.url).orEmpty()
                                    Surface(
                                        color = MaterialTheme.colorScheme.surface,
                                        shape = RoundedCornerShape(12.dp),
                                        tonalElevation = 1.dp,
                                        modifier = Modifier
                                            .fillMaxWidth(0.485f)
                                            .clickable { navigate(bm.url) }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                Icons.Default.Public,
                                                contentDescription = null,
                                                tint = CyanPrimary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Column {
                                                Text(
                                                    bm.title,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    host,
                                                    fontSize = 10.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // Quick History preview
                            if (history.isNotEmpty() && !activeTab.isPrivate) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "Recent History",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        "See all",
                                        fontSize = 12.sp,
                                        color = CyanPrimary,
                                        modifier = Modifier.clickable { showHistorySheet = true }
                                    )
                                }
                                history.take(3).forEach { entry ->
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { navigate(entry.url) }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(Icons.Default.History, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Spacer(Modifier.width(8.dp))
                                            Text(
                                                entry.title.ifBlank { entry.url },
                                                fontSize = 12.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(68.dp))
                        }
                    }
                }

                // Floating universal grabber pill
                if (detectedMedia.isNotEmpty()) {
                    ExtendedFloatingActionButton(
                        onClick = onOpenDetectedSheet,
                        icon = { Icon(Icons.Default.Download, contentDescription = null) },
                        text = {
                            Text(
                                "Grab Files (${detectedMedia.size})",
                                fontWeight = FontWeight.Bold
                            )
                        },
                        containerColor = CyanPrimary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 14.dp, bottom = 14.dp)
                    )
                }
            }

            // Firefox-style bottom address & control bar
            Surface(
                color = if (activeTab.isPrivate) Color(0xFF1E1033) else MaterialTheme.colorScheme.surface,
                tonalElevation = 4.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // Back & Forward buttons aligned directly with the URL bar
                    IconButton(
                        onClick = { activeWebView?.goBack() },
                        enabled = activeTab.canGoBack && !activeTab.showHome,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    IconButton(
                        onClick = { activeWebView?.goForward() },
                        enabled = activeTab.canGoForward && !activeTab.showHome,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = "Forward",
                            modifier = Modifier.size(19.dp)
                        )
                    }

                    // Pill address bar with Shield + SSL lock + URL + Bookmark star
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // AdBlock shield icon with count
                            Row(
                                modifier = Modifier
                                    .clickable { showShieldSheet = true }
                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Shield,
                                    contentDescription = "Ad & Popup Shield",
                                    tint = when {
                                        !settings.adBlockEnabled || isSiteAllowlisted -> MaterialTheme.colorScheme.onSurfaceVariant
                                        activeTab.blockedCount > 0 -> EmeraldDone
                                        else -> CyanPrimary
                                    },
                                    modifier = Modifier.size(18.dp)
                                )
                                if (activeTab.blockedCount > 0) {
                                    Spacer(Modifier.width(2.dp))
                                    Text(
                                        text = if (activeTab.blockedCount > 99) "99+" else "${activeTab.blockedCount}",
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        color = EmeraldDone
                                    )
                                }
                            }

                            if (!activeTab.showHome && activeTab.url.startsWith("http")) {
                                Icon(
                                    imageVector = if (activeTab.url.startsWith("https://")) Icons.Default.Lock else Icons.Default.WarningAmber,
                                    contentDescription = null,
                                    tint = if (activeTab.url.startsWith("https://")) EmeraldDone else AmberPause,
                                    modifier = Modifier
                                        .padding(end = 4.dp)
                                        .size(14.dp)
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .padding(end = 4.dp)
                                        .size(14.dp)
                                )
                            }

                            BasicTextField(
                                value = addressText,
                                onValueChange = { addressText = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodySmall.copy(
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontSize = 13.sp
                                ),
                                cursorBrush = SolidColor(CyanPrimary),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(onGo = { navigate(addressText) }),
                                decorationBox = { inner ->
                                    Box(contentAlignment = Alignment.CenterStart) {
                                        if (addressText.isEmpty()) {
                                            Text(
                                                "Search (${settings.searchEngine.label}) or URL",
                                                fontSize = 12.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        inner()
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            )

                            if (!activeTab.showHome && activeTab.url.startsWith("http")) {
                                IconButton(
                                    onClick = {
                                        val next = if (isBookmarked) {
                                            bookmarks.filterNot { it.url == activeTab.url }
                                        } else {
                                            listOf(
                                                BrowserBookmark(
                                                    title = activeTab.title.ifBlank { activeTab.url },
                                                    url = activeTab.url
                                                )
                                            ) + bookmarks
                                        }
                                        persistBrowserData(nextBookmarks = next)
                                    },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        imageVector = if (isBookmarked) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                                        contentDescription = "Bookmark",
                                        tint = if (isBookmarked) AmberPause else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(17.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Firefox-style Tab Counter Pill
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .border(
                                width = 1.8.dp,
                                color = if (activeTab.isPrivate) PrivatePurple else MaterialTheme.colorScheme.onSurface,
                                shape = RoundedCornerShape(6.dp)
                            )
                            .clickable { showTabSheet = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (tabs.size > 99) "∞" else "${tabs.size}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = if (activeTab.isPrivate) PrivatePurple else MaterialTheme.colorScheme.onSurface
                        )
                    }

                    // Firefox-style Overflow Menu
                    Box {
                        IconButton(
                            onClick = { menuExpanded = true },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Browser menu", modifier = Modifier.size(20.dp))
                        }

                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false }
                        ) {
                            // Top quick action icon row inside menu (classic Firefox Android!)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                IconButton(
                                    onClick = {
                                        menuExpanded = false
                                        updateTab(activeTab.id) { it.copy(showHome = true, title = if (it.isPrivate) "Private Tab" else "New Tab") }
                                        addressText = ""
                                    }
                                ) {
                                    Icon(Icons.Default.Home, "Home")
                                }
                                IconButton(
                                    onClick = { menuExpanded = false; activeWebView?.reload() },
                                    enabled = !activeTab.showHome
                                ) {
                                    Icon(Icons.Default.Refresh, "Reload")
                                }
                                IconButton(
                                    onClick = {
                                        menuExpanded = false
                                        if (activeTab.url.startsWith("http")) {
                                            clipboard.setText(AnnotatedString(activeTab.url))
                                            Toast.makeText(context, "Link copied", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    enabled = activeTab.url.startsWith("http")
                                ) {
                                    Icon(Icons.Default.ContentCopy, "Copy link")
                                }
                            }
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("New Tab") },
                                leadingIcon = { Icon(Icons.Default.Add, null) },
                                onClick = { menuExpanded = false; openNewTab(false) }
                            )
                            DropdownMenuItem(
                                text = { Text("New Private Tab") },
                                leadingIcon = { Icon(Icons.Default.VisibilityOff, null, tint = PrivatePurple) },
                                onClick = { menuExpanded = false; openNewTab(true) }
                            )
                            DropdownMenuItem(
                                text = { Text("Bookmarks") },
                                leadingIcon = { Icon(Icons.Default.Bookmark, null) },
                                onClick = { menuExpanded = false; showBookmarksSheet = true }
                            )
                            DropdownMenuItem(
                                text = { Text("History") },
                                leadingIcon = { Icon(Icons.Default.History, null) },
                                onClick = { menuExpanded = false; showHistorySheet = true }
                            )
                            DropdownMenuItem(
                                text = { Text("Grab Downloads (${detectedMedia.size})") },
                                leadingIcon = { Icon(Icons.Default.Download, null, tint = CyanPrimary) },
                                onClick = { menuExpanded = false; onOpenDetectedSheet() }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Reader View") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.ChromeReaderMode, null) },
                                enabled = !activeTab.showHome,
                                onClick = {
                                    menuExpanded = false
                                    activeWebView?.evaluateJavascript(MediaSniffer.READER_MODE_EXTRACT_JS) { rawJson ->
                                        runCatching {
                                            val clean = rawJson?.trim()?.removePrefix("\"")?.removeSuffix("\"")
                                                ?.replace("\\\"", "\"")
                                                ?.replace("\\n", "\n")
                                                ?.replace("\\\\", "\\")
                                                ?: return@runCatching
                                            val obj = JSONObject(clean)
                                            readerArticle = ReaderArticle(
                                                title = obj.optString("title", activeTab.title),
                                                body = obj.optString("body", ""),
                                                sourceUrl = activeTab.url
                                            )
                                        }
                                    }
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Find in page") },
                                leadingIcon = { Icon(Icons.Default.FindInPage, null) },
                                enabled = !activeTab.showHome,
                                onClick = { menuExpanded = false; showFindBar = true }
                            )
                            DropdownMenuItem(
                                text = { Text(if (settings.desktopMode) "Desktop site: ON" else "Desktop site: OFF") },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.DesktopWindows,
                                        null,
                                        tint = if (settings.desktopMode) CyanPrimary else MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                onClick = {
                                    menuExpanded = false
                                    onUpdateSettings { it.copy(desktopMode = !it.desktopMode) }
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Ad & Popup Shield (${activeTab.blockedCount})") },
                                leadingIcon = { Icon(Icons.Default.Shield, null, tint = EmeraldDone) },
                                onClick = { menuExpanded = false; showShieldSheet = true }
                            )
                            DropdownMenuItem(
                                text = { Text("Share page") },
                                leadingIcon = { Icon(Icons.Default.Share, null) },
                                enabled = activeTab.url.startsWith("http"),
                                onClick = {
                                    menuExpanded = false
                                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, activeTab.url)
                                    }
                                    context.startActivity(Intent.createChooser(shareIntent, "Share page"))
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Clear browsing data", color = CoralError) },
                                leadingIcon = { Icon(Icons.Default.DeleteSweep, null, tint = CoralError) },
                                onClick = {
                                    menuExpanded = false
                                    CookieManager.getInstance().removeAllCookies(null)
                                    WebStorage.getInstance().deleteAllData()
                                    webViews.values.forEach {
                                        it.clearCache(true)
                                        it.clearHistory()
                                    }
                                    persistBrowserData(nextHistory = emptyList())
                                    Toast.makeText(context, "Cache, cookies & history cleared", Toast.LENGTH_SHORT).show()
                                }
                            )
                        }
                    }
                }
            }
        }

        // Fullscreen HTML5 video container
        if (fullscreenVideoView != null) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black),
                factory = { ctx ->
                    FrameLayout(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        (fullscreenVideoView?.parent as? ViewGroup)?.removeView(fullscreenVideoView)
                        addView(fullscreenVideoView)
                    }
                }
            )
        }
    }

    // Firefox browser sheets
    if (showTabSheet) {
        TabSwitcherSheet(
            tabs = tabs,
            activeTabId = activeTab.id,
            onSelectTab = { id ->
                activeTabId = id
                showTabSheet = false
            },
            onCloseTab = { id -> closeTab(id) },
            onNewTab = { priv ->
                openNewTab(priv)
                showTabSheet = false
            },
            onCloseAll = {
                val ids = tabs.map { it.id }
                ids.forEach { closeTab(it) }
                showTabSheet = false
            },
            onDismiss = { showTabSheet = false }
        )
    }

    if (showBookmarksSheet) {
        BookmarksSheet(
            bookmarks = bookmarks,
            currentUrl = activeTab.url,
            currentTitle = activeTab.title,
            onOpenUrl = { url ->
                showBookmarksSheet = false
                navigate(url)
            },
            onAddCurrent = {
                if (activeTab.url.startsWith("http")) {
                    persistBrowserData(
                        nextBookmarks = listOf(
                            BrowserBookmark(title = activeTab.title.ifBlank { activeTab.url }, url = activeTab.url)
                        ) + bookmarks
                    )
                }
            },
            onDeleteBookmark = { id ->
                persistBrowserData(nextBookmarks = bookmarks.filterNot { it.id == id })
            },
            onDismiss = { showBookmarksSheet = false }
        )
    }

    if (showHistorySheet) {
        HistorySheet(
            history = history,
            onOpenUrl = { url ->
                showHistorySheet = false
                navigate(url)
            },
            onDeleteEntry = { id ->
                persistBrowserData(nextHistory = history.filterNot { it.id == id })
            },
            onClearHistory = { persistBrowserData(nextHistory = emptyList()) },
            onDismiss = { showHistorySheet = false }
        )
    }

    if (showShieldSheet) {
        ShieldProtectionSheet(
            currentUrl = activeTab.url,
            tabBlockedCount = activeTab.blockedCount,
            settings = settings,
            filterLists = filterLists,
            activeRuleCount = activeRuleCount,
            isUpdatingLists = isUpdatingLists,
            updateMessage = updateMessage,
            onToggleList = { id, enabled -> filterListManager.toggleList(id, enabled) },
            onUpdateLists = {
                scope.launch {
                    val count = filterListManager.updateAllLists()
                    Toast.makeText(context, "AdBlock ready: $count rules active", Toast.LENGTH_SHORT).show()
                    activeWebView?.reload()
                }
            },
            onToggleSiteProtection = { host, allow ->
                onUpdateSettings { s ->
                    val next = if (allow) s.adBlockAllowlist + host else s.adBlockAllowlist - host
                    s.copy(adBlockAllowlist = next)
                }
                activeWebView?.reload()
            },
            onToggleAdBlock = { enabled ->
                onUpdateSettings { it.copy(adBlockEnabled = enabled) }
                activeWebView?.reload()
            },
            onTogglePopupBlock = { enabled ->
                onUpdateSettings { it.copy(popupBlockEnabled = enabled) }
            },
            onAddCustomDomain = { domain ->
                onUpdateSettings { it.copy(customBlockedDomains = it.customBlockedDomains + domain.lowercase()) }
            },
            onRemoveCustomDomain = { domain ->
                onUpdateSettings { it.copy(customBlockedDomains = it.customBlockedDomains - domain) }
            },
            onDismiss = { showShieldSheet = false }
        )
    }

    val article = readerArticle
    if (article != null) {
        ReaderModeSheet(article = article, onDismiss = { readerArticle = null })
    }
}
