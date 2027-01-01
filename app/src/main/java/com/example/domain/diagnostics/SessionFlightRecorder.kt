package com.example.domain.diagnostics

import android.os.Build
import com.example.BuildConfig
import com.example.data.model.CaptionDisplayMode
import com.example.data.model.VideoSourceKind
import com.example.data.subtitle.SubtitleParser
import com.example.domain.audio.PlaybackCaptureStatus
import com.example.ui.state.DialogueLensUiState
import com.example.ui.state.ScoutCaptionState
import java.util.Locale

enum class FlightCategory {
    SESSION,
    USER_TAP,
    VIDEO_PLAYER,
    WEBVIEW,
    SCOUT,
    AUDIO_CAPTURE,
    AI_TRANSLATION,
    BALLOONS,
    ERROR,
}

enum class FindingSeverity {
    OK,
    WARN,
    FAIL,
}

data class DiagnosticFinding(
    val severity: FindingSeverity,
    val area: String,
    val summary: String,
)

data class FlightLogEntry(
    val elapsedMs: Long,
    val mediaTimeMs: Long,
    val category: FlightCategory,
    val action: String,
    val detail: String = "",
)

data class SessionDiagnosticReport(
    val generatedAtEpochMs: Long,
    val sessionDurationMs: Long,
    val findings: List<DiagnosticFinding>,
    val fullReportText: String,
    val eventCount: Int,
)

/**
 * Always-on per-session flight recorder that continuously tracks every user press, player/WebView
 * state transition, Scout activity, live AudioPlaybackCapture RMS/slice telemetry, AI provider
 * call/error, and balloon overlay visibility.
 *
 * Designed so pressing the Stop button halts everything cleanly and generates a single self-contained
 * diagnostic report containing everything needed to pinpoint and fix any real-device issue.
 */
