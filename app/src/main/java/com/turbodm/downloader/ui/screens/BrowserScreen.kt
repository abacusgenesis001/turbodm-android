package com.turbodm.downloader.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.ExtendedFloatingActionButton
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.turbodm.downloader.data.AppSettings
import com.turbodm.downloader.data.DetectedMedia
import com.turbodm.downloader.sniffer.MediaSniffer
import com.turbodm.downloader.ui.theme.CyanPrimary
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private const val HOME_SENTINEL = "about:turbodm-home"

private data class QuickBookmark(val title: String, val subtitle: String, val url: String)

private val QUICK_BOOKMARKS = listOf(
    QuickBookmark(
        "DuckDuckGo",
        "Search the web for videos or files",
        "https://duckduckgo.com"
    ),
    QuickBookmark(
        "Internet Archive Movies",
        "Public domain MP4 & HD videos",
        "https://archive.org/details/movies"
    ),
    QuickBookmark(
        "Wikimedia Commons",
        "Open WebM / MP4 video & audio library",
        "https://commons.wikimedia.org/wiki/Category:Videos"
    ),
    QuickBookmark(
        "W3Schools HTML5 Video",
        "Quick sample MP4 test player",
        "https://www.w3schools.com/html/html5_video.asp"
    )
)

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    isVisible: Boolean,
    settings: AppSettings,
    detectedMedia: List<DetectedMedia>,
    onToggleDesktopMode: () -> Unit,
    onMediaDetected: (DetectedMedia) -> Unit,
    onDownloadIntercepted: (url: String, fileName: String?, mimeType: String?, contentLength: Long, headers: Map<String, String>) -> Unit,
    onOpenDetectedSheet: () -> Unit
) {
    val focusManager = LocalFocusManager.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val latestSettings by androidx.compose.runtime.rememberUpdatedState(settings)

    var showHome by remember { mutableStateOf(true) }
    var addressText by remember { mutableStateOf("") }
    var currentUrl by remember { mutableStateOf("") }
    var pageTitle by remember { mutableStateOf("") }
    var loadProgress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun resolveNavigationInput(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return "https://duckduckgo.com"
        return when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.contains('.') && !trimmed.contains(' ') -> "https://$trimmed"
            else -> "https://duckduckgo.com/?q=" +
                URLEncoder.encode(trimmed, StandardCharsets.UTF_8.name())
        }
    }

    fun buildHeadersFor(targetUrl: String, referer: String?): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val ua = if (latestSettings.desktopMode) AppSettings.DESKTOP_USER_AGENT else latestSettings.defaultUserAgent
        map["User-Agent"] = ua
        if (!referer.isNullOrBlank() && referer.startsWith("http")) {
            map["Referer"] = referer
        }
        val cookies = runCatching { CookieManager.getInstance().getCookie(targetUrl) }.getOrNull()
        if (!cookies.isNullOrBlank()) {
            map["Cookie"] = cookies
        }
        return map
    }

    fun reportIfMedia(url: String, mime: String? = null, title: String? = null, pageUrl: String? = null) {
        if (!latestSettings.autoSniffer) return
        val headers = buildHeadersFor(url, pageUrl ?: currentUrl)
        val detected = MediaSniffer.inspect(
            url = url,
            mimeType = mime,
            pageTitle = title?.ifBlank { pageTitle } ?: pageTitle,
            sourcePageUrl = pageUrl ?: currentUrl,
            headers = headers
        )
        if (detected != null) {
            mainHandler.post { onMediaDetected(detected) }
        }
    }

    fun navigate(input: String) {
        val url = resolveNavigationInput(input)
        addressText = url
        currentUrl = url
        showHome = false
        focusManager.clearFocus()
        webViewRef?.loadUrl(url)
    }

    LaunchedEffect(settings.desktopMode) {
        val wv = webViewRef ?: return@LaunchedEffect
        wv.settings.userAgentString =
            if (settings.desktopMode) AppSettings.DESKTOP_USER_AGENT else settings.defaultUserAgent
        wv.settings.useWideViewPort = settings.desktopMode
        wv.settings.loadWithOverviewMode = settings.desktopMode
        if (!showHome && currentUrl.startsWith("http")) {
            wv.reload()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.destroy()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Browser toolbar
            Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = { showHome = true; addressText = "" },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(Icons.Default.Home, contentDescription = "Home", modifier = Modifier.size(20.dp))
                        }
                        OutlinedTextField(
                            value = addressText,
                            onValueChange = { addressText = it },
                            placeholder = { Text("Search or enter website URL", fontSize = 13.sp) },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = { navigate(addressText) }),
                            trailingIcon = {
                                if (addressText.isNotEmpty()) {
                                    IconButton(
                                        onClick = { addressText = "" },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(Icons.Default.Close, contentDescription = "Clear", modifier = Modifier.size(16.dp))
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = onToggleDesktopMode,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = if (settings.desktopMode) Icons.Default.DesktopWindows else Icons.Default.PhoneAndroid,
                                contentDescription = "Toggle Desktop Mode",
                                tint = if (settings.desktopMode) CyanPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    // Secondary nav bar when browsing
                    if (!showHome) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp)
                                .padding(bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = { webViewRef?.goBack() },
                                    enabled = canGoBack,
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", modifier = Modifier.size(18.dp))
                                }
                                IconButton(
                                    onClick = { webViewRef?.goForward() },
                                    enabled = canGoForward,
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Forward", modifier = Modifier.size(18.dp))
                                }
                                IconButton(
                                    onClick = { webViewRef?.reload() },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = "Reload", modifier = Modifier.size(18.dp))
                                }
                            }
                            Text(
                                text = if (settings.autoSniffer) "Video sniffer ON" else "Video sniffer OFF",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (settings.autoSniffer) CyanPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(end = 8.dp)
                            )
                        }
                    }

                    if (!showHome && loadProgress in 1..99) {
                        LinearProgressIndicator(
                            progress = { loadProgress / 100f },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.dp)
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                // Keep WebView mounted even when viewing bookmarks home screen
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)
                            cm.setAcceptThirdPartyCookies(this, true)

                            this.settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                mediaPlaybackRequiresUserGesture = false
                                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                                builtInZoomControls = true
                                displayZoomControls = false
                                setSupportZoom(true)
                                userAgentString = if (settings.desktopMode) {
                                    AppSettings.DESKTOP_USER_AGENT
                                } else {
                                    settings.defaultUserAgent
                                }
                            }

                            addJavascriptInterface(
                                object {
                                    @JavascriptInterface
                                    fun onMediaFound(url: String, mime: String, title: String) {
                                        reportIfMedia(url, mime, title)
                                    }
                                },
                                "TurboDMBridge"
                            )

                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    loadProgress = newProgress
                                }

                                override fun onReceivedTitle(view: WebView?, title: String?) {
                                    pageTitle = title.orEmpty()
                                }
                            }

                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    if (!url.isNullOrBlank() && url != HOME_SENTINEL) {
                                        currentUrl = url
                                        addressText = url
                                        canGoBack = view?.canGoBack() == true
                                        canGoForward = view?.canGoForward() == true
                                    }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    canGoBack = view?.canGoBack() == true
                                    canGoForward = view?.canGoForward() == true
                                    view?.evaluateJavascript(MediaSniffer.INJECTED_SNIFFER_JS, null)
                                }

                                override fun onLoadResource(view: WebView?, url: String?) {
                                    if (!url.isNullOrBlank()) {
                                        reportIfMedia(url, pageUrl = view?.url)
                                    }
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): WebResourceResponse? {
                                    val reqUrl = request?.url?.toString()
                                    if (!reqUrl.isNullOrBlank()) {
                                        val accept = request.requestHeaders?.get("Accept")
                                        val hintMime = when {
                                            accept?.contains("video/") == true -> "video/mp4"
                                            accept?.contains("audio/") == true -> "audio/mpeg"
                                            else -> null
                                        }
                                        reportIfMedia(reqUrl, mime = hintMime, pageUrl = currentUrl)
                                    }
                                    return null
                                }
                            }

                            setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
                                val headers = buildHeadersFor(url, currentUrl).toMutableMap()
                                if (!userAgent.isNullOrBlank()) headers["User-Agent"] = userAgent
                                val fileName = contentDisposition
                                    ?.let { com.turbodm.downloader.data.FormatUtils.parseContentDispositionFileName(it) }
                                    ?: com.turbodm.downloader.data.FormatUtils.inferFileName(url, contentDisposition, mimeType)
                                mainHandler.post {
                                    onDownloadIntercepted(url, fileName, mimeType, contentLength, headers)
                                }
                            }

                            webViewRef = this
                        }
                    },
                    update = { webView ->
                        webView.visibility = if (isVisible && !showHome) {
                            android.view.View.VISIBLE
                        } else {
                            android.view.View.GONE
                        }
                    }
                )

                if (showHome) {
                    Surface(
                        color = MaterialTheme.colorScheme.background,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Built-in Video Grabber Browser",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                "Browse to any webpage with direct MP4/WebM/MKV videos or HLS (.m3u8) streams. When a video loads, tap the floating \"Grab Video\" button just like IDM on Windows.",
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Quick Start Sites",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            QUICK_BOOKMARKS.forEach { bm ->
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    tonalElevation = 1.dp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { navigate(bm.url) }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            Icons.Default.VideoLibrary,
                                            contentDescription = null,
                                            tint = CyanPrimary,
                                            modifier = Modifier.size(22.dp)
                                        )
                                        Spacer(Modifier.width(12.dp))
                                        Column {
                                            Text(bm.title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                            Text(
                                                bm.subtitle,
                                                fontSize = 12.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    "Note: TurboDM captures direct media files and unencrypted / AES-128 HLS streams. DRM-protected streaming services (such as Widevine platforms) cannot be decrypted or downloaded.",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Signature floating IDM "Download this video" pill
        if (detectedMedia.isNotEmpty()) {
            ExtendedFloatingActionButton(
                onClick = onOpenDetectedSheet,
                icon = { Icon(Icons.Default.Download, contentDescription = null) },
                text = {
                    Text(
                        "Grab Video (${detectedMedia.size})",
                        fontWeight = FontWeight.Bold
                    )
                },
                containerColor = CyanPrimary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(18.dp)
            )
        }
    }
}
