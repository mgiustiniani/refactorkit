package org.refactorkit.web

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.StdioLspClient
import java.nio.file.Path

data class FrameworkBindingDecl(
    val name: String,
    val kind: String, // "ref" | "computed" | "prop" | "rune" | "signal" | "input" | "output" | "field" | "function" | "method"
    val framework: String, // "Vue" | "Svelte" | "Angular"
    val file: Path,
    val nameRange: SourceRange,
    val statementRange: SourceRange,
    val detail: String,
)

data class FrameworkComponentImport(
    val localName: String,
    val framework: String,
    val file: Path,
    val nameRange: SourceRange,
    val rawSpecifier: String,
    val specifierRange: SourceRange,
)

data class FrameworkReference(
    val name: String,
    val file: Path,
    val range: SourceRange,
    val isComponentTag: Boolean = false,
    val isKebabComponentTag: Boolean = false,
    val svelteShorthandAttrRange: SourceRange? = null,
)

data class FrameworkUnitIndex(
    /** Primary scope key: for Vue/Svelte it's the `.vue`/`.svelte` path; for Angular it's the `.component.ts` path. */
    val scopeFile: Path,
    val framework: String,
    val componentClassName: String? = null,
    val bindings: Map<String, FrameworkBindingDecl>,
    val componentImports: Map<String, FrameworkComponentImport>,
    val references: List<FrameworkReference>,
    val assetLinks: List<CssAssetReference>,
    val diagnostics: List<Diagnostic>,
)

/**
 * Cross-region (`<template>` <-> `<script setup>` / `<script>`) and cross-file
 * (`*.component.html` <-> `*.component.ts`, imported `.vue`/`.svelte` components)
 * semantic analyzer for Vue 3 SFCs, Svelte 4/5 Runes, and Angular Templates.
 */
object WebFrameworkComponentAnalyzer {
    private val JS_KEYWORDS = setOf(
        "true", "false", "null", "undefined", "this", "super", "new", "typeof", "instanceof",
        "in", "of", "void", "delete", "await", "async", "yield", "return", "throw", "if", "else",
        "for", "while", "do", "switch", "case", "default", "break", "continue", "try", "catch",
        "finally", "const", "let", "var", "function", "class", "extends", "implements", "import",
        "export", "from", "as", "type", "interface", "readonly", "public", "private", "protected",
    )

    private val IMPLICIT_TEMPLATE_GLOBALS = setOf(
        "\$event", "\$attrs", "\$slots", "\$refs", "\$emit", "\$el", "\$parent", "\$root", "\$props",
        "\$any", "\$index", "\$count", "\$first", "\$last", "\$even", "\$odd",
        "Math", "Number", "String", "Boolean", "Array", "Object", "JSON", "Date", "RegExp",
        "Promise", "Map", "Set", "Error", "Intl", "console", "window", "document",
        "parseInt", "parseFloat", "isNaN", "isFinite", "encodeURIComponent", "decodeURIComponent",
    )

    fun isVuePath(path: Path): Boolean =
        path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase() == "vue"

    fun isSveltePath(path: Path): Boolean =
        path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase() == "svelte"

    fun isAngularTemplatePath(path: Path): Boolean =
        path.fileName?.toString()?.lowercase()?.endsWith(".component.html") == true

    fun isAngularComponentScript(path: Path): Boolean =
        path.fileName?.toString()?.lowercase()?.endsWith(".component.ts") == true

    fun companionAngularScript(templatePath: Path): Path? {
        if (!isAngularTemplatePath(templatePath)) return null
        val fileName = templatePath.fileName.toString()
        val tsName = fileName.dropLast(".html".length) + ".ts"
        return (templatePath.parent?.resolve(tsName) ?: Path.of(tsName)).normalize()
    }

    fun companionAngularTemplate(scriptPath: Path): Path? {
        if (!isAngularComponentScript(scriptPath)) return null
        val fileName = scriptPath.fileName.toString()
        val htmlName = fileName.dropLast(".ts".length) + ".html"
        return (scriptPath.parent?.resolve(htmlName) ?: Path.of(htmlName)).normalize()
    }

    fun scopeFileFor(path: Path): Path? {
        val norm = path.normalize()
        return when {
            isVuePath(norm) || isSveltePath(norm) || isAngularComponentScript(norm) -> norm
            isAngularTemplatePath(norm) -> companionAngularScript(norm) ?: norm
            else -> null
        }
    }

