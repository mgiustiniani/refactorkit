package org.refactorkit.web

import org.refactorkit.core.Diagnostic
import java.nio.file.Path

/**
 * Deterministic, pure-Kotlin HTML and CSS formatters and `@import` / `<link>` organizers.
 */
object WebFormatters {
    private val INLINE_HTML_ELEMENTS = setOf(
        "a", "abbr", "b", "bdi", "bdo", "cite", "code", "data", "dfn", "em", "i",
        "kbd", "mark", "q", "rp", "rt", "ruby", "s", "samp", "small", "span",
        "strong", "sub", "sup", "time", "u", "var",
    )

    private val VERBATIM_HTML_ELEMENTS = setOf("pre", "textarea", "script", "style")

    fun formatHtml(path: Path, content: String): String? {
        val ast = HtmlSemanticParser.parse(path, content)
        if (ast.parseDiagnostics.any { it.severity == Diagnostic.Severity.ERROR }) {
            return null
        }
        val eol = if (content.contains("\r\n")) "\r\n" else "\n"
        val out = ArrayList<String>()
        var indent = 0
        var i = 0
        val n = content.length

        fun indentStr(level: Int): String = "  ".repeat(level.coerceAtLeast(0))

        while (i < n) {
            while (i < n && content[i].isWhitespace()) i++
            if (i >= n) break

            if (content[i] == '<') {
                if (content.startsWith("<!--", i)) {
                    val end = content.indexOf("-->", i + 4)
                    val slice = if (end >= 0) content.substring(i, end + 3) else content.substring(i)
                    out.add(indentStr(indent) + slice.trim())
                    i = if (end >= 0) end + 3 else n
                    continue
                }
                if (content.startsWith("<!", i) || content.startsWith("<?", i)) {
                    val gt = content.indexOf('>', i + 2)
                    val slice = if (gt >= 0) content.substring(i, gt + 1) else content.substring(i)
                    out.add(indentStr(indent) + slice.trim())
                    i = if (gt >= 0) gt + 1 else n
                    continue
                }
                if (i + 1 < n && content[i + 1] == '/') {
                    val gt = content.indexOf('>', i + 2)
                    val closeEnd = if (gt >= 0) gt + 1 else n
                    val rawClose = content.substring(i, closeEnd).trim()
                    indent = (indent - 1).coerceAtLeast(0)
                    out.add(indentStr(indent) + rawClose)
                    i = closeEnd
                    continue
                }

                val tagEnd = findTagClose(content, i)
                if (tagEnd < 0) {
                    out.add(indentStr(indent) + content.substring(i).trim())
                    break
                }
                val rawOpen = content.substring(i, tagEnd + 1)
                val normalizedOpen = normalizeOpenTagWhitespace(rawOpen)
                val tagName = extractTagName(rawOpen).lowercase()
                val selfClosing = normalizedOpen.endsWith("/>") || tagName in HtmlSemanticParser.VOID_ELEMENTS

                if (tagName in VERBATIM_HTML_ELEMENTS && !selfClosing) {
                    val closeRegex = Regex("""(?i)</\s*${Regex.escape(tagName)}\s*>""")
                    val closeMatch = closeRegex.find(content, tagEnd + 1)
                    if (closeMatch != null) {
                        if (tagName == "style") {
                            val innerCss = content.substring(tagEnd + 1, closeMatch.range.first)
                            val formattedCss = formatCss(path, innerCss)
                            if (formattedCss != null && formattedCss.isNotBlank()) {
                                out.add(indentStr(indent) + normalizedOpen)
                                for (line in formattedCss.trimEnd().lines()) {
                                    out.add(if (line.isBlank()) "" else indentStr(indent + 1) + line)
                                }
                                out.add(indentStr(indent) + "</$tagName>")
                            } else {
                                out.add(indentStr(indent) + content.substring(i, closeMatch.range.last + 1).trim())
                            }
                        } else {
                            out.add(indentStr(indent) + content.substring(i, closeMatch.range.last + 1).trim())
                        }
                        i = closeMatch.range.last + 1
                        continue
                    }
                }

                if (!selfClosing) {
                    val nextLt = content.indexOf('<', tagEnd + 1)
                    if (nextLt >= 0 && content.startsWith("</", nextLt)) {
                        val closeGt = content.indexOf('>', nextLt + 2)
                        if (closeGt >= 0) {
                            val closeTagName = content.substring(nextLt + 2, closeGt).trim().lowercase()
                            val innerText = content.substring(tagEnd + 1, nextLt)
                            if (closeTagName == tagName && !innerText.contains('\n') &&
                                (innerText.trim().length <= 64 || tagName in INLINE_HTML_ELEMENTS)
                            ) {
                                out.add(indentStr(indent) + normalizedOpen + innerText.trim() + "</$tagName>")
                                i = closeGt + 1
                                continue
                            }
                        }
                    }
                }

                out.add(indentStr(indent) + normalizedOpen)
                if (!selfClosing) indent += 1
                i = tagEnd + 1
            } else {
                val nextLt = content.indexOf('<', i)
                val end = if (nextLt >= 0) nextLt else n
                val text = content.substring(i, end).trim().replace(Regex("""\s+"""), " ")
                if (text.isNotEmpty()) {
                    out.add(indentStr(indent) + text)
                }
                i = end
            }
        }

        return out.joinToString(eol) + eol
    }

