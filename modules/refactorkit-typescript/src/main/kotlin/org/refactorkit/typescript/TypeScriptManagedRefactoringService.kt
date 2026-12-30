package org.refactorkit.typescript

import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RollbackMode
import org.refactorkit.core.Transaction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Staged TypeScript Compiler API (`ts.createLanguageService` / `tsc`) diagnostics
 * gate for WAL-managed TypeScript and JavaScript refactorings (`organizeImports`,
 * `renameSymbol`, `extractVariable`, `extractFunction`, `sourceFileRelocation`).
 */
object TypeScriptManagedRefactoringService {
    const val GATE_ID = "typescript-compiler-check"

    private val AUX_CONFIG_FILES = listOf(
        "tsconfig.json",
        "jsconfig.json",
        "package.json",
        "tsconfig.base.json",
        "tsconfig.app.json",
    )

    fun diagnosticsGate(
        toolchain: TypeScriptAutoToolchain,
        originalWorkspaceRoot: Path,
    ): DiagnosticsGate = DiagnosticsGate.enabled(GATE_ID) { candidateSnapshot ->
        analyzeSnapshot(toolchain, originalWorkspaceRoot, candidateSnapshot)
    }

    fun analyzeSnapshot(
        toolchain: TypeScriptAutoToolchain,
        originalWorkspaceRoot: Path,
        candidateSnapshot: ProjectSnapshot,
        filterFile: Path? = null,
    ): List<Diagnostic> {
        val tempRoot = Files.createTempDirectory("refactorkit-ts-staged-")
        try {
            materializeCandidate(candidateSnapshot, originalWorkspaceRoot, tempRoot)
            val managedFiles = candidateSnapshot.trackedFiles
                .map { it.path.normalize() }
                .filter(TypeScriptAutoToolchain::isManagedSourcePath)
            if (managedFiles.isEmpty()) return emptyList()

            return TypeScriptLanguageServiceClient.start(toolchain, tempRoot).use { client ->
                for (sf in candidateSnapshot.trackedFiles) {
                    if (TypeScriptAutoToolchain.isManagedSourcePath(sf.path)) {
                        client.syncDocument(sf.path, sf.content)
                    }
                }
                if (filterFile != null) {
                    client.diagnostics(filterFile)
                } else {
                    client.diagnostics(null)
                }
            }
        } finally {
            // Unlink symlinked node_modules without traversing into originalWorkspaceRoot!
            runCatching { Files.deleteIfExists(tempRoot.resolve("node_modules")) }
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
        toolchain: TypeScriptAutoToolchain,
    ): ApplyResult = engine.apply(
        plan = plan,
        currentSnapshot = currentSnapshot,
        authorization = authorization,
        diagnosticsGate = diagnosticsGate(toolchain, currentSnapshot.workspace.root),
    )

    fun rollback(
        engine: PatchEngine,
        transaction: Transaction,
        mode: RollbackMode = RollbackMode.NORMAL,
    ): ApplyResult = engine.rollback(transaction, mode)

    private fun materializeCandidate(
        snapshot: ProjectSnapshot,
        originalWorkspaceRoot: Path,
        targetRoot: Path,
    ) {
        val normalizedOrigin = originalWorkspaceRoot.toAbsolutePath().normalize()
        for (auxName in AUX_CONFIG_FILES) {
            val src = normalizedOrigin.resolve(auxName).normalize()
            if (src.startsWith(normalizedOrigin) &&
                Files.isRegularFile(src, LinkOption.NOFOLLOW_LINKS) &&
                Files.size(src) <= 1_048_576L
            ) {
                val dest = targetRoot.resolve(auxName).normalize()
                if (dest.startsWith(targetRoot)) {
                    Files.copy(src, dest)
                }
            }
        }

        val originNodeModules = normalizedOrigin.resolve("node_modules")
        val targetNodeModules = targetRoot.resolve("node_modules")
        if (Files.isDirectory(originNodeModules) && !Files.exists(targetNodeModules, LinkOption.NOFOLLOW_LINKS)) {
            runCatching { Files.createSymbolicLink(targetNodeModules, originNodeModules) }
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
}