    fun analyzeVueOrSvelte(
        path: Path,
        content: String,
        htmlAst: HtmlDocumentAst,
        resolveAsset: (Path, String) -> Path?,
    ): FrameworkUnitIndex {
        val isVue = isVuePath(path)
        val framework = if (isVue) "Vue" else "Svelte"
        val idx = htmlAst.lineIndex
        val bindings = LinkedHashMap<String, FrameworkBindingDecl>()
        val componentImports = LinkedHashMap<String, FrameworkComponentImport>()
        val references = ArrayList<FrameworkReference>()
        val diagnostics = ArrayList<Diagnostic>()

        // 1. Extract declarations and script-internal references from <script> / <script setup>
        for (script in htmlAst.embeddedScripts) {
            extractSfcScriptDeclarations(
                path = path,
                fullText = content,
                regionStart = script.contentStartOffset,
                regionEnd = script.contentEndOffset,
                idx = idx,
                framework = framework,
                bindings = bindings,
                componentImports = componentImports,
            )
        }

        // Validate imported child component files
        for (imp in componentImports.values) {
            if (HtmlSemanticParser.isLocalWorkspaceAssetReference(imp.rawSpecifier)) {
                val resolved = resolveAsset(path, imp.rawSpecifier)
                if (resolved == null) {
                    diagnostics.add(
                        Diagnostic(
                            message = "Imported $framework component '${imp.rawSpecifier}' was not found in workspace",
                            severity = Diagnostic.Severity.WARNING,
                            location = SourceLocation(path, imp.specifierRange),
                            code = "web.unresolved-component",
                        ),
                    )
                }
            }
        }

        // Scan intra-script identifier usages (excluding declaration name ranges themselves)
        val declStarts = bindings.values.map { it.nameRange.start }.toHashSet()
        for (script in htmlAst.embeddedScripts) {
            val masked = maskJsCommentsPreservingOffsets(content, script.contentStartOffset, script.contentEndOffset)
            for ((ident, range) in scanAllJsRootIdentifiers(masked, script.contentStartOffset, script.contentEndOffset, idx)) {
                if (ident in bindings && range.start !in declStarts) {
                    references.add(FrameworkReference(ident, path, range))
                }
            }
        }

        // 2. Build excluded raw regions (<script>, <style>, <!-- comments -->) so template text scanning never bleeds
        val excludedRegions = collectExcludedMarkupRegions(content, htmlAst)

        // 3. Element tags & directive attributes
        val localScopes = ArrayList<Pair<SourceRange, Set<String>>>()
        for (el in htmlAst.allElements) {
            if (el.tagLower == "script" || el.tagLower == "style") continue

            // Check child component tag match (`<UserCard>` or Vue `<user-card>`)
            val directComp = componentImports[el.tagName]
            val kebabComp = if (directComp == null && isVue && el.tagName.contains('-')) {
                componentImports.values.firstOrNull { JsxCssReferenceScanner.camelToKebab(it.localName) == el.tagLower }
            } else {
                null
            }
            val matchedComp = directComp ?: kebabComp
            if (matchedComp != null) {
                val isKebab = directComp == null
                references.add(
                    FrameworkReference(
                        name = matchedComp.localName,
                        file = path,
                        range = el.tagNameRange,
                        isComponentTag = true,
                        isKebabComponentTag = isKebab,
                    ),
                )
                if (el.closeTagNameRange != null) {
                    references.add(
                        FrameworkReference(
                            name = matchedComp.localName,
                            file = path,
                            range = el.closeTagNameRange,
                            isComponentTag = true,
                            isKebabComponentTag = isKebab,
                        ),
                    )
                }
            }

            if (isVue) {
                val vForAttr = el.attributes.firstOrNull { it.nameLower == "v-for" }
                if (vForAttr != null) {
                    val hasKey = el.attributes.any {
                        it.nameLower == ":key" || it.nameLower == "v-bind:key" || it.nameLower == "key"
                    }
                    if (!hasKey && el.tagLower != "template") {
                        diagnostics.add(
                            Diagnostic(
                                message = "Vue 'v-for' element <${el.tagName}> should specify a ':key' binding",
                                severity = Diagnostic.Severity.WARNING,
                                location = SourceLocation(path, vForAttr.nameRange),
                                code = "vue.v-for-missing-key",
                            ),
                        )
                    }
                    val vRange = vForAttr.valueRange
                    val vText = vForAttr.value
                    if (vRange != null && vText != null) {
                        val splitMatch = Regex("""\b(?:in|of)\b""").find(vText)
                        if (splitMatch != null) {
                            val lhsText = vText.substring(0, splitMatch.range.first)
                            val localVars = extractPatternIdentifiers(lhsText)
                            if (localVars.isNotEmpty()) {
                                localScopes.add(el.fullRange to localVars)
                            }
                            val vStartOff = idx.offsetAt(vRange.start)
                            val rhsStartOff = vStartOff + splitMatch.range.last + 1
                            val rhsEndOff = idx.offsetAt(vRange.end)
                            collectScopedExpressionReferences(
                                path, content, rhsStartOff, rhsEndOff, idx, localScopes, bindings.keys, references,
                            )
                        }
                    }
                }

                // Slot destructuring (`v-slot="{ item }"` or `#default="{ item }"`)
                for (slotAttr in el.attributes) {
                    if ((slotAttr.nameLower.startsWith("v-slot") || slotAttr.nameLower.startsWith("#")) &&
                        !slotAttr.value.isNullOrBlank()
                    ) {
                        val slotVars = extractPatternIdentifiers(slotAttr.value)
                        if (slotVars.isNotEmpty()) {
                            localScopes.add(el.fullRange to slotVars)
                        }
                    }
                }

                for (attr in el.attributes) {
                    if (attr.nameLower == "v-for" || attr.nameLower.startsWith("v-slot") || attr.nameLower.startsWith("#")) {
                        continue
                    }
                    val vRange = attr.valueRange ?: continue
                    if (isVueExpressionAttribute(attr.nameLower)) {
                        val sOff = idx.offsetAt(vRange.start)
                        val eOff = idx.offsetAt(vRange.end)
                        collectScopedExpressionReferences(
                            path, content, sOff, eOff, idx, localScopes, bindings.keys, references,
                        )
                    }
                }
            } else {
                // Svelte attributes (`on:click={fn}`, `onclick={fn}`, `bind:value={val}`, `{shorthand}`, `alt="Hi {name}"`)
                for (attr in el.attributes) {
                    val vRange = attr.valueRange ?: continue
                    val sOff = idx.offsetAt(vRange.start)
                    val eOff = idx.offsetAt(vRange.end)
                    if (attr.name.startsWith("{") && attr.name.endsWith("}")) {
                        val trimmed = attr.value?.trim().orEmpty()
                        if (trimmed in bindings) {
                            references.add(
                                FrameworkReference(
                                    name = trimmed,
                                    file = path,
                                    range = vRange,
                                    svelteShorthandAttrRange = attr.fullRange,
                                ),
                            )
                        } else {
                            collectScopedExpressionReferences(
                                path, content, sOff, eOff, idx, localScopes, bindings.keys, references,
                            )
                        }
                    } else if (sOff > 0 && content[sOff - 1] == '{') {
                        collectScopedExpressionReferences(
                            path, content, sOff, eOff, idx, localScopes, bindings.keys, references,
                        )
                    } else if (attr.value?.contains('{') == true) {
                        scanSvelteMarkupBraces(path, content, sOff, eOff, idx, localScopes, bindings.keys, references)
                    }
                }
            }
        }

        // 4. Template text interpolations (`{{ ... }}` in Vue; `{#if}`, `{#each}`, `{expr}` in Svelte)
        if (isVue) {
            scanMustacheRegions(
                path = path,
                content = content,
                idx = idx,
                excludedRegions = excludedRegions,
                allowPipes = false,
                localScopes = localScopes,
                knownBindings = bindings.keys,
                outReferences = references,
                unresolvedCollector = null,
            )
        } else {
            scanSvelteTemplateRegions(
                path = path,
                content = content,
                idx = idx,
                htmlAst = htmlAst,
                excludedRegions = excludedRegions,
                localScopes = localScopes,
                knownBindings = bindings.keys,
                outReferences = references,
            )
        }

        return FrameworkUnitIndex(
            scopeFile = path,
            framework = framework,
            bindings = bindings,
            componentImports = componentImports,
            references = references,
            assetLinks = emptyList(),
            diagnostics = diagnostics,
        )
    }