    fun formatCss(path: Path, content: String): String? {
        val ast = CssSemanticParser.parse(path, content)
        if (ast.parseDiagnostics.any { it.severity == Diagnostic.Severity.ERROR }) {
            return null
        }
        val eol = if (content.contains("\r\n")) "\r\n" else "\n"
        if (ast.rules.isEmpty()) return content.trim().let { if (it.isEmpty()) "" else it + eol }

        val sb = StringBuilder()
        fun renderRule(rule: CssRuleNode, depth: Int) {
            val pad = "  ".repeat(depth)
            if (rule.kind == CssRuleKind.AT_RULE && rule.declarations.isEmpty() && rule.children.isEmpty()) {
                sb.append(pad).append(rule.headerText.trim()).append(';').append(eol)
                return
            }
            sb.append(pad).append(rule.headerText.trim()).append(" {").append(eol)
            val innerPad = "  ".repeat(depth + 1)
            for (decl in rule.declarations) {
                sb.append(innerPad)
                    .append(decl.property.trim())
                    .append(": ")
                    .append(decl.value.trim())
                    .append(';')
                    .append(eol)
            }
            for ((idx, child) in rule.children.withIndex()) {
                if (rule.declarations.isNotEmpty() || idx > 0) {
                    sb.append(eol)
                }
                renderRule(child, depth + 1)
            }
            sb.append(pad).append('}').append(eol)
        }

        var prevWasSingleLineImport = false
        for ((idx, rule) in ast.rules.withIndex()) {
            val isSingleLineAt = rule.kind == CssRuleKind.AT_RULE && rule.declarations.isEmpty() && rule.children.isEmpty()
            if (idx > 0 && !(prevWasSingleLineImport && isSingleLineAt)) {
                sb.append(eol)
            }
            renderRule(rule, 0)
            prevWasSingleLineImport = isSingleLineAt
        }
        return sb.toString()
    }

