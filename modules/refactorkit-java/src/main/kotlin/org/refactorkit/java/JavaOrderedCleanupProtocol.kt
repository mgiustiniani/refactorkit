package org.refactorkit.java

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.PatchDiffRenderer
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath

/** Wire admission and review of one ordered cleanup from the saved Java adapter. */
object JavaOrderedCleanupProtocol {
    const val OPERATION = JavaOrderedCleanupPlanner.OPERATION

    fun fileArguments(arguments: JsonElement?, hasSelection: Boolean): Map<String, String> {
        val values = arguments as? JsonObject
        val file = (values?.get("file") as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)
        if (file == null || values?.keys != setOf("file") || hasSelection) throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS, "cleanupFile requires only arguments.file and no symbol or selection",
        )
        return mapOf("file" to file.content)
    }

    fun requireSavedAuthority(value: JsonElement) {
        val source = value as? JsonObject
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "sourceAuthority must be an object")
        val mode = (source["kind"] as? JsonPrimitive)?.content
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing required field: sourceAuthority.kind")
        if (mode == "saved-snapshot" && source.keys != setOf("kind")) throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS, "saved-snapshot sourceAuthority accepts only kind",
        )
        try {
            JavaEditorOverlaySession.admitMutationSourceAuthority(mode)
        } catch (failure: JavaContextAuthorityException) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED, failure.message.orEmpty(),
                buildJsonObject { put("refusalCode", failure.code) },
            )
        }
    }

    fun requireSnapshot(snapshot: ProjectSnapshot, expected: String?) {
        val refusal = JavaBatchCleanupPlanner.snapshotRefusal(snapshot, expected, OPERATION) ?: return
        throw JsonRpcException(
            JsonRpcErrorCodes.PLAN_REFUSED, refusal.message,
            buildJsonObject { put("refusalCode", refusal.code) },
        )
    }

    fun review(plan: PatchPlan, snapshot: ProjectSnapshot, profile: JavaFormatterProfile?): JsonObject {
        if (plan.status == PatchStatus.REFUSED) throw JsonRpcException(
            JsonRpcErrorCodes.PLAN_REFUSED, plan.summary,
            buildJsonObject { plan.refusalCode?.let { put("refusalCode", it) } },
        )
        val diff = PatchDiffRenderer.render(snapshot, plan.workspaceEdit)
        return buildJsonObject {
            put("planId", plan.id.value)
            put("operation", plan.operation)
            put("status", plan.status.name)
            put("snapshotHash", plan.snapshotHash)
            put("summary", plan.summary)
            put("riskLevel", plan.riskLevel.name)
            put("evidence", plan.evidence.name)
            put("requiresUserApproval", plan.requiresUserApproval)
            put("affectedFiles", buildJsonArray {
                plan.affectedFiles.map(ProtocolPath::serialize).sorted().forEach { add(JsonPrimitive(it)) }
            })
            put("renderedDiff", diff.renderedDiff)
            put("diffTruncated", diff.truncated)
            put("diffTruncationReasons", buildJsonArray { diff.truncationReasons.forEach { add(JsonPrimitive(it)) } })
            profile?.let { JavaFormatterProfileProtocol.metadata(it).forEach { (name, value) -> put(name, value) } }
        }
    }
}
