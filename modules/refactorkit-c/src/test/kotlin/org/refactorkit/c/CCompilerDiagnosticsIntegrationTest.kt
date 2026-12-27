package org.refactorkit.c

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceFile
import org.refactorkit.core.Workspace
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Real clang syntax diagnostics on an actual translation unit. */
class CCompilerDiagnosticsIntegrationTest {
    private val clang = Path.of("/usr/bin/clang")

    @Test
    fun reportsRealSyntaxError() {
        if (!Files.isExecutable(clang)) return // clang not installed; integration not run
        val workspace = Files.createTempDirectory("refactorkit-c-diagnostics")
        val mainC = workspace.resolve("main.c")
        val content = "int broken(void) { return undefined_thing; }\n"
        Files.writeString(mainC, content)
        val snapshot = ProjectSnapshot(
            workspace = Workspace(workspace),
            modules = emptyList(),
            files = listOf(SourceFile(Path.of("main.c"), content, "c")),
        )
        val result = CCompilerDiagnostics(toolchain()).analyze(snapshot, Path.of("main.c"))
        val available = assertIs<CDiagnosticsResult.Available>(result, "Unexpected result: $result")
        assertTrue(available.diagnostics.any { it.severity == Diagnostic.Severity.ERROR && it.message.contains("undeclared identifier") })
    }

    @Test
    fun cleanFileReportsNoDiagnostics() {
        if (!Files.isExecutable(clang)) return // clang not installed; integration not run
        val workspace = Files.createTempDirectory("refactorkit-c-clean")
        val mainC = workspace.resolve("main.c")
        val content = "int compute(int x) { return x + 1; }\n"
        Files.writeString(mainC, content)
        val snapshot = ProjectSnapshot(
            workspace = Workspace(workspace),
            modules = emptyList(),
            files = listOf(SourceFile(Path.of("main.c"), content, "c")),
        )
        val result = CCompilerDiagnostics(toolchain()).analyze(snapshot, Path.of("main.c"))
        val available = assertIs<CDiagnosticsResult.Available>(result, "Unexpected result: $result")
        assertTrue(available.diagnostics.isEmpty())
    }

    private fun toolchain(): ClangSemanticToolchain {
        val configured = System.getProperty("refactorkit.c.qualificationToolchain")?.let(Path::of)
        val request = if (configured != null) {
            ClangToolchainRequest(
                Path.of(System.getProperty("java.io.tmpdir")),
                configured.resolve("usr/bin/clang-22"),
                configured.resolve("usr/bin/clangd"),
                configured.resolve("usr/bin/clang-format"),
            )
        } else {
            ClangToolchainRequest(
                Path.of(System.getProperty("java.io.tmpdir")),
                clang.toRealPath(),
                Path.of("/usr/bin/clangd").toRealPath(),
                Path.of("/usr/bin/clang-format").toRealPath(),
            )
        }
        return when (val discovered = ClangToolchainDiscoverer().discover(request)) {
            is ClangToolchainDiscovery.Available -> discovered.toolchain
            is ClangToolchainDiscovery.Refused -> error("Host Clang toolchain is unavailable: ${discovered.diagnostics}")
        }
    }
}
