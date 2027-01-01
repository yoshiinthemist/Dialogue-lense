package com.example.data.ai

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class MissingApiKeyException(message: String) : IllegalStateException(message)
class InvalidApiKeyException(message: String) : IllegalStateException(message)
class TransientRateLimitException(message: String) : IllegalStateException(message)
class QuotaExhaustedException(message: String) : IllegalStateException(message)

sealed interface GeminiPart {
    data class Text(val text: String) : GeminiPart
    data class InlineData(val bytes: ByteArray, val mimeType: String) : GeminiPart
    data class BitmapImage(val bitmap: Bitmap, val quality: Int = 82) : GeminiPart
    data class YouTubeFileData(
        val watchUrl: String,
        val startOffsetSec: Int? = null,
        val endOffsetSec: Int? = null,
    ) : GeminiPart
}

data class GeminiGenerationConfig(
    val responseMimeType: String? = null,
    val responseSchema: JSONObject? = null,
    val temperature: Float? = null,
    val maxOutputTokens: Int? = null,
)

data class GeminiRestResponse(
    val text: String?,
    val finishReason: String?,
    val groundingQueries: List<String> = emptyList(),
    val groundingSources: List<String> = emptyList(),
)

/**
 * Lightweight, Firebase-free REST client for the official Gemini Developer API
 * (`generativelanguage.googleapis.com/v1beta/models/{model}:generateContent`).
 */
class GeminiRestClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val apiKeyProvider: () -> String = { "" },
    private val baseUrl: String = AiModelConfig.GEMINI_API_BASE_URL,
) {

    fun hasApiKey(): Boolean = ApiKeyVault.isUsableGeminiKey(apiKeyProvider())

    suspend fun generateContent(
        modelName: String,
        parts: List<GeminiPart>,
        generationConfig: GeminiGenerationConfig = GeminiGenerationConfig(),
        enableGoogleSearch: Boolean = false,
    ): GeminiRestResponse = withContext(Dispatchers.IO) {
        val apiKey = apiKeyProvider().trim()
        if (!ApiKeyVault.isUsableGeminiKey(apiKey)) {
            throw MissingApiKeyException(
                "Gemini API key not configured. Add a Gemini API key in Settings → AI Providers (free tier available) or switch to OpenAI."
            )
        }

        val partsArray = JSONArray()
        parts.forEach { part ->
            when (part) {
                is GeminiPart.Text -> {
                    partsArray.put(JSONObject().put("text", part.text))
                }
                is GeminiPart.InlineData -> {
                    val b64 = Base64.encodeToString(part.bytes, Base64.NO_WRAP)
                    partsArray.put(
                        JSONObject().put(
                            "inlineData",
                            JSONObject()
                                .put("mimeType", part.mimeType)
                                .put("data", b64),
                        )
                    )
                }
                is GeminiPart.BitmapImage -> {
                    val stream = ByteArrayOutputStream()
                    part.bitmap.compress(Bitmap.CompressFormat.JPEG, part.quality.coerceIn(50, 95), stream)
                    val b64 = Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
                    partsArray.put(
                        JSONObject().put(
                            "inlineData",
                            JSONObject()
                                .put("mimeType", "image/jpeg")
                                .put("data", b64),
                        )
                    )
                }
                is GeminiPart.YouTubeFileData -> {
                    val obj = JSONObject().put(
                        "fileData",
                        JSONObject()
                            .put("mimeType", "video/mp4")
                            .put("fileUri", part.watchUrl),
                    )
                    if (part.startOffsetSec != null && part.endOffsetSec != null && part.endOffsetSec > part.startOffsetSec) {
                        obj.put(
                            "videoMetadata",
                            JSONObject()
                                .put("startOffset", "${part.startOffsetSec}s")
                                .put("endOffset", "${part.endOffsetSec}s"),
                        )
                    }
                    partsArray.put(obj)
                }
            }
        }

        val bodyJson = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", partsArray)
                ),
            )

        val genCfg = JSONObject()
        generationConfig.responseMimeType?.let { genCfg.put("responseMimeType", it) }
        generationConfig.responseSchema?.let { genCfg.put("responseSchema", it) }
        generationConfig.temperature?.let { genCfg.put("temperature", it.toDouble()) }
        generationConfig.maxOutputTokens?.let { genCfg.put("maxOutputTokens", it) }
        if (genCfg.length() > 0) {
            bodyJson.put("generationConfig", genCfg)
        }
        if (enableGoogleSearch) {
            bodyJson.put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        }

        val cleanBase = baseUrl.trimEnd('/')
        val cleanModel = modelName.trim().removePrefix("models/")
        val request = Request.Builder()
            .url("$cleanBase/models/$cleanModel:generateContent")
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        executeCancellable(request)
    }

    private suspend fun executeCancellable(request: Request): GeminiRestResponse {
        return suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        val rawBody = runCatching { res.body?.string().orEmpty() }.getOrDefault("")
                        if (!cont.isActive) return
                        if (res.code !in 200..299) {
                            cont.resumeWithException(classifyHttpError(res.code, rawBody))
                            return
                        }
                        try {
                            val parsed = parseResponse(rawBody)
                            cont.resume(parsed)
                        } catch (e: Exception) {
                            cont.resumeWithException(e)
                        }
                    }
                }
            })
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(75, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        internal fun classifyHttpError(httpCode: Int, rawBody: String): Exception {
            val root = runCatching { JSONObject(rawBody) }.getOrNull()
            val errObj = root?.optJSONObject("error")
            val message = errObj?.optString("message", "").orEmpty().trim()
            val status = errObj?.optString("status", "").orEmpty().trim()
            val combined = "$httpCode $status $message".lowercase()

            return when (httpCode) {
                401, 403 -> InvalidApiKeyException(
                    message.ifBlank { "Gemini API key was rejected (HTTP $httpCode). Check your key in Settings." }
                )
                429 -> {
                    val isPermanentQuota = combined.contains("billing") ||
                        combined.contains("daily") ||
                        combined.contains("per day") ||
                        combined.contains("free_tier_requests") ||
                        combined.contains("credits are depleted") ||
                        combined.contains("prepayment credits") ||
                        combined.contains("exceeded your current quota")
                    if (isPermanentQuota) {
                        QuotaExhaustedException(
                            "429 RESOURCE_EXHAUSTED: ${message.ifBlank { "Gemini quota exhausted." }}"
                        )
                    } else {
                        TransientRateLimitException(
                            "Gemini rate limit (RPM burst — retrying): ${message.ifBlank { "Too many requests" }}"
                        )
                    }
                }
                else -> IllegalStateException(
                    message.ifBlank { "Gemini API request failed (HTTP $httpCode)." }
                )
            }
        }

        internal fun parseResponse(rawBody: String): GeminiRestResponse {
            val root = JSONObject(rawBody)
            val candidates = root.optJSONArray("candidates")
            val first = candidates?.optJSONObject(0)
            val finishReason = first?.optString("finishReason", "").orEmpty().ifBlank { null }
            val parts = first?.optJSONObject("content")?.optJSONArray("parts")
            val text = buildString {
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val p = parts.optJSONObject(i) ?: continue
                        val t = p.optString("text", "")
                        if (t.isNotEmpty()) append(t)
                    }
                }
            }.ifBlank { null }

            val queries = mutableListOf<String>()
            val sources = mutableListOf<String>()
            val gm = first?.optJSONObject("groundingMetadata")
            gm?.optJSONArray("webSearchQueries")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val q = arr.optString(i, "").trim()
                    if (q.isNotBlank()) queries.add(q)
                }
            }
            gm?.optJSONArray("groundingChunks")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val web = arr.optJSONObject(i)?.optJSONObject("web") ?: continue
                    val label = listOfNotNull(
                        web.optString("title", "").trim().takeIf { it.isNotBlank() },
                        web.optString("uri", "").trim().takeIf { it.isNotBlank() },
                    ).joinToString(" · ")
                    if (label.isNotBlank()) sources.add(label)
                }
            }
            return GeminiRestResponse(
                text = text,
                finishReason = finishReason,
                groundingQueries = queries,
                groundingSources = sources,
            )
        }
    }
}

