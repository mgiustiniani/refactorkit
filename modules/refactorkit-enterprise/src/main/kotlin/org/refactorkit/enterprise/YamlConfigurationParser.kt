package org.refactorkit.enterprise

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceRange
import java.nio.file.Path

data class YamlConfigEntry(
    val documentIndex: Int,
    val profile: String,
    val dottedKey: String,
    val canonicalKey: String,
    val leafKey: String,
    val leafKeyRange: SourceRange,
    val scalarValue: String?,
    val valueRange: SourceRange?,
    val fullLineRange: SourceRange,
    val indent: Int,
    val isContainer: Boolean,
    val placeholders: List<ConfigPlaceholderRef>,
)

data class YamlDocumentAst(
    val path: Path,
    val lineIndex: ConfigLineIndex,
    val entries: List<YamlConfigEntry>,
    val parseDiagnostics: List<Diagnostic>,
)

object YamlConfigurationParser {
    private val ANCHOR_DEF_REGEX = Regex("""(?:^|\s)&([A-Za-z0-9_-]+)""")
    private val ALIAS_REF_REGEX = Regex("""(?:^|\s)\*([A-Za-z0-9_-]+)""")

    fun parse(path: Path, content: String): YamlDocumentAst {
        val idx = ConfigLineIndex(content)
        val diagnostics = ArrayList<Diagnostic>()
        val rawEntries = ArrayList<YamlConfigEntry>()
        val fileDefaultProfile = PropertiesSemanticParser.inferProfileFromPath(path)

        data class StackFrame(val indent: Int, val keySegment: String)

        var docIndex = 0
        val stack = ArrayList<StackFrame>()
        var seenSiblingKeysByParent = HashMap<String, MutableSet<String>>()
        var declaredAnchors = HashSet<String>()
        val docProfiles = HashMap<Int, String>()
        var inBlockScalarIndent: Int? = null

        for (lineNo in 0 until idx.lineCount) {
            val lineStart = idx.lineStartOffset(lineNo)
            val lineEnd = idx.lineEndOffset(lineNo)
            val rawLine = content.substring(lineStart, lineEnd)

            var indent = 0
            var hasTabIndent = false
            while (indent < rawLine.length && (rawLine[indent] == ' ' || rawLine[indent] == '\t')) {
                if (rawLine[indent] == '\t') hasTabIndent = true
                indent++
            }

            val trimmed = rawLine.substring(indent).trimEnd()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            if (hasTabIndent) {
                diagnostics.add(
                    Diagnostic(
                        message = "YAML does not permit tab characters for indentation; use spaces",
                        severity = Diagnostic.Severity.ERROR,
                        location = SourceLocation(path, idx.range(lineStart, lineStart + indent)),
                        code = "yaml.tab-indentation",
                    ),
                )
            }

            if (inBlockScalarIndent != null) {
                if (indent > inBlockScalarIndent) continue
                inBlockScalarIndent = null
            }

            if (indent == 0 && (trimmed == "---" || trimmed.startsWith("--- "))) {
                docIndex++
                stack.clear()
                seenSiblingKeysByParent = HashMap()
                declaredAnchors = HashSet()
                continue
            }
            if (indent == 0 && (trimmed == "..." || trimmed.startsWith("... "))) {
                stack.clear()
                continue
            }

            val uncommented = stripInlineYamlComment(rawLine.substring(indent))
            for (m in ANCHOR_DEF_REGEX.findAll(uncommented)) {
                m.groups[1]?.value?.let { declaredAnchors.add(it) }
            }
            for (m in ALIAS_REF_REGEX.findAll(uncommented)) {
                val alias = m.groups[1] ?: continue
                if (alias.value !in declaredAnchors) {
                    val absStart = lineStart + indent + alias.range.first - 1
                    val absEnd = lineStart + indent + alias.range.last + 1
                    diagnostics.add(
                        Diagnostic(
                            message = "Unresolved YAML alias '*${alias.value}' (no preceding '&${alias.value}' anchor in document)",
                            severity = Diagnostic.Severity.ERROR,
                            location = SourceLocation(path, idx.range(absStart.coerceAtLeast(lineStart), absEnd)),
                            code = "yaml.unresolved-alias",
                        ),
                    )
                }
            }

            // List item `- value` or `- key: value`
            var keyScanOffsetInTrimmed = 0
            var effectiveIndent = indent
            if (uncommented.startsWith("- ") || uncommented == "-") {
                val afterDash = uncommented.drop(1).indexOfFirst { !it.isWhitespace() }
                if (afterDash < 0) continue
                keyScanOffsetInTrimmed = 1 + afterDash
                effectiveIndent = indent + keyScanOffsetInTrimmed
            }

            val candidateSlice = uncommented.substring(keyScanOffsetInTrimmed)
            val colonIdx = findMappingColon(candidateSlice)
            if (colonIdx <= 0) continue

            val rawKeyToken = candidateSlice.substring(0, colonIdx).trim()
            val unquotedKey = unquoteYamlScalar(rawKeyToken)
            if (unquotedKey.isEmpty()) continue

            while (stack.isNotEmpty() && stack.last().indent >= effectiveIndent) {
                stack.removeAt(stack.lastIndex)
            }

            val parentPath = stack.joinToString(".") { it.keySegment }
            val dottedKey = if (parentPath.isEmpty()) unquotedKey else "$parentPath.$unquotedKey"

            val siblingSet = seenSiblingKeysByParent.getOrPut("${docIndex}:$parentPath:${effectiveIndent}") { HashSet() }
            val keyAbsStart = lineStart + effectiveIndent
            val keyAbsEnd = keyAbsStart + rawKeyToken.length
            val leafKeyRange = idx.range(keyAbsStart, keyAbsEnd)

            if (keyScanOffsetInTrimmed == 0 && !siblingSet.add(unquotedKey)) {
                diagnostics.add(
                    Diagnostic(
                        message = "Duplicate YAML key '$unquotedKey' under '${parentPath.ifEmpty { "<root>" }}'",
                        severity = Diagnostic.Severity.ERROR,
                        location = SourceLocation(path, leafKeyRange),
                        code = "yaml.duplicate-key",
                    ),
                )
            }

            val afterColon = candidateSlice.substring(colonIdx + 1)
            val valLeadWs = afterColon.indexOfFirst { !it.isWhitespace() }
            val rawValTrimmed = if (valLeadWs >= 0) afterColon.substring(valLeadWs).trimEnd() else ""

            if (rawValTrimmed == "|" || rawValTrimmed == ">" || rawValTrimmed == "|-" || rawValTrimmed == ">-") {
                inBlockScalarIndent = effectiveIndent
            }

            val isContainer = rawValTrimmed.isEmpty()
            val scalarValue = if (isContainer) null else unquoteYamlScalar(rawValTrimmed)
            val valAbsStart = if (valLeadWs >= 0) keyAbsStart + colonIdx + 1 + valLeadWs else keyAbsEnd
            val valAbsEnd = if (valLeadWs >= 0) valAbsStart + rawValTrimmed.length else keyAbsEnd
            val valueRange = if (isContainer) null else idx.range(valAbsStart, valAbsEnd)

            val canonical = PropertiesSemanticParser.canonicalizeConfigKey(dottedKey)
            if (
                scalarValue != null &&
                (canonical == "spring.config.activate.on-profile" || canonical == "spring.profiles")
            ) {
                docProfiles[docIndex] = scalarValue
            }

            rawEntries.add(
                YamlConfigEntry(
                    documentIndex = docIndex,
                    profile = fileDefaultProfile,
                    dottedKey = dottedKey,
                    canonicalKey = canonical,
                    leafKey = unquotedKey,
                    leafKeyRange = leafKeyRange,
                    scalarValue = scalarValue,
                    valueRange = valueRange,
                    fullLineRange = idx.range(lineStart, lineEnd),
                    indent = effectiveIndent,
                    isContainer = isContainer,
                    placeholders = if (!isContainer) {
                        PropertiesSemanticParser.extractPlaceholders(content, valAbsStart, valAbsEnd, idx)
                    } else {
                        emptyList()
                    },
                ),
            )

            if (isContainer) {
                stack.add(StackFrame(effectiveIndent, unquotedKey))
            }
        }

        val entries = rawEntries.map { entry ->
            val resolvedProfile = docProfiles[entry.documentIndex] ?: entry.profile
            if (resolvedProfile == entry.profile) entry else entry.copy(profile = resolvedProfile)
        }

        return YamlDocumentAst(
            path = path,
            lineIndex = idx,
            entries = entries,
            parseDiagnostics = diagnostics,
        )
    }

