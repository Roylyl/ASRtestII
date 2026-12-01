package org.hotwordtest

import kotlin.math.roundToInt

/** Token predictions use the source's 16kHz sample axis. Their bounds are approximate. */
internal object FileTokenTimeline {
    data class Piece(val start: Int, val end: Int, val text: String, val timingUsable: Boolean)

    private data class Start(val sample: Int, val textOffset: Int, val padded: Boolean)

    fun split(start: Int, end: Int, text: String, tokens: Array<String>, timestamps: FloatArray): List<Piece>? {
        if (start < 0 || end <= start) return null
        if (text.isEmpty()) return listOf(Piece(start, end, text, false))
        if (tokens.isEmpty() || tokens.size != timestamps.size || timestamps.any { !it.isFinite() || it < 0f }) return null
        for (i in 1 until timestamps.size) if (timestamps[i] < timestamps[i - 1]) return null

        val starts = mutableListOf<Start>()
        var textOffset = 0
        for (i in tokens.indices) {
            val chars = tokens[i].filterNot { it.isWhitespace() || it == '\u2581' }
            if (chars.isEmpty()) continue
            val offset = textOffset
            for (char in chars) {
                while (textOffset < text.length && text[textOffset].isWhitespace()) textOffset++
                if (textOffset == text.length || !text[textOffset].equals(char, ignoreCase = true)) {
                    return listOf(Piece(start, end, text, false))
                }
                textOffset++
            }
            val relative = timestamps[i].toDouble() * 16000
            val padded = relative.roundToInt() >= end - start
            val sample = start + relative.roundToInt().coerceAtMost(end - start - 1)
            if (starts.lastOrNull()?.sample == sample) {
                if (padded) starts[starts.lastIndex] = starts.last().copy(padded = true)
            } else {
                starts += Start(sample, offset, padded)
            }
        }
        if (starts.isEmpty() || text.substring(textOffset).any { !it.isWhitespace() }) {
            return listOf(Piece(start, end, text, false))
        }
        return starts.mapIndexed { index, current ->
            val next = starts.getOrNull(index + 1)
            Piece(if (index == 0) start else current.sample, next?.sample ?: end,
                text.substring(current.textOffset, next?.textOffset ?: text.length), !current.padded)
        }
    }
}
