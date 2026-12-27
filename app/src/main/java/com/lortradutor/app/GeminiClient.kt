package com.lortradutor.app

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Motivo de uma falha de serviço, para a tela poder explicar o que fazer. */
enum class ApiErrorKind { MISSING_KEY, INVALID_KEY, QUOTA, MODEL, NETWORK, OTHER }

class ApiException(
    val kind: ApiErrorKind,
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

/**
 * Cliente do Gemini usando a chave da conta Google da própria pessoa.
 *
 * A IA só transcreve (fala -> texto) e fala (texto -> voz). Quem traduz é o Google Tradutor.
 */
class GeminiClient(
    private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
    private val now: () -> Long = System::currentTimeMillis
) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    /** Falar precisa ser rápido: se demorar, usamos a voz do aparelho. */
    private val speechClient = client.newBuilder()
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    /** Modelos que falharam há pouco e até quando evitá-los. */
    private val pausedUntil = ConcurrentHashMap<String, Long>()

    /** Modelos que a conta consegue usar para ouvir áudio. Também serve para validar a chave. */
    fun listListeningModels(apiKey: String): List<String> {
        val url = "$baseUrl/models".toHttpUrl().newBuilder()
            .addQueryParameter("pageSize", "1000")
            .build()
        val request = Request.Builder().url(url).header(KEY_HEADER, apiKey).get().build()
        val models = JSONObject(execute(client, request)).optJSONArray("models") ?: JSONArray()
        return (0 until models.length())
            .mapNotNull { models.optJSONObject(it) }
            .filter { model ->
                val methods = model.optJSONArray("supportedGenerationMethods") ?: JSONArray()
                (0 until methods.length()).any { methods.optString(it) == "generateContent" }
            }
            .map { it.optString("name").removePrefix("models/") }
            .filter { LISTENING_MODEL.matches(it) }
            .distinct()
            .sortedDescending()
    }

    fun transcribe(
        wavBytes: ByteArray,
        apiKey: String,
        preferredModel: String = "",
        withTimestamps: Boolean = false,
        retryIfEmpty: Boolean = false
    ): Transcript {
        val models = candidates(preferredModel, LISTENING_MODELS)
        var used = ""
        val first = withFallback(apiKey, models) { model ->
            used = model
            listen(model, wavBytes, apiKey, withTimestamps)
        }
        if (first.text.isNotBlank() || !retryIfEmpty) return first
        // Havia som, mas o modelo não devolveu texto: outro modelo confere antes de desistir.
        return try {
            withFallback(apiKey, (models - used).take(1)) { listen(it, wavBytes, apiKey, withTimestamps) }
        } catch (e: ApiException) {
            first
        }
    }

    private fun listen(
        model: String,
        wavBytes: ByteArray,
        apiKey: String,
        withTimestamps: Boolean
    ): Transcript {
        val audioPart = JSONObject().put(
            "inlineData",
            JSONObject()
                .put("mimeType", "audio/wav")
                .put("data", Base64.getEncoder().encodeToString(wavBytes))
        )
        return if (model.contains("transcribe")) {
            val config = JSONObject().put(
                "audioTranscriptionConfig",
                JSONObject().put("wordTimestamp", withTimestamps)
            )
            parseTranscription(generate(client, model, apiKey, JSONArray().put(audioPart), config))
        } else {
            val parts = JSONArray()
                .put(JSONObject().put("text", TRANSCRIBE_PROMPT))
                .put(audioPart)
            val config = JSONObject().put("responseMimeType", "application/json")
            parseSegmentsJson(textOf(generate(client, model, apiKey, parts, config)))
        }
    }

    /** Gera a fala em WAV. */
    fun synthesize(text: String, apiKey: String, voice: String): ByteArray =
        withFallback(apiKey, SPEAKING_MODELS) { model ->
            val part = JSONObject()
                .put("text", text)
                .put("speechMetadata", JSONObject().put("style", "natural, warm and conversational"))
            val config = JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put(
                    "speechConfig",
                    JSONObject().put("voiceConfig", JSONObject().put("voice", voice))
                )
            val response = generate(speechClient, model, apiKey, JSONArray().put(part), config)
            val audio = partsOf(response).mapNotNull { it.optJSONObject("inlineData") }.firstOrNull()
                ?: throw ApiException(ApiErrorKind.MODEL, "$model: no audio")
            val bytes = Base64.getDecoder().decode(audio.getString("data"))
            if (bytes.size > 4 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF") {
                bytes
            } else {
                val rate = RATE.find(audio.optString("mimeType"))?.groupValues?.get(1)?.toInt() ?: 24000
                PcmAudio.toWav(bytes, rate)
            }
        }

    private fun candidates(preferred: String, defaults: List<String>): List<String> =
        (listOf(preferred) + defaults).filter { it.isNotBlank() }.distinct()

    /**
     * Tenta cada modelo até um funcionar. Um modelo aposentado, ocupado ou sem cota não pode
     * derrubar o app; já um problema na chave vale para todos, então paramos na hora.
     */
    private fun <T> withFallback(apiKey: String, models: List<String>, call: (String) -> T): T {
        if (apiKey.isBlank()) throw ApiException(ApiErrorKind.MISSING_KEY, "Missing API key")
        var quotaError: ApiException? = null
        var lastError: ApiException? = null
        for (model in models) {
            val pauseKey = "${apiKey.hashCode()}/$model"
            val pause = pausedUntil[pauseKey]
            if (pause != null && pause > now()) continue
            try {
                return call(model)
            } catch (e: ApiException) {
                when (e.kind) {
                    ApiErrorKind.MODEL -> pausedUntil[pauseKey] = now() + MODEL_PAUSE_MS
                    ApiErrorKind.QUOTA -> {
                        pausedUntil[pauseKey] = now() + QUOTA_PAUSE_MS
                        quotaError = e
                    }
                    ApiErrorKind.OTHER -> Unit
                    else -> throw e
                }
                lastError = e
            }
        }
        throw quotaError ?: lastError
            ?: ApiException(ApiErrorKind.QUOTA, "All models are temporarily unavailable")
    }

    private fun generate(
        http: OkHttpClient,
        model: String,
        apiKey: String,
        parts: JSONArray,
        config: JSONObject
    ): JSONObject {
        val payload = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", config)
        val request = Request.Builder()
            .url("$baseUrl/models/$model:generateContent")
            .header(KEY_HEADER, apiKey)
            .post(payload.toString().toRequestBody(JSON))
            .build()
        return JSONObject(execute(http, request))
    }

    private fun execute(http: OkHttpClient, request: Request): String {
        try {
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw errorFor(response.code, body)
                return body
            }
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ApiException(ApiErrorKind.NETWORK, e.message ?: "network", e)
        }
    }

    companion object {
        val shared by lazy { GeminiClient() }

        /** Do mais indicado ao mais geral. O primeiro é feito só para transcrever. */
        val LISTENING_MODELS = listOf(
            "gemini-3.5-transcribe",
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash",
            "gemini-3.6-flash"
        )
        val SPEAKING_MODELS = listOf("gemini-3.8-flash-lite-tts", "gemini-3.8-flash-tts")

        private const val KEY_HEADER = "x-goog-api-key"
        private const val MODEL_PAUSE_MS = 10 * 60_000L
        private const val QUOTA_PAUSE_MS = 60_000L
        private val JSON = "application/json".toMediaType()
        private val RATE = Regex("rate=(\\d+)")
        private val LISTENING_MODEL =
            Regex("gemini-\\d+(\\.\\d+)?-(flash|flash-lite|pro|transcribe)(-preview)?")

        private const val TRANSCRIBE_PROMPT =
            "Transcribe the speech in this audio in its original language. Do not translate. " +
                "Return only a JSON array. Each item is one short sentence: " +
                "{\"start\": seconds, \"end\": seconds, \"text\": \"...\"}. " +
                "Return [] if there is no speech."

        internal fun errorFor(code: Int, body: String): ApiException {
            val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
            val message = error?.optString("message").orEmpty().ifBlank { "HTTP $code" }
            val badKey = body.contains("API_KEY_INVALID") ||
                message.contains("api key", ignoreCase = true)
            val kind = when {
                code == 401 || code == 403 || (code == 400 && badKey) -> ApiErrorKind.INVALID_KEY
                code == 429 -> ApiErrorKind.QUOTA
                code == 400 || code == 404 -> ApiErrorKind.MODEL
                else -> ApiErrorKind.OTHER
            }
            return ApiException(kind, message)
        }

        private fun partsOf(response: JSONObject): List<JSONObject> {
            val parts = response.optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts") ?: return emptyList()
            return (0 until parts.length()).mapNotNull { parts.optJSONObject(it) }
        }

        private fun textOf(response: JSONObject): String = partsOf(response)
            .filterNot { it.optBoolean("thought") }
            .joinToString("") { it.optString("text") }

        internal fun parseTranscription(response: JSONObject): Transcript {
            val segments = mutableListOf<Segment>()
            val texts = mutableListOf<String>()
            for (part in partsOf(response)) {
                val detail = part.optJSONObject("audioTranscription")
                val words = detail?.optJSONArray("words") ?: JSONArray()
                val timed = (0 until words.length()).mapNotNull { i ->
                    val word = words.optJSONObject(i) ?: return@mapNotNull null
                    TimedWord(
                        word.optString("word"),
                        offsetMs(word.optString("startOffset")),
                        offsetMs(word.optString("endOffset"))
                    )
                }
                segments += Transcript.segmentsFrom(timed)
                val text = part.optString("text").ifBlank { detail?.optString("text").orEmpty() }
                    .ifBlank { Transcript.join(timed.map { it.text }) }
                if (text.isNotBlank()) texts += text.trim()
            }
            return Transcript(texts.joinToString(" "), segments)
        }

        internal fun parseSegmentsJson(raw: String): Transcript {
            val clean = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            if (clean.isEmpty()) return Transcript("", emptyList())
            val array = runCatching { JSONArray(clean) }.getOrElse {
                throw ApiException(ApiErrorKind.MODEL, "Unexpected transcription format", it)
            }
            val segments = (0 until array.length()).mapNotNull { i ->
                val item = array.optJSONObject(i) ?: return@mapNotNull null
                val text = item.optString("text").trim()
                if (text.isEmpty()) return@mapNotNull null
                val start = (item.optDouble("start", 0.0) * 1000).toLong()
                Segment(start, maxOf(start, (item.optDouble("end", 0.0) * 1000).toLong()), text)
            }
            return Transcript(segments.joinToString(" ") { it.text }, segments)
        }

        private fun offsetMs(value: String): Long =
            ((value.removeSuffix("s").toDoubleOrNull() ?: 0.0) * 1000).toLong()
    }
}
