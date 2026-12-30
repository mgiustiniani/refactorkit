package org.refactorkit.python

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringPlan
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.StdioLspClient
import org.refactorkit.core.WorkspaceEdit
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path

/**
 * Semantic Python navigation and refactoring proposal client backed by
 * `pyright-langserver --stdio`. Never writes directly to workspace files:
 * `previewRename` returns a validated `PatchPlan` ready for approval and
 * staged pyright diagnostics before managed execution.
 */
class PyrightSemanticClient private constructor(
    private val workspaceRoot: Path,
    private val lsp: StdioLspClient,
) : Closeable {
    fun isAlive(): Boolean = lsp.isAlive()

    fun openDocument(relativePath: Path, content: String, version: Int = 1) {
        lsp.didOpen(workspaceRoot.resolve(relativePath), PythonLanguageAdapter.LANGUAGE_ID, content, version)
    }

    fun syncDocument(relativePath: Path, content: String) {
        lsp.syncDocument(workspaceRoot.resolve(relativePath), PythonLanguageAdapter.LANGUAGE_ID, content)
    }

    fun hover(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspHoverResult? =
        lsp.hover(workspaceRoot.resolve(relativePath), position, timeoutMs)

    fun completion(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String? = null,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspCompletionResult =
        lsp.completion(workspaceRoot.resolve(relativePath), position, triggerCharacter, timeoutMs)

    fun signatureHelp(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String? = null,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspSignatureHelpResult? =
        lsp.signatureHelp(workspaceRoot.resolve(relativePath), position, triggerCharacter, timeoutMs)

    fun codeActions(
        relativePath: Path,
        range: SourceRange,
        diagnostics: List<StdioLspClient.LspDiagnosticInput> = emptyList(),
        only: List<String>? = null,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<StdioLspClient.LspCodeAction> =
        lsp.codeActions(workspaceRoot.resolve(relativePath), range, diagnostics, workspaceRoot, timeoutMs, only)

    fun definition(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> =
        lsp.definition(workspaceRoot.resolve(relativePath), position, workspaceRoot, timeoutMs)

    fun typeDefinition(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> =
        lsp.typeDefinition(workspaceRoot.resolve(relativePath), position, workspaceRoot, timeoutMs)

    fun implementation(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> =
        lsp.implementation(workspaceRoot.resolve(relativePath), position, workspaceRoot, timeoutMs)

    fun callHierarchy(
        relativePath: Path,
        position: SourcePosition,
        direction: String = "both",
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspCallHierarchyResult =
        lsp.callHierarchy(workspaceRoot.resolve(relativePath), position, direction, workspaceRoot, timeoutMs)

    fun references(
        relativePath: Path,
        position: SourcePosition,
        includeDeclaration: Boolean = true,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> =
        lsp.references(workspaceRoot.resolve(relativePath), position, workspaceRoot, includeDeclaration, timeoutMs)

    fun documentSymbols(
        relativePath: Path,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<StdioLspClient.LspDocumentSymbol> =
        lsp.documentSymbols(workspaceRoot.resolve(relativePath), workspaceRoot, timeoutMs)

    fun workspaceSymbols(
        query: String,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<StdioLspClient.LspWorkspaceSymbol> =
        lsp.workspaceSymbols(query, workspaceRoot, timeoutMs)

    fun previewRename(
        snapshot: ProjectSnapshot,
        relativePath: Path,
        position: SourcePosition,
        newName: String,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): RefactoringPlan {
        val edit = runCatching {
            lsp.rename(workspaceRoot.resolve(relativePath), position, newName, workspaceRoot, timeoutMs)
        }.getOrElse { ex ->
            return PatchPlan(
                operation = "renameSymbol",
                status = PatchStatus.REFUSED,
                snapshotHash = snapshot.hash,
                confidence = 0.0,
                requiresUserApproval = false,
                summary = ex.message ?: "pyright rename failed",
                affectedFiles = emptySet(),
                workspaceEdit = WorkspaceEdit(),
                diagnosticsAfterPreview = listOf(
                    Diagnostic(ex.message ?: "pyright rename failed", Diagnostic.Severity.ERROR, code = "python.renameFailed"),
                ),
                warnings = emptyList(),
                riskLevel = RiskLevel.HIGH,
                evidence = RefactoringEvidence.STRUCTURAL,
                refusalCode = "python.renameFailed",
            )
        } ?: return PatchPlan(
            operation = "renameSymbol",
            status = PatchStatus.REFUSED,
            snapshotHash = snapshot.hash,
            confidence = 0.0,
            requiresUserApproval = false,
            summary = "pyright returned no rename edits for $relativePath:${position.line}:${position.character}",
            affectedFiles = emptySet(),
            workspaceEdit = WorkspaceEdit(),
            diagnosticsAfterPreview = listOf(
                Diagnostic("No rename edits available", Diagnostic.Severity.ERROR, code = "python.renameUnavailable"),
            ),
            warnings = emptyList(),
            riskLevel = RiskLevel.HIGH,
            evidence = RefactoringEvidence.STRUCTURAL,
            refusalCode = "python.renameUnavailable",
        )
        val affected = edit.edits.map { it.path }.toSet()
        return PatchPlan(
            operation = "renameSymbol",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Preview pyright rename to '$newName' across ${affected.size} file(s)",
            affectedFiles = affected,
            workspaceEdit = edit,
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Proposal from pyright-langserver; run staged pyright diagnostics before apply."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.LANGUAGE_SERVER,
        )
    }

    override fun close() {
        lsp.close()
    }

    companion object {
        fun start(
            pyrightLangServerExecutable: Path,
            workspaceRoot: Path,
            initTimeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
        ): PyrightSemanticClient {
            require(
                pyrightLangServerExecutable.isAbsolute &&
                    Files.isRegularFile(pyrightLangServerExecutable) &&
                    Files.isExecutable(pyrightLangServerExecutable),
            ) {
                "pyright-langserver executable must be an existing absolute regular executable file: $pyrightLangServerExecutable"
            }
            val inherited = System.getenv()
            val env = buildMap {
                for (key in listOf("HOME", "PATH", "NODE_PATH")) {
                    val value = inherited[key]
                    if (!value.isNullOrBlank()) put(key, value)
                }
                put("PYTHONNOUSERSITE", "1")
            }
            val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
            val lsp = StdioLspClient(
                command = listOf(pyrightLangServerExecutable.toString(), "--stdio"),
                workingDirectory = normalizedRoot,
                environment = env,
            )
            lsp.initialize(normalizedRoot, initTimeoutMs)
            return PyrightSemanticClient(normalizedRoot, lsp)
        }
    }
}
