package com.example.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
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
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.domain.analysis.RedirectDecision
import com.example.domain.analysis.WebNavigationGuard
import com.example.domain.playback.YouTubeErrorSource
import com.example.domain.playback.YouTubePlayerHealthPolicy
import com.example.domain.playback.YouTubeRecoveryAction
import com.example.ui.theme.CinemaObsidian
import com.example.ui.theme.LensAmber
import com.example.ui.theme.LensSky

/**
 * Holds a single live YouTube WebView session across destination switches (Watch <-> Studio)
 * and Fullscreen Theater transitions so navigating away from Watch pauses cleanly without
 * tearing down Chromium's HTML5 session, and in-place HTML5 / renderer recovery can rebuild a
 * fresh WebView at the exact playback position whenever Chromium or YouTube throws an error.
 */
@Stable
class YouTubeSessionHolder {
    internal var webView: WebView? = null
    internal var loadedVideoId: String? = null
    internal var playerReady by mutableStateOf(false)
    internal var usingMobileWatchFallback by mutableStateOf(false)
    internal var fallbackAttempted: Boolean = false
    internal var isRecovering by mutableStateOf(false)
    internal var recoveryOverlayMessage by mutableStateOf<String?>(null)

    internal var lastKnownPositionMs: Long = 0L
    internal var lastKnownDurationMs: Long = 0L
    internal var lastDesiredPlaying: Boolean = false
    internal var detachedWhilePlaying: Boolean = false
    internal var pendingResumeSeekMs: Long? = null
    internal var pendingResumePlay: Boolean? = null

    internal var lastHandledPlaySeq: Int = 0
    internal var lastHandledSeekSeq: Int = 0
    internal var iframeRetryCount: Int = 0
    internal var recoveryGeneration by mutableStateOf(0)
    internal val recoveryTimestampsMs = mutableListOf<Long>()
    internal val seenTimedTextUrls: MutableSet<String> =
        java.util.Collections.synchronizedSet(mutableSetOf())
    internal var currentContainer: FrameLayout? = null
    internal var pendingRecoveryRunnable: Runnable? = null
    internal var pendingDetachPauseRunnable: Runnable? = null

    internal var playbackCallback: (Long, Long, Boolean) -> Unit = { _, _, _ -> }
    internal var trackStatusCallback: (Int, String, Boolean, Boolean, Boolean) -> Unit = { _, _, _, _, _ -> }
    internal var embedFallbackCallback: (Int) -> Unit = {}
    internal var capturedTimedTextCallback: (String, String, String?, String?) -> Unit = { _, _, _, _ -> }
    internal var adStateCallback: (Boolean) -> Unit = {}

    internal var latestPreferredLang: String = "en"
    internal var latestMuted: Boolean = false
    internal var latestSuppressCc: Boolean = false
    internal var latestPlaybackSpeed: Float = 1.0f
    internal var latestIsPlaying: Boolean = false
    internal var isScoutInstance: Boolean = false

    internal val mainHandler = Handler(Looper.getMainLooper())

    internal fun cancelPendingTasks() {
        pendingRecoveryRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRecoveryRunnable = null
        pendingDetachPauseRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingDetachPauseRunnable = null
    }

    internal fun destroyWebViewOnly() {
        webView?.apply {
            (parent as? ViewGroup)?.removeView(this)
            runCatching { removeJavascriptInterface("DialogueLensYt") }
            runCatching { stopLoading() }
            runCatching { onPause() }
            runCatching { destroy() }
        }
        webView = null
        playerReady = false
    }

    fun dispose() {
        cancelPendingTasks()
        destroyWebViewOnly()
        currentContainer = null
        loadedVideoId = null
        usingMobileWatchFallback = false
        fallbackAttempted = false
        isRecovering = false
        recoveryOverlayMessage = null
        lastKnownPositionMs = 0L
        lastKnownDurationMs = 0L
        lastDesiredPlaying = false
        detachedWhilePlaying = false
        pendingResumeSeekMs = null
        pendingResumePlay = null
        iframeRetryCount = 0
        recoveryTimestampsMs.clear()
        seenTimedTextUrls.clear()
    }
}

