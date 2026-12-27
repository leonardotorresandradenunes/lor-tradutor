package com.lortradutor.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Transforma texto em um arquivo de voz. Usa a voz natural do Gemini com a chave da pessoa e,
 * se ela não estiver disponível, a melhor voz instalada no aparelho.
 *
 * Tudo vira arquivo e toca pelo próprio app, e assim a captura consegue ignorar a nossa voz.
 */
class VoiceSynthesizer(context: Context, private val prefs: PrefsManager) {

    private val dir = File(context.cacheDir, "voice/${UUID.randomUUID()}").apply { mkdirs() }
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val deviceReady = CompletableDeferred<Boolean>()
    private val deviceVoice = TextToSpeech(context.applicationContext) { status ->
        deviceReady.complete(status == TextToSpeech.SUCCESS)
    }

    init {
        deviceVoice.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onDone(id: String?) = finish(id, true)
            override fun onStop(id: String?, interrupted: Boolean) = finish(id, false)

            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) = finish(id, false)
            override fun onError(id: String?, errorCode: Int) = finish(id, false)

            private fun finish(id: String?, ok: Boolean) {
                pending.remove(id ?: return)?.complete(ok)
            }
        })
    }

    suspend fun synthesize(text: String): File? {
        if (text.isBlank()) return null
        val file = File(dir, "${UUID.randomUUID()}.wav")
        if (prefs.naturalVoiceEnabled && prefs.hasApiKey &&
            prefs.effectiveProvider() == SttProvider.GEMINI
        ) {
            try {
                val wav = runInterruptible(Dispatchers.IO) {
                    GeminiClient.shared.synthesize(text, prefs.apiKey, prefs.resolvedNaturalVoice())
                }
                withContext(Dispatchers.IO) { file.writeBytes(wav) }
                return file
            } catch (e: ApiException) {
                Log.w("LORVoice", "Natural voice unavailable, using device voice: ${e.kind}")
            }
        }
        return if (synthesizeOnDevice(text, file)) file else null
    }

    private suspend fun synthesizeOnDevice(text: String, file: File): Boolean {
        if (withTimeoutOrNull(5_000) { deviceReady.await() } != true) return false
        // As melhores vozes usam internet e às vezes falham; aí vale a que está no aparelho.
        return speakToFile(text, file, allowOnline = true) ||
            speakToFile(text, file, allowOnline = false)
    }

    private suspend fun speakToFile(text: String, file: File, allowOnline: Boolean): Boolean {
        val locale = prefs.resolvedTtsLocale()
        deviceVoice.language = locale
        bestVoice(locale, allowOnline)?.let { deviceVoice.voice = it }
        // O tom original da voz soa mais natural; mudar o tom deixava o som metálico.
        deviceVoice.setPitch(1.0f)
        val id = UUID.randomUUID().toString()
        val done = CompletableDeferred<Boolean>()
        pending[id] = done
        val spoken = text.take(TextToSpeech.getMaxSpeechInputLength() - 1)
        if (deviceVoice.synthesizeToFile(spoken, Bundle(), file, id) != TextToSpeech.SUCCESS) {
            pending.remove(id)
            return false
        }
        val ok = withTimeoutOrNull(10_000 + spoken.length * 50L) { done.await() } == true
        pending.remove(id)
        return ok && file.length() > 44
    }

    private fun bestVoice(locale: Locale, allowOnline: Boolean): Voice? =
        runCatching { deviceVoice.voices }.getOrNull()
            ?.filter {
                it.locale.language.equals(locale.language, ignoreCase = true) &&
                    (allowOnline || !it.isNetworkConnectionRequired) &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features
            }
            ?.maxWithOrNull(
                compareBy<Voice> { it.locale.country.equals(locale.country, ignoreCase = true) }
                    .thenBy { it.quality }
            )

    fun release() {
        runCatching { deviceVoice.shutdown() }
        dir.deleteRecursively()
    }
}

/** Fila de falas: prepara a próxima enquanto toca a atual. Nenhuma fala é descartada. */
class VoiceQueue(
    private val scope: CoroutineScope,
    private val synthesize: suspend (String) -> File?,
    private val prefs: PrefsManager,
    private val onSpeaking: (Boolean) -> Unit = {},
    private val onFailed: () -> Unit = {}
) {
    /** [round] muda a cada [stop]; o que era de uma rodada anterior não toca mais. */
    private class Line(val round: Int, val text: String)
    private class Clip(val round: Int, val file: File)

    private val lines = Channel<Line>(Channel.UNLIMITED)
    private val clips = Channel<Clip>(1)

    @Volatile
    private var round = 0

    @Volatile
    private var player: MediaPlayer? = null

    val isSpeaking: Boolean get() = player != null

    init {
        scope.launch(Dispatchers.Main) { prepareClips() }
        scope.launch(Dispatchers.Main) {
            for (clip in clips) {
                if (clip.round == round) {
                    onSpeaking(true)
                    play(clip.file)
                    onSpeaking(false)
                }
                clip.file.delete()
            }
        }
    }

    private suspend fun prepareClips() {
        var next: Line? = null
        while (true) {
            val line = next ?: lines.receive()
            next = null
            if (line.round != round) continue
            // Frases que se acumularam viram uma fala só: atrasa menos e gasta menos cota.
            val text = StringBuilder(line.text)
            while (true) {
                val more = lines.tryReceive().getOrNull() ?: break
                if (more.round != line.round || text.length + more.text.length > MAX_PIECE) {
                    next = more
                    break
                }
                text.append(' ').append(more.text)
            }
            val file = try {
                synthesize(text.toString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("LORVoice", "Synthesis failed", e)
                null
            }
            when {
                file == null -> if (line.round == round) onFailed()
                else -> clips.send(Clip(line.round, file))
            }
        }
    }

    fun say(text: String) {
        for (piece in TranslationEngine.splitText(text.trim(), MAX_PIECE)) {
            lines.trySend(Line(round, piece))
        }
    }

    fun stop() {
        round++
        runCatching { player?.stop() }
        finishCurrent?.invoke()
    }

    private var finishCurrent: (() -> Unit)? = null

    private suspend fun play(file: File) = suspendCancellableCoroutine { cont ->
        val mp = MediaPlayer()
        fun finish() {
            if (player === mp) player = null
            finishCurrent = null
            mp.release()
            if (cont.isActive) cont.resume(Unit)
        }
        try {
            mp.setAudioAttributes(VOICE_ATTRIBUTES)
            mp.setDataSource(file.path)
            mp.setOnCompletionListener { finish() }
            mp.setOnErrorListener { _, _, _ -> finish(); true }
            mp.prepare()
            player = mp
            finishCurrent = ::finish
            mp.start()
            // Se o aparelho não aceitar mudar a velocidade, toca na velocidade normal.
            if (prefs.speechRate != 1f) {
                runCatching { mp.playbackParams = mp.playbackParams.setSpeed(prefs.speechRate) }
            }
        } catch (e: Exception) {
            Log.w("LORVoice", "Playback failed", e)
            finish()
        }
        cont.invokeOnCancellation {
            if (player === mp) {
                player = null
                runCatching { mp.release() }
            }
        }
    }

    companion object {
        private const val MAX_PIECE = 600

        val VOICE_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
