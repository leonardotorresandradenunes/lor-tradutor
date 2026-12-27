package com.lortradutor.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Utilidades para PCM 16 bits, mono, little-endian. */
object PcmAudio {

    const val SAMPLE_RATE = 16000
    const val BYTES_PER_MS = SAMPLE_RATE * 2 / 1000

    fun toWav(pcm: ByteArray, sampleRate: Int = SAMPLE_RATE): ByteArray =
        ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + pcm.size)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcm.size)
            put(pcm)
        }.array()

    fun averageLevel(pcm: ByteArray, from: Int = 0, to: Int = pcm.size): Double {
        val count = (to - from) / 2
        if (count <= 0) return 0.0
        var sum = 0L
        for (i in 0 until count) sum += abs(sampleAt(pcm, from + i * 2))
        return sum.toDouble() / count
    }

    fun peak(pcm: ByteArray, length: Int): Int {
        var peak = 0
        for (i in 0 until length / 2) peak = maxOf(peak, abs(sampleAt(pcm, i * 2)))
        return peak
    }

    /** Divide um áudio longo em partes, cortando no ponto mais silencioso perto do limite. */
    fun split(pcm: ByteArray, maxMs: Int = 120_000, searchMs: Int = 10_000): List<IntRange> {
        val frame = 20 * BYTES_PER_MS
        val ranges = mutableListOf<IntRange>()
        var start = 0
        while (pcm.size - start > maxMs * BYTES_PER_MS) {
            val limit = start + maxMs * BYTES_PER_MS
            var best = limit
            var bestLevel = Double.MAX_VALUE
            var pos = limit - searchMs * BYTES_PER_MS
            while (pos + frame <= limit) {
                val level = averageLevel(pcm, pos, pos + frame)
                if (level < bestLevel) {
                    bestLevel = level
                    best = pos + frame
                }
                pos += frame
            }
            ranges += start until best
            start = best
        }
        if (start < pcm.size) ranges += start until pcm.size
        return ranges
    }

    private fun sampleAt(pcm: ByteArray, index: Int): Int =
        (pcm[index].toInt() and 0xFF) or (pcm[index + 1].toInt() shl 8)
}
