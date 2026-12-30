package org.refactorkit.web

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import java.nio.file.Path

/**
 * Exact 0-based UTF-16 line and character indexer over a single source text.
 */
class TextLineIndex(val text: String) {
    private val lineStarts: IntArray

    init {
        val starts = ArrayList<Int>(64)
        starts.add(0)
        var i = 0
        while (i < text.length) {
            if (text[i] == '\n') {
                starts.add(i + 1)
            }
            i++
        }
        lineStarts = starts.toIntArray()
    }

    val lineCount: Int
        get() = lineStarts.size

    fun positionAt(offset: Int): SourcePosition {
        val clamped = offset.coerceIn(0, text.length)
        var low = 0
        var high = lineStarts.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val start = lineStarts[mid]
            if (start <= clamped) {
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        val lineIdx = high.coerceAtLeast(0)
        return SourcePosition(lineIdx, clamped - lineStarts[lineIdx])
    }

    fun offsetAt(position: SourcePosition): Int {
        if (position.line < 0) return 0
        if (position.line >= lineStarts.size) return text.length
        val lineStart = lineStarts[position.line]
        val lineEnd = lineEndOffset(position.line)
        return (lineStart + position.character.coerceAtLeast(0)).coerceAtMost(lineEnd)
    }

    fun lineEndOffset(line: Int): Int {
        if (line < 0) return 0
        if (line + 1 >= lineStarts.size) return text.length
        val nextStart = lineStarts[line + 1]
        return if (nextStart >= 2 && text[nextStart - 2] == '\r') nextStart - 2 else nextStart - 1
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

data class HtmlValueToken(
    val value: String,
    val range: SourceRange,
)

data class HtmlAttribute(
    val name: String,
    val nameLower: String,
    val nameRange: SourceRange,
    val fullRange: SourceRange,
    val value: String?,
    val valueRange: SourceRange?,
    val tokens: List<HtmlValueToken>,
)

data class HtmlEmbeddedStyle(
    val contentStartOffset: Int,
    val contentEndOffset: Int,
    val content: String,
    val stylesheet: CssStylesheetAst,
)

data class HtmlEmbeddedScript(
    val openTagAttributes: List<HtmlAttribute>,
    val contentStartOffset: Int,
    val contentEndOffset: Int,
    val content: String,
)

data class HtmlElementNode(
    val tagName: String,
    val tagLower: String,
    val openTagRange: SourceRange,
    val tagNameRange: SourceRange,
    val attributes: List<HtmlAttribute>,
    val children: List<HtmlElementNode>,
    val closeTagNameRange: SourceRange?,
    val fullRange: SourceRange,
    val isVoid: Boolean,
    val selfClosing: Boolean,
)

data class HtmlDocumentAst(
    val path: Path,
    val lineIndex: TextLineIndex,
    val roots: List<HtmlElementNode>,
    val allElements: List<HtmlElementNode>,
    val embeddedStyles: List<HtmlEmbeddedStyle>,
    val parseDiagnostics: List<Diagnostic>,
    val embeddedScripts: List<HtmlEmbeddedScript> = emptyList(),
)

object HtmlSemanticParser {
    val VOID_ELEMENTS: Set<String> = setOf(
        "area", "base", "br", "col", "embed", "hr", "img",
        "input", "link", "meta", "param", "source", "track", "wbr",
    )

    val ALT_ATTRIBUTE_NAMES: Set<String> = setOf(
        "alt",
        ":alt",
        "v-bind:alt",
        "[alt]",
        "[attr.alt]",
    )

    private val RAW_TEXT_ELEMENTS: Set<String> = setOf("script", "style", "textarea", "title")

    val ID_REFERENCE_ATTRIBUTES: Set<String> = setOf(
        "for",
        "aria-labelledby",
        "aria-describedby",
        "aria-controls",
        "aria-owns",
        "aria-activedescendant",
        "list",
        "form",
    )

    val ASSET_ATTRIBUTES: Set<Pair<String, String>> = setOf(
        "link" to "href",
        "script" to "src",
        "img" to "src",
        "source" to "src",
        "audio" to "src",
        "video" to "src",
        "iframe" to "src",
    )

    private data class MutableElement(
        val tagName: String,
        val tagLower: String,
        val openStartOffset: Int,
        val openTagRange: SourceRange,
        val tagNameRange: SourceRange,
        val attributes: List<HtmlAttribute>,
        val isVoid: Boolean,
        val selfClosing: Boolean,
        val children: MutableList<MutableElement> = ArrayList(),
        var closeTagNameRange: SourceRange? = null,
        var fullEndOffset: Int = 0,
    ) {
        fun freeze(idx: TextLineIndex): HtmlElementNode = HtmlElementNode(
            tagName = tagName,
            tagLower = tagLower,
            openTagRange = openTagRange,
            tagNameRange = tagNameRange,
            attributes = attributes,
            children = children.map { it.freeze(idx) },
            closeTagNameRange = closeTagNameRange,
            fullRange = idx.range(openStartOffset, fullEndOffset.coerceAtLeast(openStartOffset)),
            isVoid = isVoid,
            selfClosing = selfClosing,
        )
    }

    fun parse(path: Path, content: String): HtmlDocumentAst {
        val idx = TextLineIndex(content)
        val diagnostics = ArrayList<Diagnostic>()
        val stack = ArrayList<MutableElement>()
        val roots = ArrayList<MutableElement>()
        val embeddedStyles = ArrayList<HtmlEmbeddedStyle>()
        val embeddedScripts = ArrayList<HtmlEmbeddedScript>()
        val n = content.length
        var i = 0

        while (i < n) {
            val lt = content.indexOf('<', i)
            if (lt < 0) break
            i = lt
            if (i + 1 >= n) break

            if (content.startsWith("<!--", i)) {
                val endComment = content.indexOf("-->", i + 4)
                if (endComment < 0) {
                    diagnostics.add(
                        Diagnostic(
                            message = "Unclosed HTML comment",
                            severity = Diagnostic.Severity.ERROR,
                            location = SourceLocation(path, idx.range(i, n)),
                            code = "html.unclosed-comment",
                        ),
                    )
                    break
                }
                i = endComment + 3
                continue
            }

            if (content.startsWith("<!", i) || content.startsWith("<?", i)) {
                val gt = content.indexOf('>', i + 2)
                if (gt < 0) break
                i = gt + 1
                continue
            }

            if (content[i + 1] == '/') {
                val closeStart = i
                var p = i + 2
                while (p < n && content[p].isWhitespace()) p++
                val nameStart = p
                while (p < n && isTagNameChar(content[p])) p++
                val nameEnd = p
                val closeName = content.substring(nameStart, nameEnd)
                val closeLower = closeName.lowercase()
                val gt = content.indexOf('>', p)
                val closeEnd = if (gt >= 0) gt + 1 else n
                val nameRange = idx.range(nameStart, nameEnd.coerceAtLeast(nameStart))

                if (closeLower.isNotEmpty()) {
                    val matchIdx = stack.indexOfLast { it.tagLower == closeLower }
                    if (matchIdx < 0) {
                        diagnostics.add(
                            Diagnostic(
                                message = "Unexpected closing tag </$closeName> with no matching opening tag",
                                severity = Diagnostic.Severity.ERROR,
                                location = SourceLocation(path, idx.range(closeStart, closeEnd)),
                                code = "html.mismatched-close-tag",
                            ),
                        )
                    } else {
                        while (stack.size - 1 > matchIdx) {
                            val unclosed = stack.removeAt(stack.lastIndex)
                            unclosed.fullEndOffset = closeStart
                            diagnostics.add(
                                Diagnostic(
                                    message = "Unclosed <${unclosed.tagName}> before </$closeName>",
                                    severity = Diagnostic.Severity.ERROR,
                                    location = SourceLocation(path, unclosed.tagNameRange),
                                    code = "html.unclosed-tag",
                                ),
                            )
                        }
                        val matched = stack.removeAt(stack.lastIndex)
                        matched.closeTagNameRange = nameRange
                        matched.fullEndOffset = closeEnd
                    }
                }
                i = closeEnd
                continue
            }

            if (!isTagStartChar(content[i + 1])) {
                i += 1
                continue
            }

            val openStart = i
            var p = i + 1
            val nameStart = p
            while (p < n && isTagNameChar(content[p])) p++
            val nameEnd = p
            val tagName = content.substring(nameStart, nameEnd)
            val tagLower = tagName.lowercase()
            val tagNameRange = idx.range(nameStart, nameEnd)

            val attributes = ArrayList<HtmlAttribute>()
            val seenAttrs = HashSet<String>()
            var selfClosing = false

            while (p < n) {
                while (p < n && content[p].isWhitespace()) p++
                if (p >= n) break
                if (content[p] == '>') {
                    p += 1
                    break
                }
                if (content[p] == '/' && p + 1 < n && content[p + 1] == '>') {
                    selfClosing = true
                    p += 2
                    break
                }
                if (content[p] == '{') {
                    val braceEnd = findBalancedBraceEnd(content, p)
                    val valStart = (p + 1).coerceAtMost(n)
                    val innerEnd = if (braceEnd >= valStart) braceEnd else n
                    val afterBrace = if (braceEnd in 0 until n) braceEnd + 1 else n
                    val rawAttr = content.substring(p, afterBrace)
                    val innerVal = content.substring(valStart, innerEnd)
                    val innerRange = idx.range(valStart, innerEnd)
                    attributes.add(
                        HtmlAttribute(
                            name = rawAttr,
                            nameLower = rawAttr.lowercase(),
                            nameRange = idx.range(p, afterBrace),
                            fullRange = idx.range(p, afterBrace),
                            value = innerVal,
                            valueRange = innerRange,
                            tokens = tokenizeAttributeValue(content, valStart, innerEnd, idx),
                        ),
                    )
                    p = afterBrace
                    continue
                }
                if (!isAttrNameChar(content[p])) {
                    p += 1
                    continue
                }
                val attrStart = p
                while (p < n && isAttrNameChar(content[p])) p++
                val attrNameEnd = p
                val attrName = content.substring(attrStart, attrNameEnd)
                val attrLower = attrName.lowercase()
                val attrNameRange = idx.range(attrStart, attrNameEnd)

                var q = p
                while (q < n && content[q].isWhitespace()) q++
                var attrValue: String? = null
                var attrValueRange: SourceRange? = null
                var tokens: List<HtmlValueToken> = emptyList()
                var attrEnd = attrNameEnd

                if (q < n && content[q] == '=') {
                    q += 1
                    while (q < n && content[q].isWhitespace()) q++
                    if (q < n && (content[q] == '"' || content[q] == '\'')) {
                        val quote = content[q]
                        val valStart = q + 1
                        var vEnd = valStart
                        while (vEnd < n && content[vEnd] != quote) vEnd++
                        attrValue = content.substring(valStart, vEnd)
                        attrValueRange = idx.range(valStart, vEnd)
                        tokens = tokenizeAttributeValue(content, valStart, vEnd, idx)
                        p = if (vEnd < n) vEnd + 1 else n
                        attrEnd = p
                    } else if (q < n && content[q] == '{') {
                        val braceEnd = findBalancedBraceEnd(content, q)
                        val valStart = (q + 1).coerceAtMost(n)
                        val vEnd = if (braceEnd >= valStart) braceEnd else n
                        attrValue = content.substring(valStart, vEnd)
                        attrValueRange = idx.range(valStart, vEnd)
                        tokens = tokenizeAttributeValue(content, valStart, vEnd, idx)
                        p = if (braceEnd in 0 until n) braceEnd + 1 else n
                        attrEnd = p
                    } else {
                        val valStart = q
                        var vEnd = valStart
                        while (vEnd < n && !content[vEnd].isWhitespace() && content[vEnd] != '>' &&
                            !(content[vEnd] == '/' && vEnd + 1 < n && content[vEnd + 1] == '>')
                        ) {
                            vEnd++
                        }
                        attrValue = content.substring(valStart, vEnd)
                        attrValueRange = idx.range(valStart, vEnd)
                        tokens = tokenizeAttributeValue(content, valStart, vEnd, idx)
                        p = vEnd
                        attrEnd = p
                    }
                } else {
                    p = attrNameEnd
                }

                if (!seenAttrs.add(attrLower)) {
                    diagnostics.add(
                        Diagnostic(
                            message = "Duplicate attribute '$attrName' on <$tagName>",
                            severity = Diagnostic.Severity.WARNING,
                            location = SourceLocation(path, attrNameRange),
                            code = "html.duplicate-attribute",
                        ),
                    )
                }

                attributes.add(
                    HtmlAttribute(
                        name = attrName,
                        nameLower = attrLower,
                        nameRange = attrNameRange,
                        fullRange = idx.range(attrStart, attrEnd),
                        value = attrValue,
                        valueRange = attrValueRange,
                        tokens = tokens,
                    ),
                )
            }

            val openEnd = p
            val isVoid = tagLower in VOID_ELEMENTS
            val elem = MutableElement(
                tagName = tagName,
                tagLower = tagLower,
                openStartOffset = openStart,
                openTagRange = idx.range(openStart, openEnd),
                tagNameRange = tagNameRange,
                attributes = attributes,
                isVoid = isVoid,
                selfClosing = selfClosing,
                fullEndOffset = openEnd,
            )

            if (stack.isEmpty()) {
                roots.add(elem)
            } else {
                stack.last().children.add(elem)
            }

            if (isVoid || selfClosing) {
                i = openEnd
                continue
            }

            if (tagLower in RAW_TEXT_ELEMENTS) {
                val closeMatch = findRawTextClosingTag(content, openEnd, tagLower)
                if (closeMatch == null) {
                    elem.fullEndOffset = n
                    diagnostics.add(
                        Diagnostic(
                            message = "Unclosed <$tagName> element",
                            severity = Diagnostic.Severity.ERROR,
                            location = SourceLocation(path, tagNameRange),
                            code = "html.unclosed-tag",
                        ),
                    )
                    i = n
                } else {
                    val (rawEnd, closeNameRange, afterClose) = closeMatch
                    elem.closeTagNameRange = idx.range(closeNameRange.first, closeNameRange.second)
                    elem.fullEndOffset = afterClose
                    if (tagLower == "style") {
                        val rawCss = content.substring(openEnd, rawEnd)
                        val cssAst = CssSemanticParser.parse(
                            path = path,
                            fullDocumentText = content,
                            regionStartOffset = openEnd,
                            regionEndOffset = rawEnd,
                            lineIndex = idx,
                        )
                        embeddedStyles.add(HtmlEmbeddedStyle(openEnd, rawEnd, rawCss, cssAst))
                        diagnostics.addAll(cssAst.parseDiagnostics)
                    } else if (tagLower == "script") {
                        embeddedScripts.add(
                            HtmlEmbeddedScript(
                                openTagAttributes = attributes,
                                contentStartOffset = openEnd,
                                contentEndOffset = rawEnd,
                                content = content.substring(openEnd, rawEnd),
                            ),
                        )
                    }
                    i = afterClose
                }
                continue
            }

            stack.add(elem)
            i = openEnd
        }

        while (stack.isNotEmpty()) {
            val unclosed = stack.removeAt(stack.lastIndex)
            unclosed.fullEndOffset = n
            diagnostics.add(
                Diagnostic(
                    message = "Unclosed <${unclosed.tagName}> element",
                    severity = Diagnostic.Severity.ERROR,
                    location = SourceLocation(path, unclosed.tagNameRange),
                    code = "html.unclosed-tag",
                ),
            )
        }

        val frozenRoots = roots.map { it.freeze(idx) }
        val allElements = ArrayList<HtmlElementNode>()
        fun collect(node: HtmlElementNode) {
            allElements.add(node)
            for (child in node.children) collect(child)
        }
        for (root in frozenRoots) collect(root)

        val seenIds = HashMap<String, SourceRange>()
        for (el in allElements) {
            if (el.tagLower == "img" && el.attributes.none { it.nameLower in ALT_ATTRIBUTE_NAMES }) {
                diagnostics.add(
                    Diagnostic(
                        message = "<img> element is missing an 'alt' attribute for accessibility",
                        severity = Diagnostic.Severity.WARNING,
                        location = SourceLocation(path, el.tagNameRange),
                        code = "html.img-missing-alt",
                    ),
                )
            }
            val idAttr = el.attributes.firstOrNull { it.nameLower == "id" }
            val idVal = idAttr?.value?.trim()
            if (!idVal.isNullOrEmpty() && idAttr.valueRange != null) {
                val prev = seenIds.putIfAbsent(idVal, idAttr.valueRange)
                if (prev != null) {
                    diagnostics.add(
                        Diagnostic(
                            message = "Duplicate id '$idVal' in HTML document",
                            severity = Diagnostic.Severity.ERROR,
                            location = SourceLocation(path, idAttr.valueRange),
                            code = "html.duplicate-id",
                        ),
                    )
                }
            }
        }

        return HtmlDocumentAst(
            path = path,
            lineIndex = idx,
            roots = frozenRoots,
            allElements = allElements,
            embeddedStyles = embeddedStyles,
            parseDiagnostics = diagnostics,
            embeddedScripts = embeddedScripts,
        )
    }

    fun isLocalWorkspaceAssetReference(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        if (
            trimmed.startsWith("#") ||
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("//") ||
            trimmed.startsWith("data:", ignoreCase = true) ||
            trimmed.startsWith("mailto:", ignoreCase = true) ||
            trimmed.startsWith("tel:", ignoreCase = true) ||
            trimmed.startsWith("javascript:", ignoreCase = true) ||
            trimmed.startsWith("blob:", ignoreCase = true) ||
            trimmed.contains("{") ||
            trimmed.contains("}") ||
            trimmed.contains("${'$'}{") ||
            trimmed.contains("<%")
        ) {
            return false
        }
        return true
    }

    fun stripAssetQueryAndFragment(raw: String): String =
        raw.trim().substringBefore('#').substringBefore('?').trim()

    private fun tokenizeAttributeValue(
        text: String,
        start: Int,
        end: Int,
        idx: TextLineIndex,
    ): List<HtmlValueToken> {
        val out = ArrayList<HtmlValueToken>()
        var p = start
        while (p < end) {
            while (p < end && text[p].isWhitespace()) p++
            if (p >= end) break
            val tStart = p
            while (p < end && !text[p].isWhitespace()) p++
            out.add(HtmlValueToken(text.substring(tStart, p), idx.range(tStart, p)))
        }
        return out
    }

    private fun findRawTextClosingTag(
        content: String,
        fromIndex: Int,
        tagLower: String,
    ): Triple<Int, Pair<Int, Int>, Int>? {
        var idx = fromIndex
        val n = content.length
        while (idx < n) {
            val lt = content.indexOf("</", idx)
            if (lt < 0) return null
            var p = lt + 2
            while (p < n && content[p].isWhitespace()) p++
            val nameStart = p
            while (p < n && isTagNameChar(content[p])) p++
            val nameEnd = p
            val candidate = content.substring(nameStart, nameEnd).lowercase()
            if (candidate == tagLower) {
                var q = p
                while (q < n && content[q].isWhitespace()) q++
                if (q < n && content[q] == '>') {
                    return Triple(lt, nameStart to nameEnd, q + 1)
                }
            }
            idx = lt + 2
        }
        return null
    }

    private fun findBalancedBraceEnd(text: String, openBraceOffset: Int): Int {
        var depth = 0
        var i = openBraceOffset
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == '"' || c == '\'' || c == '`') {
                val q = c
                i++
                while (i < n) {
                    if (text[i] == '\\') {
                        i += 2
                        continue
                    }
                    if (text[i] == q) {
                        i++
                        break
                    }
                    i++
                }
                continue
            }
            if (c == '{') {
                depth++
            } else if (c == '}') {
                depth--
                if (depth <= 0) return i
            }
            i++
        }
        return -1
    }

    private fun isTagStartChar(c: Char): Boolean = c.isLetter()
    private fun isTagNameChar(c: Char): Boolean = c.isLetterOrDigit() || c == '-' || c == ':' || c == '_'
    private fun isAttrNameChar(c: Char): Boolean =
        c.isLetterOrDigit() ||
            c == '-' || c == '_' || c == ':' || c == '.' || c == '@' ||
            c == '[' || c == ']' || c == '(' || c == ')' || c == '*' || c == '#'
}
