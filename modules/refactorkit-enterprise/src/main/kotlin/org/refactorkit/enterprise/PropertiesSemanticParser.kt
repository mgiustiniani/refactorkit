package org.refactorkit.enterprise

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import java.nio.file.Path

/**
 * Exact 0-based UTF-16 line/column indexer for Enterprise JVM & configuration files.
 */
class ConfigLineIndex(val text: String) {
    private val lineStarts: IntArray

    init {
        val starts = ArrayList<Int>(64)
        starts.add(0)
        var i = 0
        while (i < text.length) {
            if (text[i] == '\n') starts.add(i + 1)
            i++
        }
        lineStarts = starts.toIntArray()
    }

    val lineCount: Int
        get() = lineStarts.size

    fun lineStartOffset(line: Int): Int =
        if (line <= 0) 0 else if (line >= lineStarts.size) text.length else lineStarts[line]

    fun lineEndOffset(line: Int): Int {
        if (line < 0) return 0
        if (line + 1 >= lineStarts.size) return text.length
        val next = lineStarts[line + 1]
        return if (next >= 2 && text[next - 2] == '\r') next - 2 else next - 1
    }

    fun positionAt(offset: Int): SourcePosition {
        val clamped = offset.coerceIn(0, text.length)
        var low = 0
        var high = lineStarts.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lineStarts[mid] <= clamped) low = mid + 1 else high = mid - 1
        }
        val idx = high.coerceAtLeast(0)
        return SourcePosition(idx, clamped - lineStarts[idx])
    }

    fun offsetAt(pos: SourcePosition): Int {
        if (pos.line < 0) return 0
        if (pos.line >= lineStarts.size) return text.length
        val start = lineStarts[pos.line]
        val end = lineEndOffset(pos.line)
        return (start + pos.character.coerceAtLeast(0)).coerceAtMost(end)
    }

    fun range(startOffset: Int, endOffset: Int): SourceRange {
        val s = startOffset.coerceIn(0, text.length)
        val e = endOffset.coerceIn(s, text.length)
        return SourceRange(positionAt(s), positionAt(e))
    }

    companion object {
        fun contains(range: SourceRange, pos: SourcePosition): Boolean {
            val afterStart = pos.line > range.start.line ||
                (pos.line == range.start.line && pos.character >= range.start.character)
            val beforeEnd = pos.line < range.end.line ||
                (pos.line == range.end.line && pos.character <= range.end.character)
            return afterStart && beforeEnd
        }
    }
}

data class ConfigPlaceholderRef(
    val key: String,
    val defaultValue: String?,
    val keyRange: SourceRange,
)

data class PropertiesEntry(
    val key: String,
    val canonicalKey: String,
    val keyRange: SourceRange,
    val value: String,
    val valueRange: SourceRange,
    val fullRange: SourceRange,
    val placeholders: List<ConfigPlaceholderRef>,
)

data class PropertiesDocumentAst(
    val path: Path,
    val profile: String,
    val lineIndex: ConfigLineIndex,
    val entries: List<PropertiesEntry>,
    val parseDiagnostics: List<Diagnostic>,
)

object PropertiesSemanticParser {
    private val PLACEHOLDER_REGEX = Regex("""\$\{([A-Za-z0-9_.-]+)(?::([^}]*))?\}""")

    fun inferProfileFromPath(path: Path): String {
        val name = path.fileName?.toString() ?: return "default"
        val stem = name.substringBeforeLast('.')
        val dash = stem.indexOf('-')
        return if (
            dash > 0 &&
            (stem.startsWith("application-", ignoreCase = true) || stem.startsWith("bootstrap-", ignoreCase = true))
        ) {
            stem.substring(dash + 1).ifBlank { "default" }
        } else {
            "default"
        }
    }

