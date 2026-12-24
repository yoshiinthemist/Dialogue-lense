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
}
