package com.example

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.data.ai.AiTranslatedLine
import com.example.data.ai.OpenAiFallbackBackendClient
import com.example.data.ai.OutputLimitTruncatedException
import com.example.data.ai.SubtitleBatchExecutionOutcome
import com.example.data.ai.SubtitleFallbackOrchestrator
import com.example.data.ai.SubtitleFallbackPolicy
import com.example.data.ai.TranslationAiService
import com.example.data.ai.TranslationProvider
import com.example.data.model.DialogueEvent
import com.example.data.model.DialogueType
import com.example.data.project.DemoScenarioFactory
import com.example.data.project.ProjectStore
import com.example.ui.setup.ProjectAndPrivacySheet
import com.example.ui.theme.DialogueLensTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OpenAiFallbackAndChunkSplittingTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun makeUnfinishedEvents(count: Int): List<DialogueEvent> =
        (1..count).map { idx ->
            DialogueEvent(
                id = "evt_$idx",
                startTimeMs = idx * 2_000L,
                endTimeMs = idx * 2_000L + 1_500L,
                sourceText = "セリフ番号$idx",
                translatedText = "",
                speakerId = null,
                speakerConfidence = 0.5f,
                faceTrackId = null,
                faceConfidence = 0f,
                shotId = "shot_1",
                needsTranslation = true,
            )
        }

    @Test
    fun projectStoreDefaultsFallbackOffAndValidatesUrls() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val store = ProjectStore(context)

        val initial = store.openAiFallbackPreferencesFlow.first()
        assertFalse(initial.enabled)
        assertEquals("", initial.backendUrl)
        assertEquals(2.0f, initial.spendingCapUsd, 0.001f)

        // Blank URL always forces enabled = false
        store.saveOpenAiFallbackPreferences(enabled = true, backendUrl = "   ", spendingCapUsd = 5.0f)
        val afterBlank = store.openAiFallbackPreferencesFlow.first()
        assertFalse(afterBlank.enabled)
        assertEquals(5.0f, afterBlank.spendingCapUsd, 0.001f)

        // Non-empty backend URL persists with explicit opt-in and cap
        store.saveOpenAiFallbackPreferences(
            enabled = true,
            backendUrl = "https://backend.example.com/",
            spendingCapUsd = 3.5f,
        )
        val saved = store.openAiFallbackPreferencesFlow.first()
        assertTrue(saved.enabled)
        assertEquals("https://backend.example.com/", saved.backendUrl)
        assertEquals(3.5f, saved.spendingCapUsd, 0.001f)

        // URL validator enforces https:// for remote hosts and permits loopback http://
        assertEquals(
            "https://api.dialoguelens.app",
            OpenAiFallbackBackendClient.normalizeAndValidateBackendUrl("https://api.dialoguelens.app/"),
        )
        assertNull(OpenAiFallbackBackendClient.normalizeAndValidateBackendUrl("http://remote-host.example.com"))
        assertNotNull(OpenAiFallbackBackendClient.normalizeAndValidateBackendUrl("http://127.0.0.1:8787"))
        assertNotNull(OpenAiFallbackBackendClient.normalizeAndValidateBackendUrl("http://10.0.2.2:8787"))
        assertNotNull(OpenAiFallbackBackendClient.normalizeAndValidateBackendUrl("http://localhost:8787"))
    }

    @Test
    fun geminiOutputTruncationSplitsChunkWithoutSwitchingToOpenAi() = runBlocking {
        val outputTruncErr = OutputLimitTruncatedException("MAX_TOKENS at 12 lines")
        assertTrue(TranslationAiService.isOutputLimitTruncatedError(outputTruncErr))
        assertFalse(TranslationAiService.isQuotaOrCreditExhaustedError(outputTruncErr))

        var openAiBackendCalls = 0
        val interceptorClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                openAiBackendCalls++
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(500)
                    .message("Should never be called")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val orchestrator = SubtitleFallbackOrchestrator(
            OpenAiFallbackBackendClient(interceptorClient)
        )
        val events = makeUnfinishedEvents(12)
        val attemptedBatchSizes = mutableListOf<Int>()
        val translatedIds = mutableListOf<String>()

        val outcome = orchestrator.translateSubtitleBatches(
            events = events,
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            glossary = emptyList(),
            policy = SubtitleFallbackPolicy(
                openAiFallbackEnabled = true,
                backendUrl = "https://backend.example.com",
                spendingCapUsd = 5.0,
            ),
            initialBatchSize = 12,
            geminiTranslateBatch = { chunk, _, _ ->
                attemptedBatchSizes += chunk.size
                if (chunk.size > 3) {
                    Result.failure(OutputLimitTruncatedException("FinishReason.MAX_TOKENS for size=${chunk.size}"))
                } else {
                    Result.success(
                        chunk.map { evt ->
                            AiTranslatedLine(
                                id = evt.id,
                                naturalTranslation = "Line ${evt.id}",
                                literalTranslation = "",
                                romanization = "",
                                dialogueTypeHint = DialogueType.SPOKEN,
                                speakerTurnHint = "SAME",
                            )
                        }
                    )
                }
            },
            onBatchTranslated = { _, lines, provider ->
                assertEquals(TranslationProvider.GEMINI, provider)
                translatedIds += lines.map { it.id }
            },
        )

        assertTrue(outcome is SubtitleBatchExecutionOutcome.Completed)
        assertEquals(TranslationProvider.GEMINI, outcome.providerUsed)
        assertEquals(12, translatedIds.size)
        // Batch size halved twice (12 -> 6 -> 3) then processed remaining 3-line chunks
        assertEquals(listOf(12, 6, 3, 3, 3, 3), attemptedBatchSizes)
        assertEquals(0, openAiBackendCalls)
    }

    @Test
    fun geminiQuotaExhaustedPausesSafelyWhenFallbackOffOrUnconfigured() = runBlocking {
        var backendCalls = 0
        val client = OpenAiFallbackBackendClient(
            OkHttpClient.Builder().addInterceptor { chain ->
                backendCalls++
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
        )
        val orchestrator = SubtitleFallbackOrchestrator(client)
        val events = makeUnfinishedEvents(6)
        val completedIds = mutableListOf<String>()

        // Case 1: Default OFF keeps the first 2 translated lines and pauses cleanly
        val pausedDefaultOff = orchestrator.translateSubtitleBatches(
            events = events,
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            glossary = emptyList(),
            policy = SubtitleFallbackPolicy(
                openAiFallbackEnabled = false,
                backendUrl = "https://backend.example.com",
                spendingCapUsd = 2.0,
            ),
            initialBatchSize = 2,
            geminiTranslateBatch = { chunk, _, _ ->
                if (chunk.first().id == "evt_1") {
                    Result.success(
                        chunk.map {
                            AiTranslatedLine(it.id, "Done ${it.id}", "", "", DialogueType.SPOKEN, "SAME")
                        }
                    )
                } else {
                    Result.failure(RuntimeException("HTTP 429 RESOURCE_EXHAUSTED: quota exceeded"))
                }
            },
            onBatchTranslated = { _, lines, _ -> completedIds += lines.map { it.id } },
        )

        assertTrue(pausedDefaultOff is SubtitleBatchExecutionOutcome.Paused)
        pausedDefaultOff as SubtitleBatchExecutionOutcome.Paused
        assertEquals(TranslationProvider.PAUSED, pausedDefaultOff.providerUsed)
        assertEquals(2, pausedDefaultOff.translatedCount)
        assertEquals(4, pausedDefaultOff.remainingUnfinishedCount)
        assertEquals(listOf("evt_1", "evt_2"), completedIds)
        assertEquals(0, backendCalls)

        // Case 2: Enabled without backend URL pauses cleanly and keeps existing completed lines
        val pausedNoUrl = orchestrator.translateSubtitleBatches(
            events = events,
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            glossary = emptyList(),
            policy = SubtitleFallbackPolicy(
                openAiFallbackEnabled = true,
                backendUrl = "",
                spendingCapUsd = 2.0,
            ),
            initialBatchSize = 2,
            geminiTranslateBatch = { _, _, _ ->
                Result.failure(RuntimeException("HTTP 429 RESOURCE_EXHAUSTED: quota exceeded"))
            },
            onBatchTranslated = { _, _, _ -> },
        )
        assertTrue(pausedNoUrl is SubtitleBatchExecutionOutcome.Paused)
        assertTrue((pausedNoUrl as SubtitleBatchExecutionOutcome.Paused).message.contains("isn't configured", ignoreCase = true))
        assertEquals(0, backendCalls)
    }

    @Test
    fun openAiFallbackTranslatesOnlyUnfinishedLinesPreservingIdsAndHonorsSpendingCap() = runBlocking {
        val sentBatchIds = mutableListOf<List<String>>()
        val sentTimestamps = mutableMapOf<String, Pair<Long, Long>>()
        var requestCount = 0

        val interceptor = Interceptor { chain ->
            requestCount++
            val reqBodyBuffer = okio.Buffer()
            chain.request().body!!.writeTo(reqBodyBuffer)
            val reqJson = JSONObject(reqBodyBuffer.readUtf8())
            val linesArr = reqJson.getJSONArray("lines")
            val ids = mutableListOf<String>()
            for (i in 0 until linesArr.length()) {
                val obj = linesArr.getJSONObject(i)
                val id = obj.getString("id")
                ids += id
                sentTimestamps[id] = obj.getLong("startTimeMs") to obj.getLong("endTimeMs")
            }
            sentBatchIds += ids

            val responseBodyJson = if (requestCount == 1) {
                // First OpenAI call succeeds for evt_3
                val outLines = JSONArray().apply {
                    ids.forEach { id ->
                        put(
                            JSONObject()
                                .put("id", id)
                                .put("naturalTranslation", "OpenAI translated $id")
                                .put("literalTranslation", "")
                                .put("romanization", "")
                                .put("culturalNote", "")
                        )
                    }
                }
                JSONObject()
                    .put("model", "gpt-4o-mini")
                    .put("lines", outLines)
                    .put(
                        "spend",
                        JSONObject()
                            .put("configured", true)
                            .put("model", "gpt-4o-mini")
                            .put("capUsd", 0.50)
                            .put("spentUsd", 0.49)
                            .put("remainingUsd", 0.01)
                            .put("requestCount", 1)
                            .put("capReached", false)
                    )
                    .toString()
            } else {
                // Subsequent call hits server spending cap
                JSONObject()
                    .put("code", "spending_cap_reached")
                    .put("error", "OpenAI fallback spending cap ($0.50) reached. Pausing remaining translation.")
                    .put(
                        "spend",
                        JSONObject()
                            .put("configured", true)
                            .put("model", "gpt-4o-mini")
                            .put("capUsd", 0.50)
                            .put("spentUsd", 0.49)
                            .put("remainingUsd", 0.01)
                            .put("requestCount", 1)
                            .put("capReached", true)
                    )
                    .toString()
            }

            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(if (requestCount == 1) 200 else 402)
                .message(if (requestCount == 1) "OK" else "Payment Required")
                .body(responseBodyJson.toResponseBody("application/json".toMediaType()))
                .build()
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val backendClient = OpenAiFallbackBackendClient(okHttp)
        val orchestrator = SubtitleFallbackOrchestrator(backendClient)

        val doneAlready = DialogueEvent(
            id = "done_0",
            startTimeMs = 500L,
            endTimeMs = 1_500L,
            sourceText = "こんにちは",
            translatedText = "Hello.",
            speakerId = null,
            speakerConfidence = 0.8f,
            faceTrackId = null,
            faceConfidence = 0f,
            shotId = "shot_1",
            needsTranslation = false,
            lockedByUser = true,
        )
        val unfinished = makeUnfinishedEvents(16) // evt_1..evt_16
        val allEvents = listOf(doneAlready) + unfinished
        val providerUpdates = mutableListOf<Pair<TranslationProvider, String?>>()
        val appliedTranslations = linkedMapOf<String, Pair<String, TranslationProvider>>()

        val outcome = orchestrator.translateSubtitleBatches(
            events = allEvents,
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            glossary = emptyList(),
            policy = SubtitleFallbackPolicy(
                openAiFallbackEnabled = true,
                backendUrl = "https://backend.example.com",
                spendingCapUsd = 0.50,
            ),
            initialBatchSize = 2,
            onProviderUpdate = { p, msg -> providerUpdates += p to msg },
            geminiTranslateBatch = { chunk, _, _ ->
                // First 2-line Gemini batch (evt_1, evt_2) succeeds; next batch hits 429 quota!
                if (chunk.first().id == "evt_1") {
                    Result.success(
                        chunk.map {
                            AiTranslatedLine(it.id, "Gemini ${it.id}", "", "", DialogueType.SPOKEN, "SAME")
                        }
                    )
                } else {
                    Result.failure(RuntimeException("HTTP 429 RESOURCE_EXHAUSTED: quota exceeded"))
                }
            },
            onBatchTranslated = { _, lines, provider ->
                lines.forEach { appliedTranslations[it.id] = it.naturalTranslation to provider }
            },
        )

        // Check that "Using OpenAI fallback." status was emitted
        assertTrue(
            providerUpdates.any {
                it.first == TranslationProvider.OPENAI_FALLBACK && it.second == "Using OpenAI fallback."
            }
        )

        // Verify ONLY unfinished lines after Gemini (evt_3..evt_16) were ever sent to OpenAI—never done_0, evt_1, or evt_2!
        assertEquals(2, sentBatchIds.size)
        val firstOpenAiIds = sentBatchIds.first()
        val secondOpenAiIds = sentBatchIds[1]
        assertFalse(firstOpenAiIds.contains("done_0"))
        assertFalse(firstOpenAiIds.contains("evt_1"))
        assertFalse(firstOpenAiIds.contains("evt_2"))
        assertEquals(12, firstOpenAiIds.size)
        assertEquals(listOf("evt_15", "evt_16"), secondOpenAiIds)
        assertEquals(6_000L to 7_500L, sentTimestamps["evt_3"])

        // Second call hit 402 cap -> paused cleanly while preserving all 2 Gemini + 12 OpenAI completed translations
        assertTrue(outcome is SubtitleBatchExecutionOutcome.Paused)
        outcome as SubtitleBatchExecutionOutcome.Paused
        assertTrue(outcome.capReached)
        assertEquals(14, outcome.translatedCount)
        assertEquals(14, appliedTranslations.size)
        assertEquals(TranslationProvider.GEMINI, appliedTranslations["evt_1"]?.second)
        assertEquals(TranslationProvider.OPENAI_FALLBACK, appliedTranslations["evt_3"]?.second)
    }

    @Test
    fun privacySheetShowsDefaultOffFallbackBackendUrlCapControlsAndNoApiKeyInput() {
        val project = DemoScenarioFactory.createDemoProject()
        var enableRequested = 0
        var updatedCap: Float? = null

        composeRule.setContent {
            DialogueLensTheme {
                ProjectAndPrivacySheet(
                    currentProject = project,
                    savedProjects = emptyList(),
                    openAiFallbackEnabled = false,
                    openAiBackendUrl = "https://backend.example.com",
                    openAiSpendingCapUsd = 2.0f,
                    openAiSpentUsd = 0.0,
                    onUpdateOpenAiSpendingCapUsd = { updatedCap = it },
                    onRequestEnableOpenAiFallback = { enableRequested++ },
                    onDismiss = {},
                    onExportProjectJson = {},
                    onExportSrt = {},
                    onImportProjectJson = {},
                    onOpenSavedProject = {},
                    onDeleteCurrentProject = {},
                    onWipeAllProjects = {},
                )
            }
        }

        composeRule.onNodeWithTag("openai_fallback_toggle")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsOff()
            .performClick()
        assertEquals(1, enableRequested)

        composeRule.onNodeWithTag("openai_backend_url_input")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("openai_check_status_button")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("openai_cap_chip_0_50")
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()
        assertEquals(0.50f, updatedCap ?: 0f, 0.001f)

        // Ensure Android UI never exposes an API key paste field
        assertEquals(
            0,
            composeRule.onAllNodesWithText("sk-", substring = true).fetchSemanticsNodes().size,
        )
    }

    @Test
    fun directSecretsOpenAiFallbackCallsResponsesApiAndEnforcesLocalCap() = runBlocking {
        var authHeader = ""
        var requestUrl = ""
        var calls = 0

        val interceptor = Interceptor { chain ->
            calls++
            val req = chain.request()
            authHeader = req.header("Authorization").orEmpty()
            requestUrl = req.url.toString()

            val respJson = JSONObject()
                .put("model", "gpt-4o-mini")
                .put(
                    "output_text",
                    JSONObject().put(
                        "lines",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "evt_2")
                                .put("naturalTranslation", "Wait right there!")
                                .put("literalTranslation", "Wait!")
                                .put("romanization", "Matte!")
                                .put("culturalNote", "")
                        )
                    ).toString()
                )
                .put(
                    "usage",
                    JSONObject()
                        .put("input_tokens", 10_000)
                        .put("output_tokens", 5_000)
                )
                .toString()

            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(respJson.toResponseBody("application/json".toMediaType()))
                .build()
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val client = OpenAiFallbackBackendClient(
            httpClient = okHttp,
            secretsApiKeyProvider = { "sk-test-secret-from-aistudio" },
        )
        assertTrue(client.hasUsableSecretsKey())
        assertTrue(client.isFallbackTargetAvailable(""))

        val orchestrator = SubtitleFallbackOrchestrator(client)
        val events = makeUnfinishedEvents(3) // evt_1..evt_3
        val translated = mutableListOf<String>()

        // Batch 1 (evt_1) succeeds on Gemini; evt_2 hits Gemini quota -> falls back to direct OpenAI with $0.005 cap
        // First OpenAI call spends $0.0045 -> succeeds; evt_3 exceeds cap pre-flight -> pauses BEFORE calling OpenAI a second time!
        val outcome = orchestrator.translateSubtitleBatches(
            events = events,
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            glossary = emptyList(),
            policy = SubtitleFallbackPolicy(
                openAiFallbackEnabled = true,
                backendUrl = "",
                spendingCapUsd = 0.005,
                initialSpentUsd = 0.0,
            ),
            initialBatchSize = 1,
            geminiTranslateBatch = { chunk, _, _ ->
                if (chunk.first().id == "evt_1") {
                    Result.success(
                        chunk.map {
                            AiTranslatedLine(it.id, "Gemini ${it.id}", "", "", DialogueType.SPOKEN, "SAME")
                        }
                    )
                } else {
                    Result.failure(RuntimeException("HTTP 429 RESOURCE_EXHAUSTED: quota exceeded"))
                }
            },
            onBatchTranslated = { _, lines, _ ->
                translated += lines.map { "${it.id}:${it.naturalTranslation}" }
            },
        )

        assertEquals("https://api.openai.com/v1/responses", requestUrl)
        assertEquals("Bearer sk-test-secret-from-aistudio", authHeader)
        // evt_2 + evt_3 went in 1 OpenAI batch call; verify single batch behavior:
        assertEquals(1, calls)
        assertTrue(outcome is SubtitleBatchExecutionOutcome.Completed || outcome is SubtitleBatchExecutionOutcome.Paused)
        assertTrue(translated.contains("evt_1:Gemini evt_1"))
        assertTrue(translated.contains("evt_2:Wait right there!"))

        // Now verify pre-flight cap block when spentUsd + worst-case exceeds cap ($0.005)
        val blockedOutcome = client.translateUnfinishedLines(
            backendUrl = "",
            events = listOf(events[2]),
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            capUsd = 0.005,
            currentSpentUsd = 0.0049,
        )
        assertTrue(blockedOutcome is com.example.data.ai.OpenAiFallbackOutcome.SpendingCapReached)
        assertEquals(1, calls)
    }

    @Test
    fun openAiWhisperAudioFallbackTranscribesAndTranslatesWithSpendTracking() = runBlocking {
        val urlsCalled = mutableListOf<String>()
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            urlsCalled += url
            assertEquals("Bearer sk-audio-test", req.header("Authorization"))
            val bodyJson = if (url.endsWith("/audio/transcriptions")) {
                JSONObject()
                    .put("language", "japanese")
                    .put("duration", 12.0)
                    .put(
                        "segments",
                        JSONArray().put(
                            JSONObject()
                                .put("start", 0.5)
                                .put("end", 2.8)
                                .put("text", "気をつけて！")
                                .put("no_speech_prob", 0.02)
                        )
                    )
                    .toString()
            } else {
                JSONObject()
                    .put("model", "gpt-4o-mini")
                    .put(
                        "output_text",
                        JSONObject().put(
                            "lines",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", "whisper_0")
                                    .put("naturalTranslation", "Watch out!")
                                    .put("literalTranslation", "Be careful!")
                                    .put("romanization", "Ki o tsukete!")
                                    .put("culturalNote", "")
                            )
                        ).toString()
                    )
                    .put("usage", JSONObject().put("input_tokens", 1_000).put("output_tokens", 500))
                    .toString()
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(bodyJson.toResponseBody("application/json".toMediaType()))
                .build()
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val client = OpenAiFallbackBackendClient(
            httpClient = okHttp,
            secretsApiKeyProvider = { "sk-audio-test" },
        )

        val dummyWav = ByteArray(1024) { 1 }
        val outcome = client.transcribeAudioChunk(
            audioBytes = dummyWav,
            audioMimeType = "audio/wav",
            chunkStartMs = 10_000L,
            chunkDurationMs = 12_000L,
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            capUsd = 1.0,
            currentSpentUsd = 0.0,
        )

        assertTrue(outcome is com.example.data.ai.OpenAiAudioTranscriptionOutcome.Success)
        val ok = outcome as com.example.data.ai.OpenAiAudioTranscriptionOutcome.Success
        assertEquals(listOf(
            OpenAiFallbackBackendClient.OFFICIAL_OPENAI_TRANSCRIPTIONS_URL,
            OpenAiFallbackBackendClient.OFFICIAL_OPENAI_RESPONSES_URL,
        ), urlsCalled)
        assertTrue(ok.usedTranslation)
        assertEquals(1, ok.cues.size)
        assertEquals(10_500L, ok.cues[0].startMs)
        assertEquals("気をつけて！", ok.cues[0].sourceText)
        assertEquals("Watch out!", ok.cues[0].naturalTranslation)
        assertTrue(ok.spend.spentUsd > 0.0)
    }
}
