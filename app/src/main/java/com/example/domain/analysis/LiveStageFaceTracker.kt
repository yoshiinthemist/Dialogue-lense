package com.example.domain.analysis

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.Window
import androidx.compose.ui.geometry.Rect as ComposeRect
import com.example.data.model.NormalizedPoint
import com.example.data.model.NormalizedRect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

data class LiveFaceObservation(
    val trackingId: Int?,
    val boundingBox: NormalizedRect,
    val mouthPoint: NormalizedPoint,
    val headYawDeg: Float,
    val capturedAtMs: Long,
)

data class LiveStageFrameSnapshot(
    val faces: List<LiveFaceObservation>,
    val visualCutDetected: Boolean,
    val cutDistance: Float,
    val frameLumaAverage: Float,
    val capturedAtMs: Long,
    val hasLiveVisionSignal: Boolean = true,
    val projectId: String = "",
    val seekGeneration: Long = 0L,
    val unmaskedSampleCount: Int = 48,
    val emptyFrameConsecutiveCount: Int = 0,
    val observationSeq: Long = 0L,
)

/**
 * High-frequency (~6fps) on-device ML Kit face + mouth landmark tracker with overlay-masked 8x6
 * luma-grid visual cut detection.
 *
 * DialogueLens 2.0 stability guarantees (Section 21D):
 * - Masks active speech-balloon bounding boxes out of the luma-grid comparison so Compose balloon
 *   overlays captured by PixelCopy NEVER trigger false visual-cut feedback loops.
 * - Tags every snapshot with [projectId] and [seekGeneration] so stale observations from previous
 *   seeks or projects are discarded cleanly.
 * - Tracks consecutive empty-face frames and consecutive soft-cut evidence so single-frame ML Kit
 *   detector dropouts do NOT reset Scene Memory or cause tail/body flicker.
 */
class LiveStageFaceTracker {

    private val options = FaceDetectorOptions.Builder()
        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
        .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
        .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
        .enableTracking()
        .setMinFaceSize(0.032f)
        .build()

