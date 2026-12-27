package org.refactorkit.python

import org.refactorkit.core.AdapterExecutionMode
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.CodeSelection
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticRangeCapability
import org.refactorkit.core.DiagnosticSnapshotMode
import org.refactorkit.core.LanguageAdapter
import org.refactorkit.core.LanguageAdapterDescriptor
import org.refactorkit.core.LanguageAdapterResourceLimits
import org.refactorkit.core.LanguageAdapterRuntime
import org.refactorkit.core.LanguageCapability
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.ParseResult
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringDescriptor
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringPlan
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.Reference
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.SymbolIndex
import org.refactorkit.core.SymbolResolution
import org.refactorkit.core.TextEdit
import org.refactorkit.core.WorkspaceEdit

/**
 * Bounded initial Python adapter (ADR 0009, post-0.8.0 foundation).
 *
 * Uses isolated stdlib `ast.parse` for deterministic syntax diagnostics and
 * declaration symbols with UTF-16 ranges. Executes NO analysed Python code and
 * refuses mutations until qualified type/semantic resolution and managed
 * diagnostics gates are implemented.
 */
class PythonLanguageAdapter(
    private val toolchain: PythonToolchain,
) : LanguageAdapter {
    private var lastIndex: SymbolIndex = SymbolIndex(emptyList())

    override fun languageId(): String = LANGUAGE_ID

    override fun parse(file: SourceFile): ParseResult {
        val analysis = PythonAstBridge.analyze(toolchain, file.path, file.content)
        return ParseResult(file = file, diagnostics = analysis.diagnostics)
    }

    override fun buildSymbols(project: ProjectSnapshot): SymbolIndex {
        val symbols = mutableListOf<Symbol>()
        for (file in project.files) {
            if (!isPythonFile(file)) continue
            val analysis = PythonAstBridge.analyze(toolchain, file.path, file.content)
            symbols.addAll(analysis.symbols)
        }
        lastIndex = SymbolIndex(symbols)
        return lastIndex
    }

    override fun resolveSymbol(location: SourceLocation): SymbolResolution {
        val match = lastIndex.symbols
            .filter { it.location.path == location.path && contains(it.location.range, location.range) }
            .minWithOrNull(
                compareBy<Symbol>(
                    { it.location.range.end.line - it.location.range.start.line },
                    {
                        val startChar = if (it.location.range.start.line == it.location.range.end.line) {
                            it.location.range.end.character - it.location.range.start.character
                        } else {
                            Int.MAX_VALUE
                        }
                        startChar
                    },
                    { -it.location.range.start.line },
                    { -it.location.range.start.character },
                ),
            )
        return SymbolResolution(symbol = match)
    }

    override fun findReferences(symbolId: SymbolId): List<Reference> =
        // Declaration-only AST indexing does not prove semantic reference completeness.
        emptyList()

    override fun diagnostics(project: ProjectSnapshot): List<Diagnostic> {
        val all = mutableListOf<Diagnostic>()
        for (file in project.files) {
            if (!isPythonFile(file)) continue
            val analysis = PythonAstBridge.analyze(toolchain, file.path, file.content)
            all.addAll(analysis.diagnostics)
        }
        return all
    }

    override fun availableRefactorings(selection: CodeSelection): List<RefactoringDescriptor> =
        emptyList()

    override fun applyRefactoring(request: RefactoringRequest): RefactoringPlan {
        val message = "Python refactoring '${request.operation}' is not yet qualified; AST-only indexing grants no mutation authority"
        return PatchPlan(
            operation = request.operation,
            status = PatchStatus.REFUSED,
            snapshotHash = request.snapshot.hash,
            confidence = 0.0,
            requiresUserApproval = false,
            summary = message,
            affectedFiles = emptySet(),
            workspaceEdit = WorkspaceEdit(),
            diagnosticsAfterPreview = listOf(
                Diagnostic(message, Diagnostic.Severity.ERROR, code = "python.operationUnsupported"),
            ),
            warnings = listOf(message),
            riskLevel = RiskLevel.HIGH,
            evidence = RefactoringEvidence.STRUCTURAL,
            refusalCode = "python.operationUnsupported",
        )
    }

    override fun formatEdits(edits: List<TextEdit>): List<TextEdit> = edits

    private fun contains(outer: SourceRange, inner: SourceRange): Boolean =
        outer.start <= inner.start && inner.end <= outer.end

    private fun isPythonFile(file: SourceFile): Boolean =
        file.languageId == LANGUAGE_ID || file.path.toString().endsWith(".py")

    companion object {
        const val LANGUAGE_ID = "python"
        const val BACKEND_ID = "python-stdlib-ast"

        /**
         * Honest capability descriptor for the stdlib-AST foundation:
         * structural syntax diagnostics and declaration lookup only, zero
         * mutation authority, isolated external process with hard limits.
         */
        fun descriptor(): LanguageAdapterDescriptor {
            val runtime = LanguageAdapterRuntime(
                executionMode = AdapterExecutionMode.EXTERNAL_PROCESS,
                supportsTimeout = true,
                supportsCancellation = false,
                usesWorkspaceOverlay = false,
                recordsProcessProvenance = true,
                limits = LanguageAdapterResourceLimits(
                    requestTimeoutMillis = PythonToolchain.DEFAULT_TIMEOUT_MS,
                    maxInputBytes = PythonToolchain.MAX_SOURCE_BYTES.toLong(),
                    maxOutputBytes = PythonToolchain.MAX_OUTPUT_BYTES.toLong(),
                    maxProcesses = 1,
                ),
            )
            return LanguageAdapterDescriptor(
                languageId = LANGUAGE_ID,
                extensions = setOf("py"),
                backend = BACKEND_ID,
                runtime = runtime,
                capabilities = listOf(
                    LanguageCapability(
                        operation = "diagnostics",
                        stability = CapabilityStability.STRUCTURAL,
                        evidence = SemanticEvidenceKind.NATIVE_AST,
                        mutationAuthority = MutationAuthority.NONE,
                        diagnosticSnapshotModes = setOf(
                            DiagnosticSnapshotMode.SAVED_DISK,
                            DiagnosticSnapshotMode.IMMUTABLE_EDITOR_OVERLAY,
                        ),
                        diagnosticRangeCapability = DiagnosticRangeCapability.EXACT_UTF16_OR_EXPLICIT_PARTIAL,
                    ),
                    LanguageCapability(
                        operation = "symbols",
                        stability = CapabilityStability.STRUCTURAL,
                        evidence = SemanticEvidenceKind.NATIVE_AST,
                        mutationAuthority = MutationAuthority.NONE,
                    ),
                    LanguageCapability(
                        operation = "references",
                        stability = CapabilityStability.REFUSED,
                        evidence = SemanticEvidenceKind.NONE,
                        mutationAuthority = MutationAuthority.NONE,
                    ),
                    LanguageCapability(
                        operation = "renameSymbol",
                        stability = CapabilityStability.REFUSED,
                        evidence = SemanticEvidenceKind.NONE,
                        mutationAuthority = MutationAuthority.NONE,
                    ),
                ),
            )
        }
    }
}
