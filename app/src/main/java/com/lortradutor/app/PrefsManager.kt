package com.lortradutor.app

import android.content.Context
import java.util.Locale

enum class OutputMode(val value: String) {
    BOTH("both"),
    AUDIO_ONLY("audio_only"),
    TEXT_ONLY("text_only");

    companion object {
        fun fromValue(value: String?): OutputMode =
            entries.firstOrNull { it.value == value } ?: BOTH
    }
}

enum class SttProvider(
    val id: String,
    val label: String,
    val defaultEndpoint: String,
    val defaultModel: String
) {
    GROQ(
        id = "groq",
        label = "Groq Whisper (Rápido)",
        defaultEndpoint = "https://api.groq.com/openai/v1/audio/transcriptions",
        defaultModel = "whisper-large-v3-turbo"
    ),
    GEMINI(
        id = "gemini",
        label = "Google Gemini (API Key / Conta Google)",
        defaultEndpoint = "https://generativelanguage.googleapis.com/v1beta/models",
        defaultModel = "gemini-2.5-flash"
    ),
    OPENAI(
        id = "openai",
        label = "OpenAI Whisper",
        defaultEndpoint = "https://api.openai.com/v1/audio/transcriptions",
        defaultModel = "whisper-1"
    ),
    CUSTOM(
        id = "custom",
        label = "Custom (OpenAI-compatible)",
        defaultEndpoint = "https://api.groq.com/openai/v1/audio/transcriptions",
        defaultModel = "whisper-large-v3-turbo"
    );

    companion object {
        fun fromId(id: String?): SttProvider =
            entries.firstOrNull { it.id == id } ?: GROQ
    }
}

class PrefsManager(context: Context) {

    private val prefs = context.getSharedPreferences("lor_tradutor_prefs", Context.MODE_PRIVATE)

    var provider: SttProvider
        get() = SttProvider.fromId(prefs.getString(KEY_PROVIDER, SttProvider.GROQ.id))
        set(value) = prefs.edit().putString(KEY_PROVIDER, value.id).apply()

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_API_KEY, value.trim()).apply()

    var googleAccountEmail: String
        get() = prefs.getString(KEY_GOOGLE_EMAIL, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_GOOGLE_EMAIL, value.trim()).apply()

    var googleOAuthToken: String
        get() = prefs.getString(KEY_GOOGLE_TOKEN, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_GOOGLE_TOKEN, value.trim()).apply()

    var endpoint: String
        get() = prefs.getString(KEY_ENDPOINT, SttProvider.GROQ.defaultEndpoint)?.trim()
            .takeUnless { it.isNullOrEmpty() } ?: SttProvider.GROQ.defaultEndpoint
        set(value) = prefs.edit().putString(KEY_ENDPOINT, value.trim()).apply()

    var model: String
        get() = prefs.getString(KEY_MODEL, SttProvider.GROQ.defaultModel)?.trim()
            .takeUnless { it.isNullOrEmpty() } ?: SttProvider.GROQ.defaultModel
        set(value) = prefs.edit().putString(KEY_MODEL, value.trim()).apply()

    var targetLang: String
        get() = prefs.getString(KEY_TARGET_LANG, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_TARGET_LANG, value.trim()).apply()

    var outputMode: OutputMode
        get() = OutputMode.fromValue(prefs.getString(KEY_OUTPUT_MODE, OutputMode.BOTH.value))
        set(value) = prefs.edit().putString(KEY_OUTPUT_MODE, value.value).apply()

    var speechRate: Float
        get() = prefs.getFloat(KEY_SPEECH_RATE, 1.15f)
        set(value) = prefs.edit().putFloat(KEY_SPEECH_RATE, value).apply()

    fun resolvedTargetLang(): String {
        val custom = targetLang
        if (custom.isNotEmpty()) return custom
        return Locale.getDefault().language.ifEmpty { "pt" }
    }

    fun resolvedTtsLocale(): Locale {
        val lang = resolvedTargetLang()
        val deviceLocale = Locale.getDefault()
        return if (lang.equals(deviceLocale.language, ignoreCase = true)) {
            deviceLocale
        } else if (lang.equals("pt", ignoreCase = true)) {
            Locale("pt", "BR")
        } else {
            Locale.forLanguageTag(lang)
        }
    }

    fun resolvedApiKey(fallbackConstant: String): String {
        val saved = apiKey
        return if (saved.isNotEmpty()) saved else fallbackConstant
    }

    fun hasValidCredential(fallbackConstant: String): Boolean {
        if (provider == SttProvider.GEMINI && googleOAuthToken.isNotEmpty()) return true
        val key = resolvedApiKey(fallbackConstant)
        return key.isNotBlank() && key != "SUA_CHAVE_API_AQUI"
    }

    companion object {
        private const val KEY_PROVIDER = "stt_provider"
        private const val KEY_API_KEY = "stt_api_key"
        private const val KEY_GOOGLE_EMAIL = "google_account_email"
        private const val KEY_GOOGLE_TOKEN = "google_oauth_token"
        private const val KEY_ENDPOINT = "stt_endpoint"
        private const val KEY_MODEL = "stt_model"
        private const val KEY_TARGET_LANG = "target_lang"
        private const val KEY_OUTPUT_MODE = "output_mode"
        private const val KEY_SPEECH_RATE = "speech_rate"
    }
}