    fun analyzeAngularUnit(
        scriptPath: Path?,
        scriptContent: String?,
        templatePath: Path?,
        templateContent: String?,
        templateAst: HtmlDocumentAst?,
    ): FrameworkUnitIndex {
        val scopeFile = (scriptPath ?: templatePath ?: Path.of("component.ts")).normalize()
        val bindings = LinkedHashMap<String, FrameworkBindingDecl>()
        val references = ArrayList<FrameworkReference>()
        val assetLinks = ArrayList<CssAssetReference>()
        val diagnostics = ArrayList<Diagnostic>()
        var componentClassName: String? = null

        if (scriptPath != null && scriptContent != null) {
            val tsIdx = TextLineIndex(scriptContent)
            val maskedTs = maskJsCommentsPreservingOffsets(scriptContent, 0, scriptContent.length)

            // Extract templateUrl / styleUrl / styleUrls links
            val assetUrlRegex = Regex("""\b(?:templateUrl|styleUrl)\s*:\s*(['"])([^'"]+)\1""")
            for (m in assetUrlRegex.findAll(maskedTs)) {
                val grp = m.groups[2] ?: continue
                assetLinks.add(CssAssetReference(grp.value, tsIdx.range(grp.range.first, grp.range.last + 1)))
            }
            val styleUrlsRegex = Regex("""\bstyleUrls\s*:\s*\[([^\]]*)\]""")
            for (m in styleUrlsRegex.findAll(maskedTs)) {
                val arrGrp = m.groups[1] ?: continue
                val baseOff = arrGrp.range.first
                for (lit in Regex("""(['"])([^'"]+)\1""").findAll(arrGrp.value)) {
                    val pGrp = lit.groups[2] ?: continue
                    assetLinks.add(
                        CssAssetReference(
                            rawPath = pGrp.value,
                            pathRange = tsIdx.range(baseOff + pGrp.range.first, baseOff + pGrp.range.last + 1),
                        ),
                    )
                }
            }

            // Locate Angular component class body
            val classMatch = Regex("""\bexport\s+class\s+([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)[^{]*\{""").find(maskedTs)
            if (classMatch != null) {
                componentClassName = classMatch.groupValues[1]
                val openBrace = classMatch.range.last
                val closeBrace = findBalancedBraceInMasked(maskedTs, openBrace)
                val bodyStart = openBrace + 1
                val bodyEnd = if (closeBrace > bodyStart) closeBrace else maskedTs.length

                extractAngularClassMembers(
                    scriptPath = scriptPath,
                    fullText = scriptContent,
                    maskedText = maskedTs,
                    bodyStart = bodyStart,
                    bodyEnd = bodyEnd,
                    idx = tsIdx,
                    bindings = bindings,
                )

                // Scan `this.<member>` references inside the component class body
                val thisAccessRegex = Regex("""\bthis\s*\.\s*([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)""")
                for (m in thisAccessRegex.findAll(maskedTs.substring(bodyStart, bodyEnd))) {
                    val memberGrp = m.groups[1] ?: continue
                    val name = memberGrp.value
                    if (name in bindings) {
                        val absStart = bodyStart + memberGrp.range.first
                        val absEnd = bodyStart + memberGrp.range.last + 1
                        references.add(FrameworkReference(name, scriptPath, tsIdx.range(absStart, absEnd)))
                    }
                }
            }
        }

        if (templatePath != null && templateContent != null && templateAst != null) {
            val tplIdx = templateAst.lineIndex
            val excludedRegions = collectExcludedMarkupRegions(templateContent, templateAst)
            val localScopes = ArrayList<Pair<SourceRange, Set<String>>>()
            val documentTemplateRefs = LinkedHashSet<String>()

            // Collect `#ref` template reference variables and `let-*` variables
            for (el in templateAst.allElements) {
                for (attr in el.attributes) {
                    if (attr.name.startsWith("#") && attr.name.length > 1) {
                        documentTemplateRefs.add(attr.name.removePrefix("#"))
                    } else if (attr.nameLower.startsWith("ref-") && attr.name.length > 4) {
                        documentTemplateRefs.add(attr.name.substring(4))
                    } else if (attr.nameLower.startsWith("let-") && attr.name.length > 4) {
                        val localName = attr.value?.trim()?.takeIf { it.isNotEmpty() } ?: attr.name.substring(4)
                        localScopes.add(el.fullRange to setOf(localName))
                    }
                }
            }
            if (documentTemplateRefs.isNotEmpty()) {
                val fullDocRange = tplIdx.range(0, templateContent.length)
                localScopes.add(fullDocRange to documentTemplateRefs)
            }

            val unresolvedTokens = ArrayList<Pair<String, SourceRange>>()
            val hasCompanionClass = componentClassName != null

            // Scan Angular `@for` / `@if` / `@switch` control flow blocks in template text
            scanAngularControlFlowBlocks(
                path = templatePath,
                content = templateContent,
                idx = tplIdx,
                excludedRegions = excludedRegions,
                localScopes = localScopes,
                knownBindings = bindings.keys,
                outReferences = references,
                unresolvedCollector = if (hasCompanionClass) unresolvedTokens else null,
            )

            // Scan element attributes: `[prop]`, `(event)`, `[(ngModel)]`, `*ngIf`, `*ngFor`
            for (el in templateAst.allElements) {
                for (attr in el.attributes) {
                    val vRange = attr.valueRange ?: continue
                    val vText = attr.value ?: continue
                    val sOff = tplIdx.offsetAt(vRange.start)
                    val eOff = tplIdx.offsetAt(vRange.end)

                    if (attr.name == "*ngFor") {
                        val ngForMatch = Regex("""\blet\s+([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s+of\s+([^;]+)""").find(vText)
                        if (ngForMatch != null) {
                            val itemVar = ngForMatch.groupValues[1]
                            val extraAsVars = Regex("""\bas\s+([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)""")
                                .findAll(vText)
                                .map { it.groupValues[1] }
                                .toSet()
                            localScopes.add(el.fullRange to (setOf(itemVar) + extraAsVars))
                            val exprGrp = ngForMatch.groups[2]!!
                            collectScopedExpressionReferences(
                                path = templatePath,
                                text = templateContent,
                                regionStart = sOff + exprGrp.range.first,
                                regionEnd = sOff + exprGrp.range.last + 1,
                                idx = tplIdx,
                                localScopes = localScopes,
                                knownBindings = bindings.keys,
                                outReferences = references,
                                allowPipes = true,
                                unresolvedCollector = if (hasCompanionClass) unresolvedTokens else null,
                            )
                        }
                        continue
                    }

                    if (isAngularExpressionAttribute(attr.name, attr.nameLower)) {
                        collectScopedExpressionReferences(
                            path = templatePath,
                            text = templateContent,
                            regionStart = sOff,
                            regionEnd = eOff,
                            idx = tplIdx,
                            localScopes = localScopes,
                            knownBindings = bindings.keys,
                            outReferences = references,
                            allowPipes = !attr.name.startsWith("("),
                            unresolvedCollector = if (hasCompanionClass) unresolvedTokens else null,
                        )
                    }
                }
            }

            // Scan `{{ ... }}` mustache interpolations
            scanMustacheRegions(
                path = templatePath,
                content = templateContent,
                idx = tplIdx,
                excludedRegions = excludedRegions,
                allowPipes = true,
                localScopes = localScopes,
                knownBindings = bindings.keys,
                outReferences = references,
                unresolvedCollector = if (hasCompanionClass) unresolvedTokens else null,
            )

            if (componentClassName != null) {
                for ((unknownName, range) in unresolvedTokens) {
                    diagnostics.add(
                        Diagnostic(
                            message = "Property or method '$unknownName' is not declared on Angular component '$componentClassName'",
                            severity = Diagnostic.Severity.WARNING,
                            location = SourceLocation(templatePath, range),
                            code = "angular.unresolved-template-member",
                        ),
                    )
                }
            }
        }

        return FrameworkUnitIndex(
            scopeFile = scopeFile,
            framework = "Angular",
            componentClassName = componentClassName,
            bindings = bindings,
            componentImports = emptyMap(),
            references = references,
            assetLinks = assetLinks,
            diagnostics = diagnostics,
        )
    }

