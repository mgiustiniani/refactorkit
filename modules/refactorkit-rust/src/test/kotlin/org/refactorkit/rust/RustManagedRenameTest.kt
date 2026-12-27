package org.refactorkit.rust

import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdit
import org.refactorkit.core.Workspace
import org.refactorkit.core.WorkspaceEdit
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RustManagedRenameTest {
    @Test
    fun appliesCrossFileRenameWithStagedCargoGateAndRollsBackByteForByte() {
        val toolchain = RustToolchain.fromPathOrNull()
        if (toolchain?.rustAnalyzerExecutable == null || toolchain.cargoExecutable == null) return

        val root = Files.createTempDirectory("refactorkit-rust-managed-")
        try {
            Files.createDirectories(root.resolve("src"))
            Files.writeString(
                root.resolve("Cargo.toml"),
                """
                [package]
                name = "managed_sample"
                version = "0.1.0"
                edition = "2021"
                """.trimIndent() + "\n",
            )
            val helperSrc = "pub fn compute(x: i32) -> i32 {\n    x + 1\n}\n"
            val libSrc = "pub mod helper;\n\npub fn run(v: i32) -> i32 {\n    helper::compute(v)\n}\n"
            Files.writeString(root.resolve("src/helper.rs"), helperSrc)
            Files.writeString(root.resolve("src/lib.rs"), libSrc)

            val snapshot = ProjectSnapshot(
                workspace = Workspace(root),
                modules = emptyList(),
                files = listOf(
                    SourceFile(Path.of("src/helper.rs"), helperSrc, "rust"),
                    SourceFile(Path.of("src/lib.rs"), libSrc, "rust"),
                ),
            )
            val engine = PatchEngine(root)

            val plan = RustAnalyzerSemanticClient.start(toolchain, root).use { client ->
                client.openDocument(Path.of("src/helper.rs"), helperSrc)
                client.openDocument(Path.of("src/lib.rs"), libSrc)
                val ready = retryUntilNonEmpty { client.definition(Path.of("src/lib.rs"), SourcePosition(3, 12)) }
                assertTrue(ready.isNotEmpty(), "rust-analyzer did not index Cargo workspace in time")
                client.previewRename(snapshot, Path.of("src/helper.rs"), SourcePosition(0, 7), "calculate")
            }
            assertEquals(PatchStatus.PREVIEW, plan.status)

            val applied = assertIs<ApplyResult.Applied>(
                RustManagedRefactoringService.apply(
                    engine = engine,
                    plan = plan,
                    currentSnapshot = snapshot,
                    authorization = ApplyAuthorization.explicit("library"),
                    toolchain = toolchain,
                ),
            )
            assertTrue(Files.readString(root.resolve("src/helper.rs")).contains("pub fn calculate"))
            assertTrue(Files.readString(root.resolve("src/lib.rs")).contains("helper::calculate(v)"))

            assertIs<ApplyResult.Applied>(
                RustManagedRefactoringService.rollback(engine, applied.transaction),
            )
            assertEquals(helperSrc, Files.readString(root.resolve("src/helper.rs")))
            assertEquals(libSrc, Files.readString(root.resolve("src/lib.rs")))

            // Negative case: broken edit that only renames definition without callsite must be refused by staged cargo check.
            val brokenPlan = PatchPlan(
                operation = "renameSymbol",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 0.5,
                requiresUserApproval = true,
                summary = "Incomplete rename (should be refused by staged cargo check)",
                affectedFiles = setOf(Path.of("src/helper.rs")),
                workspaceEdit = WorkspaceEdit(
                    edits = listOf(
                        FileEdit.Modify(
                            path = Path.of("src/helper.rs"),
                            textEdits = listOf(
                                TextEdit(
                                    range = SourceRange(SourcePosition(0, 7), SourcePosition(0, 14)),
                                    newText = "broken_name",
                                ),
                            ),
                        ),
                    ),
                ),
                diagnosticsAfterPreview = emptyList(),
                warnings = emptyList(),
                riskLevel = RiskLevel.HIGH,
                evidence = RefactoringEvidence.STRUCTURAL,
            )
            val refused = assertIs<ApplyResult.Refused>(
                RustManagedRefactoringService.apply(
                    engine = engine,
                    plan = brokenPlan,
                    currentSnapshot = snapshot,
                    authorization = ApplyAuthorization.explicit("library"),
                    toolchain = toolchain,
                ),
            )
            assertTrue(refused.diagnostics.isNotEmpty(), "expected diagnostics refusal for broken rename")
            assertEquals(helperSrc, Files.readString(root.resolve("src/helper.rs")))
            assertEquals(libSrc, Files.readString(root.resolve("src/lib.rs")))
        } finally {
            runCatching {
                Files.walk(root)
                    .sorted(Comparator.reverseOrder())
                    .forEach(Files::deleteIfExists)
            }
        }
    }

    private fun <T> retryUntilNonEmpty(attempts: Int = 30, block: () -> List<T>): List<T> {
        var last: List<T> = emptyList()
        repeat(attempts) {
            last = runCatching(block).getOrDefault(emptyList())
            if (last.isNotEmpty()) return last
            Thread.sleep(500)
        }
        return last
    }
}
