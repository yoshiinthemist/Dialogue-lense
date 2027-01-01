package com.example.data.ai

/**
 * Standalone direct-API provider diagnostics (Firebase App Check removed).
 * Preserves the diagnostic summary interface used across ViewModel & Diagnostics sheets.
 */
object AppCheckDiagnostics {
    @Volatile
    var providerLabel: String = "Direct API (Standalone)"
        internal set

    @Volatile
    var detail: String = "Ready"
        internal set

    @Volatile
    var isHealthy: Boolean = true
        internal set

    fun updateStatus(label: String, detailText: String, healthy: Boolean) {
        providerLabel = label
        detail = detailText
        isHealthy = healthy
    }

    fun summaryLine(): String = "$providerLabel · $detail"
}

/**
 * No-op token warm-up retained for pipeline call-site compatibility now that
 * DialogueLens communicates directly with Gemini & OpenAI REST APIs without Firebase App Check.
 */
suspend fun awaitWarmAppCheckToken(
    forceRefresh: Boolean = false,
    timeoutMs: Long = 4_000L,
): Boolean = true
