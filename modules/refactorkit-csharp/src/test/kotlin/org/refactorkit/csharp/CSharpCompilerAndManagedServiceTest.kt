package org.refactorkit.csharp

import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.Diagnostic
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

class CSharpCompilerAndManagedServiceTest {
    @Test
    fun compilesMultiFileCSharpWithRoslynChecksUtf16AndGatesManagedWalApplyAndRollback() {
        val toolchain = CSharpToolchain.fromPathOrNull() ?: return
        val root = Files.createTempDirectory("refactorkit-csharp-managed-")
        try {
            val helperSrc = """
                namespace Demo;

                public static class Helper
                {
                    public static int Compute(int x) => x + 1;
                }
            """.trimIndent() + "\n"
            val appSrc = """
                namespace Demo;

                public static class App
                {
                    public static int Run() => Helper.Compute(41);
                }
            """.trimIndent() + "\n"
            Files.writeString(root.resolve("Helper.cs"), helperSrc)
            Files.writeString(root.resolve("App.cs"), appSrc)

            val clean = CSharpCompilerDiagnostics.analyzeFiles(
                toolchain,
                root,
                listOf(Path.of("Helper.cs"), Path.of("App.cs")),
            )
            assertTrue(clean.none { it.severity == Diagnostic.Severity.ERROR }, "Expected clean Roslyn compile: $clean")

            // Exact UTF-16 column check past surrogate-pair emoji
            val badLine = "        /* 😀 */ int x = \"oops\";"
            val badSrc = "namespace Demo;\npublic static class Bad\n{\n    public static int F()\n    {\n$badLine\n        return x;\n    }\n}\n"
            Files.writeString(root.resolve("Bad.cs"), badSrc)
            val badDiags = CSharpCompilerDiagnostics.analyzeFiles(toolchain, root, listOf(Path.of("Bad.cs")))
            val err = badDiags.first { it.severity == Diagnostic.Severity.ERROR }
            assertEquals("csharp.CS0029", err.code)
            assertEquals(5, err.location?.range?.start?.line)
            assertEquals(badLine.indexOf("\"oops\""), err.location?.range?.start?.character)
            Files.deleteIfExists(root.resolve("Bad.cs"))

            // Managed WAL apply + rollback with staged Roslyn diagnostics gate
            val snapshot = ProjectSnapshot(
                workspace = Workspace(root),
                modules = emptyList(),
                files = listOf(
                    SourceFile(Path.of("Helper.cs"), helperSrc, "csharp"),
                    SourceFile(Path.of("App.cs"), appSrc, "csharp"),
                ),
            )
            val engine = PatchEngine(root)
            val helperLine = helperSrc.lines()[4]
            val appLine = appSrc.lines()[4]
            val helperStart = helperLine.indexOf("Compute")
            val appStart = appLine.indexOf("Compute")
            val validPlan = PatchPlan(
                operation = "renameSymbol",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 1.0,
                requiresUserApproval = true,
                summary = "Rename Helper.Compute -> Helper.Calculate across 2 C# files",
                affectedFiles = setOf(Path.of("Helper.cs"), Path.of("App.cs")),
                workspaceEdit = WorkspaceEdit(
                    edits = listOf(
                        FileEdit.Modify(
                            path = Path.of("Helper.cs"),
                            textEdits = listOf(TextEdit(SourceRange(SourcePosition(4, helperStart), SourcePosition(4, helperStart + 7)), "Calculate")),
                        ),
                        FileEdit.Modify(
                            path = Path.of("App.cs"),
                            textEdits = listOf(TextEdit(SourceRange(SourcePosition(4, appStart), SourcePosition(4, appStart + 7)), "Calculate")),
                        ),
                    ),
                ),
                diagnosticsAfterPreview = emptyList(),
                warnings = emptyList(),
                riskLevel = RiskLevel.MEDIUM,
                evidence = RefactoringEvidence.COMPILER_PROVEN,
            )

            val applied = assertIs<ApplyResult.Applied>(
                CSharpManagedRefactoringService.apply(engine, validPlan, snapshot, ApplyAuthorization.explicit("library"), toolchain),
            )
            assertTrue(Files.readString(root.resolve("Helper.cs")).contains("int Calculate("))
            assertTrue(Files.readString(root.resolve("App.cs")).contains("Helper.Calculate(41)"))

            assertIs<ApplyResult.Applied>(CSharpManagedRefactoringService.rollback(engine, applied.transaction))
            assertEquals(helperSrc, Files.readString(root.resolve("Helper.cs")))
            assertEquals(appSrc, Files.readString(root.resolve("App.cs")))

            // Negative case: incomplete rename (only Helper.cs updated) must be refused by staged Roslyn!
            val brokenPlan = validPlan.copy(
                affectedFiles = setOf(Path.of("Helper.cs")),
                workspaceEdit = WorkspaceEdit(edits = listOf(validPlan.workspaceEdit.edits.first())),
            )
            assertIs<ApplyResult.Refused>(
                CSharpManagedRefactoringService.apply(engine, brokenPlan, snapshot, ApplyAuthorization.explicit("library"), toolchain),
            )
            assertEquals(helperSrc, Files.readString(root.resolve("Helper.cs")))
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