    fun renderFrameworkSymbols(unit: FrameworkUnitIndex, forFile: Path): List<StdioLspClient.LspDocumentSymbol> {
        val norm = forFile.normalize()
        val compSymbols = unit.componentImports.values
            .filter { it.file == norm }
            .map { imp ->
                StdioLspClient.LspDocumentSymbol(
                    name = imp.localName,
                    kind = "class",
                    detail = "${imp.framework} component (${imp.rawSpecifier})",
                    range = imp.specifierRange,
                    selectionRange = imp.nameRange,
                    children = emptyList(),
                )
            }
        val bindingSymbols = unit.bindings.values
            .filter { it.file == norm }
            .map { b ->
                StdioLspClient.LspDocumentSymbol(
                    name = b.name,
                    kind = if (b.kind in setOf("function", "method")) "function" else "variable",
                    detail = "${b.framework} ${b.kind}",
                    range = b.statementRange,
                    selectionRange = b.nameRange,
                    children = emptyList(),
                )
            }
        return compSymbols + bindingSymbols
    }

    fun completionItemsForUnit(unit: FrameworkUnitIndex): List<StdioLspClient.LspCompletionItem> {
        val items = ArrayList<StdioLspClient.LspCompletionItem>()
        for (b in unit.bindings.values) {
            val isCallable = b.kind in setOf("function", "method", "signal")
            items.add(
                StdioLspClient.LspCompletionItem(
                    label = b.name,
                    kind = if (isCallable) "function" else "variable",
                    detail = "${b.framework} ${b.kind} (${ProtocolPath.serialize(b.file)})",
                    documentation = "```ts\n${b.detail}\n```",
                    insertText = b.name,
                    filterText = b.name,
                    sortText = "0_fw_${b.name}",
                    replaceRange = null,
                ),
            )
        }
        for (imp in unit.componentImports.values) {
            items.add(
                StdioLspClient.LspCompletionItem(
                    label = imp.localName,
                    kind = "class",
                    detail = "${imp.framework} component (${imp.rawSpecifier})",
                    documentation = "Imported component `${imp.localName}` from `${imp.rawSpecifier}`",
                    insertText = imp.localName,
                    filterText = imp.localName,
                    sortText = "0_comp_${imp.localName}",
                    replaceRange = null,
                ),
            )
        }
        return items
    }

    // ── Script declaration extractors ─────────────────────────────────────────

    private fun extractSfcScriptDeclarations(
        path: Path,
        fullText: String,
        regionStart: Int,
        regionEnd: Int,
        idx: TextLineIndex,
        framework: String,
        bindings: MutableMap<String, FrameworkBindingDecl>,
        componentImports: MutableMap<String, FrameworkComponentImport>,
    ) {
        val masked = maskJsCommentsPreservingOffsets(fullText, regionStart, regionEnd)
        val slice = masked.substring(regionStart, regionEnd)
        val rawSlice = fullText.substring(regionStart, regionEnd)

        // 1. Default component imports (`import UserCard from './UserCard.vue'` / `.svelte`)
        val compImportRegex = Regex(
            """(?m)^\s*import\s+([A-Z][A-Za-z0-9_${'$'}]*)\s+from\s+(['"])([^'"]+\.(?:vue|svelte|tsx|jsx))\2\s*;?""",
        )
        for (m in compImportRegex.findAll(slice)) {
            val nameGrp = m.groups[1] ?: continue
            val specGrp = m.groups[3] ?: continue
            componentImports[nameGrp.value] = FrameworkComponentImport(
                localName = nameGrp.value,
                framework = framework,
                file = path,
                nameRange = idx.range(regionStart + nameGrp.range.first, regionStart + nameGrp.range.last + 1),
                rawSpecifier = specGrp.value,
                specifierRange = idx.range(regionStart + specGrp.range.first, regionStart + specGrp.range.last + 1),
            )
        }

        // 2. Direct variable / reactive / rune declarations (`const count = ref(0)`, `let count = $state(0)`, `export let title = ''`)
        val varDeclRegex = Regex(
            """(?m)^[ \t]*(export\s+)?(const|let|var)\s+([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*(?::[^=;\r\n]+)?(?:=\s*([^\r\n;]+))?[ \t]*;?""",
        )
        for (m in varDeclRegex.findAll(slice)) {
            val isExported = m.groups[1] != null
            val kw = m.groups[2]?.value ?: "const"
            val nameGrp = m.groups[3] ?: continue
            val initText = m.groups[4]?.let { rawSlice.substring(it.range.first, it.range.last + 1).trim() }.orEmpty()
            val name = nameGrp.value
            if (name in JS_KEYWORDS) continue
            val kind = when {
                framework == "Svelte" && initText.startsWith("\$state") -> "rune (\$state)"
                framework == "Svelte" && initText.startsWith("\$derived") -> "rune (\$derived)"
                framework == "Svelte" && isExported -> "prop"
                framework == "Vue" && initText.startsWith("ref(") || initText.startsWith("ref<") -> "ref"
                framework == "Vue" && (initText.startsWith("computed(") || initText.startsWith("computed<")) -> "computed"
                framework == "Vue" && (initText.startsWith("reactive(") || initText.startsWith("reactive<")) -> "reactive"
                initText.contains("=>") -> "function"
                else -> kw
            }
            val stmtSnippet = rawSlice.substring(m.range.first, m.range.last + 1).trim()
            bindings.putIfAbsent(
                name,
                FrameworkBindingDecl(
                    name = name,
                    kind = kind,
                    framework = framework,
                    file = path,
                    nameRange = idx.range(regionStart + nameGrp.range.first, regionStart + nameGrp.range.last + 1),
                    statementRange = idx.range(regionStart + m.range.first, regionStart + m.range.last + 1),
                    detail = stmtSnippet,
                ),
            )
        }

        // 3. Object destructuring (`const { title, count = 0 } = defineProps<...>()` or `let { title } = $props()`)
        val destructRegex = Regex(
            """(?m)^[ \t]*(?:const|let|var)\s*\{([^}]+)\}\s*(?::[^=]+)?=\s*([^\r\n;]+);?""",
        )
        for (m in destructRegex.findAll(slice)) {
            val patternGrp = m.groups[1] ?: continue
            val rhsText = m.groups[2]?.value?.trim().orEmpty()
            val isPropSource = rhsText.contains("defineProps") || rhsText.contains("\$props")
            val kind = if (isPropSource) "prop" else "binding"
            val stmtRange = idx.range(regionStart + m.range.first, regionStart + m.range.last + 1)
            val stmtSnippet = rawSlice.substring(m.range.first, m.range.last + 1).trim()
            for ((propLocalName, relRange) in extractDestructuredBindingsWithOffsets(patternGrp.value)) {
                val absStart = regionStart + patternGrp.range.first + relRange.first
                val absEnd = regionStart + patternGrp.range.first + relRange.second
                bindings.putIfAbsent(
                    propLocalName,
                    FrameworkBindingDecl(
                        name = propLocalName,
                        kind = kind,
                        framework = framework,
                        file = path,
                        nameRange = idx.range(absStart, absEnd),
                        statementRange = stmtRange,
                        detail = stmtSnippet,
                    ),
                )
            }
        }

        // 4. Standalone Vue `defineProps<{ title: string; count?: number }>()` or `defineProps(['title'])`
        if (framework == "Vue") {
            val tsPropsRegex = Regex("""defineProps\s*<\s*\{([^}]*)\}\s*>\s*\(\s*\)""")
            for (m in tsPropsRegex.findAll(slice)) {
                val bodyGrp = m.groups[1] ?: continue
                val stmtRange = idx.range(regionStart + m.range.first, regionStart + m.range.last + 1)
                for (pm in Regex("""(?m)^\s*(?:readonly\s+)?([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*\??\s*:([^\r\n;,]+)""").findAll(bodyGrp.value)) {
                    val pName = pm.groups[1] ?: continue
                    val pType = pm.groups[2]?.value?.trim().orEmpty()
                    val absStart = regionStart + bodyGrp.range.first + pName.range.first
                    val absEnd = regionStart + bodyGrp.range.first + pName.range.last + 1
                    bindings.putIfAbsent(
                        pName.value,
                        FrameworkBindingDecl(
                            name = pName.value,
                            kind = "prop",
                            framework = "Vue",
                            file = path,
                            nameRange = idx.range(absStart, absEnd),
                            statementRange = stmtRange,
                            detail = "${pName.value}: $pType",
                        ),
                    )
                }
            }
        }

        // 5. Svelte 4 reactive label declarations (`$: doubled = count * 2`)
        if (framework == "Svelte") {
            val reactiveRegex = Regex("""(?m)^[ \t]*\$:\s*([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*=\s*([^\r\n;]+);?""")
            for (m in reactiveRegex.findAll(slice)) {
                val nameGrp = m.groups[1] ?: continue
                if (nameGrp.value in bindings) continue
                bindings[nameGrp.value] = FrameworkBindingDecl(
                    name = nameGrp.value,
                    kind = "reactive (\$:)",
                    framework = "Svelte",
                    file = path,
                    nameRange = idx.range(regionStart + nameGrp.range.first, regionStart + nameGrp.range.last + 1),
                    statementRange = idx.range(regionStart + m.range.first, regionStart + m.range.last + 1),
                    detail = rawSlice.substring(m.range.first, m.range.last + 1).trim(),
                )
            }
        }

        // 6. Function declarations (`function increment(step = 1) { ... }`)
        val fnRegex = Regex(
            """(?m)^[ \t]*(?:export\s+)?(?:async\s+)?function\s+([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*\(([^)]*)\)\s*(?::[^{\r\n]+)?\{""",
        )
        for (m in fnRegex.findAll(slice)) {
            val nameGrp = m.groups[1] ?: continue
            val openBrace = regionStart + m.range.last
            val closeBrace = findBalancedBraceInMasked(masked, openBrace)
            val fnEnd = if (closeBrace > openBrace) closeBrace + 1 else (regionStart + m.range.last + 1)
            val sigSnippet = rawSlice.substring(m.range.first, m.range.last).trim()
            bindings.putIfAbsent(
                nameGrp.value,
                FrameworkBindingDecl(
                    name = nameGrp.value,
                    kind = "function",
                    framework = framework,
                    file = path,
                    nameRange = idx.range(regionStart + nameGrp.range.first, regionStart + nameGrp.range.last + 1),
                    statementRange = idx.range(regionStart + m.range.first, fnEnd),
                    detail = sigSnippet,
                ),
            )
        }
    }