    private var detectorInitialized = false
    private val detector by lazy {
        detectorInitialized = true
        FaceDetection.getClient(options)
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureBusy = AtomicBoolean(false)

    fun close() {
        if (detectorInitialized) {
            runCatching { detector.close() }
        }
    }

    @Volatile
    private var previousLumaGrid: FloatArray? = null

    @Volatile
    private var previousLumaAges: IntArray? = null

    @Volatile
    private var previousFaceSignature: List<Pair<Float, Float>> = emptyList()

    @Volatile
    private var previousVideoTimeMs: Long = -1L

    @Volatile
    private var consecutiveEmptyFrames: Int = 0

    @Volatile
    private var consecutiveSoftCutFrames: Int = 0

    private val observationCounter = java.util.concurrent.atomic.AtomicLong(0L)

    fun resetSceneHistory() {
        previousLumaGrid = null
        previousLumaAges = null
        previousFaceSignature = emptyList()
        previousVideoTimeMs = -1L
        consecutiveEmptyFrames = 0
        consecutiveSoftCutFrames = 0
    }

    suspend fun captureAndDetect(
        hostView: View,
        stageBoundsInWindow: ComposeRect,
        videoTimeMs: Long,
    ): List<LiveFaceObservation>? =
        captureFrameSnapshot(hostView, stageBoundsInWindow, videoTimeMs)?.faces

    suspend fun captureFrameSnapshot(
        hostView: View,
        stageBoundsInWindow: ComposeRect,
        videoTimeMs: Long,
        overlayExclusionRects: List<NormalizedRect> = emptyList(),
        projectId: String = "",
        seekGeneration: Long = 0L,
    ): LiveStageFrameSnapshot? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        if (!hostView.isAttachedToWindow) return null
        if (stageBoundsInWindow.width < 48f || stageBoundsInWindow.height < 48f) return null
        if (!captureBusy.compareAndSet(false, true)) return null

        var capturedBitmap: Bitmap? = null
        var asyncNativeInFlight = false
        return try {
            val window = findWindow(hostView.context) ?: return null
            val srcRect = Rect(
                stageBoundsInWindow.left.roundToInt(),
                stageBoundsInWindow.top.roundToInt(),
                stageBoundsInWindow.right.roundToInt(),
                stageBoundsInWindow.bottom.roundToInt(),
            )
            if (srcRect.width() < 32 || srcRect.height() < 32) return null

            val targetWidth = 640
            val aspect = srcRect.height().toFloat() / srcRect.width().toFloat().coerceAtLeast(1f)
            val targetHeight = (targetWidth * aspect).roundToInt().coerceIn(180, 540)
            val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
            capturedBitmap = bitmap

            asyncNativeInFlight = true
            val copySuccess = requestWindowPixelCopy(window, srcRect, bitmap)
            asyncNativeInFlight = false
            if (!copySuccess) return null

            val lumaGrid = computeLumaGrid(bitmap, overlayExclusionRects)
            val unmaskedValues = lumaGrid.filter { !it.isNaN() }
            val lumaAverage = if (unmaskedValues.isNotEmpty()) unmaskedValues.average().toFloat() else 0.5f

            // Detector failure returns null — NEVER treat a detector error as a successful observation of 0 faces!
            asyncNativeInFlight = true
            val faces = detectFacesOnBitmap(bitmap)
            asyncNativeInFlight = false
            if (faces == null) return null
            val w = bitmap.width.toFloat().coerceAtLeast(1f)
            val h = bitmap.height.toFloat().coerceAtLeast(1f)
            val nowMs = System.currentTimeMillis()
            val observations = faces.map { face ->
                val normBox = NormalizedRect(
                    left = (face.boundingBox.left / w).coerceIn(0f, 1f),
                    top = (face.boundingBox.top / h).coerceIn(0f, 1f),
                    right = (face.boundingBox.right / w).coerceIn(0f, 1f),
                    bottom = (face.boundingBox.bottom / h).coerceIn(0f, 1f),
                )
                LiveFaceObservation(
                    trackingId = face.trackingId,
                    boundingBox = normBox,
                    mouthPoint = extractLiveMouthPoint(face, w, h, normBox),
                    headYawDeg = face.headEulerAngleY,
                    capturedAtMs = nowMs.coerceAtLeast(videoTimeMs),
                )
            }

            if (observations.isEmpty()) {
                consecutiveEmptyFrames++
            } else {
                consecutiveEmptyFrames = 0
            }

            val currentFaceSig = observations
                .sortedBy { it.boundingBox.centerX }
                .map { it.boundingBox.centerX to it.boundingBox.centerY }

            val prevGrid = previousLumaGrid
            val (lumaDiff, validCells) = if (prevGrid != null) {
                computeMaskedGridDistance(prevGrid, lumaGrid)
            } else {
                0f to unmaskedValues.size
            }
            val timeDiscontinuity = previousVideoTimeMs >= 0L &&
                abs(videoTimeMs - previousVideoTimeMs) > 2_500L
            val faceLayoutJump = detectFaceLayoutCut(previousFaceSignature, currentFaceSig)

            // Only trust luma diff if enough unmasked video cells survived overlay masking (>= 12 of 48)
            val reliableLumaSignal = validCells >= MIN_UNMASKED_CELLS
            val hardCut = reliableLumaSignal && lumaDiff >= VISUAL_CUT_LUMA_THRESHOLD
            val softCutEvidence = reliableLumaSignal && lumaDiff >= SOFT_CUT_LUMA_THRESHOLD && faceLayoutJump
            if (softCutEvidence) {
                consecutiveSoftCutFrames++
            } else {
                consecutiveSoftCutFrames = 0
            }

            val cutDetected = timeDiscontinuity || hardCut || consecutiveSoftCutFrames >= 2
            if (cutDetected) {
                consecutiveSoftCutFrames = 0
                // On real cuts, discard stale masked-cell history completely so old scene pixels never carry over
                previousLumaGrid = lumaGrid
                previousLumaAges = IntArray(lumaGrid.size) { if (lumaGrid[it].isNaN()) MAX_MASKED_CELL_AGE else 0 }
            } else {
                val (mergedGrid, mergedAges) = mergeGridWithMaxAge(prevGrid, previousLumaAges, lumaGrid)
                previousLumaGrid = mergedGrid
                previousLumaAges = mergedAges
            }
            previousFaceSignature = currentFaceSig
            previousVideoTimeMs = videoTimeMs
            val seq = observationCounter.incrementAndGet()

            LiveStageFrameSnapshot(
                faces = observations,
                visualCutDetected = cutDetected,
                cutDistance = lumaDiff,
                frameLumaAverage = lumaAverage,
                capturedAtMs = nowMs.coerceAtLeast(videoTimeMs),
                hasLiveVisionSignal = true,
                projectId = projectId,
                seekGeneration = seekGeneration,
                unmaskedSampleCount = validCells,
                emptyFrameConsecutiveCount = consecutiveEmptyFrames,
                observationSeq = seq,
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } finally {
            if (!asyncNativeInFlight) {
                runCatching { capturedBitmap?.recycle() }
            }
            captureBusy.set(false)
        }
    }

    private fun computeLumaGrid(
        bitmap: Bitmap,
        overlayExclusionRects: List<NormalizedRect> = emptyList(),
    ): FloatArray {
        val cols = 8
        val rows = 6
        val grid = FloatArray(cols * rows) { Float.NaN }
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return grid
        val startX = (w * 0.08f).toInt().coerceIn(0, w - 1)
        val endX = (w * 0.92f).toInt().coerceIn(startX + 1, w)
        val startY = (h * 0.08f).toInt().coerceIn(0, h - 1)
        val endY = (h * 0.92f).toInt().coerceIn(startY + 1, h)
        val cellW = ((endX - startX) / cols).coerceAtLeast(1)
        val cellH = ((endY - startY) / rows).coerceAtLeast(1)
        val expandedMasks = overlayExclusionRects.map { it.expand(0.025f, 0.025f) }

        var idx = 0
        for (r in 0 until rows) {
            val y = (startY + r * cellH + cellH / 2).coerceIn(0, h - 1)
            val normY = y.toFloat() / h.toFloat()
            for (c in 0 until cols) {
                val x = (startX + c * cellW + cellW / 2).coerceIn(0, w - 1)
                val normX = x.toFloat() / w.toFloat()
                val insideOverlay = expandedMasks.any { mask ->
                    normX in mask.left..mask.right && normY in mask.top..mask.bottom
                }
                if (insideOverlay) {
                    grid[idx++] = Float.NaN
                } else {
                    val px = bitmap.getPixel(x, y)
                    val red = (px shr 16) and 0xFF
                    val green = (px shr 8) and 0xFF
                    val blue = px and 0xFF
                    grid[idx++] = (0.299f * red + 0.587f * green + 0.114f * blue) / 255f
                }
            }
        }
        return grid
    }

    companion object {
        const val VISUAL_CUT_LUMA_THRESHOLD = 0.185f
        const val SOFT_CUT_LUMA_THRESHOLD = 0.115f
        const val MIN_UNMASKED_CELLS = 12
        const val CONFIRMED_EMPTY_FRAME_STREAK = 2

        fun computeGridDistance(a: FloatArray, b: FloatArray): Float =
            computeMaskedGridDistance(a, b).first

        /**
         * Compares two luma grids while ignoring any cell masked by active UI overlays (`Float.NaN`).
         * Prevents appearing/moving speech balloons from causing false PixelCopy visual cuts.
         */
        fun computeMaskedGridDistance(a: FloatArray, b: FloatArray): Pair<Float, Int> {
            if (a.isEmpty() || a.size != b.size) return 0f to 0
            var sum = 0f
            var count = 0
            for (i in a.indices) {
                val va = a[i]
                val vb = b[i]
                if (!va.isNaN() && !vb.isNaN()) {
                    sum += abs(va - vb)
                    count++
                }
            }
            return if (count == 0) 0f to 0 else (sum / count) to count
        }

        const val MAX_MASKED_CELL_AGE = 3

        fun mergeGridPreservingMasked(previous: FloatArray?, current: FloatArray): FloatArray {
            if (previous == null || previous.size != current.size) return current
            return FloatArray(current.size) { i ->
                if (current[i].isNaN()) previous[i] else current[i]
            }
        }

        /**
         * Merges masked luma cells with a strict age TTL so cells covered by a stationary balloon
         * for several frames expire to NaN instead of producing false cuts when the balloon clears.
         */
        fun mergeGridWithMaxAge(
            previous: FloatArray?,
            previousAges: IntArray?,
            current: FloatArray,
            maxAge: Int = MAX_MASKED_CELL_AGE,
        ): Pair<FloatArray, IntArray> {
            val ages = IntArray(current.size)
            if (previous == null || previous.size != current.size) {
                for (i in current.indices) {
                    ages[i] = if (current[i].isNaN()) maxAge else 0
                }
                return current to ages
            }
            val merged = FloatArray(current.size)
            for (i in current.indices) {
                if (!current[i].isNaN()) {
                    merged[i] = current[i]
                    ages[i] = 0
                } else {
                    val nextAge = (previousAges?.getOrNull(i) ?: 0) + 1
                    if (nextAge < maxAge && !previous[i].isNaN()) {
                        merged[i] = previous[i]
                        ages[i] = nextAge
                    } else {
                        merged[i] = Float.NaN
                        ages[i] = maxAge
                    }
                }
            }
            return merged to ages
        }

        fun detectFaceLayoutCut(
            previous: List<Pair<Float, Float>>,
            current: List<Pair<Float, Float>>,
        ): Boolean {
            if (previous.isEmpty() && current.isEmpty()) return false
            if (previous.isEmpty() != current.isEmpty()) return true
            if (abs(previous.size - current.size) >= 2) return true
            val minSize = minOf(previous.size, current.size)
            var maxShift = 0f
            for (i in 0 until minSize) {
                val dx = previous[i].first - current[i].first
                val dy = previous[i].second - current[i].second
                val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
                if (dist > maxShift) maxShift = dist
            }
            return maxShift >= 0.24f
        }
    }

    private suspend fun requestWindowPixelCopy(
        window: Window,
        srcRect: Rect,
        dest: Bitmap,
    ): Boolean = suspendCancellableCoroutine { cont ->
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            if (cont.isActive) cont.resume(false)
            return@suspendCancellableCoroutine
        }
        try {
            PixelCopy.request(
                window,
                srcRect,
                dest,
                { copyResult ->
                    if (cont.isActive) {
                        cont.resume(copyResult == PixelCopy.SUCCESS)
                    }
                },
                mainHandler,
            )
        } catch (_: Throwable) {
            if (cont.isActive) cont.resume(false)
        }
    }

