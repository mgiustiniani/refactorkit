package org.refactorkit.scala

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

class ScalaCompilerAndManagedServiceTest {
    @Test
    fun compilesMultiFileScala3DetectsUtf16TypeErrorAndGatesManagedWalApplyAndRollback() {
        val toolchain = ScalaToolchain.fromPathOrNull() ?: return
        val root = Files.createTempDirectory("refactorkit-scala-managed-")
        try {
            val helperSrc = "package demo\n\nobject Helper:\n  def compute(x: Int): Int = x + 1\n"
            val appSrc = "package demo\n\nobject App:\n  val answer: Int = Helper.compute(41)\n"
            Files.writeString(root.resolve("Helper.scala"), helperSrc)
            Files.writeString(root.resolve("App.scala"), appSrc)

            val clean = ScalaCompilerDiagnostics.analyzeFiles(
                toolchain,
                root,
                listOf(Path.of("Helper.scala"), Path.of("App.scala")),
            )
            assertTrue(clean.none { it.severity == Diagnostic.Severity.ERROR }, "Expected clean Scala 3 compile: $clean")

            // Exact UTF-16 column check past emoji
            val badLine = "  def bad(): Int = /* 😀 */ \"oops\""
            val badSrc = "package demo\nobject Bad:\n$badLine\n"
            Files.writeString(root.resolve("Bad.scala"), badSrc)
            val badDiags = ScalaCompilerDiagnostics.analyzeFiles(toolchain, root, listOf(Path.of("Bad.scala")))
            val err = badDiags.first { it.severity == Diagnostic.Severity.ERROR }
            assertEquals("scala.E007", err.code)
            assertEquals(2, err.location?.range?.start?.line)
            assertEquals(badLine.indexOf("\"oops\""), err.location?.range?.start?.character)
            Files.deleteIfExists(root.resolve("Bad.scala"))

            // Managed WAL apply + rollback with staged scalac diagnostics gate
            val snapshot = ProjectSnapshot(
                workspace = Workspace(root),
                modules = emptyList(),
                files = listOf(
                    SourceFile(Path.of("Helper.scala"), helperSrc, "scala"),
                    SourceFile(Path.of("App.scala"), appSrc, "scala"),
                ),
            )
            val engine = PatchEngine(root)
            val validPlan = PatchPlan(
                operation = "renameSymbol",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 1.0,
                requiresUserApproval = true,
                summary = "Rename Helper.compute -> Helper.calculate across 2 Scala files",
                affectedFiles = setOf(Path.of("Helper.scala"), Path.of("App.scala")),
                workspaceEdit = WorkspaceEdit(
                    edits = listOf(
                        FileEdit.Modify(
                            path = Path.of("Helper.scala"),
                            textEdits = listOf(TextEdit(SourceRange(SourcePosition(3, 6), SourcePosition(3, 13)), "calculate")),
                        ),
                        FileEdit.Modify(
                            path = Path.of("App.scala"),
                            textEdits = listOf(TextEdit(SourceRange(SourcePosition(3, 27), SourcePosition(3, 34)), "calculate")),
                        ),
                    ),
                ),
                diagnosticsAfterPreview = emptyList(),
                warnings = emptyList(),
                riskLevel = RiskLevel.MEDIUM,
                evidence = RefactoringEvidence.COMPILER_PROVEN,
            )

            val applied = assertIs<ApplyResult.Applied>(
                ScalaManagedRefactoringService.apply(engine, validPlan, snapshot, ApplyAuthorization.explicit("library"), toolchain),
            )
            assertTrue(Files.readString(root.resolve("Helper.scala")).contains("def calculate"))
            assertTrue(Files.readString(root.resolve("App.scala")).contains("Helper.calculate(41)"))

            assertIs<ApplyResult.Applied>(ScalaManagedRefactoringService.rollback(engine, applied.transaction))
            assertEquals(helperSrc, Files.readString(root.resolve("Helper.scala")))
            assertEquals(appSrc, Files.readString(root.resolve("App.scala")))

            // Negative case: incomplete rename (only Helper.scala updated) must be refused by staged scalac!
            val brokenPlan = validPlan.copy(
                affectedFiles = setOf(Path.of("Helper.scala")),
                workspaceEdit = WorkspaceEdit(edits = listOf(validPlan.workspaceEdit.edits.first())),
            )
            assertIs<ApplyResult.Refused>(
                ScalaManagedRefactoringService.apply(engine, brokenPlan, snapshot, ApplyAuthorization.explicit("library"), toolchain),
            )
            assertEquals(helperSrc, Files.readString(root.resolve("Helper.scala")))
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
