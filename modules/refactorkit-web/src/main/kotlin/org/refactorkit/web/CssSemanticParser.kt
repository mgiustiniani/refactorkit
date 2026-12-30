package org.refactorkit.web

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceRange
import java.nio.file.Path

enum class CssSelectorTokenKind {
    CLASS,
    ID,
    KEYFRAMES,
}

data class CssSelectorToken(
    val kind: CssSelectorTokenKind,
    val name: String,
    val nameRange: SourceRange,
    val fullTokenRange: SourceRange,
)

data class CssVarReference(
    val name: String,
    val nameRange: SourceRange,
    val hasFallback: Boolean,
)

data class CssAssetReference(
    val rawPath: String,
    val pathRange: SourceRange,
)

data class CssValueIdent(
    val name: String,
    val range: SourceRange,
)

data class CssDeclaration(
    val property: String,
    val propertyLower: String,
    val propertyRange: SourceRange,
    val value: String,
    val valueRange: SourceRange,
    val fullRange: SourceRange,
    val isCustomProperty: Boolean,
    val varReferences: List<CssVarReference>,
    val urlReferences: List<CssAssetReference>,
    val valueIdents: List<CssValueIdent>,
)

enum class CssRuleKind {
    STYLE_RULE,
    AT_RULE,
}

data class CssRuleNode(
    val kind: CssRuleKind,
    val atKeyword: String?,
    val headerText: String,
    val headerRange: SourceRange,
    val fullRange: SourceRange,
    val selectorTokens: List<CssSelectorToken>,
    val importAsset: CssAssetReference?,
    val declarations: List<CssDeclaration>,
    val children: List<CssRuleNode>,
)

data class CssStylesheetAst(
    val path: Path,
    val lineIndex: TextLineIndex,
    val rules: List<CssRuleNode>,
    val allRules: List<CssRuleNode>,
    val allDeclarations: List<CssDeclaration>,
    val parseDiagnostics: List<Diagnostic>,
)

object CssSemanticParser {
    fun parse(
        path: Path,
        content: String,
    ): CssStylesheetAst {
        val idx = TextLineIndex(content)
        return parse(
            path = path,
            fullDocumentText = content,
            regionStartOffset = 0,
            regionEndOffset = content.length,
            lineIndex = idx,
        )
    }

