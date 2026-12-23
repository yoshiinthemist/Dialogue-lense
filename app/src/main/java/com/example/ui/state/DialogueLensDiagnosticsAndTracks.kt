package com.example.ui.state

import com.example.BuildConfig
import com.example.data.ai.AppCheckDiagnostics
import com.example.data.model.DialogueEvent
import com.example.data.model.DialogueType
import com.example.data.model.PlacementMode
import com.example.data.subtitle.SubtitleParser
import com.example.domain.layout.VisualStabilityDiagnosticsSnapshot
import com.example.domain.pipeline.Scout2IndependentReviewer
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

private data class CapturedWebTrackCuePayload(
    val startMs: Long = 0L,
    val endMs: Long = 2000L,
    val text: String = "",
)

private val webTrackMoshi: Moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
private val webTrackListType = Types.newParameterizedType(List::class.java, CapturedWebTrackCuePayload::class.java)
private val webTrackAdapter = webTrackMoshi.adapter<List<CapturedWebTrackCuePayload>>(webTrackListType)

internal fun parseCapturedWebTrackJson(
    rawJson: String,
    shotId: String = "shot_1",
    sourceLanguage: String = "English",
    targetLanguage: String = "English",
): List<DialogueEvent> {
    if (rawJson.length > 1_000_000) return emptyList()
    val parsed = runCatching {
        webTrackAdapter.fromJson(rawJson)
    }.getOrNull() ?: return emptyList()

    val srcNorm = Scout2IndependentReviewer.normalizeLanguageTag(sourceLanguage)
    val tgtNorm = Scout2IndependentReviewer.normalizeLanguageTag(targetLanguage)
    val maxDurationCapMs = 86_400_000L
    val events = parsed.take(2_500).mapNotNull { item ->
        val cleanedText = item.text
            .replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]"), "")
            .trim()
        if (cleanedText.isEmpty() || cleanedText.length > 1_000) return@mapNotNull null
        val startMs = item.startMs.coerceIn(0L, maxDurationCapMs)
        val endMs = item.endMs.coerceIn(startMs + 350L, minOf(maxDurationCapMs + 60_000L, startMs + 60_000L))
        val inferredType = if (
            cleanedText.startsWith("[") || cleanedText.startsWith("(") || cleanedText.contains("♪") || cleanedText.contains("♫")
        ) {
            DialogueType.SOUND_DESCRIPTION
        } else {
            DialogueType.SPOKEN
        }
        val detectedScript = Scout2IndependentReviewer.detectDominantScriptLanguage(cleanedText)
        val needsTranslation = tgtNorm.isNotBlank() && tgtNorm != "auto" && when {
            srcNorm.isNotBlank() && srcNorm != "auto" -> srcNorm != tgtNorm || (detectedScript.isNotBlank() && detectedScript != tgtNorm)
            detectedScript.isNotBlank() -> detectedScript != tgtNorm
            else -> true
        }
        DialogueEvent(
            id = SubtitleParser.newEventId(),
            startTimeMs = startMs,
            endTimeMs = endMs,
            sourceText = cleanedText,
            translatedText = if (needsTranslation) "" else cleanedText,
            speakerId = null,
            speakerConfidence = 0.45f,
            faceTrackId = null,
            faceConfidence = 0f,
            shotId = shotId,
            dialogueType = inferredType,
            placementMode = if (inferredType == DialogueType.SPOKEN) {
                PlacementMode.NEUTRAL_FALLBACK
            } else {
                PlacementMode.EDGE_DOCKED
            },
            needsTranslation = needsTranslation,
        )
    }
    return SubtitleParser.applyReadingPacingGuardrails(events)
}

