package org.refactorkit.python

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
import kotlin.test.assertTrue

class PyrightSemanticClientTest {
    private val langServerPath: Path? by lazy {
        val candidates = listOfNotNull(
            System.getProperty("refactorkit.python.pyrightLangServer")?.let(Path::of),
            Path.of(System.getProperty("user.home"), ".local/share/refactorkit-tools/node_modules/.bin/pyright-langserver"),
        )
        candidates.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
    }

    @Test
    fun resolvesCrossFileDefinitionReferencesAndRenamePreviewViaPyright() {
        val server = langServerPath ?: return // pyright-langserver not installed on this host
        val root = Files.createTempDirectory("refactorkit-pyright-lsp-")
        try {
            val helperSrc = "def compute(value: int) -> int:\n    return value + 1\n"
            val appSrc = "from helper import compute\n\nresult = compute(41)\n"
            Files.writeString(root.resolve("helper.py"), helperSrc)
            Files.writeString(root.resolve("app.py"), appSrc)

            val snapshot = ProjectSnapshot(
                workspace = Workspace(root),
                modules = emptyList(),
                files = listOf(
                    SourceFile(Path.of("helper.py"), helperSrc, "python"),
                    SourceFile(Path.of("app.py"), appSrc, "python"),
                ),
            )

            PyrightSemanticClient.start(server, root).use { client ->
                client.openDocument(Path.of("helper.py"), helperSrc)
                client.openDocument(Path.of("app.py"), appSrc)

                // `compute` call on line 2, col 9 in app.py.
                val defs = client.definition(Path.of("app.py"), SourcePosition(2, 11))
                assertTrue(defs.any { it.path == Path.of("helper.py") && it.range.start.line == 0 }, "expected def in helper.py, got: $defs")

                val refs = client.references(Path.of("helper.py"), SourcePosition(0, 6))
                assertTrue(refs.any { it.path == Path.of("app.py") }, "expected ref in app.py, got: $refs")

                val plan = client.previewRename(snapshot, Path.of("helper.py"), SourcePosition(0, 6), "calculate")
                assertEquals(PatchStatus.PREVIEW, plan.status)
                assertEquals(setOf(Path.of("helper.py"), Path.of("app.py")), plan.affectedFiles)
                val helperEdit = plan.workspaceEdit.edits.filterIsInstance<FileEdit.Modify>().first { it.path == Path.of("helper.py") }
                assertTrue(helperEdit.textEdits.any { it.newText == "calculate" })

                // Preview must never modify files on disk.
                assertEquals(helperSrc, Files.readString(root.resolve("helper.py")))
                assertEquals(appSrc, Files.readString(root.resolve("app.py")))
            }
        } finally {
            runCatching {
                Files.walk(root)
                    .sorted(Comparator.reverseOrder())
                    .forEach(Files::deleteIfExists)
            }
        }
    }
}