    fun parse(
        path: Path,
        fullDocumentText: String,
        regionStartOffset: Int,
        regionEndOffset: Int,
        lineIndex: TextLineIndex,
    ): CssStylesheetAst {
        val diagnostics = ArrayList<Diagnostic>()
        var cursor = regionStartOffset

        fun skipTrivia() {
            while (cursor < regionEndOffset) {
                val c = fullDocumentText[cursor]
                if (c.isWhitespace()) {
                    cursor++
                    continue
                }
                if (c == '/' && cursor + 1 < regionEndOffset && fullDocumentText[cursor + 1] == '*') {
                    val end = fullDocumentText.indexOf("*/", cursor + 2)
                    if (end < 0 || end + 2 > regionEndOffset) {
                        diagnostics.add(
                            Diagnostic(
                                message = "Unclosed CSS block comment",
                                severity = Diagnostic.Severity.ERROR,
                                location = SourceLocation(path, lineIndex.range(cursor, regionEndOffset)),
                                code = "css.unclosed-comment",
                            ),
                        )
                        cursor = regionEndOffset
                        return
                    }
                    cursor = end + 2
                    continue
                }
                if (c == '/' && cursor + 1 < regionEndOffset && fullDocumentText[cursor + 1] == '/') {
                    val nl = fullDocumentText.indexOf('\n', cursor + 2)
                    cursor = if (nl < 0 || nl > regionEndOffset) regionEndOffset else nl + 1
                    continue
                }
                break
            }
        }

        fun scanBalancedUntil(stopOnSemicolon: Boolean, stopOnOpenBrace: Boolean): Int {
            var p = cursor
            var parenDepth = 0
            var bracketDepth = 0
            while (p < regionEndOffset) {
                val c = fullDocumentText[p]
                if (c == '/' && p + 1 < regionEndOffset && fullDocumentText[p + 1] == '*') {
                    val end = fullDocumentText.indexOf("*/", p + 2)
                    if (end < 0 || end + 2 > regionEndOffset) {
                        diagnostics.add(
                            Diagnostic(
                                message = "Unclosed CSS block comment",
                                severity = Diagnostic.Severity.ERROR,
                                location = SourceLocation(path, lineIndex.range(p, regionEndOffset)),
                                code = "css.unclosed-comment",
                            ),
                        )
                        return regionEndOffset
                    }
                    p = end + 2
                    continue
                }
                if (c == '/' && p + 1 < regionEndOffset && fullDocumentText[p + 1] == '/') {
                    val nl = fullDocumentText.indexOf('\n', p + 2)
                    p = if (nl < 0 || nl > regionEndOffset) regionEndOffset else nl + 1
                    continue
                }
                if (c == '"' || c == '\'') {
                    val quote = c
                    val qStart = p
                    p++
                    var closed = false
                    while (p < regionEndOffset) {
                        val ch = fullDocumentText[p]
                        if (ch == '\\') {
                            p += 2
                            continue
                        }
                        if (ch == quote) {
                            p++
                            closed = true
                            break
                        }
                        if (ch == '\n') break
                        p++
                    }
                    if (!closed) {
                        diagnostics.add(
                            Diagnostic(
                                message = "Unclosed CSS string literal",
                                severity = Diagnostic.Severity.ERROR,
                                location = SourceLocation(path, lineIndex.range(qStart, p.coerceAtMost(regionEndOffset))),
                                code = "css.unclosed-string",
                            ),
                        )
                    }
                    continue
                }
                when (c) {
                    '(' -> parenDepth++
                    ')' -> if (parenDepth > 0) parenDepth--
                    '[' -> bracketDepth++
                    ']' -> if (bracketDepth > 0) bracketDepth--
                    ';' -> if (parenDepth == 0 && bracketDepth == 0 && stopOnSemicolon) return p
                    '{' -> if (parenDepth == 0 && bracketDepth == 0 && stopOnOpenBrace) return p
                    '}' -> if (parenDepth == 0 && bracketDepth == 0) return p
                }
                p++
            }
            return p
        }

        fun looksLikeNestedRuleAt(start: Int, stopOffset: Int): Boolean {
            if (stopOffset >= regionEndOffset || fullDocumentText[stopOffset] != '{') return false
            val head = stripComments(fullDocumentText.substring(start, stopOffset)).trim()
            if (head.startsWith("@")) return true
            return true
        }

        fun parseBlockItems(insideRule: Boolean, isKeyframes: Boolean): Pair<List<CssDeclaration>, List<CssRuleNode>> {
            val declarations = ArrayList<CssDeclaration>()
            val rules = ArrayList<CssRuleNode>()

            while (cursor < regionEndOffset) {
                skipTrivia()
                if (cursor >= regionEndOffset) break
                if (fullDocumentText[cursor] == '}') {
                    if (!insideRule) {
                        diagnostics.add(
                            Diagnostic(
                                message = "Unexpected closing '}' with no matching '{'",
                                severity = Diagnostic.Severity.ERROR,
                                location = SourceLocation(path, lineIndex.range(cursor, cursor + 1)),
                                code = "css.unmatched-brace",
                            ),
                        )
                        cursor++
                        continue
                    }
                    break
                }

                val itemStart = cursor
                val stop = scanBalancedUntil(stopOnSemicolon = true, stopOnOpenBrace = true)
                val term = if (stop < regionEndOffset) fullDocumentText[stop] else '\u0000'

                if (term == '{' && (!insideRule || looksLikeNestedRuleAt(itemStart, stop))) {
                    val rawHeader = fullDocumentText.substring(itemStart, stop)
                    val trimmedPair = trimOffsets(fullDocumentText, itemStart, stop)
                    val headerText = stripComments(rawHeader).trim().replace(Regex("""\s+"""), " ")
                    val headerRange = lineIndex.range(trimmedPair.first, trimmedPair.second)
                    cursor = stop + 1

                    val isAtRule = headerText.startsWith("@")
                    val atKeyword = if (isAtRule) {
                        headerText.drop(1).takeWhile { it.isLetterOrDigit() || it == '-' }.lowercase()
                    } else {
                        null
                    }
                    val childIsKeyframes = atKeyword != null && atKeyword.endsWith("keyframes")

                    if (!isAtRule && headerText.isEmpty()) {
                        diagnostics.add(
                            Diagnostic(
                                message = "Empty CSS selector before '{'",
                                severity = Diagnostic.Severity.ERROR,
                                location = SourceLocation(path, lineIndex.range(stop, (stop + 1).coerceAtMost(regionEndOffset))),
                                code = "css.empty-selector",
                            ),
                        )
                    }

                    val selectorTokens = when {
                        childIsKeyframes -> extractKeyframesNameToken(fullDocumentText, trimmedPair.first, trimmedPair.second, lineIndex)
                        !isAtRule && !isKeyframes -> extractSelectorTokens(fullDocumentText, trimmedPair.first, trimmedPair.second, lineIndex)
                        else -> emptyList()
                    }

                    val (childDecls, childRules) = parseBlockItems(insideRule = true, isKeyframes = childIsKeyframes)
                    val ruleEnd = if (cursor < regionEndOffset && fullDocumentText[cursor] == '}') {
                        cursor += 1
                        cursor
                    } else {
                        diagnostics.add(
                            Diagnostic(
                                message = "Unclosed CSS '{' block for '${headerText.ifEmpty { "rule" }}'",
                                severity = Diagnostic.Severity.ERROR,
                                location = SourceLocation(path, headerRange),
                                code = "css.unmatched-brace",
                            ),
                        )
                        regionEndOffset
                    }

                    rules.add(
                        CssRuleNode(
                            kind = if (isAtRule) CssRuleKind.AT_RULE else CssRuleKind.STYLE_RULE,
                            atKeyword = atKeyword,
                            headerText = headerText,
                            headerRange = headerRange,
                            fullRange = lineIndex.range(trimmedPair.first, ruleEnd),
                            selectorTokens = selectorTokens,
                            importAsset = null,
                            declarations = childDecls,
                            children = childRules,
                        ),
                    )
                    continue
                }

                val stmtEnd = if (term == ';') stop + 1 else stop
                val trimmed = trimOffsets(fullDocumentText, itemStart, stop)
                cursor = if (term == ';') stop + 1 else stop

                if (trimmed.first >= trimmed.second) {
                    continue
                }

                val rawStmt = fullDocumentText.substring(trimmed.first, trimmed.second)
                val cleanStmt = stripComments(rawStmt).trim()
                if (cleanStmt.isEmpty()) continue

                if (cleanStmt.startsWith("@")) {
                    val atKeyword = cleanStmt.drop(1).takeWhile { it.isLetterOrDigit() || it == '-' }.lowercase()
                    val importAsset = if (atKeyword == "import") {
                        extractImportAsset(fullDocumentText, trimmed.first, trimmed.second, lineIndex)
                    } else {
                        null
                    }
                    rules.add(
                        CssRuleNode(
                            kind = CssRuleKind.AT_RULE,
                            atKeyword = atKeyword,
                            headerText = cleanStmt.replace(Regex("""\s+"""), " "),
                            headerRange = lineIndex.range(trimmed.first, trimmed.second),
                            fullRange = lineIndex.range(trimmed.first, stmtEnd.coerceAtLeast(trimmed.second)),
                            selectorTokens = emptyList(),
                            importAsset = importAsset,
                            declarations = emptyList(),
                            children = emptyList(),
                        ),
                    )
                    continue
                }

                if (!insideRule) {
                    diagnostics.add(
                        Diagnostic(
                            message = "Unexpected top-level CSS statement outside a rule block",
                            severity = Diagnostic.Severity.ERROR,
                            location = SourceLocation(path, lineIndex.range(trimmed.first, trimmed.second)),
                            code = "css.unexpected-statement",
                        ),
                    )
                    continue
                }

                val colonOffset = findTopLevelColon(fullDocumentText, trimmed.first, trimmed.second)
                if (colonOffset < 0) {
                    diagnostics.add(
                        Diagnostic(
                            message = "Malformed CSS declaration '${cleanStmt.take(48)}' (missing ':')",
                            severity = Diagnostic.Severity.ERROR,
                            location = SourceLocation(path, lineIndex.range(trimmed.first, trimmed.second)),
                            code = "css.invalid-declaration",
                        ),
                    )
                    continue
                }

                val propBounds = trimOffsets(fullDocumentText, trimmed.first, colonOffset)
                val valBounds = trimOffsets(fullDocumentText, colonOffset + 1, trimmed.second)
                val propName = stripComments(fullDocumentText.substring(propBounds.first, propBounds.second)).trim()
                val valText = fullDocumentText.substring(valBounds.first, valBounds.second).trim()

                if (propName.isEmpty()) {
                    diagnostics.add(
                        Diagnostic(
                            message = "Missing CSS property name before ':'",
                            severity = Diagnostic.Severity.ERROR,
                            location = SourceLocation(path, lineIndex.range(trimmed.first, trimmed.second)),
                            code = "css.invalid-declaration",
                        ),
                    )
                    continue
                }

                val propLower = propName.lowercase()
                declarations.add(
                    CssDeclaration(
                        property = propName,
                        propertyLower = propLower,
                        propertyRange = lineIndex.range(propBounds.first, propBounds.second),
                        value = valText,
                        valueRange = lineIndex.range(valBounds.first, valBounds.second),
                        fullRange = lineIndex.range(trimmed.first, stmtEnd.coerceAtLeast(trimmed.second)),
                        isCustomProperty = propName.startsWith("--") && propName.length > 2,
                        varReferences = extractVarReferences(fullDocumentText, valBounds.first, valBounds.second, lineIndex),
                        urlReferences = extractUrlReferences(fullDocumentText, valBounds.first, valBounds.second, lineIndex),
                        valueIdents = if (propLower == "animation" || propLower == "animation-name") {
                            extractValueIdentifiers(fullDocumentText, valBounds.first, valBounds.second, lineIndex)
                        } else {
                            emptyList()
                        },
                    ),
                )
            }

            return declarations to rules
        }

        val (_, topRules) = parseBlockItems(insideRule = false, isKeyframes = false)
        val allRules = ArrayList<CssRuleNode>()
        val allDecls = ArrayList<CssDeclaration>()
        fun collect(rule: CssRuleNode) {
            allRules.add(rule)
            allDecls.addAll(rule.declarations)
            for (child in rule.children) collect(child)
        }
        for (rule in topRules) collect(rule)

        return CssStylesheetAst(
            path = path,
            lineIndex = lineIndex,
            rules = topRules,
            allRules = allRules,
            allDeclarations = allDecls,
            parseDiagnostics = diagnostics,
        )
    }

