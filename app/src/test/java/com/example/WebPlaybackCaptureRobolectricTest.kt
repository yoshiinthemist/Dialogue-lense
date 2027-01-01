package com.example

import android.app.Activity
import android.content.Intent
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.DialogueLensProject
import com.example.data.model.QuotaSaverMode
import com.example.data.model.Shot
import com.example.data.model.SubtitleSourceKind
import com.example.data.model.VideoSource
import com.example.data.model.VideoSourceKind
import com.example.domain.audio.PlaybackAudioCaptureCoordinator
import com.example.domain.audio.PlaybackCaptureStatus
import com.example.ui.state.DialogueLensViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WebPlaybackCaptureRobolectricTest {
    private fun project() = DialogueLensProject(
        id = "web-capture-fixture",
        title = "Neutral web playback fixture",
        createdAtEpochMs = 1_000L,
        sourceLanguage = "English",
        targetLanguage = "English",
        subtitleSource = SubtitleSourceKind.AI_DRAFT,
        videoSource = VideoSource(
            uriString = "https://example.com/watch/fixture",
            displayName = "Neutral web playback fixture",
            kind = VideoSourceKind.WEB_STREAM,
            durationMs = 120_000L,
            width = 640,
            height = 360,
        ),
        shots = listOf(Shot("shot_1", 0L, 120_000L, cutType = "WEB_STREAM")),
        speakers = emptyList(),
        faceTracks = emptyList(),
        dialogueEvents = emptyList(),
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun withViewModel(block: (DialogueLensViewModel) -> Unit) {
        val scheduler = TestCoroutineScheduler()
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        val store = ViewModelStore()
        PlaybackAudioCaptureCoordinator.resetToIdle()
        try {
            val vm = DialogueLensViewModel(ApplicationProvider.getApplicationContext())
            store.put("web-audio-capture", vm)
            vm.setQuotaSaverMode(QuotaSaverMode.ZERO_CLOUD)
            vm.loadProject(project())
            vm.setPlaybackSpeed(1f)
            block(vm)
        } finally {
            try {
                store.clear()
                PlaybackAudioCaptureCoordinator.resetToIdle()
                scheduler.runCurrent()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    @Test
    fun webViewerPublishesOwnedClockButScoutAndUnrelatedYouTubeCallbacksCannotRetargetIt() = withViewModel { vm ->
        vm.onWebStreamPlaybackState(12_000L, 120_000L, false)
        val viewerId = PlaybackAudioCaptureCoordinator.state.value.activeVideoId
        assertTrue(viewerId.contains("WEB_STREAM"))
        assertTrue(PlaybackAudioCaptureCoordinator.matchesPlaybackTarget(viewerId))
        vm.onScoutWebStreamPlaybackState(70_000L, 120_000L, true)
        vm.onYouTubePlaybackState(80_000L, 120_000L, true)
        assertEquals(viewerId, PlaybackAudioCaptureCoordinator.state.value.activeVideoId)
        assertFalse(vm.uiState.value.isPlaying)
        assertFalse(PlaybackAudioCaptureCoordinator.state.value.isCaptureActive)
    }

    @Test
    fun webCaptureRequiresExplicitConsentAndDeclineKeepsItInactive() = withViewModel { vm ->
        assertFalse(vm.uiState.value.showAudioCaptureConsentSheet)
        vm.openAudioCaptureConsentSheet()
        assertTrue(vm.uiState.value.showAudioCaptureConsentSheet)
        assertTrue(vm.confirmAudioCaptureConsent())
        vm.onMediaProjectionConsentResult(Activity.RESULT_CANCELED, Intent())
        assertEquals(PlaybackCaptureStatus.PERMISSION_DENIED, PlaybackAudioCaptureCoordinator.state.value.status)
        assertFalse(PlaybackAudioCaptureCoordinator.state.value.isCaptureActive)
        assertFalse(vm.confirmAudioCaptureConsent())
    }

    @Test
    fun reloadingSameProjectRotatesOwnershipAndRejectsPreviousConsentResult() = withViewModel { vm ->
        vm.onWebStreamPlaybackState(1_000L, 120_000L, false)
        val oldId = PlaybackAudioCaptureCoordinator.state.value.activeVideoId
        vm.openAudioCaptureConsentSheet()
        assertTrue(vm.confirmAudioCaptureConsent())
        vm.loadProject(project())
        vm.onWebStreamPlaybackState(1_000L, 120_000L, false)
        assertNotEquals(oldId, PlaybackAudioCaptureCoordinator.state.value.activeVideoId)
        vm.onMediaProjectionConsentResult(Activity.RESULT_OK, Intent())
        assertTrue(vm.uiState.value.statusBanner.orEmpty().contains("Video changed"))
        assertFalse(PlaybackAudioCaptureCoordinator.state.value.isCaptureActive)
    }

    @Test
    fun committedSeekRotatesCaptureTimelineAndInvalidatesPendingConsent() = withViewModel { vm ->
        vm.onWebStreamPlaybackState(1_000L, 120_000L, false)
        val oldId = PlaybackAudioCaptureCoordinator.state.value.activeVideoId
        vm.openAudioCaptureConsentSheet()
        assertTrue(vm.confirmAudioCaptureConsent())
        vm.seekTo(40_000L)
        assertNotEquals(oldId, PlaybackAudioCaptureCoordinator.state.value.activeVideoId)
        vm.onMediaProjectionConsentResult(Activity.RESULT_OK, Intent())
        assertTrue(vm.uiState.value.statusBanner.orEmpty().contains("Video changed"))
        assertFalse(PlaybackAudioCaptureCoordinator.state.value.isCaptureActive)
    }

    @Test
    fun nonNormalSpeedCannotRequestCaptureOrStartQueuedProjection() = withViewModel { vm ->
        vm.onWebStreamPlaybackState(1_000L, 120_000L, false)
        val captureId = PlaybackAudioCaptureCoordinator.state.value.activeVideoId
        vm.openAudioCaptureConsentSheet()
        assertTrue(vm.confirmAudioCaptureConsent())
        vm.setPlaybackSpeed(1.5f)
        assertFalse(PlaybackAudioCaptureCoordinator.matchesPlaybackTarget(captureId))
        vm.onMediaProjectionConsentResult(Activity.RESULT_OK, Intent())
        assertTrue(vm.uiState.value.statusBanner.orEmpty().contains("1×"))
        assertFalse(PlaybackAudioCaptureCoordinator.state.value.isCaptureActive)
        vm.openAudioCaptureConsentSheet()
        assertFalse(vm.uiState.value.showAudioCaptureConsentSheet)
    }

    @Test
    fun webViewerObservedInPagePlayPromotesPlaybackWithoutForcingPause() = withViewModel { vm ->
        // Initial Viewer idle state is paused; tapping the page's own Play button sends isPlaying=true.
        vm.onWebStreamPlaybackState(4_000L, 120_000L, true)
        assertTrue(vm.uiState.value.isPlaying)
        assertTrue(vm.uiState.value.readinessSnapshot.isWatchNowBypassActive)
        // Must NOT force-pause the in-page playback
        assertFalse(vm.uiState.value.streamPlayRequest?.second == false)
    }

    @Test
    fun explicitAppPauseStillBlocksTrailingInPagePlayCallback() = withViewModel { vm ->
        vm.onWebStreamPlaybackState(4_000L, 120_000L, true)
        assertTrue(vm.uiState.value.isPlaying)
        vm.pausePlayback()
        assertFalse(vm.uiState.value.isPlaying)
        // A stale/trailing isPlaying=true callback arriving right after Pause must be paused, not promoted
        vm.onWebStreamPlaybackState(4_100L, 120_000L, true)
        assertFalse(vm.uiState.value.isPlaying)
        assertEquals(false, vm.uiState.value.streamPlayRequest?.second)
    }

    @Test
    fun liveCapturedPastTimestampedCuesStillRenderVisibleBalloonsDuringLivePlayback() = withViewModel { vm ->
        // Simulate playback already advanced to 11s while a 0s-6s live capture slice just finished AI.
        vm.onWebStreamPlaybackState(11_000L, 120_000L, true)
        val liveCue = com.example.data.model.DialogueEvent(
            id = "live_cap_evt_1",
            startTimeMs = 1_200L,
            endTimeMs = 4_800L,
            sourceText = "行くぞ！",
            translatedText = "Let's go!",
            speakerId = "spk_1",
            speakerConfidence = 0.8f,
            faceTrackId = null,
            faceConfidence = 0f,
            shotId = "shot_1",
        )
        vm.liveCapturedCaptionQueue.enqueue(listOf(liveCue))
        vm.publishReleasedEventsToProject(
            startMs = 0L,
            endMs = 6_000L,
            releasedEvents = listOf(liveCue),
            coverageStatus = com.example.data.model.CoverageStatus.VERIFIED_DIALOGUE,
            source = SubtitleSourceKind.AI_DRAFT,
            speakers = listOf(
                com.example.data.model.Speaker(
                    id = "spk_1",
                    defaultLabel = "Speaker A",
                    accentIndex = 0,
                )
            ),
        )

        // Accurate media timestamps stay preserved on the timeline for replay/scrubbing...
        val stored = vm.uiState.value.project.dialogueEvents.firstOrNull { it.id == "live_cap_evt_1" }
        assertTrue(stored != null && stored.startTimeMs == 1_200L && stored.endTimeMs == 4_800L)
        // ...AND the manga speech bubble is immediately visible on screen at currentTimeMs = 11_000L!
        val rendered = vm.uiState.value.placedBalloons
        assertTrue(
            "Expected live-captured bubble to be visible at currentTimeMs=11_000ms even though slice ended at 6_000ms",
            rendered.any { it.event.translatedText == "Let's go!" },
        )
    }

    @Test
    fun fragmentOnlyWebNavUpdatesDoNotRotateCaptureTargetWhilePathChangesDo() = withViewModel { vm ->
        vm.onViewerWebNavChanged(
            com.example.domain.analysis.WebNavigationState(
                currentUrl = "https://example.com/watch/episode-1",
            )
        )
        vm.onWebStreamPlaybackState(2_000L, 120_000L, true)
        val initialId = PlaybackAudioCaptureCoordinator.state.value.activeVideoId

        // Fragment/query tweak on the same episode URL must NOT invalidate active capture.
        vm.onViewerWebNavChanged(
            com.example.domain.analysis.WebNavigationState(
                currentUrl = "https://example.com/watch/episode-1?autoplay=1#t=2",
            )
        )
        vm.onWebStreamPlaybackState(2_500L, 120_000L, true)
        assertEquals(initialId, PlaybackAudioCaptureCoordinator.state.value.activeVideoId)

        // Navigating to a different episode path MUST rotate capture ownership.
        vm.onViewerWebNavChanged(
            com.example.domain.analysis.WebNavigationState(
                currentUrl = "https://example.com/watch/episode-2",
            )
        )
        vm.onWebStreamPlaybackState(500L, 120_000L, true)
        assertNotEquals(initialId, PlaybackAudioCaptureCoordinator.state.value.activeVideoId)
    }

    @Test
    fun stopSessionAndGenerateDiagnosticReportCutsEverythingAndProducesActionableReport() = withViewModel { vm ->
        vm.onWebStreamPlaybackState(7_500L, 120_000L, true)
        vm.toggleFullscreenTheater()
        vm.onWebStreamPlaybackDiagnostic(isScout = true, code = "scout_audio_webaudio_started")
        assertTrue(vm.uiState.value.isPlaying)
        assertTrue(vm.uiState.value.isFullscreenTheater)

        vm.stopSessionAndGenerateDiagnosticReport()

        val afterStop = vm.uiState.value
        assertFalse("Stop must halt playback", afterStop.isPlaying)
        assertFalse("Stop must exit fullscreen so diagnostic report is visible", afterStop.isFullscreenTheater)
        assertEquals(false, afterStop.streamPlayRequest?.second)
        assertEquals(false, afterStop.scoutPlayRequest?.second)
        val report = afterStop.activeDiagnosticReport
        assertTrue("Stop must produce a diagnostic report", report != null)
        assertTrue(report!!.fullReportText.contains("stop_and_diagnose_tapped"))
        assertTrue(report.fullReportText.contains("scout_audio_webaudio_started"))

        vm.dismissDiagnosticReportSheet()
        assertTrue(vm.uiState.value.activeDiagnosticReport == null)
    }
}
