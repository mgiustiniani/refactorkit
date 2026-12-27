package org.refactorkit.go

import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RollbackMode
import org.refactorkit.core.Transaction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Managed apply/rollback service for Go refactorings using RefactorKit's central
 * `PatchEngine` WAL and a staged offline `go vet ./...` diagnostics gate
 * materialized in an isolated temporary directory.
 */
object GoManagedRefactoringService {
    fun diagnosticsGate(toolchain: GoToolchain): DiagnosticsGate =
        DiagnosticsGate.enabled(GATE_ID) { candidateSnapshot ->
            val tempRoot = Files.createTempDirectory("refactorkit-go-staged-")
            try {
                materializeCandidate(candidateSnapshot, tempRoot)
                GoCompilerDiagnostics.analyzeWorkspace(toolchain, tempRoot)
            } finally {
                runCatching {
                    Files.walk(tempRoot)
                        .sorted(Comparator.reverseOrder())
                        .forEach(Files::deleteIfExists)
                }
            }
        }

    fun apply(
        engine: PatchEngine,
        plan: PatchPlan,
        currentSnapshot: ProjectSnapshot,
        authorization: ApplyAuthorization,
        toolchain: GoToolchain,
    ): ApplyResult = engine.apply(
        plan = plan,
        currentSnapshot = currentSnapshot,
        authorization = authorization,
        diagnosticsGate = diagnosticsGate(toolchain),
    )

    fun rollback(
        engine: PatchEngine,
        transaction: Transaction,
        mode: RollbackMode = RollbackMode.NORMAL,
    ): ApplyResult = engine.rollback(transaction, mode)

    private fun materializeCandidate(snapshot: ProjectSnapshot, targetRoot: Path) {
        for (meta in listOf("go.mod", "go.sum", "go.work", "go.work.sum")) {
            val orig = snapshot.workspace.root.resolve(meta)
            if (Files.isRegularFile(orig)) {
                Files.copy(orig, targetRoot.resolve(meta))
            }
        }
        for (file in snapshot.trackedFiles) {
            val normalizedRel = file.path.normalize()
            require(!normalizedRel.isAbsolute && !normalizedRel.startsWith("..")) {
                "Refusing to materialize unsafe path: $normalizedRel"
            }
            val dest = targetRoot.resolve(normalizedRel).normalize()
            require(dest.startsWith(targetRoot)) { "Staged path escaped temp root: $dest" }
            dest.parent?.let(Files::createDirectories)
            Files.writeString(dest, file.content, StandardCharsets.UTF_8)
        }
    }

    const val GATE_ID = "go-vet-check"
}
