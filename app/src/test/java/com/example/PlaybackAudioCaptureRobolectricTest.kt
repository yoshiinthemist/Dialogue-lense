package com.example

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.DialogueLensProject
import com.example.data.model.Shot
import com.example.data.model.SubtitleSourceKind
import com.example.data.model.VideoSource
import com.example.data.model.VideoSourceKind
import com.example.domain.audio.CaptureStageMetrics
import com.example.domain.audio.CaptureUidFilterMode
import com.example.domain.audio.CapturedAudioArtifact
import com.example.domain.audio.MediaProjectionCaptureService
import com.example.domain.audio.PlaybackAudioCaptureCoordinator
import com.example.domain.audio.PlaybackCaptureState
import com.example.domain.audio.PlaybackCaptureStatus
import com.example.domain.pipeline.YouTubeCapabilityReport
import com.example.ui.editor.InspectorTab
import com.example.ui.editor.TimelineSubtitleEditor
import com.example.ui.state.DialogueLensViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlaybackAudioCaptureRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleYouTubeProject(videoId: String = "k284cZNqFJw"): DialogueLensProject =
        DialogueLensProject(
            id = "yt_bridge_test",
            title = "YouTube Audio Bridge Test",
            createdAtEpochMs = 1_000L,
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            subtitleSource = SubtitleSourceKind.AI_DRAFT,
            videoSource = VideoSource(
                uriString = "https://www.youtube.com/watch?v=$videoId",
                displayName = "Test Video",
                kind = VideoSourceKind.YOUTUBE_COMPLIANT,
                durationMs = 180_000L,
                width = 1920,
                height = 1080,
                youtubeVideoId = videoId,
            ),
            shots = listOf(Shot("shot_1", 0L, 180_000L, cutType = "EMBEDDED_YOUTUBE")),
            speakers = emptyList(),
            faceTracks = emptyList(),
            dialogueEvents = emptyList(),
        )

    @Test
    fun manifestDeclaresAudioCapturePermissionsAndMediaProjectionService() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = app.packageManager
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                app.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        }
        val requested = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(Manifest.permission.RECORD_AUDIO in requested)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE in requested)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION in requested)
        assertTrue(Manifest.permission.POST_NOTIFICATIONS in requested)

        val component = ComponentName(app, MediaProjectionCaptureService::class.java)
        val serviceInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getServiceInfo(component, 0)
        }
        assertFalse(serviceInfo.exported)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            serviceInfo.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
    }

    @Test
    fun viewModelConsentAndProofControlsManageStateHonestly() {
        PlaybackAudioCaptureCoordinator.resetToIdle()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = DialogueLensViewModel(app)
        vm.loadProject(sampleYouTubeProject())

        assertFalse(vm.uiState.value.showAudioCaptureConsentSheet)
        vm.openAudioCaptureConsentSheet()
        assertTrue(vm.uiState.value.showAudioCaptureConsentSheet)

        vm.dismissAudioCaptureConsentSheet()
        assertFalse(vm.uiState.value.showAudioCaptureConsentSheet)

        vm.openAudioCaptureConsentSheet()
        assertTrue(vm.confirmAudioCaptureConsent())
        vm.onMediaProjectionConsentResult(Activity.RESULT_CANCELED, Intent())
        assertEquals(
            PlaybackCaptureStatus.PERMISSION_DENIED,
            vm.uiState.value.playbackCaptureState.status,
        )

        vm.setAudioCaptureUidFilterMode(CaptureUidFilterMode.ALL_MEDIA_USAGE)
        vm.setAudioCaptureSliceDurationSec(20)
        assertEquals(CaptureUidFilterMode.ALL_MEDIA_USAGE, vm.uiState.value.playbackCaptureState.uidFilterMode)
        assertEquals(20, vm.uiState.value.playbackCaptureState.sliceDurationSec)

        val proofJson = vm.buildAudioCaptureProofJson()
        assertTrue(proofJson.contains("\"hasAheadOfPlaybackAccess\": false"))
        assertTrue(proofJson.contains("\"uidFilterMode\": \"ALL_MEDIA_USAGE\""))
        assertTrue(proofJson.contains("\"sliceDurationSec\": 20"))
    }

    @Test
    fun diagnosticsTabRendersAudioCaptureBridgeProofCardWithArtifactTelemetry() {
        val proj = sampleYouTubeProject()
        val artifact = CapturedAudioArtifact(
            artifactId = "cap_k284cZNqFJw_1_0",
            videoId = "k284cZNqFJw",
            mediaStartMs = 0L,
            mediaEndMs = 15_000L,
            durationMs = 15_000L,
            sampleRateHz = 16_000,
            pcmByteCount = 480_000,
            wavByteCount = 480_044,
            sha256Prefix = "a1b2c3d4e5f6",
            rmsAmplitude = 0.0842f,
            peakAmplitude = 0.412f,
            isSilentDiscarded = false,
            uidFilterMode = CaptureUidFilterMode.SAME_APP_UID,
            capturedAtEpochMs = 10_000L,
            stageMetrics = CaptureStageMetrics(
                captureSpanMs = 15_000L,
                encodeMs = 9L,
                aiInferenceMs = 1_840L,
                releaseGateMs = 14L,
                providerLabel = "Firebase AI Logic",
                modelLabel = "gemini-3.8-flash",
            ),
            rawJapaneseLines = listOf("みんな、準備はいいか？"),
            englishCueLines = listOf("Everyone, are you ready?"),
        )
        val captureState = PlaybackCaptureState(
            status = PlaybackCaptureStatus.LISTENING,
            uidFilterMode = CaptureUidFilterMode.SAME_APP_UID,
            sliceDurationSec = 15,
            activeVideoId = "k284cZNqFJw",
            currentBufferFillMs = 7_000L,
            liveRmsLevel = 0.07f,
            livePeakLevel = 0.35f,
            verifiedSliceCount = 1,
            statusMessage = "Listening (7s / 15s) · live 1x audio",
            latestArtifact = artifact,
            recentArtifacts = listOf(artifact),
        )

        composeRule.setContent {
            MaterialTheme {
                Box(modifier = Modifier.size(width = 412.dp, height = 915.dp)) {
                    TimelineSubtitleEditor(
                        project = proj,
                        currentTimeMs = 7_000L,
                        selectedEventId = null,
                        isTranslatingAi = false,
                        initialTab = InspectorTab.DIAGNOSTICS,
                        onSelectEvent = {},
                        onSeekTo = {},
                        onAssignSpeaker = { _, _ -> },
                        onUpdateEvent = { _, _, _, _, _, _, _ -> },
                        onMergeWithNext = {},
                        onSplitEvent = {},
                        onResetAnchor = {},
                        onRenameSpeaker = { _, _, _ -> },
                        onTranslateWithAi = {},
                        onAnalyzeSpeakers = {},
                        onAddManualLine = { _, _, _ -> },
                        youtubeCapabilities = YouTubeCapabilityReport(
                            hasPlaybackCaptureConsent = true,
                            hasVerifiedAudioArtifact = true,
                            hasRawAudioAccess = true,
                            hasAheadOfPlaybackAccess = false,
                        ),
                        playbackCaptureState = captureState,
                    )
                }
            }
        }

        composeRule.onNodeWithTag("copy_diagnostics_snapshot_card").assertIsDisplayed()
        composeRule.onNodeWithTag("diagnostics_copy_report_button").assertIsDisplayed()
        composeRule.onNodeWithTag("diagnostics_share_report_button").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_diagnostics_list")
            .performScrollToNode(hasTestTag("youtube_audio_capture_proof_card"))
        composeRule.onNodeWithTag("youtube_audio_capture_proof_card").assertIsDisplayed()
        composeRule.onNodeWithTag("diagnostics_capture_toggle_button").assertIsDisplayed()
        composeRule.onNodeWithTag("uid_filter_same_app_chip").assertIsDisplayed()
        composeRule.onNodeWithTag("uid_filter_all_media_chip").assertIsDisplayed()
        composeRule.onNodeWithTag("slice_window_15s_chip").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("studio_diagnostics_list")
            .performScrollToNode(hasTestTag("youtube_audio_capture_artifact_card"))
        composeRule.onNodeWithTag("latest_captured_artifact_box").assertIsDisplayed()
        composeRule.onNodeWithTag("export_captured_wav_button").assertIsDisplayed()
        composeRule.onNodeWithTag("export_capture_proof_button").assertIsDisplayed()
    }
}
