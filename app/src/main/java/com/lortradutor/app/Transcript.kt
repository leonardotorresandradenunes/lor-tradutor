package com.lortradutor.app

data class TimedWord(val text: String, val startMs: Long, val endMs: Long)

data class Segment(val startMs: Long, val endMs: Long, val text: String)

data class Transcript(val text: String, val segments: List<Segment>) {

    fun shifted(offsetMs: Long): Transcript =
        copy(segments = segments.map {
            it.copy(startMs = it.startMs + offsetMs, endMs = it.endMs + offsetMs)
        })

    companion object {
        private const val MAX_SEGMENT_MS = 6000L
        private const val MAX_CHARS = 84
        private const val PAUSE_MS = 700L
        private const val SENTENCE_END = ".?!…。？！"

        /** Agrupa palavras em legendas curtas, quebrando em fim de frase ou pausa. */
        fun segmentsFrom(words: List<TimedWord>): List<Segment> {
            val result = mutableListOf<Segment>()
            val current = mutableListOf<TimedWord>()
            fun flush() {
                val text = join(current.map { it.text })
                if (text.isNotEmpty()) {
                    result += Segment(current.first().startMs, current.last().endMs, text)
                }
                current.clear()
            }
            for (word in words) {
                if (word.text.isBlank()) continue
                val last = current.lastOrNull()
                if (last != null && (
                        word.startMs - last.endMs > PAUSE_MS ||
                            word.endMs - current.first().startMs > MAX_SEGMENT_MS ||
                            current.sumOf { it.text.length + 1 } + word.text.length > MAX_CHARS
                        )
                ) {
                    flush()
                }
                current += word
                if (word.text.trim().last() in SENTENCE_END) flush()
            }
            flush()
            return result
        }

        /** Junta palavras com espaço, menos em idiomas que não usam espaço. */
        fun join(words: List<String>): String {
            val sb = StringBuilder()
            for (word in words.map { it.trim() }) {
                if (word.isEmpty()) continue
                val glued = sb.isEmpty() || isUnspaced(word.first()) || !word.first().isLetterOrDigit() &&
                    word.length == 1 && word.first() in ".,?!…:;。、？！"
                if (!glued) sb.append(' ')
                sb.append(word)
            }
            return sb.toString()
        }

        private fun isUnspaced(c: Char): Boolean = when (Character.UnicodeScript.of(c.code)) {
            Character.UnicodeScript.HAN,
            Character.UnicodeScript.HIRAGANA,
            Character.UnicodeScript.KATAKANA,
            Character.UnicodeScript.THAI -> true
            else -> false
        }
    }
}
