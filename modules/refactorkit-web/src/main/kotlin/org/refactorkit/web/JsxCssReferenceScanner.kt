package org.refactorkit.web

import org.refactorkit.core.SourceRange
import java.nio.file.Path

enum class CssModuleAccessKind {
    DOT,
    BRACKET,
}

data class CssModuleImportBinding(
    val localAlias: String,
    val rawSpecifier: String,
    val specifierRange: SourceRange,
)

data class CssModuleMemberAccess(
    val localAlias: String,
    val memberName: String,
    val accessKind: CssModuleAccessKind,
    /** Covers `primary` in `styles.primary` or `btn-primary` inside `styles["btn-primary"]`. */
    val memberRange: SourceRange,
    /** Covers `.primary` in `styles.primary` (for upgrading to `["btn-large"]`) or `memberRange` for bracket access. */
    val rewriteSuffixRange: SourceRange,
)

data class JsxWebReferencesAst(
    val path: Path,
    val lineIndex: TextLineIndex,
    val cssModuleImports: Map<String, CssModuleImportBinding>,
    val stylesheetImports: List<CssAssetReference>,
    val moduleAccesses: List<CssModuleMemberAccess>,
    val classTokens: List<HtmlValueToken>,
    val idDeclarations: List<HtmlValueToken>,
    val idReferences: List<HtmlValueToken>,
    /** Tracks `styles.` trailing dot offsets (`line/col` right after `.`) for completion. */
    val incompleteModuleDots: List<Pair<String, Int>>,
    /** Per-attribute `class` / `className` token groups so Tailwind conflict checks stay scoped to one element. */
    val classAttributeGroups: List<List<HtmlValueToken>> = emptyList(),
)

object JsxCssReferenceScanner {
    val SCRIPT_WEB_EXTENSIONS: Set<String> = setOf(
        "tsx", "jsx", "ts", "js", "mts", "cts", "mjs", "cjs",
    )

    private val MODULE_DEFAULT_IMPORT_REGEX = Regex(
        """(?m)^\s*import\s+(?:(\*\s+as\s+([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*))|([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*))\s+from\s+(['"])([^'"]+\.module\.(?:css|scss|less))\4""",
    )

    private val SIDE_EFFECT_CSS_IMPORT_REGEX = Regex(
        """(?m)^\s*import\s+(['"])([^'"]+\.(?:css|scss|less))\1""",
    )

    fun isScriptPath(path: Path): Boolean {
        val fileName = path.fileName?.toString()?.lowercase() ?: return false
        val ext = fileName.substringAfterLast('.', "")
        return ext in SCRIPT_WEB_EXTENSIONS
    }

