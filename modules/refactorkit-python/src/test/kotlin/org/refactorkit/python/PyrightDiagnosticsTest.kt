package org.refactorkit.python

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticLocationPrecision
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PyrightDiagnosticsTest {
    private val pyrightPath: Path? by lazy {
        val candidates = listOfNotNull(
            System.getProperty("refactorkit.python.pyright")?.let(Path::of),
            Path.of(System.getProperty("user.home"), ".local/share/refactorkit-tools/node_modules/.bin/pyright"),
        )
        candidates.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
    }

    @Test
    fun reportsCrossFileTypeErrorsWithExactUtf16Ranges() {
        val pyright = pyrightPath ?: return // pyright not installed on this host
        val tempRoot = Files.createTempDirectory("refactorkit-pyright-ws-")
        try {
            Files.writeString(
                tempRoot.resolve("helper.py"),
                "def add(a: int, b: int) -> int:\n    return a + b\n",
            )
            Files.writeString(
                tempRoot.resolve("app.py"),
                "from helper import add\n\nx: int = add(1, \"😀\")\n",
            )

            val result = PyrightDiagnostics.analyzeWorkspace(
                pyrightExecutable = pyright,
                workspaceRoot = tempRoot,
                pythonExecutable = PythonToolchain.fromPathOrNull()?.executable,
            )
            assertNotNull(result.pyrightVersion)
            assertTrue(result.filesAnalyzed >= 2, "expected >= 2 files analyzed, got ${result.filesAnalyzed}")
            val err = result.diagnostics.firstOrNull { it.severity == Diagnostic.Severity.ERROR && it.code == "reportArgumentType" }
            assertNotNull(err, "expected reportArgumentType from pyright, got: ${result.diagnostics}")
            assertEquals(DiagnosticLocationPrecision.EXACT_RANGE, err.locationPrecision)
            val loc = assertNotNull(err.location)
            assertEquals(Path.of("app.py"), loc.path)
            assertEquals(2, loc.range.start.line)
            assertEquals(16, loc.range.start.character)
            assertEquals(20, loc.range.end.character)

            // Fix error and verify clean cross-file analysis.
            Files.writeString(
                tempRoot.resolve("app.py"),
                "from helper import add\n\nx: int = add(1, 2)\n",
            )
            val clean = PyrightDiagnostics.analyzeWorkspace(
                pyrightExecutable = pyright,
                workspaceRoot = tempRoot,
                pythonExecutable = PythonToolchain.fromPathOrNull()?.executable,
            )
            assertTrue(clean.diagnostics.none { it.severity == Diagnostic.Severity.ERROR }, "expected clean pyright result, got: ${clean.diagnostics}")
        } finally {
            runCatching {
                Files.walk(tempRoot)
                    .sorted(Comparator.reverseOrder())
                    .forEach(Files::deleteIfExists)
            }
        }
    }
}
