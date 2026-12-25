package org.refactorkit.java

import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.RefactoringRequest
import java.nio.file.Path

/** Produce the saved cleanup plan for an editor that owns writes and undo. */
class JavaSavedCleanupPreview(private val registry: LanguageAdapterRegistry) {
    data class Request(
        val path: Path,
        val editorText: String,
        val expectedSnapshotHash: String,
        val sdkHome: Path?,
        val formatterProfile: JavaFormatterProfile?,
    )

    data class Result(val plan: PatchPlan, val snapshot: ProjectSnapshot, val contextHash: String?)

    fun preview(request: Request, scan: () -> ProjectSnapshot): Result {
        val saved = scan()
        requireSnapshot(saved, request.expectedSnapshotHash)
        val source = saved.files.singleOrNull { it.path == request.path && it.languageId == "java" }
            ?: throw JavaContextAuthorityException("java.cleanupFile.targetInvalid", "The cleanup target is not a saved Java source file")
        if (request.editorText != source.content) throw JavaContextAuthorityException(
            "java.cleanupFile.documentDirty", "Save the Java document before reviewing ordered cleanup",
        )

        val context = request.sdkHome?.let { sdkHome ->
            when (val acquired = JavaBoundContext.acquire(JavaProjectContextRequest(saved.hash, sdkHome), scan)) {
                is JavaBoundContextResolution.Available -> acquired.context.also {
                    it.admitOperation(JavaOrderedCleanupPlanner.OPERATION)
                }
                is JavaBoundContextResolution.Refused -> throw JavaContextAuthorityException(acquired.code, acquired.message)
            }
        }
        val planningSnapshot = context?.snapshot ?: saved
        val plan = registry.applyRefactoring(RefactoringRequest(
            operation = JavaOrderedCleanupPlanner.OPERATION,
            arguments = mapOf("languageId" to "java", "file" to ProtocolPath.serialize(request.path)) +
                request.formatterProfile?.arguments().orEmpty(),
            snapshot = planningSnapshot,
        ))
        if (context == null) {
            requireSnapshot(scan(), saved.hash)
        } else {
            context.verifyAfterQuery(scan)?.let { throw JavaContextAuthorityException(it.code, it.message) }
        }
        return Result(plan, planningSnapshot, context?.view?.contextHash)
    }

    private fun requireSnapshot(snapshot: ProjectSnapshot, expected: String) {
        JavaBatchCleanupPlanner.snapshotRefusal(snapshot, expected, JavaOrderedCleanupPlanner.OPERATION)?.let {
            throw JavaContextAuthorityException(requireNotNull(it.code), it.message)
        }
    }
}
