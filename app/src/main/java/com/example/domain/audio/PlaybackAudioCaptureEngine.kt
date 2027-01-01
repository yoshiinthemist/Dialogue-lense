package com.example.domain.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

object PlaybackAudioCaptureCoordinator {
    private const val MAX_CACHED_WAV_SLICES = 4
    private const val MAX_CACHED_WAV_BYTES = 4 * 1024 * 1024
    private const val MAX_ARTIFACT_HISTORY = 12
    private const val SUSTAINED_SILENCE_WARNING_MS = 2_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val assemblerLock = Any()
    private val assembler = CaptureSliceAssembler()

    private val _state = MutableStateFlow(PlaybackCaptureState())
    val state: StateFlow<PlaybackCaptureState> = _state.asStateFlow()

    private val _emittedSlices = MutableSharedFlow<CapturedAudioSlice>(extraBufferCapacity = 8)
    val emittedSlices: SharedFlow<CapturedAudioSlice> = _emittedSlices.asSharedFlow()

    private val wavCacheLock = Any()
    private val wavCache = LinkedHashMap<String, CapturedAudioSlice>(MAX_CACHED_WAV_SLICES, 0.75f, false)

    @Volatile
    private var latestClock = PlaybackClockObservation(
        videoId = "",
        mediaPositionMs = 0L,
        isPlaying = false,
        isMuted = false,
        isAdPlaying = false,
    )

    @Volatile
    private var explicitUserPause = false

    @Volatile
    private var webStreamAudioFallbackActive = false

    private var captureJob: Job? = null
    private var activeProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var activeStopServiceCallback: (() -> Unit)? = null
    private val stopRequested = AtomicBoolean(false)

    fun matchesPlaybackTarget(mediaId: String): Boolean =
        mediaId.isNotBlank() && latestClock.videoId == mediaId &&
            PlaybackCaptureTarget.supportsSpeed(latestClock.playbackSpeed)

    fun setExplicitUserPause(paused: Boolean) {
        explicitUserPause = paused
        if (paused) {
            webStreamAudioFallbackActive = false
        }
    }

    fun setTranscribingSlice(isTranscribing: Boolean) {
        _state.update { it.copy(isTranscribingSlice = isTranscribing) }
    }

    fun updatePlaybackClock(observation: PlaybackClockObservation) {
        if (observation.videoId != latestClock.videoId) {
            webStreamAudioFallbackActive = false
        }
        latestClock = observation
        if (observation.isPlaying) {
            explicitUserPause = false
        }
        val currentStatus = _state.value.status
        if (currentStatus == PlaybackCaptureStatus.LISTENING ||
            currentStatus == PlaybackCaptureStatus.PAUSED_OR_AD ||
            currentStatus == PlaybackCaptureStatus.SILENT_WARNING
        ) {
            // When a cross-origin embedded web stream has audible live PCM flowing, the parent
            // document's JS hook cannot see inside the iframe and reports isPlaying=false.
            // Preserve LISTENING status while the active-audio fallback owns the clock.
            val usingFallback = webStreamAudioFallbackActive &&
                !explicitUserPause &&
                !observation.isMuted &&
                !observation.isAdPlaying &&
                observation.videoId.contains(":WEB_STREAM:")
            val bufferedMs = synchronized(assemblerLock) { assembler.bufferedDurationMs }
            val nextStatus = when {
                observation.isAdPlaying -> PlaybackCaptureStatus.PAUSED_OR_AD
                observation.isMuted -> PlaybackCaptureStatus.SILENT_WARNING
                !observation.isPlaying && !usingFallback -> PlaybackCaptureStatus.PAUSED_OR_AD
                else -> PlaybackCaptureStatus.LISTENING
            }
            val nextMessage = when {
                observation.isAdPlaying -> "Paused capture during ad break"
                observation.isMuted -> "Player is muted — unmute video to capture dialogue"
                usingFallback -> "Listening (${bufferedMs / 1000}s / ${_state.value.sliceDurationSec}s) · embedded stream audio"
                !observation.isPlaying -> "Playback paused — waiting for active playback"
                nextStatus == PlaybackCaptureStatus.LISTENING ->
                    "Listening (${bufferedMs / 1000}s / ${_state.value.sliceDurationSec}s)"
                else -> _state.value.statusMessage
            }
            _state.update {
                it.copy(
                    status = nextStatus,
                    activeVideoId = observation.videoId,
                    currentBufferFillMs = bufferedMs,
                    statusMessage = nextMessage,
                )
            }
        } else {
            _state.update { it.copy(activeVideoId = observation.videoId) }
        }
    }

