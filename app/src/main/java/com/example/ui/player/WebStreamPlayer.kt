package com.example.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.io.ByteArrayInputStream
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.domain.analysis.RedirectDecision
import com.example.domain.analysis.SniffedWebMediaStream
import com.example.domain.analysis.WebNavAction
import com.example.domain.analysis.WebNavCommand
import com.example.domain.analysis.WebNavigationGuard
import com.example.domain.analysis.WebNavigationState

/**
 * Holds a single live WebView session so an instance (viewer or background Scout WebView)
 * can be seamlessly reparented across tabs, fullscreen theater, orientation changes, and
 * modal inspectors without dropping cookies, page history, <video> buffers, or audio/caption hooks.
 */
@Stable
class WebStreamSessionHolder {
    internal var webView: WebView? = null
    internal var loadedSeedUrl: String? = null
    internal var bridgeReady by mutableStateOf(false)
    internal var bridgeDocumentGeneration: Long = 0L
    internal var lastHandledPlaySeq: Int = 0
    internal var lastAppliedPlayGeneration: Long = -1L
    internal var desiredPlaying: Boolean = false
    internal var lastHandledSeekSeq: Int = 0
    internal var lastAppliedSeekGeneration: Long = -1L
    internal var lastHandledNavSeq: Int = 0
    internal var isolateVideoInViewport: Boolean = true
    internal var desiredMuted: Boolean = false
    @Volatile internal var lastSniffedMediaUrl: String = ""
    @Volatile internal var lastSniffedHeaderCount: Int = 0

    private val allowedHostsLock = Any()
    internal val temporarilyAllowedHosts = mutableMapOf<String, Long>()
    @Volatile internal var navState: WebNavigationState = WebNavigationState()
    @Volatile internal var lastCleanVideoUrl: String = ""
    internal var lastBounceAtMs: Long = 0L
    internal var lastEarlyInjectAtMs: Long = 0L
    internal var renderCrashReloadNonce by mutableStateOf(0)

    internal var playbackCallback: (Long, Long, Boolean) -> Unit = { _, _, _ -> }
    internal var captionsCallback: (String) -> Unit = {}
    internal var mediaUrlCallback: (String) -> Unit = {}
    internal var sniffedMediaCallback: (SniffedWebMediaStream) -> Unit = {}
    internal var audioSliceCallback: (Long, String, String) -> Unit = { _, _, _ -> }
    internal var metadataCallback: (String, String, String) -> Unit = { _, _, _ -> }
    internal var navStateCallback: (WebNavigationState) -> Unit = {}
    internal var diagnosticCallback: (String) -> Unit = {}

    fun activeAllowedHostsSnapshot(nowMs: Long = SystemClock.elapsedRealtime()): Set<String> =
        synchronized(allowedHostsLock) {
            temporarilyAllowedHosts.entries.removeAll { it.value < nowMs }
            temporarilyAllowedHosts.keys.toSet()
        }

    fun allowHostTemporarily(rawHost: String, durationMs: Long = 25_000L) {
        val clean = rawHost.trim().lowercase()
        if (clean.isEmpty()) return
        val expiry = SystemClock.elapsedRealtime() + durationMs
        synchronized(allowedHostsLock) {
            temporarilyAllowedHosts[clean] = expiry
            val reg = WebNavigationGuard.registrableDomain(clean)
            if (reg.isNotEmpty()) {
                temporarilyAllowedHosts[reg] = expiry
            }
        }
    }

    fun dispose() {
        webView?.apply {
            (parent as? ViewGroup)?.removeView(this)
            runCatching { removeJavascriptInterface("DialogueLensWeb") }
            runCatching { stopLoading() }
            runCatching { onPause() }
            runCatching { destroy() }
        }
        webView = null
        loadedSeedUrl = null
        bridgeReady = false
        bridgeDocumentGeneration = 0L
        lastHandledPlaySeq = 0
        lastAppliedPlayGeneration = -1L
        desiredPlaying = false
        lastHandledSeekSeq = 0
        lastAppliedSeekGeneration = -1L
        synchronized(allowedHostsLock) { temporarilyAllowedHosts.clear() }
        navState = WebNavigationState()
    }
}