internal fun formatPartialPlaybackDiagnosticsReport(
    state: DialogueLensUiState,
    liveStabilitySnapshot: VisualStabilityDiagnosticsSnapshot = state.visualStabilitySnapshot,
    appCheckSummary: String = AppCheckDiagnostics.summaryLine(),
    capturedAtEpochMs: Long = System.currentTimeMillis(),
): String {
    val proj = state.project
    val fmtTime: (Long) -> String = { ms -> SubtitleParser.formatCompactTime(ms.coerceAtLeast(0L)) }
    val fmtF: (Float) -> String = { v -> String.format(java.util.Locale.US, "%.3f", v) }
    val fmtD: (Double) -> String = { v -> String.format(java.util.Locale.US, "%.4f", v) }
    val sb = StringBuilder(2048)

    sb.appendLine("=== DialogueLens Diagnostics Snapshot ===")
    sb.appendLine(
        "app=v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) epochMs=$capturedAtEpochMs dest=${state.activeDestination.name}"
    )
    sb.appendLine(
        "source=${proj.videoSource.kind.name} vid=${proj.videoSource.youtubeVideoId.orEmpty().ifBlank { "-" }} title=\"${proj.title.take(80)}\""
    )
    if (proj.videoSource.uriString.isNotBlank()) {
        sb.appendLine("sourceUri=${proj.videoSource.uriString.take(140)}")
    }
    sb.appendLine(
        "playback pos=${fmtTime(state.currentTimeMs)}(${state.currentTimeMs}ms)/${fmtTime(proj.videoSource.durationMs)} " +
            "playing=${state.isPlaying} muted=${state.isMuted} speed=${state.playbackSpeed}x display=${state.displayMode.name}"
    )
    sb.appendLine(
        "langs src=${proj.sourceLanguage} tgt=${proj.targetLanguage} mode=${proj.translationMode.name} " +
            "events=${proj.dialogueEvents.size} speakers=${proj.speakers.size} chapters=${proj.chapters.size} beacons=${proj.healBeacons.size}"
    )

    val capStateLabel = when (val s = state.scoutCaptionState) {
        ScoutCaptionState.Idle -> "Idle"
        is ScoutCaptionState.FetchingCaptions -> "FetchingCaptions(${s.message})"
        is ScoutCaptionState.AiTranscribing -> "AiTranscribing(win=${s.completedWindows}, cues=${s.cuesSoFar}, ${s.message})"
        is ScoutCaptionState.Ready -> "Ready(src=${s.sourceLabel}, cues=${s.cueCount}, spk=${s.speakerCount})"
        is ScoutCaptionState.Error -> "Error(paused=${s.isPausedMidVideo}, quota=${s.isQuotaExhausted}, ${s.message})"
    }
    sb.appendLine(
        "ai quotaMode=${state.quotaSaverMode.name} provider=${state.translationProvider.name} " +
            "openAiEnabled=${state.openAiFallbackEnabled} openAiConfigured=${state.openAiBackendConfigured} " +
            "openAiSpent=$${fmtD(state.openAiSpentUsd)}/$${String.format(java.util.Locale.US, "%.2f", state.openAiSpendingCapUsd)} capReached=${state.openAiCapReached}"
    )
    if (state.openAiFallbackStatusMessage.isNotBlank()) {
        sb.appendLine("openAiStatus=${state.openAiFallbackStatusMessage}")
    }
    sb.appendLine("scoutState=$capStateLabel windows=${state.scoutCompletedWindows}/${state.scoutTotalWindows} failedSlices=${state.scoutFailedSliceCount}")
    sb.appendLine("scoutStatus=\"${state.scoutStatusText.take(120)}\" detail=\"${state.scoutDiagnosticDetail.take(160)}\"")
    sb.appendLine("appCheck=\"$appCheckSummary\"")

    sb.appendLine(
        "ytCc state=${state.youtubeNativeCcState.name} tracks=${state.youtubeNativeCcTrackCount ?: -1} " +
            "lang=${state.youtubeNativeCcLang.ifBlank { "-" }} enabled=${state.youtubeNativeCcTrackEnabled} probeBlocked=${state.youtubeNativeCcProbeBlocked}"
    )
    val web = state.viewerWebNav
    if (web.currentUrl.isNotBlank() || web.blockedRedirectCount > 0) {
        sb.appendLine(
            "webViewer host=${web.currentHost.ifBlank { "-" }} hasVideo=${web.hasActiveVideo} " +
                "loading=${web.isLoading} blocked=${web.blockedRedirectCount} adSuspect=${web.isAdRedirectSuspected} " +
                "url=${web.currentUrl.take(140)}"
        )
    }

    val td = state.transcriptDiagnostics
    val cov = state.coverageSummary
    sb.appendLine(
        "coverage verified=${(cov.verifiedFraction * 100f).toInt()}% furthest=${fmtTime(cov.furthestAnalyzedMs)} " +
            "continuous=${fmtTime(cov.continuousVerifiedUpToMs)} gaps=${cov.unresolvedGapCount} failedInt=${cov.failedIntervalCount} " +
            "diag=[${td.summaryLine()} req=${td.requestedWindows} done=${td.completedWindows} acc=${td.acceptedEvents} rejDup=${td.rejectedDuplicates}]"
    )

    val rel = state.releaseSnapshot
    val rd = state.readinessSnapshot
    sb.appendLine(
        "release rev=#${rel.releaseRevision} intervals=${rel.releasedIntervals.size} repaired=${rel.repairedIntervalCount} " +
            "fallback=${rel.fallbackReleaseCount} staleRej=${rel.staleCallbacksRejected} visCorr=${rel.visibleCorrectionCount} ref=\"${rel.referenceTrackSummary.take(80)}\""
    )
    sb.appendLine(
        "readiness state=${rd.state.name} relLead=${rd.contiguousReleasedLeadMs / 1000L}s verLead=${rd.contiguousVerifiedLeadMs / 1000L}s " +
            "reqLead=${rd.requiredLeadMs / 1000L}s lat=${rd.diagnostics.measuredProcessingLatencyMs}ms " +
            "rebuf=${rd.diagnostics.bufferingEpisodeCount} autoRes=${rd.diagnostics.autoResumeCount}"
    )

    val st = state.styleSettings
    sb.appendLine(
        "style visual=${st.visualStyle.name} sens=${fmtF(st.movementSensitivity)} reducedMotion=${st.reducedMotion} " +
            "tail=${st.showTail} lipSafe=${st.lipReadingSafeZone}"
    )
    sb.appendLine(
        "stability evals=${liveStabilitySnapshot.layoutEvaluations} relocs=${liveStabilitySnapshot.totalRelocations} " +
            "abaBlocked=${liveStabilitySnapshot.suppressedAbaOscillations} abaDetected=${liveStabilitySnapshot.detectedAbaOscillations} " +
            "rendered=${liveStabilitySnapshot.renderedFrameSamples} jumps=${liveStabilitySnapshot.renderedLargeJumps} " +
            "renderedOsc=${liveStabilitySnapshot.renderedOscillations} tailToggles=${liveStabilitySnapshot.tailVisibilityToggles} " +
            "dropouts=${liveStabilitySnapshot.trackingDropouts}"
    )
    if (liveStabilitySnapshot.recentRelocations.isNotEmpty()) {
        sb.appendLine("--- Recent Relocations ---")
        liveStabilitySnapshot.recentRelocations.takeLast(5).forEach { rec ->
            sb.appendLine("  @${fmtTime(rec.playbackMs)} id=${rec.eventId.take(16)} d=${fmtF(rec.displacementNorm)} ${rec.reason}")
        }
    }

    val activeAtPlayhead = proj.dialogueEvents.filter { evt ->
        state.currentTimeMs in (evt.startTimeMs - 150L)..(evt.endTimeMs + 160L)
    }
    sb.appendLine("--- Playhead Cues (${activeAtPlayhead.size} matching, ${state.placedBalloons.size} placed) ---")
    activeAtPlayhead.take(6).forEach { evt ->
        val spkLabel = proj.speakers.firstOrNull { it.id == evt.speakerId }?.displayName ?: (evt.speakerId ?: "none")
        sb.appendLine(
            "  [${fmtTime(evt.startTimeMs)}-${fmtTime(evt.endTimeMs)}] ${evt.id.take(18)} spk=$spkLabel " +
                "type=${evt.dialogueType.name} lock=${evt.lockedByUser} needTr=${evt.needsTranslation} " +
                "src=\"${evt.sourceText.take(60)}\" tr=\"${evt.translatedText.take(60)}\""
        )
    }
    state.placedBalloons.take(6).forEach { pb ->
        sb.appendLine(
            "  placed ${pb.event.id.take(18)} rect=(${fmtF(pb.rect.left)},${fmtF(pb.rect.top)},${fmtF(pb.rect.right)},${fmtF(pb.rect.bottom)}) " +
                "tail=${pb.tailTarget?.let { "${fmtF(it.x)},${fmtF(it.y)}" } ?: "none"} off=${pb.isOffScreenEdge} amb=${pb.isAmbiguousFallback}"
        )
    }

    val cap = state.playbackCaptureState
    sb.appendLine(
        "audioCapture status=${cap.status.name} msg=\"${cap.statusMessage.take(80)}\" uid=${cap.uidFilterMode.name} " +
            "slice=${cap.sliceDurationSec}s verified=${cap.verifiedSliceCount} silentDrop=${cap.discardedSilentCount} " +
            "resets=${cap.discardedDiscontinuityCount} rms=${fmtF(cap.liveRmsLevel)} peak=${fmtF(cap.livePeakLevel)}"
    )
    if (cap.recentArtifacts.isNotEmpty()) {
        sb.appendLine("--- Capture Artifacts (last ${cap.recentArtifacts.takeLast(4).size}) ---")
        cap.recentArtifacts.takeLast(4).forEach { art ->
            sb.appendLine(
                "  ${fmtTime(art.mediaStartMs)}-${fmtTime(art.mediaEndMs)} wav=${art.wavByteCount}B sha=${art.sha256Prefix} " +
                    "rms=${fmtF(art.rmsAmplitude)} enc=${art.stageMetrics.encodeMs}ms ai=${art.stageMetrics.aiInferenceMs}ms " +
                    "prov=${art.stageMetrics.providerLabel}/${art.stageMetrics.modelLabel} " +
                    "src=${art.rawJapaneseLines.take(1)} en=${art.englishCueLines.take(1)} err=${art.errorNote.orEmpty()}"
            )
        }
    }

    if (td.recentDuplicateDecisions.isNotEmpty()) {
        sb.appendLine("--- Recent Dedup Decisions ---")
        td.recentDuplicateDecisions.takeLast(6).forEach { dec ->
            sb.appendLine(
                "  acc=${dec.accepted} ${dec.reason} @${fmtTime(dec.incomingStartMs)} matched=${dec.matchedStartMs?.let(fmtTime) ?: "-"} " +
                    "spk=${dec.speakerId ?: "-"} \"${dec.incomingTextPreview.take(40)}\""
            )
        }
    }
    return sb.toString().trimEnd()
}
