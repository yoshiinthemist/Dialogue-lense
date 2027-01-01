package com.example.domain.audio

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.sqrt

sealed interface SliceAssemblyEvent {
    data class Emitted(val slice: CapturedAudioSlice) : SliceAssemblyEvent
    data class SilentDiscarded(val artifact: CapturedAudioArtifact) : SliceAssemblyEvent
    data class DiscontinuityDiscarded(val reason: String, val droppedBytes: Int) : SliceAssemblyEvent
}

/**
 * Pure Kotlin PCM frame accumulator, silence guard, continuity validator, and 16kHz mono WAV packager.
 * Deterministic and JVM-testable without requiring hardware AudioRecord or MediaProjection.
 */
class CaptureSliceAssembler(
    val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    sliceDurationMs: Long = DEFAULT_SLICE_DURATION_MS,
    val overlapDurationMs: Long = DEFAULT_OVERLAP_DURATION_MS,
    val minFlushDurationMs: Long = DEFAULT_MIN_FLUSH_DURATION_MS,
    val silenceRmsThreshold: Float = DEFAULT_SILENCE_RMS_THRESHOLD,
    val silencePeakThreshold: Float = DEFAULT_SILENCE_PEAK_THRESHOLD,
) {
    var sliceDurationMs: Long = sliceDurationMs.coerceIn(5_000L, 45_000L)
        private set

    var uidFilterMode: CaptureUidFilterMode = CaptureUidFilterMode.ALL_MEDIA_USAGE

    private val bytesPerSecond: Int = sampleRateHz * 2 // 16-bit mono
    private val pcmBuffer = ByteArrayOutputStream(bytesPerSecond * 20)
    private var sliceVideoId: String = ""
    private var sliceMediaStartMs: Long = 0L
    private var lastAcceptedClock: PlaybackClockObservation? = null
    private var pausedAtWallMs: Long? = null
    private var sliceSequence: Long = 0L

    val bufferedDurationMs: Long
        get() = (pcmBuffer.size().toLong() * 1000L) / bytesPerSecond.coerceAtLeast(1)

    fun updateSliceDurationSec(seconds: Int) {
        sliceDurationMs = (seconds.coerceIn(5, 35)) * 1000L
    }

    fun reset(): SliceAssemblyEvent.DiscontinuityDiscarded? {
        val dropped = pcmBuffer.size()
        pcmBuffer.reset()
        sliceVideoId = ""
        sliceMediaStartMs = 0L
        lastAcceptedClock = null
        pausedAtWallMs = null
        return if (dropped > 0) {
            SliceAssemblyEvent.DiscontinuityDiscarded("reset", dropped)
        } else {
            null
        }
    }

    fun ingestPcmFrame(
        pcmBytes: ByteArray,
        byteCount: Int = pcmBytes.size,
        clock: PlaybackClockObservation,
        nowWallMs: Long = System.currentTimeMillis(),
    ): SliceAssemblyEvent? {
        if (byteCount <= 0) return null
        if (clock.videoId.isBlank() || !clock.isFreshAt(nowWallMs)) {
            lastAcceptedClock = null
            pausedAtWallMs = null
            return discardPartial("stale_player_clock")
        }

        if (!PlaybackCaptureTarget.supportsSpeed(clock.playbackSpeed)) {
            lastAcceptedClock = null
            pausedAtWallMs = null
            return discardPartial("unsupported_playback_speed")
        }

        // Never capture ad audio into the video's transcript stream.
        if (clock.isAdPlaying) {
            pausedAtWallMs = null
            return discardPartial("ad_break")
        }

        // Mute warning: discard partial buffer so mute transitions do not splice silence into speech.
        if (clock.isMuted) {
            pausedAtWallMs = null
            return discardPartial("player_muted")
        }

        // Video changed -> drop previous partial buffer cleanly.
        if (sliceVideoId.isNotEmpty() && sliceVideoId != clock.videoId) {
            lastAcceptedClock = null
            return discardPartial("video_changed")
        }

        // Playback paused: wait briefly; if still paused past tolerance, flush meaningful slice or drop short tail.
        if (!clock.isPlaying) {
            val startedPause = pausedAtWallMs ?: nowWallMs.also { pausedAtWallMs = it }
            val pausedDuration = (nowWallMs - startedPause).coerceAtLeast(0L)
            if (pausedDuration >= PAUSE_FLUSH_WAIT_MS && pcmBuffer.size() > 0) {
                pausedAtWallMs = null
                lastAcceptedClock = null
                return if (bufferedDurationMs >= minFlushDurationMs) {
                    finalizeCurrentSlice(carryOverlap = false, nowWallMs = nowWallMs)
                } else {
                    discardPartial("short_pause_tail")
                }
            }
            return null
        }

        pausedAtWallMs = null

        // Detect seek discontinuity against the previous playing clock observation.
        val previousClock = lastAcceptedClock
        if (previousClock != null && previousClock.videoId == clock.videoId) {
            val wallDeltaMs = (clock.observedAtWallMs - previousClock.observedAtWallMs).coerceAtLeast(0L)
            val expectedPosMs = previousClock.mediaPositionMs +
                (wallDeltaMs * previousClock.playbackSpeed.coerceIn(0.25f, 3.0f)).toLong()
            if (abs(clock.mediaPositionMs - expectedPosMs) > SEEK_DISCONTINUITY_TOLERANCE_MS) {
                lastAcceptedClock = clock
                return discardPartial("seek_discontinuity")
            }
        }

        if (pcmBuffer.size() == 0) {
            sliceVideoId = clock.videoId
            val extrapolationMs = ((nowWallMs - clock.observedAtWallMs).coerceIn(0L, 1_500L) *
                clock.playbackSpeed.coerceIn(0.5f, 2.0f)).toLong()
            sliceMediaStartMs = (clock.mediaPositionMs + extrapolationMs).coerceAtLeast(0L)
        }
        lastAcceptedClock = clock

        val safeCount = byteCount.coerceAtMost(pcmBytes.size)
        // Ensure 16-bit PCM frame alignment (even byte count)
        val alignedCount = safeCount and 1.inv()
        if (alignedCount > 0) {
            pcmBuffer.write(pcmBytes, 0, alignedCount)
        }

        if (bufferedDurationMs >= sliceDurationMs) {
            return finalizeCurrentSlice(carryOverlap = true, nowWallMs = nowWallMs)
        }
        return null
    }

    fun flushTailIfReady(nowWallMs: Long = System.currentTimeMillis()): SliceAssemblyEvent? {
        if (pcmBuffer.size() <= 0) return null
        return if (bufferedDurationMs >= minFlushDurationMs) {
            finalizeCurrentSlice(carryOverlap = false, nowWallMs = nowWallMs)
        } else {
            discardPartial("tail_too_short")
        }
    }

    private fun discardPartial(reason: String): SliceAssemblyEvent.DiscontinuityDiscarded? {
        val dropped = pcmBuffer.size()
        pcmBuffer.reset()
        sliceVideoId = ""
        sliceMediaStartMs = 0L
        return if (dropped > 0) {
            SliceAssemblyEvent.DiscontinuityDiscarded(reason = reason, droppedBytes = dropped)
        } else {
            null
        }
    }

    private fun finalizeCurrentSlice(
        carryOverlap: Boolean,
        nowWallMs: Long,
    ): SliceAssemblyEvent {
        val encodeStartMs = System.nanoTime()
        val rawPcm = pcmBuffer.toByteArray()
        val durationMs = (rawPcm.size.toLong() * 1000L) / bytesPerSecond.coerceAtLeast(1)
        val mediaStartMs = sliceMediaStartMs.coerceAtLeast(0L)
        val mediaEndMs = (mediaStartMs + durationMs).coerceAtLeast(mediaStartMs + 1L)
        val (rms, peak) = computePcmRmsAndPeak(rawPcm)
        val isSilent = rms < silenceRmsThreshold && peak < silencePeakThreshold

        pcmBuffer.reset()
        val overlapBytes = if (carryOverlap && !isSilent && overlapDurationMs > 0L) {
            val targetOverlapBytes = ((overlapDurationMs * bytesPerSecond) / 1000L).toInt() and 1.inv()
            if (targetOverlapBytes in 2 until rawPcm.size) targetOverlapBytes else 0
        } else {
            0
        }
        if (overlapBytes > 0) {
            pcmBuffer.write(rawPcm, rawPcm.size - overlapBytes, overlapBytes)
            val overlapActualMs = (overlapBytes.toLong() * 1000L) / bytesPerSecond
            sliceMediaStartMs = (mediaEndMs - overlapActualMs).coerceAtLeast(0L)
        } else {
            sliceMediaStartMs = mediaEndMs
        }

        sliceSequence += 1L
        val artifactId = "cap_${sliceVideoId}_${sliceSequence}_${mediaStartMs}"
        if (isSilent) {
            val encodeElapsedMs = ((System.nanoTime() - encodeStartMs) / 1_000_000L).coerceAtLeast(0L)
            val silentArtifact = CapturedAudioArtifact(
                artifactId = artifactId,
                videoId = sliceVideoId,
                mediaStartMs = mediaStartMs,
                mediaEndMs = mediaEndMs,
                durationMs = durationMs,
                sampleRateHz = sampleRateHz,
                pcmByteCount = rawPcm.size,
                wavByteCount = 0,
                sha256Prefix = sha256Prefix(rawPcm),
                rmsAmplitude = rms,
                peakAmplitude = peak,
                isSilentDiscarded = true,
                uidFilterMode = uidFilterMode,
                capturedAtEpochMs = nowWallMs,
                stageMetrics = CaptureStageMetrics(
                    captureSpanMs = durationMs,
                    encodeMs = encodeElapsedMs,
                ),
                errorNote = "Discarded silent/muted audio slice before AI dispatch",
            )
            return SliceAssemblyEvent.SilentDiscarded(silentArtifact)
        }

        val wavBytes = wrapPcm16MonoAsWav(rawPcm, sampleRateHz)
        val encodeElapsedMs = ((System.nanoTime() - encodeStartMs) / 1_000_000L).coerceAtLeast(0L)
        val artifact = CapturedAudioArtifact(
            artifactId = artifactId,
            videoId = sliceVideoId,
            mediaStartMs = mediaStartMs,
            mediaEndMs = mediaEndMs,
            durationMs = durationMs,
            sampleRateHz = sampleRateHz,
            pcmByteCount = rawPcm.size,
            wavByteCount = wavBytes.size,
            sha256Prefix = sha256Prefix(wavBytes),
            rmsAmplitude = rms,
            peakAmplitude = peak,
            isSilentDiscarded = false,
            uidFilterMode = uidFilterMode,
            capturedAtEpochMs = nowWallMs,
            stageMetrics = CaptureStageMetrics(
                captureSpanMs = durationMs,
                encodeMs = encodeElapsedMs,
            ),
        )
        return SliceAssemblyEvent.Emitted(
            CapturedAudioSlice(artifact = artifact, wavBytes = wavBytes),
        )
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 16_000
        const val DEFAULT_SLICE_DURATION_MS = 6_000L
        const val DEFAULT_OVERLAP_DURATION_MS = 1_000L
        const val DEFAULT_MIN_FLUSH_DURATION_MS = 3_000L
        const val DEFAULT_SILENCE_RMS_THRESHOLD = 0.0025f
        const val DEFAULT_SILENCE_PEAK_THRESHOLD = 0.012f
        const val SEEK_DISCONTINUITY_TOLERANCE_MS = 1_500L
        const val PAUSE_FLUSH_WAIT_MS = 1_200L

        fun wrapPcm16MonoAsWav(
            pcmData: ByteArray,
            sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
        ): ByteArray {
            val totalDataLen = pcmData.size + 36
            val byteRate = sampleRateHz * 2
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(totalDataLen)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16) // PCM subchunk size
                putShort(1) // PCM format (uncompressed)
                putShort(1) // Mono channel
                putInt(sampleRateHz)
                putInt(byteRate)
                putShort(2) // Block align (16-bit mono = 2 bytes)
                putShort(16) // Bits per sample
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(pcmData.size)
            }.array()
            return header + pcmData
        }

        fun computePcmRmsAndPeak(pcmData: ByteArray, lengthBytes: Int = pcmData.size): Pair<Float, Float> {
            val usable = lengthBytes.coerceAtMost(pcmData.size) and 1.inv()
            if (usable <= 0) return 0f to 0f
            var sumSq = 0.0
            var maxAbs = 0
            var i = 0
            while (i < usable) {
                val lo = pcmData[i].toInt() and 0xFF
                val hi = pcmData[i + 1].toInt()
                val sample = (hi shl 8) or lo
                val absSample = abs(sample)
                if (absSample > maxAbs) maxAbs = absSample
                val norm = sample / 32768.0
                sumSq += norm * norm
                i += 2
            }
            val sampleCount = usable / 2
            val rms = sqrt(sumSq / sampleCount.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
            val peak = (maxAbs / 32768f).coerceIn(0f, 1f)
            return rms to peak
        }

        fun sha256Prefix(bytes: ByteArray, hexChars: Int = 12): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = buildString(digest.size * 2) {
                for (b in digest) {
                    val v = b.toInt() and 0xFF
                    append(HEX_CHARS[v ushr 4])
                    append(HEX_CHARS[v and 0x0F])
                }
            }
            return hex.take(hexChars.coerceAtLeast(4))
        }

        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
        )
    }
}
