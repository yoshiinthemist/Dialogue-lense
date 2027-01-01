package com.example.ui.state

import com.example.data.ai.ScoutHeartbeatSnapshot
import com.example.data.ai.TranslationProvider
import com.example.data.model.BalloonStyleSettings
import com.example.data.model.CaptionDisplayMode
import com.example.data.model.DialogueLensProject
import com.example.data.model.GlossaryEntry
import com.example.data.model.NormalizedRect
import com.example.data.model.QuotaSaverMode
import com.example.data.model.VideoChapter
import com.example.data.model.YouTubeNativeCcState
import com.example.data.project.DemoScenarioFactory
import com.example.data.subtitle.SubtitleParser
import com.example.domain.analysis.CoverageSummary
import com.example.domain.analysis.LookaheadWindowPlanner
import com.example.domain.analysis.TimeWindowRange
import com.example.domain.analysis.TranscriptDiagnostics
import com.example.domain.analysis.WebNavCommand
import com.example.domain.analysis.WebNavigationState
import com.example.domain.audio.PlaybackCaptureState
import com.example.domain.layout.PlacedBalloon
import com.example.domain.layout.VisualStabilityDiagnosticsSnapshot
import com.example.domain.media.MediaCapabilities
import com.example.domain.media.MediaSourceAdapterRegistry
import com.example.domain.pipeline.ReleasedPlaybackSnapshot
import com.example.domain.pipeline.YouTubeCapabilityReport
import com.example.domain.playback.PlaybackReadinessSnapshot
import com.example.domain.sentinel.SentinelInspectorSnapshot

sealed interface AnalysisStatus {
    data object Ready : AnalysisStatus
    data class Processing(
        val phaseLabel: String,
        val progress: Float,
        val analyzedUpToMs: Long,
        val totalMs: Long,
    ) : AnalysisStatus
    data class Error(val message: String) : AnalysisStatus
}

sealed interface ScoutCaptionState {
    data object Idle : ScoutCaptionState
    data class FetchingCaptions(val message: String) : ScoutCaptionState
    data class AiTranscribing(
        val message: String,
        val completedWindows: Int = 0,
        val cuesSoFar: Int = 0,
    ) : ScoutCaptionState
    data class Ready(
        val sourceLabel: String,
        val cueCount: Int,
        val speakerCount: Int,
    ) : ScoutCaptionState
    data class Error(
        val message: String,
        val canRetryAi: Boolean = true,
        val isPausedMidVideo: Boolean = false,
        val isQuotaExhausted: Boolean = false,
    ) : ScoutCaptionState
}

data class SpeakerGlossaryToast(
    val id: Long,
    val speakerId: String,
    val isRename: Boolean,
    val title: String,
    val detail: String,
    val accentIndex: Int,
    val isUnknown: Boolean,
)

enum class AppDestination(val label: String) {
    WATCH("Watch"),
    LIBRARY("Library"),
    STUDIO("Studio"),
}