    fun canonicalizeConfigKey(rawKey: String): String {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) return trimmed
        return trimmed.split('.').joinToString(".") { segment ->
            val clean = segment.replace('_', '-')
            val sb = StringBuilder(clean.length + 4)
            for (i in clean.indices) {
                val ch = clean[i]
                if (ch.isUpperCase()) {
                    if (i > 0 && clean[i - 1] != '-' && !clean[i - 1].isUpperCase()) {
                        sb.append('-')
                    }
                    sb.append(ch.lowercaseChar())
                } else {
                    sb.append(ch.lowercaseChar())
                }
            }
            sb.toString()
        }
    }

    fun extractPlaceholders(
        text: String,
        regionStartOffset: Int,
        regionEndOffset: Int,
        idx: ConfigLineIndex,
    ): List<ConfigPlaceholderRef> {
        if (regionEndOffset <= regionStartOffset) return emptyList()
        val slice = text.substring(regionStartOffset, regionEndOffset)
        val out = ArrayList<ConfigPlaceholderRef>()
        for (m in PLACEHOLDER_REGEX.findAll(slice)) {
            val keyGroup = m.groups[1] ?: continue
            val defVal = m.groups[2]?.value
            val absStart = regionStartOffset + keyGroup.range.first
            val absEnd = regionStartOffset + keyGroup.range.last + 1
            out.add(ConfigPlaceholderRef(keyGroup.value, defVal, idx.range(absStart, absEnd)))
        }
        return out
    }

    fun parse(path: Path, content: String): PropertiesDocumentAst {
        val idx = ConfigLineIndex(content)
        val diagnostics = ArrayList<Diagnostic>()
        val entries = ArrayList<PropertiesEntry>()
        val seenKeys = HashSet<String>()
        val profile = inferProfileFromPath(path)

        var line = 0
        while (line < idx.lineCount) {
            val lineStart = idx.lineStartOffset(line)
            val lineEnd = idx.lineEndOffset(line)
            var p = lineStart
            while (p < lineEnd && (content[p] == ' ' || content[p] == '\t' || content[p] == '\u000C')) p++
            if (p >= lineEnd || content[p] == '#' || content[p] == '!') {
                line++
                continue
            }

            val entryStartOffset = p
            var endLine = line
            var logicalEndOffset = lineEnd
            while (hasUnescapedTrailingBackslash(content, idx.lineStartOffset(endLine), logicalEndOffset) &&
                endLine + 1 < idx.lineCount
            ) {
                endLine++
                logicalEndOffset = idx.lineEndOffset(endLine)
            }

            validateUnicodeEscapes(path, content, entryStartOffset, logicalEndOffset, idx, diagnostics)

            var keyCursor = entryStartOffset
            var escaped = false
            while (keyCursor < lineEnd) {
                val c = content[keyCursor]
                if (escaped) {
                    escaped = false
                    keyCursor++
                    continue
                }
                if (c == '\\') {
                    escaped = true
                    keyCursor++
                    continue
                }
                if (c == '=' || c == ':' || c == ' ' || c == '\t') break
                keyCursor++
            }

            val rawKey = unescapePropertiesToken(content.substring(entryStartOffset, keyCursor))
            val keyRange = idx.range(entryStartOffset, keyCursor)

            var valCursor = keyCursor
            while (valCursor < lineEnd && (content[valCursor] == ' ' || content[valCursor] == '\t')) valCursor++
            if (valCursor < lineEnd && (content[valCursor] == '=' || content[valCursor] == ':')) {
                valCursor++
                while (valCursor < lineEnd && (content[valCursor] == ' ' || content[valCursor] == '\t')) valCursor++
            }

            val rawValueSlice = content.substring(valCursor, logicalEndOffset)
            val cleanValue = rawValueSlice
                .replace(Regex("""\\\r?\n[ \t]*"""), "")
                .trim()
            val valueRange = idx.range(valCursor, logicalEndOffset)
            val fullRange = idx.range(entryStartOffset, logicalEndOffset)

            if (rawKey.isNotEmpty()) {
                if (!seenKeys.add(rawKey)) {
                    diagnostics.add(
                        Diagnostic(
                            message = "Duplicate property key '$rawKey' in ${path.fileName}",
                            severity = Diagnostic.Severity.ERROR,
                            location = SourceLocation(path, keyRange),
                            code = "properties.duplicate-key",
                        ),
                    )
                }
                entries.add(
                    PropertiesEntry(
                        key = rawKey,
                        canonicalKey = canonicalizeConfigKey(rawKey),
                        keyRange = keyRange,
                        value = cleanValue,
                        valueRange = valueRange,
                        fullRange = fullRange,
                        placeholders = extractPlaceholders(content, valCursor, logicalEndOffset, idx),
                    ),
                )
            }

            line = endLine + 1
        }

        return PropertiesDocumentAst(
            path = path,
            profile = profile,
            lineIndex = idx,
            entries = entries,
            parseDiagnostics = diagnostics,
        )
    }

    fun formatProperties(path: Path, content: String): String? {
        val ast = parse(path, content)
        if (ast.parseDiagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return null
        val eol = if (content.contains("\r\n")) "\r\n" else "\n"
        val idx = ast.lineIndex
        val out = ArrayList<String>()
        var line = 0
        val entryByStartLine = ast.entries.associateBy { it.fullRange.start.line }
        while (line < idx.lineCount) {
            val entry = entryByStartLine[line]
            if (entry != null) {
                out.add("${entry.key}=${entry.value}")
                line = entry.fullRange.end.line + 1
                continue
            }
            val rawLine = content.substring(idx.lineStartOffset(line), idx.lineEndOffset(line)).trimEnd()
            if (rawLine.trimStart().startsWith("#") || rawLine.trimStart().startsWith("!")) {
                out.add(rawLine.trimStart())
            } else if (rawLine.isBlank()) {
                if (out.isNotEmpty() && out.last().isNotEmpty()) out.add("")
            } else {
                out.add(rawLine)
            }
            line++
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.lastIndex)
        return if (out.isEmpty()) "" else out.joinToString(eol) + eol
    }

    fun organizePropertiesKeys(path: Path, content: String): String? {
        val ast = parse(path, content)
        if (ast.parseDiagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return null
        if (ast.entries.size < 2) return null
        val eol = if (content.contains("\r\n")) "\r\n" else "\n"
        val headerComments = content.lines()
            .takeWhile { it.trim().startsWith("#") || it.trim().startsWith("!") }
            .map { it.trim() }
        val sortedEntries = ast.entries
            .sortedBy { it.key }
            .map { "${it.key}=${it.value}" }
        val combined = buildList {
            if (headerComments.isNotEmpty()) {
                addAll(headerComments)
                add("")
            }
            addAll(sortedEntries)
        }
        val rendered = combined.joinToString(eol) + eol
        return if (rendered != content) rendered else null
    }

    private fun hasUnescapedTrailingBackslash(text: String, start: Int, end: Int): Boolean {
        var count = 0
        var p = end - 1
        while (p >= start && text[p] == '\\') {
            count++
            p--
        }
        return count % 2 == 1
    }

    private fun unescapePropertiesToken(raw: String): String =
        raw.replace("\\:", ":").replace("\\=", "=").replace("\\ ", " ")

    private fun validateUnicodeEscapes(
        path: Path,
        text: String,
        start: Int,
        end: Int,
        idx: ConfigLineIndex,
        out: MutableList<Diagnostic>,
    ) {
        var p = start
        while (p + 1 < end) {
            if (text[p] == '\\' && text[p + 1] == 'u') {
                val hexEnd = p + 6
                val valid = hexEnd <= end && (p + 2 until hexEnd).all { i ->
                    val ch = text[i]
                    ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
                }
                if (!valid) {
                    out.add(
                        Diagnostic(
                            message = "Invalid Unicode escape sequence in .properties file (expected \\uXXXX)",
                            severity = Diagnostic.Severity.ERROR,
                            location = SourceLocation(path, idx.range(p, minOf(end, hexEnd))),
                            code = "properties.invalid-unicode-escape",
                        ),
                    )
                }
                p = minOf(end, hexEnd)
                continue
            }
            p++
        }
    }
}