    fun organizeCssImports(path: Path, content: String): String? {
        val ast = CssSemanticParser.parse(path, content)
        if (ast.parseDiagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return null
        val imports = ast.rules.filter {
            it.kind == CssRuleKind.AT_RULE && it.atKeyword == "import" && it.declarations.isEmpty() && it.children.isEmpty()
        }
        if (imports.isEmpty()) return null
        val eol = if (content.contains("\r\n")) "\r\n" else "\n"
        val idx = ast.lineIndex
        val firstStart = idx.offsetAt(imports.first().fullRange.start)
        val lastEnd = idx.offsetAt(imports.last().fullRange.end)
        val betweenRules = ast.rules.filter {
            val s = idx.offsetAt(it.fullRange.start)
            val e = idx.offsetAt(it.fullRange.end)
            s >= firstStart && e <= lastEnd
        }
        if (betweenRules.any { it.atKeyword != "import" }) return null

        val sortedUnique = imports
            .map { it.headerText.trim() + ";" }
            .distinct()
            .sortedWith(compareBy { it.lowercase() })
        val replacement = sortedUnique.joinToString(eol)
        val updated = content.substring(0, firstStart) + replacement + content.substring(lastEnd)
        return if (updated != content) updated else null
    }

    fun organizeHtmlHeadStylesheets(path: Path, content: String): String? {
        val ast = HtmlSemanticParser.parse(path, content)
        if (ast.parseDiagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return null
        val head = ast.allElements.firstOrNull { it.tagLower == "head" } ?: return null
        val stylesheetLinks = head.children.filter { el ->
            el.tagLower == "link" &&
                el.attributes.any { it.nameLower == "rel" && it.value?.lowercase() == "stylesheet" } &&
                el.attributes.any { it.nameLower == "href" && !it.value.isNullOrBlank() }
        }
        if (stylesheetLinks.size < 2) return null

        val seenHrefs = HashSet<String>()
        val duplicateRanges = ArrayList<Pair<Int, Int>>()
        val idx = ast.lineIndex
        for (link in stylesheetLinks) {
            val href = link.attributes.first { it.nameLower == "href" }.value!!.trim()
            if (!seenHrefs.add(href)) {
                var start = idx.offsetAt(link.fullRange.start)
                var end = idx.offsetAt(link.fullRange.end)
                while (start > 0 && (content[start - 1] == ' ' || content[start - 1] == '\t')) start--
                if (end < content.length && content[end] == '\r') end++
                if (end < content.length && content[end] == '\n') end++
                duplicateRanges.add(start to end)
            }
        }
        if (duplicateRanges.isEmpty()) return null
        var result = content
        for ((s, e) in duplicateRanges.sortedByDescending { it.first }) {
            result = result.substring(0, s) + result.substring(e)
        }
        return if (result != content) result else null
    }

    private fun findTagClose(text: String, fromLt: Int): Int {
        var p = fromLt + 1
        val n = text.length
        var braceDepth = 0
        while (p < n) {
            val c = text[p]
            if (c == '"' || c == '\'') {
                val q = c
                p++
                while (p < n && text[p] != q) p++
                if (p < n) p++
                continue
            }
            if (c == '{') {
                braceDepth++
                p++
                continue
            }
            if (c == '}' && braceDepth > 0) {
                braceDepth--
                p++
                continue
            }
            if (c == '>' && braceDepth == 0) return p
            p++
        }
        return -1
    }

    private fun extractTagName(rawOpenTag: String): String {
        var p = 1
        while (p < rawOpenTag.length && (rawOpenTag[p].isLetterOrDigit() || rawOpenTag[p] in "-:_")) p++
        return rawOpenTag.substring(1, p)
    }

    private fun normalizeOpenTagWhitespace(rawOpenTag: String): String {
        val sb = StringBuilder(rawOpenTag.length)
        var i = 0
        val n = rawOpenTag.length
        var inWS = false
        while (i < n) {
            val c = rawOpenTag[i]
            if (c == '"' || c == '\'') {
                inWS = false
                val q = c
                sb.append(q)
                i++
                while (i < n && rawOpenTag[i] != q) {
                    sb.append(rawOpenTag[i])
                    i++
                }
                if (i < n) {
                    sb.append(q)
                    i++
                }
                continue
            }
            if (c.isWhitespace()) {
                if (!inWS) {
                    sb.append(' ')
                    inWS = true
                }
                i++
                continue
            }
            inWS = false
            sb.append(c)
            i++
        }
        return sb.toString()
            .replace(Regex("""\s+>$"""), ">")
            .replace(Regex("""\s+/>$"""), " />")
    }
}
