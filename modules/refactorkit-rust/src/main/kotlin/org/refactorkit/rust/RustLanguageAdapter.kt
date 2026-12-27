package org.refactorkit.rust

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
import org.refactorkit.core.SymbolId
import org.refactorkit.core.SymbolIndex
import org.refactorkit.core.SymbolResolution
import org.refactorkit.core.TextEdit
import org.refactorkit.core.WorkspaceEdit
import java.nio.file.Path

/**
 * Compiler-backed Rust foundation adapter.
 *
 * Uses real `rustc --error-format=json` for diagnostics (parse/type/borrow
 * checking without writing to the workspace) and `rustfmt --emit stdout` for
 * preview-only formatting. Semantic navigation and symbol refactorings refuse
 * conservatively until `rust-analyzer` is installed and qualified.
 */
class RustLanguageAdapter(
    private val toolchain: RustToolchain,
    private val edition: String = RustCompilerDiagnostics.DEFAULT_EDITION,
) : LanguageAdapter {
    override fun languageId(): String = LANGUAGE_ID

    override fun parse(file: SourceFile): ParseResult = ParseResult(
        file = file,
        diagnostics = RustCompilerDiagnostics.analyzeFile(toolchain, file.path, file.content, edition),
    )

    override fun buildSymbols(project: ProjectSnapshot): SymbolIndex =
        // Symbol indexing requires rust-analyzer or a qualified Rust AST front-end.
        SymbolIndex(emptyList())

    override fun resolveSymbol(location: SourceLocation): SymbolResolution = SymbolResolution(symbol = null)

    override fun findReferences(symbolId: SymbolId): List<Reference> = emptyList()

    override fun diagnostics(project: ProjectSnapshot): List<Diagnostic> =
        project.files
            .filter(::isRustFile)
            .flatMap { file -> RustCompilerDiagnostics.analyzeFile(toolchain, file.path, file.content, edition) }

    override fun availableRefactorings(selection: CodeSelection): List<RefactoringDescriptor> =
        if (toolchain.rustfmtExecutable != null) {
            listOf(
                RefactoringDescriptor(
                    id = "formatFile",
                    label = "Format Rust file (rustfmt preview)",
                    riskLevel = RiskLevel.LOW,
                    capability = descriptor(hasRustfmt = true).capabilities.first { it.operation == "formatFile" },
                ),
            )
        } else {
            emptyList()
        }

    override fun applyRefactoring(request: RefactoringRequest): RefactoringPlan {
        if (request.operation == "formatFile") {
            val targetPath = request.arguments["file"]?.let(Path::of)
                ?: return refuse(request, "rust.missingArgument", "Missing required argument 'file'")
            val file = request.snapshot.files.firstOrNull { it.path == targetPath && isRustFile(it) }
                ?: return refuse(request, "rust.fileNotFound", "Rust source file not found in snapshot: $targetPath")
            return RustFormatter.previewFormat(toolchain, request.snapshot, file, edition)
        }
        val code = if (toolchain.rustAnalyzerExecutable == null) {
            "rust.rustAnalyzerUnavailable"
        } else {
            "rust.operationUnsupported"
        }
        val message = "Rust operation '${request.operation}' is not yet qualified; requires rust-analyzer semantic backend and managed diagnostics gate"
        return refuse(request, code, message)
    }

    override fun formatEdits(edits: List<TextEdit>): List<TextEdit> = edits

    private fun refuse(request: RefactoringRequest, code: String, message: String): RefactoringPlan = PatchPlan(
        operation = request.operation,
        status = PatchStatus.REFUSED,
        snapshotHash = request.snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = false,
        summary = message,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(),
        diagnosticsAfterPreview = listOf(Diagnostic(message, Diagnostic.Severity.ERROR, code = code)),
        warnings = listOf(message),
        riskLevel = RiskLevel.HIGH,
        evidence = RefactoringEvidence.STRUCTURAL,
        refusalCode = code,
    )

    private fun isRustFile(file: SourceFile): Boolean =
        file.languageId == LANGUAGE_ID || file.path.toString().endsWith(".rs")

    companion object {
        const val LANGUAGE_ID = "rust"
        const val BACKEND_ID = "rustc-rustfmt"

        fun descriptor(hasRustfmt: Boolean = true): LanguageAdapterDescriptor {
            val runtime = LanguageAdapterRuntime(
                executionMode = AdapterExecutionMode.EXTERNAL_PROCESS,
                supportsTimeout = true,
                supportsCancellation = false,
                usesWorkspaceOverlay = false,
                recordsProcessProvenance = true,
                limits = LanguageAdapterResourceLimits(
                    requestTimeoutMillis = RustToolchain.DEFAULT_TIMEOUT_MS,
                    maxInputBytes = RustToolchain.MAX_SOURCE_BYTES.toLong(),
                    maxOutputBytes = RustToolchain.MAX_OUTPUT_BYTES.toLong(),
                    maxProcesses = 1,
                ),
            )
            return LanguageAdapterDescriptor(
                languageId = LANGUAGE_ID,
                extensions = setOf("rs"),
                backend = BACKEND_ID,
                runtime = runtime,
                capabilities = listOf(
                    LanguageCapability(
                        operation = "diagnostics",
                        stability = CapabilityStability.EXPERIMENTAL,
                        evidence = SemanticEvidenceKind.COMPILER,
                        mutationAuthority = MutationAuthority.NONE,
                        diagnosticSnapshotModes = setOf(
                            DiagnosticSnapshotMode.SAVED_DISK,
                            DiagnosticSnapshotMode.IMMUTABLE_EDITOR_OVERLAY,
                        ),
                        diagnosticRangeCapability = DiagnosticRangeCapability.EXACT_UTF16_OR_EXPLICIT_PARTIAL,
                    ),
                    LanguageCapability(
                        operation = "formatFile",
                        stability = if (hasRustfmt) CapabilityStability.EXPERIMENTAL else CapabilityStability.REFUSED,
                        evidence = if (hasRustfmt) SemanticEvidenceKind.NATIVE_AST else SemanticEvidenceKind.NONE,
                        mutationAuthority = if (hasRustfmt) MutationAuthority.PROPOSAL_ONLY else MutationAuthority.NONE,
                    ),
                    LanguageCapability(
                        operation = "symbols",
                        stability = CapabilityStability.REFUSED,
                        evidence = SemanticEvidenceKind.NONE,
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
