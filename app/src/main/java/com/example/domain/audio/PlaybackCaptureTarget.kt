package com.example.domain.audio

import com.example.data.model.VideoSourceKind

/** Ownership of one live capture timeline; no page URLs or media tokens enter artifact IDs. */
data class PlaybackCaptureTarget(
    val ownerId: String,
    val projectId: String,
    val sourceKind: VideoSourceKind,
    val sessionToken: Long,
    val seekGeneration: Long,
    val navigationGeneration: Long = 0L,
) {
    val mediaId: String
        get() = "playback:$ownerId:${sourceKind.name}:$sessionToken:$seekGeneration:$navigationGeneration:${projectId.length}:$projectId"

    fun accepts(artifact: CapturedAudioArtifact): Boolean =
        supports(sourceKind) && artifact.videoId == mediaId

    companion object {
        // PCM duration maps directly to the media timeline only at normal playback speed.
        fun supportsSpeed(speed: Float): Boolean = kotlin.math.abs(speed - 1f) < 0.01f

        fun supports(kind: VideoSourceKind): Boolean =
            kind == VideoSourceKind.YOUTUBE_COMPLIANT || kind == VideoSourceKind.WEB_STREAM
    }
}
