package org.refactorkit.web

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdit
import org.refactorkit.core.WorkspaceEdit
import java.nio.file.Path

/**
 * WAL-gated refactoring planner and `DiagnosticsGate` for HTML, CSS, CSS Modules,
 * and cross-file JSX/TSX selector/custom-property references.
 */
object WebManagedRefactoringService {
    private val CSS_IDENT_PATTERN = Regex("""^[A-Za-z_][A-Za-z0-9_-]*$""")
    private val DOM_ID_PATTERN = Regex("""^[A-Za-z_][A-Za-z0-9_:-]*$""")
    private val CUSTOM_PROP_BODY_PATTERN = Regex("""^[A-Za-z0-9][A-Za-z0-9_-]*$""")
    private val JS_FRAMEWORK_IDENT_PATTERN = Regex("""^[A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*$""")
    private val PASCAL_COMPONENT_PATTERN = Regex("""^[A-Z][A-Za-z0-9_${'$'}]*$""")
    private val JS_RESERVED_WORDS = setOf(
        "break", "case", "catch", "class", "const", "continue", "debugger", "default",
        "delete", "do", "else", "enum", "export", "extends", "false", "finally", "for",
        "function", "if", "import", "in", "instanceof", "let", "new", "null", "return",
        "super", "switch", "this", "throw", "true", "try", "typeof", "var", "void", "while", "with", "yield",
    )

