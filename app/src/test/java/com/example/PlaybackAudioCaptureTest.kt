package com.example

import com.example.domain.analysis.TranscriptCoverageLedger
import com.example.domain.audio.CaptureSliceAssembler
import com.example.domain.audio.CaptureUidFilterMode
import com.example.domain.audio.PlaybackClockObservation
import com.example.domain.audio.SliceAssemblyEvent
import com.example.domain.pipeline.YouTubeCapabilityReport
import com.example.domain.playback.PlaybackReadinessController
import com.example.domain.playback.PlaybackReadinessState
import com.example.domain.playback.UserPlaybackIntent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class PlaybackAudioCaptureTest {

    private fun generateSinePcm16Mono(
        durationMs: Int,
        sampleRateHz: Int = 16_000,
        amplitude: Double = 0.25,
        freqHz: Double = 440.0,
    ): ByteArray {
        val sampleCount = (sampleRateHz * durationMs) / 1000
        val buf = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val v = (sin(2.0 * PI * freqHz * i / sampleRateHz) * amplitude * 32767.0)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            buf.putShort(v)
        }
        return buf.array()
    }

    @Test
    fun wrapPcm16MonoAsWav_writesValidRiffHeaderAndDeterministicSha() {
        val pcm = generateSinePcm16Mono(durationMs = 1_000)
        val wav = CaptureSliceAssembler.wrapPcm16MonoAsWav(pcm, sampleRateHz = 16_000)

        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val headerBuf = ByteBuffer.wrap(wav, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, headerBuf.getInt(4))
        assertEquals(16, headerBuf.getInt(16))
        assertEquals(1, headerBuf.getShort(20).toInt()) // PCM
        assertEquals(1, headerBuf.getShort(22).toInt()) // Mono
        assertEquals(16_000, headerBuf.getInt(24)) // Sample rate
        assertEquals(32_000, headerBuf.getInt(28)) // Byte rate
        assertEquals(2, headerBuf.getShort(32).toInt()) // Block align
        assertEquals(16, headerBuf.getShort(34).toInt()) // Bits per sample
        assertEquals(pcm.size, headerBuf.getInt(40))

        val copyBody = wav.copyOfRange(44, wav.size)
        assertArrayEquals(pcm, copyBody)
        assertEquals(
            CaptureSliceAssembler.sha256Prefix(wav),
            CaptureSliceAssembler.sha256Prefix(wav),
        )
    }

    @Test
    fun captureSliceAssembler_discardsZeroFilledSilentSliceAndNeverEmitsToAi() {
        val assembler = CaptureSliceAssembler(sliceDurationMs = 10_000L)
        val silentFrame = ByteArray(3_200) // 100ms of zeros at 16kHz 16-bit mono
        var lastEvent: SliceAssemblyEvent? = null
        var wallMs = 1_000L
        var mediaMs = 0L

        // Feed 10.2s of zero PCM
        repeat(102) {
            val evt = assembler.ingestPcmFrame(
                pcmBytes = silentFrame,
                clock = PlaybackClockObservation(
                    videoId = "k284cZNqFJw",
                    mediaPositionMs = mediaMs,
                    isPlaying = true,
                    isMuted = false,
                    isAdPlaying = false,
                    observedAtWallMs = wallMs,
                ),
                nowWallMs = wallMs,
            )
            if (evt != null) lastEvent = evt
            wallMs += 100L
            mediaMs += 100L
        }

        val discarded = lastEvent as? SliceAssemblyEvent.SilentDiscarded
        assertNotNull("Expected silent slice to be discarded rather than emitted", discarded)
        assertTrue(discarded!!.artifact.isSilentDiscarded)
        assertEquals(0, discarded.artifact.wavByteCount)
        assertTrue(discarded.artifact.rmsAmplitude < 0.0001f)
    }

    @Test
    fun captureSliceAssembler_emitsValidWavSliceWithContinuityOverlapForAudibleWaveform() {
        val assembler = CaptureSliceAssembler(sliceDurationMs = 10_000L, overlapDurationMs = 1_000L)
        assembler.uidFilterMode = CaptureUidFilterMode.ALL_MEDIA_USAGE
        val audible100ms = generateSinePcm16Mono(durationMs = 100, amplitude = 0.30)

        var emitted: SliceAssemblyEvent.Emitted? = null
        var wallMs = 5_000L
        var mediaMs = 12_000L
        repeat(100) {
            val evt = assembler.ingestPcmFrame(
                pcmBytes = audible100ms,
                clock = PlaybackClockObservation(
                    videoId = "k284cZNqFJw",
                    mediaPositionMs = mediaMs,
                    isPlaying = true,
                    isMuted = false,
                    isAdPlaying = false,
                    observedAtWallMs = wallMs,
                ),
                nowWallMs = wallMs,
            )
            if (evt is SliceAssemblyEvent.Emitted) emitted = evt
            wallMs += 100L
            mediaMs += 100L
        }

        assertNotNull(emitted)
        val slice = emitted!!.slice
        assertFalse(slice.artifact.isSilentDiscarded)
        assertEquals("k284cZNqFJw", slice.artifact.videoId)
        assertEquals(12_000L, slice.artifact.mediaStartMs)
        assertEquals(22_000L, slice.artifact.mediaEndMs)
        assertEquals(10_000L, slice.artifact.durationMs)
        assertEquals(CaptureUidFilterMode.ALL_MEDIA_USAGE, slice.artifact.uidFilterMode)
        assertEquals(44 + 320_000, slice.wavBytes.size)
        assertTrue(slice.artifact.rmsAmplitude > 0.15f)
        // 1s overlap should remain buffered for boundary continuity into the next slice.
        assertEquals(1_000L, assembler.bufferedDurationMs)
    }

    @Test
    fun captureSliceAssembler_discardsDirtyBufferOnAdBreakAndSeekJump() {
        val assembler = CaptureSliceAssembler(sliceDurationMs = 15_000L)
        val audible100ms = generateSinePcm16Mono(durationMs = 100, amplitude = 0.25)

        var wallMs = 1_000L
        var mediaMs = 2_000L
        repeat(20) {
            assertNull(
                assembler.ingestPcmFrame(
                    pcmBytes = audible100ms,
                    clock = PlaybackClockObservation(
                        videoId = "k284cZNqFJw",
                        mediaPositionMs = mediaMs,
                        isPlaying = true,
                        isMuted = false,
                        isAdPlaying = false,
                        observedAtWallMs = wallMs,
                    ),
                    nowWallMs = wallMs,
                )
            )
            wallMs += 100L
            mediaMs += 100L
        }
        assertEquals(2_000L, assembler.bufferedDurationMs)

        // Ad break starts -> must discard the buffered audio cleanly.
        val adDiscard = assembler.ingestPcmFrame(
            pcmBytes = audible100ms,
            clock = PlaybackClockObservation(
                videoId = "k284cZNqFJw",
                mediaPositionMs = mediaMs,
                isPlaying = true,
                isMuted = false,
                isAdPlaying = true,
                observedAtWallMs = wallMs,
            ),
            nowWallMs = wallMs,
        ) as? SliceAssemblyEvent.DiscontinuityDiscarded
        assertNotNull(adDiscard)
        assertEquals("ad_break", adDiscard!!.reason)
        assertEquals(0L, assembler.bufferedDurationMs)

        // Resume after ad, accumulate 2s, then seek forward +15s -> discard pre-seek bytes.
        wallMs += 500L
        mediaMs = 40_000L
        repeat(20) {
            assembler.ingestPcmFrame(
                pcmBytes = audible100ms,
                clock = PlaybackClockObservation(
                    videoId = "k284cZNqFJw",
                    mediaPositionMs = mediaMs,
                    isPlaying = true,
                    isMuted = false,
                    isAdPlaying = false,
                    observedAtWallMs = wallMs,
                ),
                nowWallMs = wallMs,
            )
            wallMs += 100L
            mediaMs += 100L
        }
        val seekDiscard = assembler.ingestPcmFrame(
            pcmBytes = audible100ms,
            clock = PlaybackClockObservation(
                videoId = "k284cZNqFJw",
                mediaPositionMs = mediaMs + 15_000L,
                isPlaying = true,
                isMuted = false,
                isAdPlaying = false,
                observedAtWallMs = wallMs,
            ),
            nowWallMs = wallMs,
        ) as? SliceAssemblyEvent.DiscontinuityDiscarded
        assertNotNull(seekDiscard)
        assertEquals("seek_discontinuity", seekDiscard!!.reason)
        assertEquals(0L, assembler.bufferedDurationMs)
    }

    @Test
    fun captureSliceAssembler_flushesMeaningfulTailOnSustainedPause() {
        val assembler = CaptureSliceAssembler(sliceDurationMs = 15_000L, minFlushDurationMs = 4_000L)
        val audible100ms = generateSinePcm16Mono(durationMs = 100, amplitude = 0.25)

        var wallMs = 10_000L
        var mediaMs = 0L
        repeat(50) {
            assembler.ingestPcmFrame(
                pcmBytes = audible100ms,
                clock = PlaybackClockObservation(
                    videoId = "k284cZNqFJw",
                    mediaPositionMs = mediaMs,
                    isPlaying = true,
                    isMuted = false,
                    isAdPlaying = false,
                    observedAtWallMs = wallMs,
                ),
                nowWallMs = wallMs,
            )
            wallMs += 100L
            mediaMs += 100L
        }
        assertEquals(5_000L, assembler.bufferedDurationMs)

        // First paused tick within tolerance keeps buffer intact.
        assertNull(
            assembler.ingestPcmFrame(
                pcmBytes = audible100ms,
                clock = PlaybackClockObservation(
                    videoId = "k284cZNqFJw",
                    mediaPositionMs = mediaMs,
                    isPlaying = false,
                    isMuted = false,
                    isAdPlaying = false,
                    observedAtWallMs = wallMs,
                ),
                nowWallMs = wallMs,
            )
        )
        // Sustained pause >= 1.2s flushes the 5s tail cleanly.
        val flushed = assembler.ingestPcmFrame(
            pcmBytes = audible100ms,
            clock = PlaybackClockObservation(
                videoId = "k284cZNqFJw",
                mediaPositionMs = mediaMs,
                isPlaying = false,
                isMuted = false,
                isAdPlaying = false,
                observedAtWallMs = wallMs + 1_300L,
            ),
            nowWallMs = wallMs + 1_300L,
        ) as? SliceAssemblyEvent.Emitted
        assertNotNull(flushed)
        assertEquals(5_000L, flushed!!.slice.artifact.durationMs)
    }

    @Test
    fun youtubeCapabilityReport_distinguishesLive1xCaptureFromAheadOfPlaybackLookahead() {
        val beforeCapture = YouTubeCapabilityReport()
        assertFalse(beforeCapture.canIndependentlyVerifyAudio)
        assertFalse(beforeCapture.hasAheadOfPlaybackAccess)

        val afterFirstSlice = beforeCapture.copy(
            hasPlaybackCaptureConsent = true,
            hasVerifiedAudioArtifact = true,
            hasRawAudioAccess = true,
            hasAheadOfPlaybackAccess = false,
        )
        assertTrue(afterFirstSlice.canIndependentlyVerifyAudio)
        assertFalse(afterFirstSlice.hasAheadOfPlaybackAccess)
    }

    @Test
    fun playbackReadinessController_doesNotBlockPlaybackDuringLive1xAudioCapture() {
        val controller = PlaybackReadinessController()
        val ledger = TranscriptCoverageLedger()
        ledger.reset(durationMs = 120_000L)

        controller.resetForMedia(
            initialPositionMs = 0L,
            durationMs = 120_000L,
            requiresCoverageGate = true,
            initialIntent = UserPlaybackIntent.PAUSE,
        )
        controller.setLiveCaptureMode(true)
        val playSnap = controller.onUserPlayRequested(positionMs = 0L, ledger = ledger)

        assertFalse("Live 1x audio capture must not trigger lookahead buffering holds", playSnap.isBufferingHoldActive)
        assertEquals(PlaybackReadinessState.PLAYING, playSnap.state)

        val pauseSnap = controller.onUserPauseRequested(positionMs = 4_000L)
        assertEquals(PlaybackReadinessState.PAUSED_BY_USER, pauseSnap.state)
        assertEquals(UserPlaybackIntent.PAUSE, pauseSnap.userIntent)
    }

    @Test
    fun defaultCaptureConfigUsesAllMediaUsageAndSixSecondSlices() {
        val defaultState = com.example.domain.audio.PlaybackCaptureState()
        assertEquals(CaptureUidFilterMode.ALL_MEDIA_USAGE, defaultState.uidFilterMode)
        assertEquals(6, defaultState.sliceDurationSec)

        val defaultAssembler = CaptureSliceAssembler()
        assertEquals(CaptureUidFilterMode.ALL_MEDIA_USAGE, defaultAssembler.uidFilterMode)
        assertEquals(6_000L, defaultAssembler.sliceDurationMs)
    }

    @Test
    fun webStreamAudioClockFallback_emitsSliceWhenCrossOriginIframeHidesPlaybackState() {
        val fallback = com.example.domain.audio.WebStreamAudioClockFallback()
        val assembler = CaptureSliceAssembler(sliceDurationMs = 6_000L, overlapDurationMs = 1_000L)
        val audible100ms = generateSinePcm16Mono(durationMs = 100, amplitude = 0.25)
        val (rms, peak) = CaptureSliceAssembler.computePcmRmsAndPeak(audible100ms)
        val webVideoId = "playback:owner:WEB_STREAM:1:0:0:4:proj"

        // Parent WebView hook cannot see inside cross-origin iframe -> reports isPlaying=false at 0ms.
        val hiddenIframeClock = PlaybackClockObservation(
            videoId = webVideoId,
            mediaPositionMs = 0L,
            isPlaying = false,
            isMuted = false,
            isAdPlaying = false,
            observedAtWallMs = 10_000L,
        )

        var emitted: SliceAssemblyEvent.Emitted? = null
        var wallMs = 10_000L
        repeat(62) {
            val effectiveClock = fallback.resolveEffectiveClock(
                observedClock = hiddenIframeClock,
                rms = rms,
                peak = peak,
                nowWallMs = wallMs,
                explicitUserPause = false,
            )
            assertTrue("Fallback should activate for audible WEB_STREAM", fallback.isFallbackActive)
            assertTrue(effectiveClock.isPlaying)
            val evt = assembler.ingestPcmFrame(
                pcmBytes = audible100ms,
                clock = effectiveClock,
                nowWallMs = wallMs,
            )
            if (evt is SliceAssemblyEvent.Emitted) emitted = evt
            wallMs += 100L
        }

        assertNotNull("Audible cross-origin web stream must emit a WAV slice", emitted)
        assertEquals(webVideoId, emitted!!.slice.artifact.videoId)
        assertEquals(6_000L, emitted!!.slice.artifact.durationMs)

        // Explicit user pause must immediately disable fallback synthesis.
        val pausedClock = fallback.resolveEffectiveClock(
            observedClock = hiddenIframeClock,
            rms = rms,
            peak = peak,
            nowWallMs = wallMs,
            explicitUserPause = true,
        )
        assertFalse(fallback.isFallbackActive)
        assertFalse(pausedClock.isPlaying)

        // Non-WEB_STREAM (YouTube) must never activate fallback.
        val ytClock = hiddenIframeClock.copy(videoId = "playback:owner:YOUTUBE_COMPLIANT:1:0:0:4:proj")
        val resolvedYt = fallback.resolveEffectiveClock(
            observedClock = ytClock,
            rms = rms,
            peak = peak,
            nowWallMs = wallMs + 100L,
            explicitUserPause = false,
        )
        assertFalse(fallback.isFallbackActive)
        assertFalse(resolvedYt.isPlaying)
    }

    @Test
    fun liveCapturedCaptionQueue_projectsPastTimestampedCuesImmediatelyAtLivePlaybackTime() {
        val queue = com.example.domain.audio.LiveCapturedCaptionQueue()
        val pastEvent = com.example.data.model.DialogueEvent(
            id = "live_1",
            startTimeMs = 1_000L,
            endTimeMs = 4_500L,
            sourceText = "大丈夫か？",
            translatedText = "Are you okay?",
            speakerId = "spk_a",
            speakerConfidence = 0.8f,
            faceTrackId = null,
            faceConfidence = 0f,
            shotId = "shot_1",
        )

        // Slice finishes at wall=20_000ms while video playback is already at 9_500ms (past 4_500ms).
        queue.enqueue(listOf(pastEvent), nowWallMs = 20_000L)

        val projectedNow = queue.activeProjectedEvents(nowWallMs = 20_500L, anchorMediaMs = 9_500L)
        assertEquals(1, projectedNow.size)
        assertEquals("Are you okay?", projectedNow.first().translatedText)
        assertTrue(
            "Projected live cue must span live anchorMediaMs=9_500ms",
            9_500L in projectedNow.first().startTimeMs..projectedNow.first().endTimeMs,
        )

        // Expires cleanly after its reading window (~3.2s for a short line).
        val afterExpiry = queue.activeProjectedEvents(nowWallMs = 25_000L, anchorMediaMs = 14_000L)
        assertTrue(afterExpiry.isEmpty())
    }
}
