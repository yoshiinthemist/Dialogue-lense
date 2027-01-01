package com.example.domain.audio

import com.example.data.model.DialogueEvent
import kotlin.math.max

/**
 * Live display projection queue for real-time 1× `AudioPlaybackCapture` captions.
 *
 * Because live playback audio is captured in 6-second windows and translated over the network
 * (~1.5–4s), the accurate media timestamps `[event.startTimeMs, event.endTimeMs]` stored on the
 * project timeline are already slightly in the past when the AI response arrives.
 *
 * Without live display projection, `BalloonLayoutEngine.computeLayout(project, currentTimeMs)`
 * would never render those freshly translated manga speech bubbles unless the user rewound.
 *
 * This queue keeps accurate media timestamps untouched on `project.dialogueEvents` (for seeking,
 * replaying, and SRT/VTT export) while scheduling freshly arrived live-captured cues to appear
 * immediately on screen for a comfortable reading window (`3.2s–5.8s` per line).
 */
class LiveCapturedCaptionQueue {

    data class ScheduledLiveCue(
        val event: DialogueEvent,
        val showFromWallMs: Long,
        val showUntilWallMs: Long,
    )

    private val lock = Any()
    private val queue = ArrayDeque<ScheduledLiveCue>()
    private val seenEventKeys = LinkedHashSet<String>()

    fun clear() {
        synchronized(lock) {
            queue.clear()
            seenEventKeys.clear()
        }
    }

    /**
     * Enqueues freshly translated live-captured [events] so they appear immediately starting at
     * [nowWallMs], sequenced cleanly when multiple lines arrive in one slice.
     */
    fun enqueue(
        events: List<DialogueEvent>,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        if (events.isEmpty()) return
        synchronized(lock) {
            pruneExpiredLocked(nowWallMs)
            // Keep at most the latest 4 queued items if a backlog builds up so captions stay live.
            while (queue.size > MAX_QUEUED_CUES) {
                queue.removeFirst()
            }

            var cursorWallMs = nowWallMs
            val lastScheduled = queue.lastOrNull()
            if (lastScheduled != null && lastScheduled.showUntilWallMs > nowWallMs) {
                // Allow a brief overlap or immediate handoff after the currently displayed line
                // without building more than ~4s of display queue lag.
                cursorWallMs = minOf(lastScheduled.showUntilWallMs, nowWallMs + MAX_QUEUE_DELAY_MS)
            }

            val ordered = events.sortedBy { it.startTimeMs }
            for (event in ordered) {
                val text = event.translatedText.ifBlank { event.sourceText }.trim()
                if (text.isBlank()) continue
                val dedupKey = "${event.id}|${event.startTimeMs}|${text.lowercase()}"
                if (!seenEventKeys.add(dedupKey)) continue
                while (seenEventKeys.size > 64) {
                    val first = seenEventKeys.firstOrNull() ?: break
                    seenEventKeys.remove(first)
                }

                val displayDurationMs = computeReadingDurationMs(text)
                val showFrom = cursorWallMs
                val showUntil = showFrom + displayDurationMs
                queue.addLast(
                    ScheduledLiveCue(
                        event = event,
                        showFromWallMs = showFrom,
                        showUntilWallMs = showUntil,
                    ),
                )
                // If two consecutive lines come from different speakers, let the second line enter
                // slightly earlier so rapid anime back-and-forth reads naturally like a manga panel.
                val nextStepMs = if (ordered.size > 1) {
                    (displayDurationMs * 0.65f).toLong().coerceAtLeast(1_800L)
                } else {
                    displayDurationMs
                }
                cursorWallMs = max(nowWallMs, showFrom + nextStepMs)
            }
        }
    }

    /**
     * Returns copies of currently visible live-captured cues projected onto [anchorMediaMs] so
     * `BalloonLayoutEngine` renders them with full manga styling, speaker colors, and face avoidance.
     */
    fun activeProjectedEvents(
        nowWallMs: Long = System.currentTimeMillis(),
        anchorMediaMs: Long,
        maxVisible: Int = 2,
    ): List<DialogueEvent> {
        synchronized(lock) {
            pruneExpiredLocked(nowWallMs)
            val active = queue.filter { nowWallMs in it.showFromWallMs..it.showUntilWallMs }
            if (active.isEmpty()) return emptyList()
            val chosen = active.takeLast(maxVisible.coerceAtLeast(1))
            val safeAnchor = anchorMediaMs.coerceAtLeast(0L)
            return chosen.map { item ->
                val remainingMs = (item.showUntilWallMs - nowWallMs).coerceIn(400L, MAX_DISPLAY_DURATION_MS)
                val elapsedMs = (nowWallMs - item.showFromWallMs).coerceAtLeast(0L)
                item.event.copy(
                    startTimeMs = (safeAnchor - elapsedMs.coerceAtMost(600L)).coerceAtLeast(0L),
                    endTimeMs = safeAnchor + remainingMs,
                )
            }
        }
    }

    fun hasActiveOrPending(nowWallMs: Long = System.currentTimeMillis()): Boolean {
        synchronized(lock) {
            pruneExpiredLocked(nowWallMs)
            return queue.isNotEmpty()
        }
    }

    private fun pruneExpiredLocked(nowWallMs: Long) {
        while (queue.isNotEmpty() && queue.first().showUntilWallMs < nowWallMs) {
            queue.removeFirst()
        }
    }

    companion object {
        private const val MIN_DISPLAY_DURATION_MS = 3_200L
        private const val MAX_DISPLAY_DURATION_MS = 5_800L
        private const val MAX_QUEUE_DELAY_MS = 3_600L
        private const val MAX_QUEUED_CUES = 4

        internal fun computeReadingDurationMs(text: String): Long {
            val charCount = text.trim().length
            val estimated = 2_200L + (charCount * 55L)
            return estimated.coerceIn(MIN_DISPLAY_DURATION_MS, MAX_DISPLAY_DURATION_MS)
        }
    }
}
