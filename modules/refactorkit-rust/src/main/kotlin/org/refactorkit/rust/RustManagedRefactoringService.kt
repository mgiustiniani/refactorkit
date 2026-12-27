package org.refactorkit.rust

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
import java.nio.file.Path

/**
 * Managed apply/rollback service for Rust refactorings using RefactorKit's
 * central `PatchEngine` WAL and a staged `cargo check --offline` diagnostics
 * gate materialized in an isolated temporary directory.
 */
object RustManagedRefactoringService {
    fun diagnosticsGate(toolchain: RustToolchain, cargoManifestContent: String? = null): DiagnosticsGate =
        DiagnosticsGate.enabled(GATE_ID) { candidateSnapshot ->
            val tempRoot = Files.createTempDirectory("refactorkit-rust-staged-")
            try {
                materializeCandidate(candidateSnapshot, tempRoot, cargoManifestContent)
                RustCargoWorkspace.check(toolchain, tempRoot)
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
        toolchain: RustToolchain,
    ): ApplyResult {
        val manifestPath = currentSnapshot.workspace.root.resolve("Cargo.toml")
        val manifestContent = if (Files.isRegularFile(manifestPath)) {
            runCatching { Files.readString(manifestPath, StandardCharsets.UTF_8) }.getOrNull()
        } else {
            null
        }
        return engine.apply(
            plan = plan,
            currentSnapshot = currentSnapshot,
            authorization = authorization,
            diagnosticsGate = diagnosticsGate(toolchain, manifestContent),
        )
    }

    fun rollback(
        engine: PatchEngine,
        transaction: Transaction,
        mode: RollbackMode = RollbackMode.NORMAL,
    ): ApplyResult = engine.rollback(transaction, mode)

    private fun materializeCandidate(
        snapshot: ProjectSnapshot,
        targetRoot: Path,
        cargoManifestContent: String?,
    ) {
        if (cargoManifestContent != null) {
            Files.writeString(targetRoot.resolve("Cargo.toml"), cargoManifestContent, StandardCharsets.UTF_8)
        } else {
            val origManifest = snapshot.workspace.root.resolve("Cargo.toml")
            if (Files.isRegularFile(origManifest)) {
                Files.copy(origManifest, targetRoot.resolve("Cargo.toml"))
            }
        }
        val origLock = snapshot.workspace.root.resolve("Cargo.lock")
        if (Files.isRegularFile(origLock)) {
            Files.copy(origLock, targetRoot.resolve("Cargo.lock"))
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

    const val GATE_ID = "rust-cargo-check"
}
