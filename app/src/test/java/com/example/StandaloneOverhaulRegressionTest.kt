package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.data.ai.AiModelConfig
import com.example.data.ai.ApiKeyVault
import com.example.data.ai.GeminiRestClient
import com.example.data.ai.MissingApiKeyException
import com.example.data.ai.OpenAiFallbackBackendClient
import com.example.data.ai.PrimaryAiProvider
import com.example.data.ai.QuotaExhaustedException
import com.example.data.ai.SubtitleBatchExecutionOutcome
import com.example.data.ai.SubtitleFallbackOrchestrator
import com.example.data.ai.SubtitleFallbackPolicy
import com.example.data.ai.TransientRateLimitException
import com.example.data.ai.TranslationAiService
import com.example.data.model.CoverageStatus
import com.example.data.model.DialogueEvent
import com.example.data.model.DialogueLensProject
import com.example.data.model.DialogueType
import com.example.data.model.Speaker
import com.example.data.model.SubtitleSourceKind
import com.example.data.model.VideoSource
import com.example.data.model.VideoSourceKind
import com.example.data.subtitle.SubtitleParser
import com.example.domain.analysis.TranscriptCoverageLedger
import com.example.domain.pipeline.Scout2IndependentReviewer
import com.example.domain.playback.PlaybackReadinessController
import com.example.domain.playback.PlaybackReadinessState
import com.example.domain.playback.UserPlaybackIntent
import com.example.ui.setup.extractYouTubeId
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StandaloneOverhaulRegressionTest {

    @Test
    fun geminiRestClientSendsHeaderKeyAndYouTubeVideoMetadataOffsets() = runBlocking {
        var capturedUrl = ""
        var capturedHeaderKey = ""
        var capturedBody = ""

        val okHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                capturedUrl = req.url.toString()
                capturedHeaderKey = req.header("x-goog-api-key").orEmpty()
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBody = buf.readUtf8()

                val payload = JSONObject()
                    .put("summary", "Two hosts talking")
                    .put("noSpeechConfirmed", false)
                    .put("speakerUpdates", JSONArray())
                    .put(
                        "cues",
                        JSONArray().put(
                            JSONObject()
                                .put("startSec", 42.0)
                                .put("endSec", 44.5)
                                .put("sourceText", "大丈夫だよ！")
                                .put("naturalTranslation", "It's totally fine!")
                                .put("literalTranslation", "It is okay!")
                                .put("romanization", "Daijoubu da yo!")
                                .put("dialogueType", "SPOKEN")
                                .put("speakerSlot", "A")
                                .put("speakerPosition", "CENTER")
                                .put("anchorX", 0.5)
                                .put("anchorY", 0.3)
                                .put("deadSpaceZone", "TOP_RIGHT")
                                .put("avoidBoxes", JSONArray())
                                .put("contextReason", "Warm reassuring tone")
                                .put("culturalNote", "")
                        )
                    ).toString()

                val geminiEnvelope = JSONObject()
                    .put(
                        "candidates",
                        JSONArray().put(
                            JSONObject()
                                .put("finishReason", "STOP")
                                .put(
                                    "content",
                                    JSONObject().put(
                                        "parts",
                                        JSONArray().put(JSONObject().put("text", payload))
                                    )
                                )
                        )
                    ).toString()

                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(geminiEnvelope.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val service = TranslationAiService(
            geminiClient = GeminiRestClient(
                httpClient = okHttp,
                apiKeyProvider = { "AIzaTestStandaloneKey1234" },
            )
        )

        val result = service.transcribeYouTubeVideoWindow(
            videoId = "dQw4w9WgXcQ",
            windowStartSec = 40,
            windowEndSec = 80,
            totalDurationSec = 240,
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            preferLiteModel = false,
        )

        assertTrue(result.isSuccess)
        assertTrue(capturedUrl.contains(AiModelConfig.GEMINI_PRIMARY_MODEL))
        assertFalse("API key must stay in header, not URL", capturedUrl.contains("AIza"))
        assertEquals("AIzaTestStandaloneKey1234", capturedHeaderKey)

        val reqJson = JSONObject(capturedBody)
        val firstPart = reqJson.getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
            .getJSONObject(0)
        val videoMeta = firstPart.getJSONObject("videoMetadata")
        assertEquals("40s", videoMeta.getString("startOffset"))
        assertEquals("80s", videoMeta.getString("endOffset"))
        assertEquals("It's totally fine!", result.getOrThrow().cues.first().naturalTranslation)
    }

    @Test
    fun geminiErrorClassificationSeparatesRpmBurstFromPermanentQuota() {
        val rpmErr = GeminiRestClient.classifyHttpError(
            429,
            """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"Too many requests per minute, slow down"}}""",
        )
        assertTrue(rpmErr is TransientRateLimitException)
        assertFalse(TranslationAiService.isQuotaOrCreditExhaustedError(rpmErr))

        val quotaErr = GeminiRestClient.classifyHttpError(
            429,
            """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"You exceeded your current quota, check billing."}}""",
        )
        assertTrue(quotaErr is QuotaExhaustedException)
        assertTrue(TranslationAiService.isQuotaOrCreditExhaustedError(quotaErr))

        val missingErr = MissingApiKeyException("Missing key")
        assertTrue(TranslationAiService.isAuthOrKeyError(missingErr))
        assertFalse(TranslationAiService.isQuotaOrCreditExhaustedError(missingErr))
    }

    @Test
    fun pureKanjiJapaneseIsNotErasedAndUnspacedJapaneseNegationDetected() {
        val kanjiKept = TranslationAiService.sanitizeParsedTranslation(
            sourceText = "It's fine",
            rawNaturalTranslation = "大丈夫",
            sourceLanguage = "English",
            targetLanguage = "Japanese",
        )
        assertEquals("大丈夫", kanjiKept)

        val negCompare = Scout2IndependentReviewer.evaluateSemanticEquivalence("学校に行く", "学校に行かない")
        assertTrue("Unspaced Japanese negation flip must be caught", negCompare.hasCriticalDivergence)
    }

    @Test
    fun apiKeyVaultPersistsMasksAndPrimaryProvider() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val vault = ApiKeyVault(
            context = context,
            buildConfigGeminiKey = { "GEMINI_API_KEY_DEFAULT_VALUE" },
            buildConfigOpenAiKey = { "OPENAI_API_KEY_DEFAULT_VALUE" },
        )
        vault.clearAllKeys()
        assertFalse(vault.snapshot.value.hasGeminiKey)
        assertFalse(vault.snapshot.value.hasOpenAiKey)

        vault.setGeminiApiKey("AIzaSyTestKey9876")
        vault.setOpenAiApiKey("openai-test-key-4321")
        vault.setPrimaryProvider(PrimaryAiProvider.OPENAI_PRIMARY)

        assertEquals("AIzaSyTestKey9876", vault.getEffectiveGeminiApiKey())
        assertEquals("openai-test-key-4321", vault.getEffectiveOpenAiApiKey())
        assertEquals(PrimaryAiProvider.OPENAI_PRIMARY, vault.getPrimaryProvider())
        assertTrue(vault.snapshot.value.geminiKeyMask.contains("••••"))
        vault.clearAllKeys()
    }

    @Test
    fun extractYouTubeIdRejectsNonYouTubeJapaneseStreamingUrls() {
        assertEquals("dQw4w9WgXcQ", extractYouTubeId("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", extractYouTubeId("https://youtu.be/dQw4w9WgXcQ?t=12"))
        assertEquals("dQw4w9WgXcQ", extractYouTubeId("https://m.youtube.com/shorts/dQw4w9WgXcQ"))
        assertNull(extractYouTubeId("https://tver.jp/episodes123"))
        assertNull(extractYouTubeId("https://abema.tv/video/abcdefghijk"))
        assertNull(extractYouTubeId("https://example.jp/watch/12345678901"))
    }

    @Test
    fun coverageLedgerPreservesTrailingTailWhenNestedIntervalRecorded() {
        val ledger = TranscriptCoverageLedger()
        ledger.reset(durationMs = 100_000L, source = SubtitleSourceKind.AI_DRAFT)
        ledger.recordOutcome(
            startMs = 0L,
            endMs = 100_000L,
            status = CoverageStatus.VERIFIED_DIALOGUE,
            source = SubtitleSourceKind.AI_DRAFT,
            dialogueCount = 10,
        )
        ledger.recordOutcome(
            startMs = 20_000L,
            endMs = 40_000L,
            status = CoverageStatus.VERIFIED_SILENCE,
            source = SubtitleSourceKind.AI_DRAFT,
        )
        assertEquals(100_000L, ledger.continuousVerifiedLeadFrom(0L))
    }

    @Test
    fun playbackReadinessHandlesLiveCaptureResetAndKeyframeSeekSnap() {
        val controller = PlaybackReadinessController()
        val ledger = TranscriptCoverageLedger()
        ledger.reset(durationMs = 120_000L, source = SubtitleSourceKind.AI_DRAFT)

        controller.setLiveCaptureMode(true)
        val resetSnap = controller.resetForMedia(
            initialPositionMs = 0L,
            durationMs = 120_000L,
            requiresCoverageGate = true,
            initialIntent = UserPlaybackIntent.PLAY,
        )
        assertEquals(PlaybackReadinessState.READY_PAUSED, resetSnap.state)

        // Seek to 60_000ms, player keyframe-snaps to 56_000ms (>1.8s away)
        controller.onUserSeekRequested(60_000L, ledger, nowEpochMs = 1_000L)
        val afterTimeout = controller.onPlayerPositionSample(
            reportedPositionMs = 56_000L,
            playerIsPlaying = true,
            ledger = ledger,
            nowEpochMs = 4_500L,
        )
        assertEquals(56_000L, afterTimeout.diagnostics.currentPositionMs)
    }

    @Test
    fun subtitleExportersApplySubtitleOffsetAndEscapeAssBraces() {
        val project = DialogueLensProject(
            id = "p_offset",
            title = "Offset Test",
            createdAtEpochMs = 0L,
            videoSource = VideoSource(
                kind = VideoSourceKind.LOCAL_MP4,
                uriString = "file:///x.mp4",
                displayName = "x.mp4",
                durationMs = 20_000L,
                width = 1920,
                height = 1080,
            ),
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            subtitleOffsetMs = 1_500L,
            shots = emptyList(),
            faceTracks = emptyList(),
            speakers = listOf(
                Speaker(
                    id = "spk_a",
                    defaultLabel = "Speaker A",
                    customName = "Kenji, Jr.",
                    accentIndex = -1,
                    isLocked = true,
                )
            ),
            dialogueEvents = listOf(
                DialogueEvent(
                    id = "e1",
                    startTimeMs = 2_000L,
                    endTimeMs = 4_000L,
                    sourceText = "行くぞ",
                    translatedText = "Let's {go}!",
                    speakerId = "spk_a",
                    speakerConfidence = 0.9f,
                    faceTrackId = null,
                    faceConfidence = 0f,
                    shotId = "s1",
                    dialogueType = DialogueType.SPOKEN,
                )
            ),
        )
        val srt = SubtitleParser.exportFormatted(project, SubtitleParser.SubtitleExportFormat.SRT)
        assertTrue(srt.contains("00:00:03,500 --> 00:00:05,500"))

        val ass = SubtitleParser.exportFormatted(project, SubtitleParser.SubtitleExportFormat.ASS)
        assertTrue(ass.contains("0:00:03.50,0:00:05.50"))
        assertTrue(ass.contains("Let's \\{go\\}!"))
        assertFalse(ass.contains("Kenji, Jr."))
    }

    @Test
    fun orchestratorReportsFailureInsteadOfCompletedWhenAllGeminiChunksFail() = runBlocking {
        val orchestrator = SubtitleFallbackOrchestrator(OpenAiFallbackBackendClient())
        val evt = DialogueEvent(
            id = "e1",
            startTimeMs = 0L,
            endTimeMs = 2_000L,
            sourceText = "おはよう",
            translatedText = "",
            speakerId = null,
            speakerConfidence = 0.5f,
            faceTrackId = null,
            faceConfidence = 0f,
            shotId = "s1",
            needsTranslation = true,
        )
        val outcome = orchestrator.translateSubtitleBatches(
            events = listOf(evt),
            sourceLanguage = "Japanese",
            targetLanguage = "English",
            glossary = emptyList(),
            policy = SubtitleFallbackPolicy(openAiFallbackEnabled = false),
            geminiTranslateBatch = { _, _, _ -> Result.failure(IllegalStateException("Network 500")) },
            onBatchTranslated = { _, _, _ -> },
        )
        assertTrue(outcome is SubtitleBatchExecutionOutcome.FailedOrCancelled)
        assertEquals(0, outcome.translatedCount)
    }

    @Test
    fun languageDetectionPreservesAlreadyEnglishAndBuildsVideoWideRoster() {
        assertTrue(com.example.data.ai.LanguageDetectionHelper.shouldSkipTranslation("Wait—are you serious right now?", "English"))
        assertTrue(com.example.data.ai.LanguageDetectionHelper.shouldSkipTranslation("I don't think that's going to work.", "en"))
        assertFalse(com.example.data.ai.LanguageDetectionHelper.shouldSkipTranslation("雨が強くなってきたね。", "English"))
        assertFalse(com.example.data.ai.LanguageDetectionHelper.shouldSkipTranslation("Arigatou gozaimasu, sensei!", "English"))
        assertFalse(com.example.data.ai.LanguageDetectionHelper.shouldSkipTranslation("Wait—are you serious right now?", "Japanese"))

        val roster = com.example.data.ai.LanguageDetectionHelper.buildVideoWideSpeakerRosterBlock(
            listOf(
                Speaker(id = "spk_a", defaultLabel = "Speaker A", customName = "Kenji", voicePitchHz = 124f, preferredScreenSideX = 0.25f),
                Speaker(id = "spk_b", defaultLabel = "Speaker B", customName = "Sora", voicePitchHz = 218f, preferredScreenSideX = 0.74f, visualVoiceNotes = "trench coat, bright voice"),
            )
        )
        assertTrue(roster.contains("Slot A (Kenji)"))
        assertTrue(roster.contains("low/deep voice"))
        assertTrue(roster.contains("Slot B (Sora)"))
        assertTrue(roster.contains("trench coat"))
        assertTrue(roster.contains("next unused slot (C)"))
    }

    @Test
    fun balloonLayoutEngineKeepsSoraBalloonOnRightSideOfTwoShot() {
        val demo = com.example.data.project.DemoScenarioFactory.createDemoProject()
        assertEquals(com.example.data.model.BubbleVisualStyle.MANGA_INK, com.example.data.model.BalloonStyleSettings().visualStyle)

        val engine = com.example.domain.layout.BalloonLayoutEngine()
        val soraPlaced = engine.computeLayout(
            project = demo,
            currentMs = 5_000L,
            styleSettings = demo.styleSettings.copy(visualStyle = com.example.data.model.BubbleVisualStyle.MANGA_INK),
        )
        assertEquals(1, soraPlaced.size)
        val rect = soraPlaced.first().rect
        assertTrue(
            "Sora's balloon (right speaker x=0.74) must stay on the right side instead of jumping over Kenji, got centerX=${rect.centerX}",
            rect.centerX > 0.50f,
        )
    }

    @Test
    fun backgroundPrepStateTriggersHandoffAtTwelveSeconds() {
        val under = com.example.ui.state.BackgroundPrepState(isPreparing = true, elapsedMs = 11_999L)
        val atThreshold = com.example.ui.state.BackgroundPrepState(isPreparing = true, elapsedMs = 12_000L)
        val finished = com.example.ui.state.BackgroundPrepState(isPreparing = false, elapsedMs = 15_000L, isReadyToWatch = true)

        assertFalse(under.exceedsTwelveSeconds)
        assertTrue(atThreshold.exceedsTwelveSeconds)
        assertFalse(finished.exceedsTwelveSeconds)
    }
}

