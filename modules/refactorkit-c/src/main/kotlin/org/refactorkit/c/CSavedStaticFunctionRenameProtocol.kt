package org.refactorkit.c

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourcePosition

/** Opt-in wire for the retained single-source edit of a captured internal C function. */
object CSavedStaticFunctionRenameProtocol {
    const val FEATURE = "cSavedStaticFunctionRenameV1"
    private val digest = Regex("[0-9a-f]{64}")
    private val inputFields = setOf("operation", "expectedSnapshotHash", "cSavedRename", "clang", "clangd", "clangFormat")

    fun decode(snapshot: ProjectSnapshot, params: JsonObject): CSavedStaticFunctionRename {
        if (params.keys != inputFields || params.text("operation") != "renameSymbol" ||
            listOf("clang", "clangd", "clangFormat").any { params.text(it).isBlank() }
        ) invalid("The saved C rename profile requires renameSymbol, an expected snapshot and all three tool paths")
        if (params.hash("expectedSnapshotHash") != snapshot.hash) throw JsonRpcException(
            JsonRpcErrorCodes.SNAPSHOT_CHANGED, "Expected C rename snapshot is stale",
            buildJsonObject { put("refusalCode", "c.rename.snapshotStale") },
        )
        val target = params["cSavedRename"] as? JsonObject ?: invalid("cSavedRename must be an object")
        if (target.keys != setOf("path", "position", "expectedSourceSha256", "newName")) {
            invalid("cSavedRename requires path, position, expectedSourceSha256 and newName")
        }
        val point = target["position"] as? JsonObject ?: invalid("cSavedRename.position must be an object")
        if (point.keys != setOf("line", "character")) invalid("cSavedRename.position requires line and character")
        val path = try {
            ProtocolPath.parseRelative(target.text("path"))
        } catch (_: IllegalArgumentException) {
            invalid("cSavedRename.path must be workspace-relative")
        }
        return CSavedStaticFunctionRename(path,
            SourcePosition(point.coordinate("line"), point.coordinate("character")),
            target.hash("expectedSourceSha256"), target.text("newName"))
    }

    fun refusal(plan: PatchPlan): JsonRpcException {
        val stale = plan.refusalCode in setOf("c.rename.sourceStale", "c.rename.snapshotChanged")
        return JsonRpcException(if (stale) JsonRpcErrorCodes.SNAPSHOT_CHANGED else JsonRpcErrorCodes.PLAN_REFUSED,
            plan.summary, buildJsonObject { plan.refusalCode?.let { put("refusalCode", it) } })
    }

    fun attest(plan: PatchPlan): JsonObject {
        val lease = requireNotNull(plan.authorityLease)
        require(plan.managedWriteEligible && lease.kind == CManagedStaticFunctionRenameContext.LEASE_KIND)
        return buildJsonObject {
            put("managedWriteEligibility", "ELIGIBLE")
            put("cSavedRenameAuthority", buildJsonObject {
                put("schemaVersion", 1)
                put("snapshotHash", lease.snapshotHash)
                put("sourceSha256", lease.attributes.getValue("sourceSha256"))
                put("path", lease.attributes.getValue("path"))
                put("symbolId", lease.attributes.getValue("symbolId"))
                put("compilationContextHash", lease.attributes.getValue("compilationContextHash"))
                put("position", buildJsonObject {
                    put("line", lease.attributes.getValue("line").toInt())
                    put("character", lease.attributes.getValue("character").toInt())
                })
            })
        }
    }

    private fun JsonObject.text(name: String): String =
        (get(name) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
            ?: invalid("Expected string in C saved rename field $name")

    private fun JsonObject.hash(name: String): String = text(name).takeIf(digest::matches)
        ?: invalid("Expected SHA-256 digest in C saved rename field $name")

    private fun JsonObject.coordinate(name: String): Int =
        (get(name) as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull?.takeIf { it >= 0 }
            ?: invalid("Expected non-negative integer in C saved rename field $name")

    private fun invalid(message: String): Nothing = throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, message)
}
