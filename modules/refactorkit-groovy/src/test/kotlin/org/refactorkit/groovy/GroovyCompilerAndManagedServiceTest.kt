package org.refactorkit.groovy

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

class GroovyCompilerAndManagedServiceTest {
    @Test
    fun compilesMultiFileCompileStaticGroovyChecksUtf16AndGatesManagedWalApplyAndRollback() {
        val toolchain = GroovyToolchain.fromPathOrNull() ?: return
        val root = Files.createTempDirectory("refactorkit-groovy-managed-")
        try {
            val helperSrc = """
                package demo
                import groovy.transform.CompileStatic

                @CompileStatic
                class Helper {
                    static int compute(int x) { return x + 1 }
                }
            """.trimIndent() + "\n"
            val appSrc = """
                package demo
                import groovy.transform.CompileStatic

                @CompileStatic
                class App {
                    static int run() { return Helper.compute(41) }
                }
            """.trimIndent() + "\n"
            Files.writeString(root.resolve("Helper.groovy"), helperSrc)
            Files.writeString(root.resolve("App.groovy"), appSrc)

            val clean = GroovyCompilerDiagnostics.analyzeFiles(
                toolchain,
                root,
                listOf(Path.of("Helper.groovy"), Path.of("App.groovy")),
            )
            assertTrue(clean.none { it.severity == Diagnostic.Severity.ERROR }, "Expected clean groovyc compile: $clean")

            // Exact UTF-16 column check past surrogate-pair emoji on @CompileStatic error
            val badLine = "        /* 😀 */ int x = \"oops\""
            val badSrc = "import groovy.transform.CompileStatic\n@CompileStatic\nclass Bad {\n    static int f() {\n$badLine\n        return x\n    }\n}\n"
            Files.writeString(root.resolve("Bad.groovy"), badSrc)
            val badDiags = GroovyCompilerDiagnostics.analyzeFiles(toolchain, root, listOf(Path.of("Bad.groovy")))
            val err = badDiags.first { it.severity == Diagnostic.Severity.ERROR }
            assertEquals("groovy.staticTypeChecking", err.code)
            assertEquals(4, err.location?.range?.start?.line)
            assertEquals(badLine.indexOf("\"oops\""), err.location?.range?.start?.character)
            Files.deleteIfExists(root.resolve("Bad.groovy"))

            // Syntax error single-line format check
            val syntaxLine = "    /* 😀 */ def y = (1 +"
            Files.writeString(root.resolve("BadSyntax.groovy"), "class BadSyntax {\n$syntaxLine\n}\n")
            val syntaxDiags = GroovyCompilerDiagnostics.analyzeFiles(toolchain, root, listOf(Path.of("BadSyntax.groovy")))
            val syntaxErr = syntaxDiags.first { it.severity == Diagnostic.Severity.ERROR }
            assertEquals("groovy.syntax", syntaxErr.code)
            assertEquals(1, syntaxErr.location?.range?.start?.line)
            assertTrue((syntaxErr.location?.range?.start?.character ?: -1) >= syntaxLine.indexOf("+"))
            Files.deleteIfExists(root.resolve("BadSyntax.groovy"))

            // Managed WAL apply + rollback with staged groovyc diagnostics gate
            val snapshot = ProjectSnapshot(
                workspace = Workspace(root),
                modules = emptyList(),
                files = listOf(
                    SourceFile(Path.of("Helper.groovy"), helperSrc, "groovy"),
                    SourceFile(Path.of("App.groovy"), appSrc, "groovy"),
                ),
            )
            val engine = PatchEngine(root)
            val helperLine = helperSrc.lines()[5]
            val appLine = appSrc.lines()[5]
            val helperStart = helperLine.indexOf("compute")
            val appStart = appLine.indexOf("compute")
            val validPlan = PatchPlan(
                operation = "renameSymbol",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 1.0,
                requiresUserApproval = true,
                summary = "Rename Helper.compute -> Helper.calculate across 2 Groovy files",
                affectedFiles = setOf(Path.of("Helper.groovy"), Path.of("App.groovy")),
                workspaceEdit = WorkspaceEdit(
                    edits = listOf(
                        FileEdit.Modify(
                            path = Path.of("Helper.groovy"),
                            textEdits = listOf(TextEdit(SourceRange(SourcePosition(5, helperStart), SourcePosition(5, helperStart + 7)), "calculate")),
                        ),
                        FileEdit.Modify(
                            path = Path.of("App.groovy"),
                            textEdits = listOf(TextEdit(SourceRange(SourcePosition(5, appStart), SourcePosition(5, appStart + 7)), "calculate")),
                        ),
                    ),
                ),
                diagnosticsAfterPreview = emptyList(),
                warnings = emptyList(),
                riskLevel = RiskLevel.MEDIUM,
                evidence = RefactoringEvidence.COMPILER_PROVEN,
            )

            val applied = assertIs<ApplyResult.Applied>(
                GroovyManagedRefactoringService.apply(engine, validPlan, snapshot, ApplyAuthorization.explicit("library"), toolchain),
            )
            assertTrue(Files.readString(root.resolve("Helper.groovy")).contains("static int calculate"))
            assertTrue(Files.readString(root.resolve("App.groovy")).contains("Helper.calculate(41)"))

            assertIs<ApplyResult.Applied>(GroovyManagedRefactoringService.rollback(engine, applied.transaction))
            assertEquals(helperSrc, Files.readString(root.resolve("Helper.groovy")))
            assertEquals(appSrc, Files.readString(root.resolve("App.groovy")))

            // Negative case: incomplete rename breaks @CompileStatic call site and must be refused!
            val brokenPlan = validPlan.copy(
                affectedFiles = setOf(Path.of("Helper.groovy")),
                workspaceEdit = WorkspaceEdit(edits = listOf(validPlan.workspaceEdit.edits.first())),
            )
            assertIs<ApplyResult.Refused>(
                GroovyManagedRefactoringService.apply(engine, brokenPlan, snapshot, ApplyAuthorization.explicit("library"), toolchain),
            )
            assertEquals(helperSrc, Files.readString(root.resolve("Helper.groovy")))
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
