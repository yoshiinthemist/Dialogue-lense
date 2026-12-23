package com.example

import com.example.data.model.VideoSourceKind
import com.example.domain.audio.CaptureSliceAssembler
import com.example.domain.audio.CaptureUidFilterMode
import com.example.domain.audio.CapturedAudioArtifact
import com.example.domain.audio.PlaybackCaptureTarget
import com.example.domain.audio.PlaybackClockObservation
import com.example.domain.audio.SliceAssemblyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackCaptureTargetTest {
    private fun target(kind: VideoSourceKind = VideoSourceKind.WEB_STREAM) = PlaybackCaptureTarget(
        ownerId = "view-model-a",
        projectId = "project-a",
        sourceKind = kind,
        sessionToken = 1L,
        seekGeneration = 0L,
    )

    private fun artifact(mediaId: String) = CapturedAudioArtifact(
        artifactId = "synthetic-pcm",
        videoId = mediaId,
        mediaStartMs = 0L,
        mediaEndMs = 10_000L,
        durationMs = 10_000L,
        sampleRateHz = 16_000,
        pcmByteCount = 320_000,
        wavByteCount = 320_044,
        sha256Prefix = "test-fixture",
        rmsAmplitude = 0.1f,
        peakAmplitude = 0.1f,
        isSilentDiscarded = false,
        uidFilterMode = CaptureUidFilterMode.SAME_APP_UID,
        capturedAtEpochMs = 1_000L,
    )

    @Test
    fun webAndYouTubeUseExactSessionAndTimelineOwnership() {
        for (kind in listOf(VideoSourceKind.WEB_STREAM, VideoSourceKind.YOUTUBE_COMPLIANT)) {
            val current = target(kind)
            val captured = artifact(current.mediaId)
            assertTrue(current.accepts(captured))
            assertFalse(current.copy(ownerId = "view-model-b").accepts(captured))
            assertFalse(current.copy(projectId = "project-b").accepts(captured))
            assertFalse(current.copy(sessionToken = 2L).accepts(captured))
            assertFalse(current.copy(seekGeneration = 1L).accepts(captured))
            assertFalse(current.copy(navigationGeneration = 1L).accepts(captured))
            assertFalse(current.mediaId.contains("https://"))
        }
        assertNotEquals(target().mediaId, target(VideoSourceKind.YOUTUBE_COMPLIANT).mediaId)
        assertFalse(PlaybackCaptureTarget.supports(VideoSourceKind.LOCAL_MP4))
        assertFalse(PlaybackCaptureTarget.supports(VideoSourceKind.DEMO_SCENARIO))
    }

    @Test
    fun staleViewerClockDiscardsPartialAudioInsteadOfEmittingAtOldTimestamp() {
        val assembler = CaptureSliceAssembler(sliceDurationMs = 10_000L)
        val frame = ByteArray(3_200) { if (it % 2 == 0) 0 else 16 } // neutral non-silent PCM
        val clock = PlaybackClockObservation(target().mediaId, 0L, true, false, false, observedAtWallMs = 1_000L)
        assertNull(assembler.ingestPcmFrame(frame, clock = clock, nowWallMs = 1_000L))
        assertEquals(100L, assembler.bufferedDurationMs)

        val dropped = assembler.ingestPcmFrame(
            frame, clock = clock, nowWallMs = 1_000L + PlaybackClockObservation.MAX_CLOCK_AGE_MS + 1L,
        ) as SliceAssemblyEvent.DiscontinuityDiscarded
        assertEquals("stale_player_clock", dropped.reason)
        assertEquals(0L, assembler.bufferedDurationMs)
        assertNull(assembler.flushTailIfReady())

        var emitted: SliceAssemblyEvent.Emitted? = null
        repeat(100) { index ->
            val nowMs = 5_000L + index * 100L
            val event = assembler.ingestPcmFrame(
                frame,
                clock = clock.copy(mediaPositionMs = 20_000L + index * 100L, observedAtWallMs = nowMs),
                nowWallMs = nowMs,
            )
            if (event is SliceAssemblyEvent.Emitted) emitted = event
        }
        assertEquals(20_000L, emitted!!.slice.artifact.mediaStartMs)
        assertEquals(30_000L, emitted!!.slice.artifact.mediaEndMs)
    }

    @Test
    fun seekIdentityDiscardsBufferedAudioAndNonNormalSpeedCannotCreateMisTimedSlice() {
        val assembler = CaptureSliceAssembler(sliceDurationMs = 10_000L)
        val frame = ByteArray(3_200) { if (it % 2 == 0) 0 else 16 }
        val source = target()
        val clock = PlaybackClockObservation(source.mediaId, 0L, true, false, false, observedAtWallMs = 1_000L)
        assembler.ingestPcmFrame(frame, clock = clock, nowWallMs = 1_000L)
        val sought = clock.copy(videoId = source.copy(seekGeneration = 1L).mediaId, mediaPositionMs = 40_000L)
        val dropped = assembler.ingestPcmFrame(frame, clock = sought, nowWallMs = 1_100L)
        assertEquals("video_changed", (dropped as SliceAssemblyEvent.DiscontinuityDiscarded).reason)
        assertEquals(0L, assembler.bufferedDurationMs)

        assembler.ingestPcmFrame(frame, clock = sought.copy(observedAtWallMs = 1_100L), nowWallMs = 1_100L)
        val changedSpeed = assembler.ingestPcmFrame(
            frame,
            clock = sought.copy(playbackSpeed = 1.5f, observedAtWallMs = 1_200L),
            nowWallMs = 1_200L,
        ) as SliceAssemblyEvent.DiscontinuityDiscarded
        assertEquals("unsupported_playback_speed", changedSpeed.reason)
        assertEquals(0L, assembler.bufferedDurationMs)
        assertNull(assembler.flushTailIfReady())
    }
}
