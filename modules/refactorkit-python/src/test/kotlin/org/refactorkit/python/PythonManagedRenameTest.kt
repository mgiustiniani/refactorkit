package org.refactorkit.python

import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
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

class PythonManagedRenameTest {
    private val pyrightPath: Path? by lazy {
        Path.of(System.getProperty("user.home"), ".local/share/refactorkit-tools/node_modules/.bin/pyright")
            .takeIf { Files.isRegularFile(it) && Files.isExecutable(it) }
    }
    private val langServerPath: Path? by lazy {
        Path.of(System.getProperty("user.home"), ".local/share/refactorkit-tools/node_modules/.bin/pyright-langserver")
            .takeIf { Files.isRegularFile(it) && Files.isExecutable(it) }
    }

    @Test
    fun appliesCrossFileRenameWithStagedPyrightGateAndRollsBackByteForByte() {
        val pyright = pyrightPath ?: return
        val server = langServerPath ?: return
        val python = PythonToolchain.fromPathOrNull()?.executable

        val root = Files.createTempDirectory("refactorkit-python-managed-")
        try {
            val helperSrc = "def compute(value: int) -> int:\n    return value + 1\n"
            val appSrc = "from helper import compute\n\nresult: int = compute(41)\n"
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
            val engine = PatchEngine(root)

            val plan = PyrightSemanticClient.start(server, root).use { client ->
                client.openDocument(Path.of("helper.py"), helperSrc)
                client.openDocument(Path.of("app.py"), appSrc)
                client.previewRename(snapshot, Path.of("helper.py"), SourcePosition(0, 6), "calculate")
            }
            assertEquals(PatchStatus.PREVIEW, plan.status)

            val applied = assertIs<ApplyResult.Applied>(
                PythonManagedRefactoringService.apply(
                    engine = engine,
                    plan = plan,
                    currentSnapshot = snapshot,
                    authorization = ApplyAuthorization.explicit("library"),
                    pyrightExecutable = pyright,
                    pythonExecutable = python,
                ),
            )
            assertTrue(Files.readString(root.resolve("helper.py")).contains("def calculate"))
            assertTrue(Files.readString(root.resolve("app.py")).contains("from helper import calculate"))

            assertIs<ApplyResult.Applied>(
                PythonManagedRefactoringService.rollback(engine, applied.transaction),
            )
            assertEquals(helperSrc, Files.readString(root.resolve("helper.py")))
            assertEquals(appSrc, Files.readString(root.resolve("app.py")))

            // Negative case: incomplete rename breaks `from helper import compute` in app.py -> refused by staged pyright!
            val brokenPlan = PatchPlan(
                operation = "renameSymbol",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 0.5,
                requiresUserApproval = true,
                summary = "Incomplete rename (should be refused by staged pyright)",
                affectedFiles = setOf(Path.of("helper.py")),
                workspaceEdit = WorkspaceEdit(
                    edits = listOf(
                        FileEdit.Modify(
                            path = Path.of("helper.py"),
                            textEdits = listOf(
                                TextEdit(
                                    range = SourceRange(SourcePosition(0, 4), SourcePosition(0, 11)),
                                    newText = "broken_name",
                                ),
                            ),
                        ),
                    ),
                ),
                diagnosticsAfterPreview = emptyList(),
                warnings = emptyList(),
                riskLevel = RiskLevel.HIGH,
                evidence = RefactoringEvidence.STRUCTURAL,
            )
            val refused = assertIs<ApplyResult.Refused>(
                PythonManagedRefactoringService.apply(
                    engine = engine,
                    plan = brokenPlan,
                    currentSnapshot = snapshot,
                    authorization = ApplyAuthorization.explicit("library"),
                    pyrightExecutable = pyright,
                    pythonExecutable = python,
                ),
            )
            assertTrue(refused.diagnostics.isNotEmpty(), "expected pyright refusal for incomplete rename")
            assertEquals(helperSrc, Files.readString(root.resolve("helper.py")))
            assertEquals(appSrc, Files.readString(root.resolve("app.py")))
        } finally {
            runCatching {
                Files.walk(root)
                    .sorted(Comparator.reverseOrder())
                    .forEach(Files::deleteIfExists)
            }
        }
    }
}
