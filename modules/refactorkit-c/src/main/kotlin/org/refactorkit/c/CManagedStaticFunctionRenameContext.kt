package org.refactorkit.c

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticCategory
import org.refactorkit.core.DiagnosticEvidence
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.ExternalSemanticProcessManager
import org.refactorkit.core.FileEdit
import org.refactorkit.core.OperationAuthorityFileEvidence
import org.refactorkit.core.OperationAuthorityLease
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.core.WorkspaceEditSimulator
import java.nio.file.Path
import java.security.MessageDigest

data class CSavedStaticFunctionRename(
    val path: Path,
    val position: SourcePosition,
    val expectedSourceSha256: String,
    val newName: String,
)

private class StaticRenameRefusal(val diagnostic: Diagnostic) : IllegalStateException(diagnostic.message)

private fun refuseStaticRename(code: String, message: String): Nothing =
    throw StaticRenameRefusal(Diagnostic(message, Diagnostic.Severity.ERROR,
        code = code, evidence = DiagnosticEvidence.COMPILER, category = DiagnosticCategory.SAFETY))

/** Reuses the captured C function family to prove an exact one-file edit and its staged binding. */
internal class CManagedStaticFunctionRenameContext(private val toolchain: ClangSemanticToolchain) {
    private data class Baseline(
        val before: ProjectSnapshot,
        val staged: ProjectSnapshot,
        val context: CBoundedTranslationUnitCompilationContext,
        val family: CCompilerNavigationFacts,
        val edit: WorkspaceEdit,
        val diagnostics: List<Diagnostic>,
        val lease: OperationAuthorityLease,
    )

    fun preview(snapshot: ProjectSnapshot, selection: CSavedStaticFunctionRename): PatchPlan = try {
        val baseline = baseline(snapshot, selection)
        val after = verifyStaged(baseline, baseline.staged, selection.newName)
        PatchPlan(
            operation = OPERATION, snapshotHash = snapshot.hash, confidence = 1.0,
            summary = "Rename the captured static function '${baseline.family.selected.name}' to '${selection.newName}'",
            affectedFiles = setOf(selection.path), workspaceEdit = baseline.edit,
            diagnosticsBefore = baseline.diagnostics, diagnosticsAfterPreview = after,
            evidence = RefactoringEvidence.COMPILER_PROVEN, authorityLease = baseline.lease,
        )
    } catch (failure: StaticRenameRefusal) {
        refusal(snapshot, failure.diagnostic)
    } catch (failure: CBoundedTranslationUnitFailure) {
        refusal(snapshot, failure.diagnostic)
    }

    private fun refusal(snapshot: ProjectSnapshot, diagnostic: Diagnostic) =
        PatchPlan(
            operation = OPERATION, status = PatchStatus.REFUSED, snapshotHash = snapshot.hash, confidence = 0.0,
            summary = diagnostic.message, affectedFiles = emptySet(), workspaceEdit = WorkspaceEdit(emptyList()),
            diagnosticsAfterPreview = listOf(diagnostic), refusalCode = diagnostic.code, managedWriteEligible = false,
        )

    fun gate(before: ProjectSnapshot, plan: PatchPlan): DiagnosticsGate {
        val retained = plan.authorityLease
        val checked = lazy {
            val lease = requireNotNull(retained)
            require(lease.kind == LEASE_KIND && lease.operation == OPERATION && lease.snapshotHash == before.hash)
            val a = lease.attributes
            val request = CSavedStaticFunctionRename(
                Path.of(a.getValue("path")),
                SourcePosition(a.getValue("line").toInt(), a.getValue("character").toInt()),
                a.getValue("sourceSha256"), a.getValue("newName"),
            )
            val rebuilt = baseline(before, request)
            require(rebuilt.lease == lease && rebuilt.edit == plan.workspaceEdit) {
                "The saved function, compiler inputs or exact transaction edit differ from preview"
            }
            rebuilt
        }
        return DiagnosticsGate.enabled(GATE_ID) { candidate ->
            val proof = checked.value
            require(candidate.workspace.root == proof.before.workspace.root && candidate.copy().hash == candidate.hash)
            if (candidate.hash == proof.before.hash) proof.diagnostics
            else verifyStaged(proof, candidate, proof.lease.attributes.getValue("newName"))
        }
    }