    private fun extractAngularClassMembers(
        scriptPath: Path,
        fullText: String,
        maskedText: String,
        bodyStart: Int,
        bodyEnd: Int,
        idx: TextLineIndex,
        bindings: MutableMap<String, FrameworkBindingDecl>,
    ) {
        var i = bodyStart
        while (i < bodyEnd) {
            while (i < bodyEnd && maskedText[i].isWhitespace()) i++
            if (i >= bodyEnd) break
            val memberStart = i

            // Skip optional decorators (`@Input()`, `@Output()`, `@ViewChild(...)`)
            var decoratorKind: String? = null
            while (i < bodyEnd && maskedText[i] == '@') {
                val decStart = i + 1
                var p = decStart
                while (p < bodyEnd && (maskedText[p].isLetterOrDigit() || maskedText[p] == '_')) p++
                val decName = maskedText.substring(decStart, p)
                if (decName == "Input") decoratorKind = "input"
                if (decName == "Output") decoratorKind = "output"
                while (p < bodyEnd && maskedText[p].isWhitespace()) p++
                if (p < bodyEnd && maskedText[p] == '(') {
                    val closeParen = findBalancedDelimiter(maskedText, p, '(', ')')
                    p = if (closeParen > p) closeParen + 1 else p + 1
                }
                i = p
                while (i < bodyEnd && maskedText[i].isWhitespace()) i++
            }

            // Skip TypeScript modifiers (`public`, `protected`, `private`, `readonly`, `async`, `override`, `get`, `set`)
            var isGetter = false
            while (i < bodyEnd) {
                val wStart = i
                while (i < bodyEnd && (maskedText[i].isLetterOrDigit() || maskedText[i] == '_')) i++
                val word = maskedText.substring(wStart, i)
                if (word in setOf("public", "protected", "private", "readonly", "async", "override", "static")) {
                    while (i < bodyEnd && maskedText[i].isWhitespace()) i++
                    continue
                }
                if ((word == "get" || word == "set") && i < bodyEnd && maskedText[i].isWhitespace()) {
                    var peek = i
                    while (peek < bodyEnd && maskedText[peek].isWhitespace()) peek++
                    if (peek < bodyEnd && isJsIdentStart(maskedText[peek])) {
                        isGetter = word == "get"
                        i = peek
                        break
                    }
                }
                i = wStart
                break
            }

            if (i >= bodyEnd || !isJsIdentStart(maskedText[i])) {
                // Advance to next semicolon or end of block
                if (i < bodyEnd && maskedText[i] == '{') {
                    val close = findBalancedBraceInMasked(maskedText, i)
                    i = if (close > i) close + 1 else i + 1
                } else {
                    while (i < bodyEnd && maskedText[i] != ';' && maskedText[i] != '\n') i++
                    if (i < bodyEnd) i++
                }
                continue
            }

            val nameStart = i
            while (i < bodyEnd && isJsIdentPart(maskedText[i])) i++
            val nameEnd = i
            val memberName = fullText.substring(nameStart, nameEnd)

            while (i < bodyEnd && maskedText[i].isWhitespace()) i++

            // Generic method type params `<T>`
            if (i < bodyEnd && maskedText[i] == '<') {
                val closeAngle = findBalancedDelimiter(maskedText, i, '<', '>')
                if (closeAngle > i) {
                    i = closeAngle + 1
                    while (i < bodyEnd && maskedText[i].isWhitespace()) i++
                }
            }

            if (i < bodyEnd && maskedText[i] == '(') {
                // Method or constructor
                val closeParen = findBalancedDelimiter(maskedText, i, '(', ')')
                var p = if (closeParen > i) closeParen + 1 else i + 1
                while (p < bodyEnd && maskedText[p] != '{' && maskedText[p] != ';') p++
                val stmtEnd = if (p < bodyEnd && maskedText[p] == '{') {
                    val cb = findBalancedBraceInMasked(maskedText, p)
                    if (cb > p) cb + 1 else p + 1
                } else {
                    (p + 1).coerceAtMost(bodyEnd)
                }
                if (memberName != "constructor") {
                    val sigEnd = p.coerceAtMost(bodyEnd)
                    val detail = fullText.substring(memberStart, sigEnd).trim().replace(Regex("""\s+"""), " ")
                    bindings.putIfAbsent(
                        memberName,
                        FrameworkBindingDecl(
                            name = memberName,
                            kind = if (isGetter) "getter" else "method",
                            framework = "Angular",
                            file = scriptPath,
                            nameRange = idx.range(nameStart, nameEnd),
                            statementRange = idx.range(memberStart, stmtEnd),
                            detail = detail,
                        ),
                    )
                }
                i = stmtEnd
                continue
            }

            // Field / signal / input() / output() declaration up to top-level `;` or newline
            var p = i
            var parenDepth = 0
            var braceDepth = 0
            var bracketDepth = 0
            while (p < bodyEnd) {
                val ch = maskedText[p]
                when (ch) {
                    '(' -> parenDepth++
                    ')' -> if (parenDepth > 0) parenDepth--
                    '{' -> braceDepth++
                    '}' -> if (braceDepth > 0) braceDepth-- else break
                    '[' -> bracketDepth++
                    ']' -> if (bracketDepth > 0) bracketDepth--
                    ';' -> if (parenDepth == 0 && braceDepth == 0 && bracketDepth == 0) {
                        p++
                        break
                    }
                    '\n' -> if (parenDepth == 0 && braceDepth == 0 && bracketDepth == 0 && p > nameEnd) {
                        var next = p + 1
                        while (next < bodyEnd && (maskedText[next] == ' ' || maskedText[next] == '\t')) next++
                        if (next >= bodyEnd || maskedText[next] != '=') {
                            break
                        }
                    }
                }
                p++
            }
            val rawDecl = fullText.substring(memberStart, p).trim()
            val kind = when {
                decoratorKind != null -> decoratorKind
                Regex("""=\s*(?:signal|computed)\b""").containsMatchIn(rawDecl) -> "signal"
                Regex("""=\s*input(?:\.required)?\b""").containsMatchIn(rawDecl) -> "input"
                Regex("""=\s*output\b""").containsMatchIn(rawDecl) -> "output"
                else -> "field"
            }
            bindings.putIfAbsent(
                memberName,
                FrameworkBindingDecl(
                    name = memberName,
                    kind = kind,
                    framework = "Angular",
                    file = scriptPath,
                    nameRange = idx.range(nameStart, nameEnd),
                    statementRange = idx.range(memberStart, p),
                    detail = rawDecl.replace(Regex("""\s+"""), " "),
                ),
            )
            i = p.coerceAtLeast(nameEnd + 1)
        }
    }