/**
 * Tiny JSON Schema builder matching the Gemini Developer REST API `responseSchema` format
 * (OpenAPI 3.0 subset: OBJECT, ARRAY, STRING, NUMBER, BOOLEAN).
 */
internal object GeminiSchema {
    fun obj(properties: Map<String, JSONObject>, required: List<String> = properties.keys.toList()): JSONObject {
        val propsObj = JSONObject()
        properties.forEach { (k, v) -> propsObj.put(k, v) }
        val schema = JSONObject()
            .put("type", "OBJECT")
            .put("properties", propsObj)
        if (required.isNotEmpty()) {
            schema.put("required", JSONArray(required))
        }
        return schema
    }

    fun array(items: JSONObject, description: String = ""): JSONObject = JSONObject()
        .put("type", "ARRAY")
        .put("items", items)
        .apply { if (description.isNotBlank()) put("description", description) }

    fun string(description: String = ""): JSONObject = JSONObject()
        .put("type", "STRING")
        .apply { if (description.isNotBlank()) put("description", description) }

    fun enumeration(values: List<String>, description: String = ""): JSONObject = JSONObject()
        .put("type", "STRING")
        .put("enum", JSONArray(values))
        .apply { if (description.isNotBlank()) put("description", description) }

    fun number(description: String = ""): JSONObject = JSONObject()
        .put("type", "NUMBER")
        .apply { if (description.isNotBlank()) put("description", description) }

    fun boolean(description: String = ""): JSONObject = JSONObject()
        .put("type", "BOOLEAN")
        .apply { if (description.isNotBlank()) put("description", description) }
}
