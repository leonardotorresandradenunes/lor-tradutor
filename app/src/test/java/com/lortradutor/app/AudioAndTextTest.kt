package com.lortradutor.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class AudioAndTextTest {

    private fun tone(ms: Int, level: Int) =
        ByteBuffer.allocate(ms * PcmAudio.BYTES_PER_MS).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(ms * 16) { putShort((level * sin(2 * PI * 300 * it / 16000)).toInt().toShort()) }
        }.array()

    private fun feedAll(s: SpeechSegmenter, pcm: ByteArray) = pcm.toList().chunked(1000)
        .flatMap { s.feed(it.toByteArray(), it.size) }.map { it.size / PcmAudio.BYTES_PER_MS }

    @Test
    fun `one phrase per pause, never cut in the middle`() {
        val audio = tone(1000, 0) + tone(4500, 3000) + tone(900, 0) + tone(2000, 3000) + tone(900, 0)
        val phrases = feedAll(SpeechSegmenter(), audio)
        assertEquals(2, phrases.size)
        assertTrue(phrases[0] in 4500..5300)
        assertTrue(phrases[1] in 2000..2800)
    }

    @Test
    fun `silence and clicks are not sent`() {
        assertEquals(emptyList<Int>(), feedAll(SpeechSegmenter(), tone(3000, 0) + tone(100, 5000) + tone(2000, 0)))
    }

    @Test
    fun `quiet speech is heard and long speech is delivered in parts`() {
        assertEquals(1, feedAll(SpeechSegmenter(), tone(500, 0) + tone(1500, 120) + tone(900, 0)).size)
        val long = feedAll(SpeechSegmenter(), tone(30_000, 3000) + tone(900, 0))
        assertTrue("lost audio: $long", long.sum() >= 30_000)
        assertTrue(long.all { it <= 9100 })
    }

    @Test
    fun `phrase is delivered when the sound stops arriving`() {
        val segmenter = SpeechSegmenter()
        assertEquals(emptyList<Int>(), feedAll(segmenter, tone(2000, 3000)))
        assertTrue(segmenter.flush()!!.size >= 2000 * PcmAudio.BYTES_PER_MS)
        assertEquals(null, segmenter.flush())
    }

    @Test
    fun `only stays silent when nothing was translated`() {
        assertTrue(Translation("Tudo bem?", "pt").isUnchangedFrom("tudo bem", "pt-BR"))
        assertTrue(!Translation("Tudo bem", "pt").isUnchangedFrom("All good", "pt"))
        assertTrue(!Translation("OK", "en").isUnchangedFrom("OK", "pt"))
    }

    @Test
    fun `long file is split at the quiet point without losing audio`() {
        val pcm = tone(115_000, 3000) + tone(500, 0) + tone(60_000, 3000)
        val ranges = PcmAudio.split(pcm)
        assertEquals(2, ranges.size)
        assertTrue(ranges[0].last / PcmAudio.BYTES_PER_MS in 115_000..115_500)
        assertEquals(ranges[0].last + 1, ranges[1].first)
        assertEquals(pcm.size - 1, ranges[1].last)
    }

    @Test
    fun `resampling in blocks keeps the duration`() {
        val converter = MonoResampler(44100, 2)
        var bytes = 0
        repeat(100) { bytes += converter.convert(ByteBuffer.allocate(441 * 4)).size }
        assertTrue("$bytes", bytes in 31_990..32_010)
    }

    @Test
    fun `reads google translate answer`() {
        val t = TranslationEngine.parseTranslation("""[[["Bom dia. ","Good morning. ",null],["Tudo bem?","OK?",null]],null,"en"]""")
        assertEquals(Translation("Bom dia. Tudo bem?", "en"), t)
    }

    @Test
    fun `long text is split at sentences and keeps everything`() {
        val text = List(200) { "Frase número $it." }.joinToString(" ")
        val parts = TranslationEngine.splitText(text, 300)
        assertTrue(parts.all { it.length <= 300 && it.endsWith(".") })
        assertEquals(text, parts.joinToString(" "))
    }

    @Test
    fun `words join by language`() {
        assertEquals("Hello, world", Transcript.join(listOf("Hello", ",", "world")))
        assertEquals("你好世界", Transcript.join(listOf("你好", "世界")))
        assertEquals("costs $5", Transcript.join(listOf("costs", "$5")))
    }

    @Test
    fun `subtitles become voice cues`() {
        fun sub(a: Long, b: Long, t: String) = Subtitle(a, b, "", t)
        val cues = voiceCues(listOf(sub(0, 2000, "a"), sub(2100, 4000, "b"), sub(9000, 10_000, "c")))
        assertEquals(listOf(VoiceCue(0, 9000, "a b"), VoiceCue(9000, 4000, "c")), cues)
    }
}
