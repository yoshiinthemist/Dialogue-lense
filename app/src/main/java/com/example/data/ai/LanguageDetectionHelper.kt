package com.example.data.ai

import com.example.data.model.Speaker
import com.example.domain.pipeline.Scout2IndependentReviewer
import kotlin.math.roundToInt

/**
 * Fast, deterministic, zero-cost helpers for:
 * 1. Detecting when a spoken or captioned line is ALREADY English so DialogueLens preserves it
 *    verbatim instead of re-translating or wasting API credits.
 * 2. Formatting a persistent, video-wide cast & voice roster injected into every rolling scout
 *    window and live audio slice so Speaker A stays Speaker A from 0:00 to the end of the video.
 */
object LanguageDetectionHelper {

    private val NON_LATIN_SCRIPT_REGEX = Regex(
        "[\\u3040-\\u30FF\\u3400-\\u9FFF\\uAC00-\\uD7AF\\u0400-\\u04FF\\u0600-\\u06FF\\u0900-\\u097F\\u0E00-\\u0E7F\\u0370-\\u03FF]"
    )

    private val NON_ENGLISH_DIACRITIC_REGEX = Regex(
        "[áéíóúüñ¿¡çàèìòùâêîôûäößãõčšžłńśźżąćę]"
    )

    private val COMMON_ENGLISH_WORDS = setOf(
        "the", "be", "to", "of", "and", "a", "in", "that", "have", "i", "it", "for", "not", "on",
        "with", "he", "as", "you", "do", "at", "this", "but", "his", "by", "from", "they", "we",
        "say", "her", "she", "or", "an", "will", "my", "one", "all", "would", "there", "their",
        "what", "so", "up", "out", "if", "about", "who", "get", "which", "go", "me", "when",
        "make", "can", "like", "time", "no", "just", "him", "know", "take", "people", "into",
        "year", "your", "good", "some", "could", "them", "see", "other", "than", "then", "now",
        "look", "only", "come", "its", "over", "think", "also", "back", "after", "use", "two",
        "how", "our", "work", "first", "well", "way", "even", "new", "want", "because", "any",
        "these", "give", "day", "most", "us", "is", "are", "was", "were", "been", "being", "am",
        "has", "had", "did", "does", "done", "don't", "can't", "won't", "i'm", "you're", "it's",
        "that's", "we're", "they're", "isn't", "aren't", "wasn't", "weren't", "didn't", "doesn't",
        "i'll", "you'll", "we'll", "i've", "you've", "let's", "here", "there's", "where", "why",
        "yes", "yeah", "hey", "hello", "okay", "ok", "thanks", "thank", "please", "sorry", "wait",
        "stop", "right", "really", "sure", "actually", "never", "always", "going", "need", "let",
    )

    private val NON_ENGLISH_LATIN_MARKERS = setOf(
        // Common romaji Japanese
        "desu", "masu", "arigatou", "arigato", "ohayo", "ohayou", "konnichiwa", "konbanwa",
        "daijoubu", "daijobu", "wakatta", "wakarimashita", "nani", "nande", "doushite", "chotto",
        "matte", "kudasai", "sumimasen", "gomen", "gomennasai", "hontou", "honto", "sore", "kore",
        "ano", "eto", "dakara", "demo", "kedo", "janai", "nai", "senpai", "sensei", "chan", "kun",
        // Common Spanish / French / German / Portuguese / Italian function words
        "que", "para", "pero", "como", "esta", "estoy", "hola", "gracias", "porque", "donde",
        "bonjour", "merci", "avec", "pour", "dans", "c'est", "mais", "nous", "vous", "très",
        "nicht", "aber", "oder", "sind", "haben", "wird", "kann", "danke", "bitte", "hallo",
        "obrigado", "voce", "ciao", "grazie", "perche", "questo", "quello",
    )

    private val SFX_ONLY_REGEX = Regex("^\\s*[\\[\\(♪♫].*[\\]\\)♪♫]\\s*$")

    /**
     * Returns true when [text] is clearly already in English (or a pure sound-effect tag/number)
     * and does NOT contain Japanese/CJK/other non-Latin scripts or non-English Latin markers.
     */
    fun isAlreadyEnglish(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (NON_LATIN_SCRIPT_REGEX.containsMatchIn(trimmed)) return false
        if (SFX_ONLY_REGEX.matches(trimmed)) return true

        val lowered = trimmed.lowercase().replace('’', '\'')
        if (NON_ENGLISH_DIACRITIC_REGEX.containsMatchIn(lowered)) return false

        val words = Regex("[a-z']+").findAll(lowered).map { it.value }.toList()
        if (words.isEmpty()) return true // Numbers / punctuation only

        if (words.any { it in NON_ENGLISH_LATIN_MARKERS }) return false

        val englishHits = words.count { it in COMMON_ENGLISH_WORDS }
        val contractionHits = words.count { it.contains('\'') && it.length >= 3 }
        if (words.size == 1) {
            return englishHits == 1 || contractionHits == 1
        }
        if (words.size <= 3) {
            return englishHits >= 1 || contractionHits >= 1
        }
        val ratio = (englishHits + contractionHits).toFloat() / words.size.toFloat()
        return englishHits >= 2 || ratio >= 0.25f
    }

    /**
     * Returns true when [sourceText] should be kept verbatim without invoking a cloud translator
     * because the requested [targetLanguage] is English and [sourceText] is already English.
     */
    fun shouldSkipTranslation(sourceText: String, targetLanguage: String): Boolean {
        val tgtNorm = Scout2IndependentReviewer.normalizeLanguageTag(targetLanguage)
        if (tgtNorm != "en") return false
        return isAlreadyEnglish(sourceText)
    }

    /**
     * Formats the persistent video-wide cast & voice roster injected into every rolling scout
     * window and live audio slice so speaker slots (A–L) remain stable across the entire video.
     */
    fun buildVideoWideSpeakerRosterBlock(
        knownSpeakers: List<Speaker>,
        maxSpeakers: Int = 12,
    ): String {
        if (knownSpeakers.isEmpty()) return ""
        return buildString {
            appendLine("VIDEO-WIDE SPEAKER MEMORY (MUST remain consistent for the ENTIRE video):")
            knownSpeakers.take(maxSpeakers).forEachIndexed { idx, spk ->
                val slot = ('A' + idx).toString()
                val label = spk.displayName
                val voiceDesc = buildString {
                    val pitch = spk.voicePitchHz
                    if (pitch != null && pitch > 0f) {
                        val band = when {
                            pitch < 145f -> "low/deep voice"
                            pitch < 195f -> "mid-range voice"
                            else -> "higher/bright voice"
                        }
                        append("$band (~${pitch.roundToInt()}Hz)")
                    }
                    if (spk.visualVoiceNotes.isNotBlank()) {
                        if (isNotEmpty()) append("; ")
                        append(spk.visualVoiceNotes.take(120))
                    }
                }
                val sideHint = spk.preferredScreenSideX?.let { sx ->
                    when {
                        sx < 0.40f -> " [often left]"
                        sx > 0.60f -> " [often right]"
                        else -> " [often center]"
                    }
                }.orEmpty()
                append("  - Slot $slot ($label)$sideHint")
                if (voiceDesc.isNotBlank()) append(": $voiceDesc")
                appendLine()
            }
            val nextUnused = if (knownSpeakers.size < maxSpeakers) {
                ('A' + knownSpeakers.size).toString()
            } else {
                "UNCERTAIN"
            }
            appendLine("Reuse the EXACT matching slot letter above whenever a returning speaker talks. Only assign a brand-new person to the next unused slot ($nextUnused).")
        }
    }
}
