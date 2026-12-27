package com.lortradutor.app

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

object TranslationEngine {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    fun pcmToWav(
        pcmData: ByteArray,
        sampleRate: Int = 16000,
        channels: Int = 1,
        bitsPerSample: Int = 16
    ): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = (channels * bitsPerSample / 8).toShort()
        val dataSize = pcmData.size
        val chunkSize = 36 + dataSize

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(chunkSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1.toShort())
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign)
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()

        return ByteArrayOutputStream(44 + dataSize).apply {
            write(header)
            write(pcmData)
        }.toByteArray()
    }

    /**
     * Full pipeline respecting the user's configured provider:
     * - GEMINI: uses Gemini multimodal audio understanding + translation in one call
     *   (supports either Gemini API Key or Google OAuth Bearer token).
     * - GROQ / OPENAI / CUSTOM: transcribes WAV via Whisper, then translates via Google Translate.
     */
    fun processWav(
        wavBytes: ByteArray,
        prefs: PrefsManager,
        fallbackApiKey: String
    ): Pair<String, String> {
        val targetLang = prefs.resolvedTargetLang()
        if (prefs.provider == SttProvider.GEMINI) {
            return transcribeAndTranslateWithGemini(
                wavBytes = wavBytes,
                apiKey = prefs.apiKey,
                oauthToken = prefs.googleOAuthToken,
                baseUrl = prefs.endpoint,
                model = prefs.model,
                targetLang = targetLang
            )
        }

        val apiKey = prefs.resolvedApiKey(fallbackApiKey)
        val transcribed = transcribeWav(wavBytes, apiKey, prefs.endpoint, prefs.model)
        if (transcribed.isBlank()) return "" to ""
        val translated = translateText(transcribed, targetLang)
        return transcribed to translated
    }

    fun transcribeWav(
        wavBytes: ByteArray,
        apiKey: String,
        endpoint: String,
        model: String
    ): String {
        val requestBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "audio.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType())
            )
            .addFormDataPart("model", model)
            .build()

        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $apiKey")
            .post(requestBody)
            .build()

        client.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("STT HTTP ${response.code}: $bodyStr")
            }
            val json = JSONObject(bodyStr)
            return json.optString("text", "").trim()
        }
    }

    fun transcribeAndTranslateWithGemini(
        wavBytes: ByteArray,
        apiKey: String,
        oauthToken: String,
        baseUrl: String,
        model: String,
        targetLang: String
    ): Pair<String, String> {
        val audioBase64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val prompt = """
            Listen to the audio. Return ONLY a JSON object with two string keys:
            "original": exact transcription of what was spoken (empty string if silence/noise),
            "translated": natural translation of "original" into language code "$targetLang".
        """.trimIndent()

        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray().apply {
                    put(JSONObject().put("text", prompt))
                    put(JSONObject().put("inlineData", JSONObject().apply {
                        put("mimeType", "audio/wav")
                        put("data", audioBase64)
                    }))
                })
            }))
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("temperature", 0.1)
            })
        }

        val cleanBase = baseUrl.trimEnd('/')
        val url = "$cleanBase/$model:generateContent"

        val reqBuilder = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))

        if (apiKey.isNotBlank()) {
            reqBuilder.header("x-goog-api-key", apiKey)
        } else if (oauthToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $oauthToken")
        } else {
            throw IllegalStateException("Missing Gemini API Key or Google OAuth token")
        }

        client.newCall(reqBuilder.build()).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("Gemini HTTP ${response.code}: $bodyStr")
            }
            val root = JSONObject(bodyStr)
            val text = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text", "")
                .orEmpty()
                .trim()
            if (text.isEmpty()) return "" to ""
            val parsed = JSONObject(text)
            return parsed.optString("original", "").trim() to
                parsed.optString("translated", "").trim()
        }
    }

    fun translateText(text: String, targetLang: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""

        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val url = "https://translate.googleapis.com/translate_a/single" +
            "?client=gtx&sl=auto&tl=$targetLang&dt=t&q=$encoded"

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("Translate HTTP ${response.code}: $bodyStr")
            }
            val rootArray = JSONArray(bodyStr)
            val sentences = rootArray.optJSONArray(0) ?: return ""
            val sb = StringBuilder()
            for (i in 0 until sentences.length()) {
                val sentenceArr = sentences.optJSONArray(i) ?: continue
                val part = sentenceArr.optString(0, "")
                if (part.isNotEmpty()) {
                    sb.append(part)
                }
            }
            return sb.toString().trim()
        }
    }
}
