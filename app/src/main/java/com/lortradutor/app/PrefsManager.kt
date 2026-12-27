package com.lortradutor.app

import android.content.Context
import androidx.annotation.DrawableRes
import java.util.Locale

enum class MascotType(
    val id: String,
    val label: String,
    @DrawableRes val drawableRes: Int,
    val greetingPt: String,
    val greetingEn: String
) {
    JENIFFER_PETER_PAN(
        id = "jeniffer_peter_pan",
        label = "Jeniffer & Peter Pan",
        drawableRes = R.drawable.mascot_avatar,
        greetingPt = "Oi! Eu e o Peter Pan estamos prontos pra traduzir!",
        greetingEn = "Hi! Peter Pan and I are ready to translate!"
    ),
    JENIFFER(
        id = "jeniffer",
        label = "Jeniffer",
        drawableRes = R.drawable.mascot_jeniffer,
        greetingPt = "Oi! Estou ouvindo e traduzindo pra você!",
        greetingEn = "Hi! I am listening and translating for you!"
    ),
    PETER_PAN(
        id = "peter_pan",
        label = "Peter Pan (Pet)",
        drawableRes = R.drawable.mascot_peter_pan,
        greetingPt = "Au au! Peter Pan pronto pra traduzir!",
        greetingEn = "Woof! Peter Pan is ready to translate!"
    ),
    LOR_BOT(
        id = "lor_bot",
        label = "LOR-Bot",
        drawableRes = R.drawable.mascot_lorbot,
        greetingPt = "LOR-Bot online! Modo tradução pronto.",
        greetingEn = "LOR-Bot online! Translation mode ready."
    ),
    OWL(
        id = "owl",
        label = "Coruja Cyber LOR",
        drawableRes = R.drawable.mascot_owl,
        greetingPt = "Coruja LOR ativa! Monitorando idiomas.",
        greetingEn = "Cyber Owl active! Monitoring languages."
    ),
    FOX(
        id = "fox",
        label = "Raposinha Tech LOR",
        drawableRes = R.drawable.mascot_fox,
        greetingPt = "Raposinha conectada! Vamos traduzir?",
        greetingEn = "Tech Fox connected! Shall we translate?"
    ),
    CAT(
        id = "cat",
        label = "Gatinho Sinal LOR",
        drawableRes = R.drawable.mascot_cat,
        greetingPt = "Miau! Sinal forte e tradução pronta!",
        greetingEn = "Meow! Strong signal and ready to translate!"
    ),
    ORB(
        id = "orb",
        label = "Orbe Vivo LOR",
        drawableRes = R.drawable.mascot_orb,
        greetingPt = "Orbe LOR ativo! Pode dar o play.",
        greetingEn = "LOR Orb active! Press play anytime."
    );

    fun defaultPitch(): Float = when (this) {
        JENIFFER, JENIFFER_PETER_PAN -> 1.05f
        PETER_PAN -> 1.25f
        FOX, CAT -> 1.12f
        LOR_BOT -> 0.94f
        OWL, ORB -> 1.0f
    }

    fun greeting(): String =
        if (Locale.getDefault().language.equals("pt", ignoreCase = true)) greetingPt else greetingEn

    companion object {
        fun fromId(id: String?): MascotType =
            entries.firstOrNull { it.id == id } ?: JENIFFER_PETER_PAN
    }
}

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
    GOOGLE_DEVICE(
        id = "google_device",
        label = "Conta Google / Aparelho (Grátis, sem chave)",
        defaultEndpoint = "",
        defaultModel = "google-speech"
    ),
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

    var mascot: MascotType
        get() = MascotType.fromId(prefs.getString(KEY_MASCOT, MascotType.JENIFFER_PETER_PAN.id))
        set(value) = prefs.edit().putString(KEY_MASCOT, value.id).apply()

    var liveMicMode: Boolean
        get() = prefs.getBoolean(KEY_LIVE_MIC_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_LIVE_MIC_MODE, value).apply()

    var ttsVoiceName: String
        get() = prefs.getString(KEY_TTS_VOICE, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_TTS_VOICE, value.trim()).apply()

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

    fun autoConfigureFromApiKey(rawKey: String) {
        val k = rawKey.trim()
        apiKey = k
        if (k.isEmpty()) return
        when {
            k.startsWith("AIza") -> {
                provider = SttProvider.GEMINI
                endpoint = SttProvider.GEMINI.defaultEndpoint
                model = SttProvider.GEMINI.defaultModel
            }
            k.startsWith("gsk_") -> {
                provider = SttProvider.GROQ
                endpoint = SttProvider.GROQ.defaultEndpoint
                model = SttProvider.GROQ.defaultModel
            }
            k.startsWith("sk-") -> {
                provider = SttProvider.OPENAI
                endpoint = SttProvider.OPENAI.defaultEndpoint
                model = SttProvider.OPENAI.defaultModel
            }
            provider == SttProvider.GOOGLE_DEVICE -> {
                provider = SttProvider.GROQ
                endpoint = SttProvider.GROQ.defaultEndpoint
                model = SttProvider.GROQ.defaultModel
            }
        }
    }

    fun hasValidCredential(fallbackConstant: String): Boolean {
        if (provider == SttProvider.GOOGLE_DEVICE && apiKey.isBlank()) return true
        if (provider == SttProvider.GEMINI && googleOAuthToken.isNotEmpty()) return true
        if (googleAccountEmail.isNotEmpty() && apiKey.isBlank()) return true
        val key = resolvedApiKey(fallbackConstant)
        return key.isNotBlank() && key != "SUA_CHAVE_API_AQUI"
    }

    fun shouldUseDeviceGoogleSpeech(fallbackConstant: String): Boolean {
        val key = resolvedApiKey(fallbackConstant)
        if (key.isNotBlank() && key != "SUA_CHAVE_API_AQUI") return false
        if (provider == SttProvider.GEMINI && googleOAuthToken.isNotEmpty()) return false
        return true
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
        private const val KEY_MASCOT = "mascot_type"
        private const val KEY_LIVE_MIC_MODE = "live_mic_mode"
        private const val KEY_TTS_VOICE = "tts_voice_name"
    }
}
