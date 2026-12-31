package com.example.data.ai

import com.example.data.model.DialogueEvent
import com.example.data.model.GlossaryEntry

enum class TranslationProvider(val label: String) {
    GEMINI("Gemini"),
    OPENAI_FALLBACK("OpenAI Fallback"),
    ML_KIT_OFFLINE("ML Kit Offline"),
    PAUSED("Paused"),
}

data class SubtitleFallbackPolicy(
    val openAiFallbackEnabled: Boolean = false,
    val backendUrl: String = "",
    val spendingCapUsd: Double = 2.0,
    val initialSpentUsd: Double = 0.0,
)

sealed interface SubtitleBatchExecutionOutcome {
    val providerUsed: TranslationProvider
    val translatedCount: Int
    val spendSnapshot: OpenAiBackendSpendSnapshot?

    data class Completed(
        override val providerUsed: TranslationProvider,
        override val translatedCount: Int,
        override val spendSnapshot: OpenAiBackendSpendSnapshot? = null,
        val statusMessage: String? = null,
    ) : SubtitleBatchExecutionOutcome

    data class Paused(
        override val providerUsed: TranslationProvider,
        override val translatedCount: Int,
        val remainingUnfinishedCount: Int,
        val message: String,
        override val spendSnapshot: OpenAiBackendSpendSnapshot? = null,
        val capReached: Boolean = false,
    ) : SubtitleBatchExecutionOutcome

    data class FailedOrCancelled(
        override val providerUsed: TranslationProvider,
        override val translatedCount: Int,
        val message: String,
        override val spendSnapshot: OpenAiBackendSpendSnapshot? = null,
    ) : SubtitleBatchExecutionOutcome
}

/**
 * Coordinates subtitle text translation across Gemini (with binary chunk-splitting on
 * [OutputLimitTruncatedException]) and optional spend-capped backend OpenAI fallback
 * strictly when Gemini quota is exhausted.
 */
