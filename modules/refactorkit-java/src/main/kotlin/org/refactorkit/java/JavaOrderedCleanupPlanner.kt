package org.refactorkit.java

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator

/** Organizes imports and formats their post-image on one saved Java compilation unit. */
internal class JavaOrderedCleanupPlanner(private val adapter: JavaLanguageAdapter) {
    fun preview(request: RefactoringRequest): PatchPlan {
        val snapshot = request.snapshot
        fun refuse(code: String, message: String, diagnostics: List<Diagnostic> = emptyList()) = PatchPlan(
            operation = OPERATION,
            status = PatchStatus.REFUSED,
            snapshotHash = snapshot.hash,
            confidence = 0.0,
            requiresUserApproval = false,
            summary = message,
            affectedFiles = emptySet(),
            workspaceEdit = WorkspaceEdit(),
            diagnosticsBefore = diagnostics,
            refusalCode = code,
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.STRUCTURAL,
        )

        val file = request.arguments["file"]
        if (file.isNullOrBlank() || request.symbolId != null || (request.arguments["languageId"] ?: "java") != "java" ||
            request.arguments.keys.any { it !in supportedArguments }
        ) {
            return refuse("java.cleanupFile.argumentsInvalid", "Ordered cleanup requires one saved file and optional formatter profile.")
        }
        val path = try {
            ProtocolPath.parseRelative(file)
        } catch (_: IllegalArgumentException) {
            return refuse("java.cleanupFile.targetInvalid", "The cleanup target must be a normalized workspace-relative path.")
        }
        val before = snapshot.files.singleOrNull { it.path == path && it.languageId == "java" }
            ?: return refuse("java.cleanupFile.targetInvalid", "The target is not a unique saved Java source file: $path.")
        var staged = snapshot
        val stages = mutableListOf<PatchPlan>()
        for (operation in listOf("organizeImports", "formatFile")) {
            val arguments = if (operation == "formatFile") request.arguments else mapOf("file" to file)
            val child = adapter.applyRefactoring(RefactoringRequest(operation, arguments = arguments, snapshot = staged))
            if (child.status != PatchStatus.PREVIEW) {
                return refuse(
                    child.refusalCode ?: "java.cleanupFile.constituentRefused",
                    "$operation refused ordered cleanup: ${child.summary}",
                    child.diagnosticsBefore + child.diagnosticsAfterPreview,
                )
            }
            if (child.snapshotHash != staged.hash || child.riskLevel != RiskLevel.LOW ||
                child.workspaceEdit.edits.size > 1 || child.workspaceEdit.edits.any { it !is FileEdit.Modify || it.path != path }
            ) {
                return refuse("java.cleanupFile.constituentScopeUnsupported", "$operation attempted an unsupported edit during ordered cleanup.")
            }
            try {
                staged = WorkspaceEditSimulator.apply(staged, child.workspaceEdit)
            } catch (_: IllegalArgumentException) {
                return refuse("java.cleanupFile.constituentEditInvalid", "$operation produced invalid edits during ordered cleanup.")
            }
            stages += child
        }

        val after = staged.files.single { it.path == path }
        if (after.content == before.content) {
            return refuse("java.cleanupFile.noChanges", "$path is already organized and formatted.")
        }
        val (organizer, formatter) = stages
        val diagnosticsBefore = if (organizer.workspaceEdit.edits.isEmpty()) formatter.diagnosticsBefore else adapter.diagnostics(snapshot)
        val diagnosticsAfter = formatter.diagnosticsAfterPreview
        val regressions = introducedJavaCleanupErrors(diagnosticsBefore, diagnosticsAfter)
        if (regressions.isNotEmpty()) {
            return refuse("java.cleanupFile.diagnosticsRegression", "Ordered cleanup introduces ${regressions.size} Java diagnostic error(s).", regressions)
        }
        // The second stage addresses the first stage's output. Use one net edit against the saved pre-image.
        val edit = TextEdit(TextEdits.rangeForOffset(before.content, 0, before.content.length), after.content)
        return PatchPlan(
            operation = OPERATION,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = stages.minOf(PatchPlan::confidence),
            requiresUserApproval = true,
            summary = "Organize imports and then format $path.",
            affectedFiles = setOf(path),
            workspaceEdit = WorkspaceEdit(listOf(FileEdit.Modify(path, listOf(edit)))),
            diagnosticsBefore = diagnosticsBefore,
            diagnosticsAfterPreview = diagnosticsAfter,
            warnings = organizer.warnings + formatter.warnings.filterNot { it.startsWith("Formatting does not organize imports;") },
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.STRUCTURAL,
        )
    }

    companion object {
        const val OPERATION = "cleanupFile"
        private val supportedArguments = setOf(
            "file", "languageId", JavaFormatterProfile.ARGUMENT_PATH, JavaFormatterProfile.ARGUMENT_NAME, JavaFormatterProfile.ARGUMENT_XML,
        )
    }
}

internal fun introducedJavaCleanupErrors(before: List<Diagnostic>, after: List<Diagnostic>): List<Diagnostic> {
    fun identity(diagnostic: Diagnostic) = Triple(diagnostic.location?.path?.normalize(), diagnostic.code, diagnostic.message)
    val remaining = before.filter { it.severity == Diagnostic.Severity.ERROR }
        .groupingBy(::identity).eachCount().toMutableMap()
    return after.filter { diagnostic ->
        if (diagnostic.severity != Diagnostic.Severity.ERROR) return@filter false
        val key = identity(diagnostic)
        val count = remaining[key] ?: 0
        if (count == 0) true else {
            remaining[key] = count - 1
            false
        }
    }
}