    private fun extractKeyframesNameToken(
        text: String,
        start: Int,
        end: Int,
        idx: TextLineIndex,
    ): List<CssSelectorToken> {
        var p = start
        if (p < end && text[p] == '@') {
            p++
            while (p < end && (text[p].isLetterOrDigit() || text[p] == '-')) p++
        }
        while (p < end && text[p].isWhitespace()) p++
        val nameStart = p
        while (p < end && isCssIdentChar(text[p])) p++
        if (p <= nameStart) return emptyList()
        val name = text.substring(nameStart, p)
        val r = idx.range(nameStart, p)
        return listOf(CssSelectorToken(CssSelectorTokenKind.KEYFRAMES, name, r, r))
    }

    private fun extractSelectorTokens(
        text: String,
        start: Int,
        end: Int,
        idx: TextLineIndex,
    ): List<CssSelectorToken> {
        val tokens = ArrayList<CssSelectorToken>()
        var p = start
        var bracketDepth = 0
        while (p < end) {
            val c = text[p]
            if (c == '/' && p + 1 < end && text[p + 1] == '*') {
                val close = text.indexOf("*/", p + 2)
                p = if (close < 0 || close + 2 > end) end else close + 2
                continue
            }
            if (c == '"' || c == '\'') {
                val q = c
                p++
                while (p < end && text[p] != q) {
                    if (text[p] == '\\') p++
                    p++
                }
                if (p < end) p++
                continue
            }
            if (c == '[') {
                bracketDepth++
                p++
                continue
            }
            if (c == ']') {
                if (bracketDepth > 0) bracketDepth--
                p++
                continue
            }
            if (bracketDepth == 0 && (c == '.' || c == '#')) {
                val sigilOffset = p
                val nameStart = p + 1
                if (nameStart < end && isCssIdentStart(text[nameStart])) {
                    var q = nameStart + 1
                    while (q < end && isCssIdentChar(text[q])) q++
                    val name = text.substring(nameStart, q)
                    val kind = if (c == '.') CssSelectorTokenKind.CLASS else CssSelectorTokenKind.ID
                    tokens.add(
                        CssSelectorToken(
                            kind = kind,
                            name = name,
                            nameRange = idx.range(nameStart, q),
                            fullTokenRange = idx.range(sigilOffset, q),
                        ),
                    )
                    p = q
                    continue
                }
            }
            p++
        }
        return tokens
    }

