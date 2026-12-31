package com.example.data.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Single source of truth for standalone AI model identifiers and endpoints.
 */
object AiModelConfig {
    const val GEMINI_API_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    const val GEMINI_PRIMARY_MODEL = "gemini-2.5-flash"
    const val GEMINI_PRIMARY_LABEL = "Gemini 2.5 Flash"
    const val GEMINI_LITE_MODEL = "gemini-2.5-flash-lite"
    const val GEMINI_LITE_LABEL = "Gemini 2.5 Flash-Lite"
}

enum class PrimaryAiProvider(val label: String) {
    AUTO("Auto (Gemini → OpenAI)"),
    GEMINI_ONLY("Gemini API"),
    OPENAI_PRIMARY("OpenAI Primary (Whisper + GPT-4o-mini)"),
}

data class ApiKeySnapshot(
    val hasGeminiKey: Boolean = false,
    val hasOpenAiKey: Boolean = false,
    val geminiKeyMask: String = "",
    val openAiKeyMask: String = "",
    val geminiKeyFromUser: Boolean = false,
    val openAiKeyFromUser: Boolean = false,
    val primaryProvider: PrimaryAiProvider = PrimaryAiProvider.AUTO,
)

/**
 * Standalone on-device encrypted vault for user-supplied Gemini & OpenAI API keys.
 * Uses Android Keystore AES-256-GCM encryption on physical/emulator devices, with a safe
 * obfuscated fallback when running inside JVM/Robolectric unit test environments.
 */