    // ── Template expression & control-flow scanners ───────────────────────────

    private fun isVueExpressionAttribute(attrLower: String): Boolean =
        attrLower.startsWith(":") ||
            attrLower.startsWith("@") ||
            attrLower.startsWith("v-bind:") ||
            attrLower == "v-bind" ||
            attrLower.startsWith("v-on:") ||
            attrLower.startsWith("v-model") ||
            attrLower in setOf("v-if", "v-else-if", "v-show", "v-text", "v-html")

    private fun isAngularExpressionAttribute(attrName: String, attrLower: String): Boolean =
        (attrName.startsWith("[") && attrName.endsWith("]")) ||
            (attrName.startsWith("(") && attrName.endsWith(")")) ||
            (attrName.startsWith("[(") && attrName.endsWith(")]")) ||
            attrName in setOf("*ngIf", "*ngSwitch", "*ngSwitchCase") ||
            attrLower.startsWith("bind-") ||
            attrLower.startsWith("on-") ||
            attrLower.startsWith("bindon-")

    private fun collectExcludedMarkupRegions(
        content: String,
        htmlAst: HtmlDocumentAst,
    ): List<IntRange> {
        val out = ArrayList<IntRange>()
        for (st in htmlAst.embeddedStyles) {
            out.add(st.contentStartOffset..st.contentEndOffset)
        }
        for (sc in htmlAst.embeddedScripts) {
            out.add(sc.contentStartOffset..sc.contentEndOffset)
        }
        var from = 0
        while (from < content.length) {
            val cStart = content.indexOf("<!--", from)
            if (cStart < 0) break
            val cEnd = content.indexOf("-->", cStart + 4)
            if (cEnd < 0) {
                out.add(cStart until content.length)
                break
            }
            out.add(cStart..(cEnd + 2))
            from = cEnd + 3
        }
        return out
    }

    private fun isOffsetExcluded(offset: Int, excluded: List<IntRange>): Boolean =
        excluded.any { offset in it }

    private fun scanMustacheRegions(
        path: Path,
        content: String,
        idx: TextLineIndex,
        excludedRegions: List<IntRange>,
        allowPipes: Boolean,
        localScopes: List<Pair<SourceRange, Set<String>>>,
        knownBindings: Set<String>,
        outReferences: MutableList<FrameworkReference>,
        unresolvedCollector: MutableList<Pair<String, SourceRange>>?,
    ) {
        var from = 0
        val n = content.length
        while (from < n) {
            val open = content.indexOf("{{", from)
            if (open < 0) break
            if (isOffsetExcluded(open, excludedRegions)) {
                from = open + 2
                continue
            }
            val close = content.indexOf("}}", open + 2)
            if (close < 0) break
            collectScopedExpressionReferences(
                path = path,
                text = content,
                regionStart = open + 2,
                regionEnd = close,
                idx = idx,
                localScopes = localScopes,
                knownBindings = knownBindings,
                outReferences = outReferences,
                allowPipes = allowPipes,
                unresolvedCollector = unresolvedCollector,
            )
            from = close + 2
        }
    }

