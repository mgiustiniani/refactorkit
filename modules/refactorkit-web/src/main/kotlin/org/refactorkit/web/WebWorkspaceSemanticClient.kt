package org.refactorkit.web

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.StdioLspClient
import org.refactorkit.core.TextEdit
import java.io.Closeable
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

enum class WebSymbolKind {
    CSS_CLASS,
    DOM_ID,
    CUSTOM_PROPERTY,
    KEYFRAMES,
    ASSET_PATH,
    FRAMEWORK_BINDING,
    FRAMEWORK_COMPONENT,
}

data class WebCursorTarget(
    val kind: WebSymbolKind,
    val canonicalName: String,
    val tokenRange: SourceRange,
    /** For CSS Module target scoping: non-null when bound specifically to one `.module.css` path. */
    val scopedModuleStylesheet: Path? = null,
    val resolvedAssetPath: Path? = null,
    /** For Vue/Svelte/Angular component-scoped bindings and child component tags. */
    val frameworkScopeFile: Path? = null,
)

data class WebSymbolOccurrence(
    val file: Path,
    val range: SourceRange,
    val isDeclaration: Boolean,
    val detail: String? = null,
    /** Used when rewriting a JS dot access `styles.foo` to `styles["foo-bar"]`. */
    val cssModuleAccess: CssModuleMemberAccess? = null,
    /** Used when renaming a Vue kebab-case child tag `<user-card>` from PascalCase `UserCard`. */
    val isKebabComponentTag: Boolean = false,
    /** Used when renaming a Svelte shorthand attribute `{title}` into `title={newName}`. */
    val svelteShorthandPropName: String? = null,
    val svelteShorthandFullRange: SourceRange? = null,
)

/**
 * Workspace-scoped, in-process HTML, CSS, CSS-Modules, and JSX/TSX cross-file
 * semantic index supporting bounded in-memory unsaved buffer overlays (`syncDocument`)
 * without ever writing dirty buffers to disk.
 */
