package org.refactorkit.python

import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SourceFile
import org.refactorkit.core.Symbol
import org.refactorkit.core.Workspace
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PythonLanguageAdapterTest {
    private val toolchain: PythonToolchain by lazy {
        assertNotNull(PythonToolchain.fromPathOrNull(), "python3 must be installed to run PythonLanguageAdapterTest")
    }

    @Test
    fun parsesSymbolsAndUtf16RangesWithoutExecutingSourceCode() {
        val marker = Files.createTempFile("refactorkit-python-exec-check-", ".tmp")
        Files.deleteIfExists(marker)
        try {
            val source = """
                # side-effect must never run during ast.parse
                import pathlib
                pathlib.Path(r"${marker.toAbsolutePath()}").write_text("executed")
                VERSION: str = "1.0"

                class Greeter:
                    label = "😀"
                    def greet(self, name: str) -> str:
                        return f"{self.label} {name}"

                async def run_all(item):
                    return item
            """.trimIndent() + "\n"
            val file = SourceFile(Path.of("pkg/greeter.py"), source, "python")
            val snapshot = ProjectSnapshot(workspace = Workspace(Path.of(".")), modules = emptyList(), files = listOf(file))
            val adapter = PythonLanguageAdapter(toolchain)

            val index = adapter.buildSymbols(snapshot)
            assertTrue(Files.notExists(marker), "AST analysis must never execute analysed Python code")

            val namesAndKinds = index.symbols.map { it.name to it.kind }
            assertTrue(("VERSION" to Symbol.Kind.VARIABLE) in namesAndKinds)
            assertTrue(("Greeter" to Symbol.Kind.CLASS) in namesAndKinds)
            assertTrue(("label" to Symbol.Kind.FIELD) in namesAndKinds)
            assertTrue(("greet" to Symbol.Kind.METHOD) in namesAndKinds)
            assertTrue(("run_all" to Symbol.Kind.FUNCTION) in namesAndKinds)

            val greet = index.symbols.first { it.name == "greet" }
            assertEquals("pkg.greeter#Greeter.greet", greet.id.value)
            assertEquals(7, greet.location.range.start.line)
            assertEquals(4, greet.location.range.start.character)
        } finally {
            Files.deleteIfExists(marker)
        }
    }

    @Test
    fun reportsRealSyntaxErrorWithUtf16Location() {
        val source = "x = \"😀\"; def broken(:\n    pass\n"
        val file = SourceFile(Path.of("bad.py"), source, "python")
        val adapter = PythonLanguageAdapter(toolchain)

        val parsed = adapter.parse(file)
        assertEquals(1, parsed.diagnostics.size)
        val diag = parsed.diagnostics.first()
        assertEquals("python.syntaxError", diag.code)
        val loc = assertNotNull(diag.location)
        assertEquals(0, loc.range.start.line)
        assertTrue(loc.range.start.character >= 10, "expected UTF-16 offset past supplementary emoji, got ${loc.range.start.character}")
    }

    @Test
    fun refusesMutationsConservativelyAndRejectsInvalidToolchainPaths() {
        val file = SourceFile(Path.of("app.py"), "def f():\n    return 1\n", "python")
        val snapshot = ProjectSnapshot(workspace = Workspace(Path.of(".")), modules = emptyList(), files = listOf(file))
        val adapter = PythonLanguageAdapter(toolchain)

        val plan = adapter.applyRefactoring(RefactoringRequest(operation = "renameSymbol", snapshot = snapshot))
        assertEquals(PatchStatus.REFUSED, plan.status)
        assertEquals("python.operationUnsupported", plan.refusalCode)
        assertTrue(plan.affectedFiles.isEmpty())
        assertTrue(adapter.findReferences(org.refactorkit.core.SymbolId("app#f")).isEmpty())

        assertFailsWith<IllegalArgumentException> {
            PythonToolchain(Path.of("python3"))
        }
        assertFailsWith<IllegalArgumentException> {
            PythonToolchain(Path.of("/nonexistent/refactorkit-python3"))
        }
    }
}
