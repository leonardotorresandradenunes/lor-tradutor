package com.lortradutor.app

import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class Translation(val text: String, val sourceLang: String) {
    /**
     * Verdadeiro quando a fala já estava no idioma de destino. O idioma detectado erra em frases
     * curtas, então o texto também precisa ter ficado igual.
     */
    fun isUnchangedFrom(original: String, targetLang: String): Boolean =
        sourceLang.substringBefore('-').equals(targetLang.substringBefore('-'), ignoreCase = true) &&
            letters(text) == letters(original)

    private fun letters(value: String) = value.filter { it.isLetterOrDigit() }.lowercase()
}

data class Subtitle(
    val startMs: Long,
    val endMs: Long,
    val original: String,
    val translated: String
)

data class MediaTranslation(
    val original: String,
    val translated: String,
    val subtitles: List<Subtitle>
)

/** Coordena tudo: a IA da pessoa transcreve e o Google Tradutor traduz. */
object TranslationEngine {

    private const val TRANSLATE_URL = "https://translate.googleapis.com/translate_a/single"
    private const val MAX_TRANSLATE_CHARS = 1800

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    fun transcribe(pcm: ByteArray, prefs: PrefsManager, withTimestamps: Boolean = false): Transcript {
        val wav = PcmAudio.toWav(pcm)
        return when (val provider = prefs.effectiveProvider()) {
            SttProvider.GEMINI ->
                GeminiClient.shared.transcribe(
                    wav, prefs.apiKey, prefs.geminiModel, withTimestamps,
                    retryIfEmpty = pcm.size > 1000 * PcmAudio.BYTES_PER_MS
                )
            else -> transcribeWithWhisper(
                wav, prefs.apiKey, prefs.endpointFor(provider), prefs.modelFor(provider)
            )
        }
    }

    /** Transcreve e traduz um arquivo inteiro, em partes. Com [timed], devolve legendas. */
    fun translateMedia(
        pcm: ByteArray,
        prefs: PrefsManager,
        timed: Boolean,
        onProgress: (Int) -> Unit
    ): MediaTranslation {
        val target = prefs.resolvedTargetLang()
        val originals = mutableListOf<String>()
        val translations = mutableListOf<String>()
        val subtitles = mutableListOf<Subtitle>()
        val ranges = PcmAudio.split(pcm)
        ranges.forEachIndexed { index, range ->
            onProgress(index * 100 / ranges.size)
            val transcript = transcribe(pcm.copyOfRange(range.first, range.last + 1), prefs, timed)
                .shifted((range.first / PcmAudio.BYTES_PER_MS).toLong())
            if (transcript.text.isNotBlank()) {
                originals += transcript.text
                if (timed && transcript.segments.isNotEmpty()) {
                    val lines = translateLines(transcript.segments.map { it.text }, target)
                    transcript.segments.forEachIndexed { i, s ->
                        subtitles += Subtitle(s.startMs, s.endMs, s.text, lines[i])
                    }
                    translations += lines.joinToString(" ")
                } else {
                    translations += translate(transcript.text, target).text
                }
            }
        }
        return MediaTranslation(originals.joinToString(" "), translations.joinToString(" "), subtitles)
    }

    fun translate(text: String, targetLang: String): Translation {
        val pieces = splitText(text.trim(), MAX_TRANSLATE_CHARS)
        if (pieces.isEmpty()) return Translation("", "")
        val done = pieces.map { requestTranslation(it, targetLang) }
        return Translation(done.joinToString(" ") { it.text }, done.first().sourceLang)
    }

    /** Traduz várias linhas mantendo a ordem: uma linha de entrada, uma de saída. */
    fun translateLines(lines: List<String>, targetLang: String): List<String> {
        val result = mutableListOf<String>()
        val batch = mutableListOf<String>()
        fun flush() {
            if (batch.isEmpty()) return
            val joined = requestTranslation(batch.joinToString("\n"), targetLang).text.split("\n")
            result += if (joined.size == batch.size) {
                joined.map { it.trim() }
            } else {
                batch.map { requestTranslation(it, targetLang).text }
            }
            batch.clear()
        }
        for (line in lines.map { it.replace('\n', ' ').trim() }) {
            if (batch.sumOf { it.length + 1 } + line.length > MAX_TRANSLATE_CHARS) flush()
            batch += line
        }
        flush()
        return result
    }

    internal fun splitText(text: String, max: Int): List<String> {
        val parts = mutableListOf<String>()
        var rest = text
        while (rest.length > max) {
            val window = rest.substring(0, max)
            val cut = listOf(
                window.lastIndexOf('\n'),
                window.lastIndexOfAny(charArrayOf('.', '!', '?', '。', '！', '？')),
                window.lastIndexOf(' ')
            ).firstOrNull { it > max / 3 }?.plus(1) ?: max
            parts += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) parts += rest
        return parts
    }

    private fun requestTranslation(text: String, targetLang: String): Translation {
        val url = TRANSLATE_URL.toHttpUrl().newBuilder()
            .addQueryParameter("client", "gtx")
            .addQueryParameter("sl", "auto")
            .addQueryParameter("tl", targetLang)
            .addQueryParameter("dt", "t")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .post(FormBody.Builder().add("q", text).build())
            .build()
        return parseTranslation(execute(request) { code, _ ->
            ApiException(
                if (code == 429) ApiErrorKind.QUOTA else ApiErrorKind.OTHER,
                "Google Translate HTTP $code"
            )
        })
    }

    internal fun parseTranslation(body: String): Translation {
        val root = JSONArray(body)
        val sentences = root.optJSONArray(0) ?: JSONArray()
        val sb = StringBuilder()
        for (i in 0 until sentences.length()) {
            val sentence = sentences.optJSONArray(i) ?: continue
            if (!sentence.isNull(0)) sb.append(sentence.optString(0))
        }
        return Translation(sb.toString().trim(), if (root.isNull(2)) "" else root.optString(2))
    }

    private fun transcribeWithWhisper(
        wav: ByteArray,
        apiKey: String,
        endpoint: String,
        model: String
    ): Transcript {
        if (apiKey.isBlank()) throw ApiException(ApiErrorKind.MISSING_KEY, "Missing API key")
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", "audio.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "verbose_json")
            .build()
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $apiKey")
            .post(body)
            .build()
        val json = JSONObject(execute(request, GeminiClient::errorFor))
        val segments = json.optJSONArray("segments") ?: JSONArray()
        return Transcript(
            json.optString("text").trim(),
            (0 until segments.length()).mapNotNull { i ->
                val s = segments.optJSONObject(i) ?: return@mapNotNull null
                Segment(
                    (s.optDouble("start", 0.0) * 1000).toLong(),
                    (s.optDouble("end", 0.0) * 1000).toLong(),
                    s.optString("text").trim()
                )
            }
        )
    }

    private fun execute(request: Request, onError: (Int, String) -> ApiException): String {
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw onError(response.code, body)
                return body
            }
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ApiException(ApiErrorKind.NETWORK, e.message ?: "network", e)
        }
    }
}
