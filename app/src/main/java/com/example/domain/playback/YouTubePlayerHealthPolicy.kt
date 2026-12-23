package com.example.domain.playback

import kotlin.math.min

enum class YouTubeErrorSource {
    IFRAME_ON_ERROR,
    HTML5_MEDIA_ERROR,
    DOM_PLAYER_ERROR,
    RENDER_PROCESS_GONE,
    HTTP_OR_NETWORK_ERROR,
    API_LOAD_TIMEOUT,
    STALL_WATCHDOG,
}

sealed interface YouTubeRecoveryAction {
    data class SwitchToMobileWatch(
        val resumePositionMs: Long,
        val rebuildWebView: Boolean,
        val delayMs: Long,
    ) : YouTubeRecoveryAction

    data class RebuildWebViewAndReload(
        val targetMobileWatch: Boolean,
        val resumePositionMs: Long,
        val delayMs: Long,
    ) : YouTubeRecoveryAction

    data class ShowManualRecoveryOverlay(
        val message: String,
        val canOpenInYouTube: Boolean = true,
    ) : YouTubeRecoveryAction
}

/**
 * Pure recovery & WebView configuration policy for embedded YouTube playback.
 * Keeps User-Agent aligned with Chromium's real version (preventing Sec-CH-UA / BotGuard
 * HTML5 errors) and bounds automatic fresh-WebView / mobile-watch recoveries so transient
 * MediaCodec or renderer crashes heal in-place at the viewer's exact timestamp.
 */
object YouTubePlayerHealthPolicy {

    const val RECOVERY_WINDOW_MS = 120_000L
    const val MAX_AUTO_RECOVERIES_IN_WINDOW = 4

    private val EMBED_RESTRICTION_CODES = setOf(101, 150, 152, 153)
    private val BACKOFF_MS = longArrayOf(450L, 1_200L, 2_500L, 4_000L)

    /**
     * Preserves Chromium's real major/build version and platform from [defaultUserAgent]
     * so User-Agent matches `Sec-CH-UA` client hints, removing only the `; wv` WebView token.
     */
    fun sanitizeWebViewUserAgent(defaultUserAgent: String): String {
        val clean = defaultUserAgent.trim()
        if (clean.isEmpty()) {
            return "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        }
        return clean
            .replace("; wv)", ")")
            .replace("; wv;", ";")
            .replace(" wv)", ")")
            .trim()
    }

    fun sanitizeVideoId(rawVideoId: String): String =
        rawVideoId.replace(Regex("[^0-9A-Za-z_-]"), "")

    fun sanitizeLanguage(rawLang: String): String =
        rawLang.trim().lowercase().replace(Regex("[^a-z-]"), "").ifBlank { "en" }

    fun buildMobileWatchUrl(
        videoId: String,
        preferredLang: String,
        resumePositionMs: Long,
    ): String {
        val safeId = sanitizeVideoId(videoId)
        val safeLang = sanitizeLanguage(preferredLang)
        val resumeSec = (resumePositionMs / 1000L).coerceAtLeast(0L)
        return buildString {
            append("https://m.youtube.com/watch?v=").append(safeId)
            append("&hl=").append(safeLang)
            if (resumeSec >= 2L) {
                append("&t=").append(resumeSec).append("s")
            }
        }
    }

    fun pruneRecoveryWindow(
        timestampsMs: List<Long>,
        nowMs: Long,
    ): List<Long> = timestampsMs.filter { ts -> ts in (nowMs - RECOVERY_WINDOW_MS)..nowMs }

    fun evaluateRecoveryAction(
        errorCode: Int,
        source: YouTubeErrorSource,
        currentlyUsingMobileWatch: Boolean,
        iframeRetryCount: Int,
        recentRecoveryTimestampsMs: List<Long>,
        resumePositionMs: Long,
        nowMs: Long,
    ): YouTubeRecoveryAction {
        val safeResumeMs = resumePositionMs.coerceAtLeast(0L)

        // Video removed or private cannot succeed with retries
        if (source == YouTubeErrorSource.IFRAME_ON_ERROR && errorCode == 100) {
            return YouTubeRecoveryAction.ShowManualRecoveryOverlay(
                message = "This YouTube video is unavailable or private (Error 100).",
                canOpenInYouTube = true,
            )
        }

        // Creator/network embed restrictions -> switch immediately to mobile watch player
        if (!currentlyUsingMobileWatch &&
            source == YouTubeErrorSource.IFRAME_ON_ERROR &&
            errorCode in EMBED_RESTRICTION_CODES
        ) {
            return YouTubeRecoveryAction.SwitchToMobileWatch(
                resumePositionMs = safeResumeMs,
                rebuildWebView = false,
                delayMs = 0L,
            )
        }

        val activeWindow = pruneRecoveryWindow(recentRecoveryTimestampsMs, nowMs)
        if (activeWindow.size >= MAX_AUTO_RECOVERIES_IN_WINDOW) {
            return YouTubeRecoveryAction.ShowManualRecoveryOverlay(
                message = "HTML5 video playback hit repeated errors. Tap Reload Player to reset the stream or open in YouTube.",
                canOpenInYouTube = true,
            )
        }

        val delayMs = BACKOFF_MS[min(activeWindow.size, BACKOFF_MS.lastIndex)]

        if (currentlyUsingMobileWatch) {
            return YouTubeRecoveryAction.RebuildWebViewAndReload(
                targetMobileWatch = true,
                resumePositionMs = safeResumeMs,
                delayMs = delayMs,
            )
        }

        // In IFrame mode:
        // - On first transient failure (or render process crash), rebuild a fresh WebView on IFrame at resume timestamp.
        // - If IFrame fails again with HTML5 / DOM / API errors, escalate to a fresh WebView on Mobile Watch.
        val shouldEscalateToMobileWatch = iframeRetryCount >= 1 &&
            source != YouTubeErrorSource.RENDER_PROCESS_GONE
        return if (shouldEscalateToMobileWatch) {
            YouTubeRecoveryAction.SwitchToMobileWatch(
                resumePositionMs = safeResumeMs,
                rebuildWebView = true,
                delayMs = delayMs,
            )
        } else {
            YouTubeRecoveryAction.RebuildWebViewAndReload(
                targetMobileWatch = false,
                resumePositionMs = safeResumeMs,
                delayMs = delayMs,
            )
        }
    }
}
