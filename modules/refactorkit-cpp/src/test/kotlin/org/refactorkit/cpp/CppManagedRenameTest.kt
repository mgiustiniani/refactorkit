package org.refactorkit.cpp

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

class CppManagedRenameTest {
    @Test
    fun appliesCrossFileNamespaceRenameWithStagedClangGateAndRollsBackByteForByte() {
        val toolchain = CppToolchain.fromPathOrNull()
        if (toolchain?.clangdExecutable == null) return

        val root = Files.createTempDirectory("refactorkit-cpp-managed-")
        try {
            Files.createDirectories(root.resolve("include"))
            Files.createDirectories(root.resolve("src"))
            val headerSrc = "#pragma once\nnamespace calc {\nint compute(int x);\n}\n"
            val mathImplSrc = "#include \"math.hpp\"\nnamespace calc {\nint compute(int x) { return x + 1; }\n}\n"
            val mainSrc = "#include \"math.hpp\"\nint main() { return calc::compute(41); }\n"
            Files.writeString(root.resolve("include/math.hpp"), headerSrc)
            Files.writeString(root.resolve("src/math.cpp"), mathImplSrc)
            Files.writeString(root.resolve("src/main.cpp"), mainSrc)

            val snapshot = ProjectSnapshot(
                workspace = Workspace(root),
                modules = emptyList(),
                files = listOf(
                    SourceFile(Path.of("include/math.hpp"), headerSrc, "cpp"),
                    SourceFile(Path.of("src/math.cpp"), mathImplSrc, "cpp"),
                    SourceFile(Path.of("src/main.cpp"), mainSrc, "cpp"),
                ),
            )
            val engine = PatchEngine(root)

            val plan = CppSemanticClient.start(
                toolchain = toolchain,
                workspaceRoot = root,
                trackedRelativePaths = listOf(
                    Path.of("include/math.hpp"),
                    Path.of("src/math.cpp"),
                    Path.of("src/main.cpp"),
                ),
                explicitStandard = "c++20",
            ).use { client ->
                client.openDocument(Path.of("include/math.hpp"), headerSrc)
                client.openDocument(Path.of("src/math.cpp"), mathImplSrc)
                client.openDocument(Path.of("src/main.cpp"), mainSrc)
                var candidate: PatchPlan? = null
                for (attempt in 0 until 25) {
                    val p = client.previewRename(snapshot, Path.of("include/math.hpp"), SourcePosition(2, 4), "calculate")
                    candidate = p
                    if (p.status == PatchStatus.PREVIEW && p.affectedFiles.size == 3) break
                    Thread.sleep(250)
                }
                requireNotNull(candidate)
            }
            assertEquals(PatchStatus.PREVIEW, plan.status)
            assertEquals(
                setOf(Path.of("include/math.hpp"), Path.of("src/math.cpp"), Path.of("src/main.cpp")),
                plan.affectedFiles,
            )

            val applied = assertIs<ApplyResult.Applied>(
                CppManagedRefactoringService.apply(
                    engine = engine,
                    plan = plan,
                    currentSnapshot = snapshot,
                    authorization = ApplyAuthorization.explicit("library"),
                    toolchain = toolchain,
                    explicitStandard = "c++20",
                ),
            )
            assertTrue(Files.readString(root.resolve("include/math.hpp")).contains("int calculate(int x);"))
            assertTrue(Files.readString(root.resolve("src/math.cpp")).contains("int calculate(int x)"))
            assertTrue(Files.readString(root.resolve("src/main.cpp")).contains("calc::calculate(41)"))

            assertIs<ApplyResult.Applied>(CppManagedRefactoringService.rollback(engine, applied.transaction))
            assertEquals(headerSrc, Files.readString(root.resolve("include/math.hpp")))
            assertEquals(mathImplSrc, Files.readString(root.resolve("src/math.cpp")))
            assertEquals(mainSrc, Files.readString(root.resolve("src/main.cpp")))

            // Negative case: renaming only the header declaration without updating src/main.cpp must be refused by staged clang++.
            val brokenPlan = PatchPlan(
                operation = "renameSymbol",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 0.5,
                requiresUserApproval = true,
                summary = "Incomplete C++ rename",
                affectedFiles = setOf(Path.of("include/math.hpp")),
                workspaceEdit = WorkspaceEdit(
                    edits = listOf(
                        FileEdit.Modify(
                            path = Path.of("include/math.hpp"),
                            textEdits = listOf(
                                TextEdit(SourceRange(SourcePosition(2, 4), SourcePosition(2, 11)), "broken_fn"),
                            ),
                        ),
                    ),
                ),
                diagnosticsAfterPreview = emptyList(),
                warnings = emptyList(),
                riskLevel = RiskLevel.HIGH,
                evidence = RefactoringEvidence.STRUCTURAL,
            )
            assertIs<ApplyResult.Refused>(
                CppManagedRefactoringService.apply(
                    engine = engine,
                    plan = brokenPlan,
                    currentSnapshot = snapshot,
                    authorization = ApplyAuthorization.explicit("library"),
                    toolchain = toolchain,
                    explicitStandard = "c++20",
                ),
            )
            assertEquals(headerSrc, Files.readString(root.resolve("include/math.hpp")))
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
