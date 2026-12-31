package com.example.data.ai

import android.graphics.Bitmap
import android.util.Log
import com.example.data.model.DeadSpaceZone
import com.example.data.model.DialogueEvent
import com.example.data.model.DialogueType
import com.example.data.model.GlossaryEntry
import com.example.data.model.NormalizedRect
import com.example.data.model.Speaker
import com.example.domain.analysis.LookaheadWindowPlanner
import com.example.domain.analysis.TranscriptionOutcome
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.json.JSONException
import org.json.JSONObject
import kotlin.math.roundToInt

private const val TAG = "TranslationAiService"

/**
 * Raised when a single Gemini response hits its output token ceiling (finishReason == MAX_TOKENS
 * or truncated JSON output). Callers split the input batch into smaller chunks and retry on
 * Gemini rather than treating this as quota exhaustion or switching providers.
 */
class OutputLimitTruncatedException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

data class AiTranslatedLine(
    val id: String,
    val naturalTranslation: String,
    val literalTranslation: String,
    val romanization: String,
    val dialogueTypeHint: DialogueType,
    val speakerTurnHint: String,
    val suggestedSpeakerSlot: String = "UNCERTAIN",
    val contextReason: String = "",
    val culturalNote: String = "",
)

data class AiTranscribedCue(
    val startMs: Long,
    val endMs: Long,
    val sourceText: String,
    val naturalTranslation: String,
    val literalTranslation: String,
    val romanization: String,
    val dialogueType: DialogueType,
    val suggestedSpeakerSlot: String,
    val contextReason: String,
    val culturalNote: String,
    val speakerPosition: String = "CENTER",
    val anchorX: Float? = null,
    val anchorY: Float? = null,
    val deadSpaceZone: DeadSpaceZone = DeadSpaceZone.AUTO,
    val avoidBoxes: List<NormalizedRect> = emptyList(),
)

data class AiCastSlotAssignment(
    val slot: String,
    val displayName: String,
    val isRolePlaceholder: Boolean,
    val rationale: String = "",
    val visualVoiceNotes: String = "",
    val isVisuallyConfirmed: Boolean = true,
)

data class AiCastDiscoveryResult(
    val assignments: List<AiCastSlotAssignment> = emptyList(),
    val summary: String = "",
    val groundingQueries: List<String> = emptyList(),
    val groundingSources: List<String> = emptyList(),
)

data class AiYouTubeTranscriptionResult(
    val cues: List<AiTranscribedCue> = emptyList(),
    val speakerUpdates: List<AiCastSlotAssignment> = emptyList(),
    val summary: String = "",
    val outcome: TranscriptionOutcome = if (cues.isNotEmpty()) {
        TranscriptionOutcome.DIALOGUE_DETECTED
    } else {
        TranscriptionOutcome.EMPTY_UNCONFIRMED
    },
    val noSpeechConfirmed: Boolean = false,
    val invalidCueCount: Int = 0,
    val outOfBoundsCueCount: Int = 0,
    val discardedDuplicateCount: Int = 0,
    val diagnosticNote: String = "",
)

data class AiAudioTranscriptionResult(
    val cues: List<AiTranscribedCue> = emptyList(),
    val outcome: TranscriptionOutcome = if (cues.isNotEmpty()) {
        TranscriptionOutcome.DIALOGUE_DETECTED
    } else {
        TranscriptionOutcome.EMPTY_UNCONFIRMED
    },
    val noSpeechConfirmed: Boolean = false,
    val invalidCueCount: Int = 0,
    val diagnosticNote: String = "",
    val modelUsed: String = "",
)