    private fun scanAngularControlFlowBlocks(
        path: Path,
        content: String,
        idx: TextLineIndex,
        excludedRegions: List<IntRange>,
        localScopes: MutableList<Pair<SourceRange, Set<String>>>,
        knownBindings: Set<String>,
        outReferences: MutableList<FrameworkReference>,
        unresolvedCollector: MutableList<Pair<String, SourceRange>>?,
    ) {
        val blockRegex = Regex("""@(if|else\s+if|for|switch|case)\s*\(""")
        for (m in blockRegex.findAll(content)) {
            if (isOffsetExcluded(m.range.first, excludedRegions)) continue
            val kw = m.groupValues[1].replace(Regex("""\s+"""), " ")
            val openParen = m.range.last
            val closeParen = findBalancedDelimiter(content, openParen, '(', ')')
            if (closeParen <= openParen) continue
            var p = closeParen + 1
            while (p < content.length && content[p].isWhitespace()) p++
            val bodyOpenBrace = if (p < content.length && content[p] == '{') p else -1
            val bodyCloseBrace = if (bodyOpenBrace >= 0) findBalancedBraceInMasked(content, bodyOpenBrace) else -1

            if (kw == "for") {
                val header = content.substring(openParen + 1, closeParen)
                val forMatch = Regex("""^\s*([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s+of\s+([^;]+)(?:;\s*track\s+(.+))?$""").find(header)
                if (forMatch != null) {
                    val itemVar = forMatch.groupValues[1]
                    if (bodyOpenBrace >= 0 && bodyCloseBrace > bodyOpenBrace) {
                        localScopes.add(idx.range(openParen, bodyCloseBrace + 1) to setOf(itemVar))
                    }
                    val collGrp = forMatch.groups[2]!!
                    collectScopedExpressionReferences(
                        path = path,
                        text = content,
                        regionStart = openParen + 1 + collGrp.range.first,
                        regionEnd = openParen + 1 + collGrp.range.last + 1,
                        idx = idx,
                        localScopes = localScopes,
                        knownBindings = knownBindings,
                        outReferences = outReferences,
                        allowPipes = true,
                        unresolvedCollector = unresolvedCollector,
                    )
                    val trackGrp = forMatch.groups[3]
                    if (trackGrp != null) {
                        collectScopedExpressionReferences(
                            path = path,
                            text = content,
                            regionStart = openParen + 1 + trackGrp.range.first,
                            regionEnd = openParen + 1 + trackGrp.range.last + 1,
                            idx = idx,
                            localScopes = localScopes,
                            knownBindings = knownBindings,
                            outReferences = outReferences,
                            allowPipes = false,
                            unresolvedCollector = unresolvedCollector,
                        )
                    }
                }
            } else {
                collectScopedExpressionReferences(
                    path = path,
                    text = content,
                    regionStart = openParen + 1,
                    regionEnd = closeParen,
                    idx = idx,
                    localScopes = localScopes,
                    knownBindings = knownBindings,
                    outReferences = outReferences,
                    allowPipes = true,
                    unresolvedCollector = unresolvedCollector,
                )
            }
        }
    }

    private fun scanSvelteTemplateRegions(
        path: Path,
        content: String,
        idx: TextLineIndex,
        htmlAst: HtmlDocumentAst,
        excludedRegions: List<IntRange>,
        localScopes: MutableList<Pair<SourceRange, Set<String>>>,
        knownBindings: Set<String>,
        outReferences: MutableList<FrameworkReference>,
    ) {
        val tagRanges = ArrayList<IntRange>()
        for (el in htmlAst.allElements) {
            tagRanges.add(idx.offsetAt(el.openTagRange.start) until idx.offsetAt(el.openTagRange.end))
        }
        val allExcluded = excludedRegions + tagRanges
        scanSvelteMarkupBraces(path, content, 0, content.length, idx, localScopes, knownBindings, outReferences, allExcluded)
    }

    private fun scanSvelteMarkupBraces(
        path: Path,
        content: String,
        regionStart: Int,
        regionEnd: Int,
        idx: TextLineIndex,
        localScopes: MutableList<Pair<SourceRange, Set<String>>>,
        knownBindings: Set<String>,
        outReferences: MutableList<FrameworkReference>,
        excludedRegions: List<IntRange> = emptyList(),
    ) {
        var i = regionStart
        while (i < regionEnd) {
            val open = content.indexOf('{', i)
            if (open < 0 || open >= regionEnd) break
            if (isOffsetExcluded(open, excludedRegions)) {
                i = open + 1
                continue
            }
            val close = findBalancedBraceInMasked(content, open)
            if (close < 0 || close >= regionEnd) break
            val inner = content.substring(open + 1, close)
            val trimmed = inner.trim()
            when {
                trimmed.startsWith("/") || trimmed == ":else" -> {
                    // Closing block `{/if}`, `{/each}` or `{:else}`
                }
                trimmed.startsWith("#each ") -> {
                    val afterKw = inner.indexOf("#each") + 5
                    val body = inner.substring(afterKw)
                    val asMatch = Regex("""\bas\b""").find(body)
                    if (asMatch != null) {
                        val rhsEnd = open + 1 + afterKw + asMatch.range.first
                        collectScopedExpressionReferences(
                            path, content, open + 1 + afterKw, rhsEnd, idx, localScopes, knownBindings, outReferences,
                        )
                        val lhsVars = extractPatternIdentifiers(body.substring(asMatch.range.last + 1))
                        if (lhsVars.isNotEmpty()) {
                            val endEach = content.indexOf("{/each}", close + 1).let { if (it >= 0) it else regionEnd }
                            localScopes.add(idx.range(close + 1, endEach) to lhsVars)
                        }
                    } else {
                        collectScopedExpressionReferences(
                            path, content, open + 1 + afterKw, close, idx, localScopes, knownBindings, outReferences,
                        )
                    }
                }
                trimmed.startsWith("#if ") || trimmed.startsWith("#key ") || trimmed.startsWith("#await ") ||
                    trimmed.startsWith("@html ") || trimmed.startsWith(":else if ") -> {
                    val exprOffset = when {
                        trimmed.startsWith(":else if ") -> inner.indexOf(":else if") + 8
                        else -> inner.indexOfFirst { it.isWhitespace() }.coerceAtLeast(1)
                    }
                    collectScopedExpressionReferences(
                        path, content, open + 1 + exprOffset, close, idx, localScopes, knownBindings, outReferences,
                    )
                }
                trimmed.startsWith("@const ") -> {
                    val eq = inner.indexOf('=')
                    if (eq > 0) {
                        val localName = inner.substring(inner.indexOf("@const") + 6, eq).trim()
                        if (localName.isNotEmpty()) {
                            localScopes.add(idx.range(open, regionEnd) to setOf(localName))
                        }
                        collectScopedExpressionReferences(
                            path, content, open + 1 + eq + 1, close, idx, localScopes, knownBindings, outReferences,
                        )
                    }
                }
                else -> {
                    collectScopedExpressionReferences(
                        path, content, open + 1, close, idx, localScopes, knownBindings, outReferences,
                    )
                }
            }
            i = close + 1
        }
    }