    fun setUidFilterMode(mode: CaptureUidFilterMode) {
        if (_state.value.isCaptureActive) return
        synchronized(assemblerLock) { assembler.uidFilterMode = mode }
        _state.update { it.copy(uidFilterMode = mode) }
    }

    fun setSliceDurationSec(seconds: Int) {
        val clamped = seconds.coerceIn(5, 35)
        synchronized(assemblerLock) { assembler.updateSliceDurationSec(clamped) }
        _state.update { it.copy(sliceDurationSec = clamped) }
    }

    fun markAwaitingConsent() {
        _state.update {
            it.copy(
                status = PlaybackCaptureStatus.AWAITING_CONSENT,
                statusMessage = "Waiting for audio capture permission and MediaProjection consent",
                latestErrorNote = null,
            )
        }
    }

    fun markPermissionDenied(reason: String) {
        _state.update {
            it.copy(
                status = PlaybackCaptureStatus.PERMISSION_DENIED,
                statusMessage = reason,
                latestErrorNote = reason,
            )
        }
    }

    fun markUnsupportedOs() {
        _state.update {
            it.copy(
                status = PlaybackCaptureStatus.UNSUPPORTED_OS,
                statusMessage = "AudioPlaybackCapture requires Android 10 (API 29) or newer",
                latestErrorNote = "AudioPlaybackCapture requires Android 10 (API 29) or newer",
            )
        }
    }

    fun markError(reason: String) {
        _state.update {
            it.copy(
                status = PlaybackCaptureStatus.ERROR,
                statusMessage = reason,
                latestErrorNote = reason,
            )
        }
    }

    fun resetToIdle(message: String = "Audio capture idle") {
        stopCaptureInternal(targetStatus = PlaybackCaptureStatus.IDLE, reason = message)
    }

    fun requestStop(context: Context) {
        val hadActiveCallback = activeStopServiceCallback != null
        stopCaptureInternal(
            targetStatus = PlaybackCaptureStatus.IDLE,
            reason = "Audio capture stopped",
        )
        if (!hadActiveCallback) {
            runCatching {
                val stopIntent = Intent(context, MediaProjectionCaptureService::class.java).apply {
                    action = MediaProjectionCaptureService.ACTION_STOP_CAPTURE
                }
                context.stopService(stopIntent)
            }
        }
    }

    fun updateArtifactInferenceResult(
        artifactId: String,
        aiInferenceMs: Long,
        releaseGateMs: Long,
        providerLabel: String,
        modelLabel: String,
        rawJapaneseLines: List<String>,
        englishCueLines: List<String>,
        errorNote: String? = null,
    ) {
        _state.update { current ->
            val updatedHistory = current.recentArtifacts.map { item ->
                if (item.artifactId != artifactId) {
                    item
                } else {
                    item.copy(
                        stageMetrics = item.stageMetrics.copy(
                            aiInferenceMs = aiInferenceMs,
                            releaseGateMs = releaseGateMs,
                            providerLabel = providerLabel,
                            modelLabel = modelLabel,
                        ),
                        rawJapaneseLines = rawJapaneseLines.take(8),
                        englishCueLines = englishCueLines.take(8),
                        errorNote = errorNote ?: item.errorNote,
                    )
                }
            }
            val updatedLatest = if (current.latestArtifact?.artifactId == artifactId) {
                updatedHistory.firstOrNull { it.artifactId == artifactId } ?: current.latestArtifact
            } else {
                current.latestArtifact
            }
            val surfacedError = if (englishCueLines.isNotEmpty()) null else errorNote
            current.copy(
                latestArtifact = updatedLatest,
                recentArtifacts = updatedHistory,
                isTranscribingSlice = false,
                latestErrorNote = surfacedError,
            )
        }
        synchronized(wavCacheLock) {
            val existing = wavCache[artifactId] ?: return
            val updatedArtifact = existing.artifact.copy(
                stageMetrics = existing.artifact.stageMetrics.copy(
                    aiInferenceMs = aiInferenceMs,
                    releaseGateMs = releaseGateMs,
                    providerLabel = providerLabel,
                    modelLabel = modelLabel,
                ),
                rawJapaneseLines = rawJapaneseLines.take(8),
                englishCueLines = englishCueLines.take(8),
                errorNote = errorNote ?: existing.artifact.errorNote,
            )
            wavCache[artifactId] = existing.copy(artifact = updatedArtifact)
        }
    }

