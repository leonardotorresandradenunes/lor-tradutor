package com.lortradutor.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ExtractedAudio(val pcm: ByteArray, val wasCut: Boolean)

object MediaFileAudioExtractor {

    const val MAX_MINUTES = 20
    private const val TIMEOUT_US = 10_000L

    /** Decodifica a primeira faixa de áudio para PCM 16 kHz mono, convertendo aos poucos. */
    fun extractPcm16kMono(context: Context, uri: Uri): ExtractedAudio {
        val maxUs = MAX_MINUTES * 60_000_000L
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("NO_AUDIO_TRACK")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)

            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            var converter = MonoResampler(
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            )
            val out = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var wasCut = false

            while (true) {
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val size = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
                        val time = extractor.sampleTime
                        if (size < 0 || time > maxUs) {
                            wasCut = size >= 0
                            decoder.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(index, 0, size, time, 0)
                            extractor.advance()
                        }
                    }
                }

                val index = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = decoder.outputFormat
                    converter = MonoResampler(
                        f.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                        f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    )
                } else if (index >= 0) {
                    val buffer = decoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        out.write(converter.convert(buffer))
                    }
                    decoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            return ExtractedAudio(out.toByteArray(), wasCut)
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            extractor.release()
        }
    }
}

/** Mistura os canais e converte para 16 kHz bloco a bloco, sem guardar o áudio original. */
class MonoResampler(sourceRate: Int, private val channels: Int) {

    private val step = sourceRate.toDouble() / PcmAudio.SAMPLE_RATE
    private var position = 0.0
    private var last = 0.0

    fun convert(input: ByteBuffer): ByteArray {
        val samples = input.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val frames = samples.remaining() / channels
        // mono[0] é a última amostra do bloco anterior, para a emenda não estalar.
        val mono = DoubleArray(frames + 1)
        mono[0] = last
        for (i in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) sum += samples.get(i * channels + c)
            mono[i + 1] = sum.toDouble() / channels
        }
        val out = ByteBuffer.allocate(((frames / step).toInt() + 2) * 2).order(ByteOrder.LITTLE_ENDIAN)
        while (position < frames) {
            val i = position.toInt()
            val value = mono[i] + (mono[i + 1] - mono[i]) * (position - i)
            out.putShort(value.toInt().coerceIn(-32768, 32767).toShort())
            position += step
        }
        position -= frames
        last = mono[frames]
        return out.array().copyOf(out.position())
    }
}