    fun camelToKebab(name: String): String {
        val sb = StringBuilder(name.length + 4)
        for (i in name.indices) {
            val ch = name[i]
            if (ch.isUpperCase()) {
                if (i > 0 && name[i - 1] != '-') sb.append('-')
                sb.append(ch.lowercaseChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun kebabToCamel(name: String): String {
        val parts = name.split('-').filter { it.isNotEmpty() }
        if (parts.size <= 1) return name
        return buildString {
            append(parts.first())
            for (part in parts.drop(1)) {
                append(part.replaceFirstChar { it.uppercaseChar() })
            }
        }
    }

    fun scan(path: Path, content: String): JsxWebReferencesAst {
        val idx = TextLineIndex(content)
        val masked = maskCommentsPreservingOffsets(content)

        val moduleImports = LinkedHashMap<String, CssModuleImportBinding>()
        for (m in MODULE_DEFAULT_IMPORT_REGEX.findAll(masked)) {
            val alias = m.groups[2]?.value ?: m.groups[3]?.value ?: continue
            val specGroup = m.groups[5] ?: continue
            moduleImports[alias] = CssModuleImportBinding(
                localAlias = alias,
                rawSpecifier = specGroup.value,
                specifierRange = idx.range(specGroup.range.first, specGroup.range.last + 1),
            )
        }

        val stylesheetImports = ArrayList<CssAssetReference>()
        for (m in SIDE_EFFECT_CSS_IMPORT_REGEX.findAll(masked)) {
            val specGroup = m.groups[2] ?: continue
            stylesheetImports.add(
                CssAssetReference(
                    rawPath = specGroup.value,
                    pathRange = idx.range(specGroup.range.first, specGroup.range.last + 1),
                ),
            )
        }

        val moduleAccesses = ArrayList<CssModuleMemberAccess>()
        val incompleteDots = ArrayList<Pair<String, Int>>()
        if (moduleImports.isNotEmpty()) {
            for (alias in moduleImports.keys) {
                scanAliasAccesses(masked, alias, idx, moduleAccesses, incompleteDots)
            }
        }

        val classTokens = ArrayList<HtmlValueToken>()
        val classAttributeGroups = ArrayList<List<HtmlValueToken>>()
        val idDecls = ArrayList<HtmlValueToken>()
        val idRefs = ArrayList<HtmlValueToken>()
        scanJsxStaticAttributes(masked, content, idx, classTokens, classAttributeGroups, idDecls, idRefs)

        return JsxWebReferencesAst(
            path = path,
            lineIndex = idx,
            cssModuleImports = moduleImports,
            stylesheetImports = stylesheetImports,
            moduleAccesses = moduleAccesses,
            classTokens = classTokens,
            idDeclarations = idDecls,
            idReferences = idRefs,
            incompleteModuleDots = incompleteDots,
            classAttributeGroups = classAttributeGroups,
        )
    }

    private fun scanAliasAccesses(
        masked: String,
        alias: String,
        idx: TextLineIndex,
        out: MutableList<CssModuleMemberAccess>,
        incompleteDots: MutableList<Pair<String, Int>>,
    ) {
        var from = 0
        val n = masked.length
        while (from < n) {
            val hit = masked.indexOf(alias, from)
            if (hit < 0) break
            val beforeOk = hit == 0 || (!isJsIdentChar(masked[hit - 1]) && masked[hit - 1] != '.')
            val afterAlias = hit + alias.length
            val afterOk = afterAlias >= n || !isJsIdentChar(masked[afterAlias])
            if (!beforeOk || !afterOk) {
                from = hit + 1
                continue
            }

            var p = afterAlias
            while (p < n && masked[p].isWhitespace()) p++
            if (p < n && masked[p] == '.') {
                val dotOffset = p
                p++
                val memberStart = p
                while (p < n && isJsIdentChar(masked[p])) p++
                if (p > memberStart) {
                    val name = masked.substring(memberStart, p)
                    out.add(
                        CssModuleMemberAccess(
                            localAlias = alias,
                            memberName = name,
                            accessKind = CssModuleAccessKind.DOT,
                            memberRange = idx.range(memberStart, p),
                            rewriteSuffixRange = idx.range(dotOffset, p),
                        ),
                    )
                } else {
                    incompleteDots.add(alias to dotOffset + 1)
                }
                from = p.coerceAtLeast(hit + 1)
                continue
            }

            if (p < n && masked[p] == '[') {
                p++
                while (p < n && masked[p].isWhitespace()) p++
                if (p < n && (masked[p] == '"' || masked[p] == '\'')) {
                    val quote = masked[p]
                    val sStart = p + 1
                    var sEnd = sStart
                    while (sEnd < n && masked[sEnd] != quote && masked[sEnd] != '\n') sEnd++
                    if (sEnd < n && masked[sEnd] == quote && sEnd > sStart) {
                        var close = sEnd + 1
                        while (close < n && masked[close].isWhitespace()) close++
                        if (close < n && masked[close] == ']') {
                            val name = masked.substring(sStart, sEnd)
                            val r = idx.range(sStart, sEnd)
                            out.add(
                                CssModuleMemberAccess(
                                    localAlias = alias,
                                    memberName = name,
                                    accessKind = CssModuleAccessKind.BRACKET,
                                    memberRange = r,
                                    rewriteSuffixRange = r,
                                ),
                            )
                            from = close + 1
                            continue
                        }
                    }
                }
            }

            from = afterAlias
        }
    }

    private val JSX_ATTR_REGEX = Regex(
        """\b(className|class|id|htmlFor|aria-labelledby|aria-describedby|aria-controls)\s*=\s*(?:\{\s*)?(['"])([^'"{}\r\n]*)\2""",
    )

    private fun scanJsxStaticAttributes(
        masked: String,
        original: String,
        idx: TextLineIndex,
        classTokens: MutableList<HtmlValueToken>,
        classAttributeGroups: MutableList<List<HtmlValueToken>>,
        idDecls: MutableList<HtmlValueToken>,
        idRefs: MutableList<HtmlValueToken>,
    ) {
        for (m in JSX_ATTR_REGEX.findAll(masked)) {
            val attrName = m.groups[1]?.value ?: continue
            val valGroup = m.groups[3] ?: continue
            val valStart = valGroup.range.first
            val valEnd = valGroup.range.last + 1
            val tokens = tokenizeWhitespace(original, valStart, valEnd, idx)
            when (attrName) {
                "className", "class" -> {
                    classTokens.addAll(tokens)
                    if (tokens.isNotEmpty()) classAttributeGroups.add(tokens)
                }
                "id" -> idDecls.addAll(tokens)
                else -> idRefs.addAll(tokens)
            }
        }
    }

    private fun tokenizeWhitespace(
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
            val s = p
            while (p < end && !text[p].isWhitespace()) p++
            out.add(HtmlValueToken(text.substring(s, p), idx.range(s, p)))
        }
        return out
    }

    private fun maskCommentsPreservingOffsets(text: String): String {
        val chars = text.toCharArray()
        var i = 0
        val n = chars.size
        while (i < n) {
            val c = chars[i]
            if (c == '"' || c == '\'' || c == '`') {
                val q = c
                i++
                while (i < n) {
                    if (chars[i] == '\\') {
                        i += 2
                        continue
                    }
                    if (chars[i] == q) {
                        i++
                        break
                    }
                    i++
                }
                continue
            }
            if (c == '/' && i + 1 < n && chars[i + 1] == '/') {
                while (i < n && chars[i] != '\n' && chars[i] != '\r') {
                    chars[i] = ' '
                    i++
                }
                continue
            }
            if (c == '/' && i + 1 < n && chars[i + 1] == '*') {
                chars[i] = ' '
                chars[i + 1] = ' '
                i += 2
                while (i < n) {
                    if (chars[i] == '*' && i + 1 < n && chars[i + 1] == '/') {
                        chars[i] = ' '
                        chars[i + 1] = ' '
                        i += 2
                        break
                    }
                    if (chars[i] != '\n' && chars[i] != '\r') chars[i] = ' '
                    i++
                }
                continue
            }
            i++
        }
        return String(chars)
    }

    fun isValidJsIdentifier(name: String): Boolean {
        if (name.isEmpty()) return false
        if (!(name[0].isLetter() || name[0] == '_' || name[0] == '$')) return false
        return name.all { it.isLetterOrDigit() || it == '_' || it == '$' }
    }

    private fun isJsIdentChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '$'
}
