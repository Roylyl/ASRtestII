package org.hotwordtest

/** Places boundaries on the primary transcript only when the split decoding preserves its content. */
internal object LiveTextAlignment {
    sealed interface Result {
        data class Aligned(val texts: List<String>) : Result
        enum class Fallback(val status: String) : Result {
            EMPTY("speaker_turn_empty_asr"),
            CONTENT_MISMATCH("speaker_turn_text_mismatch")
        }
    }

    private fun isPresentation(character: Char): Boolean =
        character.isWhitespace() || character in "，。！？；：、,.!?;:"

    fun preserve(primary: String, split: List<String>): Result {
        val content = split.map { it.filterNot(::isPresentation) }
        val last = content.indexOfLast { it.isNotEmpty() }
        if (last < 0) return Result.Fallback.EMPTY
        if (content.joinToString("") != primary.filterNot(::isPresentation)) {
            return Result.Fallback.CONTENT_MISMATCH
        }

        val primaryIndices = primary.indices.filterNot { isPresentation(primary[it]) }
        var sourceStart = 0
        var consumed = 0
        val texts = content.mapIndexed { index, text ->
            if (text.isEmpty()) "" else {
                consumed += text.length
                val sourceEnd = if (index == last) primary.length else primaryIndices[consumed]
                primary.substring(sourceStart, sourceEnd).also { sourceStart = sourceEnd }
            }
        }
        return Result.Aligned(texts)
    }
}