class SessionFlightRecorder(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val lock = Any()
    private val entries = ArrayDeque<FlightLogEntry>(maxEntries)
    private var sessionStartWallMs: Long = System.currentTimeMillis()
    private var sessionSourceKind: VideoSourceKind = VideoSourceKind.DEMO_SCENARIO
    private var sessionTitle: String = ""
    private var sessionUri: String = ""

    // Rolling high-signal counters
    private var userTapCount = 0
    private var sawViewerPlaying = false
    private var maxViewerPosMs = 0L
    private var sawActiveVideoDom = false
    private var webDiagnosticsSeen = LinkedHashSet<String>()
    private var scoutDiagnosticsSeen = LinkedHashSet<String>()
    private var sniffedStreamsCount = 0
    private var textTrackEventsCount = 0

    private var scoutPlayingSeen = false
    private var maxScoutPosMs = 0L
    private var scoutAudioSlicesReceived = 0
    private var scoutAudioBytesTotal = 0L

    private var captureConsentOpened = false
    private var captureStarted = false
    private var captureDeniedReason: String? = null
    private var maxCaptureRms = 0f
    private var maxCapturePeak = 0f
    private var audibleFrameCount = 0
    private var silentFrameCount = 0
    private var fallbackClockActivations = 0
    private var slicesEmitted = 0
    private var silentSlicesDropped = 0
    private var discontinuityDrops = 0

    private var aiCallsStarted = 0
    private var aiCallsSucceeded = 0
    private var aiCallsFailed = 0
    private var lastAiProvider = ""
    private var lastAiModel = ""
    private var lastAiError: String? = null
    private var lastAiLatencyMs = 0L
    private var totalCuesExtracted = 0
    private var verifiedSilenceSlices = 0

    private var liveQueueEnqueuedCount = 0
    private var maxPlacedBalloonsSeen = 0
    private var lastPlaybackLogWallMs = 0L
    private var lastAudioLevelLogWallMs = 0L
    private var lastCaptureStatusLogged: PlaybackCaptureStatus? = null

    fun startNewSession(
        sourceKind: VideoSourceKind,
        title: String,
        uriString: String,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            entries.clear()
            sessionStartWallMs = nowWallMs
            sessionSourceKind = sourceKind
            sessionTitle = title.take(100)
            sessionUri = redactSecrets(uriString).take(180)

            userTapCount = 0
            sawViewerPlaying = false
            maxViewerPosMs = 0L
            sawActiveVideoDom = false
            webDiagnosticsSeen.clear()
            scoutDiagnosticsSeen.clear()
            sniffedStreamsCount = 0
            textTrackEventsCount = 0

            scoutPlayingSeen = false
            maxScoutPosMs = 0L
            scoutAudioSlicesReceived = 0
            scoutAudioBytesTotal = 0L

            captureConsentOpened = false
            captureStarted = false
            captureDeniedReason = null
            maxCaptureRms = 0f
            maxCapturePeak = 0f
            audibleFrameCount = 0
            silentFrameCount = 0
            fallbackClockActivations = 0
            slicesEmitted = 0
            silentSlicesDropped = 0
            discontinuityDrops = 0

            aiCallsStarted = 0
            aiCallsSucceeded = 0
            aiCallsFailed = 0
            lastAiProvider = ""
            lastAiModel = ""
            lastAiError = null
            lastAiLatencyMs = 0L
            totalCuesExtracted = 0
            verifiedSilenceSlices = 0

            liveQueueEnqueuedCount = 0
            maxPlacedBalloonsSeen = 0
            lastPlaybackLogWallMs = 0L
            lastAudioLevelLogWallMs = 0L
            lastCaptureStatusLogged = null

            appendLocked(
                nowWallMs = nowWallMs,
                mediaTimeMs = 0L,
                category = FlightCategory.SESSION,
                action = "session_started",
                detail = "kind=${sourceKind.name} title=\"$sessionTitle\" uri=$sessionUri",
            )
        }
    }

    fun recordUserTap(
        action: String,
        detail: String = "",
        mediaTimeMs: Long = 0L,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            userTapCount += 1
            if (action == "capture_consent_opened") captureConsentOpened = true
            appendLocked(nowWallMs, mediaTimeMs, FlightCategory.USER_TAP, action, detail)
        }
    }

    fun recordEvent(
        category: FlightCategory,
        action: String,
        detail: String = "",
        mediaTimeMs: Long = 0L,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            when (category) {
                FlightCategory.ERROR -> {
                    if (action.contains("ai", ignoreCase = true)) {
                        lastAiError = redactSecrets(detail).take(160)
                    }
                }
                else -> Unit
            }
            appendLocked(nowWallMs, mediaTimeMs, category, action, detail)
        }
    }

    fun recordViewerPlaybackSample(
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        sourceTag: String,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            val wasPlaying = sawViewerPlaying
            if (isPlaying) sawViewerPlaying = true
            if (positionMs > maxViewerPosMs) maxViewerPosMs = positionMs
            // Log first play transition immediately, then periodic heartbeat every 5s.
            val shouldLog = (!wasPlaying && isPlaying) ||
                (nowWallMs - lastPlaybackLogWallMs >= 5_000L)
            if (shouldLog) {
                lastPlaybackLogWallMs = nowWallMs
                appendLocked(
                    nowWallMs = nowWallMs,
                    mediaTimeMs = positionMs,
                    category = FlightCategory.VIDEO_PLAYER,
                    action = "${sourceTag}_clock",
                    detail = "playing=$isPlaying pos=${positionMs}ms dur=${durationMs}ms",
                )
            }
        }
    }

    fun recordWebViewNav(
        host: String,
        url: String,
        hasActiveVideo: Boolean,
        blockedRedirects: Int,
        mediaTimeMs: Long,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            if (hasActiveVideo) sawActiveVideoDom = true
            appendLocked(
                nowWallMs = nowWallMs,
                mediaTimeMs = mediaTimeMs,
                category = FlightCategory.WEBVIEW,
                action = "nav_state",
                detail = "host=$host hasVideo=$hasActiveVideo blocked=$blockedRedirects url=${redactSecrets(url).take(120)}",
            )
        }
    }

    fun recordWebPlaybackDiagnostic(
        isScout: Boolean,
        code: String,
        mediaTimeMs: Long,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        if (code.isBlank()) return
        synchronized(lock) {
            val bucket = if (isScout) scoutDiagnosticsSeen else webDiagnosticsSeen
            val isNew = bucket.add(code)
            if (isNew || code.startsWith("scout_audio_")) {
                appendLocked(
                    nowWallMs = nowWallMs,
                    mediaTimeMs = mediaTimeMs,
                    category = if (isScout) FlightCategory.SCOUT else FlightCategory.WEBVIEW,
                    action = if (isScout) "scout_diagnostic" else "viewer_diagnostic",
                    detail = "code=$code",
                )
            }
        }
    }

    fun recordScoutProgress(
        positionMs: Long,
        isPlaying: Boolean,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            val firstPlay = !scoutPlayingSeen && isPlaying
            if (isPlaying) scoutPlayingSeen = true
            if (positionMs > maxScoutPosMs) maxScoutPosMs = positionMs
            if (firstPlay) {
                appendLocked(
                    nowWallMs = nowWallMs,
                    mediaTimeMs = positionMs,
                    category = FlightCategory.SCOUT,
                    action = "scout_playing_observed",
                    detail = "scoutPos=${positionMs}ms",
                )
            }
        }
    }

    fun recordScoutAudioSlice(
        startMs: Long,
        byteCount: Int,
        mimeType: String,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            scoutAudioSlicesReceived += 1
            scoutAudioBytesTotal += byteCount.coerceAtLeast(0).toLong()
            appendLocked(
                nowWallMs = nowWallMs,
                mediaTimeMs = startMs,
                category = FlightCategory.SCOUT,
                action = "scout_audio_slice",
                detail = "bytes=$byteCount mime=$mimeType count=$scoutAudioSlicesReceived",
            )
        }
    }

    fun recordSniffedMediaStream(url: String, mime: String, mediaTimeMs: Long) {
        synchronized(lock) {
            sniffedStreamsCount += 1
            appendLocked(
                nowWallMs = System.currentTimeMillis(),
                mediaTimeMs = mediaTimeMs,
                category = FlightCategory.WEBVIEW,
                action = "sniffed_media_stream",
                detail = "mime=$mime count=$sniffedStreamsCount url=${redactSecrets(url).take(100)}",
            )
        }
    }

    fun recordTextTrackCapture(cueCount: Int, mediaTimeMs: Long) {
        synchronized(lock) {
            textTrackEventsCount += cueCount.coerceAtLeast(0)
            appendLocked(
                nowWallMs = System.currentTimeMillis(),
                mediaTimeMs = mediaTimeMs,
                category = FlightCategory.WEBVIEW,
                action = "text_track_captured",
                detail = "cues=$cueCount total=$textTrackEventsCount",
            )
        }
    }

    fun recordCaptureTelemetry(
        status: PlaybackCaptureStatus,
        statusMessage: String,
        rms: Float,
        peak: Float,
        verifiedSlices: Int,
        silentDrops: Int,
        discontinuities: Int,
        mediaTimeMs: Long,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            if (status == PlaybackCaptureStatus.STARTING || status == PlaybackCaptureStatus.LISTENING) {
                captureStarted = true
            }
            if (status == PlaybackCaptureStatus.PERMISSION_DENIED) {
                captureDeniedReason = statusMessage.take(140)
            }
            if (rms > maxCaptureRms) maxCaptureRms = rms
            if (peak > maxCapturePeak) maxCapturePeak = peak
            if (status == PlaybackCaptureStatus.LISTENING || status == PlaybackCaptureStatus.SILENT_WARNING) {
                if (rms >= 0.0025f || peak >= 0.012f) {
                    audibleFrameCount += 1
                } else {
                    silentFrameCount += 1
                }
            }
            if (statusMessage.contains("embedded stream audio", ignoreCase = true)) {
                fallbackClockActivations += 1
            }
            val sliceDelta = verifiedSlices > slicesEmitted
            val silentDelta = silentDrops > silentSlicesDropped
            val discDelta = discontinuities > discontinuityDrops
            slicesEmitted = maxOf(slicesEmitted, verifiedSlices)
            silentSlicesDropped = maxOf(silentSlicesDropped, silentDrops)
            discontinuityDrops = maxOf(discontinuityDrops, discontinuities)

            val statusChanged = status != lastCaptureStatusLogged
            val periodic = status != PlaybackCaptureStatus.IDLE && (nowWallMs - lastAudioLevelLogWallMs >= 4_000L)
            if (statusChanged || sliceDelta || silentDelta || discDelta || periodic) {
                lastCaptureStatusLogged = status
                lastAudioLevelLogWallMs = nowWallMs
                appendLocked(
                    nowWallMs = nowWallMs,
                    mediaTimeMs = mediaTimeMs,
                    category = FlightCategory.AUDIO_CAPTURE,
                    action = when {
                        sliceDelta -> "wav_slice_emitted"
                        silentDelta -> "silent_slice_dropped"
                        discDelta -> "discontinuity_reset"
                        statusChanged -> "status_${status.name.lowercase()}"
                        else -> "audio_level_sample"
                    },
                    detail = "status=${status.name} rms=${fmtF(rms)} peak=${fmtF(peak)} " +
                        "slices=$verifiedSlices silentDrops=$silentDrops resets=$discontinuities msg=\"${statusMessage.take(90)}\"",
                )
            }
        }
    }

    fun recordAiAttemptStart(
        sliceStartMs: Long,
        sliceEndMs: Long,
        wavBytes: Int,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            aiCallsStarted += 1
            appendLocked(
                nowWallMs = nowWallMs,
                mediaTimeMs = sliceStartMs,
                category = FlightCategory.AI_TRANSLATION,
                action = "ai_transcribe_start",
                detail = "slice=${sliceStartMs}..${sliceEndMs}ms wav=${wavBytes}B call=#$aiCallsStarted",
            )
        }
    }

    fun recordAiAttemptOutcome(
        sliceStartMs: Long,
        provider: String,
        model: String,
        latencyMs: Long,
        cueCount: Int,
        verifiedSilence: Boolean,
        errorMessage: String? = null,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            lastAiProvider = provider
            lastAiModel = model
            lastAiLatencyMs = latencyMs
            if (!errorMessage.isNullOrBlank()) {
                aiCallsFailed += 1
                lastAiError = redactSecrets(errorMessage).take(160)
                appendLocked(
                    nowWallMs = nowWallMs,
                    mediaTimeMs = sliceStartMs,
                    category = FlightCategory.ERROR,
                    action = "ai_transcribe_failed",
                    detail = "prov=$provider model=$model ms=$latencyMs err=\"${lastAiError.orEmpty()}\"",
                )
            } else {
                aiCallsSucceeded += 1
                if (verifiedSilence) verifiedSilenceSlices += 1
                totalCuesExtracted += cueCount
                appendLocked(
                    nowWallMs = nowWallMs,
                    mediaTimeMs = sliceStartMs,
                    category = FlightCategory.AI_TRANSLATION,
                    action = if (verifiedSilence) "ai_verified_silence" else "ai_transcribe_success",
                    detail = "prov=$provider model=$model ms=$latencyMs cues=$cueCount totalCues=$totalCuesExtracted",
                )
            }
        }
    }

    fun recordLiveBalloonsEnqueued(
        cueCount: Int,
        firstPreview: String,
        mediaTimeMs: Long,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            liveQueueEnqueuedCount += cueCount
            appendLocked(
                nowWallMs = nowWallMs,
                mediaTimeMs = mediaTimeMs,
                category = FlightCategory.BALLOONS,
                action = "live_queue_enqueued",
                detail = "added=$cueCount totalEnqueued=$liveQueueEnqueuedCount preview=\"${redactSecrets(firstPreview).take(60)}\"",
            )
        }
    }

    fun recordPlacedBalloonsObserved(
        placedCount: Int,
        mediaTimeMs: Long,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            val prevMax = maxPlacedBalloonsSeen
            if (placedCount > maxPlacedBalloonsSeen) maxPlacedBalloonsSeen = placedCount
            if (prevMax == 0 && placedCount > 0) {
                appendLocked(
                    nowWallMs = nowWallMs,
                    mediaTimeMs = mediaTimeMs,
                    category = FlightCategory.BALLOONS,
                    action = "first_balloons_rendered",
                    detail = "placedCount=$placedCount",
                )
            }
        }
    }

    fun snapshotEntries(): List<FlightLogEntry> = synchronized(lock) { entries.toList() }

    /**
     * Evaluates all recorded signals against [state] and builds an actionable, human- and AI-readable
     * diagnostic report suitable for immediate copying/sharing when the user hits Stop.
     */
    fun buildStopReport(
        state: DialogueLensUiState,
        existingSnapshotText: String,
        nowWallMs: Long = System.currentTimeMillis(),
    ): SessionDiagnosticReport = synchronized(lock) {
        val durationMs = (nowWallMs - sessionStartWallMs).coerceAtLeast(0L)
        val findings = analyzeFindingsLocked(state)

        val sb = StringBuilder(4096)
        sb.appendLine("=== DIALOGUELENS STOP & DIAGNOSE REPORT ===")
        sb.appendLine(
            "app=v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) " +
                "androidSdk=${Build.VERSION.SDK_INT} device=\"${Build.MANUFACTURER} ${Build.MODEL}\" " +
                "sessionDur=${SubtitleParser.formatCompactTime(durationMs)}(${durationMs}ms)"
        )
        sb.appendLine(
            "source=${state.project.videoSource.kind.name} title=\"${state.project.title.take(80)}\" " +
                "uri=${redactSecrets(state.project.videoSource.uriString).take(160)}"
        )
        sb.appendLine()
        sb.appendLine("--- AUTOMATED FINDINGS (What Worked / What Didn't) ---")
        findings.forEach { f ->
            val badge = when (f.severity) {
                FindingSeverity.OK -> "[OK]"
                FindingSeverity.WARN -> "[WARN]"
                FindingSeverity.FAIL -> "[FAIL]"
            }
            sb.appendLine("$badge ${f.area}: ${f.summary}")
        }
        sb.appendLine()
        sb.appendLine("--- SUBSYSTEM COUNTERS ---")
        val keys = state.apiKeySnapshot
        sb.appendLine(
            "keys gemini=${keys.hasGeminiKey}(${keys.geminiKeyMask.ifBlank { "none" }}) " +
                "openAi=${keys.hasOpenAiKey}(${keys.openAiKeyMask.ifBlank { "none" }}) " +
                "primary=${keys.primaryProvider.name} quotaMode=${state.quotaSaverMode.name}"
        )
        sb.appendLine(
            "player sawPlaying=$sawViewerPlaying maxPos=${SubtitleParser.formatCompactTime(maxViewerPosMs)} " +
                "hasVideoDom=$sawActiveVideoDom muted=${state.isMuted} speed=${state.playbackSpeed}x " +
                "displayMode=${state.displayMode.name} userTaps=$userTapCount"
        )
        sb.appendLine(
            "webview sniffedStreams=$sniffedStreamsCount textTrackCues=$textTrackEventsCount " +
                "viewerDiag=${webDiagnosticsSeen.ifEmpty { setOf("none") }.joinToString(",")}"
        )
        sb.appendLine(
            "scout dualEnabled=${state.dualInstanceEnabled} scoutPlaying=$scoutPlayingSeen " +
                "scoutMaxPos=${SubtitleParser.formatCompactTime(maxScoutPosMs)} " +
                "scoutAudioSlices=$scoutAudioSlicesReceived(${scoutAudioBytesTotal}B) " +
                "scoutDiag=${scoutDiagnosticsSeen.ifEmpty { setOf("none") }.joinToString(",")}"
        )
        val cap = state.playbackCaptureState
        sb.appendLine(
            "liveAudioCapture consentOpened=$captureConsentOpened started=$captureStarted " +
                "uidMode=${cap.uidFilterMode.name} sliceSec=${cap.sliceDurationSec}s " +
                "maxRms=${fmtF(maxCaptureRms)} maxPeak=${fmtF(maxCapturePeak)} " +
                "audibleFrames=$audibleFrameCount silentFrames=$silentFrameCount " +
                "fallbackClockHits=$fallbackClockActivations slicesEmitted=$slicesEmitted " +
                "silentDrops=$silentSlicesDropped resets=$discontinuityDrops " +
                "denied=${captureDeniedReason ?: "no"}"
        )
        sb.appendLine(
            "aiCalls started=$aiCallsStarted ok=$aiCallsSucceeded fail=$aiCallsFailed " +
                "cuesExtracted=$totalCuesExtracted verifiedSilence=$verifiedSilenceSlices " +
                "lastProv=${lastAiProvider.ifBlank { "-" }}/${lastAiModel.ifBlank { "-" }} " +
                "lastLat=${lastAiLatencyMs}ms lastErr=${lastAiError ?: "none"}"
        )
        sb.appendLine(
            "balloons projectEvents=${state.project.dialogueEvents.size} " +
                "liveQueueEnqueued=$liveQueueEnqueuedCount maxPlacedSeen=$maxPlacedBalloonsSeen " +
                "currentPlaced=${state.placedBalloons.size} speakers=${state.project.speakers.size}"
        )
        sb.appendLine()
        sb.appendLine("--- CHRONOLOGICAL EVENT TIMELINE (${entries.size} events, newest last) ---")
        entries.takeLast(120).forEach { e ->
            sb.appendLine(
                "+${formatElapsed(e.elapsedMs)} @${SubtitleParser.formatCompactTime(e.mediaTimeMs)} " +
                    "[${e.category.name}] ${e.action}" +
                    if (e.detail.isNotBlank()) " ${e.detail}" else ""
            )
        }
        sb.appendLine()
        sb.appendLine(redactSecrets(existingSnapshotText))

        SessionDiagnosticReport(
            generatedAtEpochMs = nowWallMs,
            sessionDurationMs = durationMs,
            findings = findings,
            fullReportText = sb.toString().trimEnd(),
            eventCount = entries.size,
        )
    }

    private fun analyzeFindingsLocked(state: DialogueLensUiState): List<DiagnosticFinding> {
        val out = mutableListOf<DiagnosticFinding>()
        val keys = state.apiKeySnapshot
        val hasAnyKey = keys.hasGeminiKey || keys.hasOpenAiKey

        // 1. AI Keys
        if (!hasAnyKey && state.quotaSaverMode != com.example.data.model.QuotaSaverMode.ZERO_CLOUD) {
            out += DiagnosticFinding(
                severity = FindingSeverity.FAIL,
                area = "AI Keys",
                summary = "No Gemini or OpenAI API key is saved. Live audio cannot be translated until a key is added in AI Keys.",
            )
        } else {
            out += DiagnosticFinding(
                severity = FindingSeverity.OK,
                area = "AI Keys",
                summary = "Configured (Gemini=${keys.hasGeminiKey}, OpenAI=${keys.hasOpenAiKey}, mode=${keys.primaryProvider.name}).",
            )
        }

        // 2. Video Playback & DOM visibility
        if (sawViewerPlaying) {
            out += DiagnosticFinding(
                severity = FindingSeverity.OK,
                area = "Video Playback",
                summary = "Playback detected (reached ${SubtitleParser.formatCompactTime(maxViewerPosMs)}, hasVideoDom=$sawActiveVideoDom).",
            )
        } else if (state.project.videoSource.kind == VideoSourceKind.WEB_STREAM) {
            val diagHint = if ("embedded_player" in webDiagnosticsSeen) {
                "embedded cross-origin iframe player detected"
            } else {
                "no same-origin <video> playback ticks reported"
            }
            out += DiagnosticFinding(
                severity = FindingSeverity.WARN,
                area = "Video Playback",
                summary = "Parent WebView did not observe direct <video> playback ($diagHint); live capture relies on active-audio fallback.",
            )
        }

        // 3. Scout Audio
        if (state.project.videoSource.kind == VideoSourceKind.WEB_STREAM) {
            when {
                scoutAudioSlicesReceived > 0 -> out += DiagnosticFinding(
                    severity = FindingSeverity.OK,
                    area = "Scout Audio",
                    summary = "Scout captured $scoutAudioSlicesReceived audio slice(s) (${scoutAudioBytesTotal / 1024}KB).",
                )
                scoutDiagnosticsSeen.any { it.contains("cors") || it.contains("silent") || it.contains("blocked") } -> out += DiagnosticFinding(
                    severity = FindingSeverity.WARN,
                    area = "Scout Audio",
                    summary = "Scout WebView audio capture blocked by page CORS/taint (${scoutDiagnosticsSeen.joinToString(",")}). Use Viewer 'Capture Audio' instead.",
                )
                !state.dualInstanceEnabled -> out += DiagnosticFinding(
                    severity = FindingSeverity.WARN,
                    area = "Scout",
                    summary = "Dual-instance Scout lookahead is OFF.",
                )
                else -> out += DiagnosticFinding(
                    severity = FindingSeverity.WARN,
                    area = "Scout Audio",
                    summary = "Scout emitted 0 audio slices (playing=$scoutPlayingSeen, diag=${scoutDiagnosticsSeen.ifEmpty { setOf("none") }.joinToString(",")}). Scout is muted on speakers by design; use Viewer 'Capture Audio' for live streams.",
                )
            }
        }

        // 4. Live AudioPlaybackCapture
        val cap = state.playbackCaptureState
        when {
            captureDeniedReason != null -> out += DiagnosticFinding(
                severity = FindingSeverity.FAIL,
                area = "Live Audio Capture",
                summary = "Permission / MediaProjection consent denied: $captureDeniedReason",
            )
            !captureStarted -> out += DiagnosticFinding(
                severity = FindingSeverity.WARN,
                area = "Live Audio Capture",
                summary = "Live 'Capture Audio' was never started in this session (consentOpened=$captureConsentOpened).",
            )
            maxCaptureRms < 0.0025f && maxCapturePeak < 0.012f -> out += DiagnosticFinding(
                severity = FindingSeverity.FAIL,
                area = "Live Audio Capture",
                summary = "Capture ran (${cap.uidFilterMode.name}) but received ONLY SILENCE (maxRms=${fmtF(maxCaptureRms)}, silentDrops=$silentSlicesDropped). Check phone volume/player mute or DRM-protected audio.",
            )
            slicesEmitted == 0 -> out += DiagnosticFinding(
                severity = FindingSeverity.WARN,
                area = "Live Audio Capture",
                summary = "Audible audio detected (maxRms=${fmtF(maxCaptureRms)}), but 0 slices completed before Stop (resets=$discontinuityDrops, slice=${cap.sliceDurationSec}s).",
            )
            else -> out += DiagnosticFinding(
                severity = FindingSeverity.OK,
                area = "Live Audio Capture",
                summary = "Captured $slicesEmitted WAV slice(s) (maxRms=${fmtF(maxCaptureRms)}, fallbackClockHits=$fallbackClockActivations).",
            )
        }

        // 5. AI Transcription & Translation
        when {
            aiCallsFailed > 0 && aiCallsSucceeded == 0 -> out += DiagnosticFinding(
                severity = FindingSeverity.FAIL,
                area = "AI Translation",
                summary = "All $aiCallsFailed AI call(s) failed ($lastAiProvider/$lastAiModel): ${lastAiError ?: "unknown error"}",
            )
            aiCallsStarted == 0 -> out += DiagnosticFinding(
                severity = FindingSeverity.WARN,
                area = "AI Translation",
                summary = "No AI audio transcription calls were triggered yet.",
            )
            totalCuesExtracted == 0 && verifiedSilenceSlices > 0 -> out += DiagnosticFinding(
                severity = FindingSeverity.WARN,
                area = "AI Translation",
                summary = "$aiCallsSucceeded AI call(s) succeeded ($lastAiProvider), but all $verifiedSilenceSlices slice(s) returned non-speech/silence.",
            )
            else -> out += DiagnosticFinding(
                severity = FindingSeverity.OK,
                area = "AI Translation",
                summary = "$aiCallsSucceeded/$aiCallsStarted call(s) succeeded ($lastAiProvider/$lastAiModel, ${lastAiLatencyMs}ms) → $totalCuesExtracted dialogue line(s).",
            )
        }

        // 6. Visible Speech Bubbles
        when {
            state.displayMode == CaptionDisplayMode.OFF -> out += DiagnosticFinding(
                severity = FindingSeverity.FAIL,
                area = "Bubble Visibility",
                summary = "Caption display mode is set to OFF — speech bubbles are hidden!",
            )
            maxPlacedBalloonsSeen > 0 -> out += DiagnosticFinding(
                severity = FindingSeverity.OK,
                area = "Bubble Visibility",
                summary = "Speech bubbles rendered on screen (peak=$maxPlacedBalloonsSeen simultaneous, totalEvents=${state.project.dialogueEvents.size}).",
            )
            totalCuesExtracted > 0 || state.project.dialogueEvents.isNotEmpty() -> out += DiagnosticFinding(
                severity = FindingSeverity.FAIL,
                area = "Bubble Visibility",
                summary = "Project has ${state.project.dialogueEvents.size} event(s) (liveEnqueued=$liveQueueEnqueuedCount) yet 0 balloons rendered on screen!",
            )
            else -> out += DiagnosticFinding(
                severity = FindingSeverity.WARN,
                area = "Bubble Visibility",
                summary = "0 speech bubbles rendered because 0 dialogue events arrived during the session.",
            )
        }

        return out
    }

    private fun appendLocked(
        nowWallMs: Long,
        mediaTimeMs: Long,
        category: FlightCategory,
        action: String,
        detail: String,
    ) {
        val elapsed = (nowWallMs - sessionStartWallMs).coerceAtLeast(0L)
        while (entries.size >= maxEntries) {
            entries.removeFirst()
        }
        entries.addLast(
            FlightLogEntry(
                elapsedMs = elapsed,
                mediaTimeMs = mediaTimeMs.coerceAtLeast(0L),
                category = category,
                action = action,
                detail = redactSecrets(detail).take(220),
            ),
        )
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 250

        private val SECRET_PATTERNS = listOf(
            Regex("""AIza[0-9A-Za-z\-_]{16,}"""),
            Regex("""sk-(?:proj-)?[0-9A-Za-z\-_]{16,}"""),
            Regex("""(?i)(api[_-]?key|token|authorization)\s*[:=]\s*[^\s&,"']+"""),
        )

        internal fun redactSecrets(input: String): String {
            var out = input
            for (regex in SECRET_PATTERNS) {
                out = regex.replace(out, "[REDACTED]")
            }
            return out
        }

        private fun fmtF(v: Float): String = String.format(Locale.US, "%.4f", v)

        private fun formatElapsed(ms: Long): String {
            val totalSec = ms / 1000L
            val mins = totalSec / 60L
            val secs = totalSec % 60L
            val tenths = (ms % 1000L) / 100L
            return String.format(Locale.US, "%02d:%02d.%d", mins, secs, tenths)
        }
    }
}