    private fun baseline(before: ProjectSnapshot, selection: CSavedStaticFunctionRename): Baseline {
        val source = before.files.singleOrNull { it.path == selection.path && it.languageId == "c" &&
            it.path.toString().endsWith(".c") }
            ?: refuseStaticRename("c.rename.cursorScopeUnavailable", "The cursor must identify a captured C translation unit")
        val sourceSha256 = MessageDigest.getInstance("SHA-256").digest(source.content.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        if (selection.expectedSourceSha256 != sourceSha256) {
            refuseStaticRename("c.rename.sourceStale", "The saved C source digest changed")
        }
        val replacement = selection.newName
        if (!replacement.matches(Regex("[A-Za-z][A-Za-z_0-9]{0,127}"))) {
            refuseStaticRename("c.rename.invalidName", "A non-reserved bounded ASCII identifier is required")
        }
        if (before.files.any { file -> CTokenizer().tokenize(file.content).any {
                it.type == CTokenType.IDENTIFIER && it.text == replacement
            } }
        ) refuseStaticRename("c.rename.targetCollision", "The replacement occurs in the captured C identifier space")

        return ExternalSemanticProcessManager().use { processes ->
            val compiler = CBoundedTranslationUnitFactsService(toolchain, processes, "c.rename")
            val original = compile(compiler, before, before)
            if (original.context.flags.values.flatten().any { flag ->
                    flag.startsWith("-D") && replacement in flag.removePrefix("-D").split('=', limit = 2)
                }
            ) refuseStaticRename("c.rename.targetCollision", "The replacement occurs in the captured macro configuration")
            val family = bind(original.facts, selection.path, selection.position)
            val sites = (family.declarations + family.references).sortedBy { it.range.start }
            val edits = sites.map { TextEdit(it.range, replacement) }
            val edit = WorkspaceEdit(listOf(FileEdit.Modify(selection.path, edits)))
            val staged = WorkspaceEditSimulator.apply(before, edit)
            val lease = OperationAuthorityLease(
                kind = LEASE_KIND, operation = OPERATION, snapshotHash = before.hash, evidenceHash = staged.hash,
                workspaceEditSha256 = WorkspaceEditIdentity.sha256(edit),
                requiredFileEvidence = listOf(
                    OperationAuthorityFileEvidence("c.rename.capturedSource", selection.path, sourceSha256),
                    OperationAuthorityFileEvidence("c.rename.compilationDatabase", original.context.databasePath, original.context.databaseSha256),
                ),
                attributes = mapOf(
                    "path" to org.refactorkit.core.ProtocolPath.serialize(selection.path), "line" to selection.position.line.toString(),
                    "character" to selection.position.character.toString(), "sourceSha256" to sourceSha256,
                    "newName" to replacement, "symbolId" to family.selected.id,
                    "compilationContextHash" to original.context.identity,
                    "c.toolchainIdentity" to toolchain.provenance.toolchainIdentity(),
                ),
            )
            Baseline(before, staged, original.context, family, edit, original.diagnostics, lease)
        }
    }

    private fun verifyStaged(baseline: Baseline, candidate: ProjectSnapshot, replacement: String): List<Diagnostic> {
        require(candidate.workspace.root == baseline.before.workspace.root &&
            candidate.copy().hash == candidate.hash && candidate.hash == baseline.staged.hash) {
            "The staged static rename image differs from the exact selected edit"
        }
        val file = baseline.family.selected.file
        val beforeText = baseline.before.files.single { it.path == file }.content
        val afterText = candidate.files.single { it.path == file }.content
        var offsetDelta = 0
        val declaration = baseline.family.declarations.single()
        val expected = (baseline.family.declarations + baseline.family.references).sortedBy { it.range.start }.associateWith { site ->
            val start = TextEdits.offsetOf(beforeText, site.range.start)
            val length = TextEdits.offsetOf(beforeText, site.range.end) - start
            val position = TextEdits.rangeForOffset(afterText, start + offsetDelta, replacement.length)
            offsetDelta += replacement.length - length
            site.copy(range = position)
        }

        return ExternalSemanticProcessManager().use { processes ->
            val compiler = CBoundedTranslationUnitFactsService(toolchain, processes, "c.rename")
            val live = if (runCatching { compiler.requireCurrent(baseline.before) }.isSuccess) baseline.before else candidate
            val staged = compile(compiler, live, candidate)
            val expectedDeclaration = expected.getValue(declaration)
            val selected = bind(staged.facts, file, expectedDeclaration.range.start)
            if (staged.context.identity != baseline.context.identity || selected.selected.name != replacement ||
                selected.declarations != listOf(expectedDeclaration) || selected.definitions != selected.declarations ||
                selected.references != baseline.family.references.map(expected::getValue)
            ) refuseStaticRename("c.rename.bindingChanged", "The staged identifier edit did not preserve the exact compiler-bound family")
            staged.diagnostics
        }
    }

    private fun compile(
        compiler: CBoundedTranslationUnitFactsService,
        live: ProjectSnapshot,
        candidate: ProjectSnapshot,
    ): CBoundedTranslationUnitCompilerResult.Available = when (val result = compiler.analyze(live, candidate,
        includeDiagnostics = true)) {
        is CBoundedTranslationUnitCompilerResult.Available -> result.also {
            if (it.diagnostics.any { diagnostic -> diagnostic.severity == Diagnostic.Severity.ERROR }) {
                refuseStaticRename("c.rename.compilerDiagnostics", "The compiler rejected the captured translation unit image")
            }
        }
        is CBoundedTranslationUnitCompilerResult.Unavailable -> throw StaticRenameRefusal(result.diagnostic)
    }

    private fun bind(
        capture: CBoundedTranslationUnitAsts,
        path: Path,
        position: SourcePosition,
    ): CCompilerNavigationFacts {
        val index = CCompilerDeclarationIndex.analyze(capture.asts, capture.sources, capture.logicalPaths)
            as? CCompilerDeclarationReadout.Found
            ?: refuseStaticRename("c.rename.cursorScopeUnavailable", "The captured C declarations are unavailable")
        return CInternalFunctionCursorBinding.resolve(capture, index.index, path, position)
            ?: refuseStaticRename("c.rename.cursorScopeUnavailable", "The exact cursor must prove a source-local static function family")
    }

    companion object {
        const val LEASE_KIND = "c.saved-static-function-rename-v1"
        const val OPERATION = "renameSymbol"
        private const val GATE_ID = "clang-c-saved-static-function-rename-v1"
    }
}