    fun isValidWebIdentifierInput(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 128) return false
        return when {
            trimmed.startsWith("--") -> CUSTOM_PROP_BODY_PATTERN.matches(trimmed.removePrefix("--"))
            trimmed.startsWith(".") -> CSS_IDENT_PATTERN.matches(trimmed.removePrefix("."))
            trimmed.startsWith("#") -> DOM_ID_PATTERN.matches(trimmed.removePrefix("#"))
            else -> DOM_ID_PATTERN.matches(trimmed) || JS_FRAMEWORK_IDENT_PATTERN.matches(trimmed)
        }
    }

    fun previewRename(
        snapshot: ProjectSnapshot,
        client: WebWorkspaceSemanticClient,
        relativePath: Path,
        position: SourcePosition,
        rawNewName: String,
    ): PatchPlan {
        val resolved = client.resolveCursorTargetForRefactoring(relativePath, position)
            ?: return refusedPlan(
                snapshot = snapshot,
                operation = "renameSymbol",
                code = "web.renameTargetNotFound",
                summary = "Place the cursor on a CSS selector (`.class`, `#id`, `@keyframes`), custom property (`--var`), HTML `class`/`id`, or Vue/Svelte/Angular component binding.",
            )

        val (target, occurrences) = resolved
        if (occurrences.isEmpty()) {
            return refusedPlan(
                snapshot = snapshot,
                operation = "renameSymbol",
                code = "web.renameNoOccurrences",
                summary = "No verified workspace references were found for '${target.canonicalName}'.",
            )
        }

        val normalizedNewName = normalizeNewNameForKind(target.kind, rawNewName)
            ?: return refusedPlan(
                snapshot = snapshot,
                operation = "renameSymbol",
                code = "web.invalidIdentifier",
                summary = "Invalid ${target.kind.name.lowercase().replace('_', ' ')} identifier: '$rawNewName'.",
            )

        if (normalizedNewName == target.canonicalName) {
            return refusedPlan(
                snapshot = snapshot,
                operation = "renameSymbol",
                code = "web.renameUnchanged",
                summary = "New name '$normalizedNewName' is identical to the current name.",
            )
        }

        val editsByFile = LinkedHashMap<Path, MutableList<TextEdit>>()
        for (occ in occurrences) {
            val fileEdits = editsByFile.getOrPut(occ.file.normalize()) { ArrayList() }
            val moduleAccess = occ.cssModuleAccess
            if (moduleAccess != null && moduleAccess.accessKind == CssModuleAccessKind.DOT) {
                val camelCandidate = if (JsxCssReferenceScanner.isValidJsIdentifier(normalizedNewName)) {
                    normalizedNewName
                } else {
                    null
                }
                if (camelCandidate != null) {
                    fileEdits.add(TextEdit(moduleAccess.memberRange, camelCandidate))
                } else {
                    fileEdits.add(TextEdit(moduleAccess.rewriteSuffixRange, "[\"$normalizedNewName\"]"))
                }
            } else if (occ.svelteShorthandPropName != null && occ.svelteShorthandFullRange != null) {
                fileEdits.add(TextEdit(occ.svelteShorthandFullRange, "${occ.svelteShorthandPropName}={$normalizedNewName}"))
            } else if (occ.isKebabComponentTag) {
                fileEdits.add(TextEdit(occ.range, JsxCssReferenceScanner.camelToKebab(normalizedNewName)))
            } else {
                fileEdits.add(TextEdit(occ.range, normalizedNewName))
            }
        }

        val fileModifyEdits = ArrayList<FileEdit>()
        for ((file, rawEdits) in editsByFile) {
            val deduped = deduplicateAndSortEdits(rawEdits) ?: return refusedPlan(
                snapshot = snapshot,
                operation = "renameSymbol",
                code = "web.overlappingEdits",
                summary = "Refused overlapping edits in ${ProtocolPath.serialize(file)}.",
            )
            fileModifyEdits.add(FileEdit.Modify(file, deduped))
        }

        val label = when (target.kind) {
            WebSymbolKind.CSS_CLASS -> "CSS class '.${target.canonicalName}' to '.$normalizedNewName'"
            WebSymbolKind.DOM_ID -> "ID '#${target.canonicalName}' to '#$normalizedNewName'"
            WebSymbolKind.CUSTOM_PROPERTY -> "CSS custom property '${target.canonicalName}' to '$normalizedNewName'"
            WebSymbolKind.KEYFRAMES -> "@keyframes '${target.canonicalName}' to '$normalizedNewName'"
            WebSymbolKind.FRAMEWORK_BINDING -> "component binding '${target.canonicalName}' to '$normalizedNewName'"
            WebSymbolKind.FRAMEWORK_COMPONENT -> "component '<${target.canonicalName}>' to '<$normalizedNewName>'"
            WebSymbolKind.ASSET_PATH -> target.canonicalName
        }

        return PatchPlan(
            operation = "renameSymbol",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Rename $label across ${fileModifyEdits.size} file(s)",
            affectedFiles = fileModifyEdits.map { it.path }.toSet(),
            workspaceEdit = WorkspaceEdit(fileModifyEdits),
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Staged HTML/CSS semantic diagnostics gate will validate the workspace before WAL apply."),
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    fun previewFormat(
        snapshot: ProjectSnapshot,
        source: SourceFile,
    ): PatchPlan {
        val formatted = when {
            WebWorkspaceSemanticClient.isHtmlPath(source.path) -> WebFormatters.formatHtml(source.path, source.content)
            WebWorkspaceSemanticClient.isCssPath(source.path) -> WebFormatters.formatCss(source.path, source.content)
            else -> null
        } ?: return refusedPlan(
            snapshot = snapshot,
            operation = "formatFile",
            code = "web.formatSyntaxError",
            summary = "Cannot format ${ProtocolPath.serialize(source.path)} while it contains syntax errors.",
        )

        if (formatted == source.content) {
            return refusedPlan(
                snapshot = snapshot,
                operation = "formatFile",
                code = "web.alreadyFormatted",
                summary = "${ProtocolPath.serialize(source.path)} is already formatted.",
            )
        }

        return fullFilePlan(
            snapshot = snapshot,
            source = source,
            newContent = formatted,
            operation = "formatFile",
            summary = "Format ${ProtocolPath.serialize(source.path)}",
        )
    }

    fun previewOrganizeImports(
        snapshot: ProjectSnapshot,
        source: SourceFile,
    ): PatchPlan {
        val updated = when {
            WebWorkspaceSemanticClient.isCssPath(source.path) ->
                WebFormatters.organizeCssImports(source.path, source.content)
            WebWorkspaceSemanticClient.isHtmlPath(source.path) ->
                WebFormatters.organizeHtmlHeadStylesheets(source.path, source.content)
            else -> null
        } ?: return refusedPlan(
            snapshot = snapshot,
            operation = "organizeImports",
            code = "web.organizeImportsNoChanges",
            summary = "Stylesheet imports/links in ${ProtocolPath.serialize(source.path)} are already organized.",
        )

        return fullFilePlan(
            snapshot = snapshot,
            source = source,
            newContent = updated,
            operation = "organizeImports",
            summary = "Organize stylesheet imports in ${ProtocolPath.serialize(source.path)}",
        )
    }

    fun previewExtract(
        snapshot: ProjectSnapshot,
        source: SourceFile,
        range: SourceRange,
        requestedName: String?,
    ): PatchPlan {
        if (WebWorkspaceSemanticClient.isCssPath(source.path)) {
            val css = CssSemanticParser.parse(source.path, source.content)
            if (css.parseDiagnostics.any { it.severity == Diagnostic.Severity.ERROR }) {
                return refusedPlan(snapshot, "extractVariable", "css.syntaxError", "Fix CSS syntax errors before extracting a custom property.")
            }
            val sOff = css.lineIndex.offsetAt(range.start)
            val eOff = css.lineIndex.offsetAt(range.end)
            val selected = source.content.substring(sOff, eOff).trim()
            if (selected.isEmpty() || selected.contains('{') || selected.contains('}') || selected.contains(';')) {
                return refusedPlan(snapshot, "extractVariable", "css.invalidExtractSelection", "Select a CSS property value expression to extract into a `:root` custom property.")
            }
            val rawName = requestedName?.trim()?.takeIf { it.isNotEmpty() } ?: "--extracted-token"
            val tokenName = normalizeNewNameForKind(WebSymbolKind.CUSTOM_PROPERTY, rawName)
                ?: return refusedPlan(snapshot, "extractVariable", "css.invalidCustomPropertyName", "Invalid CSS custom property name: '$rawName'.")

            val trimStart = sOff + source.content.substring(sOff, eOff).indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            val trimEnd = sOff + source.content.substring(sOff, eOff).indexOfLast { !it.isWhitespace() }.let { if (it >= 0) it + 1 else (eOff - sOff) }
            val exactRange = css.lineIndex.range(trimStart, trimEnd)

            val edits = WebWorkspaceSemanticClient.buildCssCustomPropertyExtractEdits(
                css = css,
                content = source.content,
                valueRange = exactRange,
                valueText = selected,
                tokenName = tokenName,
            ) ?: return refusedPlan(
                snapshot = snapshot,
                operation = "extractVariable",
                code = "css.duplicateCustomProperty",
                summary = "Custom property '$tokenName' is already declared in `:root`.",
            )
            val sorted = deduplicateAndSortEdits(edits)
                ?: return refusedPlan(snapshot, "extractVariable", "css.overlappingEdits", "Overlapping extract edits.")

            return PatchPlan(
                operation = "extractVariable",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 1.0,
                requiresUserApproval = true,
                summary = "Extract '$selected' to CSS custom property '$tokenName' in ${ProtocolPath.serialize(source.path)}",
                affectedFiles = setOf(source.path),
                workspaceEdit = WorkspaceEdit(listOf(FileEdit.Modify(source.path, sorted))),
                diagnosticsAfterPreview = emptyList(),
                warnings = listOf("Staged CSS semantic diagnostics gate will run before WAL apply."),
                riskLevel = RiskLevel.LOW,
                evidence = RefactoringEvidence.NATIVE_AST,
            )
        }

        if (WebWorkspaceSemanticClient.isHtmlPath(source.path)) {
            val html = HtmlSemanticParser.parse(source.path, source.content)
            if (html.parseDiagnostics.any { it.severity == Diagnostic.Severity.ERROR }) {
                return refusedPlan(snapshot, "extractVariable", "html.syntaxError", "Fix HTML syntax errors before extracting a style class.")
            }
            val rawName = requestedName?.trim()?.takeIf { it.isNotEmpty() } ?: "extracted-style"
            val className = normalizeNewNameForKind(WebSymbolKind.CSS_CLASS, rawName)
                ?: return refusedPlan(snapshot, "extractVariable", "html.invalidClassName", "Invalid CSS class name: '$rawName'.")

            val targetElement = html.allElements.lastOrNull { el ->
                el.attributes.any { it.nameLower == "style" && !it.value.isNullOrBlank() } &&
                    rangesOverlapOrTouch(el.openTagRange, range)
            } ?: return refusedPlan(
                snapshot = snapshot,
                operation = "extractVariable",
                code = "html.noInlineStyleSelected",
                summary = "Place the selection on an HTML element with an inline `style=\"...\"` attribute to extract a `<style>` CSS class.",
            )

            val styleAttr = targetElement.attributes.first { it.nameLower == "style" }
            val inlineDecls = styleAttr.value!!.trim().trimEnd(';')
            val eol = if (source.content.contains("\r\n")) "\r\n" else "\n"
            val edits = ArrayList<TextEdit>()

            val existingClassAttr = targetElement.attributes.firstOrNull { it.nameLower == "class" && it.valueRange != null }
            if (existingClassAttr != null) {
                val endValPos = existingClassAttr.valueRange!!.end
                val sep = if (existingClassAttr.value.isNullOrBlank()) "" else " "
                edits.add(TextEdit(SourceRange(endValPos, endValPos), "$sep$className"))
                val attrStart = html.lineIndex.offsetAt(styleAttr.fullRange.start)
                val removeStart = if (attrStart > 0 && source.content[attrStart - 1] == ' ') {
                    html.lineIndex.positionAt(attrStart - 1)
                } else {
                    styleAttr.fullRange.start
                }
                edits.add(TextEdit(SourceRange(removeStart, styleAttr.fullRange.end), ""))
            } else {
                edits.add(TextEdit(styleAttr.fullRange, "class=\"$className\""))
            }

            val ruleText = ".$className { $inlineDecls; }"
            val firstEmbeddedStyle = html.embeddedStyles.firstOrNull()
            if (firstEmbeddedStyle != null) {
                val insertPos = html.lineIndex.positionAt(firstEmbeddedStyle.contentEndOffset)
                edits.add(TextEdit(SourceRange(insertPos, insertPos), "  $ruleText$eol"))
            } else {
                val head = html.allElements.firstOrNull { it.tagLower == "head" && it.closeTagNameRange != null }
                if (head != null) {
                    val closeLt = html.lineIndex.offsetAt(head.closeTagNameRange!!.start) - 2
                    val insertPos = html.lineIndex.positionAt(closeLt.coerceAtLeast(0))
                    edits.add(TextEdit(SourceRange(insertPos, insertPos), "  <style>${eol}    $ruleText${eol}  </style>${eol}"))
                } else {
                    val topPos = SourcePosition(0, 0)
                    edits.add(TextEdit(SourceRange(topPos, topPos), "<style>${eol}  $ruleText${eol}</style>${eol}"))
                }
            }

            val sorted = deduplicateAndSortEdits(edits)
                ?: return refusedPlan(snapshot, "extractVariable", "html.overlappingEdits", "Overlapping HTML extract edits.")

            return PatchPlan(
                operation = "extractVariable",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 1.0,
                requiresUserApproval = true,
                summary = "Extract inline style to CSS class '.$className' in ${ProtocolPath.serialize(source.path)}",
                affectedFiles = setOf(source.path),
                workspaceEdit = WorkspaceEdit(listOf(FileEdit.Modify(source.path, sorted))),
                diagnosticsAfterPreview = emptyList(),
                warnings = listOf("Staged HTML/CSS semantic diagnostics gate will run before WAL apply."),
                riskLevel = RiskLevel.LOW,
                evidence = RefactoringEvidence.NATIVE_AST,
            )
        }

        return refusedPlan(snapshot, "extractVariable", "web.unsupportedFile", "Unsupported web file for extract.")
    }

    fun diagnosticsGate(
        workspaceRoot: Path,
        secondaryGate: DiagnosticsGate? = null,
    ): DiagnosticsGate = DiagnosticsGate("web-semantic-check") { candidateSnapshot ->
        val client = WebWorkspaceSemanticClient(workspaceRoot)
        for (sf in candidateSnapshot.trackedFiles) {
            if (WebWorkspaceSemanticClient.isWebGraphPath(sf.path)) {
                client.syncDocument(sf.path, sf.content)
            }
        }
        val webErrors = client.diagnostics().filter { it.severity == Diagnostic.Severity.ERROR }
        if (webErrors.isNotEmpty() || secondaryGate == null) {
            webErrors
        } else {
            secondaryGate.provider?.invoke(candidateSnapshot).orEmpty()
                .filter { it.severity == Diagnostic.Severity.ERROR }
        }
    }

    private fun normalizeNewNameForKind(kind: WebSymbolKind, raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 128) return null
        return when (kind) {
            WebSymbolKind.CUSTOM_PROPERTY -> {
                val withDashes = if (trimmed.startsWith("--")) trimmed else "--$trimmed"
                val body = withDashes.removePrefix("--")
                if (CUSTOM_PROP_BODY_PATTERN.matches(body)) withDashes else null
            }
            WebSymbolKind.CSS_CLASS -> {
                val clean = trimmed.removePrefix(".")
                if (CSS_IDENT_PATTERN.matches(clean)) clean else null
            }
            WebSymbolKind.DOM_ID -> {
                val clean = trimmed.removePrefix("#")
                if (DOM_ID_PATTERN.matches(clean)) clean else null
            }
            WebSymbolKind.KEYFRAMES -> {
                if (CSS_IDENT_PATTERN.matches(trimmed)) trimmed else null
            }
            WebSymbolKind.FRAMEWORK_BINDING -> {
                if (JS_FRAMEWORK_IDENT_PATTERN.matches(trimmed) && trimmed !in JS_RESERVED_WORDS) trimmed else null
            }
            WebSymbolKind.FRAMEWORK_COMPONENT -> {
                if (PASCAL_COMPONENT_PATTERN.matches(trimmed) && trimmed !in JS_RESERVED_WORDS) trimmed else null
            }
            WebSymbolKind.ASSET_PATH -> null
        }
    }

    private fun deduplicateAndSortEdits(rawEdits: List<TextEdit>): List<TextEdit>? {
        val unique = rawEdits.distinctBy {
            listOf(
                it.range.start.line,
                it.range.start.character,
                it.range.end.line,
                it.range.end.character,
                it.newText,
            )
        }
        val sortedAsc = unique.sortedWith(
            compareBy<TextEdit>({ it.range.start.line }, { it.range.start.character }, { it.range.end.line }, { it.range.end.character }),
        )
        for (i in 1 until sortedAsc.size) {
            val prev = sortedAsc[i - 1].range
            val curr = sortedAsc[i].range
            val prevBeforeOrEqual = prev.end.line < curr.start.line ||
                (prev.end.line == curr.start.line && prev.end.character <= curr.start.character)
            if (!prevBeforeOrEqual) return null
            if (prev.start == prev.end && curr.start == curr.end && prev.start == curr.start) return null
        }
        return sortedAsc
    }

    private fun fullFilePlan(
        snapshot: ProjectSnapshot,
        source: SourceFile,
        newContent: String,
        operation: String,
        summary: String,
    ): PatchPlan {
        val idx = TextLineIndex(source.content)
        val endPos = idx.positionAt(source.content.length)
        return PatchPlan(
            operation = operation,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = summary,
            affectedFiles = setOf(source.path),
            workspaceEdit = WorkspaceEdit(
                listOf(
                    FileEdit.Modify(
                        source.path,
                        listOf(TextEdit(SourceRange(SourcePosition(0, 0), endPos), newContent)),
                    ),
                ),
            ),
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Staged HTML/CSS semantic diagnostics gate will run before WAL apply."),
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    private fun refusedPlan(
        snapshot: ProjectSnapshot,
        operation: String,
        code: String,
        summary: String,
    ): PatchPlan = PatchPlan(
        operation = operation,
        status = PatchStatus.REFUSED,
        refusalCode = code,
        snapshotHash = snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = true,
        summary = summary,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(emptyList()),
        diagnosticsAfterPreview = emptyList(),
        warnings = emptyList(),
        riskLevel = RiskLevel.LOW,
        evidence = RefactoringEvidence.NATIVE_AST,
    )

    private fun rangesOverlapOrTouch(a: SourceRange, b: SourceRange): Boolean {
        val aBeforeB = a.end.line < b.start.line || (a.end.line == b.start.line && a.end.character < b.start.character)
        val bBeforeA = b.end.line < a.start.line || (b.end.line == a.start.line && b.end.character < a.start.character)
        return !aBeforeB && !bBeforeA
    }
}