class SubtitleFallbackOrchestrator(
    private val openAiBackendClient: OpenAiFallbackBackendClient,
) {

    suspend fun translateSubtitleBatches(
        events: List<DialogueEvent>,
        sourceLanguage: String,
        targetLanguage: String,
        glossary: List<GlossaryEntry>,
        policy: SubtitleFallbackPolicy,
        initialBatchSize: Int = 12,
        startPreferLite: Boolean = false,
        canContinue: () -> Boolean = { true },
        onProviderUpdate: (TranslationProvider, String?) -> Unit = { _, _ -> },
        onProgress: (completedCount: Int, totalCount: Int, provider: TranslationProvider) -> Unit = { _, _, _ -> },
        onGeminiQuotaExhausted: () -> Unit = {},
        geminiTranslateBatch: suspend (
            chunk: List<DialogueEvent>,
            priorContext: List<DialogueEvent>,
            preferLite: Boolean,
        ) -> Result<List<AiTranslatedLine>>,
        onBatchTranslated: suspend (
            chunk: List<DialogueEvent>,
            lines: List<AiTranslatedLine>,
            provider: TranslationProvider,
        ) -> Unit,
    ): SubtitleBatchExecutionOutcome {
        val unfinished = OpenAiFallbackBackendClient.filterUnfinishedSubtitleEvents(events)
        if (unfinished.isEmpty()) {
            return SubtitleBatchExecutionOutcome.Completed(
                providerUsed = TranslationProvider.GEMINI,
                translatedCount = 0,
            )
        }

        val translatedById = mutableMapOf<String, AiTranslatedLine>()
        var offset = 0
        var currentBatchSize = initialBatchSize.coerceIn(1, 24)
        var preferLite = startPreferLite
        var geminiQuotaHit = false
        var activeProvider = TranslationProvider.GEMINI
        var lastErrorMessage: String? = null
        var failedChunkCount = 0

        while (offset < unfinished.size && !geminiQuotaHit) {
            if (!canContinue()) {
                return SubtitleBatchExecutionOutcome.FailedOrCancelled(
                    providerUsed = activeProvider,
                    translatedCount = translatedById.size,
                    message = "Translation cancelled.",
                )
            }

            val end = minOf(offset + currentBatchSize, unfinished.size)
            val chunk = unfinished.subList(offset, end)
            val priorContext = if (offset > 0) {
                unfinished.subList(maxOf(0, offset - 3), offset).map { prev ->
                    val tr = translatedById[prev.id]?.naturalTranslation
                    if (!tr.isNullOrBlank()) prev.copy(translatedText = tr) else prev
                }
            } else {
                emptyList()
            }

            var res = geminiTranslateBatch(chunk, priorContext, preferLite)
            if (res.isFailure && TranslationAiService.isOutputLimitTruncatedError(res.exceptionOrNull())) {
                if (chunk.size > 1) {
                    currentBatchSize = (chunk.size / 2).coerceAtLeast(1)
                    // Retry the exact same offset with half chunk size on Gemini; do NOT switch to OpenAI.
                    continue
                }
                // Even a 1-line chunk exceeded output tokens; skip without tripping OpenAI fallback.
                failedChunkCount++
                lastErrorMessage = res.exceptionOrNull()?.message
                offset = end
                continue
            }

            if (res.isFailure &&
                TranslationAiService.isQuotaOrCreditExhaustedError(res.exceptionOrNull()) &&
                !preferLite
            ) {
                preferLite = true
                onProviderUpdate(
                    TranslationProvider.GEMINI,
                    "Best model credits depleted — switching to Flash-Lite...",
                )
                res = geminiTranslateBatch(chunk, priorContext, true)
                if (res.isFailure && TranslationAiService.isOutputLimitTruncatedError(res.exceptionOrNull())) {
                    if (chunk.size > 1) {
                        currentBatchSize = (chunk.size / 2).coerceAtLeast(1)
                        continue
                    }
                    failedChunkCount++
                    lastErrorMessage = res.exceptionOrNull()?.message
                    offset = end
                    continue
                }
            }

            if (res.isFailure && TranslationAiService.isQuotaOrCreditExhaustedError(res.exceptionOrNull())) {
                geminiQuotaHit = true
                onGeminiQuotaExhausted()
                break
            }

            val err = res.exceptionOrNull()
            if (res.isFailure) {
                if (err is ScoutHeartbeatService.ScoutExecutionGatedException) {
                    return SubtitleBatchExecutionOutcome.FailedOrCancelled(
                        providerUsed = activeProvider,
                        translatedCount = translatedById.size,
                        message = err.message ?: "Translation halted.",
                    )
                }
                // Missing/invalid Gemini key: immediately fall through to OpenAI if enabled, else report error
                if (TranslationAiService.isAuthOrKeyError(err)) {
                    if (policy.openAiFallbackEnabled && openAiBackendClient.isFallbackTargetAvailable(policy.backendUrl)) {
                        geminiQuotaHit = true
                        break
                    }
                    return SubtitleBatchExecutionOutcome.FailedOrCancelled(
                        providerUsed = activeProvider,
                        translatedCount = translatedById.size,
                        message = err?.message ?: "Gemini API key not configured.",
                    )
                }
                failedChunkCount++
                lastErrorMessage = err?.message
                offset = end
                continue
            }

            val lines = res.getOrNull().orEmpty()
            lines.forEach { translatedById[it.id] = it }
            if (lines.isNotEmpty()) {
                onBatchTranslated(chunk, lines, TranslationProvider.GEMINI)
            }
            offset = end
            onProgress(offset, unfinished.size, TranslationProvider.GEMINI)
        }

        if (!geminiQuotaHit) {
            if (failedChunkCount > 0 && translatedById.isEmpty()) {
                return SubtitleBatchExecutionOutcome.FailedOrCancelled(
                    providerUsed = TranslationProvider.GEMINI,
                    translatedCount = 0,
                    message = lastErrorMessage ?: "Gemini translation failed for all chunks.",
                )
            }
            return SubtitleBatchExecutionOutcome.Completed(
                providerUsed = TranslationProvider.GEMINI,
                translatedCount = translatedById.size,
                statusMessage = if (failedChunkCount > 0) {
                    "Translated ${translatedById.size}/${unfinished.size} lines ($failedChunkCount chunk(s) failed)."
                } else {
                    null
                },
            )
        }

        val remainingUnfinished = OpenAiFallbackBackendClient.filterUnfinishedSubtitleEvents(
            unfinished.filter { it.id !in translatedById }
        )
        if (remainingUnfinished.isEmpty()) {
            return SubtitleBatchExecutionOutcome.Completed(
                providerUsed = TranslationProvider.GEMINI,
                translatedCount = translatedById.size,
            )
        }

        if (!policy.openAiFallbackEnabled) {
            val msg = "Gemini quota exhausted. OpenAI fallback is off by default — keeping ${translatedById.size} completed lines."
            onProviderUpdate(TranslationProvider.PAUSED, msg)
            return SubtitleBatchExecutionOutcome.Paused(
                providerUsed = TranslationProvider.PAUSED,
                translatedCount = translatedById.size,
                remainingUnfinishedCount = remainingUnfinished.size,
                message = msg,
            )
        }

        if (!openAiBackendClient.isFallbackTargetAvailable(policy.backendUrl)) {
            val msg = "OpenAI fallback backend isn't configured. Pausing remaining translation and keeping completed captions."
            onProviderUpdate(TranslationProvider.PAUSED, msg)
            return SubtitleBatchExecutionOutcome.Paused(
                providerUsed = TranslationProvider.PAUSED,
                translatedCount = translatedById.size,
                remainingUnfinishedCount = remainingUnfinished.size,
                message = msg,
            )
        }

        val normalizedBackendUrl = OpenAiFallbackBackendClient.normalizeAndValidateBackendUrl(policy.backendUrl).orEmpty()
        activeProvider = TranslationProvider.OPENAI_FALLBACK
        onProviderUpdate(TranslationProvider.OPENAI_FALLBACK, "Using OpenAI fallback.")

        var lastSpendSnapshot: OpenAiBackendSpendSnapshot? = null
        var cumulativeSpentUsd = policy.initialSpentUsd.coerceAtLeast(0.0)
        var openAiOffset = 0
        val openAiBatchSize = 12
        while (openAiOffset < remainingUnfinished.size) {
            if (!canContinue()) {
                return SubtitleBatchExecutionOutcome.Paused(
                    providerUsed = TranslationProvider.PAUSED,
                    translatedCount = translatedById.size,
                    remainingUnfinishedCount = remainingUnfinished.size - openAiOffset,
                    message = "OpenAI fallback paused; completed captions preserved.",
                    spendSnapshot = lastSpendSnapshot,
                )
            }
            val batchEnd = minOf(openAiOffset + openAiBatchSize, remainingUnfinished.size)
            val batch = remainingUnfinished.subList(openAiOffset, batchEnd)
            val priorContext = if (offset + openAiOffset > 0) {
                val combinedPrior = unfinished.subList(
                    maxOf(0, offset + openAiOffset - 3),
                    offset + openAiOffset,
                )
                combinedPrior.map { prev ->
                    val tr = translatedById[prev.id]?.naturalTranslation
                    if (!tr.isNullOrBlank()) prev.copy(translatedText = tr) else prev
                }
            } else {
                emptyList()
            }

            when (
                val outcome = openAiBackendClient.translateUnfinishedLines(
                    backendUrl = normalizedBackendUrl,
                    events = batch,
                    sourceLanguage = sourceLanguage,
                    targetLanguage = targetLanguage,
                    glossary = glossary,
                    priorContextLines = priorContext,
                    capUsd = policy.spendingCapUsd,
                    currentSpentUsd = cumulativeSpentUsd,
                )
            ) {
                is OpenAiFallbackOutcome.Success -> {
                    lastSpendSnapshot = outcome.spend
                    cumulativeSpentUsd = outcome.spend.spentUsd
                    outcome.lines.forEach { translatedById[it.id] = it }
                    if (outcome.lines.isNotEmpty()) {
                        onBatchTranslated(batch, outcome.lines, TranslationProvider.OPENAI_FALLBACK)
                    }
                    openAiOffset = batchEnd
                    onProgress(
                        offset + openAiOffset,
                        unfinished.size,
                        TranslationProvider.OPENAI_FALLBACK,
                    )
                }
                is OpenAiFallbackOutcome.SpendingCapReached -> {
                    lastSpendSnapshot = outcome.spend
                    onProviderUpdate(TranslationProvider.PAUSED, outcome.reason)
                    return SubtitleBatchExecutionOutcome.Paused(
                        providerUsed = TranslationProvider.PAUSED,
                        translatedCount = translatedById.size,
                        remainingUnfinishedCount = remainingUnfinished.size - openAiOffset,
                        message = outcome.reason,
                        spendSnapshot = outcome.spend,
                        capReached = true,
                    )
                }
                is OpenAiFallbackOutcome.Unconfigured -> {
                    lastSpendSnapshot = outcome.spend
                    onProviderUpdate(TranslationProvider.PAUSED, outcome.reason)
                    return SubtitleBatchExecutionOutcome.Paused(
                        providerUsed = TranslationProvider.PAUSED,
                        translatedCount = translatedById.size,
                        remainingUnfinishedCount = remainingUnfinished.size - openAiOffset,
                        message = outcome.reason,
                        spendSnapshot = outcome.spend,
                    )
                }
                is OpenAiFallbackOutcome.Unauthorized -> {
                    onProviderUpdate(TranslationProvider.PAUSED, outcome.reason)
                    return SubtitleBatchExecutionOutcome.Paused(
                        providerUsed = TranslationProvider.PAUSED,
                        translatedCount = translatedById.size,
                        remainingUnfinishedCount = remainingUnfinished.size - openAiOffset,
                        message = outcome.reason,
                        spendSnapshot = lastSpendSnapshot,
                    )
                }
                is OpenAiFallbackOutcome.Error -> {
                    onProviderUpdate(TranslationProvider.PAUSED, outcome.reason)
                    return SubtitleBatchExecutionOutcome.Paused(
                        providerUsed = TranslationProvider.PAUSED,
                        translatedCount = translatedById.size,
                        remainingUnfinishedCount = remainingUnfinished.size - openAiOffset,
                        message = outcome.reason,
                        spendSnapshot = lastSpendSnapshot,
                    )
                }
            }
        }

        return SubtitleBatchExecutionOutcome.Completed(
            providerUsed = TranslationProvider.OPENAI_FALLBACK,
            translatedCount = translatedById.size,
            spendSnapshot = lastSpendSnapshot,
            statusMessage = "Using OpenAI fallback.",
        )
    }
}