/**
 * Official compliant YouTube IFrame Player API wrapper via Android WebView with:
 * - Persistent [YouTubeSessionHolder] across tab/fullscreen transitions (pauses on detach instead of destroying)
 * - Automatic YouTube Mobile Watch fallback for embed restrictions (101 / 150 / 152 / 153)
 * - Bounded in-place fresh-WebView recovery on HTML5 errors (Error 5, MediaError, DOM error, or
 *   Chromium renderer crash `onRenderProcessGone`), preserving exact playback timestamp & play intent.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun YouTubeEmbeddedPlayer(
    videoId: String,
    isMuted: Boolean,
    playbackSpeed: Float = 1.0f,
    isPlaying: Boolean = false,
    playRequest: Pair<Int, Boolean>? = null,
    seekRequest: Pair<Int, Long>?,
    onPlaybackState: (positionMs: Long, durationMs: Long, isPlaying: Boolean) -> Unit,
    isScoutInstance: Boolean = false,
    suppressNativeCaptions: Boolean = false,
    preferredCaptionLang: String = "en",
    onCaptionTrackStatus: (trackCount: Int, activeLang: String, trackEnabled: Boolean, activeCuePresent: Boolean, probeBlocked: Boolean) -> Unit = { _, _, _, _, _ -> },
    onEmbedFallback: (errorCode: Int) -> Unit = {},
    onCapturedTimedTextBody: (url: String, body: String, cookies: String?, userAgent: String?) -> Unit = { _, _, _, _ -> },
    onAdStateChanged: (isAdPlaying: Boolean) -> Unit = {},
    sessionHolder: YouTubeSessionHolder? = null,
    autoDisposeOnLeave: Boolean = sessionHolder == null,
    modifier: Modifier = Modifier,
) {
    val ownedHolder = remember { if (sessionHolder == null) YouTubeSessionHolder() else null }
    val holder = sessionHolder ?: ownedHolder!!

    val effectiveMuted = isMuted || isScoutInstance
    val effectiveSuppressCc = suppressNativeCaptions

    holder.playbackCallback = onPlaybackState
    holder.trackStatusCallback = onCaptionTrackStatus
    holder.embedFallbackCallback = onEmbedFallback
    holder.capturedTimedTextCallback = onCapturedTimedTextBody
    holder.adStateCallback = onAdStateChanged
    holder.latestPreferredLang = preferredCaptionLang
    holder.latestMuted = effectiveMuted
    holder.latestSuppressCc = effectiveSuppressCc
    holder.latestPlaybackSpeed = playbackSpeed
    holder.latestIsPlaying = isPlaying
    holder.isScoutInstance = isScoutInstance

    val mainHandler = holder.mainHandler
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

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
                    holder.detachedWhilePlaying = holder.lastDesiredPlaying || holder.latestIsPlaying
                    runCatching {
                        wv.evaluateJavascript("window.dlPause && window.dlPause();", null)
                        wv.onPause()
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (wv.parent != null) {
                        runCatching {
                            wv.onResume()
                            wv.resumeTimers()
                        }
                        if (holder.detachedWhilePlaying && holder.latestIsPlaying && holder.playerReady) {
                            holder.detachedWhilePlaying = false
                            wv.evaluateJavascript("window.dlPlay && window.dlPlay();", null)
                        }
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

    LaunchedEffect(playRequest, holder.playerReady, holder.usingMobileWatchFallback, holder.recoveryGeneration) {
        val req = playRequest ?: return@LaunchedEffect
        holder.lastDesiredPlaying = req.second
        if (!holder.playerReady || req.first == holder.lastHandledPlaySeq) return@LaunchedEffect
        holder.lastHandledPlaySeq = req.first
        val js = if (req.second) "window.dlPlay && window.dlPlay();" else "window.dlPause && window.dlPause();"
        holder.webView?.evaluateJavascript(js, null)
    }

    LaunchedEffect(effectiveMuted, holder.playerReady, holder.usingMobileWatchFallback, holder.recoveryGeneration) {
        if (!holder.playerReady) return@LaunchedEffect
        val js = if (effectiveMuted) "window.dlMute && window.dlMute();" else "window.dlUnmute && window.dlUnmute();"
        holder.webView?.evaluateJavascript(js, null)
    }

    LaunchedEffect(playbackSpeed, holder.playerReady, holder.usingMobileWatchFallback, holder.recoveryGeneration) {
        if (!holder.playerReady) return@LaunchedEffect
        holder.webView?.evaluateJavascript("window.dlRate && window.dlRate($playbackSpeed);", null)
    }

    LaunchedEffect(seekRequest, holder.playerReady, holder.usingMobileWatchFallback, holder.recoveryGeneration) {
        val req = seekRequest ?: return@LaunchedEffect
        if (!holder.playerReady || req.first == holder.lastHandledSeekSeq) return@LaunchedEffect
        holder.lastHandledSeekSeq = req.first
        holder.lastKnownPositionMs = req.second.coerceAtLeast(0L)
        val seconds = (req.second / 1000.0)
        holder.webView?.evaluateJavascript("window.dlSeek && window.dlSeek($seconds);", null)
    }

    LaunchedEffect(effectiveSuppressCc, holder.playerReady, holder.usingMobileWatchFallback, holder.recoveryGeneration) {
        if (!holder.playerReady) return@LaunchedEffect
        val flag = if (effectiveSuppressCc) "true" else "false"
        holder.webView?.evaluateJavascript("window.dlSetSuppressCc && window.dlSetSuppressCc($flag);", null)
    }

    var containerRef by remember { mutableStateOf<FrameLayout?>(null) }

    DisposableEffect(containerRef, holder) {
        val container = containerRef
        onDispose {
            if (container != null) {
                val wv = holder.webView
                if (wv != null && wv.parent === container) {
                    container.removeView(wv)
                    if (holder.currentContainer === container) {
                        holder.currentContainer = null
                    }
                    holder.pendingDetachPauseRunnable?.let { mainHandler.removeCallbacks(it) }
                    val pauseRunnable = Runnable {
                        val activeWv = holder.webView
                        if (activeWv === wv && wv.parent == null) {
                            holder.detachedWhilePlaying = holder.lastDesiredPlaying || holder.latestIsPlaying
                            runCatching {
                                wv.evaluateJavascript("window.dlPause && window.dlPause();", null)
                                wv.onPause()
                            }
                        }
                    }
                    holder.pendingDetachPauseRunnable = pauseRunnable
                    mainHandler.post(pauseRunnable)
                }
            }
        }
    }

    val manualReloadPlayer: () -> Unit = {
        val activeId = YouTubePlayerHealthPolicy.sanitizeVideoId(holder.loadedVideoId ?: videoId)
        val container = holder.currentContainer ?: containerRef
        if (activeId.isNotBlank() && container != null) {
            holder.cancelPendingTasks()
            holder.recoveryTimestampsMs.clear()
            holder.iframeRetryCount = 0
            holder.recoveryOverlayMessage = null
            holder.isRecovering = true
            holder.pendingResumeSeekMs = holder.lastKnownPositionMs
            holder.pendingResumePlay = holder.latestIsPlaying || holder.lastDesiredPlaying
            holder.destroyWebViewOnly()
            val fresh = createGuardedYouTubeWebView(
                ctx = context,
                holder = holder,
                mainHandler = mainHandler,
            )
            holder.webView = fresh
            attachYouTubeWebViewToContainer(fresh, container, holder)
            loadYouTubePlayerTarget(
                webView = fresh,
                holder = holder,
                videoId = activeId,
                useMobileWatch = holder.usingMobileWatchFallback,
                resumePositionMs = holder.lastKnownPositionMs,
            )
            holder.recoveryGeneration++
        }
    }

    Box(modifier = modifier.background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                FrameLayout(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    setBackgroundColor(android.graphics.Color.BLACK)
                    containerRef = this
                    holder.currentContainer = this
                    if (holder.webView == null && videoId.isNotBlank()) {
                        holder.webView = createGuardedYouTubeWebView(
                            ctx = ctx,
                            holder = holder,
                            mainHandler = mainHandler,
                        )
                    }
                    holder.webView?.let { wv ->
                        attachYouTubeWebViewToContainer(wv, this, holder)
                    }
                }
            },
            update = { container ->
                containerRef = container
                holder.currentContainer = container
                if (holder.webView == null && videoId.isNotBlank() && holder.recoveryOverlayMessage == null) {
                    holder.webView = createGuardedYouTubeWebView(
                        ctx = container.context,
                        holder = holder,
                        mainHandler = mainHandler,
                    )
                }
                val webView = holder.webView ?: return@AndroidView
                attachYouTubeWebViewToContainer(webView, container, holder)

                if (holder.loadedVideoId != videoId && videoId.isNotBlank()) {
                    holder.cancelPendingTasks()
                    holder.loadedVideoId = videoId
                    holder.seenTimedTextUrls.clear()
                    holder.playerReady = false
                    holder.usingMobileWatchFallback = false
                    holder.fallbackAttempted = false
                    holder.isRecovering = false
                    holder.recoveryOverlayMessage = null
                    holder.lastKnownPositionMs = 0L
                    holder.lastKnownDurationMs = 0L
                    holder.lastDesiredPlaying = false
                    holder.detachedWhilePlaying = false
                    holder.pendingResumeSeekMs = null
                    holder.pendingResumePlay = null
                    holder.lastHandledPlaySeq = 0
                    holder.lastHandledSeekSeq = 0
                    holder.iframeRetryCount = 0
                    holder.recoveryTimestampsMs.clear()

                    loadYouTubePlayerTarget(
                        webView = webView,
                        holder = holder,
                        videoId = videoId,
                        useMobileWatch = false,
                        resumePositionMs = 0L,
                    )
                }
            },
        )

        if (holder.isRecovering && holder.recoveryOverlayMessage == null) {
            Surface(
                color = CinemaObsidian.copy(alpha = 0.86f),
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(1.dp, LensSky.copy(alpha = 0.65f)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 10.dp)
                    .testTag("youtube_recovering_pill"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        color = LensSky,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = stringResource(R.string.youtube_player_recovering),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = Color.White,
                    )
                }
            }
        }

        val overlayMsg = holder.recoveryOverlayMessage
        if (overlayMsg != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(CinemaObsidian.copy(alpha = 0.94f))
                    .padding(20.dp)
                    .testTag("youtube_recovery_overlay"),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.WarningAmber,
                        contentDescription = null,
                        tint = LensAmber,
                        modifier = Modifier.size(28.dp),
                    )
                    Text(
                        text = overlayMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = manualReloadPlayer,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = LensSky,
                                contentColor = CinemaObsidian,
                            ),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("youtube_reload_player_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = stringResource(R.string.youtube_player_reload_action),
                                modifier = Modifier.padding(start = 6.dp),
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        val cleanId = YouTubePlayerHealthPolicy.sanitizeVideoId(videoId)
                        if (cleanId.isNotEmpty()) {
                            OutlinedButton(
                                onClick = {
                                    val intent = Intent(
                                        Intent.ACTION_VIEW,
                                        Uri.parse("https://www.youtube.com/watch?v=$cleanId"),
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    runCatching { context.startActivity(intent) }
                                },
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("youtube_open_external_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.OpenInNew,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = stringResource(R.string.youtube_player_open_external),
                                    color = Color.White,
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun attachYouTubeWebViewToContainer(
    webView: WebView,
    container: FrameLayout,
    holder: YouTubeSessionHolder,
) {
    holder.pendingDetachPauseRunnable?.let {
        holder.mainHandler.removeCallbacks(it)
    }
    holder.pendingDetachPauseRunnable = null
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
        runCatching {
            webView.onResume()
            webView.resumeTimers()
        }
        if (holder.detachedWhilePlaying) {
            holder.detachedWhilePlaying = false
            if (holder.playerReady && (holder.latestIsPlaying || holder.lastDesiredPlaying)) {
                webView.evaluateJavascript("window.dlPlay && window.dlPlay();", null)
            }
        }
    }
}

private fun loadYouTubePlayerTarget(
    webView: WebView,
    holder: YouTubeSessionHolder,
    videoId: String,
    useMobileWatch: Boolean,
    resumePositionMs: Long,
) {
    val cleanId = YouTubePlayerHealthPolicy.sanitizeVideoId(videoId)
    if (cleanId.isEmpty()) return
    holder.playerReady = false
    holder.usingMobileWatchFallback = useMobileWatch
    if (useMobileWatch) {
        holder.fallbackAttempted = true
        val url = YouTubePlayerHealthPolicy.buildMobileWatchUrl(
            videoId = cleanId,
            preferredLang = holder.latestPreferredLang,
            resumePositionMs = resumePositionMs,
        )
        webView.loadUrl(url)
    } else {
        val packageOrigin = (webView.tag as? String) ?: "https://${webView.context.packageName}"
        val resumeSec = (resumePositionMs / 1000L).coerceAtLeast(0L)
        val html = buildYouTubeIframeHtml(
            videoId = cleanId,
            packageOrigin = packageOrigin,
            isScoutInstance = holder.isScoutInstance,
            suppressNativeCaptions = holder.latestSuppressCc,
            preferredCaptionLang = holder.latestPreferredLang,
            startSeconds = resumeSec,
        )
        webView.loadDataWithBaseURL(
            packageOrigin,
            html,
            "text/html",
            "utf-8",
            null,
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createGuardedYouTubeWebView(
    ctx: Context,
    holder: YouTubeSessionHolder,
    mainHandler: Handler,
): WebView {
    val packageOrigin = "https://${ctx.packageName}"
    val realSanitizedUa = runCatching {
        YouTubePlayerHealthPolicy.sanitizeWebViewUserAgent(WebSettings.getDefaultUserAgent(ctx))
    }.getOrElse {
        YouTubePlayerHealthPolicy.sanitizeWebViewUserAgent("")
    }

    fun scheduleRecovery(source: YouTubeErrorSource, errorCode: Int, detail: String) {
        val activeId = YouTubePlayerHealthPolicy.sanitizeVideoId(holder.loadedVideoId.orEmpty())
        if (activeId.isEmpty()) return
        if (holder.isRecovering && holder.pendingRecoveryRunnable != null) return

        val nowMs = SystemClock.elapsedRealtime()
        val pruned = YouTubePlayerHealthPolicy.pruneRecoveryWindow(holder.recoveryTimestampsMs, nowMs)
        holder.recoveryTimestampsMs.clear()
        holder.recoveryTimestampsMs.addAll(pruned)

        val action = YouTubePlayerHealthPolicy.evaluateRecoveryAction(
            errorCode = errorCode,
            source = source,
            currentlyUsingMobileWatch = holder.usingMobileWatchFallback,
            iframeRetryCount = holder.iframeRetryCount,
            recentRecoveryTimestampsMs = holder.recoveryTimestampsMs,
            resumePositionMs = holder.lastKnownPositionMs,
            nowMs = nowMs,
        )

        when (action) {
            is YouTubeRecoveryAction.ShowManualRecoveryOverlay -> {
                holder.isRecovering = false
                holder.recoveryOverlayMessage = action.message
            }
            is YouTubeRecoveryAction.SwitchToMobileWatch -> {
                holder.fallbackAttempted = true
                holder.usingMobileWatchFallback = true
                holder.embedFallbackCallback(errorCode)
                if (action.rebuildWebView) {
                    holder.recoveryTimestampsMs.add(nowMs)
                }
                val container = holder.currentContainer
                if (!action.rebuildWebView && holder.webView != null) {
                    holder.playerReady = false
                    holder.lastHandledPlaySeq = 0
                    holder.lastHandledSeekSeq = 0
                    holder.pendingResumeSeekMs = action.resumePositionMs
                    holder.pendingResumePlay = holder.latestIsPlaying || holder.lastDesiredPlaying
                    val targetUrl = YouTubePlayerHealthPolicy.buildMobileWatchUrl(
                        videoId = activeId,
                        preferredLang = holder.latestPreferredLang,
                        resumePositionMs = action.resumePositionMs,
                    )
                    holder.webView?.loadUrl(targetUrl)
                } else if (container != null) {
                    holder.isRecovering = true
                    val runnable = Runnable {
                        holder.pendingRecoveryRunnable = null
                        val activeContainer = holder.currentContainer ?: return@Runnable
                        holder.pendingResumeSeekMs = action.resumePositionMs
                        holder.pendingResumePlay = holder.latestIsPlaying || holder.lastDesiredPlaying
                        holder.lastHandledPlaySeq = 0
                        holder.lastHandledSeekSeq = 0
                        holder.destroyWebViewOnly()
                        val fresh = createGuardedYouTubeWebView(
                            ctx = activeContainer.context,
                            holder = holder,
                            mainHandler = mainHandler,
                        )
                        holder.webView = fresh
                        attachYouTubeWebViewToContainer(fresh, activeContainer, holder)
                        loadYouTubePlayerTarget(
                            webView = fresh,
                            holder = holder,
                            videoId = activeId,
                            useMobileWatch = true,
                            resumePositionMs = action.resumePositionMs,
                        )
                        holder.recoveryGeneration++
                    }
                    holder.pendingRecoveryRunnable = runnable
                    mainHandler.postDelayed(runnable, action.delayMs)
                }
            }
            is YouTubeRecoveryAction.RebuildWebViewAndReload -> {
                holder.recoveryTimestampsMs.add(nowMs)
                if (!action.targetMobileWatch) {
                    holder.iframeRetryCount++
                }
                val container = holder.currentContainer
                if (container == null) {
                    holder.isRecovering = false
                    holder.recoveryOverlayMessage = detail.ifBlank {
                        "HTML5 video playback interrupted. Tap Reload Player to resume."
                    }
                    return
                }
                holder.isRecovering = true
                val runnable = Runnable {
                    holder.pendingRecoveryRunnable = null
                    val activeContainer = holder.currentContainer ?: return@Runnable
                    holder.pendingResumeSeekMs = action.resumePositionMs
                    holder.pendingResumePlay = holder.latestIsPlaying || holder.lastDesiredPlaying
                    holder.lastHandledPlaySeq = 0
                    holder.lastHandledSeekSeq = 0
                    holder.destroyWebViewOnly()
                    val fresh = createGuardedYouTubeWebView(
                        ctx = activeContainer.context,
                        holder = holder,
                        mainHandler = mainHandler,
                    )
                    holder.webView = fresh
                    attachYouTubeWebViewToContainer(fresh, activeContainer, holder)
                    loadYouTubePlayerTarget(
                        webView = fresh,
                        holder = holder,
                        videoId = activeId,
                        useMobileWatch = action.targetMobileWatch,
                        resumePositionMs = action.resumePositionMs,
                    )
                    holder.recoveryGeneration++
                }
                holder.pendingRecoveryRunnable = runnable
                mainHandler.postDelayed(runnable, action.delayMs)
            }
        }
    }

    return WebView(ctx).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        tag = packageOrigin
        // Use normal hardware window rendering with opaque black background to avoid alpha-composited
        // HTML5 video surface glitches across sustained playback and layout changes.
        setLayerType(View.LAYER_TYPE_NONE, null)
        setBackgroundColor(android.graphics.Color.BLACK)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.userAgentString = realSanitizedUa

        webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean = false
        }

        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val reqUrl = request?.url?.toString().orEmpty()
                if (reqUrl.isBlank()) return false
                val decision = WebNavigationGuard.evaluateYouTubeNavigation(
                    targetUrl = reqUrl,
                    appOriginHost = ctx.packageName,
                )
                return decision is RedirectDecision.Block
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): android.webkit.WebResourceResponse? {
                val reqUrl = request?.url?.toString().orEmpty()
                if (reqUrl.contains("/api/timedtext", ignoreCase = true) &&
                    holder.seenTimedTextUrls.add(reqUrl.take(420))
                ) {
                    mainHandler.post {
                        val cookie = runCatching { CookieManager.getInstance().getCookie(reqUrl) }.getOrNull()
                        val ua = runCatching { holder.webView?.settings?.userAgentString }.getOrNull()
                        holder.capturedTimedTextCallback(reqUrl, "", cookie, ua)
                    }
                }
                if (request?.isForMainFrame == true &&
                    reqUrl.isNotBlank() &&
                    WebNavigationGuard.evaluateYouTubeNavigation(
                        targetUrl = reqUrl,
                        appOriginHost = ctx.packageName,
                    ) is RedirectDecision.Block
                ) {
                    return android.webkit.WebResourceResponse(
                        "text/html",
                        "utf-8",
                        java.io.ByteArrayInputStream(ByteArray(0)),
                    )
                }
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                val cleanUrl = url.orEmpty()
                if (holder.usingMobileWatchFallback && holder.playerReady) {
                    holder.playerReady = false
                    holder.lastHandledPlaySeq = 0
                    holder.lastHandledSeekSeq = 0
                }
                if (cleanUrl.isNotBlank() &&
                    WebNavigationGuard.evaluateYouTubeNavigation(
                        targetUrl = cleanUrl,
                        appOriginHost = ctx.packageName,
                    ) is RedirectDecision.Block
                ) {
                    view?.stopLoading()
                    val activeId = YouTubePlayerHealthPolicy.sanitizeVideoId(holder.loadedVideoId.orEmpty())
                    if (holder.usingMobileWatchFallback && activeId.isNotEmpty()) {
                        view?.loadUrl(
                            YouTubePlayerHealthPolicy.buildMobileWatchUrl(
                                videoId = activeId,
                                preferredLang = holder.latestPreferredLang,
                                resumePositionMs = holder.lastKnownPositionMs,
                            )
                        )
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (holder.usingMobileWatchFallback &&
                    !url.isNullOrBlank() &&
                    url.contains("youtube.com", ignoreCase = true)
                ) {
                    val resumeSec = (holder.pendingResumeSeekMs ?: 0L)
                        .takeIf { it >= 2_000L }
                        ?.let { it / 1000.0 }
                    view?.evaluateJavascript(
                        buildYouTubeMobileWatchHookScript(
                            isScoutInstance = holder.isScoutInstance,
                            suppressNativeCaptions = holder.latestSuppressCc,
                            initialMuted = holder.latestMuted,
                            initialResumeSec = resumeSec,
                        ),
                        null,
                    )
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                super.onReceivedError(view, request, error)
                val url = request?.url?.toString().orEmpty()
                val isCriticalPlayerFrame = request?.isForMainFrame == true ||
                    url.contains("youtube.com/embed/", ignoreCase = true)
                if (isCriticalPlayerFrame) {
                    val code = error?.errorCode ?: -1
                    mainHandler.post {
                        scheduleRecovery(
                            source = YouTubeErrorSource.HTTP_OR_NETWORK_ERROR,
                            errorCode = code,
                            detail = error?.description?.toString().orEmpty(),
                        )
                    }
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                mainHandler.post {
                    scheduleRecovery(
                        source = YouTubeErrorSource.RENDER_PROCESS_GONE,
                        errorCode = -1,
                        detail = "Chromium WebView renderer stopped",
                    )
                }
                return true
            }
        }

        val bridge = object {
            @JavascriptInterface
            fun onReady() {
                mainHandler.post {
                    if (holder.webView !== this@apply) return@post
                    holder.playerReady = true
                    holder.isRecovering = false
                    holder.recoveryOverlayMessage = null

                    val muteJs = if (holder.latestMuted) "window.dlMute && window.dlMute();" else "window.dlUnmute && window.dlUnmute();"
                    evaluateJavascript(muteJs, null)
                    evaluateJavascript("window.dlRate && window.dlRate(${holder.latestPlaybackSpeed});", null)
                    val ccJs = "window.dlSetSuppressCc && window.dlSetSuppressCc(${if (holder.latestSuppressCc) "true" else "false"});"
                    evaluateJavascript(ccJs, null)

                    val resumeMs = holder.pendingResumeSeekMs
                    if (resumeMs != null && resumeMs >= 2_000L) {
                        holder.pendingResumeSeekMs = null
                        val sec = resumeMs / 1000.0
                        evaluateJavascript("window.dlSeek && window.dlSeek($sec);", null)
                    }
                    val resumePlay = holder.pendingResumePlay
                    if (resumePlay != null) {
                        holder.pendingResumePlay = null
                        if (resumePlay) {
                            holder.lastDesiredPlaying = true
                            evaluateJavascript("window.dlPlay && window.dlPlay();", null)
                        }
                    }
                }
            }

            @JavascriptInterface
            fun onProgress(posMs: Long, durMs: Long, playing: Boolean) {
                mainHandler.post {
                    if (holder.webView !== this@apply) return@post
                    if (posMs >= 0L) holder.lastKnownPositionMs = posMs
                    if (durMs > 0L) holder.lastKnownDurationMs = durMs
                    holder.playbackCallback(posMs, durMs, playing)
                }
            }

            @JavascriptInterface
            fun onAdState(isAdPlaying: Boolean) {
                mainHandler.post {
                    if (holder.webView !== this@apply) return@post
                    holder.adStateCallback(isAdPlaying)
                }
            }

            @JavascriptInterface
            fun onCaptionTrackInfo(trackCount: Int, activeLang: String?) {
                val lang = activeLang.orEmpty()
                mainHandler.post {
                    if (holder.webView !== this@apply) return@post
                    holder.trackStatusCallback(trackCount, lang, trackCount > 0 && lang.isNotBlank(), false, false)
                }
            }

            @JavascriptInterface
            fun onCaptionTrackState(
                trackCount: Int,
                activeLang: String?,
                trackEnabled: Boolean,
                activeCuePresent: Boolean,
                probeBlocked: Boolean,
            ) {
                val lang = activeLang.orEmpty()
                mainHandler.post {
                    if (holder.webView !== this@apply) return@post
                    holder.trackStatusCallback(trackCount, lang, trackEnabled, activeCuePresent, probeBlocked)
                }
            }

            @JavascriptInterface
            fun onTimedTextCaptured(url: String?, body: String?) {
                val safeUrl = url.orEmpty().trim()
                val safeBody = body.orEmpty()
                if (safeUrl.isBlank() && safeBody.isBlank()) return
                if (safeUrl.isNotBlank()) {
                    val host = runCatching { Uri.parse(safeUrl).host.orEmpty().lowercase() }.getOrDefault("")
                    val isYouTubeHost = host == "youtube.com" ||
                        host.endsWith(".youtube.com") ||
                        host == "youtube-nocookie.com" ||
                        host.endsWith(".youtube-nocookie.com")
                    if (!isYouTubeHost) return
                }
                mainHandler.post {
                    if (holder.webView !== this@apply) return@post
                    val activeVid = YouTubePlayerHealthPolicy.sanitizeVideoId(holder.loadedVideoId.orEmpty())
                    val urlVid = Regex("[?&]v=([^&]+)").find(safeUrl)?.groupValues?.getOrNull(1).orEmpty()
                    if (activeVid.isNotBlank() && urlVid.isNotBlank() && urlVid != activeVid) {
                        return@post
                    }
                    val cookie = if (safeUrl.startsWith("http")) {
                        runCatching { CookieManager.getInstance().getCookie(safeUrl) }.getOrNull()
                    } else {
                        null
                    }
                    val ua = runCatching { settings.userAgentString }.getOrNull()
                    holder.capturedTimedTextCallback(safeUrl, safeBody, cookie, ua)
                }
            }

            @JavascriptInterface
            fun onEmbedBlocked(errorCode: Int) {
                mainHandler.post {
                    if (holder.webView !== this@apply) return@post
                    if (!holder.fallbackAttempted) {
                        scheduleRecovery(
                            source = YouTubeErrorSource.IFRAME_ON_ERROR,
                            errorCode = errorCode,
                            detail = "Embed restricted ($errorCode)",
                        )
                    }
                }
            }

            @JavascriptInterface
            fun onHtml5Error(errorCode: Int, message: String?) {
                mainHandler.post {
                    if (holder.webView !== this@apply) return@post
                    val source = when {
                        holder.usingMobileWatchFallback && errorCode in 1..4 -> YouTubeErrorSource.HTML5_MEDIA_ERROR
                        holder.usingMobileWatchFallback -> YouTubeErrorSource.DOM_PLAYER_ERROR
                        message.orEmpty().contains("timeout", ignoreCase = true) -> YouTubeErrorSource.API_LOAD_TIMEOUT
                        message.orEmpty().contains("stall", ignoreCase = true) -> YouTubeErrorSource.STALL_WATCHDOG
                        else -> YouTubeErrorSource.IFRAME_ON_ERROR
                    }
                    scheduleRecovery(
                        source = source,
                        errorCode = errorCode,
                        detail = message.orEmpty(),
                    )
                }
            }

            @JavascriptInterface
            fun openInYouTubeApp(targetId: String) {
                mainHandler.post {
                    val clean = YouTubePlayerHealthPolicy.sanitizeVideoId(targetId)
                    if (clean.isNotEmpty()) {
                        val intent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://www.youtube.com/watch?v=$clean"),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { ctx.startActivity(intent) }
                    }
                }
            }
        }
        addJavascriptInterface(bridge, "DialogueLensYt")
    }
}

private fun buildYouTubeIframeHtml(
    videoId: String,
    packageOrigin: String,
    isScoutInstance: Boolean = false,
    suppressNativeCaptions: Boolean = false,
    preferredCaptionLang: String = "en",
    startSeconds: Long = 0L,
): String {
    val safeId = YouTubePlayerHealthPolicy.sanitizeVideoId(videoId)
    val safeOrigin = packageOrigin.replace("'", "")
    val safeLang = YouTubePlayerHealthPolicy.sanitizeLanguage(preferredCaptionLang)
    val safeStart = startSeconds.coerceAtLeast(0L)
    val controlsParam = if (isScoutInstance) 0 else 1
    // Scout 1's viewing path MUST enable available native YouTube CC to collect real caption evidence.
    val effectiveSuppress = if (isScoutInstance) false else suppressNativeCaptions
    val ccLoadParam = if (effectiveSuppress) 0 else 1
    val forceMuteFlag = if (isScoutInstance) "true" else "false"
    val initialSuppressFlag = if (effectiveSuppress) "true" else "false"
    return """
        <!DOCTYPE html>
        <html>
        <head>
          <meta name="viewport" content="width=device-width, initial-scale=1.0">
          <meta name="referrer" content="strict-origin-when-cross-origin">
          <style>
            html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #000; overflow: hidden; font-family: sans-serif; }
            #player { position: fixed; inset: 0; width: 100%; height: 100%; border: 0; background: #000; }
          </style>
        </head>
        <body>
          <iframe
            id="player"
            src="https://www.youtube.com/embed/$safeId?enablejsapi=1&playsinline=1&rel=0&start=$safeStart&controls=$controlsParam&iv_load_policy=3&hl=$safeLang&cc_lang_pref=$safeLang&cc_load_policy=$ccLoadParam&origin=$safeOrigin"
            referrerpolicy="strict-origin-when-cross-origin"
            allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; fullscreen"
            allowfullscreen>
          </iframe>
          <script src="https://www.youtube.com/iframe_api"></script>
          <script>
            var ytPlayer = null;
            var ytReady = false;
            var pollTimer = null;
            var pendingDesiredPlay = null;
            var desiredPlaying = false;
            var hasPlayedOnce = false;
            var playGraceUntilMs = 0;
            var playKickDeadlineMs = 0;
            var lastPlayAttemptAtMs = 0;
            var forceScoutMute = $forceMuteFlag;
            var suppressCc = $initialSuppressFlag;
            var hasAppliedSoftMute = false;
            var switchedToWatchFallback = false;
            var reportedFatalError = false;

            var lastReportedTrackSig = '';
            var hasEnsuredCaptionModule = false;
            var pollTick = 0;
            var lastPushedPlaying = null;
            var lastPushedPosMs = -1;
            var bufferingSinceMs = 0;
            var bufferingStartPosMs = -1;
            var attachAttempts = 0;

            function reportNativeCaptionTracks(isBlocked) {
              try {
                if (!ytPlayer || typeof ytPlayer.getOption !== 'function' || !window.DialogueLensYt) return;
                var list = ytPlayer.getOption('captions', 'tracklist');
                var active = ytPlayer.getOption('captions', 'track');
                var hasList = Array.isArray(list);
                var count = hasList ? list.length : 0;
                var trackEnabled = !!(active && active.languageCode);
                var lang = trackEnabled ? String(active.languageCode) :
                  (hasList && count > 0 && list[0].languageCode ? String(list[0].languageCode) : '');
                var sig = (hasList ? count : -1) + '|' + lang + '|' + (trackEnabled ? '1' : '0') + '|' + (isBlocked ? '1' : '0');
                if (sig !== lastReportedTrackSig) {
                  lastReportedTrackSig = sig;
                  if (typeof window.DialogueLensYt.onCaptionTrackState === 'function') {
                    window.DialogueLensYt.onCaptionTrackState(count, lang, trackEnabled, false, !!isBlocked);
                  } else {
                    window.DialogueLensYt.onCaptionTrackInfo(count, lang);
                  }
                }
              } catch (e) {}
            }

            function ensurePreferredCaptionTrackOnce() {
              if (hasEnsuredCaptionModule || !ytPlayer) return;
              hasEnsuredCaptionModule = true;
              try {
                if (typeof ytPlayer.loadModule === 'function') ytPlayer.loadModule('captions');
                var list = (typeof ytPlayer.getOption === 'function') ? ytPlayer.getOption('captions', 'tracklist') : null;
                var active = (typeof ytPlayer.getOption === 'function') ? ytPlayer.getOption('captions', 'track') : null;
                if ((!active || !active.languageCode) && typeof ytPlayer.setOption === 'function') {
                  var pick = '$safeLang';
                  if (Array.isArray(list) && list.length > 0) {
                    var exact = list.find(function(t) { return t && t.languageCode && String(t.languageCode).toLowerCase().indexOf('$safeLang') === 0; });
                    pick = (exact && exact.languageCode) ? String(exact.languageCode) : (list[0].languageCode ? String(list[0].languageCode) : pick);
                  }
                  if (!suppressCc || forceScoutMute) {
                    ytPlayer.setOption('captions', 'track', { languageCode: pick });
                  }
                }
              } catch (e) {}
            }

            function applySoftCaptionMuteOnce() {
              if (!suppressCc || forceScoutMute || !ytPlayer || hasAppliedSoftMute) return;
              hasAppliedSoftMute = true;
              try {
                reportNativeCaptionTracks(false);
                if (typeof ytPlayer.setOption === 'function') {
                  ytPlayer.setOption('captions', 'track', {});
                }
              } catch (e) {}
            }

            function attachYtPlayer() {
              if (ytPlayer || typeof YT === 'undefined' || !YT.Player) return;
              ytPlayer = new YT.Player('player', {
                events: {
                  onReady: function() {
                    ytReady = true;
                    if (forceScoutMute && ytPlayer.mute) ytPlayer.mute();
                    if (forceScoutMute && $safeStart === 0 && ytPlayer.getCurrentTime && ytPlayer.getCurrentTime() > 4 && ytPlayer.seekTo) {
                      ytPlayer.seekTo(0, true);
                    }
                    ensurePreferredCaptionTrackOnce();
                    if (suppressCc && !forceScoutMute) {
                      setTimeout(applySoftCaptionMuteOnce, 450);
                    }
                    if (window.DialogueLensYt) window.DialogueLensYt.onReady();
                    setTimeout(function() { reportNativeCaptionTracks(false); }, 650);
                    if ((desiredPlaying || pendingDesiredPlay === true) && ytPlayer.playVideo) {
                      desiredPlaying = true;
                      playGraceUntilMs = Date.now() + 4500;
                      playKickDeadlineMs = Date.now() + 8000;
                      lastPlayAttemptAtMs = Date.now();
                      ytPlayer.playVideo();
                      pendingDesiredPlay = null;
                    } else if (pendingDesiredPlay === false && ytPlayer.pauseVideo) {
                      desiredPlaying = false;
                      playGraceUntilMs = 0;
                      playKickDeadlineMs = 0;
                      ytPlayer.pauseVideo();
                      pendingDesiredPlay = null;
                    }
                    startPolling();
                    pushState(true);
                  },
                  onApiChange: function() {
                    ensurePreferredCaptionTrackOnce();
                    reportNativeCaptionTracks(false);
                  },
                  onStateChange: function(ev) {
                    if (forceScoutMute && ytPlayer && ytPlayer.mute) ytPlayer.mute();
                    if (suppressCc && !forceScoutMute && !hasAppliedSoftMute) {
                      applySoftCaptionMuteOnce();
                    }
                    reportNativeCaptionTracks(false);
                    pushState(true);
                  },
                  onError: function(e) {
                    var code = (e && typeof e.data === 'number' ? e.data : 0);
                    reportNativeCaptionTracks(true);
                    if (switchedToWatchFallback || reportedFatalError) return;
                    if ((code === 101 || code === 150 || code === 152 || code === 153) &&
                        window.DialogueLensYt &&
                        typeof window.DialogueLensYt.onEmbedBlocked === 'function') {
                      switchedToWatchFallback = true;
                      if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
                      window.DialogueLensYt.onEmbedBlocked(code);
                      return;
                    }
                    reportedFatalError = true;
                    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
                    if (window.DialogueLensYt && typeof window.DialogueLensYt.onHtml5Error === 'function') {
                      window.DialogueLensYt.onHtml5Error(code, 'YouTube IFrame player error ' + code);
                    }
                  }
                }
              });
            }

            function onYouTubeIframeAPIReady() {
              attachYtPlayer();
            }

            // Retry binding YT.Player gently while iframe_api loads; recover cleanly if it fails to initialize.
            var initGuardTimer = setInterval(function() {
              if (ytReady || switchedToWatchFallback || reportedFatalError) {
                clearInterval(initGuardTimer);
                return;
              }
              attachYtPlayer();
              attachAttempts++;
              if (attachAttempts >= 20 && !ytReady) {
                clearInterval(initGuardTimer);
                reportedFatalError = true;
                if (window.DialogueLensYt && typeof window.DialogueLensYt.onHtml5Error === 'function') {
                  window.DialogueLensYt.onHtml5Error(5, 'YouTube IFrame API load timeout');
                }
              }
            }, 400);

            function startPolling() {
              if (pollTimer) clearInterval(pollTimer);
              pollTimer = setInterval(function() { pushState(false); }, 200);
            }

            var lastReportedAdState = null;

            function checkIframeAdState() {
              try {
                var adNow = false;
                if (ytPlayer && typeof ytPlayer.getAdState === 'function') {
                  adNow = (ytPlayer.getAdState() === 1);
                }
                if (adNow !== lastReportedAdState && window.DialogueLensYt && typeof window.DialogueLensYt.onAdState === 'function') {
                  lastReportedAdState = adNow;
                  window.DialogueLensYt.onAdState(adNow);
                }
                return adNow;
              } catch (e) { return false; }
            }

            function pushState(forcePush) {
              if (switchedToWatchFallback || reportedFatalError || !ytPlayer || !ytPlayer.getCurrentTime || !window.DialogueLensYt) return;
              pollTick++;
              if (pollTick % 6 === 0) {
                reportNativeCaptionTracks(false);
              }
              var isAd = checkIframeAdState();
              var curMs = Math.round((ytPlayer.getCurrentTime() || 0) * 1000);
              var durMs = Math.round((ytPlayer.getDuration ? (ytPlayer.getDuration() || 0) : 0) * 1000);
              var st = ytPlayer.getPlayerState ? ytPlayer.getPlayerState() : -1;
              var nowMs = Date.now();
              if (st === 1) {
                hasPlayedOnce = true;
                playGraceUntilMs = 0;
              } else if (st === 0) {
                desiredPlaying = false;
                playGraceUntilMs = 0;
                playKickDeadlineMs = 0;
              } else if (st === 2 && hasPlayedOnce && nowMs >= playGraceUntilMs) {
                desiredPlaying = false;
                playGraceUntilMs = 0;
                playKickDeadlineMs = 0;
              }
              var needsPlayKick = desiredPlaying && nowMs < playKickDeadlineMs &&
                (st === -1 || st === 5 || (st === 2 && (!hasPlayedOnce || nowMs < playGraceUntilMs)));
              if (needsPlayKick && (nowMs - lastPlayAttemptAtMs) >= 650 && typeof ytPlayer.playVideo === 'function') {
                lastPlayAttemptAtMs = nowMs;
                try {
                  if (forceScoutMute && typeof ytPlayer.mute === 'function') ytPlayer.mute();
                  ytPlayer.playVideo();
                } catch (err) {}
              }
              var playing = (st === 1) || (st === 3) || (desiredPlaying && (nowMs < playGraceUntilMs || st === -1 || st === 5));

              if (st === 3 && !isAd) {
                if (bufferingSinceMs === 0 || Math.abs(curMs - bufferingStartPosMs) > 250) {
                  bufferingSinceMs = Date.now();
                  bufferingStartPosMs = curMs;
                } else if (Date.now() - bufferingSinceMs > 18000) {
                  reportedFatalError = true;
                  if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
                  if (typeof window.DialogueLensYt.onHtml5Error === 'function') {
                    window.DialogueLensYt.onHtml5Error(5, 'HTML5 stream stalled during buffering');
                  }
                  return;
                }
              } else {
                bufferingSinceMs = 0;
                bufferingStartPosMs = curMs;
              }

              if (!forcePush && lastPushedPlaying === false && playing === false && curMs === lastPushedPosMs && (pollTick % 5 !== 0)) {
                return;
              }
              lastPushedPlaying = playing;
              lastPushedPosMs = curMs;
              window.DialogueLensYt.onProgress(curMs, durMs, playing);
            }

            function postYtCommand(func, args) {
              try {
                var fr = document.getElementById('player');
                if (fr && fr.contentWindow) {
                  fr.contentWindow.postMessage(
                    JSON.stringify({ event: 'command', func: func, args: args || [] }),
                    '*'
                  );
                }
              } catch (err) {}
            }

            window.dlPlay = function() {
              var nowMs = Date.now();
              desiredPlaying = true;
              playGraceUntilMs = nowMs + 4500;
              playKickDeadlineMs = nowMs + 8000;
              lastPlayAttemptAtMs = nowMs;
              if (forceScoutMute) {
                if (ytPlayer && typeof ytPlayer.mute === 'function') ytPlayer.mute();
                else postYtCommand('mute');
              }
              if (ytPlayer && typeof ytPlayer.playVideo === 'function') {
                ytPlayer.playVideo();
                pushState(true);
              } else {
                pendingDesiredPlay = true;
                postYtCommand('playVideo');
              }
            };
            window.dlPause = function() {
              desiredPlaying = false;
              playGraceUntilMs = 0;
              playKickDeadlineMs = 0;
              bufferingSinceMs = 0;
              if (ytPlayer && typeof ytPlayer.pauseVideo === 'function') {
                ytPlayer.pauseVideo();
                pushState(true);
              } else {
                pendingDesiredPlay = false;
                postYtCommand('pauseVideo');
              }
            };
            window.dlMute = function() {
              if (ytPlayer && typeof ytPlayer.mute === 'function') ytPlayer.mute();
              else postYtCommand('mute');
            };
            window.dlUnmute = function() {
              if (forceScoutMute) return;
              if (ytPlayer && typeof ytPlayer.unMute === 'function') ytPlayer.unMute();
              else postYtCommand('unMute');
            };
            window.dlRate = function(rate) {
              if (ytPlayer && typeof ytPlayer.setPlaybackRate === 'function') ytPlayer.setPlaybackRate(rate);
              else postYtCommand('setPlaybackRate', [rate]);
            };
            window.dlSeek = function(sec) {
              bufferingSinceMs = 0;
              if (desiredPlaying) {
                var nowMs = Date.now();
                playGraceUntilMs = nowMs + 3500;
                playKickDeadlineMs = nowMs + 8000;
              }
              if (ytPlayer && typeof ytPlayer.seekTo === 'function') {
                ytPlayer.seekTo(sec, true);
                pushState(true);
              } else {
                postYtCommand('seekTo', [sec, true]);
              }
            };
            window.dlSetSuppressCc = function(flag) {
              var nextSuppress = !!flag;
              if (nextSuppress && !suppressCc) {
                suppressCc = true;
                hasAppliedSoftMute = false;
                applySoftCaptionMuteOnce();
              } else if (!nextSuppress && suppressCc) {
                suppressCc = false;
                hasAppliedSoftMute = false;
              }
            };
          </script>
        </body>
        </html>
    """.trimIndent()
}

/**
 * Injected into m.youtube.com/watch?v=... when third-party iframe embedding is restricted
 * or fails with HTML5 errors. Frames YouTube's official mobile video player cleanly inside the stage,
 * bridges timestamps/transport/captions, and monitors HTML5 <video> + YouTube DOM errors so sustained
 * playback self-heals automatically without losing position.
 */