    private fun extractVarReferences(
        text: String,
        start: Int,
        end: Int,
        idx: TextLineIndex,
    ): List<CssVarReference> {
        val out = ArrayList<CssVarReference>()
        var p = start
        while (p + 4 <= end) {
            if (
                (text[p] == 'v' || text[p] == 'V') &&
                (p == start || !isCssIdentChar(text[p - 1])) &&
                text.regionMatches(p, "var(", 0, 4, ignoreCase = true)
            ) {
                var q = p + 4
                while (q < end && text[q].isWhitespace()) q++
                if (q + 2 < end && text[q] == '-' && text[q + 1] == '-' && isCssIdentChar(text[q + 2])) {
                    val nameStart = q
                    q += 2
                    while (q < end && isCssIdentChar(text[q])) q++
                    val name = text.substring(nameStart, q)
                    var r = q
                    while (r < end && text[r].isWhitespace()) r++
                    val hasFallback = r < end && text[r] == ','
                    out.add(CssVarReference(name, idx.range(nameStart, q), hasFallback))
                    p = q
                    continue
                }
            }
            p++
        }
        return out
    }

    private fun extractImportAsset(
        text: String,
        start: Int,
        end: Int,
        idx: TextLineIndex,
    ): CssAssetReference? {
        val urls = extractUrlReferences(text, start, end, idx)
        if (urls.isNotEmpty()) return urls.first()
        var p = start
        while (p < end && text[p] != '"' && text[p] != '\'') p++
        if (p >= end) return null
        val quote = text[p]
        val vStart = p + 1
        var vEnd = vStart
        while (vEnd < end && text[vEnd] != quote) {
            if (text[vEnd] == '\\') vEnd++
            vEnd++
        }
        if (vEnd > end || vEnd <= vStart) return null
        return CssAssetReference(text.substring(vStart, vEnd), idx.range(vStart, vEnd))
    }

