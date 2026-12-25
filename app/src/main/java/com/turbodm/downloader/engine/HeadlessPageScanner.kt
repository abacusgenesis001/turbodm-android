package com.turbodm.downloader.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.turbodm.downloader.adblock.AdBlockScriptlets
import com.turbodm.downloader.adblock.ResourceType
import com.turbodm.downloader.data.AppSettings
import com.turbodm.downloader.data.DetectedMedia
import com.turbodm.downloader.sniffer.AdBlocker
import com.turbodm.downloader.sniffer.MediaSniffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Short-lived headless WebView scanner used by the `+` Add Download dialog when static HTML
 * finds zero videos (e.g., JavaScript SPAs using React/Vue/Next/Vite or dynamically mounted players).
 * Safely destroys the WebView once the scan finishes or times out.
 */
object HeadlessPageScanner {

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun scan(
        context: Context,
        url: String,
        settings: AppSettings,
        timeoutMs: Long = 7500L
    ): List<DetectedMedia> {
        val found = ConcurrentHashMap<String, DetectedMedia>()
        val done = CompletableDeferred<Unit>()
        var webView: WebView? = null
        val mainHandler = Handler(Looper.getMainLooper())

        fun recordCandidate(
            reqUrl: String,
            mime: String?,
            title: String?,
            forcedName: String?,
            pageUrl: String?,
            allowDisguised: Boolean,
            origin: String? = null
        ) {
            val ref = pageUrl ?: url
            val candidate = MediaSniffer.inspect(
                url = reqUrl,
                mimeType = mime,
                pageTitle = title,
                sourcePageUrl = ref,
                suggestedFileName = forcedName?.takeIf { it.isNotBlank() },
                forceDownload = !forcedName.isNullOrBlank(),
                allowDisguised = allowDisguised,
                checkAdBlock = settings.adBlockEnabled,
                allowlist = settings.adBlockAllowlist
            ) ?: return
            val headers = mutableMapOf(
                "User-Agent" to if (settings.desktopMode) AppSettings.DESKTOP_USER_AGENT else settings.defaultUserAgent,
                "Referer" to ref
            )
            val resolvedOrigin = MediaSniffer.extractOrigin(origin) ?: MediaSniffer.extractOrigin(ref)
            if (!resolvedOrigin.isNullOrBlank()) headers["Origin"] = resolvedOrigin
            val cookie = runCatching { CookieManager.getInstance().getCookie(reqUrl) }.getOrNull()
            if (!cookie.isNullOrBlank()) headers["Cookie"] = cookie
            found.putIfAbsent(candidate.url, candidate.copy(headers = headers))
        }

        withContext(Dispatchers.Main) {
            val wv = WebView(context.applicationContext).apply {
                this.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    userAgentString = if (settings.desktopMode) AppSettings.DESKTOP_USER_AGENT else settings.defaultUserAgent
                }

                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(this, AdBlockScriptlets.DOCUMENT_START_JS, setOf("*"))
                        WebViewCompat.addDocumentStartJavaScript(this, MediaSniffer.INJECTED_SNIFFER_JS, setOf("*"))
                    }
                }

                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onMediaFound(u: String, m: String, t: String, f: String) {
                            recordCandidate(u, m, t, f, url, false)
                        }

                        @JavascriptInterface
                        fun onMediaFoundEx(u: String, m: String, t: String, f: String, frameUrl: String, allowDisguised: Boolean) {
                            recordCandidate(u, m, t, f, frameUrl.ifBlank { url }, allowDisguised)
                        }

                        @JavascriptInterface
                        fun onAdBlocked(reason: String, detail: String) {}
                    },
                    "TurboDMBridge"
                )

                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                            view?.evaluateJavascript(MediaSniffer.INJECTED_SNIFFER_JS, null)
                        }
                        // Give SPA JS players ~2.5s after page finish to mount and fetch manifests.
                        mainHandler.postDelayed({
                            if (!done.isCompleted) done.complete(Unit)
                        }, 2500L)
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString() ?: return null
                        val headers = request.requestHeaders.orEmpty()
                        val ref = headers["Referer"] ?: headers["referer"] ?: url
                        val secDest = (headers["Sec-Fetch-Dest"] ?: headers["sec-fetch-dest"]).orEmpty().lowercase()
                        val accept = (headers["Accept"] ?: headers["accept"]).orEmpty().lowercase()
                        val resType = when {
                            secDest == "script" -> ResourceType.SCRIPT
                            secDest == "image" -> ResourceType.IMAGE
                            secDest == "iframe" -> ResourceType.SUBDOCUMENT
                            else -> ResourceType.OTHER
                        }
                        if (AdBlocker.shouldBlockRequest(
                                requestUrl = reqUrl,
                                pageUrl = ref,
                                enabled = settings.adBlockEnabled,
                                allowlist = settings.adBlockAllowlist,
                                customBlockedDomains = settings.customBlockedDomains,
                                resourceType = resType
                            )
                        ) {
                            return AdBlocker.emptyBlockedResponse(reqUrl)
                        }
                        val hintMime = when {
                            secDest == "video" || accept.contains("video/") -> "video/mp4"
                            secDest == "audio" || accept.contains("audio/") -> "audio/mpeg"
                            else -> null
                        }
                        val originHeader = headers["Origin"] ?: headers["origin"]
                        recordCandidate(
                            reqUrl = reqUrl,
                            mime = hintMime,
                            title = view?.title,
                            forcedName = null,
                            pageUrl = ref,
                            allowDisguised = secDest == "video" || secDest == "audio",
                            origin = originHeader
                        )
                        return null
                    }
                }

                loadUrl(url)
            }
            webView = wv
        }

        try {
            withTimeoutOrNull(timeoutMs) { done.await() }
        } finally {
            withContext(Dispatchers.Main) {
                webView?.stopLoading()
                webView?.destroy()
                webView = null
            }
        }

        return found.values.toList()
    }
}