    fun formatYaml(path: Path, content: String): String? {
        val ast = parse(path, content)
        if (ast.parseDiagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return null
        val eol = if (content.contains("\r\n")) "\r\n" else "\n"
        val lines = content.split(Regex("""\r?\n""")).map { it.trimEnd() }.toMutableList()
        while (lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }
        return if (lines.isEmpty()) "" else lines.joinToString(eol) + eol
    }

    private fun stripInlineYamlComment(text: String): String {
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && inDouble) {
                i += 2
                continue
            }
            if (c == '\'' && !inDouble) inSingle = !inSingle
            else if (c == '"' && !inSingle) inDouble = !inDouble
            else if (c == '#' && !inSingle && !inDouble && (i == 0 || text[i - 1].isWhitespace())) {
                return text.substring(0, i).trimEnd()
            }
            i++
        }
        return text.trimEnd()
    }

    private fun findMappingColon(text: String): Int {
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && inDouble) {
                i += 2
                continue
            }
            if (c == '\'' && !inDouble) inSingle = !inSingle
            else if (c == '"' && !inSingle) inDouble = !inDouble
            else if (c == ':' && !inSingle && !inDouble && (i + 1 >= text.length || text[i + 1].isWhitespace())) {
                return i
            }
            i++
        }
        return -1
    }

    private fun unquoteYamlScalar(raw: String): String {
        val t = raw.trim()
        if (t.length >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
            return t.substring(1, t.length - 1)
        }
        return t
    }
}
