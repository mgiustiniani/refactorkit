package org.refactorkit.csharp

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

object CSharpManagedRefactoringService {
    fun diagnosticsGate(toolchain: CSharpToolchain): DiagnosticsGate =
        DiagnosticsGate.enabled(GATE_ID) { candidateSnapshot ->
            val tempRoot = Files.createTempDirectory("refactorkit-csharp-staged-")
            try {
                materializeCandidate(candidateSnapshot, tempRoot)
                val csFiles = candidateSnapshot.trackedFiles
                    .filter { it.languageId == CSharpLanguageAdapter.LANGUAGE_ID || it.path.toString().endsWith(".cs") }
                    .map { it.path }
                CSharpCompilerDiagnostics.analyzeFiles(toolchain, tempRoot, csFiles)
            } finally {
                runCatching {
                    Files.walk(tempRoot).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                }
            }
        }

    fun apply(
        engine: PatchEngine,
        plan: PatchPlan,
        currentSnapshot: ProjectSnapshot,
        authorization: ApplyAuthorization,
        toolchain: CSharpToolchain,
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

    const val GATE_ID = "roslyn-csc"
}