/**
 * In-app Web Cinema browser for non-YouTube web video pages shared from Chrome or pasted by URL.
 * Blocks pop-up windows and cross-site ad redirects, strips transparent click-hijack overlays,
 * hooks HTML5 <video> transport controls & TextTracks, and reports live navigation telemetry.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebStreamPlayer(
    webUrl: String,
    isMuted: Boolean,
    playbackSpeed: Float = 1.0f,
    playRequest: Pair<Int, Boolean>? = null,
    seekRequest: Pair<Int, Long>?,
    onPlaybackState: (positionMs: Long, durationMs: Long, isPlaying: Boolean) -> Unit,
    onCapturedCaptions: (cuesJson: String) -> Unit,
    isScoutInstance: Boolean = false,
    isolateVideoInViewport: Boolean = true,
    onDirectMediaUrl: (String) -> Unit = {},
    onSniffedMediaStream: (SniffedWebMediaStream) -> Unit = {},
    onCapturedAudioSlice: (startMs: Long, base64Audio: String, mimeType: String) -> Unit = { _, _, _ -> },
    onPageMetadata: (title: String, author: String, description: String) -> Unit = { _, _, _ -> },
    navCommand: WebNavCommand? = null,
    onNavigationStateChange: (WebNavigationState) -> Unit = {},
    onPlaybackDiagnostic: (String) -> Unit = {},
    sessionHolder: WebStreamSessionHolder? = null,
    autoDisposeOnLeave: Boolean = sessionHolder == null,
    modifier: Modifier = Modifier,
) {
    val ownedHolder = remember { if (sessionHolder == null) WebStreamSessionHolder() else null }
    val holder = sessionHolder ?: ownedHolder!!

    val latestSeedUrl by rememberUpdatedState(webUrl)
    holder.isolateVideoInViewport = isolateVideoInViewport
    holder.playbackCallback = onPlaybackState
    holder.captionsCallback = onCapturedCaptions
    holder.mediaUrlCallback = onDirectMediaUrl
    holder.sniffedMediaCallback = onSniffedMediaStream
    holder.audioSliceCallback = onCapturedAudioSlice
    holder.metadataCallback = onPageMetadata
    holder.navStateCallback = onNavigationStateChange
    holder.diagnosticCallback = onPlaybackDiagnostic

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val effectiveMuted = isMuted || isScoutInstance
    holder.desiredMuted = effectiveMuted

    if (autoDisposeOnLeave) {
        DisposableEffect(holder) {
            onDispose {
                holder.dispose()
            }
        }
    }

    DisposableEffect(lifecycleOwner, holder) {
        val observer = LifecycleEventObserver { _, event ->
            val wv = holder.webView ?: return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    runCatching {
                        wv.evaluateJavascript("window.dlWebPause && window.dlWebPause();", null)
                        wv.onPause()
                        wv.pauseTimers()
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    runCatching {
                        wv.resumeTimers()
                        wv.onResume()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(isolateVideoInViewport, holder.bridgeReady, holder.bridgeDocumentGeneration) {
        if (!holder.bridgeReady) return@LaunchedEffect
        val flag = if (isolateVideoInViewport) "true" else "false"
        holder.webView?.evaluateJavascript("window.dlSetVideoIsolation && window.dlSetVideoIsolation($flag);", null)
    }

    LaunchedEffect(playRequest, holder.bridgeReady, holder.bridgeDocumentGeneration) {
        val req = playRequest ?: return@LaunchedEffect
        holder.desiredPlaying = req.second
        if (!holder.bridgeReady) return@LaunchedEffect
        if (req.first == holder.lastHandledPlaySeq &&
            holder.lastAppliedPlayGeneration == holder.bridgeDocumentGeneration
        ) {
            return@LaunchedEffect
        }
        holder.lastHandledPlaySeq = req.first
        holder.lastAppliedPlayGeneration = holder.bridgeDocumentGeneration
        val js = if (req.second) "window.dlWebPlay && window.dlWebPlay();" else "window.dlWebPause && window.dlWebPause();"
        holder.webView?.evaluateJavascript(js, null)
    }

    LaunchedEffect(effectiveMuted, holder.bridgeReady, holder.bridgeDocumentGeneration) {
        if (!holder.bridgeReady) return@LaunchedEffect
        val js = if (effectiveMuted) "window.dlWebMute && window.dlWebMute();" else "window.dlWebUnmute && window.dlWebUnmute();"
        holder.webView?.evaluateJavascript(js, null)
    }

    LaunchedEffect(playbackSpeed, holder.bridgeReady, holder.bridgeDocumentGeneration) {
        if (!holder.bridgeReady) return@LaunchedEffect
        holder.webView?.evaluateJavascript("window.dlWebRate && window.dlWebRate($playbackSpeed);", null)
    }

    LaunchedEffect(seekRequest, holder.bridgeReady, holder.bridgeDocumentGeneration) {
        val req = seekRequest ?: return@LaunchedEffect
        if (!holder.bridgeReady) return@LaunchedEffect
        if (req.first == holder.lastHandledSeekSeq &&
            holder.lastAppliedSeekGeneration == holder.bridgeDocumentGeneration
        ) return@LaunchedEffect
        holder.lastHandledSeekSeq = req.first
        holder.lastAppliedSeekGeneration = holder.bridgeDocumentGeneration
        val seconds = req.second.coerceAtLeast(0L) / 1000.0
        holder.webView?.evaluateJavascript("window.dlWebSeek && window.dlWebSeek($seconds);", null)
    }

    LaunchedEffect(navCommand) {
        val cmd = navCommand ?: return@LaunchedEffect
        if (cmd.seq == holder.lastHandledNavSeq) return@LaunchedEffect
        holder.lastHandledNavSeq = cmd.seq
        val wv = holder.webView ?: return@LaunchedEffect
        when (cmd.action) {
            WebNavAction.BACK -> if (wv.canGoBack()) wv.goBack()
            WebNavAction.FORWARD -> if (wv.canGoForward()) wv.goForward()
            WebNavAction.REFRESH -> wv.reload()
            WebNavAction.RESET_TO_SOURCE -> {
                val seed = latestSeedUrl.trim()
                if (seed.isNotBlank()) wv.loadUrl(seed)
            }
            WebNavAction.LOAD_URL -> {
                val target = cmd.targetUrl.trim()
                if (target.isNotBlank()) {
                    holder.allowHostTemporarily(WebNavigationGuard.extractHost(target), durationMs = 20_000L)
                    wv.loadUrl(target)
                }
            }
            WebNavAction.ALLOW_TEMP_HOST -> {
                val targetHost = cmd.host.ifBlank { WebNavigationGuard.extractHost(cmd.targetUrl) }
                holder.allowHostTemporarily(targetHost, durationMs = 25_000L)
                val target = cmd.targetUrl.trim()
                if (target.isNotBlank()) {
                    wv.loadUrl(target)
                }
            }
        }
        val next = holder.navState.copy(
            canGoBack = wv.canGoBack(),
            canGoForward = wv.canGoForward(),
        )
        holder.navState = next
        holder.navStateCallback(next)
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val container = FrameLayout(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
            val webView = holder.webView ?: createGuardedWebView(
                context = ctx,
                holder = holder,
                isScoutInstance = isScoutInstance,
                seedUrlProvider = { latestSeedUrl },
                mainHandler = mainHandler,
            ).also { holder.webView = it }

            attachWebViewToContainer(webView, container)
            container
        },
        update = { container ->
            // Subscribe to renderer crash recovery nonce so WebView is recreated cleanly on crash
            val crashNonce = holder.renderCrashReloadNonce
            val webView = holder.webView ?: createGuardedWebView(
                context = container.context,
                holder = holder,
                isScoutInstance = isScoutInstance,
                seedUrlProvider = { latestSeedUrl },
                mainHandler = mainHandler,
            ).also {
                holder.webView = it
                if (crashNonce > 0) {
                    val reloadUrl = holder.lastCleanVideoUrl.ifBlank { webUrl }
                    if (reloadUrl.isNotBlank()) {
                        holder.loadedSeedUrl = webUrl
                        it.loadUrl(reloadUrl)
                    }
                }
            }
            attachWebViewToContainer(webView, container)
            if (holder.bridgeReady) {
                val flag = if (isolateVideoInViewport) "true" else "false"
                webView.evaluateJavascript("window.dlSetVideoIsolation && window.dlSetVideoIsolation($flag);", null)
            }
            if (holder.loadedSeedUrl != webUrl && webUrl.isNotBlank()) {
                holder.loadedSeedUrl = webUrl
                holder.lastSniffedMediaUrl = ""
                holder.lastSniffedHeaderCount = 0
                holder.bridgeReady = false
                holder.bridgeDocumentGeneration += 1
                holder.navState = WebNavigationState(
                    currentUrl = webUrl,
                    currentHost = WebNavigationGuard.extractHost(webUrl),
                    isLoading = true,
                )
                holder.navStateCallback(holder.navState)
                webView.loadUrl(webUrl)
            }
        },
    )
}

private fun attachWebViewToContainer(webView: WebView, container: FrameLayout) {
    val existingParent = webView.parent as? ViewGroup
    if (existingParent !== container) {
        existingParent?.removeView(webView)
        container.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
private fun createGuardedWebView(
    context: Context,
    holder: WebStreamSessionHolder,
    isScoutInstance: Boolean,
    seedUrlProvider: () -> String,
    mainHandler: Handler,
): WebView {
    return WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        isFocusable = true
        isFocusableInTouchMode = true
        setOnTouchListener { v, _ ->
            if (!v.hasFocus()) v.requestFocus()
            false
        }
        // Normal hardware window rendering prevents black-frame FBO glitches on HTML5 <video>
        setLayerType(View.LAYER_TYPE_NONE, null)
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        // SupportMultipleWindows=true + onCreateWindow returning false hard-blocks all popup tabs
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.userAgentString =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        fun updateNavState(transform: (WebNavigationState) -> WebNavigationState) {
            val next = transform(holder.navState)
            if (next != holder.navState) {
                holder.navState = next
                holder.navStateCallback(next)
            }
        }

        fun isAuthorizedPageOrigin(pageUrl: String): Boolean {
            val seedDomain = WebNavigationGuard.registrableDomain(
                WebNavigationGuard.extractHost(seedUrlProvider())
            )
            val curHost = WebNavigationGuard.extractHost(pageUrl)
            val curDomain = WebNavigationGuard.registrableDomain(curHost)
            val allowedNow = holder.activeAllowedHostsSnapshot()
            if (seedDomain.isEmpty()) return curDomain.isNotEmpty()
            return curDomain.isNotEmpty() && (
                curDomain == seedDomain ||
                    allowedNow.any { curHost == it || curHost.endsWith(".$it") }
                )
        }

        val sourceWebView = this
        fun isCurrentDocument(documentGeneration: Long): Boolean =
            holder.webView === sourceWebView && documentGeneration == holder.bridgeDocumentGeneration

        val bridge = object {
            @JavascriptInterface
            fun onProgress(posMs: Long, durMs: Long, playing: Boolean, documentGeneration: Long) {
                if (posMs < 0L || durMs < 0L) return
                mainHandler.post {
                    if (!isCurrentDocument(documentGeneration)) return@post
                    val pageUrl = url.orEmpty().ifBlank { holder.navState.currentUrl }
                    if (!isAuthorizedPageOrigin(pageUrl)) return@post
                    holder.playbackCallback(posMs, durMs, playing)
                }
            }

            @JavascriptInterface
            fun onPlaybackDiagnostic(code: String, documentGeneration: Long) {
                val isScoutAudioTelemetry = code.startsWith("scout_audio_")
                val message = when (code) {
                    "" -> ""
                    "play_blocked" -> "The page blocked Play. Open the page controls and tap its Play button."
                    "media_unsupported" -> "The page's media could not be played in this browser."
                    "play_failed" -> "The page could not start playback. Try its Play button or refresh."
                    "play_timeout" -> "Playback has not started. Open the page controls and try Play."
                    "embedded_player" -> "The embedded player is not accessible to app controls. Use the page's Play button."
                    "video_missing" -> "No controllable video was found. Open the page controls and tap Play."
                    "seek_failed" -> "The page could not seek to that position. Wait for the video to load, then try again."
                    else -> if (isScoutAudioTelemetry) null else return
                }
                mainHandler.post {
                    if (!isCurrentDocument(documentGeneration)) return@post
                    if (code.isNotBlank()) {
                        holder.diagnosticCallback(code)
                    }
                    if (message != null) {
                        updateNavState { it.copy(playbackDiagnostic = message) }
                    }
                }
            }

            @JavascriptInterface
            fun onCapturedTracks(cuesJson: String) {
                if (cuesJson.isBlank() || cuesJson.length > 512_000) return
                mainHandler.post {
                    val pageUrl = url.orEmpty().ifBlank { holder.navState.currentUrl }
                    if (!isAuthorizedPageOrigin(pageUrl)) return@post
                    holder.captionsCallback(cuesJson)
                }
            }

            @JavascriptInterface
            fun onDirectMediaUrl(mediaUrl: String) {
                val clean = mediaUrl.trim()
                if (clean.length <= 2048 &&
                    clean.startsWith("http", ignoreCase = true) &&
                    WebNavigationGuard.isLikelyPlayableMediaUrl(clean)
                ) {
                    mainHandler.post {
                        val pageUrl = holder.navState.currentUrl.ifBlank { url.orEmpty() }.ifBlank { seedUrlProvider() }
                        if (!isAuthorizedPageOrigin(pageUrl)) return@post
                        holder.mediaUrlCallback(clean)
                        val origin = runCatching {
                            val u = java.net.URI(pageUrl)
                            if (u.scheme != null && u.host != null) "${u.scheme}://${u.host}" else ""
                        }.getOrDefault("")
                        val cookie = runCatching { CookieManager.getInstance().getCookie(clean) }.getOrNull().orEmpty()
                        val sniffed = SniffedWebMediaStream(
                            url = clean,
                            referer = pageUrl,
                            cookieHeader = cookie,
                            userAgent = settings.userAgentString.orEmpty(),
                            origin = origin,
                            isHlsPlaylist = WebNavigationGuard.isHlsPlaylistUrl(clean),
                        )
                        val headersCount = sniffed.toRequestHeaders().size
                        val isNewUrl = !clean.equals(holder.lastSniffedMediaUrl, ignoreCase = true)
                        if (isNewUrl || headersCount > holder.lastSniffedHeaderCount) {
                            holder.lastSniffedMediaUrl = clean
                            holder.lastSniffedHeaderCount = headersCount
                            holder.sniffedMediaCallback(sniffed)
                        }
                    }
                }
            }

            @JavascriptInterface
            fun onCapturedAudioChunk(startMs: Long, base64Audio: String, mimeType: String) {
                if (startMs < 0L) return
                val cleanMime = mimeType.trim().lowercase().substringBefore(';')
                if (cleanMime !in ALLOWED_AUDIO_MIME_TYPES) return
                if (base64Audio.length !in 64..6_000_000) return
                mainHandler.post {
                    val currentPageUrl = url.orEmpty().ifBlank { holder.navState.currentUrl }
                    if (!isAuthorizedPageOrigin(currentPageUrl)) return@post
                    holder.audioSliceCallback(startMs.coerceAtLeast(0L), base64Audio, cleanMime)
                }
            }

            @JavascriptInterface
            fun onPageMetadata(title: String, author: String, description: String) {
                if (title.isNotBlank() || author.isNotBlank() || description.isNotBlank()) {
                    mainHandler.post {
                        val pageUrl = url.orEmpty().ifBlank { holder.navState.currentUrl }
                        if (!isAuthorizedPageOrigin(pageUrl)) return@post
                        holder.metadataCallback(title.take(180), author.take(120), description.take(1_200))
                    }
                }
            }

            @JavascriptInterface
            fun onPopupBlocked(rawUrl: String) {
                mainHandler.post {
                    val clean = rawUrl.trim()
                    val host = WebNavigationGuard.extractHost(clean).ifBlank { "popup" }
                    updateNavState { cur ->
                        cur.copy(
                            blockedRedirectCount = cur.blockedRedirectCount + 1,
                            lastBlockedUrl = clean.takeIf { it.startsWith("http", ignoreCase = true) } ?: cur.lastBlockedUrl,
                            lastBlockedHost = host,
                        )
                    }
                }
            }

            @JavascriptInterface
            fun onNavHeartbeat(href: String, hasVideo: Boolean, suspectedAdDom: Boolean) {
                mainHandler.post {
                    val host = WebNavigationGuard.extractHost(href)
                    val seedDomain = WebNavigationGuard.registrableDomain(
                        WebNavigationGuard.extractHost(seedUrlProvider())
                    )
                    val curDomain = WebNavigationGuard.registrableDomain(host)
                    val allowedNow = holder.activeAllowedHostsSnapshot()
                    val offDomainWithoutAllow = seedDomain.isNotEmpty() &&
                        curDomain.isNotEmpty() &&
                        curDomain != seedDomain &&
                        host !in allowedNow &&
                        curDomain !in allowedNow
                    val adRedirect = suspectedAdDom ||
                        WebNavigationGuard.isKnownAdOrPromoHost(host, href) ||
                        (!hasVideo && offDomainWithoutAllow)
                    updateNavState { cur ->
                        cur.copy(
                            currentUrl = href.ifBlank { cur.currentUrl },
                            currentHost = host.ifBlank { cur.currentHost },
                            canGoBack = canGoBack(),
                            canGoForward = canGoForward(),
                            hasActiveVideo = hasVideo,
                            isAdRedirectSuspected = adRedirect,
                        )
                    }
                }
            }
        }
        addJavascriptInterface(bridge, "DialogueLensWeb")

        webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                val hitExtra = view?.hitTestResult?.extra?.takeIf { it.startsWith("http", ignoreCase = true) }
                val host = WebNavigationGuard.extractHost(hitExtra).ifBlank { "pop-up" }
                mainHandler.post {
                    updateNavState { cur ->
                        cur.copy(
                            blockedRedirectCount = cur.blockedRedirectCount + 1,
                            lastBlockedUrl = hitExtra ?: cur.lastBlockedUrl,
                            lastBlockedHost = host,
                        )
                    }
                }
                return false
            }
        }

        fun recoverFromBlockedTopFrame(view: WebView?, blockedUrl: String, blockedHost: String) {
            if (view == null) return
            val seed = seedUrlProvider().trim()
            val seedDomain = WebNavigationGuard.registrableDomain(WebNavigationGuard.extractHost(seed))
            val nowMs = SystemClock.elapsedRealtime()
            val shouldBounce = (nowMs - holder.lastBounceAtMs) > 650L
            if (shouldBounce) {
                holder.lastBounceAtMs = nowMs
                view.stopLoading()
                val history = runCatching { view.copyBackForwardList() }.getOrNull()
                var safeHistoryUrl: String? = null
                if (history != null && history.currentIndex > 0) {
                    for (idx in (history.currentIndex - 1) downTo 0) {
                        val candidate = history.getItemAtIndex(idx)?.url.orEmpty()
                        val candHost = WebNavigationGuard.extractHost(candidate)
                        val candDomain = WebNavigationGuard.registrableDomain(candHost)
                        if (candidate.startsWith("http", ignoreCase = true) &&
                            (seedDomain.isEmpty() || candDomain == seedDomain) &&
                            !WebNavigationGuard.isLikelyRedirectorUrl(candidate) &&
                            !WebNavigationGuard.isKnownAdOrPromoHost(candHost, candidate)
                        ) {
                            safeHistoryUrl = candidate
                            break
                        }
                    }
                }
                val fallbackClean = safeHistoryUrl
                    ?: holder.lastCleanVideoUrl.takeIf { it.startsWith("http", ignoreCase = true) }
                    ?: seed
                if (fallbackClean.isNotBlank()) {
                    view.loadUrl(fallbackClean)
                }
            }
            mainHandler.post {
                updateNavState { cur ->
                    cur.copy(
                        blockedRedirectCount = cur.blockedRedirectCount + 1,
                        lastBlockedUrl = blockedUrl.takeIf { it.startsWith("http", ignoreCase = true) } ?: cur.lastBlockedUrl,
                        lastBlockedHost = blockedHost.ifBlank { "redirect" },
                        isAdRedirectSuspected = false,
                        isLoading = false,
                    )
                }
            }
        }

        fun injectGuardScript(view: WebView?, onInjected: (() -> Unit)? = null) {
            if (view == null) return
            val documentGeneration = holder.bridgeDocumentGeneration
            val seedDomain = WebNavigationGuard.registrableDomain(
                WebNavigationGuard.extractHost(seedUrlProvider())
            )
            view.evaluateJavascript(
                buildWebStreamHookScript(
                    isScoutInstance = isScoutInstance,
                    seedDomain = seedDomain,
                    initialIsolate = holder.isolateVideoInViewport,
                    initialMuted = holder.desiredMuted,
                    initialPlaying = holder.desiredPlaying,
                    documentGeneration = documentGeneration,
                ),
                {
                    if (view === holder.webView && documentGeneration == holder.bridgeDocumentGeneration) {
                        onInjected?.invoke()
                    }
                },
            )
        }

        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val targetUrl = request?.url?.toString().orEmpty()
                if (targetUrl.isBlank()) {
                    return super.shouldInterceptRequest(view, request)
                }
                val allowed = holder.activeAllowedHostsSnapshot()
                val seed = seedUrlProvider().trim()
                if (request?.isForMainFrame == true) {
                    if (!targetUrl.equals(seed, ignoreCase = true)) {
                        val decision = WebNavigationGuard.evaluateTopFrameNavigation(
                            seedUrl = seed,
                            targetUrl = targetUrl,
                            isRedirect = true,
                            hasUserGesture = request.hasGesture(),
                            temporarilyAllowedHosts = allowed,
                        )
                        if (decision is RedirectDecision.Block) {
                            mainHandler.post {
                                recoverFromBlockedTopFrame(view, decision.targetUrl, decision.host)
                            }
                            return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                    }
                    return super.shouldInterceptRequest(view, request)
                }
                val reqHeaders = request?.requestHeaders.orEmpty()
                val isSubframeDest = reqHeaders["Sec-Fetch-Dest"].equals("iframe", ignoreCase = true)
                if (WebNavigationGuard.shouldBlockSubresource(seed, targetUrl, allowed) ||
                    (isScoutInstance && isSubframeDest &&
                        WebNavigationGuard.evaluateSubframeRequest(
                            seedUrl = seed,
                            subframeUrl = targetUrl,
                            temporarilyAllowedHosts = allowed,
                            strictScoutSubframes = true,
                        ) is RedirectDecision.Block)
                ) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }

                // Sniff real progressive or HLS media streams + HTTP headers for silent lookahead audio decoding
                val acceptHeader = reqHeaders["Accept"].orEmpty()
                val fetchDest = reqHeaders["Sec-Fetch-Dest"].orEmpty()
                if (WebNavigationGuard.isLikelyPlayableMediaUrl(targetUrl, acceptHeader, fetchDest)) {
                    val isHls = WebNavigationGuard.isHlsPlaylistUrl(targetUrl)
                    val pageReferer = reqHeaders["Referer"]
                        ?.takeIf { it.isNotBlank() }
                        ?: holder.navState.currentUrl.ifBlank { seed }
                    val reqOrigin = reqHeaders["Origin"].orEmpty().ifBlank {
                        runCatching {
                            val u = java.net.URI(pageReferer)
                            if (u.scheme != null && u.host != null) "${u.scheme}://${u.host}" else ""
                        }.getOrDefault("")
                    }
                    val reqUa = reqHeaders["User-Agent"]?.takeIf { it.isNotBlank() }
                        ?: settings.userAgentString.orEmpty()
                    val cookie = runCatching { CookieManager.getInstance().getCookie(targetUrl) }.getOrNull().orEmpty()
                    val sniffed = SniffedWebMediaStream(
                        url = targetUrl,
                        referer = pageReferer,
                        cookieHeader = cookie,
                        userAgent = reqUa,
                        origin = reqOrigin,
                        isHlsPlaylist = isHls,
                    )
                    val headersCount = sniffed.toRequestHeaders().size
                    val isSameUrl = targetUrl.equals(holder.lastSniffedMediaUrl, ignoreCase = true)
                    val shouldEmit = holder.lastSniffedMediaUrl.isBlank() ||
                        (isHls && !WebNavigationGuard.isHlsPlaylistUrl(holder.lastSniffedMediaUrl)) ||
                        (!isSameUrl && isHls && targetUrl.contains("master", ignoreCase = true)) ||
                        (isSameUrl && headersCount > holder.lastSniffedHeaderCount)
                    if (shouldEmit) {
                        holder.lastSniffedMediaUrl = targetUrl
                        holder.lastSniffedHeaderCount = headersCount
                        mainHandler.post {
                            holder.mediaUrlCallback(targetUrl)
                            holder.sniffedMediaCallback(sniffed)
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val targetUrl = request?.url?.toString().orEmpty()
                if (targetUrl.isBlank()) return false
                val allowed = holder.activeAllowedHostsSnapshot()
                val decision = if (request?.isForMainFrame != false) {
                    WebNavigationGuard.evaluateTopFrameNavigation(
                        seedUrl = seedUrlProvider(),
                        targetUrl = targetUrl,
                        isRedirect = request?.isRedirect == true,
                        hasUserGesture = request?.hasGesture() == true,
                        temporarilyAllowedHosts = allowed,
                    )
                } else {
                    WebNavigationGuard.evaluateSubframeRequest(
                        seedUrl = seedUrlProvider(),
                        subframeUrl = targetUrl,
                        temporarilyAllowedHosts = allowed,
                        strictScoutSubframes = isScoutInstance,
                    )
                }
                if (decision is RedirectDecision.Block) {
                    if (request?.isForMainFrame != false) {
                        mainHandler.post {
                            updateNavState { cur ->
                                cur.copy(
                                    blockedRedirectCount = cur.blockedRedirectCount + 1,
                                    lastBlockedUrl = decision.targetUrl,
                                    lastBlockedHost = decision.host,
                                )
                            }
                        }
                    }
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                holder.bridgeReady = false
                holder.bridgeDocumentGeneration += 1
                val cleanUrl = url.orEmpty()
                val host = WebNavigationGuard.extractHost(cleanUrl)
                val allowed = holder.activeAllowedHostsSnapshot()
                val decision = WebNavigationGuard.evaluateTopFrameNavigation(
                    seedUrl = seedUrlProvider(),
                    targetUrl = cleanUrl,
                    isRedirect = true,
                    hasUserGesture = false,
                    temporarilyAllowedHosts = allowed,
                )
                if (decision is RedirectDecision.Block) {
                    recoverFromBlockedTopFrame(view, decision.targetUrl, decision.host)
                    return
                }
                if (cleanUrl.startsWith("http", ignoreCase = true) && !WebNavigationGuard.isLikelyRedirectorUrl(cleanUrl)) {
                    holder.lastCleanVideoUrl = cleanUrl
                }
                // Inject anti-popup & overlay guard immediately on page start so early Play taps are already protected
                injectGuardScript(view)
                val adHost = WebNavigationGuard.isKnownAdOrPromoHost(host, cleanUrl)
                mainHandler.post {
                    updateNavState { cur ->
                        cur.copy(
                            currentUrl = cleanUrl.ifBlank { cur.currentUrl },
                            currentHost = host.ifBlank { cur.currentHost },
                            canGoBack = view?.canGoBack() == true,
                            canGoForward = view?.canGoForward() == true,
                            isLoading = true,
                            hasActiveVideo = false,
                            playbackDiagnostic = "",
                            isAdRedirectSuspected = adHost,
                        )
                    }
                }
            }

            override fun onLoadResource(view: WebView?, url: String?) {
                super.onLoadResource(view, url)
                val now = SystemClock.elapsedRealtime()
                if (!holder.bridgeReady && now - holder.lastEarlyInjectAtMs > 550L) {
                    holder.lastEarlyInjectAtMs = now
                    injectGuardScript(view)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                val cleanUrl = url.orEmpty()
                val host = WebNavigationGuard.extractHost(cleanUrl)
                val decision = WebNavigationGuard.evaluateTopFrameNavigation(
                    seedUrl = seedUrlProvider(),
                    targetUrl = cleanUrl,
                    isRedirect = true,
                    hasUserGesture = false,
                    temporarilyAllowedHosts = holder.activeAllowedHostsSnapshot(),
                )
                if (decision is RedirectDecision.Block) {
                    recoverFromBlockedTopFrame(view, decision.targetUrl, decision.host)
                    return
                }
                if (cleanUrl.startsWith("http", ignoreCase = true) && !WebNavigationGuard.isLikelyRedirectorUrl(cleanUrl)) {
                    holder.lastCleanVideoUrl = cleanUrl
                }
                mainHandler.post {
                    updateNavState { cur ->
                        cur.copy(
                            currentUrl = cleanUrl.ifBlank { cur.currentUrl },
                            currentHost = host.ifBlank { cur.currentHost },
                            canGoBack = view?.canGoBack() == true,
                            canGoForward = view?.canGoForward() == true,
                        )
                    }
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                mainHandler.post {
                    if (holder.webView === view) {
                        val lastUrl = holder.lastCleanVideoUrl.ifBlank { seedUrlProvider() }
                        holder.dispose()
                        holder.loadedSeedUrl = null
                        holder.lastCleanVideoUrl = lastUrl
                        updateNavState { cur ->
                            cur.copy(
                                isLoading = true,
                                hasActiveVideo = false,
                                playbackDiagnostic = "WebView renderer restarted — reloading stream",
                            )
                        }
                        holder.renderCrashReloadNonce++
                    }
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectGuardScript(view) { holder.bridgeReady = true }
                val cleanUrl = url.orEmpty()
                val host = WebNavigationGuard.extractHost(cleanUrl)
                mainHandler.post {
                    updateNavState { cur ->
                        cur.copy(
                            currentUrl = cleanUrl.ifBlank { cur.currentUrl },
                            currentHost = host.ifBlank { cur.currentHost },
                            canGoBack = view?.canGoBack() == true,
                            canGoForward = view?.canGoForward() == true,
                            isLoading = false,
                        )
                    }
                }
            }
        }
    }
}

private fun buildWebStreamHookScript(
    isScoutInstance: Boolean,
    seedDomain: String,
    initialIsolate: Boolean,
    initialMuted: Boolean,
    initialPlaying: Boolean = false,
    documentGeneration: Long = 0L,
): String {
    val safeSeedDomain = seedDomain.replace("'", "")
    return """
(function() {
  var isScout = ${if (isScoutInstance) "true" else "false"};
  window.__dlDocumentGeneration = $documentGeneration;
  var seedDomain = '$safeSeedDomain';
  window.__dlIsolateVideo = ${if (initialIsolate) "true" else "false"};
  window.__dlDesiredMuted = ${if (initialMuted || isScoutInstance) "true" else "false"};
  if (window.__dlWebHookInstalled) {
    if (window.dlWebSetMuted) window.dlWebSetMuted(window.__dlDesiredMuted);
    if (window.dlSetVideoIsolation) window.dlSetVideoIsolation(window.__dlIsolateVideo);
    if (window.__dlScanTracks) window.__dlScanTracks();
    return;
  }
  window.__dlWebHookInstalled = true;
  window.__dlHookVersion = 6;
  window.__dlDesiredPlaying = ${if (initialPlaying) "true" else "false"};
  window.__dlLastTrackSig = '';
  window.__dlLastDirectSrc = '';
  window.__dlLastMetaSig = '';
  window.__dlLastNavSig = '';
  window.__dlHasPlayedOnce = false;
  window.__dlPlayGraceUntil = window.__dlDesiredPlaying ? (Date.now() + 3500) : 0;
  window.__dlPlayKickDeadline = window.__dlDesiredPlaying ? (Date.now() + 8000) : 0;
  window.__dlLastPlayKickAt = 0;
  window.__dlPlayAttemptId = 0;
  window.__dlPlaybackDiagnostic = '';
  window.__dlPendingSeek = null;
  window.__dlSeekAttemptTarget = null;
  window.__dlSeekAttemptDeadline = 0;
  window.__dlLastSeekAttemptAt = 0;
  window.__dlLastPositionMs = 0;
  window.__dlLastDurationMs = 0;
  window.__dlAudioCapStarted = false;
  window.__dlIsolatedTarget = null;
  window.__dlIsolatedMedia = null;
  window.__dlAudioTarget = null;
  window.__dlPlayStateHandler = null;

  function notifyPopupBlocked(url) {
    try {
      if (window.DialogueLensWeb && window.DialogueLensWeb.onPopupBlocked) {
        window.DialogueLensWeb.onPopupBlocked(String(url || 'popup'));
      }
    } catch (e) {}
  }

  function reportCandidateStreamUrl(rawUrl) {
    if (!rawUrl || !window.DialogueLensWeb || !window.DialogueLensWeb.onDirectMediaUrl) return;
    var s = String(rawUrl).trim();
    if (s.indexOf('http') !== 0) return;
    var low = s.toLowerCase();
    if (low.indexOf('.m3u8') !== -1 || low.indexOf('.mp4') !== -1 || low.indexOf('.webm') !== -1 ||
        low.indexOf('.m4a') !== -1 || low.indexOf('mime=video') !== -1 || low.indexOf('mime=audio') !== -1) {
      if (low.indexOf('preview') === -1 && low.indexOf('thumb') === -1 && low.indexOf('sprite') === -1) {
        try { window.DialogueLensWeb.onDirectMediaUrl(s); } catch (e) {}
      }
    }
  }

  // Passively observe JS network requests for HLS .m3u8 or progressive MP4 CDN streams
  try {
    var origFetch = window.fetch;
    if (origFetch) {
      window.fetch = function(input) {
        try {
          var u = typeof input === 'string' ? input : (input && input.url ? input.url : '');
          reportCandidateStreamUrl(u);
        } catch (e) {}
        return origFetch.apply(this, arguments);
      };
    }
  } catch (e) {}
  try {
    var origXhrOpen = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function(method, url) {
      try { reportCandidateStreamUrl(url); } catch (e) {}
      return origXhrOpen.apply(this, arguments);
    };
  } catch (e) {}

  // Neutralize JS popunders and window.open ad tabs immediately
  try {
    window.open = function(u) {
      notifyPopupBlocked(u);
      return null;
    };
  } catch (e) {}

  function isOffsiteAdHref(rawHref) {
    if (!rawHref) return false;
    var low = String(rawHref).trim().toLowerCase();
    if (!low || low.indexOf('#') === 0 || low.indexOf('javascript:') === 0) return false;
    if (low.indexOf('http') !== 0 && low.indexOf('//') !== 0) return false;
    try {
      var u = new URL(rawHref, location.href);
      var h = (u.hostname || '').toLowerCase().replace(/^www\./, '');
      if (seedDomain && h !== seedDomain && h.indexOf('.' + seedDomain) === -1) {
        return true;
      }
    } catch (e) {}
    return false;
  }

  function neutralizeClickShields(video) {
    if (!video) return;
    try {
      var vRect = video.getBoundingClientRect();
      if (!vRect || vRect.width < 60 || vRect.height < 40) return;
      var els = document.querySelectorAll('a, div, ins, iframe');
      for (var i = 0; i < Math.min(els.length, 100); i++) {
        var el = els[i];
        if (!el || el === video || el.contains(video) || video.contains(el)) continue;
        var st = window.getComputedStyle(el);
        if (!st || st.display === 'none' || st.visibility === 'hidden' || st.pointerEvents === 'none') continue;
        var r = el.getBoundingClientRect();
        var coversVideo = r.width >= vRect.width * 0.72 && r.height >= vRect.height * 0.72 &&
          r.left <= vRect.left + 24 && r.top <= vRect.top + 24;
        if (coversVideo) {
          var z = parseInt(st.zIndex || '0', 10) || 0;
          var op = parseFloat(st.opacity || '1');
          var emptyOverlay = ((el.innerText || '').trim().length === 0) && (op < 0.25 || st.backgroundColor === 'rgba(0, 0, 0, 0)' || st.backgroundColor === 'transparent');
          var externalLink = el.tagName === 'A' && isOffsiteAdHref(el.getAttribute('href'));
          if ((emptyOverlay && z >= 2) || externalLink) {
            el.dataset.dlShieldBlocked = '1';
            el.style.pointerEvents = 'none';
            if (externalLink) el.style.display = 'none';
          }
        }
      }
    } catch (e) {}
  }

  function hidePromoOverlays(primaryVideo) {
    try {
      var candidates = document.querySelectorAll('div, aside, section, ins');
      for (var i = 0; i < Math.min(candidates.length, 120); i++) {
        var el = candidates[i];
        if (!el || (primaryVideo && (el === primaryVideo || el.contains(primaryVideo) || primaryVideo.contains(el)))) continue;
        if (el.dataset && el.dataset.dlPromoHidden === '1') continue;
        var txt = ((el.innerText || '') + ' ' + (el.className || '') + ' ' + (el.id || '')).toLowerCase().slice(0, 500);
        var isCamPromo = txt.indexOf('stripchat') >= 0 ||
          txt.indexOf('chaturbate') >= 0 ||
          txt.indexOf('faphouse') >= 0 ||
          txt.indexOf('mega sale') >= 0 ||
          (txt.indexOf('create free account') >= 0 && txt.indexOf('models') >= 0) ||
          (txt.indexOf('join free') >= 0 && txt.indexOf('private shows') >= 0);
        if (isCamPromo) {
          el.dataset.dlPromoHidden = '1';
          el.style.setProperty('display', 'none', 'important');
        }
      }
    } catch (e) {}
  }

  function injectBaseStyles() {
    if (document.getElementById('dl-hide-native-captions')) return;
    var style = document.createElement('style');
    style.id = 'dl-hide-native-captions';
    style.textContent =
      'video::-webkit-media-text-track-display { display: none !important; } ' +
      'video::cue { opacity: 0 !important; color: transparent !important; background: transparent !important; } ' +
      'html.dl-isolated-root, body.dl-isolated-root { overflow: hidden !important; background: #000 !important; margin: 0 !important; padding: 0 !important; } ' +
      '.dl-isolated-hidden { visibility: hidden !important; opacity: 0 !important; pointer-events: none !important; } ' +
      '.dl-isolated-ancestor { overflow: visible !important; transform: none !important; clip-path: none !important; filter: none !important; z-index: auto !important; } ' +
      '.dl-isolated-stage { position: fixed !important; top: 0 !important; left: 0 !important; right: 0 !important; bottom: 0 !important; ' +
      'width: 100vw !important; height: 100vh !important; min-width: 100vw !important; min-height: 100vh !important; ' +
      'max-width: 100vw !important; max-height: 100vh !important; margin: 0 !important; padding: 0 !important; ' +
      'background: #000 !important; z-index: 2147483000 !important; display: block !important; } ' +
      '.dl-isolated-stage video { width: 100% !important; height: 100% !important; ' +
      'max-width: 100vw !important; max-height: 100vh !important; object-fit: contain !important; margin: auto !important; background: #000 !important; } ' +
      'video.dl-isolated-stage { object-fit: contain !important; } ' +
      '.dl-isolated-stage iframe, iframe.dl-isolated-stage { width: 100vw !important; height: 100vh !important; border: 0 !important; }';
    (document.head || document.documentElement).appendChild(style);
  }

  function clearVideoIsolation() {
    try {
      if (document.documentElement) document.documentElement.classList.remove('dl-isolated-root');
      if (document.body) document.body.classList.remove('dl-isolated-root');
      document.querySelectorAll('.dl-isolated-stage').forEach(function(n) { n.classList.remove('dl-isolated-stage'); });
      document.querySelectorAll('.dl-isolated-hidden').forEach(function(n) { n.classList.remove('dl-isolated-hidden'); });
      document.querySelectorAll('.dl-isolated-ancestor').forEach(function(n) { n.classList.remove('dl-isolated-ancestor'); });
      window.__dlIsolatedTarget = null;
      window.__dlIsolatedMedia = null;
    } catch (e) {}
  }

  function resolvePlayerWrapper(mediaEl) {
    if (!mediaEl) return null;
    // Only keep a site's custom controls when their player root has the same boundary as the video.
    // A compact page container can also hold server selectors and must not become the video stage.
    if (isScout || (mediaEl.tagName || '').toLowerCase() === 'iframe') {
      return mediaEl;
    }
    var vRect = mediaEl.getBoundingClientRect();
    var best = mediaEl;
    var cur = mediaEl.parentElement;
    for (var depth = 0; depth < 4 && cur && cur !== document.body && cur !== document.documentElement; depth++) {
      var tag = (cur.tagName || '').toLowerCase();
      if (tag === 'main' || tag === 'body' || tag === 'article' || tag === 'section') break;
      var cls = ((cur.className || '') + ' ' + (cur.id || '')).toLowerCase();
      var r = cur.getBoundingClientRect();
      var sameBoundary = vRect.width > 0 && vRect.height > 0 && r.width > 0 && r.height > 0 &&
        Math.abs(r.left - vRect.left) <= 4 && Math.abs(r.top - vRect.top) <= 4 &&
        Math.abs(r.width - vRect.width) <= 8 && Math.abs(r.height - vRect.height) <= 8;
      var looksLikePlayer = cls.indexOf('player') >= 0 || cls.indexOf('vjs') >= 0 ||
        cls.indexOf('plyr') >= 0 || cls.indexOf('jw') >= 0 || cls.indexOf('video-wrap') >= 0;
      if (!sameBoundary) break;
      if (looksLikePlayer && cur.querySelectorAll('video, iframe').length === 1) {
        best = cur;
      }
      cur = cur.parentElement;
    }
    return best;
  }

  function applyVideoIsolation(mediaEl) {
    if (!window.__dlIsolateVideo || !mediaEl) {
      clearVideoIsolation();
      return;
    }
    try {
      if (mediaEl.ownerDocument !== document) {
        // Accessible iframe video: isolate its frame element in the parent document
        var iframes = document.querySelectorAll('iframe');
        for (var k = 0; k < iframes.length; k++) {
          try {
            if (iframes[k].contentDocument === mediaEl.ownerDocument) {
              mediaEl = iframes[k];
              break;
            }
          } catch (err) {}
        }
      }
      var existing = window.__dlIsolatedTarget;
      if (window.__dlIsolatedMedia === mediaEl && existing && existing.isConnected &&
          (existing === mediaEl || existing.contains(mediaEl)) && existing.classList.contains('dl-isolated-stage')) return;
      // Choose from the original page layout once per media element, never from our own resized result.
      clearVideoIsolation();
      var stage = resolvePlayerWrapper(mediaEl);
      if (!stage) return;
      window.__dlIsolatedTarget = stage;
      window.__dlIsolatedMedia = mediaEl;
      if (document.documentElement) document.documentElement.classList.add('dl-isolated-root');
      if (document.body) document.body.classList.add('dl-isolated-root');
      stage.classList.add('dl-isolated-stage');
      var cur = stage;
      while (cur && cur.parentElement && cur !== document.documentElement) {
        var p = cur.parentElement;
        p.classList.add('dl-isolated-ancestor');
        var kids = p.children;
        for (var i = 0; i < kids.length; i++) {
          if (kids[i] !== cur && kids[i].tagName !== 'SCRIPT' && kids[i].tagName !== 'STYLE') {
            kids[i].classList.add('dl-isolated-hidden');
          }
        }
        cur = p;
      }
    } catch (e) {}
  }

  window.dlSetVideoIsolation = function(enabled) {
    window.__dlIsolateVideo = !!enabled;
    if (!window.__dlIsolateVideo) {
      clearVideoIsolation();
    } else {
      var target = findPrimaryVideo() || findFallbackPlayerIframe();
      if (target) applyVideoIsolation(target);
    }
  };

  // Capture-phase touch/pointer/click interceptor stops offsite links & invisible hijack overlays before site scripts fire
  function handlePotentialHijackEvent(ev) {
    var node = ev.target;
    while (node && node !== document.body && node !== document.documentElement) {
      if (node.dataset && node.dataset.dlShieldBlocked === '1') {
        ev.preventDefault();
        ev.stopPropagation();
        if (ev.stopImmediatePropagation) ev.stopImmediatePropagation();
        return false;
      }
      if (node.tagName === 'A') {
        var href = node.getAttribute('href') || '';
        var tgt = (node.getAttribute('target') || '').toLowerCase();
        if (tgt === '_blank' || isOffsiteAdHref(href)) {
          ev.preventDefault();
          ev.stopPropagation();
          if (ev.stopImmediatePropagation) ev.stopImmediatePropagation();
          notifyPopupBlocked(href || 'blank-tab');
          return false;
        }
      }
      node = node.parentElement;
    }
  }
  ['touchstart', 'pointerdown', 'mousedown', 'click'].forEach(function(evtName) {
    document.addEventListener(evtName, handlePotentialHijackEvent, true);
  });

  try {
    var origAnchorClick = HTMLAnchorElement.prototype.click;
    HTMLAnchorElement.prototype.click = function() {
      var href = this.getAttribute('href') || '';
      var tgt = (this.getAttribute('target') || '').toLowerCase();
      if (tgt === '_blank' || isOffsiteAdHref(href)) {
        notifyPopupBlocked(href || 'programmatic-click');
        return;
      }
      return origAnchorClick.apply(this, arguments);
    };
  } catch (e) {}

  function reportPageMetadata() {
    if (!window.DialogueLensWeb || !window.DialogueLensWeb.onPageMetadata) return;
    function metaContent(selector) {
      var el = document.querySelector(selector);
      return el ? (el.getAttribute('content') || '').trim() : '';
    }
    var title = metaContent('meta[property="og:title"]') || metaContent('meta[name="twitter:title"]') || (document.title || '').trim();
    var author = metaContent('meta[name="author"]') || metaContent('meta[property="og:site_name"]') || '';
    var desc = metaContent('meta[property="og:description"]') || metaContent('meta[name="description"]') || '';
    var sig = title + '|' + author + '|' + desc.substring(0, 120);
    if ((title || author || desc) && sig !== window.__dlLastMetaSig) {
      window.__dlLastMetaSig = sig;
      try {
        window.DialogueLensWeb.onPageMetadata(title, author, desc.substring(0, 900));
      } catch (e) {}
    }
  }

  function hasMediaSourceOrData(v) {
    if (!v) return false;
    var hasSource = !!(v.currentSrc || v.src || (v.querySelector && v.querySelector('source')));
    var hasData = !v.paused || v.readyState >= 1 || (v.videoWidth > 0 && v.videoHeight > 0) ||
      (isFinite(v.duration) && v.duration > 0);
    return hasSource || hasData;
  }

  function scoreVideoCandidate(v) {
    var r = v.getBoundingClientRect();
    var area = Math.max(0, r.width * r.height);
    var score = area;
    if (!v.paused && !v.ended) score += 200000;
    if (v.readyState >= 2) score += 80000;
    if (v.videoWidth > 0 && v.videoHeight > 0) score += 45000;
    if (isFinite(v.duration) && v.duration > 20) score += 60000;
    if (v.loop && !v.controls && (!isFinite(v.duration) || v.duration <= 20)) score -= 90000;
    if (v.currentSrc || v.src || (v.querySelector && v.querySelector('source'))) score += 15000;
    if (!hasMediaSourceOrData(v)) score -= 500000;
    return score;
  }

  function findPrimaryVideo() {
    var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
    var frames = document.querySelectorAll('iframe');
    for (var i = 0; i < frames.length; i++) {
      try {
        var doc = frames[i].contentDocument;
        if (doc) {
          var subVids = doc.querySelectorAll('video');
          for (var j = 0; j < subVids.length; j++) vids.push(subVids[j]);
        }
      } catch (e) {}
    }
    if (!vids.length) return null;
    vids.sort(function(a, b) {
      return scoreVideoCandidate(b) - scoreVideoCandidate(a);
    });
    var top = vids[0];
    if (!top) return null;
    if (!hasMediaSourceOrData(top) && findFallbackPlayerIframe()) {
      return null;
    }
    var r = top.getBoundingClientRect();
    var usable = (r.width >= 60 && r.height >= 40) || !top.paused || (isFinite(top.duration) && top.duration > 0);
    return usable ? top : null;
  }

  function findFallbackPlayerIframe() {
    var frames = Array.prototype.slice.call(document.querySelectorAll('iframe'));
    var best = null;
    var bestArea = 0;
    for (var i = 0; i < frames.length; i++) {
      var f = frames[i];
      var src = (f.getAttribute('src') || '').toLowerCase();
      if (!src || src.indexOf('stripchat') >= 0 || src.indexOf('chaturbate') >= 0 || src.indexOf('exosrv') >= 0 ||
          src.indexOf('doubleclick') >= 0 || src.indexOf('googlesyndication') >= 0 ||
          src.indexOf('juicyads') >= 0 || src.indexOf('trafficjunky') >= 0) continue;
      var r = f.getBoundingClientRect();
      var area = r.width * r.height;
      var allowAttr = (f.getAttribute('allow') || '').toLowerCase();
      var looksEmbed = src.indexOf('embed') >= 0 || src.indexOf('player') >= 0 || src.indexOf('video') >= 0 ||
        src.indexOf('/e/') >= 0 || f.hasAttribute('allowfullscreen') ||
        allowAttr.indexOf('fullscreen') >= 0 || allowAttr.indexOf('autoplay') >= 0;
      if (looksEmbed && r.width >= 200 && r.height >= 120 && area > bestArea) {
        bestArea = area;
        best = f;
      }
    }
    return best;
  }

  function checkAdLandingDom(hasVideo) {
    if (hasVideo) return false;
    try {
      var txt = ((document.body && document.body.innerText) || '').toLowerCase().slice(0, 1500);
      var titleLow = (document.title || '').toLowerCase();
      var combined = titleLow + ' ' + txt;
      return combined.indexOf('stripchat') >= 0 ||
        combined.indexOf('chaturbate') >= 0 ||
        (combined.indexOf('create free account') >= 0 && combined.indexOf('models') >= 0) ||
        (combined.indexOf('join free') >= 0 && combined.indexOf('private shows') >= 0);
    } catch (e) {
      return false;
    }
  }

  function reportNavHeartbeat(hasVideo) {
    if (!window.DialogueLensWeb || !window.DialogueLensWeb.onNavHeartbeat) return;
    var adDom = checkAdLandingDom(hasVideo);
    var href = String(location.href || '');
    var sig = href + '|' + (hasVideo ? '1' : '0') + '|' + (adDom ? '1' : '0');
    if (sig !== window.__dlLastNavSig) {
      window.__dlLastNavSig = sig;
      try {
        window.DialogueLensWeb.onNavHeartbeat(href, !!hasVideo, !!adDom);
      } catch (e) {}
    }
  }

  function reportDirectSrc(video) {
    if (!video || !window.DialogueLensWeb) return;
    var src = video.currentSrc || video.src || '';
    if (!src) {
      var srcEl = video.querySelector('source');
      if (srcEl && srcEl.src) src = srcEl.src;
    }
    if (src && src.indexOf('http') === 0 && src !== window.__dlLastDirectSrc) {
      window.__dlLastDirectSrc = src;
      try {
        window.DialogueLensWeb.onDirectMediaUrl(src);
      } catch (e) {}
    }
  }

  function reportScoutAudioDiag(code) {
    if (!code || window.__dlLastScoutAudioDiag === code) return;
    window.__dlLastScoutAudioDiag = code;
    try {
      if (window.DialogueLensWeb && window.DialogueLensWeb.onPlaybackDiagnostic) {
        window.DialogueLensWeb.onPlaybackDiagnostic(code, window.__dlDocumentGeneration || 0);
      }
    } catch (e) {}
  }

  function tryStartAudioCapture(video) {
    if (!isScout || window.__dlAudioCapStarted || !video) return;
    if (!window.MediaRecorder) {
      reportScoutAudioDiag('scout_audio_no_mediarecorder');
      return;
    }
    var mime = MediaRecorder.isTypeSupported('audio/webm;codecs=opus')
      ? 'audio/webm;codecs=opus'
      : (MediaRecorder.isTypeSupported('audio/webm') ? 'audio/webm' : '');
    if (!mime) {
      reportScoutAudioDiag('scout_audio_unsupported_mime');
      return;
    }
    try {
      var audioOnly = null;
      var usedWebAudioTap = false;
      var AudioCtx = window.AudioContext || window.webkitAudioContext;
      // Prefer a silent Web Audio API tap: disconnecting from ctx.destination keeps phone speakers
      // 100% silent while allowing video.muted=false & volume=1 so real audio reaches MediaRecorder.
      if (AudioCtx && !video.__dlWebAudioFailed) {
        try {
          var ctx = video.__dlScoutAudioCtx || new AudioCtx();
          var srcNode = video.__dlScoutSourceNode || ctx.createMediaElementSource(video);
          var destNode = video.__dlScoutDestNode || ctx.createMediaStreamDestination();
          var analyser = video.__dlScoutAnalyser || ctx.createAnalyser();
          analyser.fftSize = 256;
          if (!video.__dlScoutSourceNode) {
            srcNode.connect(analyser);
            analyser.connect(destNode);
            // Intentionally NOT connected to ctx.destination so Scout never plays on speakers.
          }
          video.__dlScoutAudioCtx = ctx;
          video.__dlScoutSourceNode = srcNode;
          video.__dlScoutDestNode = destNode;
          video.__dlScoutAnalyser = analyser;
          if (ctx.state === 'suspended' && typeof ctx.resume === 'function') {
            try { ctx.resume(); } catch (e) {}
          }
          var webAudioTracks = destNode.stream && destNode.stream.getAudioTracks ? destNode.stream.getAudioTracks() : [];
          if (webAudioTracks && webAudioTracks.length > 0) {
            audioOnly = new MediaStream(webAudioTracks);
            usedWebAudioTap = true;
            window.__dlScoutWebAudioActive = true;
            applyDesiredAudioState(video);
            reportScoutAudioDiag('scout_audio_webaudio_started');
            setTimeout(function() {
              try {
                if (!video.__dlScoutAnalyser) return;
                var buf = new Uint8Array(video.__dlScoutAnalyser.fftSize);
                video.__dlScoutAnalyser.getByteTimeDomainData(buf);
                var maxDev = 0;
                for (var k = 0; k < buf.length; k++) {
                  var d = Math.abs(buf[k] - 128);
                  if (d > maxDev) maxDev = d;
                }
                reportScoutAudioDiag(maxDev > 1 ? 'scout_audio_webaudio_signal_ok' : 'scout_audio_webaudio_silent_cors');
              } catch (e) {}
            }, 1800);
          }
        } catch (waErr) {
          video.__dlWebAudioFailed = true;
          window.__dlScoutWebAudioActive = false;
        }
      }

      if (!audioOnly) {
        var captureFn = video.captureStream || video.mozCaptureStream;
        if (!captureFn) {
          reportScoutAudioDiag('scout_audio_no_capture_stream');
          return;
        }
        var stream = captureFn.call(video);
        var audioTracks = stream.getAudioTracks ? stream.getAudioTracks() : [];
        if (!audioTracks || audioTracks.length === 0) {
          reportScoutAudioDiag('scout_audio_no_tracks');
          return;
        }
        audioOnly = new MediaStream(audioTracks);
        reportScoutAudioDiag(video.muted || video.volume === 0 ? 'scout_audio_capture_stream_muted' : 'scout_audio_capture_stream_ok');
      }

      var sliceStartMs = Math.max(0, Math.round((video.currentTime || 0) * 1000));
      var seekDirty = false;
      var onSeeked = function() {
        sliceStartMs = Math.max(0, Math.round((video.currentTime || 0) * 1000));
        seekDirty = true;
      };
      var resetCapture = function() {
        window.__dlAudioCapStarted = false;
        try { video.removeEventListener('seeked', onSeeked); } catch (e) {}
      };
      video.addEventListener('seeked', onSeeked);
      video.addEventListener('emptied', resetCapture, { once: true });
      video.addEventListener('ended', resetCapture, { once: true });

      var rec = new MediaRecorder(audioOnly, { mimeType: mime });
      rec.onerror = function() {
        reportScoutAudioDiag('scout_audio_recorder_error');
        resetCapture();
      };
      rec.onstop = resetCapture;
      rec.ondataavailable = function(ev) {
        if (seekDirty) {
          seekDirty = false;
          sliceStartMs = Math.max(0, Math.round((video.currentTime || 0) * 1000));
          return;
        }
        if (ev.data && ev.data.size > 1800 && window.DialogueLensWeb) {
          var capturedStart = sliceStartMs;
          sliceStartMs = Math.max(0, Math.round((video.currentTime || 0) * 1000));
          var reader = new FileReader();
          reader.onloadend = function() {
            var res = reader.result || '';
            var comma = res.indexOf(',');
            if (comma > 0) {
              var b64 = res.substring(comma + 1);
              try {
                window.DialogueLensWeb.onCapturedAudioChunk(capturedStart, b64, mime.split(';')[0]);
              } catch (err) {}
            }
          };
          reader.readAsDataURL(ev.data);
        }
      };
      rec.start(6800);
      // Mark started ONLY after MediaRecorder.start() succeeds so transient early calls can retry
      window.__dlAudioCapStarted = true;
    } catch (securityErr) {
      window.__dlAudioCapStarted = false;
      window.__dlScoutWebAudioActive = false;
      reportScoutAudioDiag('scout_audio_cors_blocked');
    }
  }

  function harvestTextTracks(video) {
    if (!video || !video.textTracks || !window.DialogueLensWeb) return;
    var collected = [];
    var hasUsableTrack = false;
    for (var i = 0; i < video.textTracks.length; i++) {
      var track = video.textTracks[i];
      if (track.kind !== 'subtitles' && track.kind !== 'captions') continue;
      if (track.mode === 'disabled') {
        track.mode = 'hidden';
      }
      var cues = track.cues;
      if (cues && cues.length > 0) {
        hasUsableTrack = true;
        if (track.mode === 'showing') track.mode = 'hidden';
        for (var j = 0; j < cues.length; j++) {
          var c = cues[j];
          var txt = (c.text || '').replace(/<[^>]+>/g, '').trim();
          if (txt) {
            collected.push({
              startMs: Math.max(0, Math.round((c.startTime || 0) * 1000)),
              endMs: Math.max(300, Math.round((c.endTime || 0) * 1000)),
              text: txt
            });
          }
        }
        break;
      }
    }
    if (hasUsableTrack && collected.length > 0) {
      var sig = collected.length + ':' + collected[0].startMs + ':' + collected[collected.length - 1].endMs;
      if (sig !== window.__dlLastTrackSig) {
        window.__dlLastTrackSig = sig;
        try {
          window.DialogueLensWeb.onCapturedTracks(JSON.stringify(collected));
        } catch (err) {}
      }
    }
  }

  function applyDesiredAudioState(v) {
    if (!v) return;
    // When Scout has routed the element through a speaker-disconnected WebAudio tap,
    // keep v.muted=false & v.volume=1 so audio flows into MediaRecorder while speakers stay silent.
    var scoutSilentTap = isScout && !!window.__dlScoutWebAudioActive;
    var muted = scoutSilentTap ? false : (isScout || !!window.__dlDesiredMuted);
    var volume = scoutSilentTap ? 1 : (isScout ? 0 : 1);
    try {
      // The Viewer uses the phone's media volume. A site's saved zero gain must not defeat Unmute.
      // defaultMuted reflects the HTML muted attribute, which can otherwise restore a stale default.
      if (muted && !v.muted) v.muted = true;
      if (v.volume !== volume) v.volume = volume;
      if (v.defaultMuted !== muted) v.defaultMuted = muted;
      if (v.muted !== muted) v.muted = muted;
    } catch (e) {}
  }

  function bindAudioTarget(v) {
    if (window.__dlAudioTarget === v) return;
    var events = ['volumechange', 'loadedmetadata', 'play', 'emptied'];
    var stateEvents = ['playing', 'pause', 'ended'];
    var previous = window.__dlAudioTarget;
    var previousHandler = window.__dlAudioPolicyHandler;
    var previousStateHandler = window.__dlPlayStateHandler;
    if (previous && previousHandler) {
      events.forEach(function(name) { previous.removeEventListener(name, previousHandler); });
    }
    if (previous && previousStateHandler) {
      stateEvents.forEach(function(name) { previous.removeEventListener(name, previousStateHandler); });
    }
    window.__dlAudioTarget = v;
    // A rejected promise from a replaced element must not change the current player's state.
    window.__dlPlayAttemptId += 1;
    window.__dlAudioPolicyHandler = null;
    window.__dlPlayStateHandler = null;
    if (!v) return;
    var handler = function() {
      if (window.__dlAudioTarget === v) {
        applyDesiredAudioState(v);
        applyPendingSeek(v);
      }
    };
    var stateHandler = function(ev) {
      if (window.__dlAudioTarget !== v) return;
      var t = ev && ev.type;
      if (t === 'playing') {
        window.__dlHasPlayedOnce = true;
        window.__dlPlayGraceUntil = 0;
        window.__dlPlayKickDeadline = 0;
        reportPlaybackDiagnostic('');
      } else if (t === 'ended') {
        window.__dlDesiredPlaying = false;
        window.__dlPlayGraceUntil = 0;
        window.__dlPlayKickDeadline = 0;
      } else if (t === 'pause') {
        if (window.__dlHasPlayedOnce && Date.now() >= window.__dlPlayGraceUntil && !v.seeking) {
          window.__dlDesiredPlaying = false;
          window.__dlPlayGraceUntil = 0;
          window.__dlPlayKickDeadline = 0;
        }
      }
    };
    window.__dlAudioPolicyHandler = handler;
    window.__dlPlayStateHandler = stateHandler;
    events.forEach(function(name) { v.addEventListener(name, handler); });
    stateEvents.forEach(function(name) { v.addEventListener(name, stateHandler); });
  }

  function reportPlaybackDiagnostic(code) {
    if (window.__dlPlaybackDiagnostic === code) return;
    window.__dlPlaybackDiagnostic = code;
    try {
      if (window.DialogueLensWeb && window.DialogueLensWeb.onPlaybackDiagnostic) {
        window.DialogueLensWeb.onPlaybackDiagnostic(code, window.__dlDocumentGeneration || 0);
      }
    } catch (e) {}
  }

  function hasObservedPlayback(v) {
    return !!v && !v.paused && !v.ended && !v.seeking && v.readyState >= 3;
  }

  function applyPendingSeek(v) {
    if (!v || window.__dlPendingSeek === null || v.readyState < 1) return;
    var nowMs = Date.now();
    if (window.__dlSeekAttemptTarget !== v) {
      window.__dlSeekAttemptTarget = v;
      window.__dlSeekAttemptDeadline = nowMs + 8000;
      window.__dlLastSeekAttemptAt = -Infinity;
    }
    if (nowMs >= window.__dlSeekAttemptDeadline) {
      window.__dlPendingSeek = null;
      reportPlaybackDiagnostic('seek_failed');
      return;
    }
    if (nowMs - window.__dlLastSeekAttemptAt < 650) return;
    window.__dlLastSeekAttemptAt = nowMs;
    try {
      v.currentTime = window.__dlPendingSeek;
      // Consume this request once. Repeated scans and later media replacement must not rewind it.
      window.__dlPendingSeek = null;
      window.__dlSeekAttemptTarget = null;
      if (window.__dlPlaybackDiagnostic === 'seek_failed') reportPlaybackDiagnostic('');
    } catch (e) {
      // Metadata may be present before the media accepts a seek. Retry within the bounded window.
    }
  }

  function kickWebVideoPlay(v) {
    if (!v) return;
    bindAudioTarget(v);
    applyDesiredAudioState(v);
    window.__dlLastPlayKickAt = Date.now();
    var attemptId = ++window.__dlPlayAttemptId;
    var onRejected = function(error) {
      if (!window.__dlDesiredPlaying || window.__dlAudioTarget !== v ||
          window.__dlPlayAttemptId !== attemptId || hasObservedPlayback(v)) return;
      var name = error && error.name;
      // Source changes can abort a pending play(). Only that transient case is retried automatically.
      if (name === 'AbortError') return;
      window.__dlPlayKickDeadline = 0;
      window.__dlPlayGraceUntil = 0;
      reportPlaybackDiagnostic(name === 'NotAllowedError' ? 'play_blocked' :
        name === 'NotSupportedError' ? 'media_unsupported' : 'play_failed');
    };
    if (typeof v.play === 'function') {
      try {
        var p = v.play();
        if (p && typeof p.catch === 'function') p.catch(onRejected);
      } catch (e) { onRejected(e); }
    } else {
      onRejected(null);
    }
  }

  function syncCycle() {
    injectBaseStyles();
    reportPageMetadata();
    var v = findPrimaryVideo();
    var fallbackFrame = v ? null : findFallbackPlayerIframe();
    hidePromoOverlays(v || fallbackFrame);
    reportNavHeartbeat(!!v);
    if (window.__dlIsolateVideo && (v || fallbackFrame)) {
      applyVideoIsolation(v || fallbackFrame);
    }
    bindAudioTarget(v);
    applyDesiredAudioState(v);
    applyPendingSeek(v);
    var nowMs = Date.now();
    if (hasObservedPlayback(v)) {
      window.__dlHasPlayedOnce = true;
      window.__dlPlayKickDeadline = 0;
      if (window.__dlPlaybackDiagnostic !== 'seek_failed') reportPlaybackDiagnostic('');
    } else if (window.__dlDesiredPlaying && window.__dlPlayKickDeadline > 0) {
      if (nowMs >= window.__dlPlayKickDeadline) {
        window.__dlPlayKickDeadline = 0;
        reportPlaybackDiagnostic(v ? 'play_timeout' : fallbackFrame ? 'embedded_player' : 'video_missing');
      } else if (v && !v.ended && v.paused && nowMs - window.__dlLastPlayKickAt >= 650) {
        kickWebVideoPlay(v);
      }
    }
    if (!window.DialogueLensWeb) return;
    if (v) {
      window.__dlLastPositionMs = Math.max(0, Math.round((v.currentTime || 0) * 1000));
      window.__dlLastDurationMs = (isFinite(v.duration) && v.duration > 0) ? Math.round(v.duration * 1000) : 0;
    }
    var curMs = window.__dlLastPositionMs;
    var durMs = window.__dlLastDurationMs;
    // Intent and observed playback are separate: blocked Play, buffering, and missing video stop the clock.
    var playing = hasObservedPlayback(v);
    try {
      window.DialogueLensWeb.onProgress(curMs, durMs, playing, window.__dlDocumentGeneration || 0);
    } catch (err) {}
    if (!v) return;
    neutralizeClickShields(v);
    harvestTextTracks(v);
    reportDirectSrc(v);
    if (isScout && !v.paused && curMs > 500) {
      tryStartAudioCapture(v);
    }
  }

  window.__dlScanTracks = syncCycle;
  reportPageMetadata();
  setInterval(syncCycle, 80);

  window.dlWebPlay = function() {
    var nowMs = Date.now();
    window.__dlDesiredPlaying = true;
    window.__dlPlayGraceUntil = nowMs + 3500;
    window.__dlPlayKickDeadline = nowMs + 8000;
    window.__dlLastPlayKickAt = 0;
    window.__dlPlayAttemptId += 1;
    reportPlaybackDiagnostic('');
    var v = findPrimaryVideo();
    if (v) {
      kickWebVideoPlay(v);
    }
  };
  window.dlWebPause = function() {
    window.__dlDesiredPlaying = false;
    window.__dlPlayGraceUntil = 0;
    window.__dlPlayKickDeadline = 0;
    window.__dlPlayAttemptId += 1;
    reportPlaybackDiagnostic('');
    var v = findPrimaryVideo();
    if (v && v.pause) v.pause();
  };
  window.dlWebSetMuted = function(muted) {
    window.__dlDesiredMuted = isScout || !!muted;
    var v = findPrimaryVideo();
    bindAudioTarget(v);
    applyDesiredAudioState(v);
  };
  window.dlWebMute = function() { window.dlWebSetMuted(true); };
  window.dlWebUnmute = function() { window.dlWebSetMuted(false); };
  window.dlWebRate = function(r) { var v = findPrimaryVideo(); if (v) v.playbackRate = r; };
  window.dlWebSeek = function(sec) {
    if (typeof sec !== 'number' || !isFinite(sec) || sec < 0) return;
    window.__dlPendingSeek = sec;
    window.__dlSeekAttemptTarget = null;
    var v = findPrimaryVideo();
    applyPendingSeek(v);
    if (window.__dlDesiredPlaying) {
      var nowMs = Date.now();
      window.__dlPlayGraceUntil = nowMs + 3500;
      window.__dlPlayKickDeadline = nowMs + 8000;
    }
  };
  syncCycle();
})();
""".trimIndent()
}

private val ALLOWED_AUDIO_MIME_TYPES = setOf(
    "audio/webm",
    "audio/mp4",
    "audio/ogg",
    "audio/wav",
    "audio/mpeg",
    "audio/aac",
)
