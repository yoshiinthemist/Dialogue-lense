package com.example.data.ai

import com.example.data.model.DialogueEvent
import com.example.data.model.DialogueType
import com.example.data.model.GlossaryEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

data class OpenAiBackendSpendSnapshot(
    val configured: Boolean = false,
    val model: String = OpenAiFallbackBackendClient.DEFAULT_OPENAI_MODEL,
    val capUsd: Double = 2.0,
    val spentUsd: Double = 0.0,
    val remainingUsd: Double = 2.0,
    val requestCount: Int = 0,
    val capReached: Boolean = false,
    val viaSecretsKey: Boolean = false,
)

sealed interface OpenAiStatusOutcome {
    data class Success(val status: OpenAiBackendSpendSnapshot) : OpenAiStatusOutcome
    data class Unauthorized(val reason: String) : OpenAiStatusOutcome
    data class Error(val reason: String) : OpenAiStatusOutcome
}

sealed interface OpenAiFallbackOutcome {
    data class Success(
        val lines: List<AiTranslatedLine>,
        val model: String,
        val spend: OpenAiBackendSpendSnapshot,
    ) : OpenAiFallbackOutcome

    data class Unconfigured(
        val reason: String,
        val spend: OpenAiBackendSpendSnapshot? = null,
    ) : OpenAiFallbackOutcome

    data class SpendingCapReached(
        val reason: String,
        val spend: OpenAiBackendSpendSnapshot,
    ) : OpenAiFallbackOutcome

    data class Unauthorized(val reason: String) : OpenAiFallbackOutcome
    data class Error(val reason: String) : OpenAiFallbackOutcome
}

sealed interface OpenAiAudioTranscriptionOutcome {
    data class Success(
        val cues: List<AiTranscribedCue>,
        val model: String,
        val spend: OpenAiBackendSpendSnapshot,
        val usedTranslation: Boolean,
        val detectedLanguageCode: String = "",
    ) : OpenAiAudioTranscriptionOutcome

    data class Unconfigured(
        val reason: String,
        val spend: OpenAiBackendSpendSnapshot? = null,
    ) : OpenAiAudioTranscriptionOutcome

    data class SpendingCapReached(
        val reason: String,
        val spend: OpenAiBackendSpendSnapshot,
    ) : OpenAiAudioTranscriptionOutcome

    data class Unauthorized(val reason: String) : OpenAiAudioTranscriptionOutcome
    data class Error(val reason: String) : OpenAiAudioTranscriptionOutcome
}

/**
 * Fallback translation and audio ASR client supporting:
 * 1. Authenticated user backend URL (`/api/ai/openai-fallback/translate`) when configured, OR
 * 2. Official OpenAI Responses API (`https://api.openai.com/v1/responses`) and Audio Transcriptions API
 *    (`https://api.openai.com/v1/audio/transcriptions`) authenticated via `BuildConfig.OPENAI_API_KEY`
 *    injected from AI Studio Secrets (`.env` / `.env.example`), strictly spend-capped.
 */
class OpenAiFallbackBackendClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val secretsApiKeyProvider: () -> String = { "" },
    private val directResponsesEndpoint: String = OFFICIAL_OPENAI_RESPONSES_URL,
    private val directModel: String = DEFAULT_OPENAI_MODEL,
    private val directTranscriptionsEndpoint: String = OFFICIAL_OPENAI_TRANSCRIPTIONS_URL,
    private val directTranscriptionModel: String = DEFAULT_OPENAI_TRANSCRIPTION_MODEL,
) {

    fun hasUsableSecretsKey(): Boolean = isUsableSecret(secretsApiKeyProvider())

    fun isFallbackTargetAvailable(backendUrl: String): Boolean =
        normalizeAndValidateBackendUrl(backendUrl) != null || hasUsableSecretsKey()

    suspend fun fetchStatus(
        backendUrl: String,
        localSpentUsd: Double = 0.0,
        localCapUsd: Double = 2.0,
    ): OpenAiStatusOutcome = withContext(Dispatchers.IO) {
        val baseUrl = normalizeAndValidateBackendUrl(backendUrl)
        if (baseUrl != null) {
            val request = Request.Builder()
                .url("$baseUrl/api/ai/openai-fallback/status")
                .get()
                .build()
            return@withContext executeStatusRequest(request)
        }
        if (hasUsableSecretsKey()) {
            val cap = if (localCapUsd.isFinite()) localCapUsd.coerceIn(0.0, 100.0) else 2.0
            val spent = if (localSpentUsd.isFinite() && localSpentUsd >= 0.0) localSpentUsd else 0.0
            return@withContext OpenAiStatusOutcome.Success(
                OpenAiBackendSpendSnapshot(
                    configured = true,
                    model = directModel,
                    capUsd = cap,
                    spentUsd = spent,
                    remainingUsd = (cap - spent).coerceAtLeast(0.0),
                    capReached = cap <= 0.0 || spent >= cap - 1e-9,
                    viaSecretsKey = true,
                )
            )
        }
        OpenAiStatusOutcome.Error(
            "Configure an https:// backend URL or add OPENAI_API_KEY in AI Studio Secrets."
        )
    }

    suspend fun updateSpendingCap(
        backendUrl: String,
        capUsd: Double,
        localSpentUsd: Double = 0.0,
    ): OpenAiStatusOutcome = withContext(Dispatchers.IO) {
        val safeCap = if (capUsd.isFinite()) capUsd.coerceIn(0.0, 100.0) else 2.0
        val baseUrl = normalizeAndValidateBackendUrl(backendUrl)
        if (baseUrl != null) {
            val payload = JSONObject().put("capUsd", safeCap).toString()
            val request = Request.Builder()
                .url("$baseUrl/api/ai/openai-fallback/cap")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            return@withContext executeStatusRequest(request)
        }
        if (hasUsableSecretsKey()) {
            val spent = if (localSpentUsd.isFinite() && localSpentUsd >= 0.0) localSpentUsd else 0.0
            return@withContext OpenAiStatusOutcome.Success(
                OpenAiBackendSpendSnapshot(
                    configured = true,
                    model = directModel,
                    capUsd = safeCap,
                    spentUsd = spent,
                    remainingUsd = (safeCap - spent).coerceAtLeast(0.0),
                    capReached = safeCap <= 0.0 || spent >= safeCap - 1e-9,
                    viaSecretsKey = true,
                )
            )
        }
        OpenAiStatusOutcome.Error(
            "Invalid backend URL. Use https:// (or configure OPENAI_API_KEY in AI Studio Secrets)."
        )
    }

    suspend fun translateUnfinishedLines(
        backendUrl: String,
        events: List<DialogueEvent>,
        sourceLanguage: String,
        targetLanguage: String,
        glossary: List<GlossaryEntry> = emptyList(),
        priorContextLines: List<DialogueEvent> = emptyList(),
        capUsd: Double? = null,
        currentSpentUsd: Double = 0.0,
    ): OpenAiFallbackOutcome = withContext(Dispatchers.IO) {
        val baseUrl = normalizeAndValidateBackendUrl(backendUrl)
        val secretKey = secretsApiKeyProvider().trim()
        val useSecretsDirect = baseUrl == null && isUsableSecret(secretKey)
        if (baseUrl == null && !useSecretsDirect) {
            return@withContext OpenAiFallbackOutcome.Unconfigured(
                reason = "OpenAI fallback backend isn't configured."
            )
        }

        val unfinished = filterUnfinishedSubtitleEvents(events)
        if (unfinished.isEmpty()) {
            return@withContext OpenAiFallbackOutcome.Success(
                lines = emptyList(),
                model = directModel,
                spend = OpenAiBackendSpendSnapshot(
                    configured = true,
                    model = directModel,
                    capUsd = capUsd ?: 2.0,
                    spentUsd = currentSpentUsd,
                    remainingUsd = ((capUsd ?: 2.0) - currentSpentUsd).coerceAtLeast(0.0),
                    viaSecretsKey = useSecretsDirect,
                ),
            )
        }

        if (baseUrl != null) {
            return@withContext executeBackendTranslate(
                baseUrl = baseUrl,
                unfinished = unfinished,
                sourceLanguage = sourceLanguage,
                targetLanguage = targetLanguage,
                glossary = glossary,
                priorContextLines = priorContextLines,
                capUsd = capUsd,
            )
        }

        executeDirectOpenAiResponsesTranslate(
            apiKey = secretKey,
            unfinished = unfinished,
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            glossary = glossary,
            priorContextLines = priorContextLines,
            capUsd = capUsd,
            currentSpentUsd = currentSpentUsd,
        )
    }

    suspend fun transcribeAudioChunk(
        audioBytes: ByteArray,
        audioMimeType: String,
        chunkStartMs: Long,
        chunkDurationMs: Long,
        sourceLanguage: String,
        targetLanguage: String,
        glossary: List<GlossaryEntry> = emptyList(),
        priorContextLines: List<String> = emptyList(),
        capUsd: Double? = null,
        currentSpentUsd: Double = 0.0,
    ): OpenAiAudioTranscriptionOutcome = withContext(Dispatchers.IO) {
        val secretKey = secretsApiKeyProvider().trim()
        if (!isUsableSecret(secretKey)) {
            return@withContext OpenAiAudioTranscriptionOutcome.Unconfigured(
                reason = "Add OPENAI_API_KEY in AI Studio Secrets to enable OpenAI audio transcription fallback."
            )
        }
        if (audioBytes.size < 256) {
            return@withContext OpenAiAudioTranscriptionOutcome.Error("Audio slice too small to transcribe.")
        }
        val effectiveCap = (capUsd?.takeIf { it.isFinite() } ?: 2.0).coerceIn(0.0, 100.0)
        val safeSpent = if (currentSpentUsd.isFinite() && currentSpentUsd >= 0.0) currentSpentUsd else 0.0
        val estMinutes = (chunkDurationMs.coerceAtLeast(15_000L) / 60_000.0)
        val estWhisperCost = estMinutes * WHISPER_USD_PER_MINUTE
        if (effectiveCap <= 0.0 || safeSpent + estWhisperCost > effectiveCap + 1e-9) {
            return@withContext OpenAiAudioTranscriptionOutcome.SpendingCapReached(
                reason = String.format(
                    java.util.Locale.US,
                    "OpenAI fallback spending cap ($%.2f) reached. Pausing audio fallback.",
                    effectiveCap,
                ),
                spend = OpenAiBackendSpendSnapshot(
                    configured = true,
                    model = directTranscriptionModel,
                    capUsd = effectiveCap,
                    spentUsd = safeSpent,
                    remainingUsd = (effectiveCap - safeSpent).coerceAtLeast(0.0),
                    capReached = true,
                    viaSecretsKey = true,
                ),
            )
        }

        val cleanMime = audioMimeType.substringBefore(';').trim().ifBlank { "audio/wav" }
        val fileExt = audioExtensionForMime(cleanMime)
        val isoLang = mapLanguageToIso6391(sourceLanguage)
        val promptHint = buildString {
            val gTerms = glossary.take(8).mapNotNull { it.term.trim().takeIf { t -> t.isNotEmpty() } }
            if (gTerms.isNotEmpty()) append(gTerms.joinToString(", "))
            val tail = priorContextLines.takeLast(2).joinToString(" ").trim()
            if (tail.isNotEmpty()) {
                if (isNotEmpty()) append(". ")
                append(tail.take(120))
            }
        }.take(200)

        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "slice.$fileExt",
                audioBytes.toRequestBody(cleanMime.toMediaType()),
            )
            .addFormDataPart("model", directTranscriptionModel)
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("timestamp_granularities[]", "segment")
            .apply {
                if (!isoLang.isNullOrBlank()) {
                    addFormDataPart("language", isoLang)
                }
                if (promptHint.isNotBlank()) {
                    addFormDataPart("prompt", promptHint)
                }
            }
            .build()

        val request = Request.Builder()
            .url(directTranscriptionsEndpoint)
            .addHeader("Authorization", "Bearer $secretKey")
            .post(multipart)
            .build()

        val rawCues: List<AiTranscribedCue>
        val detectedLang: String
        var updatedSpent = safeSpent
        try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val root = runCatching { JSONObject(rawBody) }.getOrNull()
                val apiErr = root?.optJSONObject("error")
                val errMsg = apiErr?.optString("message", "").orEmpty().trim()
                val errCode = apiErr?.optString("code", "").orEmpty().trim().lowercase()
                when (response.code) {
                    in 200..299 -> {
                        if (root == null) {
                            return@withContext OpenAiAudioTranscriptionOutcome.Error(
                                "OpenAI Whisper returned malformed JSON."
                            )
                        }
                        detectedLang = root.optString("language", "").trim()
                        val reportedDurSec = root.optDouble(
                            "duration",
                            (chunkDurationMs.coerceAtLeast(1_000L) / 1000.0),
                        ).let { if (it.isFinite() && it > 0.0) it else (chunkDurationMs.coerceAtLeast(1_000L) / 1000.0) }
                        updatedSpent += (reportedDurSec / 60.0) * WHISPER_USD_PER_MINUTE
                        rawCues = parseWhisperVerboseSegments(
                            root = root,
                            chunkStartMs = chunkStartMs,
                            chunkDurationMs = chunkDurationMs,
                        )
                    }
                    401, 403 -> return@withContext OpenAiAudioTranscriptionOutcome.Unauthorized(
                        errMsg.ifBlank { "OpenAI API key in Secrets was rejected (HTTP ${response.code})." }
                    )
                    429 -> {
                        val quotaExhausted = errCode.contains("insufficient_quota") ||
                            errMsg.contains("quota", ignoreCase = true) ||
                            errMsg.contains("billing", ignoreCase = true)
                        return@withContext OpenAiAudioTranscriptionOutcome.Error(
                            if (quotaExhausted) {
                                "OpenAI API quota/billing is exhausted for the configured Secrets key."
                            } else {
                                errMsg.ifBlank { "OpenAI rate limit exceeded (429)." }
                            }
                        )
                    }
                    else -> return@withContext OpenAiAudioTranscriptionOutcome.Error(
                        errMsg.ifBlank { "OpenAI Whisper failed (HTTP ${response.code})." }
                    )
                }
            }
        } catch (ioe: IOException) {
            return@withContext OpenAiAudioTranscriptionOutcome.Error(
                "Could not reach OpenAI Audio API: ${ioe.localizedMessage ?: "network error"}"
            )
        } catch (e: Exception) {
            return@withContext OpenAiAudioTranscriptionOutcome.Error(
                e.localizedMessage ?: "OpenAI Audio API request failed."
            )
        }

        if (rawCues.isEmpty()) {
            return@withContext OpenAiAudioTranscriptionOutcome.Success(
                cues = emptyList(),
                model = directTranscriptionModel,
                spend = OpenAiBackendSpendSnapshot(
                    configured = true,
                    model = directTranscriptionModel,
                    capUsd = effectiveCap,
                    spentUsd = updatedSpent,
                    remainingUsd = (effectiveCap - updatedSpent).coerceAtLeast(0.0),
                    requestCount = 1,
                    capReached = updatedSpent >= effectiveCap - 1e-9,
                    viaSecretsKey = true,
                ),
                usedTranslation = false,
                detectedLanguageCode = detectedLang,
            )
        }

        val targetIso = mapLanguageToIso6391(targetLanguage)
        val sameLanguage = !targetIso.isNullOrBlank() && (
            targetIso.equals(detectedLang, ignoreCase = true) ||
                targetIso.equals(isoLang, ignoreCase = true) ||
                targetIso.equals(mapLanguageToIso6391(detectedLang), ignoreCase = true)
            )

        if (sameLanguage) {
            val localized = rawCues.map { c -> c.copy(naturalTranslation = c.sourceText) }
            return@withContext OpenAiAudioTranscriptionOutcome.Success(
                cues = localized,
                model = directTranscriptionModel,
                spend = OpenAiBackendSpendSnapshot(
                    configured = true,
                    model = directTranscriptionModel,
                    capUsd = effectiveCap,
                    spentUsd = updatedSpent,
                    remainingUsd = (effectiveCap - updatedSpent).coerceAtLeast(0.0),
                    requestCount = 1,
                    capReached = updatedSpent >= effectiveCap - 1e-9,
                    viaSecretsKey = true,
                ),
                usedTranslation = false,
                detectedLanguageCode = detectedLang,
            )
        }

        val nonEnglishIndexed = rawCues.mapIndexedNotNull { idx, cue ->
            if (LanguageDetectionHelper.shouldSkipTranslation(cue.sourceText, targetLanguage)) {
                null
            } else {
                idx to cue
            }
        }
        if (nonEnglishIndexed.isEmpty()) {
            return@withContext OpenAiAudioTranscriptionOutcome.Success(
                cues = rawCues.map { it.copy(naturalTranslation = it.sourceText) },
                model = directTranscriptionModel,
                spend = OpenAiBackendSpendSnapshot(
                    configured = true,
                    model = directTranscriptionModel,
                    capUsd = effectiveCap,
                    spentUsd = updatedSpent,
                    remainingUsd = (effectiveCap - updatedSpent).coerceAtLeast(0.0),
                    requestCount = 1,
                    capReached = updatedSpent >= effectiveCap - 1e-9,
                    viaSecretsKey = true,
                ),
                usedTranslation = false,
                detectedLanguageCode = detectedLang.ifBlank { "en" },
            )
        }

        val syntheticEvents = nonEnglishIndexed.map { (idx, cue) ->
            DialogueEvent(
                id = "whisper_$idx",
                startTimeMs = cue.startMs,
                endTimeMs = cue.endMs,
                sourceText = cue.sourceText,
                translatedText = "",
                speakerId = null,
                speakerConfidence = 0.5f,
                faceTrackId = null,
                faceConfidence = 0f,
                shotId = "shot_1",
                needsTranslation = true,
            )
        }
        val syntheticPrior = priorContextLines.takeLast(4).mapIndexed { idx, line ->
            DialogueEvent(
                id = "prior_$idx",
                startTimeMs = 0L,
                endTimeMs = 0L,
                sourceText = line,
                translatedText = line,
                speakerId = null,
                speakerConfidence = 0.5f,
                faceTrackId = null,
                faceConfidence = 0f,
                shotId = "shot_1",
            )
        }
        val effectiveSrc = detectedLang.ifBlank { sourceLanguage }.ifBlank { "Auto-Detect" }
        val trOutcome = executeDirectOpenAiResponsesTranslate(
            apiKey = secretKey,
            unfinished = syntheticEvents,
            sourceLanguage = effectiveSrc,
            targetLanguage = targetLanguage,
            glossary = glossary,
            priorContextLines = syntheticPrior,
            capUsd = effectiveCap,
            currentSpentUsd = updatedSpent,
        )
        return@withContext when (trOutcome) {
            is OpenAiFallbackOutcome.Success -> {
                val byId = trOutcome.lines.associateBy { it.id }
                val merged = rawCues.mapIndexed { idx, cue ->
                    if (LanguageDetectionHelper.shouldSkipTranslation(cue.sourceText, targetLanguage)) {
                        cue.copy(naturalTranslation = cue.sourceText)
                    } else {
                        val tr = byId["whisper_$idx"]
                        if (tr != null && tr.naturalTranslation.isNotBlank()) {
                            cue.copy(
                                naturalTranslation = tr.naturalTranslation,
                                literalTranslation = tr.literalTranslation,
                                romanization = tr.romanization,
                                culturalNote = tr.culturalNote,
                                contextReason = tr.contextReason,
                            )
                        } else {
                            cue
                        }
                    }
                }
                OpenAiAudioTranscriptionOutcome.Success(
                    cues = merged,
                    model = "$directTranscriptionModel + ${trOutcome.model}",
                    spend = trOutcome.spend.copy(requestCount = 2),
                    usedTranslation = true,
                    detectedLanguageCode = detectedLang,
                )
            }
            else -> {
                // Always return verified Whisper source captions even if translation budget/request fails
                OpenAiAudioTranscriptionOutcome.Success(
                    cues = rawCues,
                    model = directTranscriptionModel,
                    spend = OpenAiBackendSpendSnapshot(
                        configured = true,
                        model = directTranscriptionModel,
                        capUsd = effectiveCap,
                        spentUsd = updatedSpent,
                        remainingUsd = (effectiveCap - updatedSpent).coerceAtLeast(0.0),
                        requestCount = 1,
                        capReached = updatedSpent >= effectiveCap - 1e-9,
                        viaSecretsKey = true,
                    ),
                    usedTranslation = false,
                    detectedLanguageCode = detectedLang,
                )
            }
        }
    }

    private fun executeBackendTranslate(
        baseUrl: String,
        unfinished: List<DialogueEvent>,
        sourceLanguage: String,
        targetLanguage: String,
        glossary: List<GlossaryEntry>,
        priorContextLines: List<DialogueEvent>,
        capUsd: Double?,
    ): OpenAiFallbackOutcome {
        val payloadJson = buildTranslateRequestJson(
            unfinishedEvents = unfinished,
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            glossary = glossary,
            priorContextLines = priorContextLines,
            capUsd = capUsd,
        )
        val request = Request.Builder()
            .url("$baseUrl/api/ai/openai-fallback/translate")
            .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val root = runCatching { JSONObject(rawBody) }.getOrNull()
                val errMsg = root?.optString("error", "").orEmpty().trim()
                val errCode = root?.optString("code", "").orEmpty().trim().lowercase()
                val spendObj = root?.optJSONObject("spend")?.let(::parseSpendSnapshot)

                when (response.code) {
                    in 200..299 -> {
                        if (root == null) {
                            return OpenAiFallbackOutcome.Error(
                                "OpenAI fallback backend returned an invalid response."
                            )
                        }
                        val parsedLines = parseTranslatedLines(
                            root = root,
                            originalEvents = unfinished,
                            sourceLanguage = sourceLanguage,
                            targetLanguage = targetLanguage,
                        )
                        val spend = spendObj ?: OpenAiBackendSpendSnapshot(configured = true)
                        val model = root.optString("model", spend.model).ifBlank { spend.model }
                        OpenAiFallbackOutcome.Success(
                            lines = parsedLines,
                            model = model,
                            spend = spend,
                        )
                    }
                    401 -> OpenAiFallbackOutcome.Unauthorized(
                        errMsg.ifBlank { "Backend authentication failed (401)." }
                    )
                    402 -> OpenAiFallbackOutcome.SpendingCapReached(
                        reason = errMsg.ifBlank {
                            "OpenAI fallback spending cap reached. Pausing remaining translation and keeping completed captions."
                        },
                        spend = spendObj ?: OpenAiBackendSpendSnapshot(configured = true, capReached = true),
                    )
                    503 -> OpenAiFallbackOutcome.Unconfigured(
                        reason = errMsg.ifBlank { "OpenAI fallback backend isn't configured." },
                        spend = spendObj,
                    )
                    else -> {
                        if (errCode == "spending_cap_reached") {
                            OpenAiFallbackOutcome.SpendingCapReached(
                                reason = errMsg.ifBlank { "OpenAI fallback spending cap reached." },
                                spend = spendObj ?: OpenAiBackendSpendSnapshot(configured = true, capReached = true),
                            )
                        } else if (errCode == "openai_unconfigured") {
                            OpenAiFallbackOutcome.Unconfigured(
                                reason = errMsg.ifBlank { "OpenAI fallback backend isn't configured." },
                                spend = spendObj,
                            )
                        } else {
                            OpenAiFallbackOutcome.Error(
                                errMsg.ifBlank { "OpenAI fallback request failed (HTTP ${response.code})." }
                            )
                        }
                    }
                }
            }
        } catch (ioe: IOException) {
            OpenAiFallbackOutcome.Error(
                "Could not reach OpenAI fallback backend: ${ioe.localizedMessage ?: "network error"}"
            )
        } catch (e: Exception) {
            OpenAiFallbackOutcome.Error(
                e.localizedMessage ?: "OpenAI fallback request failed."
            )
        }
    }

    private fun executeDirectOpenAiResponsesTranslate(
        apiKey: String,
        unfinished: List<DialogueEvent>,
        sourceLanguage: String,
        targetLanguage: String,
        glossary: List<GlossaryEntry>,
        priorContextLines: List<DialogueEvent>,
        capUsd: Double?,
        currentSpentUsd: Double,
    ): OpenAiFallbackOutcome {
        val effectiveCap = (capUsd?.takeIf { it.isFinite() } ?: 2.0).coerceIn(0.0, 100.0)
        val safeSpent = if (currentSpentUsd.isFinite() && currentSpentUsd >= 0.0) currentSpentUsd else 0.0
        val built = buildDirectResponsesRequest(
            unfinishedEvents = unfinished,
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            glossary = glossary,
            priorContextLines = priorContextLines,
            model = directModel,
        )
        val worstCaseUsd = estimateDirectWorstCaseCostUsd(
            instructionsLength = built.instructionsLength,
            inputLength = built.inputLength,
            maxOutputTokens = built.maxOutputTokens,
        )
        if (effectiveCap <= 0.0 || safeSpent + worstCaseUsd > effectiveCap + 1e-9) {
            return OpenAiFallbackOutcome.SpendingCapReached(
                reason = String.format(
                    java.util.Locale.US,
                    "OpenAI fallback spending cap ($%.2f) reached. Pausing remaining translation and keeping completed captions.",
                    effectiveCap,
                ),
                spend = OpenAiBackendSpendSnapshot(
                    configured = true,
                    model = directModel,
                    capUsd = effectiveCap,
                    spentUsd = safeSpent,
                    remainingUsd = (effectiveCap - safeSpent).coerceAtLeast(0.0),
                    capReached = true,
                    viaSecretsKey = true,
                ),
            )
        }

        val request = Request.Builder()
            .url(directResponsesEndpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(built.bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val root = runCatching { JSONObject(rawBody) }.getOrNull()
                val apiErrorObj = root?.optJSONObject("error")
                val errMsg = apiErrorObj?.optString("message", "").orEmpty().trim()
                val errCode = apiErrorObj?.optString("code", "").orEmpty().trim().lowercase()

                when (response.code) {
                    in 200..299 -> {
                        if (root == null) {
                            return OpenAiFallbackOutcome.Error("OpenAI Responses API returned malformed JSON.")
                        }
                        val outputText = extractDirectResponsesOutputText(root)
                        val structuredRoot = runCatching { JSONObject(outputText) }.getOrNull()
                            ?: return OpenAiFallbackOutcome.Error("OpenAI Responses API returned invalid structured subtitle JSON.")
                        val parsedLines = parseTranslatedLines(
                            root = structuredRoot,
                            originalEvents = unfinished,
                            sourceLanguage = sourceLanguage,
                            targetLanguage = targetLanguage,
                        )
                        val usageObj = root.optJSONObject("usage")
                        val inTokens = usageObj?.optInt("input_tokens", 0)?.coerceAtLeast(0) ?: 0
                        val outTokens = usageObj?.optInt("output_tokens", 0)?.coerceAtLeast(0) ?: 0
                        val actualCost = calculateDirectCostUsd(inTokens, outTokens)
                        val updatedSpent = safeSpent + actualCost
                        val modelUsed = root.optString("model", directModel).ifBlank { directModel }
                        val spendSnapshot = OpenAiBackendSpendSnapshot(
                            configured = true,
                            model = modelUsed,
                            capUsd = effectiveCap,
                            spentUsd = updatedSpent,
                            remainingUsd = (effectiveCap - updatedSpent).coerceAtLeast(0.0),
                            requestCount = 1,
                            capReached = effectiveCap <= 0.0 || updatedSpent >= effectiveCap - 1e-9,
                            viaSecretsKey = true,
                        )
                        OpenAiFallbackOutcome.Success(
                            lines = parsedLines,
                            model = modelUsed,
                            spend = spendSnapshot,
                        )
                    }
                    401, 403 -> OpenAiFallbackOutcome.Unauthorized(
                        errMsg.ifBlank { "OpenAI API key in Secrets was rejected (HTTP ${response.code})." }
                    )
                    429 -> {
                        val quotaExhausted = errCode.contains("insufficient_quota") ||
                            errMsg.contains("quota", ignoreCase = true) ||
                            errMsg.contains("billing", ignoreCase = true)
                        OpenAiFallbackOutcome.Error(
                            if (quotaExhausted) {
                                "OpenAI API quota/billing is exhausted for the configured Secrets key."
                            } else {
                                errMsg.ifBlank { "OpenAI rate limit exceeded (429)." }
                            }
                        )
                    }
                    else -> OpenAiFallbackOutcome.Error(
                        errMsg.ifBlank { "OpenAI Responses API failed (HTTP ${response.code})." }
                    )
                }
            }
        } catch (ioe: IOException) {
            OpenAiFallbackOutcome.Error(
                "Could not reach OpenAI Responses API: ${ioe.localizedMessage ?: "network error"}"
            )
        } catch (e: Exception) {
            OpenAiFallbackOutcome.Error(
                e.localizedMessage ?: "OpenAI Responses API request failed."
            )
        }
    }

    private fun executeStatusRequest(request: Request): OpenAiStatusOutcome {
        return try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val root = runCatching { JSONObject(rawBody) }.getOrNull()
                val errMsg = root?.optString("error", "").orEmpty().trim()
                when (response.code) {
                    in 200..299 -> {
                        if (root == null) {
                            OpenAiStatusOutcome.Error("Backend returned malformed status JSON.")
                        } else {
                            OpenAiStatusOutcome.Success(parseSpendSnapshot(root))
                        }
                    }
                    401 -> OpenAiStatusOutcome.Unauthorized(
                        errMsg.ifBlank { "Backend authentication failed (401)." }
                    )
                    else -> OpenAiStatusOutcome.Error(
                        errMsg.ifBlank { "Backend status failed (HTTP ${response.code})." }
                    )
                }
            }
        } catch (ioe: IOException) {
            OpenAiStatusOutcome.Error(
                "Could not reach backend: ${ioe.localizedMessage ?: "network error"}"
            )
        } catch (e: Exception) {
            OpenAiStatusOutcome.Error(e.localizedMessage ?: "Backend status check failed.")
        }
    }

    internal data class BuiltDirectResponsesRequest(
        val bodyJson: String,
        val instructionsLength: Int,
        val inputLength: Int,
        val maxOutputTokens: Int,
    )

    companion object {
        const val OFFICIAL_OPENAI_RESPONSES_URL = "https://api.openai.com/v1/responses"
        const val OFFICIAL_OPENAI_TRANSCRIPTIONS_URL = "https://api.openai.com/v1/audio/transcriptions"
        const val DEFAULT_OPENAI_MODEL = "gpt-4o-mini"
        const val DEFAULT_OPENAI_TRANSCRIPTION_MODEL = "whisper-1"

        private const val GPT4O_MINI_INPUT_USD_PER_M = 0.15
        private const val GPT4O_MINI_OUTPUT_USD_PER_M = 0.60
        private const val WHISPER_USD_PER_MINUTE = 0.006

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "10.0.2.2", "::1")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()

        fun isUsableSecret(raw: String?): Boolean {
            val trimmed = raw?.trim().orEmpty()
            return trimmed.isNotEmpty() &&
                !trimmed.equals("OPENAI_API_KEY_DEFAULT_VALUE", ignoreCase = true) &&
                !trimmed.equals("null", ignoreCase = true)
        }

        fun calculateDirectCostUsd(inputTokens: Int, outputTokens: Int): Double {
            val safeIn = inputTokens.coerceAtLeast(0).toDouble()
            val safeOut = outputTokens.coerceAtLeast(0).toDouble()
            return (safeIn / 1_000_000.0) * GPT4O_MINI_INPUT_USD_PER_M +
                (safeOut / 1_000_000.0) * GPT4O_MINI_OUTPUT_USD_PER_M
        }

        fun estimateDirectWorstCaseCostUsd(
            instructionsLength: Int,
            inputLength: Int,
            maxOutputTokens: Int,
        ): Double {
            val estInputTokens = ((instructionsLength + inputLength) + 2) / 3 + 180
            return calculateDirectCostUsd(estInputTokens, maxOutputTokens)
        }

        /**
         * Validates and normalizes the backend base URL:
         * - Remote hosts MUST use https://
         * - Local loopback hosts (localhost, 127.0.0.1, 10.0.2.2) may use http:// for dev/test.
         */
        fun normalizeAndValidateBackendUrl(rawUrl: String): String? {
            val trimmed = rawUrl.trim().trimEnd('/')
            if (trimmed.isBlank() || trimmed.any { it.isWhitespace() }) return null
            val parsed = trimmed.toHttpUrlOrNull() ?: return null
            val scheme = parsed.scheme.lowercase()
            val host = parsed.host.lowercase()
            val isLoopback = host in LOOPBACK_HOSTS
            if (scheme != "https" && !(scheme == "http" && isLoopback)) {
                return null
            }
            val normalizedPath = parsed.encodedPath.trimEnd('/')
            val portSuffix = if ((scheme == "https" && parsed.port == 443) || (scheme == "http" && parsed.port == 80)) {
                ""
            } else {
                ":${parsed.port}"
            }
            val hostFormatted = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
            return "$scheme://$hostFormatted$portSuffix$normalizedPath"
        }

        fun filterUnfinishedSubtitleEvents(events: List<DialogueEvent>): List<DialogueEvent> =
            events.filter { evt ->
                evt.sourceText.isNotBlank() &&
                    (evt.needsTranslation || evt.translatedText.isBlank()) &&
                    !(evt.lockedByUser && !evt.needsTranslation)
            }

        internal fun buildTranslateRequestJson(
            unfinishedEvents: List<DialogueEvent>,
            sourceLanguage: String,
            targetLanguage: String,
            glossary: List<GlossaryEntry>,
            priorContextLines: List<DialogueEvent>,
            capUsd: Double?,
        ): String {
            val root = JSONObject()
                .put("sourceLanguage", sourceLanguage.ifBlank { "Auto-Detect" })
                .put("targetLanguage", targetLanguage.ifBlank { "English" })

            if (capUsd != null && capUsd.isFinite() && capUsd >= 0.0) {
                root.put("capUsd", capUsd.coerceIn(0.0, 100.0))
            }

            val linesArr = JSONArray()
            unfinishedEvents.forEach { evt ->
                linesArr.put(
                    JSONObject()
                        .put("id", evt.id)
                        .put("sourceText", evt.sourceText)
                        .put("startTimeMs", evt.startTimeMs.coerceAtLeast(0L))
                        .put("endTimeMs", evt.endTimeMs.coerceAtLeast(evt.startTimeMs.coerceAtLeast(0L)))
                )
            }
            root.put("lines", linesArr)

            if (glossary.isNotEmpty()) {
                val gArr = JSONArray()
                glossary.forEach { entry ->
                    gArr.put(
                        JSONObject()
                            .put("term", entry.term)
                            .put("translation", entry.translation)
                            .put("note", entry.note)
                    )
                }
                root.put("glossary", gArr)
            }

            if (priorContextLines.isNotEmpty()) {
                val pArr = JSONArray()
                priorContextLines.takeLast(4).forEach { prev ->
                    pArr.put(
                        JSONObject()
                            .put("sourceText", prev.sourceText)
                            .put("translatedText", prev.translatedText)
                    )
                }
                root.put("priorContextLines", pArr)
            }
            return root.toString()
        }

        internal fun buildDirectResponsesRequest(
            unfinishedEvents: List<DialogueEvent>,
            sourceLanguage: String,
            targetLanguage: String,
            glossary: List<GlossaryEntry>,
            priorContextLines: List<DialogueEvent>,
            model: String = DEFAULT_OPENAI_MODEL,
        ): BuiltDirectResponsesRequest {
            val src = sourceLanguage.ifBlank { "Auto-Detect" }
            val tgt = targetLanguage.ifBlank { "English" }
            val instructions = listOf(
                "You are localizing video dialogue from $src into natural, punchy $tgt for manga-style spatial speech balloons.",
                "Rules:",
                "1. Return ONLY valid JSON matching the schema.",
                "2. Preserve every original caption id verbatim. Do NOT merge, split, drop, or reorder lines, and do NOT modify timestamps.",
                "3. Keep naturalTranslation lively, idiomatic, and concise for comic speech balloons—preserve casual vs. polite register, Japanese slang/colloquialisms, and honorific nuance instead of stiff literal phrasing.",
                "4. Provide literalTranslation, romanization (empty string if source already uses Latin script), and optional 1-sentence culturalNote (empty string if none).",
            ).joinToString("\n")

            val sections = mutableListOf<String>()
            if (glossary.isNotEmpty()) {
                sections += "Series Glossary:\n" + glossary.joinToString("\n") { g ->
                    val noteSuffix = if (g.note.isNotBlank()) " (${g.note})" else ""
                    "- ${g.term} => ${g.translation}$noteSuffix"
                }
            }
            if (priorContextLines.isNotEmpty()) {
                sections += "Preceding context lines (context only, do NOT re-emit):\n" +
                    priorContextLines.takeLast(4).joinToString("\n") { p ->
                        "- ${p.sourceText} -> ${p.translatedText}"
                    }
            }
            val linesPayload = JSONArray()
            unfinishedEvents.forEach { evt ->
                linesPayload.put(
                    JSONObject()
                        .put("id", evt.id)
                        .put("sourceText", evt.sourceText)
                        .put("startTimeMs", evt.startTimeMs.coerceAtLeast(0L))
                        .put("endTimeMs", evt.endTimeMs.coerceAtLeast(evt.startTimeMs.coerceAtLeast(0L)))
                )
            }
            sections += "Unfinished subtitle lines to translate:\n$linesPayload"
            val inputText = sections.joinToString("\n\n")
            val maxOutputTokens = (unfinishedEvents.size * 140).coerceIn(320, 2400)

            val itemProperties = JSONObject()
                .put("id", JSONObject().put("type", "string"))
                .put("naturalTranslation", JSONObject().put("type", "string"))
                .put("literalTranslation", JSONObject().put("type", "string"))
                .put("romanization", JSONObject().put("type", "string"))
                .put("culturalNote", JSONObject().put("type", "string"))
            val itemSchema = JSONObject()
                .put("type", "object")
                .put("additionalProperties", false)
                .put("required", JSONArray(listOf("id", "naturalTranslation", "literalTranslation", "romanization", "culturalNote")))
                .put("properties", itemProperties)
            val linesSchema = JSONObject()
                .put("type", "array")
                .put("items", itemSchema)
            val rootSchema = JSONObject()
                .put("type", "object")
                .put("additionalProperties", false)
                .put("required", JSONArray(listOf("lines")))
                .put("properties", JSONObject().put("lines", linesSchema))

            val body = JSONObject()
                .put("model", model)
                .put("instructions", instructions)
                .put("input", inputText)
                .put("max_output_tokens", maxOutputTokens)
                .put("temperature", 0.2)
                .put("store", false)
                .put(
                    "text",
                    JSONObject().put(
                        "format",
                        JSONObject()
                            .put("type", "json_schema")
                            .put("name", "subtitle_translation_batch")
                            .put("strict", true)
                            .put("schema", rootSchema)
                    )
                )

            return BuiltDirectResponsesRequest(
                bodyJson = body.toString(),
                instructionsLength = instructions.length,
                inputLength = inputText.length,
                maxOutputTokens = maxOutputTokens,
            )
        }

        internal fun extractDirectResponsesOutputText(root: JSONObject): String {
            val topLevel = root.optString("output_text", "").trim()
            if (topLevel.isNotEmpty()) return topLevel
            val outputArr = root.optJSONArray("output") ?: return ""
            val chunks = mutableListOf<String>()
            for (i in 0 until outputArr.length()) {
                val item = outputArr.optJSONObject(i) ?: continue
                val contentArr = item.optJSONArray("content") ?: continue
                for (j in 0 until contentArr.length()) {
                    val part = contentArr.optJSONObject(j) ?: continue
                    val txt = part.optString("text", "").trim()
                    if (txt.isNotEmpty()) {
                        chunks += txt
                    }
                }
            }
            return chunks.joinToString("\n").trim()
        }

        internal fun parseSpendSnapshot(obj: JSONObject): OpenAiBackendSpendSnapshot {
            val cap = obj.optDouble("capUsd", 2.0).let { if (it.isFinite()) it else 2.0 }
            val spent = obj.optDouble("spentUsd", 0.0).let { if (it.isFinite()) it else 0.0 }
            val remaining = obj.optDouble("remainingUsd", (cap - spent).coerceAtLeast(0.0))
                .let { if (it.isFinite()) it else 0.0 }
            return OpenAiBackendSpendSnapshot(
                configured = obj.optBoolean("configured", false),
                model = obj.optString("model", DEFAULT_OPENAI_MODEL).ifBlank { DEFAULT_OPENAI_MODEL },
                capUsd = cap,
                spentUsd = spent,
                remainingUsd = remaining,
                requestCount = obj.optInt("requestCount", 0).coerceAtLeast(0),
                capReached = obj.optBoolean("capReached", false),
                viaSecretsKey = obj.optBoolean("viaSecretsKey", false),
            )
        }

        internal fun parseTranslatedLines(
            root: JSONObject,
            originalEvents: List<DialogueEvent>,
            sourceLanguage: String,
            targetLanguage: String,
        ): List<AiTranslatedLine> {
            val byId = originalEvents.associateBy { it.id }
            val arr = root.optJSONArray("lines") ?: return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    val orig = byId[id] ?: continue
                    val sanitizedNatural = TranslationAiService.sanitizeParsedTranslation(
                        sourceText = orig.sourceText,
                        rawNaturalTranslation = obj.optString("naturalTranslation", ""),
                        sourceLanguage = sourceLanguage,
                        targetLanguage = targetLanguage,
                    )
                    add(
                        AiTranslatedLine(
                            id = id,
                            naturalTranslation = sanitizedNatural,
                            literalTranslation = obj.optString("literalTranslation", "").trim(),
                            romanization = obj.optString("romanization", "").trim(),
                            dialogueTypeHint = orig.dialogueType,
                            speakerTurnHint = "UNCERTAIN",
                            suggestedSpeakerSlot = "UNCERTAIN",
                            contextReason = "Using OpenAI fallback.",
                            culturalNote = obj.optString("culturalNote", "").trim(),
                        )
                    )
                }
            }
        }

        internal fun parseWhisperVerboseSegments(
            root: JSONObject,
            chunkStartMs: Long,
            chunkDurationMs: Long,
        ): List<AiTranscribedCue> {
            val safeBaseMs = chunkStartMs.coerceAtLeast(0L)
            val maxRelEndMs = (chunkDurationMs.coerceAtLeast(15_000L) + 1_500L)
            val segments = root.optJSONArray("segments")
            val parsed = buildList {
                if (segments != null) {
                    for (i in 0 until segments.length()) {
                        val seg = segments.optJSONObject(i) ?: continue
                        val text = seg.optString("text", "").trim()
                        if (text.isBlank()) continue
                        val noSpeechProb = seg.optDouble("no_speech_prob", 0.0)
                        if (noSpeechProb.isFinite() && noSpeechProb > 0.88 && text.length < 16) continue
                        val relStartMs = (seg.optDouble("start", 0.0) * 1000.0)
                            .let { if (it.isFinite()) it.roundToLong() else 0L }
                            .coerceIn(0L, maxRelEndMs)
                        val relEndMs = (seg.optDouble("end", (relStartMs / 1000.0) + 2.2) * 1000.0)
                            .let { if (it.isFinite()) it.roundToLong() else relStartMs + 2_200L }
                            .coerceIn(relStartMs + 600L, maxRelEndMs + 1_500L)
                        add(
                            AiTranscribedCue(
                                startMs = safeBaseMs + relStartMs,
                                endMs = safeBaseMs + relEndMs,
                                sourceText = text,
                                naturalTranslation = "",
                                literalTranslation = "",
                                romanization = "",
                                dialogueType = DialogueType.SPOKEN,
                                suggestedSpeakerSlot = "UNCERTAIN",
                                contextReason = "OpenAI Whisper fallback transcription",
                                culturalNote = "",
                            )
                        )
                    }
                }
            }
            if (parsed.isNotEmpty()) return parsed
            val wholeText = root.optString("text", "").trim()
            if (wholeText.isBlank()) return emptyList()
            val spanMs = chunkDurationMs.coerceIn(2_000L, 25_000L)
            return listOf(
                AiTranscribedCue(
                    startMs = safeBaseMs,
                    endMs = safeBaseMs + spanMs,
                    sourceText = wholeText,
                    naturalTranslation = "",
                    literalTranslation = "",
                    romanization = "",
                    dialogueType = DialogueType.SPOKEN,
                    suggestedSpeakerSlot = "UNCERTAIN",
                    contextReason = "OpenAI Whisper fallback transcription",
                    culturalNote = "",
                )
            )
        }

        internal fun audioExtensionForMime(mimeType: String): String = when {
            mimeType.contains("webm", ignoreCase = true) -> "webm"
            mimeType.contains("mp4", ignoreCase = true) || mimeType.contains("m4a", ignoreCase = true) -> "m4a"
            mimeType.contains("ogg", ignoreCase = true) -> "ogg"
            mimeType.contains("mpeg", ignoreCase = true) || mimeType.contains("mp3", ignoreCase = true) -> "mp3"
            else -> "wav"
        }

        internal fun mapLanguageToIso6391(language: String): String? {
            val low = language.trim().lowercase()
            return when {
                low.isBlank() || low.startsWith("auto") -> null
                low == "ja" || low.startsWith("japanese") -> "ja"
                low == "en" || low.startsWith("english") -> "en"
                low == "es" || low.startsWith("spanish") -> "es"
                low == "ko" || low.startsWith("korean") -> "ko"
                low == "zh" || low.startsWith("chinese") || low.startsWith("mandarin") -> "zh"
                low == "fr" || low.startsWith("french") -> "fr"
                low == "de" || low.startsWith("german") -> "de"
                low == "pt" || low.startsWith("portuguese") -> "pt"
                low == "it" || low.startsWith("italian") -> "it"
                low == "ru" || low.startsWith("russian") -> "ru"
                low == "ar" || low.startsWith("arabic") -> "ar"
                low.length == 2 -> low
                else -> null
            }
        }
    }
}