class WebWorkspaceSemanticClient(
    val workspaceRoot: Path,
) : Closeable {
    private val lock = Any()
    private val documents = LinkedHashMap<Path, String>()
    private val htmlCache = HashMap<Path, Pair<Int, HtmlDocumentAst>>()
    private val cssCache = HashMap<Path, Pair<Int, CssStylesheetAst>>()
    private val jsxCache = HashMap<Path, Pair<Int, JsxWebReferencesAst>>()
    @Volatile
    private var closed = false

    fun isAlive(): Boolean = !closed

    override fun close() {
        synchronized(lock) {
            closed = true
            documents.clear()
            htmlCache.clear()
            cssCache.clear()
            jsxCache.clear()
        }
    }

    fun syncDocument(relativePath: Path, content: String) {
        val norm = relativePath.normalize()
        synchronized(lock) {
            val prev = documents.put(norm, content)
            if (prev != content) {
                htmlCache.remove(norm)
                cssCache.remove(norm)
                jsxCache.remove(norm)
            }
        }
    }

    fun syncedDocumentsSnapshot(): Map<Path, String> = synchronized(lock) { LinkedHashMap(documents) }

    fun diagnostics(
        relativePath: Path? = null,
        languageFilter: String? = null,
    ): List<Diagnostic> = synchronized(lock) {
        val customProps = collectDeclaredCustomPropertiesLocked().keys
        val tailwindProfile = tailwindProfileLocked()
        val targets = documents.keys.filter { path ->
            (relativePath == null || path == relativePath.normalize()) &&
                (languageFilter == null || matchesLanguageFilter(path, languageFilter))
        }
        val out = ArrayList<Diagnostic>()
        for (path in targets) {
            when {
                isHtmlPath(path) -> {
                    val html = getHtmlAstLocked(path) ?: continue
                    out.addAll(html.parseDiagnostics)
                    for (el in html.allElements) {
                        for (attr in el.attributes) {
                            if ((el.tagLower to attr.nameLower) in HtmlSemanticParser.ASSET_ATTRIBUTES) {
                                val raw = attr.value ?: continue
                                val vRange = attr.valueRange ?: continue
                                if (HtmlSemanticParser.isLocalWorkspaceAssetReference(raw)) {
                                    val resolved = resolveRelativeAssetLocked(path, raw)
                                    if (resolved == null) {
                                        out.add(
                                            Diagnostic(
                                                message = "Referenced workspace asset '$raw' was not found",
                                                severity = Diagnostic.Severity.WARNING,
                                                location = SourceLocation(path, vRange),
                                                code = "html.unresolved-asset",
                                            ),
                                        )
                                    }
                                }
                            }
                            if (tailwindProfile.enabled && attr.nameLower == "class" && attr.tokens.size >= 2) {
                                out.addAll(TailwindCssIntelligence.detectConflicts(path, attr.tokens, tailwindProfile))
                            }
                        }
                    }
                    for (style in html.embeddedStyles) {
                        collectCssSemanticDiagnosticsLocked(path, style.stylesheet, customProps, out)
                    }
                    getFrameworkUnitLocked(path)?.let { unit ->
                        out.addAll(unit.diagnostics.filter { it.location?.path == path })
                    }
                }
                isCssPath(path) -> {
                    val css = getCssAstLocked(path) ?: continue
                    out.addAll(css.parseDiagnostics)
                    collectCssSemanticDiagnosticsLocked(path, css, customProps, out)
                }
                JsxCssReferenceScanner.isScriptPath(path) && tailwindProfile.enabled -> {
                    val jsx = getJsxAstLocked(path) ?: continue
                    for (group in jsx.classAttributeGroups) {
                        out.addAll(TailwindCssIntelligence.detectConflicts(path, group, tailwindProfile))
                    }
                }
            }
        }
        out
    }

    fun documentSymbols(relativePath: Path): List<StdioLspClient.LspDocumentSymbol> = synchronized(lock) {
        val norm = relativePath.normalize()
        when {
            isHtmlPath(norm) -> {
                val html = getHtmlAstLocked(norm) ?: return@synchronized emptyList()
                val fwSymbols = getFrameworkUnitLocked(norm)
                    ?.let { WebFrameworkComponentAnalyzer.renderFrameworkSymbols(it, norm) }
                    .orEmpty()
                val domSymbols = html.roots.map(::renderHtmlElementSymbol)
                val styleSymbols = html.embeddedStyles.flatMap { st ->
                    st.stylesheet.rules.map(::renderCssRuleSymbol)
                }
                fwSymbols + domSymbols + styleSymbols
            }
            isCssPath(norm) -> {
                val css = getCssAstLocked(norm) ?: return@synchronized emptyList()
                css.rules.map(::renderCssRuleSymbol)
            }
            else -> emptyList()
        }
    }

    fun workspaceSymbols(
        query: String,
        languageFilter: String? = null,
    ): List<StdioLspClient.LspWorkspaceSymbol> = synchronized(lock) {
        val needle = query.trim().lowercase()
        val results = ArrayList<StdioLspClient.LspWorkspaceSymbol>()

        for (path in documents.keys) {
            if (languageFilter != null && !matchesLanguageFilter(path, languageFilter) &&
                !(languageFilter in setOf("html", "css") && (isHtmlPath(path) || isCssPath(path)))
            ) {
                continue
            }
            if (isHtmlPath(path)) {
                val html = getHtmlAstLocked(path) ?: continue
                for (el in html.allElements) {
                    val idAttr = el.attributes.firstOrNull { it.nameLower == "id" && !it.value.isNullOrBlank() }
                    if (idAttr != null && idAttr.valueRange != null) {
                        val symName = "#${idAttr.value!!.trim()}"
                        if (needle.isEmpty() || symName.lowercase().contains(needle) || el.tagLower.contains(needle)) {
                            results.add(
                                StdioLspClient.LspWorkspaceSymbol(
                                    name = symName,
                                    kind = "property",
                                    containerName = "<${el.tagName}>",
                                    location = SourceLocation(path, idAttr.valueRange),
                                ),
                            )
                        }
                    }
                }
                for (style in html.embeddedStyles) {
                    collectCssWorkspaceSymbols(path, style.stylesheet, needle, results)
                }
                getFrameworkUnitLocked(path)?.let { unit ->
                    for (b in unit.bindings.values) {
                        if (b.file == path && (needle.isEmpty() || b.name.lowercase().contains(needle))) {
                            results.add(
                                StdioLspClient.LspWorkspaceSymbol(
                                    name = b.name,
                                    kind = if (b.kind in setOf("function", "method")) "function" else "variable",
                                    containerName = "${b.framework} (${ProtocolPath.serialize(path)})",
                                    location = SourceLocation(b.file, b.nameRange),
                                ),
                            )
                        }
                    }
                }
            } else if (isCssPath(path)) {
                val css = getCssAstLocked(path) ?: continue
                collectCssWorkspaceSymbols(path, css, needle, results)
            }
        }
        results.distinctBy {
            listOf(ProtocolPath.serialize(it.location.path), it.name, it.location.range.start.line, it.location.range.start.character)
        }.take(200)
    }

    fun definition(relativePath: Path, position: SourcePosition): List<SourceLocation> = synchronized(lock) {
        val norm = relativePath.normalize()
        val target = resolveCursorTargetLocked(norm, position) ?: return@synchronized emptyList()
        when (target.kind) {
            WebSymbolKind.ASSET_PATH -> {
                val asset = target.resolvedAssetPath ?: return@synchronized emptyList()
                listOf(SourceLocation(asset, SourceRange(SourcePosition(0, 0), SourcePosition(0, 0))))
            }
            WebSymbolKind.CUSTOM_PROPERTY -> {
                findCustomPropertyOccurrencesLocked(target.canonicalName)
                    .filter { it.isDeclaration }
                    .map { SourceLocation(it.file, it.range) }
            }
            WebSymbolKind.CSS_CLASS -> {
                findClassOccurrencesLocked(target.canonicalName, target.scopedModuleStylesheet)
                    .filter { it.isDeclaration }
                    .map { SourceLocation(it.file, it.range) }
            }
            WebSymbolKind.DOM_ID -> {
                val all = findIdOccurrencesLocked(target.canonicalName)
                val htmlDecls = all.filter { it.isDeclaration && !isCssPath(it.file) }
                val cssDecls = all.filter { it.isDeclaration && isCssPath(it.file) }
                val chosen = if (isCssPath(norm) && htmlDecls.isNotEmpty()) {
                    htmlDecls
                } else if (!isCssPath(norm) && htmlDecls.any { it.file == norm && TextLineIndex.contains(it.range, position) } && cssDecls.isNotEmpty()) {
                    cssDecls
                } else if (htmlDecls.isNotEmpty()) {
                    htmlDecls
                } else {
                    cssDecls
                }
                chosen.map { SourceLocation(it.file, it.range) }
            }
            WebSymbolKind.KEYFRAMES -> {
                findKeyframesOccurrencesLocked(target.canonicalName)
                    .filter { it.isDeclaration }
                    .map { SourceLocation(it.file, it.range) }
            }
            WebSymbolKind.FRAMEWORK_BINDING -> {
                occurrencesForTargetLocked(target)
                    .filter { it.isDeclaration }
                    .map { SourceLocation(it.file, it.range) }
            }
            WebSymbolKind.FRAMEWORK_COMPONENT -> {
                val asset = target.resolvedAssetPath
                if (asset != null) {
                    listOf(SourceLocation(asset, SourceRange(SourcePosition(0, 0), SourcePosition(0, 0))))
                } else {
                    occurrencesForTargetLocked(target)
                        .filter { it.isDeclaration }
                        .map { SourceLocation(it.file, it.range) }
                }
            }
        }
    }

    fun typeDefinition(relativePath: Path, position: SourcePosition): List<SourceLocation> =
        definition(relativePath, position)

    fun implementation(relativePath: Path, position: SourcePosition): List<SourceLocation> = synchronized(lock) {
        val norm = relativePath.normalize()
        val target = resolveCursorTargetLocked(norm, position) ?: return@synchronized emptyList()
        when (target.kind) {
            WebSymbolKind.CSS_CLASS -> {
                val all = findClassOccurrencesLocked(target.canonicalName, target.scopedModuleStylesheet)
                val consumers = if (isCssPath(norm)) all.filter { !it.isDeclaration } else all.filter { it.isDeclaration }
                (consumers.ifEmpty { all }).map { SourceLocation(it.file, it.range) }
            }
            WebSymbolKind.DOM_ID -> {
                val all = findIdOccurrencesLocked(target.canonicalName)
                val consumers = if (isCssPath(norm)) all.filter { !isCssPath(it.file) } else all.filter { isCssPath(it.file) }
                (consumers.ifEmpty { all }).map { SourceLocation(it.file, it.range) }
            }
            else -> references(norm, position, includeDeclaration = false)
        }
    }

    fun references(
        relativePath: Path,
        position: SourcePosition,
        includeDeclaration: Boolean,
    ): List<SourceLocation> = synchronized(lock) {
        val norm = relativePath.normalize()
        val target = resolveCursorTargetLocked(norm, position) ?: return@synchronized emptyList()
        val occurrences = occurrencesForTargetLocked(target)
        occurrences
            .filter { includeDeclaration || !it.isDeclaration }
            .map { SourceLocation(it.file, it.range) }
    }

    fun callHierarchy(
        relativePath: Path,
        position: SourcePosition,
        direction: String,
    ): StdioLspClient.LspCallHierarchyResult = synchronized(lock) {
        val norm = relativePath.normalize()
        val target = resolveCursorTargetLocked(norm, position)
        if (target != null && target.kind == WebSymbolKind.CUSTOM_PROPERTY) {
            val decls = findCustomPropertyOccurrencesLocked(target.canonicalName).filter { it.isDeclaration }
            val primary = decls.firstOrNull() ?: WebSymbolOccurrence(norm, target.tokenRange, true)
            val rootNode = StdioLspClient.LspCallHierarchyNode(
                name = target.canonicalName,
                kind = "variable",
                detail = primary.detail,
                file = primary.file,
                range = primary.range,
                selectionRange = primary.range,
            )
            val incoming = ArrayList<StdioLspClient.LspCallHierarchyEdge>()
            val outgoing = ArrayList<StdioLspClient.LspCallHierarchyEdge>()
            if (direction != "outgoing") {
                for ((file, css) in allStylesheetsLocked()) {
                    for (rule in css.allRules) {
                        for (decl in rule.declarations) {
                            val hits = decl.varReferences.filter { it.name == target.canonicalName }
                            if (hits.isNotEmpty()) {
                                val callerNode = StdioLspClient.LspCallHierarchyNode(
                                    name = "${rule.headerText} { ${decl.property} }",
                                    kind = if (decl.isCustomProperty) "variable" else "property",
                                    detail = ProtocolPath.serialize(file),
                                    file = file,
                                    range = decl.fullRange,
                                    selectionRange = decl.propertyRange,
                                )
                                incoming.add(StdioLspClient.LspCallHierarchyEdge(callerNode, hits.map { it.nameRange }))
                            }
                        }
                    }
                }
            }
            if (direction != "incoming") {
                for ((file, css) in allStylesheetsLocked()) {
                    for (decl in css.allDeclarations) {
                        if (decl.isCustomProperty && decl.property == target.canonicalName) {
                            for (ref in decl.varReferences) {
                                val calleeDecl = findCustomPropertyOccurrencesLocked(ref.name).firstOrNull { it.isDeclaration }
                                val calleeNode = StdioLspClient.LspCallHierarchyNode(
                                    name = ref.name,
                                    kind = "variable",
                                    detail = calleeDecl?.detail,
                                    file = calleeDecl?.file ?: file,
                                    range = calleeDecl?.range ?: ref.nameRange,
                                    selectionRange = calleeDecl?.range ?: ref.nameRange,
                                )
                                outgoing.add(StdioLspClient.LspCallHierarchyEdge(calleeNode, listOf(ref.nameRange)))
                            }
                        }
                    }
                }
            }
            return@synchronized StdioLspClient.LspCallHierarchyResult(rootNode, incoming, outgoing)
        }
        StdioLspClient.LspCallHierarchyResult(null, emptyList(), emptyList())
    }

    fun hover(relativePath: Path, position: SourcePosition): StdioLspClient.LspHoverResult? = synchronized(lock) {
        val norm = relativePath.normalize()
        val target = resolveCursorTargetLocked(norm, position)
        if (target == null) {
            if (isHtmlPath(norm)) {
                val html = getHtmlAstLocked(norm) ?: return@synchronized null
                val el = html.allElements.firstOrNull {
                    TextLineIndex.contains(it.tagNameRange, position) ||
                        (it.closeTagNameRange != null && TextLineIndex.contains(it.closeTagNameRange, position))
                }
                if (el != null) {
                    val idSuffix = el.attributes.firstOrNull { it.nameLower == "id" && !it.value.isNullOrBlank() }
                        ?.let { "#${it.value!!.trim()}" }.orEmpty()
                    val classSuffix = el.attributes.firstOrNull { it.nameLower == "class" }
                        ?.tokens?.joinToString("") { ".${it.value}" }.orEmpty()
                    return@synchronized StdioLspClient.LspHoverResult(
                        markdown = "**HTML Element** `<${el.tagName}>`${if (idSuffix.isNotEmpty() || classSuffix.isNotEmpty()) " (`${el.tagLower}$idSuffix$classSuffix`)" else ""}",
                        range = if (TextLineIndex.contains(el.tagNameRange, position)) el.tagNameRange else el.closeTagNameRange,
                    )
                }
            }
            return@synchronized null
        }

        val md = when (target.kind) {
            WebSymbolKind.CUSTOM_PROPERTY -> {
                val occs = findCustomPropertyOccurrencesLocked(target.canonicalName)
                val decls = occs.filter { it.isDeclaration }
                val usages = occs.count { !it.isDeclaration }
                if (decls.isEmpty()) {
                    "**CSS Custom Property** `${target.canonicalName}` *(unresolved in workspace)*"
                } else {
                    buildString {
                        append("**CSS Custom Property** `${target.canonicalName}`")
                        append(" — ").append(decls.size).append(" definition(s), ").append(usages).append(" `var()` usage(s)\n\n")
                        for (d in decls.take(5)) {
                            append("- `").append(ProtocolPath.serialize(d.file)).append("`: `")
                                .append(target.canonicalName).append(": ").append(d.detail ?: "").append("`\n")
                        }
                    }.trim()
                }
            }
            WebSymbolKind.CSS_CLASS -> {
                val occs = findClassOccurrencesLocked(target.canonicalName, target.scopedModuleStylesheet)
                val decls = occs.filter { it.isDeclaration }
                val usages = occs.filter { !it.isDeclaration }
                val twResolved = if (target.scopedModuleStylesheet == null) {
                    TailwindCssIntelligence.resolveUtility(target.canonicalName, tailwindProfileLocked())
                } else {
                    null
                }
                if (decls.isEmpty() && twResolved != null) {
                    twResolved.renderHoverMarkdown()
                } else {
                    buildString {
                        append("**CSS Class** `.${target.canonicalName}`")
                        if (target.scopedModuleStylesheet != null) {
                            append(" *(CSS Module `").append(ProtocolPath.serialize(target.scopedModuleStylesheet)).append("`)*")
                        }
                        append(" — ").append(decls.size).append(" rule(s), ").append(usages.size).append(" DOM/JSX reference(s)\n\n")
                        for (d in decls.take(4)) {
                            append("```css\n/* ").append(ProtocolPath.serialize(d.file)).append(" */\n")
                                .append(d.detail ?: ".${target.canonicalName} { ... }").append("\n```\n")
                        }
                        if (twResolved != null) {
                            append("\n").append(twResolved.renderHoverMarkdown())
                        }
                    }.trim()
                }
            }
            WebSymbolKind.DOM_ID -> {
                val occs = findIdOccurrencesLocked(target.canonicalName)
                val htmlDecls = occs.filter { it.isDeclaration && !isCssPath(it.file) }
                val cssRules = occs.filter { isCssPath(it.file) }
                buildString {
                    append("**DOM / CSS ID** `#${target.canonicalName}` — ")
                        .append(htmlDecls.size).append(" element declaration(s), ")
                        .append(cssRules.size).append(" CSS rule(s), ")
                        .append(occs.count { !it.isDeclaration }).append(" reference(s)")
                    for (d in (htmlDecls + cssRules).take(4)) {
                        append("\n- `").append(ProtocolPath.serialize(d.file)).append("`")
                        if (!d.detail.isNullOrBlank()) append(": `").append(d.detail).append("`")
                    }
                }.trim()
            }
            WebSymbolKind.KEYFRAMES -> {
                val occs = findKeyframesOccurrencesLocked(target.canonicalName)
                "**CSS `@keyframes` Animation** `${target.canonicalName}` — " +
                    "${occs.count { it.isDeclaration }} definition(s), ${occs.count { !it.isDeclaration }} `animation` reference(s)"
            }
            WebSymbolKind.ASSET_PATH -> {
                val resolved = target.resolvedAssetPath
                if (resolved != null) {
                    "**Workspace Asset** `${ProtocolPath.serialize(resolved)}`"
                } else {
                    "**Unresolved Asset Path**"
                }
            }
            WebSymbolKind.FRAMEWORK_BINDING -> {
                val scopeFile = target.frameworkScopeFile ?: norm
                val unit = getFrameworkUnitLocked(scopeFile)
                val decl = unit?.bindings?.get(target.canonicalName)
                val refsCount = unit?.references?.count { !it.isComponentTag && it.name == target.canonicalName } ?: 0
                if (decl != null) {
                    buildString {
                        append("**").append(decl.framework).append(' ')
                            .append(decl.kind.replaceFirstChar(Char::uppercase))
                            .append("** `").append(decl.name).append("` (`")
                            .append(ProtocolPath.serialize(decl.file)).append("`) — ")
                            .append(refsCount).append(" reference(s)\n\n```ts\n")
                            .append(decl.detail).append("\n```")
                    }
                } else {
                    "**Framework Binding** `${target.canonicalName}`"
                }
            }
            WebSymbolKind.FRAMEWORK_COMPONENT -> {
                val scopeFile = target.frameworkScopeFile ?: norm
                val unit = getFrameworkUnitLocked(scopeFile)
                val imp = unit?.componentImports?.get(target.canonicalName)
                val resolvedNote = target.resolvedAssetPath?.let { " (`${ProtocolPath.serialize(it)}`)" }.orEmpty()
                if (imp != null) {
                    "**${imp.framework} Component** `<${imp.localName}>` — imported from `${imp.rawSpecifier}`$resolvedNote"
                } else {
                    "**Component** `<${target.canonicalName}>`$resolvedNote"
                }
            }
        }
        StdioLspClient.LspHoverResult(markdown = md, range = target.tokenRange)
    }

    fun completion(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String?,
    ): StdioLspClient.LspCompletionResult = synchronized(lock) {
        val _unused = triggerCharacter
        val norm = relativePath.normalize()
        val text = documents[norm] ?: return@synchronized StdioLspClient.LspCompletionResult(false, emptyList())
        val idx = TextLineIndex(text)
        val cursorOffset = idx.offsetAt(position)
        val lineStart = idx.offsetAt(SourcePosition(position.line, 0))
        val linePrefix = text.substring(lineStart, cursorOffset)

        val items = when {
            isCssPath(norm) -> cssCompletionsLocked(norm, linePrefix)
            isHtmlPath(norm) -> {
                val html = getHtmlAstLocked(norm)
                val inEmbeddedStyle = html?.embeddedStyles?.any {
                    cursorOffset >= it.contentStartOffset && cursorOffset <= it.contentEndOffset
                } == true
                if (inEmbeddedStyle) cssCompletionsLocked(norm, linePrefix) else htmlCompletionsLocked(norm, linePrefix)
            }
            JsxCssReferenceScanner.isScriptPath(norm) -> jsxCompletionsLocked(norm, cursorOffset, linePrefix)
            else -> emptyList()
        }
        StdioLspClient.LspCompletionResult(isIncomplete = false, items = items)
    }

    fun signatureHelp(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String?,
    ): StdioLspClient.LspSignatureHelpResult? = synchronized(lock) {
        val _unused = triggerCharacter
        val norm = relativePath.normalize()
        if (!isCssPath(norm) && !isHtmlPath(norm)) return@synchronized null
        val text = documents[norm] ?: return@synchronized null
        val idx = TextLineIndex(text)
        val offset = idx.offsetAt(position)
        val lineStart = idx.offsetAt(SourcePosition(position.line, 0))
        val prefix = text.substring(lineStart, offset)

        val callMatch = findEnclosingCssFunctionCall(prefix) ?: return@synchronized null
        val (fnName, commaCount) = callMatch
        val sig = CSS_FUNCTION_SIGNATURES[fnName.lowercase()] ?: return@synchronized null
        StdioLspClient.LspSignatureHelpResult(
            activeSignature = 0,
            activeParameter = commaCount.coerceIn(0, (sig.parameters.size - 1).coerceAtLeast(0)),
            signatures = listOf(sig),
        )
    }

    fun codeActions(
        relativePath: Path,
        range: SourceRange,
        diagnostics: List<StdioLspClient.LspDiagnosticInput>,
        only: List<String>? = null,
    ): List<StdioLspClient.LspCodeAction> = synchronized(lock) {
        val _unused = diagnostics
        val norm = relativePath.normalize()
        val text = documents[norm] ?: return@synchronized emptyList()
        val actions = ArrayList<StdioLspClient.LspCodeAction>()

        if (isHtmlPath(norm)) {
            val html = getHtmlAstLocked(norm) ?: return@synchronized emptyList()
            for (el in html.allElements) {
                if (el.tagLower == "img" && el.attributes.none { it.nameLower in HtmlSemanticParser.ALT_ATTRIBUTE_NAMES } &&
                    rangesTouch(el.openTagRange, range)
                ) {
                    val openEndOffset = html.lineIndex.offsetAt(el.openTagRange.end)
                    val insertOffset = if (el.selfClosing && openEndOffset >= 2) openEndOffset - 2 else (openEndOffset - 1).coerceAtLeast(0)
                    val insertPos = html.lineIndex.positionAt(insertOffset)
                    actions.add(
                        StdioLspClient.LspCodeAction(
                            title = "Add empty alt=\"\" attribute to <img>",
                            kind = "quickfix",
                            isPreferred = true,
                            edits = listOf(
                                StdioLspClient.LspFileTextEdits(
                                    path = norm,
                                    edits = listOf(TextEdit(SourceRange(insertPos, insertPos), " alt=\"\"")),
                                ),
                            ),
                        ),
                    )
                }
            }
        } else if (isCssPath(norm)) {
            val css = getCssAstLocked(norm) ?: return@synchronized emptyList()
            val allowRefactor = only == null || only.any { it == "refactor" || it.startsWith("refactor.") }
            if (allowRefactor) {
                val decl = css.allDeclarations.firstOrNull {
                    !it.isCustomProperty && !it.value.startsWith("var(") && rangesTouch(it.fullRange, range)
                }
                if (decl != null && decl.value.isNotBlank()) {
                    val tokenName = "--extracted-${decl.propertyLower.replace(Regex("""[^a-z0-9-]+"""), "-").trim('-')}"
                    val extractEdits = buildCssCustomPropertyExtractEdits(css, text, decl.valueRange, decl.value, tokenName)
                    if (extractEdits != null) {
                        actions.add(
                            StdioLspClient.LspCodeAction(
                                title = "Extract '${decl.value}' to :root custom property '$tokenName'",
                                kind = "refactor.extract",
                                isPreferred = false,
                                edits = listOf(StdioLspClient.LspFileTextEdits(norm, extractEdits)),
                            ),
                        )
                    }
                }
            }
            val allowOrganize = only == null || only.any { it == "source" || it.startsWith("source.") }
            if (allowOrganize) {
                val organized = WebFormatters.organizeCssImports(norm, text)
                if (organized != null && organized != text) {
                    val endPos = css.lineIndex.positionAt(text.length)
                    actions.add(
                        StdioLspClient.LspCodeAction(
                            title = "Organize CSS @import directives",
                            kind = "source.organizeImports",
                            isPreferred = true,
                            edits = listOf(
                                StdioLspClient.LspFileTextEdits(
                                    norm,
                                    listOf(TextEdit(SourceRange(SourcePosition(0, 0), endPos), organized)),
                                ),
                            ),
                        ),
                    )
                }
            }
        }
        actions
    }

    fun resolveCursorTargetForRefactoring(
        relativePath: Path,
        position: SourcePosition,
    ): Pair<WebCursorTarget, List<WebSymbolOccurrence>>? = synchronized(lock) {
        val norm = relativePath.normalize()
        val target = resolveCursorTargetLocked(norm, position) ?: return@synchronized null
        if (target.kind == WebSymbolKind.ASSET_PATH) return@synchronized null
        target to occurrencesForTargetLocked(target)
    }

    // ── internal indexing helpers ─────────────────────────────────────────────

    private fun resolveCursorTargetLocked(path: Path, pos: SourcePosition): WebCursorTarget? {
        if (isHtmlPath(path)) {
            val html = getHtmlAstLocked(path) ?: return null
            for (style in html.embeddedStyles) {
                val hit = resolveCssCursorTargetLocked(path, style.stylesheet, pos)
                if (hit != null) return hit
            }
            val fwTarget = resolveFrameworkCursorTargetLocked(path, pos)
            if (fwTarget != null) return fwTarget
            for (el in html.allElements) {
                for (attr in el.attributes) {
                    val vRange = attr.valueRange ?: continue
                    if (!TextLineIndex.contains(vRange, pos)) continue
                    when {
                        attr.nameLower == "class" -> {
                            val tok = attr.tokens.firstOrNull { TextLineIndex.contains(it.range, pos) } ?: continue
                            return WebCursorTarget(WebSymbolKind.CSS_CLASS, tok.value, tok.range)
                        }
                        attr.nameLower == "id" -> {
                            val tok = attr.tokens.firstOrNull { TextLineIndex.contains(it.range, pos) } ?: continue
                            return WebCursorTarget(WebSymbolKind.DOM_ID, tok.value, tok.range)
                        }
                        attr.nameLower in HtmlSemanticParser.ID_REFERENCE_ATTRIBUTES -> {
                            val tok = attr.tokens.firstOrNull { TextLineIndex.contains(it.range, pos) } ?: continue
                            return WebCursorTarget(WebSymbolKind.DOM_ID, tok.value, tok.range)
                        }
                        attr.nameLower == "href" && attr.value?.trim()?.startsWith("#") == true -> {
                            val raw = attr.value.trim().removePrefix("#")
                            if (raw.isNotEmpty()) {
                                val startOffset = html.lineIndex.offsetAt(vRange.start) + attr.value.indexOf('#') + 1
                                val idRange = html.lineIndex.range(startOffset, startOffset + raw.length)
                                return WebCursorTarget(WebSymbolKind.DOM_ID, raw, idRange)
                            }
                        }
                        (el.tagLower to attr.nameLower) in HtmlSemanticParser.ASSET_ATTRIBUTES -> {
                            val raw = attr.value ?: continue
                            if (HtmlSemanticParser.isLocalWorkspaceAssetReference(raw)) {
                                val resolved = resolveRelativeAssetLocked(path, raw)
                                if (resolved != null) {
                                    return WebCursorTarget(WebSymbolKind.ASSET_PATH, raw, vRange, resolvedAssetPath = resolved)
                                }
                            }
                        }
                    }
                }
            }
            return null
        }

        if (isCssPath(path)) {
            val css = getCssAstLocked(path) ?: return null
            return resolveCssCursorTargetLocked(path, css, pos)
        }

        if (JsxCssReferenceScanner.isScriptPath(path)) {
            if (WebFrameworkComponentAnalyzer.isAngularComponentScript(path)) {
                val ngTarget = resolveFrameworkCursorTargetLocked(path, pos)
                if (ngTarget != null) return ngTarget
            }
            val jsx = getJsxAstLocked(path) ?: return null
            for (tok in jsx.classTokens) {
                if (TextLineIndex.contains(tok.range, pos)) {
                    return WebCursorTarget(WebSymbolKind.CSS_CLASS, tok.value, tok.range)
                }
            }
            for (tok in jsx.idDeclarations + jsx.idReferences) {
                if (TextLineIndex.contains(tok.range, pos)) {
                    return WebCursorTarget(WebSymbolKind.DOM_ID, tok.value, tok.range)
                }
            }
            for (imp in jsx.cssModuleImports.values) {
                if (TextLineIndex.contains(imp.specifierRange, pos)) {
                    val resolved = resolveRelativeAssetLocked(path, imp.rawSpecifier)
                    if (resolved != null) {
                        return WebCursorTarget(WebSymbolKind.ASSET_PATH, imp.rawSpecifier, imp.specifierRange, resolvedAssetPath = resolved)
                    }
                }
            }
            for (imp in jsx.stylesheetImports) {
                if (TextLineIndex.contains(imp.pathRange, pos)) {
                    val resolved = resolveRelativeAssetLocked(path, imp.rawPath)
                    if (resolved != null) {
                        return WebCursorTarget(WebSymbolKind.ASSET_PATH, imp.rawPath, imp.pathRange, resolvedAssetPath = resolved)
                    }
                }
            }
            for (acc in jsx.moduleAccesses) {
                if (TextLineIndex.contains(acc.memberRange, pos)) {
                    val binding = jsx.cssModuleImports[acc.localAlias] ?: continue
                    val modCssPath = resolveRelativeAssetLocked(path, binding.rawSpecifier) ?: continue
                    val canonicalClass = resolveModuleClassNameLocked(modCssPath, acc.memberName)
                    return WebCursorTarget(
                        kind = WebSymbolKind.CSS_CLASS,
                        canonicalName = canonicalClass,
                        tokenRange = acc.memberRange,
                        scopedModuleStylesheet = modCssPath,
                    )
                }
            }
        }
        return null
    }

    private fun resolveCssCursorTargetLocked(
        path: Path,
        css: CssStylesheetAst,
        pos: SourcePosition,
    ): WebCursorTarget? {
        val scopedModule = path.takeIf { isCssModulePath(it) }
        for (rule in css.allRules) {
            val imp = rule.importAsset
            if (imp != null && TextLineIndex.contains(imp.pathRange, pos)) {
                val resolved = resolveRelativeAssetLocked(path, imp.rawPath)
                if (resolved != null) {
                    return WebCursorTarget(WebSymbolKind.ASSET_PATH, imp.rawPath, imp.pathRange, resolvedAssetPath = resolved)
                }
            }
            for (tok in rule.selectorTokens) {
                if (TextLineIndex.contains(tok.fullTokenRange, pos)) {
                    return when (tok.kind) {
                        CssSelectorTokenKind.CLASS -> WebCursorTarget(
                            kind = WebSymbolKind.CSS_CLASS,
                            canonicalName = tok.name,
                            tokenRange = tok.nameRange,
                            scopedModuleStylesheet = scopedModule,
                        )
                        CssSelectorTokenKind.ID -> WebCursorTarget(WebSymbolKind.DOM_ID, tok.name, tok.nameRange)
                        CssSelectorTokenKind.KEYFRAMES -> WebCursorTarget(WebSymbolKind.KEYFRAMES, tok.name, tok.nameRange)
                    }
                }
            }
        }
        for (decl in css.allDeclarations) {
            if (decl.isCustomProperty && TextLineIndex.contains(decl.propertyRange, pos)) {
                return WebCursorTarget(WebSymbolKind.CUSTOM_PROPERTY, decl.property, decl.propertyRange)
            }
            for (vRef in decl.varReferences) {
                if (TextLineIndex.contains(vRef.nameRange, pos)) {
                    return WebCursorTarget(WebSymbolKind.CUSTOM_PROPERTY, vRef.name, vRef.nameRange)
                }
            }
            for (uRef in decl.urlReferences) {
                if (TextLineIndex.contains(uRef.pathRange, pos)) {
                    val resolved = resolveRelativeAssetLocked(path, uRef.rawPath)
                    if (resolved != null) {
                        return WebCursorTarget(WebSymbolKind.ASSET_PATH, uRef.rawPath, uRef.pathRange, resolvedAssetPath = resolved)
                    }
                }
            }
            for (ident in decl.valueIdents) {
                if (TextLineIndex.contains(ident.range, pos)) {
                    return WebCursorTarget(WebSymbolKind.KEYFRAMES, ident.name, ident.range)
                }
            }
        }
        return null
    }

    private fun occurrencesForTargetLocked(target: WebCursorTarget): List<WebSymbolOccurrence> = when (target.kind) {
        WebSymbolKind.CUSTOM_PROPERTY -> findCustomPropertyOccurrencesLocked(target.canonicalName)
        WebSymbolKind.CSS_CLASS -> findClassOccurrencesLocked(target.canonicalName, target.scopedModuleStylesheet)
        WebSymbolKind.DOM_ID -> findIdOccurrencesLocked(target.canonicalName)
        WebSymbolKind.KEYFRAMES -> findKeyframesOccurrencesLocked(target.canonicalName)
        WebSymbolKind.ASSET_PATH -> emptyList()
        WebSymbolKind.FRAMEWORK_BINDING -> findFrameworkBindingOccurrencesLocked(target)
        WebSymbolKind.FRAMEWORK_COMPONENT -> findFrameworkComponentOccurrencesLocked(target)
    }

    private fun resolveFrameworkCursorTargetLocked(path: Path, pos: SourcePosition): WebCursorTarget? {
        val unit = getFrameworkUnitLocked(path) ?: return null
        for (link in unit.assetLinks) {
            if (TextLineIndex.contains(link.pathRange, pos)) {
                val resolved = resolveRelativeAssetLocked(path, link.rawPath)
                if (resolved != null) {
                    return WebCursorTarget(
                        kind = WebSymbolKind.ASSET_PATH,
                        canonicalName = link.rawPath,
                        tokenRange = link.pathRange,
                        resolvedAssetPath = resolved,
                    )
                }
            }
        }
        for (imp in unit.componentImports.values) {
            if (imp.file == path && TextLineIndex.contains(imp.specifierRange, pos)) {
                val resolved = resolveRelativeAssetLocked(imp.file, imp.rawSpecifier)
                if (resolved != null) {
                    return WebCursorTarget(
                        kind = WebSymbolKind.ASSET_PATH,
                        canonicalName = imp.rawSpecifier,
                        tokenRange = imp.specifierRange,
                        resolvedAssetPath = resolved,
                    )
                }
            }
            if (imp.file == path && TextLineIndex.contains(imp.nameRange, pos)) {
                return WebCursorTarget(
                    kind = WebSymbolKind.FRAMEWORK_COMPONENT,
                    canonicalName = imp.localName,
                    tokenRange = imp.nameRange,
                    resolvedAssetPath = resolveRelativeAssetLocked(imp.file, imp.rawSpecifier),
                    frameworkScopeFile = unit.scopeFile,
                )
            }
        }
        for (decl in unit.bindings.values) {
            if (decl.file == path && TextLineIndex.contains(decl.nameRange, pos)) {
                return WebCursorTarget(
                    kind = WebSymbolKind.FRAMEWORK_BINDING,
                    canonicalName = decl.name,
                    tokenRange = decl.nameRange,
                    frameworkScopeFile = unit.scopeFile,
                )
            }
        }
        for (ref in unit.references) {
            if (ref.file == path && TextLineIndex.contains(ref.range, pos)) {
                if (ref.isComponentTag) {
                    val imp = unit.componentImports[ref.name]
                    return WebCursorTarget(
                        kind = WebSymbolKind.FRAMEWORK_COMPONENT,
                        canonicalName = ref.name,
                        tokenRange = ref.range,
                        resolvedAssetPath = imp?.let { resolveRelativeAssetLocked(it.file, it.rawSpecifier) },
                        frameworkScopeFile = unit.scopeFile,
                    )
                }
                return WebCursorTarget(
                    kind = WebSymbolKind.FRAMEWORK_BINDING,
                    canonicalName = ref.name,
                    tokenRange = ref.range,
                    frameworkScopeFile = unit.scopeFile,
                )
            }
        }
        return null
    }

    private fun findFrameworkBindingOccurrencesLocked(target: WebCursorTarget): List<WebSymbolOccurrence> {
        val scope = target.frameworkScopeFile ?: return emptyList()
        val unit = getFrameworkUnitLocked(scope) ?: return emptyList()
        val out = ArrayList<WebSymbolOccurrence>()
        val decl = unit.bindings[target.canonicalName]
        if (decl != null) {
            out.add(WebSymbolOccurrence(decl.file, decl.nameRange, isDeclaration = true, detail = decl.detail))
        }
        for (ref in unit.references) {
            if (!ref.isComponentTag && ref.name == target.canonicalName) {
                out.add(
                    WebSymbolOccurrence(
                        file = ref.file,
                        range = ref.range,
                        isDeclaration = false,
                        svelteShorthandPropName = if (ref.svelteShorthandAttrRange != null) ref.name else null,
                        svelteShorthandFullRange = ref.svelteShorthandAttrRange,
                    ),
                )
            }
        }
        return out
    }

    private fun findFrameworkComponentOccurrencesLocked(target: WebCursorTarget): List<WebSymbolOccurrence> {
        val scope = target.frameworkScopeFile ?: return emptyList()
        val unit = getFrameworkUnitLocked(scope) ?: return emptyList()
        val out = ArrayList<WebSymbolOccurrence>()
        val imp = unit.componentImports[target.canonicalName]
        if (imp != null) {
            out.add(WebSymbolOccurrence(imp.file, imp.nameRange, isDeclaration = true, detail = imp.rawSpecifier))
        }
        for (ref in unit.references) {
            if (ref.isComponentTag && ref.name == target.canonicalName) {
                out.add(
                    WebSymbolOccurrence(
                        file = ref.file,
                        range = ref.range,
                        isDeclaration = false,
                        isKebabComponentTag = ref.isKebabComponentTag,
                    ),
                )
            }
        }
        return out
    }

    fun hasAngularCompanionTemplate(scriptPath: Path): Boolean = synchronized(lock) {
        val tpl = WebFrameworkComponentAnalyzer.companionAngularTemplate(scriptPath.normalize()) ?: return@synchronized false
        tpl in documents
    }

    private fun findCustomPropertyOccurrencesLocked(propName: String): List<WebSymbolOccurrence> {
        val out = ArrayList<WebSymbolOccurrence>()
        for ((file, css) in allStylesheetsLocked()) {
            for (decl in css.allDeclarations) {
                if (decl.isCustomProperty && decl.property == propName) {
                    out.add(WebSymbolOccurrence(file, decl.propertyRange, isDeclaration = true, detail = decl.value))
                }
                for (ref in decl.varReferences) {
                    if (ref.name == propName) {
                        out.add(WebSymbolOccurrence(file, ref.nameRange, isDeclaration = false))
                    }
                }
            }
        }
        return out
    }

    private fun findClassOccurrencesLocked(
        className: String,
        scopedModuleStylesheet: Path?,
    ): List<WebSymbolOccurrence> {
        val out = ArrayList<WebSymbolOccurrence>()
        if (scopedModuleStylesheet != null) {
            val css = getCssAstLocked(scopedModuleStylesheet)
            if (css != null) {
                collectCssClassDeclarations(scopedModuleStylesheet, css, className, out)
            }
            val camelAlias = JsxCssReferenceScanner.kebabToCamel(className)
            for (path in documents.keys) {
                if (!JsxCssReferenceScanner.isScriptPath(path)) continue
                val jsx = getJsxAstLocked(path) ?: continue
                for (acc in jsx.moduleAccesses) {
                    val binding = jsx.cssModuleImports[acc.localAlias] ?: continue
                    val resolved = resolveRelativeAssetLocked(path, binding.rawSpecifier) ?: continue
                    if (resolved == scopedModuleStylesheet &&
                        (acc.memberName == className || (acc.accessKind == CssModuleAccessKind.DOT && acc.memberName == camelAlias))
                    ) {
                        out.add(
                            WebSymbolOccurrence(
                                file = path,
                                range = acc.memberRange,
                                isDeclaration = false,
                                cssModuleAccess = acc,
                            ),
                        )
                    }
                }
            }
            return out
        }

        for ((file, css) in allStylesheetsLocked()) {
            if (isCssModulePath(file)) continue
            collectCssClassDeclarations(file, css, className, out)
        }
        for (path in documents.keys) {
            if (isHtmlPath(path)) {
                val html = getHtmlAstLocked(path) ?: continue
                for (el in html.allElements) {
                    for (attr in el.attributes) {
                        if (attr.nameLower == "class") {
                            for (tok in attr.tokens) {
                                if (tok.value == className) {
                                    out.add(WebSymbolOccurrence(path, tok.range, isDeclaration = false))
                                }
                            }
                        }
                    }
                }
            } else if (JsxCssReferenceScanner.isScriptPath(path)) {
                val jsx = getJsxAstLocked(path) ?: continue
                for (tok in jsx.classTokens) {
                    if (tok.value == className) {
                        out.add(WebSymbolOccurrence(path, tok.range, isDeclaration = false))
                    }
                }
            }
        }
        return out
    }

    private fun collectCssClassDeclarations(
        file: Path,
        css: CssStylesheetAst,
        className: String,
        out: MutableList<WebSymbolOccurrence>,
    ) {
        for (rule in css.allRules) {
            for (tok in rule.selectorTokens) {
                if (tok.kind == CssSelectorTokenKind.CLASS && tok.name == className) {
                    val previewDecls = rule.declarations.take(4).joinToString("; ") { "${it.property}: ${it.value}" }
                    val snippet = if (previewDecls.isNotEmpty()) "${rule.headerText} { $previewDecls; }" else "${rule.headerText} {}"
                    out.add(WebSymbolOccurrence(file, tok.nameRange, isDeclaration = true, detail = snippet))
                }
            }
        }
    }

    private fun findIdOccurrencesLocked(idName: String): List<WebSymbolOccurrence> {
        val out = ArrayList<WebSymbolOccurrence>()
        for (path in documents.keys) {
            if (isHtmlPath(path)) {
                val html = getHtmlAstLocked(path) ?: continue
                for (el in html.allElements) {
                    for (attr in el.attributes) {
                        val vRange = attr.valueRange ?: continue
                        when {
                            attr.nameLower == "id" -> {
                                for (tok in attr.tokens) {
                                    if (tok.value == idName) {
                                        out.add(WebSymbolOccurrence(path, tok.range, isDeclaration = true, detail = "<${el.tagName} id=\"$idName\">"))
                                    }
                                }
                            }
                            attr.nameLower in HtmlSemanticParser.ID_REFERENCE_ATTRIBUTES -> {
                                for (tok in attr.tokens) {
                                    if (tok.value == idName) {
                                        out.add(WebSymbolOccurrence(path, tok.range, isDeclaration = false))
                                    }
                                }
                            }
                            attr.nameLower == "href" && attr.value?.trim() == "#$idName" -> {
                                val startOffset = html.lineIndex.offsetAt(vRange.start) + attr.value.indexOf('#') + 1
                                val r = html.lineIndex.range(startOffset, startOffset + idName.length)
                                out.add(WebSymbolOccurrence(path, r, isDeclaration = false))
                            }
                        }
                    }
                }
            } else if (JsxCssReferenceScanner.isScriptPath(path)) {
                val jsx = getJsxAstLocked(path) ?: continue
                for (tok in jsx.idDeclarations) {
                    if (tok.value == idName) {
                        out.add(WebSymbolOccurrence(path, tok.range, isDeclaration = true, detail = "id=\"$idName\""))
                    }
                }
                for (tok in jsx.idReferences) {
                    if (tok.value == idName) {
                        out.add(WebSymbolOccurrence(path, tok.range, isDeclaration = false))
                    }
                }
            }
        }
        for ((file, css) in allStylesheetsLocked()) {
            for (rule in css.allRules) {
                for (tok in rule.selectorTokens) {
                    if (tok.kind == CssSelectorTokenKind.ID && tok.name == idName) {
                        val previewDecls = rule.declarations.take(3).joinToString("; ") { "${it.property}: ${it.value}" }
                        out.add(
                            WebSymbolOccurrence(
                                file = file,
                                range = tok.nameRange,
                                isDeclaration = true,
                                detail = if (previewDecls.isNotEmpty()) "${rule.headerText} { $previewDecls; }" else "${rule.headerText} {}",
                            ),
                        )
                    }
                }
            }
        }
        return out
    }

    private fun findKeyframesOccurrencesLocked(animName: String): List<WebSymbolOccurrence> {
        val out = ArrayList<WebSymbolOccurrence>()
        for ((file, css) in allStylesheetsLocked()) {
            for (rule in css.allRules) {
                for (tok in rule.selectorTokens) {
                    if (tok.kind == CssSelectorTokenKind.KEYFRAMES && tok.name == animName) {
                        out.add(WebSymbolOccurrence(file, tok.nameRange, isDeclaration = true, detail = rule.headerText))
                    }
                }
            }
            for (decl in css.allDeclarations) {
                for (ident in decl.valueIdents) {
                    if (ident.name == animName) {
                        out.add(WebSymbolOccurrence(file, ident.range, isDeclaration = false))
                    }
                }
            }
        }
        return out
    }

    private fun resolveModuleClassNameLocked(moduleCssPath: Path, memberName: String): String {
        val css = getCssAstLocked(moduleCssPath) ?: return memberName
        val declared = css.allRules.flatMap { it.selectorTokens }
            .filter { it.kind == CssSelectorTokenKind.CLASS }
            .map { it.name }
            .toSet()
        if (memberName in declared) return memberName
        val kebab = JsxCssReferenceScanner.camelToKebab(memberName)
        if (kebab in declared) return kebab
        return memberName
    }

    private fun collectCssSemanticDiagnosticsLocked(
        path: Path,
        css: CssStylesheetAst,
        declaredCustomProperties: Set<String>,
        out: MutableList<Diagnostic>,
    ) {
        for (rule in css.allRules) {
            val imp = rule.importAsset
            val isPackageCssImport = imp != null && (
                imp.rawPath == "tailwindcss" ||
                    imp.rawPath.startsWith("tailwindcss/") ||
                    imp.rawPath.startsWith("@tailwindcss/") ||
                    imp.rawPath.startsWith("~")
                )
            if (imp != null && !isPackageCssImport && HtmlSemanticParser.isLocalWorkspaceAssetReference(imp.rawPath)) {
                if (resolveRelativeAssetLocked(path, imp.rawPath) == null) {
                    out.add(
                        Diagnostic(
                            message = "Imported stylesheet '${imp.rawPath}' was not found in workspace",
                            severity = Diagnostic.Severity.WARNING,
                            location = SourceLocation(path, imp.pathRange),
                            code = "css.unresolved-asset",
                        ),
                    )
                }
            }
        }
        for (decl in css.allDeclarations) {
            for (vRef in decl.varReferences) {
                if (!vRef.hasFallback && vRef.name !in declaredCustomProperties) {
                    out.add(
                        Diagnostic(
                            message = "CSS custom property '${vRef.name}' is not declared in workspace stylesheets",
                            severity = Diagnostic.Severity.WARNING,
                            location = SourceLocation(path, vRef.nameRange),
                            code = "css.unresolved-custom-property",
                        ),
                    )
                }
            }
            for (uRef in decl.urlReferences) {
                if (HtmlSemanticParser.isLocalWorkspaceAssetReference(uRef.rawPath)) {
                    if (resolveRelativeAssetLocked(path, uRef.rawPath) == null) {
                        out.add(
                            Diagnostic(
                                message = "Referenced CSS asset '${uRef.rawPath}' was not found in workspace",
                                severity = Diagnostic.Severity.WARNING,
                                location = SourceLocation(path, uRef.pathRange),
                                code = "css.unresolved-asset",
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun cssCompletionsLocked(
        currentFile: Path,
        linePrefix: String,
    ): List<StdioLspClient.LspCompletionItem> {
        val customProps = collectDeclaredCustomPropertiesLocked()
        val trimmed = linePrefix.trimStart()
        val insideVar = Regex("""var\(\s*(--[A-Za-z0-9_-]*)?$""").find(linePrefix) != null
        val typingCustomProp = Regex("""(:|\s|^)(--[A-Za-z0-9_-]*)$""").find(linePrefix) != null

        if (insideVar || typingCustomProp) {
            return customProps.entries.sortedBy { it.key }.map { (name, pair) ->
                val (file, value) = pair
                StdioLspClient.LspCompletionItem(
                    label = name,
                    kind = "variable",
                    detail = "$value (${ProtocolPath.serialize(file)})",
                    documentation = "CSS custom property `$name: $value`",
                    insertText = name,
                    filterText = name,
                    sortText = "0_$name",
                    replaceRange = null,
                )
            }
        }

        if (Regex("""@[A-Za-z-]*import\s+['"][^'"]*$""").containsMatchIn(linePrefix)) {
            return workspaceAssetCompletionsLocked(currentFile, setOf("css", "scss", "less"))
        }

        if (!linePrefix.contains(':') || trimmed.startsWith(".") || trimmed.startsWith("#")) {
            if (linePrefix.endsWith(".") || Regex("""\.[A-Za-z0-9_-]*$""").containsMatchIn(trimmed)) {
                val domClasses = collectReferencedDomClassesLocked()
                return domClasses.sorted().map { cls ->
                    StdioLspClient.LspCompletionItem(
                        label = cls,
                        kind = "class",
                        detail = "DOM / JSX class",
                        documentation = "Selector for `.$cls`",
                        insertText = cls,
                        filterText = cls,
                        sortText = "0_$cls",
                        replaceRange = null,
                    )
                }
            }
            if (linePrefix.endsWith("#") || Regex("""#[A-Za-z0-9_-]*$""").containsMatchIn(trimmed)) {
                val domIds = collectDeclaredDomIdsLocked()
                return domIds.keys.sorted().map { id ->
                    StdioLspClient.LspCompletionItem(
                        label = id,
                        kind = "property",
                        detail = ProtocolPath.serialize(domIds.getValue(id)),
                        documentation = "Selector for `#$id`",
                        insertText = id,
                        filterText = id,
                        sortText = "0_$id",
                        replaceRange = null,
                    )
                }
            }
        }

        if (linePrefix.contains(':')) {
            val varItems = customProps.entries.sortedBy { it.key }.map { (name, pair) ->
                val (file, value) = pair
                StdioLspClient.LspCompletionItem(
                    label = "var($name)",
                    kind = "variable",
                    detail = "$value (${ProtocolPath.serialize(file)})",
                    documentation = "Insert `var($name)`",
                    insertText = "var($name)",
                    filterText = "var($name) $name",
                    sortText = "0_$name",
                    replaceRange = null,
                )
            }
            return varItems
        }

        return STANDARD_CSS_PROPERTIES.map { prop ->
            StdioLspClient.LspCompletionItem(
                label = prop,
                kind = "property",
                detail = "CSS property",
                documentation = null,
                insertText = prop,
                filterText = prop,
                sortText = "1_$prop",
                replaceRange = null,
            )
        }
    }

    private fun htmlCompletionsLocked(
        currentFile: Path,
        linePrefix: String,
    ): List<StdioLspClient.LspCompletionItem> {
        if (Regex("""\bclass\s*=\s*['"][^'"]*$""").containsMatchIn(linePrefix)) {
            return globalCssClassCompletionsLocked() + TailwindCssIntelligence.completionItems(tailwindProfileLocked())
        }
        val fwUnit = getFrameworkUnitLocked(currentFile)
        if (fwUnit != null && isInsideFrameworkExpressionPrefix(currentFile, linePrefix)) {
            return WebFrameworkComponentAnalyzer.completionItemsForUnit(fwUnit)
        }
        if (
            Regex("""\b(?:for|aria-labelledby|aria-describedby|aria-controls)\s*=\s*['"][^'"]*$""").containsMatchIn(linePrefix) ||
            Regex("""\bhref\s*=\s*['"]#[A-Za-z0-9_:-]*$""").containsMatchIn(linePrefix)
        ) {
            val ids = collectDeclaredDomIdsLocked()
            return ids.entries.sortedBy { it.key }.map { (id, file) ->
                StdioLspClient.LspCompletionItem(
                    label = id,
                    kind = "reference",
                    detail = ProtocolPath.serialize(file),
                    documentation = "Element `id=\"$id\"`",
                    insertText = id,
                    filterText = id,
                    sortText = "0_$id",
                    replaceRange = null,
                )
            }
        }
        if (Regex("""\b(?:href|src)\s*=\s*['"][^'"#]*$""").containsMatchIn(linePrefix)) {
            return workspaceAssetCompletionsLocked(
                currentFile,
                setOf("css", "js", "mjs", "ts", "svg", "png", "jpg", "jpeg", "webp", "html", "vue", "svelte"),
            )
        }
        if (Regex("""<[A-Za-z0-9-]*$""").containsMatchIn(linePrefix)) {
            val componentTags = fwUnit?.componentImports?.values?.map { imp ->
                StdioLspClient.LspCompletionItem(
                    label = imp.localName,
                    kind = "class",
                    detail = "${imp.framework} component (${imp.rawSpecifier})",
                    documentation = "Imported component `<${imp.localName}>`",
                    insertText = imp.localName,
                    filterText = imp.localName,
                    sortText = "0_comp_${imp.localName}",
                    replaceRange = null,
                )
            }.orEmpty()
            return componentTags + STANDARD_HTML_TAGS.map { tag ->
                StdioLspClient.LspCompletionItem(
                    label = tag,
                    kind = "keyword",
                    detail = "HTML5 element",
                    documentation = null,
                    insertText = tag,
                    filterText = tag,
                    sortText = "1_$tag",
                    replaceRange = null,
                )
            }
        }
        return fwUnit?.let(WebFrameworkComponentAnalyzer::completionItemsForUnit).orEmpty()
    }

    private fun isInsideFrameworkExpressionPrefix(currentFile: Path, linePrefix: String): Boolean {
        val lastMustacheOpen = linePrefix.lastIndexOf("{{")
        val lastMustacheClose = linePrefix.lastIndexOf("}}")
        if (lastMustacheOpen >= 0 && lastMustacheOpen > lastMustacheClose) return true
        if (WebFrameworkComponentAnalyzer.isSveltePath(currentFile)) {
            val lastBraceOpen = linePrefix.lastIndexOf('{')
            val lastBraceClose = linePrefix.lastIndexOf('}')
            if (lastBraceOpen >= 0 && lastBraceOpen > lastBraceClose) return true
        }
        if (Regex("""(?:[:@]|v-(?:if|else-if|for|model|show|bind|on))[\w:.-]*\s*=\s*['"][^'"]*$""").containsMatchIn(linePrefix)) {
            return true
        }
        if (Regex("""(?:\[[A-Za-z0-9_.-]+\]|\([A-Za-z0-9_.-]+\)|\[\([A-Za-z0-9_.-]+\)\]|\*ng[A-Za-z]+)\s*=\s*['"][^'"]*$""").containsMatchIn(linePrefix)) {
            return true
        }
        return false
    }

    private fun jsxCompletionsLocked(
        currentFile: Path,
        cursorOffset: Int,
        linePrefix: String,
    ): List<StdioLspClient.LspCompletionItem> {
        if (Regex("""\b(?:className|class)\s*=\s*(?:\{\s*)?['"][^'"]*$""").containsMatchIn(linePrefix)) {
            return globalCssClassCompletionsLocked() + TailwindCssIntelligence.completionItems(tailwindProfileLocked())
        }
        val jsx = getJsxAstLocked(currentFile) ?: return emptyList()
        val dotMatch = Regex("""\b([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\.([A-Za-z0-9_${'$'}]*)$""").find(linePrefix)
        if (dotMatch != null) {
            val alias = dotMatch.groupValues[1]
            val binding = jsx.cssModuleImports[alias]
            if (binding != null) {
                val modCssPath = resolveRelativeAssetLocked(currentFile, binding.rawSpecifier)
                val css = modCssPath?.let(::getCssAstLocked)
                if (css != null) {
                    val classes = LinkedHashMap<String, String>()
                    for (rule in css.allRules) {
                        val preview = rule.declarations.take(3).joinToString("; ") { "${it.property}: ${it.value}" }
                        for (tok in rule.selectorTokens) {
                            if (tok.kind == CssSelectorTokenKind.CLASS) {
                                classes.putIfAbsent(tok.name, preview)
                            }
                        }
                    }
                    return classes.entries.sortedBy { it.key }.map { (cls, preview) ->
                        val insert = if (JsxCssReferenceScanner.isValidJsIdentifier(cls)) {
                            cls
                        } else {
                            JsxCssReferenceScanner.kebabToCamel(cls)
                        }
                        StdioLspClient.LspCompletionItem(
                            label = insert,
                            kind = "property",
                            detail = ".${cls} (${ProtocolPath.serialize(modCssPath)})",
                            documentation = if (preview.isNotEmpty()) "```css\n.$cls { $preview; }\n```" else null,
                            insertText = insert,
                            filterText = "$insert $cls",
                            sortText = "0_$insert",
                            replaceRange = null,
                        )
                    }
                }
            }
        }
        val _unused = cursorOffset
        return emptyList()
    }

    private fun globalCssClassCompletionsLocked(): List<StdioLspClient.LspCompletionItem> {
        val classes = LinkedHashMap<String, Pair<Path, String>>()
        for ((file, css) in allStylesheetsLocked()) {
            if (isCssModulePath(file)) continue
            for (rule in css.allRules) {
                val preview = rule.declarations.take(3).joinToString("; ") { "${it.property}: ${it.value}" }
                for (tok in rule.selectorTokens) {
                    if (tok.kind == CssSelectorTokenKind.CLASS) {
                        classes.putIfAbsent(tok.name, file to preview)
                    }
                }
            }
        }
        return classes.entries.sortedBy { it.key }.map { (name, info) ->
            val (file, preview) = info
            StdioLspClient.LspCompletionItem(
                label = name,
                kind = "class",
                detail = ".${name} (${ProtocolPath.serialize(file)})",
                documentation = if (preview.isNotEmpty()) "```css\n.$name { $preview; }\n```" else null,
                insertText = name,
                filterText = name,
                sortText = "0_$name",
                replaceRange = null,
            )
        }
    }

    private fun workspaceAssetCompletionsLocked(
        currentFile: Path,
        allowedExts: Set<String>,
    ): List<StdioLspClient.LspCompletionItem> {
        val baseDir = currentFile.parent ?: Path.of("")
        val candidates = LinkedHashSet<Path>()
        for (p in documents.keys) {
            val ext = p.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            if (ext in allowedExts && p != currentFile) candidates.add(p)
        }
        return candidates.sortedBy(ProtocolPath::serialize).map { target ->
            val rel = if (baseDir.toString().isEmpty()) target else baseDir.relativize(target)
            val relStr = ProtocolPath.serialize(rel).let { if (it.startsWith(".")) it else "./$it" }
            StdioLspClient.LspCompletionItem(
                label = relStr,
                kind = "file",
                detail = ProtocolPath.serialize(target),
                documentation = null,
                insertText = relStr,
                filterText = relStr,
                sortText = "0_$relStr",
                replaceRange = null,
            )
        }
    }

    private fun collectDeclaredCustomPropertiesLocked(): Map<String, Pair<Path, String>> {
        val out = LinkedHashMap<String, Pair<Path, String>>()
        for ((file, css) in allStylesheetsLocked()) {
            for (decl in css.allDeclarations) {
                if (decl.isCustomProperty) {
                    out.putIfAbsent(decl.property, file to decl.value)
                }
            }
        }
        return out
    }

    private fun collectReferencedDomClassesLocked(): Set<String> {
        val out = LinkedHashSet<String>()
        for (path in documents.keys) {
            if (isHtmlPath(path)) {
                val html = getHtmlAstLocked(path) ?: continue
                for (el in html.allElements) {
                    for (attr in el.attributes) {
                        if (attr.nameLower == "class") attr.tokens.forEach { out.add(it.value) }
                    }
                }
            } else if (JsxCssReferenceScanner.isScriptPath(path)) {
                val jsx = getJsxAstLocked(path) ?: continue
                jsx.classTokens.forEach { out.add(it.value) }
            }
        }
        return out
    }

    private fun collectDeclaredDomIdsLocked(): Map<String, Path> {
        val out = LinkedHashMap<String, Path>()
        for (path in documents.keys) {
            if (isHtmlPath(path)) {
                val html = getHtmlAstLocked(path) ?: continue
                for (el in html.allElements) {
                    val idAttr = el.attributes.firstOrNull { it.nameLower == "id" } ?: continue
                    idAttr.tokens.forEach { out.putIfAbsent(it.value, path) }
                }
            } else if (JsxCssReferenceScanner.isScriptPath(path)) {
                val jsx = getJsxAstLocked(path) ?: continue
                jsx.idDeclarations.forEach { out.putIfAbsent(it.value, path) }
            }
        }
        return out
    }

    private fun allStylesheetsLocked(): List<Pair<Path, CssStylesheetAst>> {
        val out = ArrayList<Pair<Path, CssStylesheetAst>>()
        for (path in documents.keys) {
            if (isCssPath(path)) {
                val css = getCssAstLocked(path) ?: continue
                out.add(path to css)
            } else if (isHtmlPath(path)) {
                val html = getHtmlAstLocked(path) ?: continue
                for (st in html.embeddedStyles) {
                    out.add(path to st.stylesheet)
                }
            }
        }
        return out
    }

    private fun resolveRelativeAssetLocked(fromFile: Path, rawReference: String): Path? {
        val clean = HtmlSemanticParser.stripAssetQueryAndFragment(rawReference)
        if (clean.isEmpty() || clean.contains('\\') || clean.contains('\u0000')) return null
        val candidateRel = if (clean.startsWith("/")) {
            Path.of(clean.removePrefix("/")).normalize()
        } else {
            val parent = fromFile.parent
            (if (parent != null) parent.resolve(clean) else Path.of(clean)).normalize()
        }
        if (candidateRel.isAbsolute || candidateRel.startsWith("..")) return null
        if (candidateRel in documents) return candidateRel
        val rootNorm = workspaceRoot.toAbsolutePath().normalize()
        val disk = rootNorm.resolve(candidateRel).normalize()
        if (disk.startsWith(rootNorm) && Files.isRegularFile(disk) && !Files.isSymbolicLink(disk)) {
            return candidateRel
        }
        return null
    }

    private fun getHtmlAstLocked(path: Path): HtmlDocumentAst? {
        val text = documents[path] ?: return null
        val hash = text.hashCode()
        val cached = htmlCache[path]
        if (cached != null && cached.first == hash) return cached.second
        val parsed = HtmlSemanticParser.parse(path, text)
        htmlCache[path] = hash to parsed
        return parsed
    }

    private fun getCssAstLocked(path: Path): CssStylesheetAst? {
        val text = documents[path] ?: return null
        val hash = text.hashCode()
        val cached = cssCache[path]
        if (cached != null && cached.first == hash) return cached.second
        val parsed = CssSemanticParser.parse(path, text)
        cssCache[path] = hash to parsed
        return parsed
    }

    private fun getJsxAstLocked(path: Path): JsxWebReferencesAst? {
        val text = documents[path] ?: return null
        val hash = text.hashCode()
        val cached = jsxCache[path]
        if (cached != null && cached.first == hash) return cached.second
        val parsed = JsxCssReferenceScanner.scan(path, text)
        jsxCache[path] = hash to parsed
        return parsed
    }

    private fun tailwindProfileLocked(): TailwindWorkspaceProfile =
        TailwindCssIntelligence.detectWorkspaceProfile(workspaceRoot, documents, allStylesheetsLocked())

    private fun getFrameworkUnitLocked(path: Path): FrameworkUnitIndex? {
        val norm = path.normalize()
        return when {
            WebFrameworkComponentAnalyzer.isVuePath(norm) || WebFrameworkComponentAnalyzer.isSveltePath(norm) -> {
                val text = documents[norm] ?: return null
                val html = getHtmlAstLocked(norm) ?: return null
                WebFrameworkComponentAnalyzer.analyzeVueOrSvelte(norm, text, html, ::resolveRelativeAssetLocked)
            }
            WebFrameworkComponentAnalyzer.isAngularTemplatePath(norm) || WebFrameworkComponentAnalyzer.isAngularComponentScript(norm) -> {
                val tsPath = if (WebFrameworkComponentAnalyzer.isAngularComponentScript(norm)) {
                    norm
                } else {
                    WebFrameworkComponentAnalyzer.companionAngularScript(norm)
                }
                val htmlPath = if (WebFrameworkComponentAnalyzer.isAngularTemplatePath(norm)) {
                    norm
                } else {
                    WebFrameworkComponentAnalyzer.companionAngularTemplate(norm)
                }
                val tsText = tsPath?.let { documents[it] }
                val htmlText = htmlPath?.let { documents[it] }
                if (tsText == null && htmlText == null) return null
                val htmlAst = htmlPath?.let(::getHtmlAstLocked)
                WebFrameworkComponentAnalyzer.analyzeAngularUnit(tsPath, tsText, htmlPath, htmlText, htmlAst)
            }
            else -> null
        }
    }

    private fun renderHtmlElementSymbol(el: HtmlElementNode): StdioLspClient.LspDocumentSymbol {
        val idAttr = el.attributes.firstOrNull { it.nameLower == "id" && !it.value.isNullOrBlank() }
        val classAttr = el.attributes.firstOrNull { it.nameLower == "class" && it.tokens.isNotEmpty() }
        val label = buildString {
            append(el.tagName)
            if (idAttr != null) append('#').append(idAttr.value!!.trim())
            if (classAttr != null) {
                for (t in classAttr.tokens.take(3)) append('.').append(t.value)
            }
        }
        return StdioLspClient.LspDocumentSymbol(
            name = label,
            kind = if (idAttr != null) "field" else "struct",
            detail = el.attributes
                .firstOrNull { it.nameLower in setOf("href", "src", "role", "type") && !it.value.isNullOrBlank() }
                ?.let { "${it.name}=\"${it.value}\"" },
            range = el.fullRange,
            selectionRange = el.tagNameRange,
            children = el.children.map(::renderHtmlElementSymbol),
        )
    }

    private fun renderCssRuleSymbol(rule: CssRuleNode): StdioLspClient.LspDocumentSymbol {
        val propChildren = rule.declarations
            .filter { it.isCustomProperty }
            .map { decl ->
                StdioLspClient.LspDocumentSymbol(
                    name = decl.property,
                    kind = "variable",
                    detail = decl.value,
                    range = decl.fullRange,
                    selectionRange = decl.propertyRange,
                    children = emptyList(),
                )
            }
        val nestedRules = rule.children.map(::renderCssRuleSymbol)
        return StdioLspClient.LspDocumentSymbol(
            name = rule.headerText.ifEmpty { "{rule}" },
            kind = if (rule.kind == CssRuleKind.AT_RULE) "module" else "class",
            detail = "${rule.declarations.size} declaration(s)",
            range = rule.fullRange,
            selectionRange = rule.headerRange,
            children = propChildren + nestedRules,
        )
    }

    private fun collectCssWorkspaceSymbols(
        path: Path,
        css: CssStylesheetAst,
        needle: String,
        out: MutableList<StdioLspClient.LspWorkspaceSymbol>,
    ) {
        for (rule in css.allRules) {
            for (tok in rule.selectorTokens) {
                val display = when (tok.kind) {
                    CssSelectorTokenKind.CLASS -> ".${tok.name}"
                    CssSelectorTokenKind.ID -> "#${tok.name}"
                    CssSelectorTokenKind.KEYFRAMES -> "@keyframes ${tok.name}"
                }
                if (needle.isEmpty() || display.lowercase().contains(needle)) {
                    out.add(
                        StdioLspClient.LspWorkspaceSymbol(
                            name = display,
                            kind = when (tok.kind) {
                                CssSelectorTokenKind.CLASS -> "class"
                                CssSelectorTokenKind.ID -> "property"
                                CssSelectorTokenKind.KEYFRAMES -> "function"
                            },
                            containerName = rule.headerText.takeIf { it != display },
                            location = SourceLocation(path, tok.fullTokenRange),
                        ),
                    )
                }
            }
        }
        for (decl in css.allDeclarations) {
            if (decl.isCustomProperty && (needle.isEmpty() || decl.propertyLower.contains(needle))) {
                out.add(
                    StdioLspClient.LspWorkspaceSymbol(
                        name = decl.property,
                        kind = "variable",
                        containerName = decl.value.take(40),
                        location = SourceLocation(path, decl.propertyRange),
                    ),
                )
            }
        }
    }

    companion object {
        val HTML_EXTENSIONS = setOf("html", "htm", "vue", "svelte")
        val CSS_EXTENSIONS = setOf("css", "scss")

        fun isHtmlPath(path: Path): Boolean {
            val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            return ext in HTML_EXTENSIONS
        }

        fun isCssPath(path: Path): Boolean {
            val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            return ext in CSS_EXTENSIONS
        }

        fun isCssModulePath(path: Path): Boolean {
            val lower = path.fileName?.toString()?.lowercase().orEmpty()
            return lower.endsWith(".module.css") || lower.endsWith(".module.scss")
        }

        fun isWebGraphPath(path: Path): Boolean =
            isHtmlPath(path) || isCssPath(path) || JsxCssReferenceScanner.isScriptPath(path)

        fun matchesLanguageFilter(path: Path, languageId: String): Boolean = when (languageId.lowercase()) {
            "html", "vue", "svelte" -> isHtmlPath(path)
            "css" -> isCssPath(path)
            else -> isHtmlPath(path) || isCssPath(path)
        }

        internal fun buildCssCustomPropertyExtractEdits(
            css: CssStylesheetAst,
            content: String,
            valueRange: SourceRange,
            valueText: String,
            tokenName: String,
        ): List<TextEdit>? {
            val eol = if (content.contains("\r\n")) "\r\n" else "\n"
            val existingRoot = css.rules.firstOrNull {
                it.kind == CssRuleKind.STYLE_RULE && it.headerText.trim() == ":root"
            }
            val rootEdit = if (existingRoot != null) {
                if (existingRoot.declarations.any { it.property == tokenName }) return null
                val openBraceOffset = content.indexOf('{', css.lineIndex.offsetAt(existingRoot.headerRange.end))
                if (openBraceOffset < 0) return null
                val insertPos = css.lineIndex.positionAt(openBraceOffset + 1)
                TextEdit(SourceRange(insertPos, insertPos), "${eol}  $tokenName: $valueText;")
            } else {
                val topInsertOffset = css.rules
                    .takeWhile { it.kind == CssRuleKind.AT_RULE && it.atKeyword in setOf("charset", "import") }
                    .lastOrNull()
                    ?.let { css.lineIndex.offsetAt(it.fullRange.end) }
                    ?: 0
                val insertPos = css.lineIndex.positionAt(topInsertOffset)
                val prefix = if (topInsertOffset > 0) "${eol}${eol}" else ""
                val suffix = if (content.isNotBlank()) "${eol}${eol}" else eol
                TextEdit(
                    SourceRange(insertPos, insertPos),
                    "${prefix}:root {${eol}  $tokenName: $valueText;${eol}}$suffix",
                )
            }
            return listOf(
                rootEdit,
                TextEdit(valueRange, "var($tokenName)"),
            )
        }

        private fun rangesTouch(a: SourceRange, b: SourceRange): Boolean {
            val aEndsBeforeB = a.end.line < b.start.line ||
                (a.end.line == b.start.line && a.end.character < b.start.character)
            val bEndsBeforeA = b.end.line < a.start.line ||
                (b.end.line == a.start.line && b.end.character < a.start.character)
            return !aEndsBeforeB && !bEndsBeforeA
        }

        private fun findEnclosingCssFunctionCall(prefix: String): Pair<String, Int>? {
            var depth = 0
            var commas = 0
            var i = prefix.length - 1
            while (i >= 0) {
                when (prefix[i]) {
                    ')' -> depth++
                    ',' -> if (depth == 0) commas++
                    '(' -> {
                        if (depth > 0) {
                            depth--
                        } else {
                            var end = i
                            var start = end - 1
                            while (start >= 0 && (prefix[start].isLetterOrDigit() || prefix[start] == '-')) {
                                start--
                            }
                            val name = prefix.substring(start + 1, end)
                            return if (name.isNotEmpty()) name to commas else null
                        }
                    }
                }
                i--
            }
            return null
        }

        private val CSS_FUNCTION_SIGNATURES: Map<String, StdioLspClient.LspSignatureInfo> = mapOf(
            "var" to StdioLspClient.LspSignatureInfo(
                label = "var(--custom-property, fallback?)",
                documentation = "Substitutes the value of a CSS custom property with an optional fallback.",
                parameters = listOf(
                    StdioLspClient.LspParameterInfo("--custom-property", "Custom property identifier starting with `--`."),
                    StdioLspClient.LspParameterInfo("fallback?", "Optional fallback declaration value if the custom property is unset."),
                ),
            ),
            "clamp" to StdioLspClient.LspSignatureInfo(
                label = "clamp(min, preferred, max)",
                documentation = "Clamps a middle value within a range of values between a defined minimum and maximum.",
                parameters = listOf(
                    StdioLspClient.LspParameterInfo("min", "Minimum allowed value."),
                    StdioLspClient.LspParameterInfo("preferred", "Preferred fluid expression."),
                    StdioLspClient.LspParameterInfo("max", "Maximum allowed value."),
                ),
            ),
            "calc" to StdioLspClient.LspSignatureInfo(
                label = "calc(expression)",
                documentation = "Performs CSS math calculations across units and custom properties.",
                parameters = listOf(
                    StdioLspClient.LspParameterInfo("expression", "Arithmetic expression (`+`, `-`, `*`, `/`)."),
                ),
            ),
            "minmax" to StdioLspClient.LspSignatureInfo(
                label = "minmax(min, max)",
                documentation = "Defines a CSS Grid size range greater than or equal to min and less than or equal to max.",
                parameters = listOf(
                    StdioLspClient.LspParameterInfo("min", "Minimum track size."),
                    StdioLspClient.LspParameterInfo("max", "Maximum track size."),
                ),
            ),
        )

        private val STANDARD_CSS_PROPERTIES = listOf(
            "align-items", "background", "background-color", "border", "border-color",
            "border-radius", "box-shadow", "color", "cursor", "display", "flex",
            "flex-direction", "font-family", "font-size", "font-weight", "gap",
            "grid-template-columns", "grid-template-rows", "height", "justify-content",
            "line-height", "margin", "max-width", "min-height", "opacity", "overflow",
            "padding", "position", "text-align", "transform", "transition", "width", "z-index",
        )

        private val STANDARD_HTML_TAGS = listOf(
            "a", "article", "aside", "button", "div", "footer", "form", "h1", "h2", "h3",
            "header", "img", "input", "label", "link", "main", "meta", "nav", "p",
            "script", "section", "span", "style", "table", "template", "ul", "li",
        )

        fun loadWorkspaceIntoClient(
            client: WebWorkspaceSemanticClient,
            trackedFiles: Iterable<Pair<Path, String>>,
            overlays: Map<Path, String> = emptyMap(),
        ) {
            val synced = HashSet<Path>()
            for ((path, content) in trackedFiles) {
                val norm = path.normalize()
                if (isWebGraphPath(norm)) {
                    client.syncDocument(norm, overlays[norm] ?: content)
                    synced.add(norm)
                }
            }
            for ((overlayPath, overlayContent) in overlays) {
                val norm = overlayPath.normalize()
                if (norm !in synced && isWebGraphPath(norm)) {
                    client.syncDocument(norm, overlayContent)
                }
            }
        }
    }
}