class ApiKeyVault(
    context: Context,
    private val buildConfigGeminiKey: () -> String = { "" },
    private val buildConfigOpenAiKey: () -> String = { "" },
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    private val _snapshot = MutableStateFlow(computeSnapshot())
    val snapshot: StateFlow<ApiKeySnapshot> = _snapshot.asStateFlow()

    fun getEffectiveGeminiApiKey(): String = synchronized(lock) {
        val stored = readDecrypted(KEY_GEMINI)
        if (isUsableGeminiKey(stored)) return stored
        val fallback = buildConfigGeminiKey().trim()
        if (isUsableGeminiKey(fallback)) fallback else ""
    }

    fun getEffectiveOpenAiApiKey(): String = synchronized(lock) {
        val stored = readDecrypted(KEY_OPENAI)
        if (OpenAiFallbackBackendClient.isUsableSecret(stored)) return stored
        val fallback = buildConfigOpenAiKey().trim()
        if (OpenAiFallbackBackendClient.isUsableSecret(fallback)) fallback else ""
    }

    fun getPrimaryProvider(): PrimaryAiProvider = synchronized(lock) {
        val raw = prefs.getString(KEY_PRIMARY_PROVIDER, null)
        PrimaryAiProvider.entries.firstOrNull { it.name == raw } ?: PrimaryAiProvider.AUTO
    }

    fun setPrimaryProvider(provider: PrimaryAiProvider) {
        synchronized(lock) {
            prefs.edit().putString(KEY_PRIMARY_PROVIDER, provider.name).apply()
            _snapshot.value = computeSnapshot()
        }
    }

    fun setGeminiApiKey(rawKey: String) {
        synchronized(lock) {
            val clean = rawKey.trim()
            if (clean.isBlank()) {
                prefs.edit().remove(KEY_GEMINI).apply()
            } else {
                writeEncrypted(KEY_GEMINI, clean)
            }
            _snapshot.value = computeSnapshot()
        }
    }

    fun setOpenAiApiKey(rawKey: String) {
        synchronized(lock) {
            val clean = rawKey.trim()
            if (clean.isBlank()) {
                prefs.edit().remove(KEY_OPENAI).apply()
            } else {
                writeEncrypted(KEY_OPENAI, clean)
            }
            _snapshot.value = computeSnapshot()
        }
    }

    fun clearAllKeys() {
        synchronized(lock) {
            prefs.edit()
                .remove(KEY_GEMINI)
                .remove(KEY_OPENAI)
                .apply()
            _snapshot.value = computeSnapshot()
        }
    }

    private fun computeSnapshot(): ApiKeySnapshot {
        val storedGemini = readDecrypted(KEY_GEMINI)
        val storedOpenAi = readDecrypted(KEY_OPENAI)
        val userGemini = isUsableGeminiKey(storedGemini)
        val userOpenAi = OpenAiFallbackBackendClient.isUsableSecret(storedOpenAi)
        val effectiveGemini = if (userGemini) storedGemini else buildConfigGeminiKey().trim().takeIf(::isUsableGeminiKey).orEmpty()
        val effectiveOpenAi = if (userOpenAi) storedOpenAi else buildConfigOpenAiKey().trim().takeIf(OpenAiFallbackBackendClient::isUsableSecret).orEmpty()
        val primary = PrimaryAiProvider.entries.firstOrNull {
            it.name == prefs.getString(KEY_PRIMARY_PROVIDER, null)
        } ?: PrimaryAiProvider.AUTO
        return ApiKeySnapshot(
            hasGeminiKey = effectiveGemini.isNotBlank(),
            hasOpenAiKey = effectiveOpenAi.isNotBlank(),
            geminiKeyMask = maskKey(effectiveGemini),
            openAiKeyMask = maskKey(effectiveOpenAi),
            geminiKeyFromUser = userGemini,
            openAiKeyFromUser = userOpenAi,
            primaryProvider = primary,
        )
    }

    private fun writeEncrypted(prefKey: String, plaintext: String) {
        val encoded = runCatching {
            val key = getOrCreateKeystoreSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(1 + iv.size + ciphertext.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
            ENC_PREFIX_KS + Base64.encodeToString(combined, Base64.NO_WRAP)
        }.getOrElse {
            // Robolectric / environments without AndroidKeyStore provider
            ENC_PREFIX_FALLBACK + Base64.encodeToString(plaintext.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }
        prefs.edit().putString(prefKey, encoded).apply()
    }

    private fun readDecrypted(prefKey: String): String {
        val raw = prefs.getString(prefKey, null)?.trim().orEmpty()
        if (raw.isBlank()) return ""
        return when {
            raw.startsWith(ENC_PREFIX_KS) -> runCatching {
                val combined = Base64.decode(raw.removePrefix(ENC_PREFIX_KS), Base64.NO_WRAP)
                if (combined.size < 2) return ""
                val ivLen = combined[0].toInt() and 0xFF
                if (ivLen <= 0 || combined.size <= 1 + ivLen) return ""
                val iv = combined.copyOfRange(1, 1 + ivLen)
                val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)
                val key = getOrCreateKeystoreSecretKey()
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                String(cipher.doFinal(ciphertext), Charsets.UTF_8).trim()
            }.getOrDefault("")
            raw.startsWith(ENC_PREFIX_FALLBACK) -> runCatching {
                String(Base64.decode(raw.removePrefix(ENC_PREFIX_FALLBACK), Base64.NO_WRAP), Charsets.UTF_8).trim()
            }.getOrDefault("")
            else -> raw
        }
    }

    private fun getOrCreateKeystoreSecretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "dialoguelens_secure_keys_v1"
        private const val KEY_GEMINI = "gemini_api_key"
        private const val KEY_OPENAI = "openai_api_key"
        private const val KEY_PRIMARY_PROVIDER = "primary_ai_provider"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "dialoguelens_byok_aes_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val ENC_PREFIX_KS = "ks1:"
        private const val ENC_PREFIX_FALLBACK = "fb1:"

        fun isUsableGeminiKey(raw: String?): Boolean {
            val trimmed = raw?.trim().orEmpty()
            return trimmed.isNotEmpty() &&
                !trimmed.equals("GEMINI_API_KEY_DEFAULT_VALUE", ignoreCase = true) &&
                !trimmed.equals("null", ignoreCase = true)
        }

        fun maskKey(raw: String): String {
            val clean = raw.trim()
            if (clean.length <= 8) return if (clean.isEmpty()) "" else "••••"
            return "${clean.take(4)}••••${clean.takeLast(4)}"
        }
    }
}
