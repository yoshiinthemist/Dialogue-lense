package com.example

import com.example.domain.analysis.RedirectDecision
import com.example.domain.analysis.WebNavigationGuard
import com.example.domain.playback.YouTubeErrorSource
import com.example.domain.playback.YouTubePlayerHealthPolicy
import com.example.domain.playback.YouTubeRecoveryAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubePlayerHealthPolicyTest {

    @Test
    fun sanitizeWebViewUserAgentPreservesRealChromeVersionAndStripsWvToken() {
        val raw = "Mozilla/5.0 (Linux; Android 15; sdk_gphone64_x86_64 Build/AE3A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/134.0.6998.135 Mobile Safari/537.36"
        val sanitized = YouTubePlayerHealthPolicy.sanitizeWebViewUserAgent(raw)

        assertFalse(sanitized.contains("; wv"))
        assertTrue(sanitized.contains("Chrome/134.0.6998.135"))
        assertTrue(sanitized.contains("Android 15"))
    }

    @Test
    fun buildMobileWatchUrlPreservesTimestampAboveTwoSeconds() {
        val atZero = YouTubePlayerHealthPolicy.buildMobileWatchUrl("dQw4w9WgXcQ", "JA", 1_500L)
        val atMinute = YouTubePlayerHealthPolicy.buildMobileWatchUrl("dQw4w9WgXcQ", "en-US", 84_500L)

        assertEquals("https://m.youtube.com/watch?v=dQw4w9WgXcQ&hl=ja", atZero)
        assertEquals("https://m.youtube.com/watch?v=dQw4w9WgXcQ&hl=en-us&t=84s", atMinute)
    }

    @Test
    fun iframeHtml5ErrorRetriesOnceWithFreshWebViewThenEscalatesToMobileWatch() {
        val firstAttempt = YouTubePlayerHealthPolicy.evaluateRecoveryAction(
            errorCode = 5,
            source = YouTubeErrorSource.IFRAME_ON_ERROR,
            currentlyUsingMobileWatch = false,
            iframeRetryCount = 0,
            recentRecoveryTimestampsMs = emptyList(),
            resumePositionMs = 42_000L,
            nowMs = 10_000L,
        )
        assertTrue(firstAttempt is YouTubeRecoveryAction.RebuildWebViewAndReload)
        firstAttempt as YouTubeRecoveryAction.RebuildWebViewAndReload
        assertFalse(firstAttempt.targetMobileWatch)
        assertEquals(42_000L, firstAttempt.resumePositionMs)

        val secondAttempt = YouTubePlayerHealthPolicy.evaluateRecoveryAction(
            errorCode = 5,
            source = YouTubeErrorSource.IFRAME_ON_ERROR,
            currentlyUsingMobileWatch = false,
            iframeRetryCount = 1,
            recentRecoveryTimestampsMs = listOf(10_000L),
            resumePositionMs = 42_000L,
            nowMs = 15_000L,
        )
        assertTrue(secondAttempt is YouTubeRecoveryAction.SwitchToMobileWatch)
        secondAttempt as YouTubeRecoveryAction.SwitchToMobileWatch
        assertTrue(secondAttempt.rebuildWebView)
        assertEquals(42_000L, secondAttempt.resumePositionMs)
    }

    @Test
    fun mobileWatchHtml5MediaErrorAndRenderCrashRebuildFreshWebViewUntilBoundedBudget() {
        val now = 200_000L
        val recoverMediaErr = YouTubePlayerHealthPolicy.evaluateRecoveryAction(
            errorCode = 3,
            source = YouTubeErrorSource.HTML5_MEDIA_ERROR,
            currentlyUsingMobileWatch = true,
            iframeRetryCount = 1,
            recentRecoveryTimestampsMs = listOf(now - 30_000L),
            resumePositionMs = 128_000L,
            nowMs = now,
        )
        assertTrue(recoverMediaErr is YouTubeRecoveryAction.RebuildWebViewAndReload)
        recoverMediaErr as YouTubeRecoveryAction.RebuildWebViewAndReload
        assertTrue(recoverMediaErr.targetMobileWatch)
        assertEquals(128_000L, recoverMediaErr.resumePositionMs)

        val exhausted = YouTubePlayerHealthPolicy.evaluateRecoveryAction(
            errorCode = -1,
            source = YouTubeErrorSource.RENDER_PROCESS_GONE,
            currentlyUsingMobileWatch = true,
            iframeRetryCount = 1,
            recentRecoveryTimestampsMs = listOf(now - 90_000L, now - 60_000L, now - 30_000L, now - 5_000L),
            resumePositionMs = 128_000L,
            nowMs = now,
        )
        assertTrue(exhausted is YouTubeRecoveryAction.ShowManualRecoveryOverlay)
    }

    @Test
    fun embedRestrictionSwitchesImmediatelyAndUnavailableShowsManualOverlay() {
        val restricted = YouTubePlayerHealthPolicy.evaluateRecoveryAction(
            errorCode = 153,
            source = YouTubeErrorSource.IFRAME_ON_ERROR,
            currentlyUsingMobileWatch = false,
            iframeRetryCount = 0,
            recentRecoveryTimestampsMs = emptyList(),
            resumePositionMs = 19_000L,
            nowMs = 5_000L,
        )
        assertTrue(restricted is YouTubeRecoveryAction.SwitchToMobileWatch)
        restricted as YouTubeRecoveryAction.SwitchToMobileWatch
        assertFalse(restricted.rebuildWebView)

        val removed = YouTubePlayerHealthPolicy.evaluateRecoveryAction(
            errorCode = 100,
            source = YouTubeErrorSource.IFRAME_ON_ERROR,
            currentlyUsingMobileWatch = false,
            iframeRetryCount = 0,
            recentRecoveryTimestampsMs = emptyList(),
            resumePositionMs = 0L,
            nowMs = 5_000L,
        )
        assertTrue(removed is YouTubeRecoveryAction.ShowManualRecoveryOverlay)
    }

    @Test
    fun youtubeNavigationGuardAllowsGoogleVideoCdnWhileBlockingAds() {
        assertEquals(
            RedirectDecision.Allow,
            WebNavigationGuard.evaluateYouTubeNavigation("https://redirector.gvt1.com/videoplayback?id=123"),
        )
        assertEquals(
            RedirectDecision.Allow,
            WebNavigationGuard.evaluateYouTubeNavigation("https://lh3.googleusercontent.com/avatar.png"),
        )
        assertTrue(
            WebNavigationGuard.evaluateYouTubeNavigation("https://googleads.g.doubleclick.net/pagead/view") is RedirectDecision.Block,
        )
    }
}