    private fun collectScopedExpressionReferences(
        path: Path,
        text: String,
        regionStart: Int,
        regionEnd: Int,
        idx: TextLineIndex,
        localScopes: List<Pair<SourceRange, Set<String>>>,
        knownBindings: Set<String>,
        outReferences: MutableList<FrameworkReference>,
        allowPipes: Boolean = false,
        unresolvedCollector: MutableList<Pair<String, SourceRange>>? = null,
    ) {
        if (regionStart >= regionEnd) return
        val masked = maskJsCommentsPreservingOffsets(text, regionStart, regionEnd)
        val candidates = scanAllJsRootIdentifiers(masked, regionStart, regionEnd, idx, allowPipes)
        for ((ident, range) in candidates) {
            val isLocal = localScopes.any { (scopeRange, names) ->
                ident in names && TextLineIndex.contains(scopeRange, range.start)
            }
            if (isLocal) continue
            if (ident in knownBindings) {
                outReferences.add(FrameworkReference(ident, path, range))
            } else if (unresolvedCollector != null && ident !in IMPLICIT_TEMPLATE_GLOBALS) {
                unresolvedCollector.add(ident to range)
            }
        }
    }

    /**
     * Scans a JS/TS expression region `[regionStart, regionEnd)` and returns every root
     * identifier token `(name, range)` — skipping string literals, property accesses after
     * `.` / `?.`, object-literal keys `{ active: expr }`, JS keywords, and Angular pipe names
     * (`expr | uppercase` when [allowPipes] is true).
     */
    private fun scanAllJsRootIdentifiers(
        maskedText: String,
        regionStart: Int,
        regionEnd: Int,
        idx: TextLineIndex,
        allowPipes: Boolean = false,
    ): List<Pair<String, SourceRange>> {
        val out = ArrayList<Pair<String, SourceRange>>()
        var i = regionStart
        var ternaryDepth = 0

        while (i < regionEnd) {
            val c = maskedText[i]
            if (c == '"' || c == '\'' || c == '`') {
                val q = c
                i++
                while (i < regionEnd) {
                    if (maskedText[i] == '\\') {
                        i += 2
                        continue
                    }
                    if (q == '`' && maskedText[i] == '$' && i + 1 < regionEnd && maskedText[i + 1] == '{') {
                        val interpClose = findBalancedBraceInMasked(maskedText, i + 1)
                        if (interpClose in (i + 2) until regionEnd) {
                            out.addAll(scanAllJsRootIdentifiers(maskedText, i + 2, interpClose, idx, false))
                            i = interpClose + 1
                            continue
                        }
                    }
                    if (maskedText[i] == q) {
                        i++
                        break
                    }
                    i++
                }
                continue
            }

            if (c == '?' && (i + 1 >= regionEnd || (maskedText[i + 1] != '.' && maskedText[i + 1] != '?'))) {
                ternaryDepth++
                i++
                continue
            }
            if (c == ':' && ternaryDepth > 0) {
                ternaryDepth--
                i++
                continue
            }

            // Angular single-pipe `| pipeName` (not `||`)
            if (allowPipes && c == '|' &&
                (i + 1 >= regionEnd || maskedText[i + 1] != '|') &&
                (i == regionStart || maskedText[i - 1] != '|')
            ) {
                i++
                while (i < regionEnd && maskedText[i].isWhitespace()) i++
                while (i < regionEnd && isJsIdentPart(maskedText[i])) i++
                continue
            }

            if (isJsIdentStart(c)) {
                val idStart = i
                while (i < regionEnd && isJsIdentPart(maskedText[i])) i++
                val idEnd = i
                val ident = maskedText.substring(idStart, idEnd)
                if (ident in JS_KEYWORDS) continue

                // Check preceding non-whitespace character for `.` (member access)
                var prev = idStart - 1
                while (prev >= regionStart && maskedText[prev].isWhitespace()) prev--
                if (prev >= regionStart && maskedText[prev] == '.') continue

                // Check following non-whitespace character for object-literal property key `key: val`
                var next = idEnd
                while (next < regionEnd && maskedText[next].isWhitespace()) next++
                if (next < regionEnd && maskedText[next] == ':' && ternaryDepth == 0) {
                    continue
                }

                out.add(ident to idx.range(idStart, idEnd))
                continue
            }

            i++
        }
        return out
    }

    private fun extractPatternIdentifiers(rawPattern: String): Set<String> {
        val cleaned = rawPattern.substringBefore('(') // strip Svelte `(item.id)` key suffix if present
        val out = LinkedHashSet<String>()
        for (m in Regex("""\b([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\b""").findAll(cleaned)) {
            val id = m.groupValues[1]
            if (id !in JS_KEYWORDS) out.add(id)
        }
        return out
    }

    private fun extractDestructuredBindingsWithOffsets(pattern: String): List<Pair<String, Pair<Int, Int>>> {
        val out = ArrayList<Pair<String, Pair<Int, Int>>>()
        var segStart = 0
        var depth = 0
        for (i in 0..pattern.length) {
            val ch = if (i < pattern.length) pattern[i] else ','
            when (ch) {
                '{', '[', '(' -> depth++
                '}', ']', ')' -> if (depth > 0) depth--
                ',' -> if (depth == 0) {
                    val seg = pattern.substring(segStart, i)
                    val beforeDefault = seg.substringBefore('=')
                    val colonIdx = beforeDefault.indexOf(':')
                    val targetSlice = if (colonIdx >= 0) beforeDefault.substring(colonIdx + 1) else beforeDefault
                    val targetBaseOffset = segStart + if (colonIdx >= 0) colonIdx + 1 else 0
                    val idMatch = Regex("""\b([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\b""").find(targetSlice)
                    if (idMatch != null && idMatch.value !in JS_KEYWORDS) {
                        out.add(
                            idMatch.value to
                                ((targetBaseOffset + idMatch.range.first) to (targetBaseOffset + idMatch.range.last + 1)),
                        )
                    }
                    segStart = i + 1
                }
            }
        }
        return out
    }

    private fun maskJsCommentsPreservingOffsets(text: String, start: Int, end: Int): String {
        val chars = text.toCharArray()
        var i = start.coerceAtLeast(0)
        val limit = end.coerceAtMost(chars.size)
        while (i < limit) {
            val c = chars[i]
            if (c == '"' || c == '\'' || c == '`') {
                val q = c
                i++
                while (i < limit) {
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
            if (c == '/' && i + 1 < limit && chars[i + 1] == '/') {
                while (i < limit && chars[i] != '\n' && chars[i] != '\r') {
                    chars[i] = ' '
                    i++
                }
                continue
            }
            if (c == '/' && i + 1 < limit && chars[i + 1] == '*') {
                chars[i] = ' '
                chars[i + 1] = ' '
                i += 2
                while (i < limit) {
                    if (chars[i] == '*' && i + 1 < limit && chars[i + 1] == '/') {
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

    private fun findBalancedBraceInMasked(text: String, openBraceOffset: Int): Int =
        findBalancedDelimiter(text, openBraceOffset, '{', '}')

    private fun findBalancedDelimiter(text: String, openOffset: Int, openCh: Char, closeCh: Char): Int {
        var depth = 0
        var i = openOffset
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
            if (c == openCh) {
                depth++
            } else if (c == closeCh) {
                depth--
                if (depth <= 0) return i
            }
            i++
        }
        return -1
    }

    private fun isJsIdentStart(c: Char): Boolean = c.isLetter() || c == '_' || c == '$'
    private fun isJsIdentPart(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '$'
}
