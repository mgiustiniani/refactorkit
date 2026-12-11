package org.refactorkit.kotlin

import org.refactorkit.core.AuthoritativeDiagnosticsEvaluation
import org.refactorkit.core.AuthoritativeDiagnosticsProvider
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.ClasspathEvidence
import org.refactorkit.core.ClasspathEvidenceKind
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Compiler-counterfactual Kotlin/JVM import organization with bounded project layout. */
class KotlinOrganizeImportsPlanner(
    private val kotlin: KotlinLanguageAdapter,
) {
    fun diagnostics(snapshot: ProjectSnapshot): List<Diagnostic> = kotlin.diagnostics(snapshot)

    fun preview(snapshot: ProjectSnapshot, path: Path): PatchPlan =
        plan(snapshot, path, requireCapturedStyle = false) { source, block ->
            prove(snapshot, source, block, kotlin::compilerDiagnostics)
        }

    fun previewDraft(
        snapshot: ProjectSnapshot,
        path: Path,
        withAnalyzer: ((analyze: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult?) -> PatchPlan) -> PatchPlan,
    ): PatchPlan = plan(snapshot, path, requireCapturedStyle = true) { source, block ->
        withAnalyzer { analyze -> prove(snapshot, source, block, analyze) }
    }

    /** Replays one compiler and one binding proof inside PatchEngine's authoritatively locked phases. */
    fun previewWithGate(
        snapshot: ProjectSnapshot,
        path: Path,
        cancellation: SemanticCancellationToken,
        analyze: (ProjectSnapshot, SemanticCancellationToken) -> KotlinCompilerDiagnosticsResult?,
    ): Pair<PatchPlan, DiagnosticsGate?> {
        var previewFingerprint: SemanticFingerprint? = null
        val plan = plan(snapshot, path, requireCapturedStyle = true) { source, block ->
            prove(snapshot, source, block, { analyze(it, cancellation) }) { previewFingerprint = it }
        }
        val expected = previewFingerprint ?: return plan to null
        val staged = WorkspaceEditSimulator.apply(snapshot, plan.workspaceEdit)
        val gate = DiagnosticsGate.authoritative("kotlin-saved-organize-imports-v1", AuthoritativeDiagnosticsProvider { candidate ->
            val source = candidate.files.singleOrNull { it.path == path }
            check(source != null && !hasUncapturedStyle(candidate, source) &&
                candidate.hash in setOf(snapshot.hash, staged.hash)) {
                "kotlin.organizeImportsEvidenceChanged: source or style no longer matches preview"
            }
            val compiler = analyze(candidate, SemanticCancellationToken.NONE) as? KotlinCompilerDiagnosticsResult.Available
            check(compiler != null && compiler.symbolFailure == null && compiler.symbols != null &&
                compiler.diagnostics.none { it.severity == Diagnostic.Severity.ERROR } &&
                semanticFingerprint(compiler, candidate) == expected) {
                "kotlin.organizeImportsEvidenceChanged: K2 bindings no longer match preview"
            }
            AuthoritativeDiagnosticsEvaluation(candidate, compiler.diagnostics)
        })
        return plan to gate
    }

    private fun plan(
        snapshot: ProjectSnapshot,
        path: Path,
        requireCapturedStyle: Boolean,
        proveEdit: (SourceFile, ImportBlock) -> PatchPlan,
    ): PatchPlan {
        val normalizedPath = path.normalize()
        val source = snapshot.files.singleOrNull { it.path.normalize() == normalizedPath }
            ?: return refused(snapshot, "kotlin.organizeImportsFileMissing", "Kotlin organize imports target is absent")
        if (source.languageId != "kotlin" || source.path.toString().endsWith(".kts")) return refused(
            snapshot, "kotlin.organizeImportsFileUnsupported", "Kotlin organize imports requires one saved .kt file",
        )
        val ownership = snapshot.owningBuildSourceRoots(source.path)
        if (ownership.isEmpty() || ownership.map { it.root.normalize() }.distinct().size != 1 ||
            ownership.any { it.generated || it.modelStatus != BuildModelStatus.AVAILABLE }) return refused(
            snapshot, "kotlin.organizeImportsSourceOwnershipUnavailable",
            "Kotlin organize imports requires one authoritative non-generated source root",
        )
        if (requireCapturedStyle && hasUncapturedStyle(snapshot, source)) return refused(
            snapshot, "kotlin.organizeImportsStyleUnavailable", "An ancestor style file has no captured project evidence",
        )
        val block = importBlock(source) ?: return refused(
            snapshot, "kotlin.organizeImportsShapeUnsupported",
            "Kotlin organize imports requires one uncommented bounded import block",
        )
        if (block.imports.size > MAX_IMPORTS) return refused(
            snapshot, "kotlin.organizeImportsLimit",
            "Kotlin organize imports accepts at most $MAX_IMPORTS directives",
        )
        return proveEdit(source, block)
    }

    private fun prove(
        snapshot: ProjectSnapshot,
        source: SourceFile,
        block: ImportBlock,
        analyze: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult?,
        confirm: ((SemanticFingerprint) -> Unit)? = null,
    ): PatchPlan {
        val before = when (val result = analyze(snapshot)) {
            null -> return refused(snapshot, "kotlin.organizeImportsEvidenceUnavailable", "Bound K2 evidence is unavailable")
            is KotlinCompilerDiagnosticsResult.Available -> result
            is KotlinCompilerDiagnosticsResult.Refused -> return refused(
                snapshot, result.reason.code ?: "kotlin.organizeImportsEvidenceUnavailable", result.reason.message,
            )
            is KotlinCompilerDiagnosticsResult.Error -> return refused(
                snapshot, result.failure.code ?: "kotlin.organizeImportsEvidenceUnavailable", result.failure.message,
            )
        }
        before.symbolFailure?.let { failure ->
            return refused(
                snapshot, failure.code ?: "kotlin.organizeImportsBaselineIncomplete",
                failure.message, before.diagnostics,
            )
        }
        if (before.symbols == null || before.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return refused(
            snapshot, "kotlin.organizeImportsBaselineIncomplete",
            "Kotlin organize imports requires complete error-free K2 declaration and usage evidence", before.diagnostics,
        )
        val style = when (val result = projectStyle(snapshot, source)) {
            is StyleResult.Available -> result.style
            is StyleResult.Refused -> return refused(snapshot, result.code, result.message)
        }
        val baselineFingerprint = semanticFingerprint(before, snapshot)
        val unused = linkedSetOf<ImportLine>()
        for (importLine in block.imports) {
            if (importLine.star) continue
            val removal = WorkspaceEdit(listOf(FileEdit.Modify(source.path, listOf(TextEdit(
                SourceRange(
                    TextEdits.positionForOffset(source.content, importLine.startOffset),
                    TextEdits.positionForOffset(source.content, importLine.endOffset),
                ),
                "",
            )))))
            val counterfactual = runCatching { WorkspaceEditSimulator.apply(snapshot, removal) }.getOrElse {
                return refused(snapshot, "kotlin.organizeImportsPreviewInvalid", it.message ?: "Invalid import preview")
            }
            when (val result = analyze(counterfactual)) {
                null -> return refused(snapshot, "kotlin.organizeImportsCounterfactualUnavailable", "Bound K2 evidence is unavailable")
                is KotlinCompilerDiagnosticsResult.Refused -> return refused(
                    snapshot, result.reason.code ?: "kotlin.organizeImportsCounterfactualUnavailable",
                    result.reason.message,
                )
                is KotlinCompilerDiagnosticsResult.Error -> return refused(
                    snapshot, result.failure.code ?: "kotlin.organizeImportsCounterfactualUnavailable",
                    result.failure.message,
                )
                is KotlinCompilerDiagnosticsResult.Available -> {
                    if (result.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) continue
                    result.symbolFailure?.let { failure ->
                        return refused(
                            snapshot, failure.code ?: "kotlin.organizeImportsCounterfactualIncomplete",
                            failure.message, result.diagnostics,
                        )
                    }
                    if (result.symbols == null) return refused(
                        snapshot, "kotlin.organizeImportsCounterfactualIncomplete",
                        "K2 did not return complete declaration and usage evidence after isolated import removal",
                        result.diagnostics,
                    )
                    if (semanticFingerprint(result, counterfactual) != baselineFingerprint) return refused(
                        snapshot, "kotlin.organizeImportsBindingSubstitution",
                        "Removing '${importLine.directive.trim()}' compiles but changes a compiler-resolved binding",
                        result.diagnostics,
                    )
                    unused += importLine
                }
            }
        }
        val retained = block.imports.filterNot { it in unused }
        val newline = if ("\r\n" in source.content) "\r\n" else "\n"
        val replacement = style.format(retained, newline)
        val original = source.content.substring(block.startOffset, block.endOffset)
        if (replacement == original) return refused(
            snapshot, "kotlin.organizeImportsNoChange", "Kotlin imports are already organized",
        )
        val edit = TextEdit(
            SourceRange(
                TextEdits.positionForOffset(source.content, block.startOffset),
                TextEdits.positionForOffset(source.content, block.endOffset),
            ),
            replacement,
        )
        val workspaceEdit = WorkspaceEdit(listOf(FileEdit.Modify(source.path, listOf(edit))))
        val staged = runCatching { WorkspaceEditSimulator.apply(snapshot, workspaceEdit) }.getOrElse {
            return refused(snapshot, "kotlin.organizeImportsPreviewInvalid", it.message ?: "Invalid import preview")
        }
        val after = when (val result = analyze(staged)) {
            null -> return refused(snapshot, "kotlin.organizeImportsStagedEvidenceUnavailable", "Bound K2 evidence is unavailable")
            is KotlinCompilerDiagnosticsResult.Available -> result
            is KotlinCompilerDiagnosticsResult.Refused -> return refused(
                snapshot, result.reason.code ?: "kotlin.organizeImportsStagedEvidenceUnavailable", result.reason.message,
            )
            is KotlinCompilerDiagnosticsResult.Error -> return refused(
                snapshot, result.failure.code ?: "kotlin.organizeImportsStagedEvidenceUnavailable", result.failure.message,
            )
        }
        after.symbolFailure?.let { failure ->
            return refused(
                snapshot, failure.code ?: "kotlin.organizeImportsDiagnosticsRegression",
                failure.message, after.diagnostics,
            )
        }
        if (after.symbols == null || after.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return refused(
            snapshot, "kotlin.organizeImportsDiagnosticsRegression",
            "Organized imports do not retain complete error-free K2 evidence", after.diagnostics,
        )
        if (semanticFingerprint(after, staged) != baselineFingerprint) return refused(
            snapshot, "kotlin.organizeImportsBindingSubstitution",
            "Organized imports change a compiler-resolved declaration or usage binding", after.diagnostics,
        )
        confirm?.invoke(baselineFingerprint)
        return PatchPlan(
            operation = "organizeImports", status = PatchStatus.PREVIEW, snapshotHash = snapshot.hash,
            confidence = 0.99, requiresUserApproval = true,
            summary = "Remove ${unused.size} compiler-proven unused Kotlin import(s) and format ${retained.size} retained import(s).",
            affectedFiles = workspaceEdit.affectedFiles(), workspaceEdit = workspaceEdit,
            diagnosticsBefore = before.diagnostics, diagnosticsAfterPreview = after.diagnostics,
            warnings = style.evidencePath?.let { listOf("Kotlin import layout is bound to $it") }.orEmpty(),
            riskLevel = RiskLevel.LOW, evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    private fun semanticFingerprint(
        result: KotlinCompilerDiagnosticsResult.Available,
        snapshot: ProjectSnapshot,
    ): SemanticFingerprint {
        val files = snapshot.files.associateBy { it.path.normalize() }
        fun selection(path: Path, range: SourceRange): String {
            val source = files.getValue(path.normalize())
            val start = TextEdits.offsetOf(source.content, range.start)
            val end = TextEdits.offsetOf(source.content, range.end)
            return source.content.substring(start, end)
        }
        fun isImport(path: Path, range: SourceRange): Boolean {
            val source = files[path.normalize()] ?: return false
            return source.content.lineSequence().elementAtOrNull(range.start.line)
                ?.trimStart()?.startsWith("import ") == true
        }
        val symbols = requireNotNull(result.symbols).symbols.sortedBy { it.id.value }.map { symbol ->
            val declaration = result.declarations.getValue(symbol.id)
            listOf(
                symbol.id.value, symbol.name, symbol.kind.name, symbol.location.path.normalize().toString(),
                declaration.visibility.name, declaration.jvmIdentity, declaration.jvmOwner,
                declaration.jvmName, declaration.jvmDescriptor,
            ).joinToString("\u0000")
        }
        fun <T> ordered(
            uses: List<T>,
            location: (T) -> SourceLocation,
            binding: (T) -> List<String>,
        ): List<String> = uses.mapNotNull {
            val position = location(it)
            if (isImport(position.path, position.range)) return@mapNotNull null
            position to (listOf(position.path.normalize().toString()) + binding(it) +
                selection(position.path, position.range)).joinToString("\u0000")
        }.sortedWith(compareBy({ it.first.path.normalize().toString() }, { it.first.range.start }, { it.second }))
            .map { it.second }
        val internal = ordered(result.usages, { it.location }) { listOf(it.targetId.value) }
        val externalTypes = ordered(result.externalTypeUsages, { it.location }) { listOf(it.jvmBinaryName) }
        val externalCallables = ordered(result.externalCallableUsages, { it.location }) {
            listOf(it.jvmOwner, it.callableName, it.jvmDescriptor)
        }
        val externalFields = ordered(result.externalFieldUsages, { it.location }) {
            listOf(it.jvmOwner, it.fieldName, it.jvmDescriptor)
        }
        return SemanticFingerprint(symbols, internal, externalTypes, externalCallables, externalFields)
    }

    private fun hasUncapturedStyle(snapshot: ProjectSnapshot, source: SourceFile): Boolean {
        val root = snapshot.workspace.root.toAbsolutePath().normalize()
        val captured = snapshot.classpathEvidence.filter { it.kind == ClasspathEvidenceKind.DECLARATION_FILE }
            .mapTo(hashSetOf()) { root.resolve(it.path).normalize() }
        val directory = root.resolve(source.path).normalize().parent
        return generateSequence(directory) { it.parent }.takeWhile { it.startsWith(root) }.any { ancestor ->
            STYLE_FILES.any { name ->
                val style = ancestor.resolve(name)
                !Files.notExists(style, LinkOption.NOFOLLOW_LINKS) && style !in captured
            }
        }
    }

    private fun projectStyle(snapshot: ProjectSnapshot, source: SourceFile): StyleResult {
        val target = snapshot.workspace.root.resolve(source.path).toAbsolutePath().normalize()
        val candidates = snapshot.classpathEvidence.filter {
            it.kind == ClasspathEvidenceKind.DECLARATION_FILE &&
                it.path.fileName?.toString() in STYLE_FILES
        }.mapNotNull { evidence ->
            val absolute = if (evidence.path.isAbsolute) evidence.path.normalize()
            else snapshot.workspace.root.resolve(evidence.path).toAbsolutePath().normalize()
            val parent = absolute.parent ?: return@mapNotNull null
            if (!target.startsWith(parent)) return@mapNotNull null
            StyleCandidate(evidence, absolute, parent.nameCount)
        }.sortedWith(compareByDescending<StyleCandidate> { it.depth }.thenBy { it.path.toString() })
        val editor = candidates.firstOrNull { it.path.fileName.toString() == ".editorconfig" }
        if (editor != null) return readStyleCandidate(editor) { text -> editorConfigStyle(text, editor.evidence.path) }
        val gradle = candidates.firstOrNull { it.path.fileName.toString() == "gradle.properties" }
        if (gradle != null) return readStyleCandidate(gradle) { text -> gradleStyle(text, gradle.evidence.path) }
        return StyleResult.Available(ImportStyle(listOf(LayoutToken.CatchAll), null))
    }

    private fun readStyleCandidate(
        candidate: StyleCandidate,
        parse: (String) -> StyleResult,
    ): StyleResult {
        if (Files.isSymbolicLink(candidate.path) ||
            !Files.isRegularFile(candidate.path, LinkOption.NOFOLLOW_LINKS)) return StyleResult.Refused(
            "kotlin.organizeImportsStyleStale", "Kotlin import style evidence is no longer a no-follow regular file",
        )
        val size = runCatching { Files.size(candidate.path) }.getOrNull()
            ?: return StyleResult.Refused("kotlin.organizeImportsStyleStale", "Kotlin import style evidence is unreadable")
        if (size > MAX_STYLE_BYTES) return StyleResult.Refused(
            "kotlin.organizeImportsStyleUnsupported", "Kotlin import style evidence exceeds $MAX_STYLE_BYTES bytes",
        )
        val actual = runCatching {
            ClasspathEvidence.fingerprint(candidate.path, ClasspathEvidenceKind.DECLARATION_FILE)
        }.getOrNull()
        if (actual != candidate.evidence.fingerprint) return StyleResult.Refused(
            "kotlin.organizeImportsStyleStale", "Kotlin import style evidence changed after the project snapshot",
        )
        val text = runCatching { Files.readString(candidate.path) }.getOrNull()
            ?: return StyleResult.Refused("kotlin.organizeImportsStyleStale", "Kotlin import style evidence is unreadable")
        if ('\u0000' in text) return StyleResult.Refused(
            "kotlin.organizeImportsStyleUnsupported", "Kotlin import style evidence contains an invalid NUL byte",
        )
        return parse(text)
    }

    private fun editorConfigStyle(text: String, path: Path): StyleResult {
        var applies = true
        val values = mutableListOf<String>()
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) return@forEach
            if (line.startsWith("[") && line.endsWith("]")) {
                applies = line.substring(1, line.length - 1).trim() in SUPPORTED_KOTLIN_SECTIONS
                return@forEach
            }
            val key = line.substringBefore('=', "").trim()
            if (applies && key == "ij_kotlin_imports_layout") values += line.substringAfter('=').trim()
        }
        if (values.isEmpty()) return StyleResult.Available(ImportStyle(listOf(LayoutToken.CatchAll), path))
        if (values.size != 1) return StyleResult.Refused(
            "kotlin.organizeImportsStyleUnsupported", "Kotlin import layout must be declared exactly once",
        )
        val tokens = values.single().split(',').map(String::trim)
        if (tokens.size !in 1..MAX_LAYOUT_TOKENS || tokens.any(String::isEmpty)) return StyleResult.Refused(
            "kotlin.organizeImportsStyleUnsupported", "Kotlin import layout token count is invalid",
        )
        val parsed = tokens.map { token ->
            when {
                token == "*" -> LayoutToken.CatchAll
                token == "^" -> LayoutToken.Aliases
                PACKAGE_LAYOUT.matches(token) -> LayoutToken.Package(token.removeSuffix(".**"))
                else -> return StyleResult.Refused(
                    "kotlin.organizeImportsStyleUnsupported", "Unsupported Kotlin import layout token: $token",
                )
            }
        }
        if (parsed.count { it == LayoutToken.CatchAll } != 1 ||
            parsed.count { it == LayoutToken.Aliases } > 1 || parsed.distinct().size != parsed.size) {
            return StyleResult.Refused(
                "kotlin.organizeImportsStyleUnsupported", "Kotlin import layout requires unique tokens and one '*'",
            )
        }
        return StyleResult.Available(ImportStyle(parsed, path))
    }

    private fun gradleStyle(text: String, path: Path): StyleResult {
        val values = text.lineSequence().map(String::trim).filter {
            it.isNotEmpty() && !it.startsWith("#") && it.substringBefore('=', "").trim() == "kotlin.code.style"
        }.map { it.substringAfter('=').trim() }.toList()
        if (values.isEmpty()) return StyleResult.Available(ImportStyle(listOf(LayoutToken.CatchAll), path))
        if (values != listOf("official")) return StyleResult.Refused(
            "kotlin.organizeImportsStyleUnsupported", "Only exact kotlin.code.style=official is qualified",
        )
        return StyleResult.Available(ImportStyle(listOf(LayoutToken.CatchAll), path))
    }

    private fun importBlock(source: SourceFile): ImportBlock? {
        val content = source.content
        val firstToken = KotlinFileHeader.contentOffset(content) ?: return null
        val firstLine = TextEdits.positionForOffset(content, firstToken).line
        val lines = content.lineSequence().toList()
        val header = lines.getOrNull(firstLine) ?: return null
        // A directive must start on its own physical line, after any header comments.
        val headerOffset = TextEdits.offsetOf(content, SourcePosition(firstLine, 0))
        if (content.substring(headerOffset, firstToken).any { it != ' ' && it != '\t' }) return null
        val firstImportLine = if (PACKAGE_LINE.matches(header)) firstLine + 1 else firstLine
        val imports = mutableListOf<ImportLine>()
        val aliases = hashSetOf<String>()
        for (line in firstImportLine until lines.size) {
            val text = lines[line]
            if (text.isBlank()) continue
            val match = IMPORT_LINE.matchEntire(text)
            if (match == null) {
                val token = text.trimStart()
                if (token.startsWith("//") || token.startsWith("/*") ||
                    token == "import" || token.startsWith("import ") || token.startsWith("import\t")) return null
                break
            }
            val identity = match.groupValues[1]
            val alias = match.groups[2]?.value
            val star = identity.endsWith(".*")
            if (alias != null && (star || !aliases.add(alias))) return null
            val offset = TextEdits.offsetOf(content, SourcePosition(line, 0))
            imports += ImportLine(text, identity, star, alias != null, offset, offset + text.length)
        }
        if (imports.isEmpty()) return null
        return ImportBlock(imports, imports.first().startOffset, imports.last().endOffset)
    }

    private fun refused(
        snapshot: ProjectSnapshot,
        code: String,
        message: String,
        diagnostics: List<Diagnostic> = emptyList(),
    ) = PatchPlan(
        operation = "organizeImports", status = PatchStatus.REFUSED, snapshotHash = snapshot.hash,
        confidence = 0.0, requiresUserApproval = false, summary = message, affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(), diagnosticsAfterPreview = diagnostics, warnings = listOf(message),
        riskLevel = RiskLevel.LOW, evidence = RefactoringEvidence.NATIVE_AST, refusalCode = code,
    )

    private data class SemanticFingerprint(
        val symbols: List<String>,
        val internalUsages: List<String>,
        val externalTypeUsages: List<String>,
        val externalCallableUsages: List<String>,
        val externalFieldUsages: List<String>,
    )

    private data class ImportBlock(
        val imports: List<ImportLine>,
        val startOffset: Int,
        val endOffset: Int,
    )

    private data class ImportLine(
        val directive: String,
        val identity: String,
        val star: Boolean,
        val alias: Boolean,
        val startOffset: Int,
        val endOffset: Int,
    )

    private data class StyleCandidate(
        val evidence: ClasspathEvidence,
        val path: Path,
        val depth: Int,
    )

    private sealed interface StyleResult {
        data class Available(val style: ImportStyle) : StyleResult
        data class Refused(val code: String, val message: String) : StyleResult
    }

    private sealed interface LayoutToken {
        data object CatchAll : LayoutToken
        data object Aliases : LayoutToken
        data class Package(val prefix: String) : LayoutToken
    }

    private data class ImportStyle(
        val layout: List<LayoutToken>,
        val evidencePath: Path?,
    ) {
        fun format(imports: List<ImportLine>, newline: String): String {
            val groups = layout.map { token ->
                imports.filter { line -> group(line) == token }.sortedBy { it.directive.trim() }
            }.filter(List<ImportLine>::isNotEmpty)
            return groups.joinToString(newline + newline) { group ->
                group.joinToString(newline) { it.directive }
            }
        }

        private fun group(line: ImportLine): LayoutToken {
            if (line.alias) layout.firstOrNull { it == LayoutToken.Aliases }?.let { return it }
            layout.filterIsInstance<LayoutToken.Package>().firstOrNull { token ->
                line.identity == token.prefix || line.identity.startsWith(token.prefix + ".")
            }?.let { return it }
            return layout.single { it == LayoutToken.CatchAll }
        }
    }

    companion object {
        private const val MAX_IMPORTS = 32
        private const val MAX_STYLE_BYTES = 64L * 1024L
        private const val MAX_LAYOUT_TOKENS = 16
        private val STYLE_FILES = setOf(".editorconfig", "gradle.properties")
        private val SUPPORTED_KOTLIN_SECTIONS = setOf("*.kt", "**.kt", "*.{kt,kts}")
        private val PACKAGE_LAYOUT = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*\\.\\*\\*")
        private val PACKAGE_LINE = Regex("[ \\t]*package[ \\t]+[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*[ \\t]*")
        private val IMPORT_LINE = Regex(
            "[ \\t]*import[ \\t]+([A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+(?:\\.\\*)?)" +
                "(?:[ \\t]+as[ \\t]+([A-Za-z_][A-Za-z0-9_]*))?[ \\t]*",
        )
    }
}

object KotlinFileHeader {
    private fun skipComments(text: String, start: Int): Int? {
        var offset = start
        while (offset < text.length) {
            when {
                text[offset] in " \t\r\n" -> offset++
                text.startsWith("//", offset) -> {
                    offset = text.indexOf('\n', offset + 2).takeIf { it >= 0 } ?: return null
                }
                text.startsWith("/*", offset) -> {
                    offset += 2
                    var depth = 1
                    while (depth > 0) {
                        if (offset >= text.length) return null
                        when {
                            text.startsWith("/*", offset) -> {
                                depth++
                                offset += 2
                            }
                            text.startsWith("*/", offset) -> {
                                depth--
                                offset += 2
                            }
                            else -> offset++
                        }
                    }
                }
                else -> return offset
            }
        }
        return null
    }

    private val annotationName = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*")

    /** Offset of the first token after comments and supported file annotations. */
    fun contentOffset(text: String): Int? {
        var offset = 0
        while (true) {
            offset = skipComments(text, offset) ?: return null
            if (!text.startsWith("@file", offset)) return offset
            val colon = horizontalWhitespaceEnd(text, offset + 5)
            if (text.getOrNull(colon) != ':') return offset
            val annotation = horizontalWhitespaceEnd(text, colon + 1)
            val end = if (text.getOrNull(annotation) == '[') {
                argumentsEnd(text, annotation) ?: return null
            } else {
                val name = annotationName.matchAt(text, annotation) ?: return null
                val afterName = horizontalWhitespaceEnd(text, name.range.last + 1)
                if (text.getOrNull(afterName) == '(') argumentsEnd(text, afterName) ?: return null else afterName
            }
            offset = horizontalWhitespaceEnd(text, end)
            if (text.getOrNull(offset) == '\r') offset++
            if (text.getOrNull(offset) != '\n' && !text.startsWith("//", offset)) return null
        }
    }

    private fun horizontalWhitespaceEnd(text: String, from: Int): Int {
        var offset = from
        while (text.getOrNull(offset) == ' ' || text.getOrNull(offset) == '\t') offset++
        return offset
    }

    private fun argumentsEnd(text: String, from: Int): Int? {
        val closing = ArrayDeque<Char>()
        var offset = from
        while (offset < text.length) {
            if (text.startsWith("//", offset) || text.startsWith("/*", offset)) {
                offset = skipComments(text, offset) ?: return null
                continue
            }
            when (val ch = text[offset++]) {
                '(' -> closing.addLast(')')
                '[' -> closing.addLast(']')
                ')', ']' -> {
                    if (closing.removeLastOrNull() != ch) return null
                    if (closing.isEmpty()) return offset
                }
                '"', '\'' -> offset = literalEnd(text, offset - 1, ch) ?: return null
                '{', '}', '`' -> return null
            }
        }
        return null
    }

    private fun literalEnd(text: String, start: Int, quote: Char): Int? {
        if (text.startsWith("\"\"\"", start)) {
            val end = text.indexOf("\"\"\"", start + 3)
            return (end + 3).takeIf { end >= 0 && !text.substring(start + 3, end).contains("\${") }
        }
        var escaped = false
        for (offset in start + 1 until text.length) {
            val ch = text[offset]
            if (ch == '\r' || ch == '\n') return null
            when {
                escaped -> escaped = false
                ch == quote -> return offset + 1
                ch == '\\' -> escaped = true
                quote == '"' && ch == '$' && text.getOrNull(offset + 1) == '{' -> return null
            }
        }
        return null
    }
}
