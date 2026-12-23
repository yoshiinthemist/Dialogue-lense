package com.example.data.ai

import com.example.data.model.DialogueEvent
import com.example.data.model.GlossaryEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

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

/**
 * Fallback translation client supporting:
 * 1. Authenticated user backend URL (`/api/ai/openai-fallback/translate`) when configured, OR
 * 2. Official OpenAI Responses API (`https://api.openai.com/v1/responses`) authenticated via
 *    `BuildConfig.OPENAI_API_KEY` injected from AI Studio Secrets (`.env` / `.env.example`),
 *    strictly spend-capped and used only for unfinished subtitle text lines when Gemini quota is exhausted.
 */
class OpenAiFallbackBackendClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val secretsApiKeyProvider: () -> String = { "" },
    private val directResponsesEndpoint: String = OFFICIAL_OPENAI_RESPONSES_URL,
    private val directModel: String = DEFAULT_OPENAI_MODEL,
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
        const val DEFAULT_OPENAI_MODEL = "gpt-4o-mini"

        private const val GPT4O_MINI_INPUT_USD_PER_M = 0.15
        private const val GPT4O_MINI_OUTPUT_USD_PER_M = 0.60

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
                "You are translating unfinished video subtitle lines from $src into natural $tgt for spatial speech balloons.",
                "Rules:",
                "1. Return ONLY valid JSON matching the schema.",
                "2. Preserve every original caption id verbatim. Do NOT merge, split, drop, or reorder lines, and do NOT modify timestamps.",
                "3. Keep naturalTranslation concise, accurate, and natural for subtitles.",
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
    }
}
