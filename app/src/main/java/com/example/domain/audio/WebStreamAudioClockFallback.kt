package com.example.domain.audio

/**
 * Synthesizes a monotonic, fresh [PlaybackClockObservation] for embedded cross-origin
 * `WEB_STREAM` players when real non-silent PCM audio is actively flowing through
 * `AudioPlaybackCapture` while the parent WebView's JS hook cannot inspect `<video>` state
 * inside a cross-origin `<iframe>`.
 *
 * Rules:
 * - Never activates for non-WEB_STREAM targets (e.g., YouTube or local files).
 * - Never activates when the player is muted, in an ad break, non-1x speed, or explicitly paused.
 * - Immediately yields back to the real player clock whenever the player reports fresh `isPlaying = true`.
 * - Stops synthesizing if live audio goes quiet for more than [AUDIO_HOLD_MS] so pausing inside a
 *   cross-origin iframe flushes cleanly instead of recording silence.
 */
class WebStreamAudioClockFallback(
    private val audioHoldMs: Long = AUDIO_HOLD_MS,
) {
    private var anchorVideoId: String = ""
    private var anchorWallMs: Long = 0L
    private var anchorMediaPosMs: Long = 0L
    private var lastAudibleWallMs: Long = -1L

    var isFallbackActive: Boolean = false
        private set

    fun reset() {
        anchorVideoId = ""
        anchorWallMs = 0L
        anchorMediaPosMs = 0L
        lastAudibleWallMs = -1L
        isFallbackActive = false
    }

    fun resolveEffectiveClock(
        observedClock: PlaybackClockObservation,
        rms: Float,
        peak: Float,
        nowWallMs: Long,
        explicitUserPause: Boolean = false,
    ): PlaybackClockObservation {
        val videoId = observedClock.videoId
        if (videoId.isBlank()) {
            reset()
            return observedClock
        }
        if (anchorVideoId.isNotEmpty() && anchorVideoId != videoId) {
            reset()
        }

        val isFresh = observedClock.isFreshAt(nowWallMs)
        val supportedSpeed = PlaybackCaptureTarget.supportsSpeed(observedClock.playbackSpeed)

        // Real observed playback clock always wins and keeps our anchor aligned.
        if (isFresh && observedClock.isPlaying && supportedSpeed && !observedClock.isAdPlaying) {
            anchorVideoId = videoId
            anchorWallMs = nowWallMs
            anchorMediaPosMs = observedClock.mediaPositionMs.coerceAtLeast(0L)
            isFallbackActive = false
            return observedClock
        }

        val isWebStream = videoId.contains(":WEB_STREAM:")
        if (!isWebStream || explicitUserPause || observedClock.isMuted || observedClock.isAdPlaying || !supportedSpeed) {
            isFallbackActive = false
            return observedClock
        }

        val isAudibleNow = rms >= CaptureSliceAssembler.DEFAULT_SILENCE_RMS_THRESHOLD ||
            peak >= CaptureSliceAssembler.DEFAULT_SILENCE_PEAK_THRESHOLD
        if (isAudibleNow) {
            lastAudibleWallMs = nowWallMs
        }

        val hasRecentAudio = lastAudibleWallMs >= 0L && (nowWallMs - lastAudibleWallMs) <= audioHoldMs
        if (!hasRecentAudio) {
            isFallbackActive = false
            return observedClock
        }

        if (anchorVideoId != videoId || !isFallbackActive) {
            anchorVideoId = videoId
            anchorWallMs = nowWallMs
            anchorMediaPosMs = maxOf(anchorMediaPosMs, observedClock.mediaPositionMs.coerceAtLeast(0L))
        }
        val elapsedMs = (nowWallMs - anchorWallMs).coerceAtLeast(0L)
        val syntheticPosMs = anchorMediaPosMs + elapsedMs
        isFallbackActive = true
        return observedClock.copy(
            mediaPositionMs = syntheticPosMs,
            isPlaying = true,
            observedAtWallMs = nowWallMs,
        )
    }

    companion object {
        const val AUDIO_HOLD_MS = 2_200L
    }
}