private fun buildYouTubeMobileWatchHookScript(
    isScoutInstance: Boolean,
    suppressNativeCaptions: Boolean,
    initialMuted: Boolean,
    initialResumeSec: Double? = null,
): String = """
(function() {
  var forceScoutMute = ${if (isScoutInstance) "true" else "false"};
  var suppressCc = ${if (suppressNativeCaptions) "true" else "false"};
  var desiredMuted = ${if (initialMuted || isScoutInstance) "true" else "false"};

  if (window.__dlYtmHookInstalled) {
    if (window.dlSetSuppressCc) window.dlSetSuppressCc(suppressCc);
    return;
  }
  window.__dlYtmHookInstalled = true;
  var notifiedReady = false;
  var desiredPlaying = false;
  var hasPlayedOnce = false;
  var playGraceUntilMs = 0;
  var playKickDeadlineMs = 0;
  var lastPlayAttemptAtMs = 0;
  var pendingPlay = false;
  var pendingSeekSec = ${initialResumeSec?.let { it.toString() } ?: "null"};
  var lastReportedTrackSig = '';
  var hasAutoEnabledMobileTrack = false;
  var reportedHtml5Error = false;
  var lastPushedPlaying = null;
  var lastPushedPosMs = -1;
  var pollTick = 0;

  function ensureStageCss() {
    if (document.getElementById('dl-ytm-stage-css')) return;
    var style = document.createElement('style');
    style.id = 'dl-ytm-stage-css';
    style.textContent =
      'html, body { margin: 0 !important; padding: 0 !important; width: 100% !important; height: 100% !important; overflow: hidden !important; background: #000 !important; }' +
      'ytm-app, #app, .page-container { padding-top: 0 !important; margin-top: 0 !important; background: #000 !important; }' +
      'ytm-mobile-topbar-renderer, .mobile-topbar-header, #header-bar, ytm-watch-below-the-player, .watch-below-the-player, ytm-single-column-watch-next-results-renderer, ytm-pivot-bar-renderer, .watch-page-banner { display: none !important; }' +
      '#player-container-id, .player-container { position: fixed !important; inset: 0 !important; top: 0 !important; left: 0 !important; width: 100vw !important; height: 100vh !important; max-height: 100vh !important; margin: 0 !important; padding: 0 !important; z-index: 999 !important; background: #000 !important; }' +
      '#player-container-id .html5-video-player, #player-container-id .html5-video-container, #player-container-id video, .player-container video { width: 100% !important; height: 100% !important; max-width: 100% !important; max-height: 100% !important; top: 0 !important; left: 0 !important; object-fit: contain !important; }';
    (document.head || document.documentElement).appendChild(style);
  }

  function applyCcVisibilityCss() {
    var existing = document.getElementById('dl-ytm-hide-cc');
    if (suppressCc) {
      if (!existing) {
        var st = document.createElement('style');
        st.id = 'dl-ytm-hide-cc';
        st.textContent =
          '.ytp-caption-window-container, .caption-window, .captions-text { opacity: 0 !important; pointer-events: none !important; }';
        (document.head || document.documentElement).appendChild(st);
      }
    } else if (existing && existing.parentNode) {
      existing.parentNode.removeChild(existing);
    }
  }

  function findVideo() {
    return document.querySelector('#player-container-id video, .html5-video-player video, video');
  }

  function isAdPlaying() {
    var p = document.querySelector('.html5-video-player');
    return !!(p && (p.classList.contains('ad-showing') || p.classList.contains('ad-interrupting')));
  }

  function notifyHtml5Error(code, reason) {
    if (reportedHtml5Error) return;
    reportedHtml5Error = true;
    try {
      if (window.DialogueLensYt && typeof window.DialogueLensYt.onHtml5Error === 'function') {
        window.DialogueLensYt.onHtml5Error(code || 5, String(reason || 'HTML5 video playback error'));
      }
    } catch (e) {}
  }

  function bindVideoHealthHooks(v) {
    if (!v || v.__dlHealthBound) return;
    v.__dlHealthBound = true;
    v.addEventListener('error', function() {
      var code = (v.error && typeof v.error.code === 'number') ? v.error.code : 3;
      var msg = (v.error && v.error.message) ? String(v.error.message) : ('HTML5 MediaError ' + code);
      notifyHtml5Error(code, msg);
    });
    var pushImmediate = function() { emitVideoProgress(v, true); };
    v.addEventListener('play', pushImmediate);
    v.addEventListener('playing', function() {
      hasPlayedOnce = true;
      playGraceUntilMs = 0;
      emitVideoProgress(v, true);
    });
    v.addEventListener('pause', function() {
      if (hasPlayedOnce && Date.now() >= playGraceUntilMs && !v.seeking && !isAdPlaying()) {
        desiredPlaying = false;
        playGraceUntilMs = 0;
        playKickDeadlineMs = 0;
      }
      emitVideoProgress(v, true);
    });
    v.addEventListener('seeked', pushImmediate);
    v.addEventListener('ended', function() {
      desiredPlaying = false;
      playGraceUntilMs = 0;
      playKickDeadlineMs = 0;
      emitVideoProgress(v, true);
    });
  }

  function checkDomErrorState(v) {
    if (reportedHtml5Error) return;
    if (v && v.error) {
      var code = typeof v.error.code === 'number' ? v.error.code : 3;
      notifyHtml5Error(code, (v.error.message || ('HTML5 MediaError ' + code)));
      return;
    }
    try {
      var errEl = document.querySelector('.ytp-error .ytp-error-content-wrap-reason, ytm-player-error-message-renderer');
      if (errEl && errEl.offsetParent !== null) {
        var txt = (errEl.textContent || '').trim();
        if (txt.length > 0 && (!v || v.error || (v.readyState === 0 && v.paused))) {
          notifyHtml5Error(5, txt.slice(0, 120));
        }
      }
    } catch (e) {}
  }

  var sentTimedTextBody = false;
  function emitTimedTextBody(url, text) {
    try {
      if (!window.DialogueLensYt || !window.DialogueLensYt.onTimedTextCaptured) return;
      if (!text || text.length < 16) return;
      sentTimedTextBody = true;
      window.DialogueLensYt.onTimedTextCaptured(url || '', text);
    } catch (e) {}
  }

  // Intercept live XHR & fetch responses for /api/timedtext (which carry browser PO-tokens & cookies)
  (function installTimedTextInterceptors() {
    if (window.__dlTtHooked) return;
    window.__dlTtHooked = true;
    try {
      var origFetch = window.fetch;
      if (typeof origFetch === 'function') {
        window.fetch = function(input, init) {
          var reqUrl = (typeof input === 'string') ? input : (input && input.url ? String(input.url) : '');
          var p = origFetch.apply(this, arguments);
          if (reqUrl.indexOf('/api/timedtext') !== -1) {
            p.then(function(resp) {
              try {
                if (resp && resp.ok && typeof resp.clone === 'function') {
                  resp.clone().text().then(function(body) { emitTimedTextBody(reqUrl, body); }).catch(function(){});
                }
              } catch (e) {}
            }).catch(function(){});
          }
          return p;
        };
      }
    } catch (e) {}
    try {
      var OrigXhrOpen = XMLHttpRequest.prototype.open;
      var OrigXhrSend = XMLHttpRequest.prototype.send;
      XMLHttpRequest.prototype.open = function(method, url) {
        this.__dlUrl = (typeof url === 'string') ? url : String(url || '');
        return OrigXhrOpen.apply(this, arguments);
      };
      XMLHttpRequest.prototype.send = function() {
        var self = this;
        if (self.__dlUrl && self.__dlUrl.indexOf('/api/timedtext') !== -1) {
          self.addEventListener('load', function() {
            try {
              if (self.status >= 200 && self.status < 300 && typeof self.responseText === 'string') {
                emitTimedTextBody(self.__dlUrl, self.responseText);
              }
            } catch (e) {}
          });
        }
        return OrigXhrSend.apply(this, arguments);
      };
    } catch (e) {}
  })();

  function tryHarvestInitialPlayerCaptions() {
    if (sentTimedTextBody) return;
    try {
      var pr = window.ytInitialPlayerResponse;
      var tracks = pr && pr.captions && pr.captions.playerCaptionsTracklistRenderer && pr.captions.playerCaptionsTracklistRenderer.captionTracks;
      if (Array.isArray(tracks) && tracks.length > 0 && tracks[0].baseUrl) {
        if (!window.__dlProbedInitUrl) {
          window.__dlProbedInitUrl = true;
          var baseUrl = String(tracks[0].baseUrl);
          if (baseUrl.indexOf('fmt=') === -1) baseUrl += '&fmt=json3';
          fetch(baseUrl, { credentials: 'include' })
            .then(function(r) { return r.ok ? r.text() : ''; })
            .then(function(t) { emitTimedTextBody(baseUrl, t); })
            .catch(function(){});
        }
      }
    } catch (e) {}
  }

  function hasVisibleDomCueText() {
    try {
      var segs = document.querySelectorAll('.ytp-caption-segment, .captions-text span');
      for (var i = 0; i < segs.length; i++) {
        if ((segs[i].textContent || '').trim().length > 0) return true;
      }
    } catch (e) {}
    return false;
  }

  function reportTrackInfo() {
    try {
      if (!window.DialogueLensYt || !window.DialogueLensYt.onCaptionTrackInfo) return;
      var mp = document.getElementById('movie_player');
      if (mp && typeof mp.getOption === 'function') {
        var list = mp.getOption('captions', 'tracklist');
        var active = mp.getOption('captions', 'track');
        var count = Array.isArray(list) ? list.length : 0;
        var trackEnabled = !!(active && active.languageCode);
        if (count > 0 && !trackEnabled && !hasAutoEnabledMobileTrack && typeof mp.setOption === 'function') {
          hasAutoEnabledMobileTrack = true;
          var fallbackLang = (list[0] && list[0].languageCode) ? String(list[0].languageCode) : 'en';
          try {
            mp.setOption('captions', 'track', { languageCode: fallbackLang });
            active = mp.getOption('captions', 'track');
            trackEnabled = !!(active && active.languageCode);
          } catch (e) {}
        }
        var lang = trackEnabled ? String(active.languageCode) :
          (Array.isArray(list) && list.length > 0 && list[0].languageCode ? String(list[0].languageCode) : '');
        var activeCue = hasVisibleDomCueText();
        var sig = count + '|' + lang + '|' + (trackEnabled ? '1' : '0') + '|' + (activeCue ? '1' : '0');
        if (sig !== lastReportedTrackSig) {
          lastReportedTrackSig = sig;
          if (typeof window.DialogueLensYt.onCaptionTrackState === 'function') {
            window.DialogueLensYt.onCaptionTrackState(count, lang, trackEnabled, activeCue, false);
          } else {
            window.DialogueLensYt.onCaptionTrackInfo(count, lang);
          }
        }
      }
      tryHarvestInitialPlayerCaptions();
    } catch (e) {}
  }

  function kickVideoPlay(v) {
    if (!v) return;
    v.muted = forceScoutMute || desiredMuted;
    if (forceScoutMute) {
      v.volume = 0;
    } else if (!desiredMuted && v.volume === 0) {
      v.volume = 1;
    }
    try {
      var mp = document.getElementById('movie_player');
      if (mp && typeof mp.playVideo === 'function') {
        mp.playVideo();
      }
    } catch (e) {}
    if (typeof v.play === 'function') {
      var pr = v.play();
      if (pr && typeof pr.catch === 'function') {
        pr.catch(function() {
          try {
            var btn = document.querySelector('.ytp-large-play-button, .player-control-play-pause-icon, button[aria-label*="Play"]');
            if (btn) btn.click();
          } catch (e) {}
        });
      }
    }
  }

  function emitVideoProgress(v, forcePush) {
    if (!v || !window.DialogueLensYt || reportedHtml5Error) return;
    var curMs = Math.round((v.currentTime || 0) * 1000);
    var durMs = (isFinite(v.duration) && v.duration > 0) ? Math.round(v.duration * 1000) : 0;
    var playing = (!v.paused && !v.ended) || (Date.now() < playGraceUntilMs && !v.ended);
    if (!forcePush && lastPushedPlaying === false && playing === false && curMs === lastPushedPosMs && (pollTick % 5 !== 0)) {
      return;
    }
    lastPushedPlaying = playing;
    lastPushedPosMs = curMs;
    window.DialogueLensYt.onProgress(curMs, durMs, playing);
  }

  window.dlPlay = function() {
    var nowMs = Date.now();
    desiredPlaying = true;
    playGraceUntilMs = nowMs + 4500;
    playKickDeadlineMs = nowMs + 8000;
    lastPlayAttemptAtMs = 0;
    pendingPlay = true;
    var v = findVideo();
    if (v) {
      pendingPlay = false;
      lastPlayAttemptAtMs = nowMs;
      kickVideoPlay(v);
      emitVideoProgress(v, true);
    }
  };
  window.dlPause = function() {
    desiredPlaying = false;
    playGraceUntilMs = 0;
    playKickDeadlineMs = 0;
    pendingPlay = false;
    try {
      var mp = document.getElementById('movie_player');
      if (mp && typeof mp.pauseVideo === 'function') mp.pauseVideo();
    } catch (e) {}
    var v = findVideo();
    if (v && typeof v.pause === 'function') {
      v.pause();
      emitVideoProgress(v, true);
    }
  };
  window.dlMute = function() {
    desiredMuted = true;
    var v = findVideo();
    if (v) v.muted = true;
  };
  window.dlUnmute = function() {
    if (forceScoutMute) return;
    desiredMuted = false;
    var v = findVideo();
    if (v) {
      v.muted = false;
      if (v.volume === 0) v.volume = 1;
      try {
        var unmuteBtn = document.querySelector('.ytp-unmute');
        if (unmuteBtn && unmuteBtn.offsetParent !== null) unmuteBtn.click();
      } catch (e) {}
    }
  };
  window.dlRate = function(rate) {
    var v = findVideo();
    if (v) v.playbackRate = rate;
  };
  window.dlSeek = function(sec) {
    if (desiredPlaying) {
      var nowMs = Date.now();
      playGraceUntilMs = nowMs + 3500;
      playKickDeadlineMs = nowMs + 8000;
    }
    var v = findVideo();
    if (v && isFinite(sec)) {
      v.currentTime = sec;
      pendingSeekSec = null;
      emitVideoProgress(v, true);
    } else {
      pendingSeekSec = sec;
    }
  };
  window.dlSetSuppressCc = function(flag) {
    suppressCc = !!flag;
    applyCcVisibilityCss();
  };

  ensureStageCss();
  applyCcVisibilityCss();

  if (window.__dlYtmPollTimer) {
    clearInterval(window.__dlYtmPollTimer);
  }
  window.__dlYtmPollTimer = setInterval(function() {
    ensureStageCss();
    applyCcVisibilityCss();
    var v = findVideo();
    checkDomErrorState(v);
    if (!v || !window.DialogueLensYt || reportedHtml5Error) return;
    bindVideoHealthHooks(v);
    pollTick++;

    if (!notifiedReady) {
      notifiedReady = true;
      window.DialogueLensYt.onReady();
    }
    if (forceScoutMute) {
      v.muted = true;
      v.volume = 0;
    }
    if (pendingSeekSec !== null && isFinite(v.duration) && v.duration > 0) {
      if (Math.abs((v.currentTime || 0) - pendingSeekSec) > 1.5) {
        v.currentTime = pendingSeekSec;
      }
      pendingSeekSec = null;
    }

    if (pollTick % 5 === 0) {
      reportTrackInfo();
    }
    var adNow = isAdPlaying();
    if (window.__dlLastAdState !== adNow && window.DialogueLensYt && typeof window.DialogueLensYt.onAdState === 'function') {
      window.__dlLastAdState = adNow;
      window.DialogueLensYt.onAdState(adNow);
    }
    if (adNow) return;

    if (!v.paused && !v.ended) {
      hasPlayedOnce = true;
    }
    var nowMs = Date.now();
    if (pendingPlay || (desiredPlaying && v.paused && !v.ended && nowMs < playKickDeadlineMs && (nowMs - lastPlayAttemptAtMs) >= 650)) {
      pendingPlay = false;
      lastPlayAttemptAtMs = nowMs;
      kickVideoPlay(v);
    }

    emitVideoProgress(v, false);
  }, 200);
})();
""".trimIndent()