class TranslationAiService(
    private val geminiClient: GeminiRestClient = GeminiRestClient(),
    private val primaryModelName: String = AiModelConfig.GEMINI_PRIMARY_MODEL,
    private val liteModelName: String = AiModelConfig.GEMINI_LITE_MODEL,
) {

    fun hasConfiguredGeminiKey(): Boolean = geminiClient.hasApiKey()

    private val speakerUpdatesProperty = GeminiSchema.array(
        items = GeminiSchema.obj(
            properties = mapOf(
                "slot" to GeminiSchema.enumeration(
                    values = listOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L"),
                    description = "Speaker slot (A-L) matching session roster"
                ),
                "displayName" to GeminiSchema.string(
                    description = "Real name when spoken/shown/implied, OR concise 1-3 word role (max 22 chars, e.g., 'Scooter Driver', 'Radio Host', 'News Anchor')"
                ),
                "isRolePlaceholder" to GeminiSchema.boolean(
                    description = "True if descriptive role/unconfirmed appearance, false if confirmed real character/person name"
                ),
                "isVisuallyConfirmed" to GeminiSchema.boolean(
                    description = "True ONLY when the speaker's real name is visibly shown on a lower-third/chyron/title card, explicitly spoken/addressed in dialogue, or unmistakably visually confirmed on camera."
                ),
                "rationale" to GeminiSchema.string(
                    description = "Brief 3-8 word reason from on-screen visuals, chyron, or spoken dialogue clues"
                ),
                "visualVoiceNotes" to GeminiSchema.string(
                    description = "Concise visual/voice clue for tracking across cuts (e.g. 'Man in brown blazer on right, baritone voice')"
                ),
            ),
        ),
        description = "Newly spotted speakers or mid-video real-name visual confirmations"
    )

    private val translationResponseSchema = GeminiSchema.obj(
        properties = mapOf(
            "lines" to GeminiSchema.array(
                items = GeminiSchema.obj(
                    properties = mapOf(
                        "id" to GeminiSchema.string(description = "Original event id"),
                        "naturalTranslation" to GeminiSchema.string(
                            description = "Concise, punchy manga speech-balloon translation preserving tone, register, honorifics, slang, and dialogue continuity"
                        ),
                        "literalTranslation" to GeminiSchema.string(
                            description = "Closer word-for-word translation for language learners"
                        ),
                        "romanization" to GeminiSchema.string(
                            description = "Optional phonetic romanization if non-Latin script, otherwise empty string"
                        ),
                        "dialogueType" to GeminiSchema.enumeration(
                            values = listOf(
                                "SPOKEN",
                                "OFF_SCREEN_LEFT",
                                "OFF_SCREEN_RIGHT",
                                "OFF_SCREEN_BEHIND",
                                "VOICE_OVER",
                                "NARRATION",
                                "INTERNAL_MONOLOGUE",
                                "SOUND_DESCRIPTION"
                            ),
                            description = "Inferred dialogue presentation category"
                        ),
                        "speakerSlot" to GeminiSchema.enumeration(
                            values = listOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "UNCERTAIN"),
                            description = "Most likely speaker slot (A-L) inferred from conversational context, direct address, Q&A flow, register, and acoustic voice cues"
                        ),
                        "turnHint" to GeminiSchema.enumeration(
                            values = listOf("SAME_SPEAKER", "ALTERNATE_SPEAKER", "UNCERTAIN"),
                            description = "Conversational turn-taking hint relative to previous line"
                        ),
                        "contextReason" to GeminiSchema.string(
                            description = "Concise 4-8 word explanation of the conversational/audio clue identifying the speaker"
                        ),
                        "culturalNote" to GeminiSchema.string(
                            description = "Optional 1-sentence note on idiom, honorific nuance, or wordplay (empty string if straightforward)"
                        ),
                    ),
                ),
                description = "Translated and speaker-attributed dialogue lines in matching order"
            ),
            "speakerUpdates" to speakerUpdatesProperty,
        )
    )

    private val audioTranscriptionSchema = GeminiSchema.obj(
        properties = mapOf(
            "noSpeechConfirmed" to GeminiSchema.boolean(
                description = "Set true ONLY when this audio clip genuinely contains zero audible speech or meaningful sound throughout the entire clip. Set false whenever any speech exists or when uncertain."
            ),
            "cues" to GeminiSchema.array(
                items = GeminiSchema.obj(
                    properties = mapOf(
                        "startOffsetSec" to GeminiSchema.number(description = "Start offset in seconds within this audio chunk (0.0 based)"),
                        "endOffsetSec" to GeminiSchema.number(description = "End offset in seconds within this audio chunk"),
                        "sourceText" to GeminiSchema.string(description = "Verbatim spoken transcription or [SFX description] in source language"),
                        "naturalTranslation" to GeminiSchema.string(description = "Concise natural manga speech-balloon translation"),
                        "literalTranslation" to GeminiSchema.string(description = "Literal learner translation"),
                        "romanization" to GeminiSchema.string(description = "Phonetic romanization if non-Latin, else empty string"),
                        "dialogueType" to GeminiSchema.enumeration(
                            values = listOf("SPOKEN", "OFF_SCREEN_LEFT", "OFF_SCREEN_RIGHT", "OFF_SCREEN_BEHIND", "VOICE_OVER", "NARRATION", "SOUND_DESCRIPTION"),
                            description = "Dialogue or ambient sound classification"
                        ),
                        "speakerSlot" to GeminiSchema.enumeration(
                            values = listOf("A", "B", "C", "D", "E", "F", "UNCERTAIN"),
                            description = "Consistent speaker label across lines in this clip"
                        ),
                        "contextReason" to GeminiSchema.string(description = "Short 4-8 word acoustic/context clue"),
                        "culturalNote" to GeminiSchema.string(description = "Optional 1-sentence cultural/idiom/slang note, else empty string"),
                    ),
                ),
                description = "Chronological timed speech & SFX cues extracted from the audio"
            )
        )
    )

    private val speakerContextSchema = GeminiSchema.obj(
        properties = mapOf(
            "lines" to GeminiSchema.array(
                items = GeminiSchema.obj(
                    properties = mapOf(
                        "id" to GeminiSchema.string(description = "Original event id"),
                        "speakerSlot" to GeminiSchema.enumeration(
                            values = listOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "UNCERTAIN"),
                            description = "Likely speaker slot matching roster (A-L) using visual keyframes, conversational context, and acoustic pitch/voice cues"
                        ),
                        "turnHint" to GeminiSchema.enumeration(
                            values = listOf("SAME_SPEAKER", "ALTERNATE_SPEAKER", "UNCERTAIN"),
                            description = "Conversational turn relationship to prior line"
                        ),
                        "dialogueType" to GeminiSchema.enumeration(
                            values = listOf(
                                "SPOKEN",
                                "OFF_SCREEN_LEFT",
                                "OFF_SCREEN_RIGHT",
                                "OFF_SCREEN_BEHIND",
                                "VOICE_OVER",
                                "NARRATION",
                                "INTERNAL_MONOLOGUE",
                                "SOUND_DESCRIPTION"
                            ),
                            description = "Dialogue presentation type"
                        ),
                        "contextReason" to GeminiSchema.string(
                            description = "Short 4-8 word reason explaining visual, conversation & audio cues"
                        ),
                    ),
                ),
                description = "Speaker attribution reasoning per dialogue event"
            ),
            "speakerUpdates" to speakerUpdatesProperty,
        )
    )

    private val castRosterSchema = GeminiSchema.obj(
        properties = mapOf(
            "summary" to GeminiSchema.string(
                description = "Concise 1-sentence summary of who is speaking or credited in this video"
            ),
            "assignments" to GeminiSchema.array(
                items = GeminiSchema.obj(
                    properties = mapOf(
                        "slot" to GeminiSchema.enumeration(
                            values = listOf("A", "B", "C", "D", "E", "F", "G", "H"),
                            description = "Speaker slot letter"
                        ),
                        "displayName" to GeminiSchema.string(
                            description = "Real name when identified, OR concise movie-credit role (e.g., Host, Interviewer) when unnamed"
                        ),
                        "isRolePlaceholder" to GeminiSchema.boolean(
                            description = "True if generic movie-credit role, false if real name/handle"
                        ),
                        "rationale" to GeminiSchema.string(
                            description = "Brief 3-8 word explanation from metadata, search, or scene clues"
                        ),
                        "visualVoiceNotes" to GeminiSchema.string(
                            description = "Optional concise visual or voice trait"
                        ),
                    ),
                ),
                description = "Cast names or movie-credit roles mapped onto slots A-H"
            ),
        )
    )

    private val youtubeVideoTranscriptionSchema = GeminiSchema.obj(
        properties = mapOf(
            "summary" to GeminiSchema.string(
                description = "Concise 1-sentence overview of the speakers and scene in this video segment"
            ),
            "noSpeechConfirmed" to GeminiSchema.boolean(
                description = "Set true ONLY when you listened to the entire requested segment and confirmed there is genuinely zero audible speech or meaningful sound. NEVER set true if speech exists or if uncertain."
            ),
            "speakerUpdates" to speakerUpdatesProperty,
            "cues" to GeminiSchema.array(
                items = GeminiSchema.obj(
                    properties = mapOf(
                        "startSec" to GeminiSchema.number(
                            description = "Absolute start timestamp in seconds within the full YouTube video (e.g. 12.5)"
                        ),
                        "endSec" to GeminiSchema.number(
                            description = "Absolute end timestamp in seconds within the full YouTube video (e.g. 15.2)"
                        ),
                        "sourceText" to GeminiSchema.string(
                            description = "Verbatim spoken line or concise [SFX / music] description in the spoken language"
                        ),
                        "naturalTranslation" to GeminiSchema.string(
                            description = "Concise natural line in the target language sized for a comic speech balloon"
                        ),
                        "literalTranslation" to GeminiSchema.string(
                            description = "Closer literal translation if translating, else empty string"
                        ),
                        "romanization" to GeminiSchema.string(
                            description = "Phonetic romanization if non-Latin script, else empty string"
                        ),
                        "dialogueType" to GeminiSchema.enumeration(
                            values = listOf(
                                "SPOKEN",
                                "OFF_SCREEN_LEFT",
                                "OFF_SCREEN_RIGHT",
                                "OFF_SCREEN_BEHIND",
                                "VOICE_OVER",
                                "NARRATION",
                                "SOUND_DESCRIPTION",
                            ),
                            description = "Dialogue or ambient sound classification"
                        ),
                        "speakerSlot" to GeminiSchema.enumeration(
                            values = listOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "UNCERTAIN"),
                            description = "Consistent speaker slot letter matching voice and on-screen person, or UNCERTAIN if brief clip voice / unclear"
                        ),
                        "speakerPosition" to GeminiSchema.enumeration(
                            values = listOf(
                                "LEFT",
                                "CENTER_LEFT",
                                "CENTER",
                                "CENTER_RIGHT",
                                "RIGHT",
                                "OFF_SCREEN_LEFT",
                                "OFF_SCREEN_RIGHT",
                                "OFF_SCREEN_BEHIND",
                                "VOICE_OVER",
                            ),
                            description = "Where the active speaker appears on screen during this line"
                        ),
                        "anchorX" to GeminiSchema.number(
                            description = "Normalized horizontal screen position of the speaking person's MOUTH center (0.12=far left, 0.50=center, 0.88=far right)"
                        ),
                        "anchorY" to GeminiSchema.number(
                            description = "Normalized vertical screen position of the speaking person's LIPS/MOUTH (0.16..0.34 in normal studio/desk/waist-up shots, 0.35..0.52 only if head is vertically centered/close-up, NEVER chest/tie/shoulders)"
                        ),
                        "deadSpaceZone" to GeminiSchema.enumeration(
                            values = listOf(
                                "AUTO",
                                "TOP_LEFT",
                                "TOP_CENTER",
                                "TOP_RIGHT",
                                "MID_LEFT",
                                "MID_RIGHT",
                                "BOTTOM_LEFT",
                                "BOTTOM_CENTER",
                                "BOTTOM_RIGHT",
                            ),
                            description = "Cleanest open background dead-space pocket (empty wall, sky, open margin) near the speaker with ZERO faces, hands, or graphics"
                        ),
                        "avoidBoxes" to GeminiSchema.array(
                            items = GeminiSchema.obj(
                                properties = mapOf(
                                    "left" to GeminiSchema.number(description = "Normalized left edge 0..1"),
                                    "top" to GeminiSchema.number(description = "Normalized top edge 0..1"),
                                    "right" to GeminiSchema.number(description = "Normalized right edge 0..1"),
                                    "bottom" to GeminiSchema.number(description = "Normalized bottom edge 0..1"),
                                ),
                            ),
                            description = "Optional boxes for OTHER visible faces (non-speakers) or on-screen chyrons/lower-thirds to avoid covering"
                        ),
                        "contextReason" to GeminiSchema.string(
                            description = "Short 3-8 word visual/audio clue for speaker or delivery"
                        ),
                        "culturalNote" to GeminiSchema.string(
                            description = "Optional 1-sentence note on idiom or nuance, else empty string"
                        ),
                    ),
                ),
                description = "Chronological timed dialogue & SFX cues for the requested YouTube video window"
            ),
        )
    )

    suspend fun testConnection(): Result<String> {
        val startedMs = android.os.SystemClock.elapsedRealtime()
        return pingFlashLiteHealth().map { elapsed ->
            val ms = elapsed.coerceAtLeast(1L)
            AppCheckDiagnostics.updateStatus("Gemini Direct API", "$liteModelName · ${ms}ms", true)
            "Connected to $liteModelName (${ms}ms)"
        }.onFailure { err ->
            AppCheckDiagnostics.updateStatus(
                "Gemini Direct API",
                err.message?.take(60) ?: "Connection failed",
                false,
            )
        }
    }

    suspend fun pingFlashLiteHealth(): Result<Long> {
        val startedMs = android.os.SystemClock.elapsedRealtime()
        return try {
            withTimeout(10_000L) {
                geminiClient.generateContent(
                    modelName = liteModelName,
                    parts = listOf(GeminiPart.Text("OK")),
                    generationConfig = GeminiGenerationConfig(
                        maxOutputTokens = 8,
                        temperature = 0.0f,
                    ),
                )
            }
            val elapsed = (android.os.SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
            Result.success(elapsed)
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "Flash-Lite heartbeat ping timed out", e)
            Result.failure(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Flash-Lite heartbeat ping failed", e)
            Result.failure(e)
        }
    }

    suspend fun transcribeYouTubeVideoWindow(
        videoId: String,
        windowStartSec: Int,
        windowEndSec: Int,
        totalDurationSec: Int,
        sourceLanguage: String,
        targetLanguage: String,
        videoContext: String = "",
        knownSpeakers: List<Speaker> = emptyList(),
        glossary: List<GlossaryEntry> = emptyList(),
        preferLiteModel: Boolean = true,
        priorWindowNormalizedTexts: Set<String> = emptySet(),
        timestampClarificationRetry: Boolean = false,
    ): Result<AiYouTubeTranscriptionResult> {
        val cleanId = videoId.replace(Regex("[^0-9A-Za-z_-]"), "")
        if (cleanId.isBlank()) {
            return Result.failure(IllegalArgumentException("Invalid YouTube video ID."))
        }
        return try {
            val isSameLanguage = !sourceLanguage.equals("Auto-Detect", ignoreCase = true) &&
                sourceLanguage.equals(targetLanguage, ignoreCase = true)
            val rosterBlock = if (knownSpeakers.isNotEmpty()) {
                buildString {
                    appendLine("Current Running Speaker Glossary (STRICTLY reuse the same slot letter for returning speakers; NEVER reuse an occupied slot for a different person!):")
                    knownSpeakers.take(12).forEachIndexed { idx, spk ->
                        val slot = ('A' + idx).toString()
                        val tag = when {
                            !spk.isConfirmedCharacter -> " [UNCONFIRMED dotted gray — set isVisuallyConfirmed=true ONLY when real name is visibly shown or spoken for this exact person]"
                            spk.isRolePlaceholder -> " [placeholder role — UPGRADE with isVisuallyConfirmed=true if real name is visibly shown or spoken]"
                            else -> " [CONFIRMED]"
                        }
                        val notes = if (spk.visualVoiceNotes.isNotBlank()) " · ${spk.visualVoiceNotes}" else ""
                        val side = spk.preferredScreenSideX?.let { x ->
                            when {
                                x < 0.42f -> " · usually LEFT"
                                x > 0.58f -> " · usually RIGHT"
                                else -> " · usually CENTER"
                            }
                        }.orEmpty()
                        appendLine("  Slot $slot: ${spk.displayName}$tag$side$notes")
                    }
                    val nextUnused = if (knownSpeakers.size < 12) ('A' + knownSpeakers.size).toString() else "NONE (use UNCERTAIN for extra brief voices)"
                    appendLine("  Next unused slot for a brand-new speaker: $nextUnused")
                }
            } else ""
            val glossaryBlock = if (glossary.isNotEmpty()) {
                buildString {
                    appendLine("Glossary terms to keep consistent:")
                    glossary.forEach { g -> appendLine("  - ${g.term} -> ${g.translation}") }
                }
            } else ""

            val taskInstruction = if (isSameLanguage) {
                "Watch and listen carefully to this YouTube video from ${windowStartSec}s to ${windowEndSec}s (total length ~${totalDurationSec}s). Absorb every spoken word, who said it, where their mouth is on screen, shot cutaways, and notable sound/music cues in $targetLanguage for spatial manga speech balloons."
            } else if (sourceLanguage.equals("Auto-Detect", ignoreCase = true)) {
                "Watch and listen carefully to this YouTube video from ${windowStartSec}s to ${windowEndSec}s (total length ~${totalDurationSec}s). Detect the spoken language, transcribe every spoken word in the original language into sourceText, and translate naturally like a sharp manga localization into $targetLanguage in naturalTranslation (never copy untranslated non-$targetLanguage text into naturalTranslation), identifying who is speaking, mouth coordinates, and cutaways."
            } else {
                "Watch and listen carefully to this YouTube video from ${windowStartSec}s to ${windowEndSec}s (total length ~${totalDurationSec}s). Absorb every spoken word (source hint: $sourceLanguage), transcribe into sourceText, translate naturally like a sharp manga localization into $targetLanguage in naturalTranslation, identify who is speaking, where their mouth is on screen, and shot cutaways for spatial speech balloons."
            }

            val promptText = buildString {
                appendLine(taskInstruction)
                if (timestampClarificationRetry) {
                    appendLine("CRITICAL TIMESTAMP CORRECTION: Your previous output had timestamps outside ${windowStartSec}s–${windowEndSec}s or echoed an earlier scene. Inspect ONLY audio/video between ${windowStartSec}.0s and ${windowEndSec}.0s and emit exact absolute seconds in [${windowStartSec}.0, ${windowEndSec}.0].")
                }
                if (videoContext.isNotBlank()) {
                    appendLine("Video metadata (CONTEXT ONLY — NEVER blindly attach title celebrity names to unconfirmed faces!): $videoContext")
                }
                if (rosterBlock.isNotBlank()) append(rosterBlock)
                if (glossaryBlock.isNotBlank()) append(glossaryBlock)
                appendLine("Rules:")
                appendLine("1. Output EVERY spoken sentence, short interjection, repeated exclamation, and cross-talk turn occurring STRICTLY between ${windowStartSec}s and ${windowEndSec}s using accurate ABSOLUTE video timestamps in seconds (between ${windowStartSec}.0 and ${windowEndSec}.0 — never reset timestamps to 0, and NEVER echo dialogue from earlier minutes outside ${windowStartSec}s–${windowEndSec}s). If two speakers or the same speaker legitimately repeat a line at distinct moments inside this segment, emit BOTH occurrences with their exact timestamps.")
                appendLine("2. Break speech into crisp, compact 1-2 line manga speech-balloon cues (ideally 6-14 words, 1.4s to 4.0s each) matching exact speech timing with no missing stretches.")
                appendLine("3. STRICT SPEAKER CONSISTENCY: Match each line to speakerSlot (A-L) by face/lip movement and voice timbre. NEVER assign a new person to a slot already occupied by a different person! Either assign them the next unused slot letter (up to L) and register them in speakerUpdates, OR output speakerSlot=UNCERTAIN.")
                appendLine("4. ACCURATE LIPS/MOUTH POSITION & DEAD SPACE: Report the speaking person's actual LIPS/MOUTH center via speakerPosition AND anchorX (0.12..0.88) and anchorY (0.18..0.38 in medium shots; NEVER chest/suit/tie below chin) ONLY when you visually confirm THAT person's lips are moving. Set deadSpaceZone to the cleanest unobstructed background pocket and populate avoidBoxes for all visible faces and lower-thirds.")
                appendLine("5. STRICT VISUAL CONFIRMATION: In speakerUpdates, set isVisuallyConfirmed=true ONLY when you have direct in-video proof of that person's real name. Otherwise set isVisuallyConfirmed=false, isRolePlaceholder=true, and include visualVoiceNotes.")
                appendLine("6. Mark non-speech sound/music cues (e.g. '[applause]', '[♪ tense synth]', '[SFX: THUD]') with dialogueType=SOUND_DESCRIPTION and speakerSlot=UNCERTAIN.")
                appendLine("7. CUTAWAY & REACTION-SHOT CONTINUITY: Whenever the camera shows a listener while another voice speaks off-screen, split at the exact cut timestamp, keep the voice's speakerSlot, and tag as OFF_SCREEN_LEFT, OFF_SCREEN_RIGHT, or OFF_SCREEN_BEHIND.")
                appendLine("8. ONLY if there is genuinely zero audible speech or meaningful sound anywhere in ${windowStartSec}s–${windowEndSec}s, return an empty cues array AND set noSpeechConfirmed=true. Otherwise set noSpeechConfirmed=false.")
                appendLine("9. ALREADY-ENGLISH RULE: Whenever target output language is English and a spoken sentence is ALREADY in English (including English words inside a mixed-language video), preserve that English sentence verbatim in naturalTranslation instead of paraphrasing or altering it.")
            }

            val youtubeWatchUrl = "https://www.youtube.com/watch?v=$cleanId"
            val activeModelName = if (preferLiteModel) liteModelName else primaryModelName
            val response = withTimeout(75_000L) {
                geminiClient.generateContent(
                    modelName = activeModelName,
                    parts = listOf(
                        GeminiPart.YouTubeFileData(
                            watchUrl = youtubeWatchUrl,
                            startOffsetSec = windowStartSec.coerceAtLeast(0),
                            endOffsetSec = windowEndSec.coerceAtLeast(windowStartSec + 1),
                        ),
                        GeminiPart.Text(promptText),
                    ),
                    generationConfig = GeminiGenerationConfig(
                        responseMimeType = "application/json",
                        responseSchema = youtubeVideoTranscriptionSchema,
                        temperature = 0.2f,
                    ),
                )
            }
            if (response.finishReason == "MAX_TOKENS") {
                return Result.failure(
                    OutputLimitTruncatedException(
                        "Gemini YouTube transcription reached MAX_TOKENS for ${windowStartSec}s-${windowEndSec}s."
                    )
                )
            }
            val rawJson = response.text
                ?: return Result.failure(IllegalStateException("Gemini returned an empty transcript response."))

            Result.success(
                parseYouTubeTranscriptionPayload(
                    rawJson = rawJson,
                    windowStartSec = windowStartSec,
                    windowEndSec = windowEndSec,
                    priorWindowNormalizedTexts = priorWindowNormalizedTexts,
                    sourceLanguage = sourceLanguage,
                    targetLanguage = targetLanguage,
                )
            )
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "YouTube video AI transcription timed out ($cleanId ${windowStartSec}s-${windowEndSec}s)", e)
            Result.failure(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "YouTube video AI transcription failed ($cleanId ${windowStartSec}s-${windowEndSec}s)", e)
            Result.failure(e)
        }
    }

    suspend fun discoverCastAndRoles(
        title: String,
        channelName: String,
        description: String,
        transcriptSample: List<DialogueEvent>,
        speakers: List<Speaker>,
        shotKeyframes: List<Pair<String, Bitmap>> = emptyList(),
    ): Result<AiCastDiscoveryResult> {
        if (title.isBlank() && channelName.isBlank() && description.isBlank() && transcriptSample.isEmpty()) {
            return Result.success(AiCastDiscoveryResult())
        }
        return try {
            val sampleText = transcriptSample.take(16).joinToString("\n") { evt ->
                "  [${evt.startTimeMs / 1000}s] (${evt.speakerId ?: "?"}) ${evt.sourceText}"
            }
            val slotHints = speakers.take(8).mapIndexed { idx, spk ->
                "Slot ${('A' + idx)}: current=\"${spk.displayName}\", locked=${spk.isLocked}"
            }.joinToString("\n")

            var groundedNotes = ""
            val queries = mutableListOf<String>()
            val sources = mutableListOf<String>()

            if (title.isNotBlank() || channelName.isNotBlank() || description.isNotBlank()) {
                val researchPrompt = buildString {
                    appendLine("Identify the real people, hosts, guests, interviewers, actors, or named characters in this video using Google Search and the metadata below.")
                    if (title.isNotBlank()) appendLine("Title: $title")
                    if (channelName.isNotBlank()) appendLine("Channel/Creator: $channelName")
                    if (description.isNotBlank()) appendLine("Description excerpt: ${description.take(650)}")
                    if (sampleText.isNotBlank()) {
                        appendLine("Opening transcript lines:")
                        appendLine(sampleText)
                    }
                    appendLine("List likely speakers/participants and any role context clearly.")
                }
                val researchParts = buildList {
                    shotKeyframes.take(3).forEach { (shotId, bmp) ->
                        add(GeminiPart.Text("Scene frame ($shotId):"))
                        add(GeminiPart.BitmapImage(bmp))
                    }
                    add(GeminiPart.Text(researchPrompt))
                }
                val searchRes = runCatching {
                    withTimeout(18_000L) {
                        geminiClient.generateContent(
                            modelName = primaryModelName,
                            parts = researchParts,
                            generationConfig = GeminiGenerationConfig(temperature = 0.2f),
                            enableGoogleSearch = true,
                        )
                    }
                }.getOrNull()
                if (searchRes != null) {
                    groundedNotes = searchRes.text.orEmpty().trim()
                    queries.addAll(searchRes.groundingQueries)
                    sources.addAll(searchRes.groundingSources)
                }
            }

            val extractionPrompt = buildString {
                appendLine("Map slots A through H to speaker names inspired by movie cast credits.")
                if (title.isNotBlank()) appendLine("Video Title: $title")
                if (channelName.isNotBlank()) appendLine("Channel/Creator: $channelName")
                if (description.isNotBlank()) appendLine("Description: ${description.take(600)}")
                if (groundedNotes.isNotBlank()) {
                    appendLine("Web Search & Context Findings:")
                    appendLine(groundedNotes.take(1500))
                }
                if (slotHints.isNotBlank()) {
                    appendLine("Current Slots:")
                    appendLine(slotHints)
                }
                if (sampleText.isNotBlank()) {
                    appendLine("Dialogue Lines:")
                    appendLine(sampleText)
                }
                appendLine("Rules:")
                appendLine("1. If a real name/channel host/character name is confidently known from title, metadata, search, dialogue intro ('I'm Maya'), or nameplate visible in a frame, use that concise name (1-3 words max) and set isRolePlaceholder=false.")
                appendLine("2. If the speaker is unnamed or incidental, assign a crisp descriptive role such as 'Host', 'Interviewer', 'Guest' and set isRolePlaceholder=true.")
                appendLine("3. Never output 'Speaker A', 'Speaker B', or 'Unknown'. Always give each active slot either a real name or a concise role.")
            }
            val extractionParts = buildList {
                shotKeyframes.take(3).forEach { (shotId, bmp) ->
                    add(GeminiPart.Text("Scene frame ($shotId):"))
                    add(GeminiPart.BitmapImage(bmp))
                }
                add(GeminiPart.Text(extractionPrompt))
            }
            val rosterResponse = withTimeout(18_000L) {
                geminiClient.generateContent(
                    modelName = primaryModelName,
                    parts = extractionParts,
                    generationConfig = GeminiGenerationConfig(
                        responseMimeType = "application/json",
                        responseSchema = castRosterSchema,
                        temperature = 0.2f,
                    ),
                )
            }
            val rawJson = rosterResponse.text
                ?: return Result.success(
                    AiCastDiscoveryResult(
                        groundingQueries = queries.distinct(),
                        groundingSources = sources.distinct().take(6),
                    )
                )

            val root = parseJsonObjectLenient(rawJson)
            val summary = root.optString("summary", "").trim()
            val arr = root.optJSONArray("assignments")
            val validCastSlots = setOf("A", "B", "C", "D", "E", "F", "G", "H")
            val assignments = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val slot = obj.optString("slot", "").trim().uppercase()
                        val displayName = obj.optString("displayName", "").trim()
                        if (slot in validCastSlots && displayName.isNotBlank()) {
                            add(
                                AiCastSlotAssignment(
                                    slot = slot,
                                    displayName = displayName.take(28),
                                    isRolePlaceholder = obj.optBoolean("isRolePlaceholder", false),
                                    rationale = obj.optString("rationale", "").trim(),
                                    visualVoiceNotes = obj.optString("visualVoiceNotes", "").trim().take(80),
                                )
                            )
                        }
                    }
                }
            }
            Result.success(
                AiCastDiscoveryResult(
                    assignments = assignments,
                    summary = summary,
                    groundingQueries = queries.distinct(),
                    groundingSources = sources.distinct().take(6),
                )
            )
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "Cast discovery timed out", e)
            Result.failure(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Cast discovery failed", e)
            Result.failure(e)
        }
    }

    suspend fun transcribeAndTranslateAudio(
        wavBytes: ByteArray,
        chunkStartMs: Long,
        sourceLanguage: String,
        targetLanguage: String,
        glossary: List<GlossaryEntry> = emptyList(),
        audioMimeType: String = "audio/wav",
        preferLiteModel: Boolean = true,
    ): Result<List<AiTranscribedCue>> {
        return transcribeAndTranslateAudioDetailed(
            wavBytes = wavBytes,
            chunkStartMs = chunkStartMs,
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            glossary = glossary,
            audioMimeType = audioMimeType,
            preferLiteModel = preferLiteModel,
        ).map { it.cues }
    }

    suspend fun transcribeAndTranslateAudioDetailed(
        wavBytes: ByteArray,
        chunkStartMs: Long,
        sourceLanguage: String,
        targetLanguage: String,
        glossary: List<GlossaryEntry> = emptyList(),
        audioMimeType: String = "audio/wav",
        preferLiteModel: Boolean = true,
        chunkDurationMs: Long = 0L,
        priorContextLines: List<String> = emptyList(),
        knownSpeakers: List<Speaker> = emptyList(),
    ): Result<AiAudioTranscriptionResult> {
        if (wavBytes.isEmpty()) {
            return Result.success(
                AiAudioTranscriptionResult(
                    outcome = TranscriptionOutcome.EMPTY_UNCONFIRMED,
                    diagnosticNote = "Empty audio buffer",
                )
            )
        }
        return try {
            val glossaryBlock = if (glossary.isNotEmpty()) {
                buildString {
                    appendLine("Follow these consistent glossary terms:")
                    glossary.forEach { g -> appendLine("  - ${g.term} -> ${g.translation}") }
                }
            } else ""

            val speakerRosterBlock = LanguageDetectionHelper.buildVideoWideSpeakerRosterBlock(knownSpeakers)

            val continuityBlock = if (priorContextLines.isNotEmpty()) {
                buildString {
                    appendLine("Immediately preceding dialogue context (do NOT repeat these unless spoken again in this clip; use only for pronoun/speaker/name consistency):")
                    priorContextLines.takeLast(4).forEach { line -> appendLine("  - $line") }
                }
            } else ""

            val isSameLanguageEnhancement = !sourceLanguage.equals("Auto-Detect", ignoreCase = true) &&
                sourceLanguage.equals(targetLanguage, ignoreCase = true)
            val taskLine = if (isSameLanguageEnhancement) {
                "Refine, tighten, and annotate all spoken dialogue and ambient sound cues cleanly in $targetLanguage for spatial manga speech balloons."
            } else {
                "Transcribe all spoken dialogue and significant sound effects from this audio clip verbatim in its spoken language (into sourceText) and localize naturally like a sharp manga translation into $targetLanguage (into naturalTranslation)."
            }
            val promptText = """
                $taskLine
                Source language hint: $sourceLanguage
                Target output language: $targetLanguage
                $speakerRosterBlock
                $glossaryBlock
                $continuityBlock
                Rules:
                - Segment into crisp, punchy 1-2 line manga speech-balloon cues with accurate startOffsetSec and endOffsetSec relative to start of this audio chunk (0.0s).
                - ALREADY-ENGLISH RULE: If target output language is English and a spoken sentence is ALREADY in English, copy it verbatim into naturalTranslation without rewording or paraphrasing it.
                - Keep non-English naturalTranslation lively, idiomatic, and concise for comic/manga speech balloons—preserve casual vs. polite register, Japanese slang/colloquialisms, honorific nuance, and emotional cadence instead of stiff textbook phrasing.
                - Never hallucinate unrelated words during music, laughter, or noisy pauses; transcribe only genuinely audible speech.
                - Use SOUND_DESCRIPTION for impactful ambient SFX, music shifts, and non-speech vocal reactions (e.g. "[SFX: SLAM!]", "[laughs softly]", "[♪ tense strings]").
                - Flag clear off-screen voices as OFF_SCREEN_BEHIND.
                - VIDEO-WIDE SPEAKER CONSISTENCY: Assign consistent speakerSlot (A-L) by vocal timbre & turn-taking, reusing the exact slots from VIDEO-WIDE SPEAKER MEMORY whenever a returning speaker talks. Preserve legitimate repeated phrases at distinct timestamps.
                - ONLY set noSpeechConfirmed=true if the entire audio clip genuinely contains zero audible speech or meaningful sound. Otherwise set noSpeechConfirmed=false.
                - Include a brief culturalNote only if there is a Japanese idiom, honorific nuance, or slang worth explaining.
            """.trimIndent()

            val parts = listOf(
                GeminiPart.InlineData(bytes = wavBytes, mimeType = audioMimeType),
                GeminiPart.Text(promptText),
            )
            val genCfg = GeminiGenerationConfig(
                responseMimeType = "application/json",
                responseSchema = audioTranscriptionSchema,
                temperature = 0.2f,
                maxOutputTokens = 2048,
            )

            val primaryName = if (preferLiteModel) liteModelName else primaryModelName
            var usedModelName = primaryName
            val response = try {
                withTimeout(60_000L) {
                    geminiClient.generateContent(
                        modelName = primaryName,
                        parts = parts,
                        generationConfig = genCfg,
                    )
                }
            } catch (primaryErr: Exception) {
                if (primaryErr is CancellationException && primaryErr !is TimeoutCancellationException) {
                    throw primaryErr
                }
                if (!preferLiteModel &&
                    !isQuotaOrCreditExhaustedError(primaryErr) &&
                    primaryErr !is MissingApiKeyException &&
                    primaryErr !is InvalidApiKeyException
                ) {
                    Log.w(TAG, "Primary audio ASR failed; retrying with $liteModelName", primaryErr)
                    usedModelName = liteModelName
                    withTimeout(60_000L) {
                        geminiClient.generateContent(
                            modelName = liteModelName,
                            parts = parts,
                            generationConfig = genCfg,
                        )
                    }
                } else {
                    throw primaryErr
                }
            }
            if (response.finishReason == "MAX_TOKENS") {
                return Result.failure(
                    OutputLimitTruncatedException("Gemini audio transcription hit MAX_TOKENS limit.")
                )
            }
            val rawJson = response.text
                ?: return Result.failure(IllegalStateException("Audio transcription returned an empty response."))

            Result.success(
                parseAudioTranscriptionPayload(
                    rawJson = rawJson,
                    chunkStartMs = chunkStartMs,
                    chunkDurationMs = chunkDurationMs,
                    sourceLanguage = sourceLanguage,
                    targetLanguage = targetLanguage,
                ).copy(modelUsed = usedModelName)
            )
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "Audio transcription timed out", e)
            Result.failure(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Audio transcription failed", e)
            Result.failure(e)
        }
    }

    suspend fun translateBatch(
        events: List<DialogueEvent>,
        sourceLanguage: String,
        targetLanguage: String,
        speakers: List<Speaker> = emptyList(),
        glossary: List<GlossaryEntry> = emptyList(),
        priorContextLines: List<DialogueEvent> = emptyList(),
        videoContext: String = "",
        preferLiteModel: Boolean = true,
        onDiscoveredSpeakerUpdates: (List<AiCastSlotAssignment>) -> Unit = {},
    ): Result<List<AiTranslatedLine>> {
        if (events.isEmpty()) return Result.success(emptyList())
        return try {
            val isSameLanguage = !sourceLanguage.equals("Auto-Detect", ignoreCase = true) &&
                sourceLanguage.equals(targetLanguage, ignoreCase = true)
            val payload = buildString {
                if (isSameLanguage) {
                    appendLine("You are refining and enriching $targetLanguage video subtitles into crisp, punchy spatial manga speech balloons with speaker attribution, off-screen flags, and [SFX / music] cues.")
                } else {
                    appendLine("You are localizing video dialogue into $targetLanguage like a natural manga translation for spatial speech balloons, attributing speakers using conversational context + audio cues.")
                }
                appendLine("Source language: $sourceLanguage")
                appendLine("Target language: $targetLanguage")
                if (videoContext.isNotBlank()) {
                    appendLine("Video Metadata Context: $videoContext")
                }
                if (speakers.isNotEmpty()) {
                    appendLine("Known session speaker roster:")
                    speakers.take(12).forEachIndexed { idx, spk ->
                        val slot = ('A' + idx).toString()
                        val voiceNote = spk.voicePitchHz?.let { " | typical pitch ~${it.roundToInt()}Hz" } ?: ""
                        val roleTag = if (spk.isRolePlaceholder) " [movie-credit role, upgrade if real name spoken]" else ""
                        appendLine("  Slot $slot: ${spk.displayName}$voiceNote$roleTag")
                    }
                }
                if (glossary.isNotEmpty()) {
                    appendLine("Series Glossary (MUST stay consistent):")
                    glossary.forEach { entry ->
                        val note = if (entry.note.isNotBlank()) " (${entry.note})" else ""
                        appendLine("  - ${entry.term} => ${entry.translation}$note")
                    }
                }
                if (priorContextLines.isNotEmpty()) {
                    appendLine("Preceding lines for story continuity (DO NOT re-emit these, only use for tone & context):")
                    priorContextLines.forEach { prev ->
                        appendLine("  [Prior ${prev.speakerId ?: "?"}] ${prev.sourceText} -> ${prev.translatedText}")
                    }
                }
                appendLine("Rules:")
                appendLine("1. Preserve tone, speaker personality, honorifics, slang, humor, and sentence continuity across lines.")
                appendLine("2. Keep naturalTranslation punchy and concise enough to read comfortably in a tight manga speech balloon.")
                appendLine("3. Provide literalTranslation and romanization (empty string if source already uses Latin script).")
                appendLine("4. Infer speakerSlot (A-L) & turnHint using conversational Q&A pairs, direct-name address, speech register/pronouns, and acoustic voice pitch/cluster cues.")
                appendLine("5. Put a crisp 4-8 word clue in contextReason and an optional 1-sentence culturalNote if there is an idiom/honorific/slang nuance.")
                appendLine("6. If dialogue reveals a real name or better movie-credit role for a generic/placeholder slot, emit an item in speakerUpdates.")
                appendLine()
                appendLine("Dialogue segments to translate:")
                events.forEachIndexed { index, evt ->
                    appendLine(formatEventLine(index, evt))
                }
            }

            val activeModelName = if (preferLiteModel) liteModelName else primaryModelName
            val response = withTimeout(25_000L) {
                geminiClient.generateContent(
                    modelName = activeModelName,
                    parts = listOf(GeminiPart.Text(payload)),
                    generationConfig = GeminiGenerationConfig(
                        responseMimeType = "application/json",
                        responseSchema = translationResponseSchema,
                        temperature = if (preferLiteModel) 0.2f else 0.25f,
                    ),
                )
            }
            if (response.finishReason == "MAX_TOKENS") {
                return Result.failure(
                    OutputLimitTruncatedException(
                        "Gemini translation response reached MAX_TOKENS limit for ${events.size} lines."
                    )
                )
            }
            val rawJson = response.text
                ?: return Result.failure(IllegalStateException("Translation model returned an empty response."))

            val root = try {
                parseJsonObjectLenient(rawJson)
            } catch (je: JSONException) {
                val trimmed = rawJson.trimEnd()
                if (!trimmed.endsWith("}")) {
                    return Result.failure(
                        OutputLimitTruncatedException(
                            "Gemini returned truncated JSON output for ${events.size} lines.",
                            je,
                        )
                    )
                }
                throw je
            }
            val updates = parseSpeakerUpdates(root)
            if (updates.isNotEmpty()) {
                onDiscoveredSpeakerUpdates(updates)
            }
            val expectedIds = events.map { it.id }.toSet()
            val linesJson = root.getJSONArray("lines")
            val parsed = buildList {
                for (i in 0 until linesJson.length()) {
                    val obj = linesJson.getJSONObject(i)
                    val id = obj.optString("id", "").trim()
                    if (id.isBlank() || id !in expectedIds) continue
                    val rawNatural = obj.optString("naturalTranslation", "").trim()
                    val matchedEvent = events.firstOrNull { it.id == id }
                    val sanitizedNatural = sanitizeParsedTranslation(
                        sourceText = matchedEvent?.sourceText.orEmpty(),
                        rawNaturalTranslation = rawNatural,
                        sourceLanguage = sourceLanguage,
                        targetLanguage = targetLanguage,
                    )
                    val typeName = obj.optString("dialogueType", "SPOKEN")
                    val dialogueType = DialogueType.entries.firstOrNull { it.name == typeName }
                        ?: DialogueType.SPOKEN
                    add(
                        AiTranslatedLine(
                            id = id,
                            naturalTranslation = sanitizedNatural,
                            literalTranslation = obj.optString("literalTranslation", ""),
                            romanization = obj.optString("romanization", ""),
                            dialogueTypeHint = dialogueType,
                            speakerTurnHint = obj.optString("turnHint", "UNCERTAIN"),
                            suggestedSpeakerSlot = obj.optString("speakerSlot", "UNCERTAIN"),
                            contextReason = obj.optString("contextReason", ""),
                            culturalNote = obj.optString("culturalNote", ""),
                        )
                    )
                }
            }
            Result.success(parsed)
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "Translation batch timed out", e)
            Result.failure(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Translation batch failed", e)
            Result.failure(e)
        }
    }

    suspend fun analyzeConversationSpeakers(
        events: List<DialogueEvent>,
        speakers: List<Speaker>,
        shotKeyframes: List<Pair<String, Bitmap>> = emptyList(),
        videoContext: String = "",
        preferLiteModel: Boolean = true,
        onDiscoveredSpeakerUpdates: (List<AiCastSlotAssignment>) -> Unit = {},
    ): Result<List<AiTranslatedLine>> {
        if (events.isEmpty()) return Result.success(emptyList())
        return try {
            val payload = buildString {
                appendLine("Analyze this conversation transcript together with per-line acoustic audio metadata and representative video shot frames to determine who is speaking at each turn.")
                if (videoContext.isNotBlank()) {
                    appendLine("Video Metadata Context: $videoContext")
                }
                if (speakers.isNotEmpty()) {
                    appendLine("Session speaker roster:")
                    speakers.take(12).forEachIndexed { idx, spk ->
                        val slot = ('A' + idx).toString()
                        val voiceNote = spk.voicePitchHz?.let { " | typical voice pitch ~${it.roundToInt()}Hz" } ?: ""
                        val roleTag = if (spk.isRolePlaceholder) " [movie-credit role, upgrade if real name seen/spoken]" else ""
                        appendLine("  Slot $slot: ${spk.displayName}$voiceNote$roleTag")
                    }
                }
                appendLine("Reasoning guidelines:")
                appendLine("- Use question/answer adjacency, vocative direct address (if speaker A's name is called, the speaker is usually B), tone shifts, and continued incomplete clauses.")
                appendLine("- Fuse visual cues from the attached shot frames (screen left/right positions, expression, visible nameplates) with vocal pitch Hz, spectral brightness, and acoustic voiceClusterId consistency.")
                appendLine("- Respect existing locked anchors if provided.")
                appendLine("- If frames or dialogue reveal a real name or clearer movie-credit role, add it to speakerUpdates.")
                appendLine()
                appendLine("Dialogue sequence:")
                events.forEachIndexed { index, evt ->
                    appendLine(formatEventLine(index, evt))
                }
            }

            val multimodalParts = buildList {
                shotKeyframes.forEach { (shotId, bmp) ->
                    add(GeminiPart.Text("Keyframe for $shotId:"))
                    add(GeminiPart.BitmapImage(bmp))
                }
                add(GeminiPart.Text(payload))
            }

            val activeModelName = if (preferLiteModel) liteModelName else primaryModelName
            val response = withTimeout(25_000L) {
                geminiClient.generateContent(
                    modelName = activeModelName,
                    parts = multimodalParts,
                    generationConfig = GeminiGenerationConfig(
                        responseMimeType = "application/json",
                        responseSchema = speakerContextSchema,
                        temperature = 0.2f,
                    ),
                )
            }
            if (response.finishReason == "MAX_TOKENS") {
                return Result.failure(
                    OutputLimitTruncatedException("Gemini context speaker attribution hit MAX_TOKENS.")
                )
            }
            val rawJson = response.text
                ?: return Result.failure(IllegalStateException("Context attribution returned an empty response."))

            val root = parseJsonObjectLenient(rawJson)
            val updates = parseSpeakerUpdates(root)
            if (updates.isNotEmpty()) {
                onDiscoveredSpeakerUpdates(updates)
            }
            val linesJson = root.getJSONArray("lines")
            val byId = events.associateBy { it.id }
            val parsed = buildList {
                for (i in 0 until linesJson.length()) {
                    val obj = linesJson.getJSONObject(i)
                    val id = obj.getString("id")
                    val orig = byId[id]
                    val typeName = obj.optString("dialogueType", orig?.dialogueType?.name ?: "SPOKEN")
                    val dialogueType = DialogueType.entries.firstOrNull { it.name == typeName }
                        ?: (orig?.dialogueType ?: DialogueType.SPOKEN)
                    add(
                        AiTranslatedLine(
                            id = id,
                            naturalTranslation = orig?.translatedText.orEmpty(),
                            literalTranslation = orig?.literalText.orEmpty(),
                            romanization = orig?.romanization.orEmpty(),
                            dialogueTypeHint = dialogueType,
                            speakerTurnHint = obj.optString("turnHint", "UNCERTAIN"),
                            suggestedSpeakerSlot = obj.optString("speakerSlot", "UNCERTAIN"),
                            contextReason = obj.optString("contextReason", ""),
                        )
                    )
                }
            }
            Result.success(parsed)
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "Context speaker attribution timed out", e)
            Result.failure(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Context speaker attribution failed", e)
            Result.failure(e)
        }
    }

    private fun parseSpeakerUpdates(root: JSONObject): List<AiCastSlotAssignment> {
        val arr = root.optJSONArray("speakerUpdates") ?: return emptyList()
        val validSlots = setOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L")
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val slot = obj.optString("slot", "").trim().uppercase()
                val name = obj.optString("displayName", "").trim()
                val isRole = obj.optBoolean("isRolePlaceholder", false)
                val visuallyConfirmed = if (obj.has("isVisuallyConfirmed")) {
                    obj.optBoolean("isVisuallyConfirmed", false)
                } else {
                    !isRole
                }
                val notes = obj.optString("visualVoiceNotes", "").trim().take(80)
                if (slot in validSlots && (name.isNotBlank() || notes.isNotBlank())) {
                    add(
                        AiCastSlotAssignment(
                            slot = slot,
                            displayName = cleanWordBoundaryName(name, 26),
                            isRolePlaceholder = isRole,
                            rationale = obj.optString("rationale", "").trim(),
                            visualVoiceNotes = notes,
                            isVisuallyConfirmed = visuallyConfirmed,
                        )
                    )
                }
            }
        }
    }

    private fun cleanWordBoundaryName(raw: String, maxChars: Int): String {
        val trimmed = raw.trim().replace(Regex("\\s+"), " ")
        if (trimmed.length <= maxChars) return trimmed
        val cut = trimmed.take(maxChars)
        val lastSpace = cut.lastIndexOf(' ')
        return if (lastSpace >= 8) cut.substring(0, lastSpace).trimEnd(',', '-', ':', '/') else cut.trim()
    }

    private fun formatEventLine(index: Int, evt: DialogueEvent): String {
        val audioDesc = evt.audioFeatures?.let { af ->
            val pitchText = if (af.pitchHz > 0f) "${af.pitchHz.roundToInt()}Hz" else "unpitched"
            val cluster = af.voiceClusterId ?: "none"
            val shoutFlag = if (af.isShouted) ", SHOUTED" else ""
            " | audio=(pitch=$pitchText, brightness=${(af.spectralBrightness * 100).roundToInt()}%, energy=${(af.speechEnergy * 100).roundToInt()}%, cluster=$cluster$shoutFlag)"
        } ?: ""
        val lockNote = if (evt.lockedByUser && evt.speakerId != null) " | userLocked=${evt.speakerId}" else ""
        return "${index + 1}. id=${evt.id} | shot=${evt.shotId} | [${evt.startTimeMs}ms-${evt.endTimeMs}ms] | type=${evt.dialogueType.name}$audioDesc$lockNote | src=${evt.sourceText} | tr=${evt.translatedText}"
    }

    private fun parseJsonObjectLenient(raw: String): JSONObject {
        val trimmed = raw.trim()
        val unwrapped = if (trimmed.startsWith("```")) {
            trimmed
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
        } else {
            trimmed
        }
        return try {
            JSONObject(unwrapped)
        } catch (_: Exception) {
            val firstBrace = unwrapped.indexOf('{')
            val lastBrace = unwrapped.lastIndexOf('}')
            if (firstBrace >= 0 && lastBrace > firstBrace) {
                JSONObject(unwrapped.substring(firstBrace, lastBrace + 1))
            } else {
                JSONObject(unwrapped)
            }
        }
    }

    companion object {
        private val staticJsonMapAdapter = Moshi.Builder().build().adapter(Map::class.java)

        private fun Map<*, *>.jsonString(key: String, default: String = ""): String {
            val v = this[key] ?: return default
            return when (v) {
                is String -> v
                else -> v.toString()
            }
        }

        private fun Map<*, *>.jsonDouble(key: String, default: Double = Double.NaN): Double {
            val v = this[key] ?: return default
            return when (v) {
                is Number -> v.toDouble()
                is String -> v.trim().toDoubleOrNull() ?: default
                else -> default
            }
        }

        private fun Map<*, *>.jsonBoolean(key: String, default: Boolean = false): Boolean {
            val v = this[key] ?: return default
            return when (v) {
                is Boolean -> v
                is String -> when (v.trim().lowercase()) {
                    "true" -> true
                    "false" -> false
                    else -> default
                }
                else -> default
            }
        }

        private fun Map<*, *>.jsonList(key: String): List<Any?>? {
            val v = this[key] ?: return null
            return v as? List<*>
        }

        /**
         * Parses and validates a YouTube transcription JSON payload with explicit epistemic outcomes
         * and identity-aware deduplication (never discarding non-overlapping repeated dialogue).
         */
        fun parseYouTubeTranscriptionPayload(
            rawJson: String,
            windowStartSec: Int,
            windowEndSec: Int,
            priorWindowNormalizedTexts: Set<String> = emptySet(),
            sourceLanguage: String = "Auto-Detect",
            targetLanguage: String = "",
        ): AiYouTubeTranscriptionResult {
            val root = runCatching { parseJsonMapLenientStatic(rawJson) }.getOrNull()
                ?: return AiYouTubeTranscriptionResult(
                    outcome = TranscriptionOutcome.INVALID_AI_RESPONSE,
                    diagnosticNote = "Malformed YouTube transcript JSON",
                )

            val summary = root.jsonString("summary", "").trim()
            val speakerUpdates = parseSpeakerUpdatesStatic(root)
            val noSpeechConfirmed = root.jsonBoolean("noSpeechConfirmed", false)
            val cuesList = root.jsonList("cues")
                ?: return AiYouTubeTranscriptionResult(
                    cues = emptyList(),
                    speakerUpdates = speakerUpdates,
                    summary = summary,
                    outcome = TranscriptionOutcome.INVALID_AI_RESPONSE,
                    noSpeechConfirmed = false,
                    diagnosticNote = "Missing cues array in AI response",
                )

            val hardWindowStartMs = windowStartSec.toLong().coerceAtLeast(0L) * 1000L
            val hardWindowEndMs = windowEndSec.toLong().coerceAtLeast(windowStartSec + 1L) * 1000L
            val minWindowMs = (windowStartSec.toLong() - 1L).coerceAtLeast(0L) * 1000L
            val maxWindowMs = (hardWindowEndMs - 1L).coerceAtLeast(minWindowMs)

            val rawStartSecs = mutableListOf<Double>()
            val rawCueTexts = mutableListOf<String>()
            for (item in cuesList) {
                val obj = item as? Map<*, *> ?: continue
                val s = obj.jsonDouble("startSec", Double.NaN)
                if (!s.isNaN() && s >= 0.0) rawStartSecs.add(s)
                val t = obj.jsonString("sourceText", "").trim()
                if (t.isNotBlank()) rawCueTexts.add(t)
            }
            val windowSpanSec = (windowEndSec - windowStartSec).coerceAtLeast(10).toDouble()
            val timestampOffsetSec = resolveYouTubeTimestampOffsetSec(
                rawStartSecs = rawStartSecs,
                windowStartSec = windowStartSec,
                windowEndSec = windowEndSec,
                windowSpanSec = windowSpanSec,
                rawCueTexts = rawCueTexts,
                priorWindowNormalizedTexts = priorWindowNormalizedTexts,
            )
            if (timestampOffsetSec.isNaN()) {
                return AiYouTubeTranscriptionResult(
                    cues = emptyList(),
                    speakerUpdates = speakerUpdates,
                    summary = summary,
                    outcome = TranscriptionOutcome.INVALID_OR_AMBIGUOUS_TIMESTAMPS,
                    noSpeechConfirmed = false,
                    outOfBoundsCueCount = cuesList.size,
                    diagnosticNote = "Ambiguous or echoed timestamps rejected for ${windowStartSec}s-${windowEndSec}s",
                )
            }

            var invalidCueCount = 0
            var outOfBoundsCueCount = 0
            var majorOutOfBoundsCount = 0
            var discardedDuplicateCount = 0
            val acceptedCues = mutableListOf<AiTranscribedCue>()

            for (item in cuesList) {
                val obj = item as? Map<*, *>
                if (obj == null) {
                    invalidCueCount++
                    continue
                }
                val src = obj.jsonString("sourceText", "").trim()
                if (src.isBlank()) {
                    invalidCueCount++
                    continue
                }
                val rawStartSec = obj.jsonDouble("startSec", Double.NaN)
                if (rawStartSec.isNaN() || rawStartSec < 0.0) {
                    invalidCueCount++
                    continue
                }
                val absStartSec = rawStartSec + timestampOffsetSec
                val rawStartMs = (absStartSec * 1000.0).toLong().coerceAtLeast(0L)
                if (rawStartMs < minWindowMs || rawStartMs > maxWindowMs) {
                    outOfBoundsCueCount++
                    if (rawStartMs < minWindowMs - 2_000L || rawStartMs > hardWindowEndMs + 2_000L) {
                        majorOutOfBoundsCount++
                    }
                    continue
                }
                val startMs = rawStartMs.coerceIn(
                    hardWindowStartMs,
                    (hardWindowEndMs - 450L).coerceAtLeast(hardWindowStartMs),
                )
                val rawEndSec = obj.jsonDouble("endSec", rawStartSec + 2.2)
                val safeRawEndSec = if (rawEndSec.isNaN() || rawEndSec < rawStartSec) rawStartSec + 2.0 else rawEndSec
                val absEndSec = safeRawEndSec + timestampOffsetSec
                val endMs = (absEndSec * 1000.0).toLong()
                    .coerceAtLeast(startMs + 500L)
                    .coerceAtMost(startMs + 9_500L)
                    .coerceAtMost(hardWindowEndMs)

                val candSlot = obj.jsonString("speakerSlot", "UNCERTAIN").trim()
                val isGenuineDuplicate = acceptedCues.any { prev ->
                    LookaheadWindowPlanner.areSpeakersCompatible(prev.suggestedSpeakerSlot, candSlot) &&
                        LookaheadWindowPlanner.areTemporallyOverlappingEquivalentText(
                            prevStartMs = prev.startMs,
                            prevEndMs = prev.endMs,
                            prevText = prev.sourceText,
                            candStartMs = startMs,
                            candEndMs = endMs,
                            candText = src,
                        )
                }
                if (isGenuineDuplicate) {
                    discardedDuplicateCount++
                    continue
                }

                val typeName = obj.jsonString("dialogueType", "SPOKEN")
                val rawPos = obj.jsonString("speakerPosition", "CENTER").trim().uppercase()
                var dialogueType = DialogueType.entries.firstOrNull { it.name == typeName }
                    ?: DialogueType.SPOKEN
                if (dialogueType == DialogueType.SPOKEN) {
                    when (rawPos) {
                        "OFF_SCREEN_LEFT" -> dialogueType = DialogueType.OFF_SCREEN_LEFT
                        "OFF_SCREEN_RIGHT" -> dialogueType = DialogueType.OFF_SCREEN_RIGHT
                        "OFF_SCREEN_BEHIND" -> dialogueType = DialogueType.OFF_SCREEN_BEHIND
                        "VOICE_OVER" -> dialogueType = DialogueType.VOICE_OVER
                    }
                }
                val rawX = obj.jsonDouble("anchorX", Double.NaN)
                val rawY = obj.jsonDouble("anchorY", Double.NaN)
                val resolvedX = when {
                    !rawX.isNaN() && rawX in 0.02..0.98 -> rawX.toFloat().coerceIn(0.12f, 0.88f)
                    rawPos == "LEFT" -> 0.22f
                    rawPos == "CENTER_LEFT" -> 0.35f
                    rawPos == "CENTER_RIGHT" -> 0.65f
                    rawPos == "RIGHT" -> 0.78f
                    rawPos == "CENTER" -> 0.50f
                    else -> null
                }
                val resolvedY = if (!rawY.isNaN() && rawY in 0.04..0.95) {
                    rawY.toFloat().coerceIn(0.14f, 0.78f)
                } else if (resolvedX != null) {
                    0.36f
                } else {
                    null
                }
                val rawDeadSpace = obj.jsonString("deadSpaceZone", "AUTO").trim().uppercase()
                val resolvedDeadSpace = DeadSpaceZone.entries.firstOrNull { it.name == rawDeadSpace }
                    ?: DeadSpaceZone.AUTO
                val parsedAvoidBoxes = buildList {
                    val arr = obj.jsonList("avoidBoxes")
                    if (arr != null) {
                        for (bItem in arr.take(6)) {
                            val bObj = bItem as? Map<*, *> ?: continue
                            val l = bObj.jsonDouble("left", Double.NaN)
                            val t = bObj.jsonDouble("top", Double.NaN)
                            val r = bObj.jsonDouble("right", Double.NaN)
                            val b = bObj.jsonDouble("bottom", Double.NaN)
                            if (!l.isNaN() && !t.isNaN() && !r.isNaN() && !b.isNaN() && r > l && b > t) {
                                val rect = NormalizedRect(
                                    left = l.toFloat().coerceIn(0f, 1f),
                                    top = t.toFloat().coerceIn(0f, 1f),
                                    right = r.toFloat().coerceIn(0f, 1f),
                                    bottom = b.toFloat().coerceIn(0f, 1f),
                                )
                                if (rect.width >= 0.04f && rect.height >= 0.04f && rect.width <= 0.85f && rect.height <= 0.75f) {
                                    add(rect)
                                }
                            }
                        }
                    }
                }
                val rawNatural = obj.jsonString("naturalTranslation", "").trim()
                val natural = sanitizeParsedTranslation(
                    sourceText = src,
                    rawNaturalTranslation = rawNatural,
                    sourceLanguage = sourceLanguage,
                    targetLanguage = targetLanguage,
                )
                acceptedCues.add(
                    AiTranscribedCue(
                        startMs = startMs,
                        endMs = endMs,
                        sourceText = src,
                        naturalTranslation = natural,
                        literalTranslation = obj.jsonString("literalTranslation", "").trim(),
                        romanization = obj.jsonString("romanization", "").trim(),
                        dialogueType = dialogueType,
                        suggestedSpeakerSlot = candSlot,
                        contextReason = obj.jsonString("contextReason", "").trim(),
                        culturalNote = obj.jsonString("culturalNote", "").trim(),
                        speakerPosition = rawPos,
                        anchorX = resolvedX,
                        anchorY = resolvedY,
                        deadSpaceZone = resolvedDeadSpace,
                        avoidBoxes = parsedAvoidBoxes,
                    )
                )
            }

            val sortedCues = acceptedCues.sortedBy { it.startMs }
            val outcome = when {
                sortedCues.isNotEmpty() && (invalidCueCount > 0 || majorOutOfBoundsCount > 0) ->
                    TranscriptionOutcome.PARTIAL_SUCCESS
                sortedCues.isNotEmpty() ->
                    TranscriptionOutcome.DIALOGUE_DETECTED
                cuesList.isNotEmpty() && outOfBoundsCueCount > 0 ->
                    TranscriptionOutcome.INVALID_OR_AMBIGUOUS_TIMESTAMPS
                cuesList.isNotEmpty() && invalidCueCount > 0 ->
                    TranscriptionOutcome.INVALID_AI_RESPONSE
                noSpeechConfirmed ->
                    TranscriptionOutcome.VERIFIED_SILENCE
                else ->
                    TranscriptionOutcome.EMPTY_UNCONFIRMED
            }

            return AiYouTubeTranscriptionResult(
                cues = sortedCues,
                speakerUpdates = speakerUpdates,
                summary = summary,
                outcome = outcome,
                noSpeechConfirmed = noSpeechConfirmed && sortedCues.isEmpty(),
                invalidCueCount = invalidCueCount,
                outOfBoundsCueCount = outOfBoundsCueCount,
                discardedDuplicateCount = discardedDuplicateCount,
                diagnosticNote = "outcome=$outcome cues=${sortedCues.size} invalid=$invalidCueCount oob=$outOfBoundsCueCount",
            )
        }

        fun parseAudioTranscriptionPayload(
            rawJson: String,
            chunkStartMs: Long,
            chunkDurationMs: Long = 0L,
            sourceLanguage: String = "Auto-Detect",
            targetLanguage: String = "",
        ): AiAudioTranscriptionResult {
            val root = runCatching { parseJsonMapLenientStatic(rawJson) }.getOrNull()
                ?: return AiAudioTranscriptionResult(
                    outcome = TranscriptionOutcome.INVALID_AI_RESPONSE,
                    diagnosticNote = "Malformed audio transcript JSON",
                )
            val noSpeechConfirmed = root.jsonBoolean("noSpeechConfirmed", false)
            val cuesList = root.jsonList("cues")
                ?: return AiAudioTranscriptionResult(
                    outcome = TranscriptionOutcome.INVALID_AI_RESPONSE,
                    diagnosticNote = "Missing cues array in audio transcript JSON",
                )

            val maxAllowedOffsetMs = if (chunkDurationMs > 0L) chunkDurationMs + 1_500L else Long.MAX_VALUE
            var invalidCueCount = 0
            val parsed = buildList {
                for (item in cuesList) {
                    val obj = item as? Map<*, *>
                    if (obj == null) {
                        invalidCueCount++
                        continue
                    }
                    val src = obj.jsonString("sourceText", "").trim()
                    val startOffsetSec = obj.jsonDouble("startOffsetSec", Double.NaN)
                    if (src.isBlank() || startOffsetSec.isNaN() || startOffsetSec < 0.0) {
                        invalidCueCount++
                        continue
                    }
                    val startOffsetMs = (startOffsetSec * 1000.0).toLong().coerceAtLeast(0L)
                    if (startOffsetMs > maxAllowedOffsetMs) {
                        invalidCueCount++
                        continue
                    }
                    val sMs = chunkStartMs + startOffsetMs
                    val rawEndOffset = obj.jsonDouble("endOffsetSec", startOffsetSec + 1.5)
                    val safeEndOffset = if (rawEndOffset.isNaN() || rawEndOffset < startOffsetSec) startOffsetSec + 1.5 else rawEndOffset
                    val rawEndMs = (chunkStartMs + (safeEndOffset * 1000.0).toLong()).coerceAtLeast(sMs + 950L)
                    val eMs = if (chunkDurationMs > 0L) {
                        rawEndMs.coerceAtMost((chunkStartMs + chunkDurationMs + 1_500L).coerceAtLeast(sMs + 450L))
                    } else {
                        rawEndMs
                    }
                    val typeName = obj.jsonString("dialogueType", "SPOKEN")
                    val dialogueType = DialogueType.entries.firstOrNull { it.name == typeName } ?: DialogueType.SPOKEN
                    val rawNatural = obj.jsonString("naturalTranslation", "").trim()
                    val natural = if (LanguageDetectionHelper.shouldSkipTranslation(src, targetLanguage)) {
                        src
                    } else {
                        sanitizeParsedTranslation(
                            sourceText = src,
                            rawNaturalTranslation = rawNatural,
                            sourceLanguage = sourceLanguage,
                            targetLanguage = targetLanguage,
                        )
                    }
                    add(
                        AiTranscribedCue(
                            startMs = sMs,
                            endMs = eMs,
                            sourceText = src,
                            naturalTranslation = natural,
                            literalTranslation = obj.jsonString("literalTranslation", ""),
                            romanization = obj.jsonString("romanization", ""),
                            dialogueType = dialogueType,
                            suggestedSpeakerSlot = obj.jsonString("speakerSlot", "UNCERTAIN"),
                            contextReason = obj.jsonString("contextReason", ""),
                            culturalNote = obj.jsonString("culturalNote", ""),
                        )
                    )
                }
            }.sortedBy { it.startMs }

            val outcome = when {
                parsed.isNotEmpty() && invalidCueCount > 0 -> TranscriptionOutcome.PARTIAL_SUCCESS
                parsed.isNotEmpty() -> TranscriptionOutcome.DIALOGUE_DETECTED
                cuesList.isNotEmpty() && invalidCueCount > 0 -> TranscriptionOutcome.INVALID_OR_AMBIGUOUS_TIMESTAMPS
                noSpeechConfirmed -> TranscriptionOutcome.VERIFIED_SILENCE
                else -> TranscriptionOutcome.EMPTY_UNCONFIRMED
            }
            return AiAudioTranscriptionResult(
                cues = parsed,
                outcome = outcome,
                noSpeechConfirmed = noSpeechConfirmed && parsed.isEmpty(),
                invalidCueCount = invalidCueCount,
                diagnosticNote = "audioOutcome=$outcome cues=${parsed.size} invalid=$invalidCueCount",
            )
        }

        private fun parseJsonMapLenientStatic(raw: String): Map<*, *>? {
            val trimmed = raw.trim()
            val unwrapped = if (trimmed.startsWith("```")) {
                trimmed
                    .removePrefix("```json")
                    .removePrefix("```")
                    .removeSuffix("```")
                    .trim()
            } else {
                trimmed
            }
            return try {
                staticJsonMapAdapter.fromJson(unwrapped)
            } catch (_: Exception) {
                val firstBrace = unwrapped.indexOf('{')
                val lastBrace = unwrapped.lastIndexOf('}')
                if (firstBrace >= 0 && lastBrace > firstBrace) {
                    staticJsonMapAdapter.fromJson(unwrapped.substring(firstBrace, lastBrace + 1))
                } else {
                    null
                }
            }
        }

        private fun parseSpeakerUpdatesStatic(root: Map<*, *>): List<AiCastSlotAssignment> {
            val arr = root.jsonList("speakerUpdates") ?: return emptyList()
            val validSlots = setOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L")
            return buildList {
                for (item in arr) {
                    val obj = item as? Map<*, *> ?: continue
                    val slot = obj.jsonString("slot", "").trim().uppercase()
                    val name = obj.jsonString("displayName", "").trim()
                    val isRole = obj.jsonBoolean("isRolePlaceholder", false)
                    val visuallyConfirmed = if (obj.containsKey("isVisuallyConfirmed")) {
                        obj.jsonBoolean("isVisuallyConfirmed", false)
                    } else {
                        !isRole
                    }
                    val notes = obj.jsonString("visualVoiceNotes", "").trim().take(80)
                    if (slot in validSlots && (name.isNotBlank() || notes.isNotBlank())) {
                        add(
                            AiCastSlotAssignment(
                                slot = slot,
                                displayName = cleanWordBoundaryNameStatic(name, 26),
                                isRolePlaceholder = isRole,
                                rationale = obj.jsonString("rationale", "").trim(),
                                visualVoiceNotes = notes,
                                isVisuallyConfirmed = visuallyConfirmed,
                            )
                        )
                    }
                }
            }
        }

        private fun cleanWordBoundaryNameStatic(raw: String, maxChars: Int): String {
            val trimmed = raw.trim().replace(Regex("\\s+"), " ")
            if (trimmed.length <= maxChars) return trimmed
            val cut = trimmed.take(maxChars)
            val lastSpace = cut.lastIndexOf(' ')
            return if (lastSpace >= 8) cut.substring(0, lastSpace).trimEnd(',', '-', ':', '/') else cut.trim()
        }

        fun isOutputLimitTruncatedError(error: Throwable?): Boolean {
            var cur = error
            var depth = 0
            while (cur != null && depth < 5) {
                if (cur is OutputLimitTruncatedException) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        fun isAuthOrKeyError(error: Throwable?): Boolean {
            var cur = error
            var depth = 0
            while (cur != null && depth < 5) {
                if (cur is MissingApiKeyException || cur is InvalidApiKeyException) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        fun isQuotaOrCreditExhaustedError(error: Throwable?): Boolean {
            if (error == null || isOutputLimitTruncatedError(error) || isAuthOrKeyError(error)) return false
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 5) {
                if (cur is TransientRateLimitException) return false
                if (cur is QuotaExhaustedException) return true
                cur = cur.cause
                depth++
            }
            val combined = buildString {
                var c: Throwable? = error
                var d = 0
                while (c != null && d < 5) {
                    append(c.javaClass.simpleName)
                    append(' ')
                    append(c.message.orEmpty())
                    append(' ')
                    c = c.cause
                    d++
                }
            }.lowercase()
            return combined.contains("prepayment credits") ||
                combined.contains("credits are depleted") ||
                combined.contains("resource_exhausted") ||
                combined.contains("quota") ||
                combined.contains("billing") ||
                Regex("\\b429\\b").containsMatchIn(combined)
        }

        fun isAppCheckTransientError(error: Throwable?): Boolean {
            if (error == null || isAuthOrKeyError(error)) return false
            val msg = buildString {
                var cur: Throwable? = error
                var depth = 0
                while (cur != null && depth < 4) {
                    append(cur.message.orEmpty()).append(' ')
                    cur = cur.cause
                    depth++
                }
            }.lowercase()
            return msg.contains("app check") ||
                msg.contains("token is invalid") ||
                msg.contains("attestation") ||
                msg.contains("play integrity")
        }

        /**
         * Detects when the model emitted 0-based chunk-relative seconds (e.g. 0..40s) for a later
         * video window (`windowStartSec >= 15`) and returns `windowStartSec.toDouble()` to shift them
         * back to absolute video timeline coordinates instead of silently dropping the entire chunk.
         *
         * Also enforces temporal provenance (Operation Golden Video Section 4): if multiple cues in
         * a later window (`windowStartSec >= 35`) match distant prior dialogue (whether emitted with
         * relative OR absolute timestamps), returns `Double.NaN` so the response is rejected as
         * `INVALID_OR_AMBIGUOUS_TIMESTAMPS` and triggers bounded clarification/bisection recovery.
         */
        fun resolveYouTubeTimestampOffsetSec(
            rawStartSecs: List<Double>,
            windowStartSec: Int,
            windowEndSec: Int,
            windowSpanSec: Double = (windowEndSec - windowStartSec).coerceAtLeast(10).toDouble(),
            rawCueTexts: List<String> = emptyList(),
            priorWindowNormalizedTexts: Set<String> = emptySet(),
        ): Double {
            if (windowStartSec < 15 || rawStartSecs.isEmpty()) return 0.0
            val absMatches = rawStartSecs.count { it in (windowStartSec - 1.5)..(windowEndSec + 2.0) }
            val relMatches = rawStartSecs.count { it in 0.0..(windowSpanSec + 6.0) }
            val strictlyPreWindow = rawStartSecs.count { it < (windowStartSec - 2.0) && it in 0.0..(windowSpanSec + 6.0) }
            val majorityRelative = windowStartSec >= 20 &&
                strictlyPreWindow > absMatches &&
                relMatches >= ((rawStartSecs.size * 6) / 10).coerceAtLeast(2)
            val shouldShift = (absMatches == 0 && relMatches > 0) || majorityRelative

            if (priorWindowNormalizedTexts.isNotEmpty() && rawCueTexts.isNotEmpty()) {
                val canonicalPriors = priorWindowNormalizedTexts
                    .map { it.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "") }
                    .filter { it.length >= 12 }
                    .toSet()
                val echoedMatches = if (canonicalPriors.isEmpty()) 0 else rawCueTexts.count { txt ->
                    val norm = txt.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "")
                    if (norm.length < 12) return@count false
                    if (norm in canonicalPriors) return@count true
                    norm.length >= 18 && canonicalPriors.any { prior ->
                        prior.length >= 18 && (prior.contains(norm) || norm.contains(prior))
                    }
                }
                if (shouldShift && (echoedMatches >= 2 || (echoedMatches * 10 >= rawCueTexts.size * 4))) {
                    return Double.NaN
                }
                // Even when timestamps fall inside [windowStartSec, windowEndSec], reject whole-window
                // multi-cue echoes (>= 3 echoed lines or >= 2 echoed lines making up >= 50% of a late window).
                if (windowStartSec >= 35 &&
                    (echoedMatches >= 3 || (echoedMatches >= 2 && echoedMatches * 10 >= rawCueTexts.size * 5))
                ) {
                    return Double.NaN
                }
            }
            return if (shouldShift) {
                windowStartSec.toDouble()
            } else {
                0.0
            }
        }

        internal fun sanitizeParsedTranslation(
            sourceText: String,
            rawNaturalTranslation: String,
            sourceLanguage: String,
            targetLanguage: String,
        ): String {
            val trimmedSrc = sourceText.trim()
            val trimmedNat = rawNaturalTranslation.trim()
            val srcNorm = com.example.domain.pipeline.Scout2IndependentReviewer.normalizeLanguageTag(sourceLanguage)
            val tgtNorm = com.example.domain.pipeline.Scout2IndependentReviewer.normalizeLanguageTag(targetLanguage)
            val isExplicitSameLang = srcNorm.isNotBlank() && srcNorm != "auto" &&
                tgtNorm.isNotBlank() && tgtNorm != "auto" && srcNorm == tgtNorm

            if (trimmedNat.isBlank()) {
                return if (isExplicitSameLang || tgtNorm.isBlank() || tgtNorm == "auto") trimmedSrc else ""
            }
            if (tgtNorm.isNotBlank() && tgtNorm != "auto") {
                val trScript = com.example.domain.pipeline.Scout2IndependentReviewer.detectDominantScriptLanguage(trimmedNat)
                val scriptCompatible = trScript.isBlank() ||
                    trScript == tgtNorm ||
                    (tgtNorm == "ja" && trScript == "zh") // Pure-Kanji Japanese (e.g., 大丈夫, 東京駅)
                if (!scriptCompatible) {
                    return ""
                }
                val srcScript = com.example.domain.pipeline.Scout2IndependentReviewer.detectDominantScriptLanguage(trimmedSrc)
                val srcDifferentScript = srcScript.isNotBlank() &&
                    srcScript != tgtNorm &&
                    !(tgtNorm == "ja" && srcScript == "zh")
                if (srcDifferentScript && trimmedNat.equals(trimmedSrc, ignoreCase = true)) {
                    return ""
                }
            }
            return trimmedNat
        }
    }
}