data class DialogueLensUiState(
    val project: DialogueLensProject = DemoScenarioFactory.createDemoProject(),
    val savedProjects: List<DialogueLensProject> = emptyList(),
    val activeDestination: AppDestination = AppDestination.LIBRARY,
    val isPlaying: Boolean = false,
    val isMuted: Boolean = false,
    val currentTimeMs: Long = 600L,
    val displayMode: CaptionDisplayMode = CaptionDisplayMode.BALLOONS,
    val styleSettings: BalloonStyleSettings = BalloonStyleSettings(),
    val isEditMode: Boolean = false,
    val selectedEventId: String? = null,
    val placedBalloons: List<PlacedBalloon> = emptyList(),
    val analysisStatus: AnalysisStatus = AnalysisStatus.Ready,
    val scoutCaptionState: ScoutCaptionState = ScoutCaptionState.Idle,
    val youtubeNativeCcTrackCount: Int? = null,
    val youtubeNativeCcLang: String = "",
    val youtubeNativeCcState: YouTubeNativeCcState = YouTubeNativeCcState.LOADING,
    val youtubeNativeCcTrackEnabled: Boolean = false,
    val youtubeNativeCcProbeBlocked: Boolean = false,
    val scoutDiagnosticDetail: String = "",
    val activeSpeakerToast: SpeakerGlossaryToast? = null,
    val statusBanner: String? = null,
    val isTranslatingAi: Boolean = false,
    val characterColorMemory: Map<String, Int> = emptyMap(),
    val streamPlayRequest: Pair<Int, Boolean>? = null,
    val youtubeSeekRequest: Pair<Int, Long>? = null,
    val dualInstanceEnabled: Boolean = true,
    val isCinemaIntroActive: Boolean = false,
    val introRemainingMs: Long = 0L,
    val introTotalDurationMs: Long = LookaheadWindowPlanner.INTRO_DURATION_MS,
    val requiredOpeningLeadWindows: Int = 1,
    val isOpeningSpeakersReady: Boolean = false,
    val isScoutCatchUpBuffering: Boolean = false,
    val scoutTimeMs: Long = 0L,
    val scoutedUpToMs: Long = 0L,
    val scoutStatusText: String = "",
    val scoutPlayRequest: Pair<Int, Boolean>? = null,
    val scoutSeekRequest: Pair<Int, Long>? = null,
    val showScoutMonitorPip: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val isFullscreenTheater: Boolean = false,
    val canUndo: Boolean = false,
    val exportProgress: Float? = null,
    val glossaryEntries: List<GlossaryEntry> = emptyList(),
    val showStartLauncher: Boolean = true,
    val hasPendingPlayIntro: Boolean = false,
    val quickPickerEventId: String? = null,
    val resumeAfterQuickPicker: Boolean = false,
    val quotaSaverMode: QuotaSaverMode = QuotaSaverMode.PRO_ACCURACY,
    val scoutHeartbeat: ScoutHeartbeatSnapshot = ScoutHeartbeatSnapshot(),
    val subtitlePrepState: SubtitlePrepState = SubtitlePrepState.Idle,
    val selectedPrepFormat: SubtitleParser.SubtitleExportFormat = SubtitleParser.SubtitleExportFormat.SRT,
    val liveFaceExclusionRects: List<NormalizedRect> = emptyList(),
    val bufferedWindowRanges: List<TimeWindowRange> = emptyList(),
    val scoutCompletedWindows: Int = 0,
    val scoutTotalWindows: Int = 0,
    val scoutFailedSliceCount: Int = 0,
    val coverageSummary: CoverageSummary = CoverageSummary(),
    val transcriptDiagnostics: TranscriptDiagnostics = TranscriptDiagnostics(),
    val viewerWebNav: WebNavigationState = WebNavigationState(),
    val scoutWebNav: WebNavigationState = WebNavigationState(),
    val viewerWebNavCommand: WebNavCommand? = null,
    val scoutWebNavCommand: WebNavCommand? = null,
    val showScoutBrowserModal: Boolean = false,
    val selectedHealBeaconId: String? = null,
    val isDialoguePanelExpanded: Boolean = true,
    val activeChapter: VideoChapter? = null,
    val humanReadiness: HumanReadableReadiness = HumanReadableReadiness(
        label = "Ready",
        detail = "Choose a video to begin.",
        tone = ReadinessTone.READY,
    ),
    val mediaCapabilities: MediaCapabilities = MediaSourceAdapterRegistry.default.capabilitiesFor(
        DemoScenarioFactory.createDemoProject().videoSource,
    ),
    val readinessSnapshot: PlaybackReadinessSnapshot = PlaybackReadinessSnapshot(),
    val visualStabilitySnapshot: VisualStabilityDiagnosticsSnapshot = VisualStabilityDiagnosticsSnapshot(),
    val sentinelSnapshot: SentinelInspectorSnapshot = SentinelInspectorSnapshot(),
    val releaseSnapshot: ReleasedPlaybackSnapshot = ReleasedPlaybackSnapshot(),
    val youtubeCapabilities: YouTubeCapabilityReport = YouTubeCapabilityReport(),
    val playbackCaptureState: PlaybackCaptureState = PlaybackCaptureState(),
    val showAudioCaptureConsentSheet: Boolean = false,
    val isYouTubeAdPlaying: Boolean = false,
    val hasCompletedOnboarding: Boolean = true,
    val seekGeneration: Long = 0L,
    val measurementEpoch: Long = 0L,
    val translationProvider: TranslationProvider = TranslationProvider.GEMINI,
    val openAiFallbackEnabled: Boolean = false,
    val openAiBackendUrl: String = "",
    val openAiSpendingCapUsd: Float = 2.0f,
    val openAiSpentUsd: Double = 0.0,
    val openAiBackendConfigured: Boolean = false,
    val openAiCapReached: Boolean = false,
    val openAiFallbackStatusMessage: String = "",
    val showOpenAiFallbackConfirmDialog: Boolean = false,
    val apiKeySnapshot: com.example.data.ai.ApiKeySnapshot = com.example.data.ai.ApiKeySnapshot(),
    val geminiConnectionStatus: String = "",
    val isTestingGeminiConnection: Boolean = false,
    val backgroundPrep: BackgroundPrepState = BackgroundPrepState(),
    val activeDiagnosticReport: com.example.domain.diagnostics.SessionDiagnosticReport? = null,
)

data class BackgroundPrepState(
    val isPreparing: Boolean = false,
    val isMinimizedToBackground: Boolean = false,
    val startedAtEpochMs: Long = 0L,
    val elapsedMs: Long = 0L,
    val projectId: String = "",
    val projectTitle: String = "",
    val statusText: String = "",
    val readyLinesCount: Int = 0,
    val isReadyToWatch: Boolean = false,
) {
    val exceedsTwelveSeconds: Boolean
        get() = isPreparing && elapsedMs >= com.example.domain.background.BackgroundPrepService.BACKGROUND_HANDOFF_THRESHOLD_MS
}

