package com.lortradutor.app

import java.io.ByteArrayOutputStream

/**
 * Recorta o áudio ao vivo em frases: começa quando há som e termina em uma pausa.
 * Assim nenhuma palavra é cortada no meio, como acontecia com blocos de tempo fixo.
 */
class SpeechSegmenter(
    private val minLevel: Double = 40.0,
    private val pauseMs: Int = 600,
    private val minSpeechMs: Int = 300,
    private val maxMs: Int = 9000
) {
    private val frameBytes = FRAME_MS * PcmAudio.BYTES_PER_MS
    private val frame = ByteArray(frameBytes)
    private var frameFill = 0

    private val phrase = ByteArrayOutputStream()
    private var previousFrame = ByteArray(0)
    private var speechMs = 0
    private var silenceMs = 0
    private var noise = 0.0

    val hearingSpeech: Boolean get() = speechMs > 0

    /** Recebe áudio e devolve as frases que terminaram. */
    fun feed(data: ByteArray, length: Int): List<ByteArray> {
        val done = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < length) {
            val n = minOf(length - offset, frameBytes - frameFill)
            System.arraycopy(data, offset, frame, frameFill, n)
            frameFill += n
            offset += n
            if (frameFill == frameBytes) {
                frameFill = 0
                onFrame(frame.copyOf())?.let { done += it }
            }
        }
        return done
    }

    /** Entrega a frase em andamento, para quando o som para de chegar sem uma pausa no fim. */
    fun flush(): ByteArray? {
        val result = if (speechMs >= minSpeechMs) phrase.toByteArray() else null
        reset()
        return result
    }

    fun reset() {
        phrase.reset()
        previousFrame = ByteArray(0)
        frameFill = 0
        speechMs = 0
        silenceMs = 0
    }

    private fun onFrame(f: ByteArray): ByteArray? {
        val level = PcmAudio.averageLevel(f)
        val loud = level > maxOf(minLevel, noise * NOISE_MARGIN)
        // O ruído de fundo cai rápido e sobe devagar, para a fala contínua não virar "ruído".
        noise = if (level < noise) noise * 0.8 + level * 0.2 else noise + minOf(level - noise, 1.0) * 0.5

        if (phrase.size() == 0) {
            if (!loud) {
                previousFrame = f
                return null
            }
            phrase.write(previousFrame)
        }
        phrase.write(f)
        if (loud) {
            speechMs += FRAME_MS
            silenceMs = 0
        } else {
            silenceMs += FRAME_MS
        }

        val tooLong = phrase.size() >= maxMs * PcmAudio.BYTES_PER_MS
        if (silenceMs < pauseMs && !tooLong) return null
        val result = if (speechMs >= minSpeechMs) phrase.toByteArray() else null
        phrase.reset()
        previousFrame = f
        speechMs = 0
        silenceMs = 0
        return result
    }

    private companion object {
        const val FRAME_MS = 100
        const val NOISE_MARGIN = 2.0
    }
}
