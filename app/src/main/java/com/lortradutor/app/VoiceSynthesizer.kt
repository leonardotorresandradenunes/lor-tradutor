package com.lortradutor.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import java.util.concurrent.atomic.AtomicInteger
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
        val locale = prefs.resolvedTtsLocale()
        deviceVoice.language = locale
        bestVoice(locale)?.let { deviceVoice.voice = it }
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
        val ok = withTimeoutOrNull(30_000) { done.await() } == true
        pending.remove(id)
        return ok && file.length() > 44
    }

    private fun bestVoice(locale: Locale): Voice? =
        runCatching { deviceVoice.voices }.getOrNull()
            ?.filter {
                it.locale.language.equals(locale.language, ignoreCase = true) &&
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

/** Fila de falas: prepara a próxima enquanto toca a atual. */
class VoiceQueue(
    private val scope: CoroutineScope,
    private val synthesizer: VoiceSynthesizer,
    private val prefs: PrefsManager,
    private val onSpeaking: (Boolean) -> Unit = {}
) {
    private val queue = Channel<Deferred<File?>>(Channel.UNLIMITED)
    private val waiting = AtomicInteger(0)

    @Volatile
    private var player: MediaPlayer? = null

    val isSpeaking: Boolean get() = player != null

    init {
        scope.launch(Dispatchers.Main) {
            for (item in queue) {
                val file = runCatching { item.await() }.getOrNull()
                if (file != null) {
                    onSpeaking(true)
                    play(file)
                    onSpeaking(false)
                    file.delete()
                }
                waiting.decrementAndGet()
            }
        }
    }

    /** Em tradução ao vivo, pula falas quando já há muitas na fila, para não ficar atrasado. */
    fun say(text: String, live: Boolean = false) {
        if (text.isBlank() || (live && waiting.get() >= MAX_LIVE_WAITING)) return
        val pieces = if (live) listOf(text) else TranslationEngine.splitText(text, MAX_PIECE)
        for (piece in pieces) {
            waiting.incrementAndGet()
            queue.trySend(scope.async { synthesizer.synthesize(piece) })
        }
    }

    fun stop() {
        while (true) {
            val item = queue.tryReceive().getOrNull() ?: break
            item.cancel()
            waiting.decrementAndGet()
        }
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
            mp.playbackParams = mp.playbackParams.setSpeed(prefs.speechRate)
            player = mp
            finishCurrent = ::finish
            mp.start()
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
        private const val MAX_LIVE_WAITING = 3
        private const val MAX_PIECE = 600

        val VOICE_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
