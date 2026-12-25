package org.refactorkit.java

import org.refactorkit.core.FileEdit
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.ImmutableEditorOverlayDocument
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEditSimulator
import java.nio.file.Path

enum class JavaEditorMemberOperation(
    val id: String,
    val diagnosticPrefix: String,
    internal val memberKind: String,
    internal val proposalName: String,
    val createdType: String? = null,
) {
    CHANGE_TYPE("changeType", "java.typeRepair", "field", "type-repair"),
    CHANGE_VISIBILITY("changeVisibility", "java.changeVisibility", "method", "changeVisibility"),
    ENCAPSULATE_FIELD("encapsulateField", "java.encapsulateField", "field", "encapsulateField"),
    EXTRACT_INTERFACE("extractInterface", "java.extractInterface", "type", "extractInterface", createdType = "interface"),
    EXTRACT_SUPERCLASS("extractSuperclass", "java.extractSuperclass", "type", "extractSuperclass", createdType = "superclass"),
}

data class JavaEditorMemberPreviewRequest(
    val operation: JavaEditorMemberOperation,
    val context: JavaProjectContextRequest,
    val path: Path,
    val position: SourcePosition,
    val documents: List<ImmutableEditorOverlayDocument>,
    val arguments: Map<String, String>,
)

data class JavaEditorMemberProposal(val plan: PatchPlan, val snapshot: ProjectSnapshot)

/** Use an immutable editor capture to plan an edit that the editor owns. */
class JavaEditorMemberPreview(
    private val overlays: JavaEditorOverlaySession,
    private val adapters: LanguageAdapterRegistry,
) {
    fun preview(
        request: JavaEditorMemberPreviewRequest,
        scan: () -> ProjectSnapshot,
        captureIsCurrent: () -> Boolean,
    ): JavaEditorMemberProposal {
        val operation = request.operation
        val query = JavaEditorQueryRequest(JavaEditorQueryKind.MUTATION_SELECTION, request.path, request.position, 1)
        val overlayFactory: (ProjectSnapshot) -> ImmutableEditorOverlay = { base ->
            try {
                ImmutableEditorOverlay.create(base, request.documents, expectedLanguageId = "java")
            } catch (failure: Exception) {
                throw refuse(operation, "overlayUnavailable",
                    failure.message ?: "Open Java documents do not form a valid immutable editor overlay")
            }
        }
        val available = when (val result = overlays.query(request.context, query, scan, overlayFactory)) {
            is JavaEditorQueryResult.Available -> result
            is JavaEditorQueryResult.Refused -> throw JavaContextAuthorityException(result.code, result.message)
        }
        val payload = available.payload as? JavaEditorQueryPayload.MutationSelection
            ?: throw refuse(operation, "selectionUnavailable", "JDT did not return an exact Java ${operation.memberKind} selection")
        val claim = payload.value.selection
        val selection = JavaMutationSelectionService.validate(payload.boundContext, claim, operation.id, claim.symbolId,
            request.arguments + ("file" to request.path.toString()))
        val arguments = when {
            operation == JavaEditorMemberOperation.CHANGE_TYPE ->
                request.arguments + mapOf("file" to selection.path.toString(), "bindingKey" to selection.bindingKey)
            operation.createdType != null -> request.arguments + ("file" to request.path.toString())
            else -> request.arguments
        }
        val snapshot = payload.boundContext.snapshot
        val plan = adapters.applyRefactoring(
            languageId = "java",
            request = RefactoringRequest(operation.id, symbolId = SymbolId(selection.symbolId), arguments = arguments,
                snapshot = snapshot),
        )
        if (plan.status == PatchStatus.REFUSED) {
            operation.createdType?.let { type ->
                if (plan.refusalCode == "language.planIdentityMismatch") {
                    throw refuse(operation, "snapshotMismatch", "The $type proposal is not bound to the current editor overlay")
                }
            }
            throw JavaContextAuthorityException(plan.refusalCode ?: "${operation.diagnosticPrefix}.previewRefused", plan.summary)
        }

        available.context.verifyAfterQuery(scan)?.let { throw JavaContextAuthorityException(it.code, it.message) }
        if (!captureIsCurrent()) {
            throw JavaContextAuthorityException("java.overlay.versionStale",
                "An editor document changed while the ${operation.proposalName} proposal was being planned")
        }
        if (operation == JavaEditorMemberOperation.CHANGE_TYPE) verifyTypeEdit(request.path, available.overlay, plan)
        return JavaEditorMemberProposal(plan, snapshot)
    }

    private fun verifyTypeEdit(path: Path, overlay: ImmutableEditorOverlay, plan: PatchPlan) {
        val edit = WorkspaceEditSimulator.normalize(plan.workspaceEdit).edits.singleOrNull() as? FileEdit.Modify
        if (edit == null || edit.path.normalize() != path || edit.textEdits.size != 1) {
            throw refuse(JavaEditorMemberOperation.CHANGE_TYPE, "workspaceEditShapeUnsupported",
                "The bounded field repair must produce exactly one text edit in the selected open document")
        }
        val source = overlay.document(path)?.content
            ?: throw JavaContextAuthorityException("java.overlay.selectionMissing",
                "The selected Java document is absent from the immutable editor overlay")
        try {
            TextEdits.apply(source, edit.textEdits)
        } catch (_: RuntimeException) {
            throw JavaContextAuthorityException("java.overlay.editInvalid",
                "The proposed type edit is not valid against the current editor buffer")
        }
    }

    private fun refuse(operation: JavaEditorMemberOperation, reason: String, message: String) =
        JavaContextAuthorityException("${operation.diagnosticPrefix}.$reason", message)
}
