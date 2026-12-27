package org.refactorkit.cpp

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
 * Managed apply/rollback service for C++ (C++98..C++26) and multi-standard C
 * (C89..C23) refactorings using RefactorKit's central `PatchEngine` WAL and a
 * staged `clang` / `clang++ -fsyntax-only` diagnostics gate materialized in an
 * isolated temporary directory.
 */
object CppManagedRefactoringService {
    fun diagnosticsGate(
        toolchain: CppToolchain,
        explicitStandard: String? = null,
    ): DiagnosticsGate = DiagnosticsGate.enabled(GATE_ID) { candidateSnapshot ->
        val tempRoot = Files.createTempDirectory("refactorkit-cpp-staged-")
        try {
            materializeCandidate(candidateSnapshot, tempRoot)
            val units = candidateSnapshot.trackedFiles.filter { file ->
                val ext = CLanguageStandards.extensionOf(file.path)
                val isCOrCpp = file.languageId in setOf("c", "cpp", "objective-c", "objective-c++") ||
                    ext in CLanguageStandards.C_EXTENSIONS ||
                    ext in CLanguageStandards.CPP_EXTENSIONS ||
                    ext in CLanguageStandards.OBJC_FAMILY_EXTENSIONS
                isCOrCpp && !CLanguageStandards.isHeader(file.path)
            }
            val targets = units.ifEmpty {
                candidateSnapshot.trackedFiles.filter { it.languageId in setOf("c", "cpp", "objective-c", "objective-c++") }
            }
            targets.flatMap { source ->
                CppCompilerDiagnostics.analyzeFile(
                    toolchain = toolchain,
                    workspaceRoot = tempRoot,
                    relativePath = source.path,
                    standard = explicitStandard,
                )
            }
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
        toolchain: CppToolchain,
        explicitStandard: String? = null,
    ): ApplyResult = engine.apply(
        plan = plan,
        currentSnapshot = currentSnapshot,
        authorization = authorization,
        diagnosticsGate = diagnosticsGate(toolchain, explicitStandard),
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

    const val GATE_ID = "cpp-clang-syntax-check"
}