    private fun extractUrlReferences(
        text: String,
        start: Int,
        end: Int,
        idx: TextLineIndex,
    ): List<CssAssetReference> {
        val out = ArrayList<CssAssetReference>()
        var p = start
        while (p + 4 <= end) {
            if (
                (text[p] == 'u' || text[p] == 'U') &&
                (p == start || !isCssIdentChar(text[p - 1])) &&
                text.regionMatches(p, "url(", 0, 4, ignoreCase = true)
            ) {
                var q = p + 4
                while (q < end && text[q].isWhitespace()) q++
                if (q < end && (text[q] == '"' || text[q] == '\'')) {
                    val quote = text[q]
                    val vStart = q + 1
                    var vEnd = vStart
                    while (vEnd < end && text[vEnd] != quote) {
                        if (text[vEnd] == '\\') vEnd++
                        vEnd++
                    }
                    if (vEnd > vStart) {
                        out.add(CssAssetReference(text.substring(vStart, vEnd), idx.range(vStart, vEnd)))
                    }
                    p = (vEnd + 1).coerceAtMost(end)
                    continue
                } else {
                    val vStart = q
                    while (q < end && text[q] != ')' && !text[q].isWhitespace()) q++
                    if (q > vStart) {
                        out.add(CssAssetReference(text.substring(vStart, q), idx.range(vStart, q)))
                    }
                    p = q
                    continue
                }
            }
            p++
        }
        return out
    }

