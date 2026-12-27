package org.refactorkit.python

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.refactorkit.core.LanguageCapabilityProtocol
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.Workspace
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
                        def inner(msg: str) -> str:
                            prefix = msg
                            return prefix
                        return inner(f"{self.label} {name}")

                async def run_all(item):
                    return item
            """.trimIndent() + "\n"
            val path = Path.of("pkg/greeter.py")
            val file = SourceFile(path, source, "python")
            val snapshot = ProjectSnapshot(workspace = Workspace(Path.of(".")), modules = emptyList(), files = listOf(file))
            val adapter = PythonLanguageAdapter(toolchain)

            val index = adapter.buildSymbols(snapshot)
            assertTrue(Files.notExists(marker), "AST analysis must never execute analysed Python code")

            val namesAndKinds = index.symbols.map { it.name to it.kind }
            assertTrue(("VERSION" to Symbol.Kind.VARIABLE) in namesAndKinds)
            assertTrue(("Greeter" to Symbol.Kind.CLASS) in namesAndKinds)
            assertTrue(("label" to Symbol.Kind.FIELD) in namesAndKinds)
            assertTrue(("greet" to Symbol.Kind.METHOD) in namesAndKinds)
            assertTrue(("name" to Symbol.Kind.PARAMETER) in namesAndKinds)
            assertTrue(("inner" to Symbol.Kind.FUNCTION) in namesAndKinds)
            assertTrue(("msg" to Symbol.Kind.PARAMETER) in namesAndKinds)
            assertTrue(("prefix" to Symbol.Kind.VARIABLE) in namesAndKinds)
            assertTrue(("run_all" to Symbol.Kind.FUNCTION) in namesAndKinds)

            val greet = index.symbols.first { it.name == "greet" }
            assertEquals("pkg.greeter#Greeter.greet", greet.id.value)
            assertEquals(7, greet.location.range.start.line)
            assertEquals(4, greet.location.range.start.character)

            // Narrowest enclosing symbol lookup on UTF-16 positions.
            val paramName = adapter.resolveSymbol(
                SourceLocation(path, SourceRange(SourcePosition(7, 20), SourcePosition(7, 24))),
            ).symbol
            assertEquals("pkg.greeter#Greeter.greet.name", paramName?.id?.value)
            assertEquals(Symbol.Kind.PARAMETER, paramName?.kind)

            val innerVar = adapter.resolveSymbol(
                SourceLocation(path, SourceRange(SourcePosition(9, 12), SourcePosition(9, 18))),
            ).symbol
            assertEquals("pkg.greeter#Greeter.greet.inner.prefix", innerVar?.id?.value)

            val outside = adapter.resolveSymbol(
                SourceLocation(path, SourceRange(SourcePosition(0, 0), SourcePosition(0, 5))),
            ).symbol
            assertNull(outside)
        } finally {
            Files.deleteIfExists(marker)
        }
    }

    @Test
    fun reportsRealSyntaxErrorWithExactUtf16Location() {
        val source = "x = \"😀\"; def broken(:\n    pass\n"
        val file = SourceFile(Path.of("bad.py"), source, "python")
        val adapter = PythonLanguageAdapter(toolchain)

        val parsed = adapter.parse(file)
        assertEquals(1, parsed.diagnostics.size)
        val diag = parsed.diagnostics.first()
        assertEquals("python.syntaxError", diag.code)
        val loc = assertNotNull(diag.location)
        assertEquals(0, loc.range.start.line)
        assertEquals(10, loc.range.start.character)
        assertEquals(0, loc.range.end.line)
        assertEquals(13, loc.range.end.character)
    }

    @Test
    fun publishesHonestReadOnlyCapabilityDescriptorAndVersion() {
        val version = assertNotNull(toolchain.probeVersion())
        assertTrue(Regex("""\d+\.\d+\.\d+""").matches(version), "unexpected Python version: $version")

        val rendered = LanguageCapabilityProtocol.render(listOf(PythonLanguageAdapter.descriptor()))
        assertEquals("1", rendered.getValue("schemaVersion").jsonPrimitive.content)
        val adapterJson = rendered.getValue("adapters").jsonArray.single().jsonObject
        assertEquals("python", adapterJson.getValue("languageId").jsonPrimitive.content)
        assertEquals("python-stdlib-ast", adapterJson.getValue("backend").jsonPrimitive.content)

        val byOp = adapterJson.getValue("capabilities").jsonArray
            .map { it.jsonObject }
            .associateBy { it.getValue("operation").jsonPrimitive.content }
        assertEquals("structural", byOp.getValue("diagnostics").getValue("stability").jsonPrimitive.content)
        assertEquals("none", byOp.getValue("diagnostics").getValue("mutationAuthority").jsonPrimitive.content)
        assertEquals("structural", byOp.getValue("symbols").getValue("stability").jsonPrimitive.content)
        assertEquals("refused", byOp.getValue("references").getValue("stability").jsonPrimitive.content)
        assertEquals("refused", byOp.getValue("renameSymbol").getValue("stability").jsonPrimitive.content)
    }

    @Test
    fun refusesMutationsConservativelyOversizedFilesAndInvalidToolchainPaths() {
        val file = SourceFile(Path.of("app.py"), "def f():\n    return 1\n", "python")
        val snapshot = ProjectSnapshot(workspace = Workspace(Path.of(".")), modules = emptyList(), files = listOf(file))
        val adapter = PythonLanguageAdapter(toolchain)

        val plan = adapter.applyRefactoring(RefactoringRequest(operation = "renameSymbol", snapshot = snapshot))
        assertEquals(PatchStatus.REFUSED, plan.status)
        assertEquals("python.operationUnsupported", plan.refusalCode)
        assertTrue(plan.affectedFiles.isEmpty())
        assertTrue(adapter.findReferences(org.refactorkit.core.SymbolId("app#f")).isEmpty())

        val oversized = SourceFile(Path.of("big.py"), "x = 1\n".repeat(400_000), "python")
        val oversizedDiag = adapter.parse(oversized).diagnostics.single()
        assertEquals("python.sourceLimitExceeded", oversizedDiag.code)

        assertFailsWith<IllegalArgumentException> {
            PythonToolchain(Path.of("python3"))
        }
        assertFailsWith<IllegalArgumentException> {
            PythonToolchain(Path.of("/nonexistent/refactorkit-python3"))
        }
    }
}