    fun getCachedWavSlice(artifactId: String? = null): CapturedAudioSlice? {
        synchronized(wavCacheLock) {
            if (artifactId != null) {
                wavCache[artifactId]?.let { return it }
            }
            return wavCache.values.lastOrNull()
        }
    }

    fun buildProofReportJson(): String {
        val snapshot = _state.value
        val root = JSONObject().apply {
            put("status", snapshot.status.name)
            put("uidFilterMode", snapshot.uidFilterMode.name)
            put("sliceDurationSec", snapshot.sliceDurationSec)
            put("activeVideoId", snapshot.activeVideoId)
            put("verifiedSliceCount", snapshot.verifiedSliceCount)
            put("discardedSilentCount", snapshot.discardedSilentCount)
            put("discardedDiscontinuityCount", snapshot.discardedDiscontinuityCount)
            put("liveRmsLevel", snapshot.liveRmsLevel.toDouble())
            put("livePeakLevel", snapshot.livePeakLevel.toDouble())
            put("hasAheadOfPlaybackAccess", false)
            put("artifacts", JSONArray().apply {
                snapshot.recentArtifacts.forEach { artifact ->
                    put(JSONObject().apply {
                        put("artifactId", artifact.artifactId)
                        put("videoId", artifact.videoId)
                        put("mediaStartMs", artifact.mediaStartMs)
                        put("mediaEndMs", artifact.mediaEndMs)
                        put("durationMs", artifact.durationMs)
                        put("sampleRateHz", artifact.sampleRateHz)
                        put("pcmByteCount", artifact.pcmByteCount)
                        put("wavByteCount", artifact.wavByteCount)
                        put("sha256Prefix", artifact.sha256Prefix)
                        put("rmsAmplitude", artifact.rmsAmplitude.toDouble())
                        put("peakAmplitude", artifact.peakAmplitude.toDouble())
                        put("isSilentDiscarded", artifact.isSilentDiscarded)
                        put("uidFilterMode", artifact.uidFilterMode.name)
                        put("captureSpanMs", artifact.stageMetrics.captureSpanMs)
                        put("encodeMs", artifact.stageMetrics.encodeMs)
                        put("aiInferenceMs", artifact.stageMetrics.aiInferenceMs)
                        put("releaseGateMs", artifact.stageMetrics.releaseGateMs)
                        put("providerLabel", artifact.stageMetrics.providerLabel)
                        put("modelLabel", artifact.stageMetrics.modelLabel)
                        put("rawJapaneseLines", JSONArray(artifact.rawJapaneseLines))
                        put("englishCueLines", JSONArray(artifact.englishCueLines))
                        if (!artifact.errorNote.isNullOrBlank()) {
                            put("errorNote", artifact.errorNote)
                        }
                    })
                }
            })
        }
        return root.toString(2)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    fun startWithProjection(
        context: Context,
        projection: MediaProjection,
        onCaptureEnded: () -> Unit,
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            markPermissionDenied("RECORD_AUDIO permission is required for AudioPlaybackCapture")
            runCatching { projection.stop() }
            onCaptureEnded()
            return
        }

        stopCaptureInternal(targetStatus = PlaybackCaptureStatus.STARTING, reason = "Starting audio playback capture...")
        stopRequested.set(false)
        activeProjection = projection
        activeStopServiceCallback = onCaptureEnded

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                stopCaptureInternal(
                    targetStatus = PlaybackCaptureStatus.REVOKED,
                    reason = "MediaProjection capture stopped by system",
                )
            }
        }
        projectionCallback = callback
        projection.registerCallback(callback, Handler(Looper.getMainLooper()))

        val currentUidMode = _state.value.uidFilterMode
        assembler.uidFilterMode = currentUidMode
        assembler.updateSliceDurationSec(_state.value.sliceDurationSec)
        assembler.reset()

        val configBuilder = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
        if (currentUidMode == CaptureUidFilterMode.SAME_APP_UID) {
            configBuilder.addMatchingUid(Process.myUid())
        }
        val captureConfig = configBuilder.build()

        val sampleRate = CaptureSliceAssembler.DEFAULT_SAMPLE_RATE_HZ
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
        val recordBufferBytes = (minBuffer * 4).coerceAtLeast(16_384)

        val audioRecord = try {
            AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(recordBufferBytes)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
        } catch (t: Throwable) {
            markError("AudioRecord initialization failed: ${t.message ?: t.javaClass.simpleName}")
            stopCaptureInternal(
                targetStatus = PlaybackCaptureStatus.ERROR,
                reason = "AudioRecord initialization failed: ${t.message ?: "unsupported configuration"}",
            )
            return
        }

        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { audioRecord.release() }
            stopCaptureInternal(
                targetStatus = PlaybackCaptureStatus.ERROR,
                reason = "AudioRecord entered uninitialized state",
            )
            return
        }

        _state.update {
            it.copy(
                status = PlaybackCaptureStatus.LISTENING,
                currentBufferFillMs = 0L,
                statusMessage = "Listening to in-app playback audio (1x live capture)",
            )
        }

        captureJob = scope.launch {
            runReadLoop(audioRecord)
        }
    }

    private fun runReadLoop(audioRecord: AudioRecord) {
        val readChunk = ByteArray(2048) // ~64ms at 16kHz 16-bit mono
        val clockFallback = WebStreamAudioClockFallback()
        var lowSignalStartWallMs: Long? = null
        var lastUiPublishWallMs = 0L

        try {
            audioRecord.startRecording()
            while (scope.isActive && !stopRequested.get()) {
                val readBytes = audioRecord.read(readChunk, 0, readChunk.size, AudioRecord.READ_BLOCKING)
                if (readBytes < 0) {
                    if (readBytes == AudioRecord.ERROR_INVALID_OPERATION ||
                        readBytes == AudioRecord.ERROR_DEAD_OBJECT
                    ) {
                        _state.update {
                            it.copy(
                                status = PlaybackCaptureStatus.ERROR,
                                statusMessage = "AudioRecord stream disconnected (code $readBytes)",
                            )
                        }
                        break
                    }
                    continue
                }
                if (readBytes == 0) continue

                val nowWallMs = System.currentTimeMillis()
                val rawClock = latestClock
                val (rms, peak) = CaptureSliceAssembler.computePcmRmsAndPeak(readChunk, readBytes)
                val clock = clockFallback.resolveEffectiveClock(
                    observedClock = rawClock,
                    rms = rms,
                    peak = peak,
                    nowWallMs = nowWallMs,
                    explicitUserPause = explicitUserPause,
                )
                webStreamAudioFallbackActive = clockFallback.isFallbackActive

                val hasCurrentClock = clock.videoId.isNotBlank() && clock.isFreshAt(nowWallMs)
                val hasSupportedSpeed = PlaybackCaptureTarget.supportsSpeed(clock.playbackSpeed)
                val isPlayingAudioExpected = hasCurrentClock && hasSupportedSpeed &&
                    clock.isPlaying && !clock.isAdPlaying && !clock.isMuted
                if (isPlayingAudioExpected &&
                    rms < CaptureSliceAssembler.DEFAULT_SILENCE_RMS_THRESHOLD &&
                    peak < CaptureSliceAssembler.DEFAULT_SILENCE_PEAK_THRESHOLD
                ) {
                    if (lowSignalStartWallMs == null) lowSignalStartWallMs = nowWallMs
                } else {
                    lowSignalStartWallMs = null
                }

                val event = synchronized(assemblerLock) {
                    assembler.ingestPcmFrame(
                        pcmBytes = readChunk,
                        byteCount = readBytes,
                        clock = clock,
                        nowWallMs = nowWallMs,
                    )
                }
                handleSliceEvent(event)

                val sustainedSilence = lowSignalStartWallMs != null &&
                    (nowWallMs - lowSignalStartWallMs) >= SUSTAINED_SILENCE_WARNING_MS
                if (nowWallMs - lastUiPublishWallMs >= 160L || event != null) {
                    lastUiPublishWallMs = nowWallMs
                    val nextStatus = when {
                        !hasCurrentClock || !hasSupportedSpeed || clock.isAdPlaying || !clock.isPlaying -> PlaybackCaptureStatus.PAUSED_OR_AD
                        clock.isMuted || sustainedSilence -> PlaybackCaptureStatus.SILENT_WARNING
                        else -> PlaybackCaptureStatus.LISTENING
                    }
                    val bufferedMs = synchronized(assemblerLock) { assembler.bufferedDurationMs }
                    val fillSec = (bufferedMs / 1000L).toInt()
                    val targetSec = _state.value.sliceDurationSec
                    val statusMsg = when {
                        !hasCurrentClock -> "Waiting for video playback audio…"
                        !hasSupportedSpeed -> "Set playback speed to 1× to capture audio"
                        clock.isAdPlaying -> "Paused capture during ad break"
                        !clock.isPlaying -> "Playback paused — waiting for audio"
                        clock.isMuted -> "Player muted — unmute video to capture voice"
                        sustainedSilence ->
                            "No capturable audio detected — unmute video or check audio permissions"
                        clockFallback.isFallbackActive ->
                            "Listening (${fillSec}s / ${targetSec}s) · embedded stream audio"
                        else -> "Listening (${fillSec}s / ${targetSec}s) · live 1x audio"
                    }
                    _state.update {
                        it.copy(
                            status = nextStatus,
                            activeVideoId = clock.videoId,
                            currentBufferFillMs = bufferedMs,
                            liveRmsLevel = rms,
                            livePeakLevel = peak,
                            statusMessage = statusMsg,
                        )
                    }
                }
            }

            // Flush any valid buffered tail >= 3s when stopping cleanly
            val tailEvent = synchronized(assemblerLock) { assembler.flushTailIfReady() }
            handleSliceEvent(tailEvent)
        } catch (_: CancellationException) {
            // Normal cancellation during stop
        } catch (t: Throwable) {
            _state.update {
                it.copy(
                    status = PlaybackCaptureStatus.ERROR,
                    statusMessage = "Audio capture failed: ${t.message ?: t.javaClass.simpleName}",
                    latestErrorNote = t.message ?: t.javaClass.simpleName,
                )
            }
        } finally {
            webStreamAudioFallbackActive = false
            clockFallback.reset()
            runCatching {
                if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord.stop()
                }
            }
            runCatching { audioRecord.release() }
            synchronized(assemblerLock) { assembler.reset() }
        }
    }

    private fun handleSliceEvent(event: SliceAssemblyEvent?) {
        val bufferedMs = synchronized(assemblerLock) { assembler.bufferedDurationMs }
        when (event) {
            is SliceAssemblyEvent.Emitted -> {
                cacheWavSlice(event.slice)
                _state.update { current ->
                    val nextHistory = (listOf(event.slice.artifact) + current.recentArtifacts)
                        .take(MAX_ARTIFACT_HISTORY)
                    current.copy(
                        verifiedSliceCount = current.verifiedSliceCount + 1,
                        latestArtifact = event.slice.artifact,
                        recentArtifacts = nextHistory,
                        currentBufferFillMs = bufferedMs,
                    )
                }
                _emittedSlices.tryEmit(event.slice)
            }
            is SliceAssemblyEvent.SilentDiscarded -> {
                _state.update { current ->
                    val nextHistory = (listOf(event.artifact) + current.recentArtifacts)
                        .take(MAX_ARTIFACT_HISTORY)
                    current.copy(
                        discardedSilentCount = current.discardedSilentCount + 1,
                        recentArtifacts = nextHistory,
                        currentBufferFillMs = bufferedMs,
                        status = PlaybackCaptureStatus.SILENT_WARNING,
                        statusMessage = "Silent slice discarded (${event.artifact.durationMs / 1000}s); unmute or check UID filter",
                    )
                }
            }
            is SliceAssemblyEvent.DiscontinuityDiscarded -> {
                _state.update { current ->
                    current.copy(
                        discardedDiscontinuityCount = current.discardedDiscontinuityCount + 1,
                        currentBufferFillMs = bufferedMs,
                    )
                }
            }
            null -> Unit
        }
    }

    private fun cacheWavSlice(slice: CapturedAudioSlice) {
        synchronized(wavCacheLock) {
            wavCache[slice.artifact.artifactId] = slice
            while (wavCache.size > MAX_CACHED_WAV_SLICES ||
                wavCache.values.sumOf { it.wavBytes.size } > MAX_CACHED_WAV_BYTES
            ) {
                val oldestKey = wavCache.keys.firstOrNull() ?: break
                if (wavCache.size <= 1) break
                wavCache.remove(oldestKey)
            }
        }
    }

    internal fun stopCaptureInternal(
        targetStatus: PlaybackCaptureStatus = PlaybackCaptureStatus.IDLE,
        reason: String = "Audio capture stopped",
    ) {
        stopRequested.set(true)
        webStreamAudioFallbackActive = false
        val job = captureJob
        captureJob = null
        job?.cancel()

        val proj = activeProjection
        val cb = projectionCallback
        activeProjection = null
        projectionCallback = null
        if (proj != null) {
            if (cb != null) {
                runCatching { proj.unregisterCallback(cb) }
            }
            runCatching { proj.stop() }
        }

        val endService = activeStopServiceCallback
        activeStopServiceCallback = null
        endService?.invoke()

        synchronized(assemblerLock) { assembler.reset() }
        _state.update {
            it.copy(
                status = targetStatus,
                currentBufferFillMs = 0L,
                liveRmsLevel = 0f,
                livePeakLevel = 0f,
                isTranscribingSlice = false,
                statusMessage = reason,
            )
        }
    }
}
