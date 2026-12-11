package org.refactorkit.kotlin

import org.refactorkit.core.SourcePosition

internal class KotlinInferredTypeHintsReader(private val text: String, private val lines: IntRange) {
    private val lineStarts = buildList {
        add(0)
        text.forEachIndexed { index, character -> if (character == '\n') add(index + 1) }
    }

    fun read(start: Int, end: Int, name: String, type: String): KotlinInferredTypeHint? {
        if (start !in 0 until end || end > text.length || name.length !in 1..128 || name.any(Char::isISOControl) ||
            end - start != name.length || !text.regionMatches(start, name, 0, name.length) ||
            type.length !in 1..256 || type.isBlank() || type.any(Char::isISOControl)
        ) return null
        val index = lineStarts.binarySearch(end)
        val line = if (index >= 0) index else -index - 2
        if (line !in lines) return null
        return KotlinInferredTypeHint(SourcePosition(line, end - lineStarts[line]), type)
    }
}