    private fun extractValueIdentifiers(
        text: String,
        start: Int,
        end: Int,
        idx: TextLineIndex,
    ): List<CssValueIdent> {
        val reserved = setOf(
            "none", "initial", "inherit", "unset", "revert", "linear", "ease", "ease-in",
            "ease-out", "ease-in-out", "step-start", "step-end", "infinite", "normal",
            "reverse", "alternate", "alternate-reverse", "forwards", "backwards", "both",
            "running", "paused",
        )
        val out = ArrayList<CssValueIdent>()
        var p = start
        while (p < end) {
            if (isCssIdentStart(text[p])) {
                val s = p
                p++
                while (p < end && isCssIdentChar(text[p])) p++
                if (p < end && text[p] == '(') {
                    p++
                    continue
                }
                val ident = text.substring(s, p)
                if (ident.lowercase() !in reserved) {
                    out.add(CssValueIdent(ident, idx.range(s, p)))
                }
            } else {
                p++
            }
        }
        return out
    }

    private fun findTopLevelColon(text: String, start: Int, end: Int): Int {
        var p = start
        var parenDepth = 0
        var bracketDepth = 0
        while (p < end) {
            val c = text[p]
            if (c == '/' && p + 1 < end && text[p + 1] == '*') {
                val close = text.indexOf("*/", p + 2)
                p = if (close < 0 || close + 2 > end) end else close + 2
                continue
            }
            if (c == '"' || c == '\'') {
                val q = c
                p++
                while (p < end && text[p] != q) {
                    if (text[p] == '\\') p++
                    p++
                }
                if (p < end) p++
                continue
            }
            when (c) {
                '(' -> parenDepth++
                ')' -> if (parenDepth > 0) parenDepth--
                '[' -> bracketDepth++
                ']' -> if (bracketDepth > 0) bracketDepth--
                ':' -> if (parenDepth == 0 && bracketDepth == 0) return p
            }
            p++
        }
        return -1
    }

    private fun trimOffsets(text: String, start: Int, end: Int): Pair<Int, Int> {
        var s = start
        var e = end
        while (s < e && text[s].isWhitespace()) s++
        while (e > s && text[e - 1].isWhitespace()) e--
        return s to e
    }

    private fun stripComments(raw: String): String =
        raw.replace(Regex("""/\*[\s\S]*?\*/"""), " ")

    fun isCssIdentStart(c: Char): Boolean = c.isLetter() || c == '_' || c == '-' || c.code >= 0x80
    fun isCssIdentChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '-' || c.code >= 0x80
}
