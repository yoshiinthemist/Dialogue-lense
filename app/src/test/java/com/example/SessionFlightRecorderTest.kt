package com.example

import com.example.data.ai.ApiKeySnapshot
import com.example.data.model.CaptionDisplayMode
import com.example.data.model.DialogueLensProject
import com.example.data.model.Shot
import com.example.data.model.SubtitleSourceKind
import com.example.data.model.VideoSource
import com.example.data.model.VideoSourceKind
import com.example.domain.audio.PlaybackCaptureState
import com.example.domain.audio.PlaybackCaptureStatus
import com.example.domain.diagnostics.FindingSeverity
import com.example.domain.diagnostics.SessionFlightRecorder
import com.example.ui.state.DialogueLensUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionFlightRecorderTest {

    private fun webState(
        hasGeminiKey: Boolean = false,
        displayMode: CaptionDisplayMode = CaptionDisplayMode.BALLOONS,
    ): DialogueLensUiState {
        val project = DialogueLensProject(
            id = "diag_proj",
            title = "Japanese Live Stream",
            createdAtEpochMs = 1_000L,
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            subtitleSource = SubtitleSourceKind.AI_DRAFT,
            videoSource = VideoSource(
                uriString = "https://stream.example.jp/live/1?token=secret123456",
                displayName = "Japanese Live Stream",
                kind = VideoSourceKind.WEB_STREAM,
                durationMs = 120_000L,
                width = 1280,
                height = 720,
            ),
            shots = listOf(Shot("shot_1", 0L, 120_000L, cutType = "WEB_STREAM")),
            speakers = emptyList(),
            faceTracks = emptyList(),
            dialogueEvents = emptyList(),
        )
        return DialogueLensUiState(
            project = project,
            displayMode = displayMode,
            apiKeySnapshot = ApiKeySnapshot(hasGeminiKey = hasGeminiKey),
            playbackCaptureState = PlaybackCaptureState(
                status = PlaybackCaptureStatus.LISTENING,
                liveRmsLevel = 0.0f,
                livePeakLevel = 0.0f,
            ),
        )
    }

    @Test
    fun redactSecretsStripsGeminiOpenAiAndTokenParams() {
        val raw = "Failed AIzaSyD1234567890abcdefghij and sk-proj-9876543210zyxwvutsrq with api_key=MYSECRET"
        val cleaned = SessionFlightRecorder.redactSecrets(raw)
        assertFalse(cleaned.contains("AIzaSyD"))
        assertFalse(cleaned.contains("sk-proj-"))
        assertFalse(cleaned.contains("MYSECRET"))
        assertTrue(cleaned.contains("[REDACTED]"))
    }

    @Test
    fun buildStopReportFlagsMissingKeysSilentCaptureAndScoutCorsAndRecordsTimeline() {
        val recorder = SessionFlightRecorder()
        recorder.startNewSession(
            sourceKind = VideoSourceKind.WEB_STREAM,
            title = "Japanese Live Stream",
            uriString = "https://stream.example.jp/live/1",
            nowWallMs = 10_000L,
        )
        recorder.recordUserTap("play_tapped", "source=WEB_STREAM", mediaTimeMs = 0L, nowWallMs = 10_500L)
        recorder.recordWebPlaybackDiagnostic(isScout = true, code = "scout_audio_webaudio_silent_cors", mediaTimeMs = 2_000L, nowWallMs = 12_000L)
        recorder.recordCaptureTelemetry(
            status = PlaybackCaptureStatus.LISTENING,
            statusMessage = "Listening (2s / 6s)",
            rms = 0.0f,
            peak = 0.0f,
            verifiedSlices = 0,
            silentDrops = 1,
            discontinuities = 0,
            mediaTimeMs = 6_000L,
            nowWallMs = 16_000L,
        )
        recorder.recordUserTap("stop_and_diagnose_tapped", "wasPlaying=true", mediaTimeMs = 8_000L, nowWallMs = 18_000L)

        val report = recorder.buildStopReport(
            state = webState(hasGeminiKey = false),
            existingSnapshotText = "=== Snapshot ===",
            nowWallMs = 18_000L,
        )

        assertTrue(report.findings.any { it.area == "AI Keys" && it.severity == FindingSeverity.FAIL })
        assertTrue(report.findings.any { it.area == "Live Audio Capture" && it.severity == FindingSeverity.FAIL })
        assertTrue(report.findings.any { it.area == "Scout Audio" && it.severity == FindingSeverity.WARN })
        assertTrue(report.fullReportText.contains("DIALOGUELENS STOP & DIAGNOSE REPORT"))
        assertTrue(report.fullReportText.contains("play_tapped"))
        assertTrue(report.fullReportText.contains("scout_audio_webaudio_silent_cors"))
        assertTrue(report.fullReportText.contains("stop_and_diagnose_tapped"))
        assertFalse("URL token param must be redacted", report.fullReportText.contains("secret123456"))
    }
}