    private suspend fun detectFacesOnBitmap(bitmap: Bitmap): List<Face>? =
        suspendCancellableCoroutine { cont ->
            val input = InputImage.fromBitmap(bitmap, 0)
            detector.process(input)
                .addOnSuccessListener { faces ->
                    if (cont.isActive) cont.resume(faces)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                }
        }

    private fun extractLiveMouthPoint(
        face: Face,
        w: Float,
        h: Float,
        normBox: NormalizedRect,
    ): NormalizedPoint {
        val mLeft = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position
        val mRight = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position
        val mBottom = face.getLandmark(FaceLandmark.MOUTH_BOTTOM)?.position
        val pts = listOfNotNull(mLeft, mRight, mBottom)
        if (pts.isNotEmpty()) {
            val mx = (pts.map { it.x }.average().toFloat() / w).coerceIn(0.02f, 0.98f)
            val my = (pts.map { it.y }.average().toFloat() / h).coerceIn(0.02f, 0.98f)
            return NormalizedPoint(mx, my)
        }
        val yawShift = (face.headEulerAngleY / 90f).coerceIn(-0.28f, 0.28f) * normBox.width
        return NormalizedPoint(
            x = (normBox.centerX + yawShift).coerceIn(normBox.left + 0.01f, normBox.right - 0.01f),
            y = (normBox.top + normBox.height * 0.72f).coerceIn(normBox.top, normBox.bottom),
        )
    }

    private tailrec fun findWindow(ctx: Context?): Window? = when (ctx) {
        is Activity -> ctx.window
        is ContextWrapper -> findWindow(ctx.baseContext)
        else -> null
    }
}
