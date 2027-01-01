package com.example.domain.audio

enum class CaptureUidFilterMode {
    SAME_APP_UID,
    ALL_MEDIA_USAGE,
}

enum class PlaybackCaptureStatus {
    IDLE,
    AWAITING_CONSENT,
    STARTING,
    LISTENING,
    SILENT_WARNING,
    PAUSED_OR_AD,
    REVOKED,
    UNSUPPORTED_OS,
    PERMISSION_DENIED,
    ERROR,
}

data class PlaybackClockObservation(
    val videoId: String,
    val mediaPositionMs: Long,
    val isPlaying: Boolean,
    val isMuted: Boolean,
    val isAdPlaying: Boolean,
    val playbackSpeed: Float = 1.0f,
    val observedAtWallMs: Long = System.currentTimeMillis(),
) {
    fun isFreshAt(nowWallMs: Long): Boolean =
        (nowWallMs - observedAtWallMs).coerceAtLeast(0L) <= MAX_CLOCK_AGE_MS

    companion object {
        const val MAX_CLOCK_AGE_MS = 2_500L
    }
}

data class CaptureStageMetrics(
    val captureSpanMs: Long = 0L,
    val encodeMs: Long = 0L,
    val aiInferenceMs: Long = 0L,
    val releaseGateMs: Long = 0L,
    val providerLabel: String = "",
    val modelLabel: String = "",
)

data class CapturedAudioArtifact(
    val artifactId: String,
    val videoId: String,
    val mediaStartMs: Long,
    val mediaEndMs: Long,
    val durationMs: Long,
    val sampleRateHz: Int,
    val pcmByteCount: Int,
    val wavByteCount: Int,
    val sha256Prefix: String,
    val rmsAmplitude: Float,
    val peakAmplitude: Float,
    val isSilentDiscarded: Boolean,
    val uidFilterMode: CaptureUidFilterMode,
    val capturedAtEpochMs: Long,
    val stageMetrics: CaptureStageMetrics = CaptureStageMetrics(),
    val rawJapaneseLines: List<String> = emptyList(),
    val englishCueLines: List<String> = emptyList(),
    val errorNote: String? = null,
)

data class CapturedAudioSlice(
    val artifact: CapturedAudioArtifact,
    val wavBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CapturedAudioSlice) return false
        return artifact == other.artifact && wavBytes.contentEquals(other.wavBytes)
    }

    override fun hashCode(): Int {
        var result = artifact.hashCode()
        result = 31 * result + wavBytes.contentHashCode()
        return result
    }
}

data class PlaybackCaptureState(
    val status: PlaybackCaptureStatus = PlaybackCaptureStatus.IDLE,
    val uidFilterMode: CaptureUidFilterMode = CaptureUidFilterMode.ALL_MEDIA_USAGE,
    val sliceDurationSec: Int = 6,
    val activeVideoId: String = "",
    val currentBufferFillMs: Long = 0L,
    val liveRmsLevel: Float = 0f,
    val livePeakLevel: Float = 0f,
    val verifiedSliceCount: Int = 0,
    val discardedSilentCount: Int = 0,
    val discardedDiscontinuityCount: Int = 0,
    val statusMessage: String = "Audio capture idle",
    val latestArtifact: CapturedAudioArtifact? = null,
    val recentArtifacts: List<CapturedAudioArtifact> = emptyList(),
    val isTranscribingSlice: Boolean = false,
    val latestErrorNote: String? = null,
) {
    val isCaptureActive: Boolean
        get() = status == PlaybackCaptureStatus.STARTING ||
            status == PlaybackCaptureStatus.LISTENING ||
            status == PlaybackCaptureStatus.SILENT_WARNING ||
            status == PlaybackCaptureStatus.PAUSED_OR_AD
}
