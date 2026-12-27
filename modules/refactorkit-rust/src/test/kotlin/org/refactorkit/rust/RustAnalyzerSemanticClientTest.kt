package org.refactorkit.rust

import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.Workspace
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RustAnalyzerSemanticClientTest {
    @Test
    fun resolvesCrossFileDefinitionReferencesAndRenamePreviewViaRustAnalyzer() {
        val toolchain = RustToolchain.fromPathOrNull()
        val analyzer = toolchain?.rustAnalyzerExecutable ?: return // rust-analyzer not installed
        assertNotNull(analyzer)

        val root = Files.createTempDirectory("refactorkit-ra-ws-")
        try {
            Files.createDirectories(root.resolve("src"))
            Files.writeString(
                root.resolve("Cargo.toml"),
                """
                [package]
                name = "ra_sample"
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

            RustAnalyzerSemanticClient.start(toolchain, root).use { client ->
                client.openDocument(Path.of("src/helper.rs"), helperSrc)
                client.openDocument(Path.of("src/lib.rs"), libSrc)

                // `compute` in `src/lib.rs` at line 3, col 12.
                val callPos = SourcePosition(3, 12)
                val defs = retryUntilNonEmpty { client.definition(Path.of("src/lib.rs"), callPos) }
                assertTrue(defs.any { it.path == Path.of("src/helper.rs") && it.range.start.line == 0 }, "expected definition in src/helper.rs, got: $defs")

                val refs = client.references(Path.of("src/helper.rs"), SourcePosition(0, 7))
                assertTrue(refs.any { it.path == Path.of("src/lib.rs") }, "expected reference in src/lib.rs, got: $refs")

                val plan = client.previewRename(snapshot, Path.of("src/helper.rs"), SourcePosition(0, 7), "calculate")
                assertEquals(PatchStatus.PREVIEW, plan.status)
                assertEquals(setOf(Path.of("src/helper.rs"), Path.of("src/lib.rs")), plan.affectedFiles)
                val helperEdit = plan.workspaceEdit.edits.filterIsInstance<FileEdit.Modify>().first { it.path == Path.of("src/helper.rs") }
                assertTrue(helperEdit.textEdits.any { it.newText == "calculate" })

                // Preview must never modify files on disk.
                assertEquals(helperSrc, Files.readString(root.resolve("src/helper.rs")))
                assertEquals(libSrc, Files.readString(root.resolve("src/lib.rs")))
            }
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
        var lastError: Throwable? = null
        repeat(attempts) {
            try {
                last = block()
                lastError = null
                if (last.isNotEmpty()) return last
            } catch (ex: Throwable) {
                lastError = ex
            }
            Thread.sleep(500)
        }
        if (lastError != null) throw AssertionError("LSP query failed after $attempts attempts: ${lastError?.message}", lastError)
        return last
    }
}
