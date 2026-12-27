package org.refactorkit.clojure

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

class ClojureDiagnosticsAndManagedServiceTest {
    @Test
    fun parsesCljKondoJsonOutputAccurately() {
        val root = Path.of("/workspace/demo")
        val json = """
            {"findings":[
              {"filename":"/workspace/demo/src/core.clj","row":3,"col":5,"end-row":3,"end-col":12,"level":"error","type":"unresolved-symbol","message":"Unresolved symbol: unknown"}
            ]}
        """.trimIndent()
        val diags = ClojureDiagnostics.parseCljKondoJson(json, root) {
            listOf("(ns demo.core)", "", "    (unknown 1)")
        }
        assertEquals(1, diags.size)
        val d = diags.single()
        assertEquals("clojure.unresolved-symbol", d.code)
        assertEquals(Diagnostic.Severity.ERROR, d.severity)
        assertEquals(Path.of("src/core.clj"), d.location?.path)
        assertEquals(2, d.location?.range?.start?.line)
        assertEquals(4, d.location?.range?.start?.character)
        assertEquals(11, d.location?.range?.end?.character)
    }

    @Test
    fun validatesClojureFormsOfflineRefusesReadEvalAndGatesManagedWalApplyAndRollback() {
        val toolchain = ClojureToolchain.fromPathOrNull() ?: return
        val root = Files.createTempDirectory("refactorkit-clojure-managed-")
        try {
            val coreSrc = "(ns demo.core)\n\n(defn compute [x]\n  #?(:clj (+ x 1) :cljs (+ x 1)))\n"
            val appSrc = "(ns demo.app\n  (:require [demo.core :as core]))\n\n(defn run []\n  (core/compute 41))\n"
            Files.writeString(root.resolve("core.cljc"), coreSrc)
            Files.writeString(root.resolve("app.clj"), appSrc)

            val clean = ClojureDiagnostics.analyzeFiles(
                toolchain,
                root,
                listOf(Path.of("core.cljc"), Path.of("app.clj")),
            )
            assertTrue(clean.none { it.severity == Diagnostic.Severity.ERROR }, "Expected clean Clojure read: $clean")

            // Syntax error detection past emoji comment
            val badSrc = "(ns demo.bad)\n(defn broken [x]\n  #_😀 (+ x 1]))\n"
            Files.writeString(root.resolve("bad.clj"), badSrc)
            val badDiags = ClojureDiagnostics.analyzeFiles(toolchain, root, listOf(Path.of("bad.clj")))
            val err = badDiags.first { it.severity == Diagnostic.Severity.ERROR }
            assertEquals(2, err.location?.range?.start?.line)
            Files.deleteIfExists(root.resolve("bad.clj"))

            // Security invariant: #=(...) reader eval MUST be refused and NEVER executed!
            val attackSrc = "(ns demo.attack)\n(def boom #=(java.lang.System/exit 99))\n"
            Files.writeString(root.resolve("attack.clj"), attackSrc)
            val attackDiags = ClojureDiagnostics.analyzeFiles(toolchain, root, listOf(Path.of("attack.clj")))
            assertTrue(attackDiags.any { it.severity == Diagnostic.Severity.ERROR }, "Expected #=() read-eval to be refused")
            Files.deleteIfExists(root.resolve("attack.clj"))

            // Managed WAL apply + rollback with staged Clojure diagnostics gate
            val snapshot = ProjectSnapshot(
                workspace = Workspace(root),
                modules = emptyList(),
                files = listOf(
                    SourceFile(Path.of("core.cljc"), coreSrc, "clojure"),
                    SourceFile(Path.of("app.clj"), appSrc, "clojure"),
                ),
            )
            val engine = PatchEngine(root)
            val validPlan = PatchPlan(
                operation = "renameSymbol",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 1.0,
                requiresUserApproval = true,
                summary = "Rename compute -> calculate across 2 Clojure files",
                affectedFiles = setOf(Path.of("core.cljc"), Path.of("app.clj")),
                workspaceEdit = WorkspaceEdit(
                    edits = listOf(
                        FileEdit.Modify(
                            path = Path.of("core.cljc"),
                            textEdits = listOf(TextEdit(SourceRange(SourcePosition(2, 6), SourcePosition(2, 13)), "calculate")),
                        ),
                        FileEdit.Modify(
                            path = Path.of("app.clj"),
                            textEdits = listOf(TextEdit(SourceRange(SourcePosition(4, 8), SourcePosition(4, 15)), "calculate")),
                        ),
                    ),
                ),
                diagnosticsAfterPreview = emptyList(),
                warnings = emptyList(),
                riskLevel = RiskLevel.MEDIUM,
                evidence = RefactoringEvidence.STRUCTURAL,
            )

            val applied = assertIs<ApplyResult.Applied>(
                ClojureManagedRefactoringService.apply(engine, validPlan, snapshot, ApplyAuthorization.explicit("library"), toolchain),
            )
            assertTrue(Files.readString(root.resolve("core.cljc")).contains("(defn calculate"))
            assertTrue(Files.readString(root.resolve("app.clj")).contains("(core/calculate 41)"))

            assertIs<ApplyResult.Applied>(ClojureManagedRefactoringService.rollback(engine, applied.transaction))
            assertEquals(coreSrc, Files.readString(root.resolve("core.cljc")))
            assertEquals(appSrc, Files.readString(root.resolve("app.clj")))

            // Negative case: edit introducing unbalanced paren MUST be refused by staged Clojure gate!
            val brokenPlan = PatchPlan(
                operation = "renameSymbol",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 0.5,
                requiresUserApproval = true,
                summary = "Broken edit leaving unbalanced paren",
                affectedFiles = setOf(Path.of("app.clj")),
                workspaceEdit = WorkspaceEdit(
                    edits = listOf(
                        FileEdit.Modify(
                            path = Path.of("app.clj"),
                            textEdits = listOf(TextEdit(SourceRange(SourcePosition(4, 18), SourcePosition(4, 20)), "")),
                        ),
                    ),
                ),
                diagnosticsAfterPreview = emptyList(),
                warnings = emptyList(),
                riskLevel = RiskLevel.HIGH,
                evidence = RefactoringEvidence.STRUCTURAL,
            )
            assertIs<ApplyResult.Refused>(
                ClojureManagedRefactoringService.apply(engine, brokenPlan, snapshot, ApplyAuthorization.explicit("library"), toolchain),
            )
            assertEquals(appSrc, Files.readString(root.resolve("app.clj")))
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
