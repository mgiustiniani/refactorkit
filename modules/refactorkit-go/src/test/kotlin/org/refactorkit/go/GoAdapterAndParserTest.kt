package org.refactorkit.go

import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.Workspace
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GoAdapterAndParserTest {
    @Test
    fun parsesGoCompilerDiagnosticsWithExactUtf16ColumnsPastEmoji() {
        val line = "var x = /* 😀 */ missingSym"
        val oneBasedByteCol = line.substring(0, line.indexOf("missingSym")).toByteArray().size + 1
        val output = """
            # example.com/sample
            ./main.go:1:$oneBasedByteCol: undefined: missingSym
        """.trimIndent()
        val root = Path.of("/tmp/go-parse-test")
        val diags = GoCompilerDiagnostics.parseCompilerOutput(output, root) { listOf(line) }
        assertEquals(1, diags.size)
        val diag = diags.single()
        assertEquals(Path.of("main.go"), diag.location?.path)
        assertEquals(0, diag.location?.range?.start?.line)
        assertEquals(line.indexOf("missingSym"), diag.location?.range?.start?.character)
        assertTrue(diag.message.contains("undefined: missingSym"))
    }

    @Test
    fun publishesGoLanguageDescriptor() {
        val desc = GoLanguageAdapter.descriptor(hasGofmt = true, hasGopls = true)
        assertEquals("go", desc.languageId)
        assertEquals(setOf("go"), desc.extensions)
        assertTrue(desc.capabilities.any { it.operation == "renameSymbol" })
    }

    @Test
    fun liveGoDiagnosticsFormatAndManagedRenameWithRollbackWhenToolchainInstalled() {
        val toolchain = GoToolchain.fromPathOrNull()
        if (toolchain?.gofmtExecutable == null || toolchain.goplsExecutable == null) return

        val root = Files.createTempDirectory("refactorkit-go-managed-")
        try {
            Files.writeString(root.resolve("go.mod"), "module example.com/sample\n\ngo 1.22\n")
            val helperUnformatted = "package sample\nfunc Compute(x int) int{return x+1}\n"
            val callerSrc = "package sample\n\nfunc Run(v int) int {\n\treturn Compute(v)\n}\n"
            Files.writeString(root.resolve("helper.go"), helperUnformatted)
            Files.writeString(root.resolve("caller.go"), callerSrc)

            val snap0 = ProjectSnapshot(
                workspace = Workspace(root),
                modules = emptyList(),
                files = listOf(
                    SourceFile(Path.of("helper.go"), helperUnformatted, "go"),
                    SourceFile(Path.of("caller.go"), callerSrc, "go"),
                ),
            )
            val engine = PatchEngine(root)

            val fmtPlan = GoFormatter.previewFormat(toolchain, snap0, snap0.files.first())
            assertEquals(PatchStatus.PREVIEW, fmtPlan.status)
            assertIs<ApplyResult.Applied>(
                GoManagedRefactoringService.apply(engine, fmtPlan, snap0, ApplyAuthorization.explicit("library"), toolchain),
            )
            val formattedHelper = Files.readString(root.resolve("helper.go"))
            assertTrue(formattedHelper.contains("return x + 1"))

            val snap1 = ProjectSnapshot(
                workspace = Workspace(root),
                modules = emptyList(),
                files = listOf(
                    SourceFile(Path.of("helper.go"), formattedHelper, "go"),
                    SourceFile(Path.of("caller.go"), callerSrc, "go"),
                ),
            )
            val lines = formattedHelper.lines()
            val computeLine = lines.indexOfFirst { it.contains("func Compute") }
            val computeCol = lines[computeLine].indexOf("Compute")

            val renamePlan = GoplsSemanticClient.start(toolchain, root).use { client ->
                client.openDocument(Path.of("helper.go"), formattedHelper)
                client.openDocument(Path.of("caller.go"), callerSrc)
                client.previewRename(snap1, Path.of("helper.go"), SourcePosition(computeLine, computeCol), "Calculate")
            }
            assertEquals(PatchStatus.PREVIEW, renamePlan.status)
            assertEquals(setOf(Path.of("helper.go"), Path.of("caller.go")), renamePlan.affectedFiles)

            val applied = assertIs<ApplyResult.Applied>(
                GoManagedRefactoringService.apply(engine, renamePlan, snap1, ApplyAuthorization.explicit("library"), toolchain),
            )
            assertTrue(Files.readString(root.resolve("caller.go")).contains("return Calculate(v)"))

            assertIs<ApplyResult.Applied>(GoManagedRefactoringService.rollback(engine, applied.transaction))
            assertEquals(formattedHelper, Files.readString(root.resolve("helper.go")))
            assertEquals(callerSrc, Files.readString(root.resolve("caller.go")))
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
