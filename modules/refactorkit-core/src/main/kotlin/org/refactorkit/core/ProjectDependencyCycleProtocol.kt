package org.refactorkit.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Transport-neutral boundary for the saved build-model inspection. */
object ProjectDependencyCycleProtocol {
    private const val MAX_PROVIDER_ID_CHARS = 128
    private const val SNAPSHOT_HASH_PATTERN = "^[a-f0-9]{64}$"
    private val snapshotHashFormat = Regex(SNAPSHOT_HASH_PATTERN)
    private val fields = setOf("expectedSnapshotHash", "providerId")

    data class Request(val expectedSnapshotHash: String, val providerId: String)

    fun decode(request: JsonObject): Request {
        if (request.keys != fields) invalid("Expected expectedSnapshotHash and providerId")
        val expectedSnapshotHash = request.string("expectedSnapshotHash")
        if (!snapshotHashFormat.matches(expectedSnapshotHash)) {
            invalid("expectedSnapshotHash must be a lowercase SHA-256 digest")
        }
        val providerId = request.string("providerId")
        if (providerId.isBlank() || providerId.length > MAX_PROVIDER_ID_CHARS || providerId.any(Char::isISOControl)) {
            invalid("providerId must be a nonblank build provider ID of at most $MAX_PROVIDER_ID_CHARS characters")
        }
        return Request(expectedSnapshotHash, providerId)
    }

    fun requestSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        put("required", JsonArray(fields.map(::JsonPrimitive)))
        put("properties", buildJsonObject {
            put("expectedSnapshotHash", buildJsonObject {
                put("type", "string")
                put("pattern", SNAPSHOT_HASH_PATTERN)
                put("description", "Exact saved project snapshot hash.")
            })
            put("providerId", buildJsonObject {
                put("type", "string")
                put("minLength", 1)
                put("maxLength", MAX_PROVIDER_ID_CHARS)
                put("description", "Captured build-model provider ID.")
            })
        })
    }

    fun inspect(snapshot: ProjectSnapshot, request: Request): JsonObject {
        val result = ProjectDependencyCycleInspection.inspect(snapshot, request.expectedSnapshotHash, request.providerId)
        return buildJsonObject {
            put("schemaVersion", 1)
            put("snapshotHash", result.snapshotHash)
            put("providerId", result.providerId)
            put("dependencyScope", "main-compile")
            when (result) {
                is ProjectDependencyCycleResult.Ready -> {
                    put("status", "ready")
                    put("buildModelStatus", "available")
                    put("cyclicModuleGroups", JsonArray(result.cyclicModuleGroups.map { group ->
                        JsonArray(group.map(::JsonPrimitive))
                    }))
                }
                is ProjectDependencyCycleResult.Refused -> {
                    put("status", "refused")
                    put("reason", result.reason.code)
                    result.buildModelStatus?.let { put("buildModelStatus", it.name.lowercase().replace('_', '-')) }
                }
            }
        }
    }

    private fun JsonObject.string(name: String): String =
        (get(name) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: invalid("$name must be a string")

    private fun invalid(message: String): Nothing = throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, message)
}
