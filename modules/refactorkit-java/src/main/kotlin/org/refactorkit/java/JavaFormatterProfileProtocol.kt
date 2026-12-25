package org.refactorkit.java

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException

/** JSON boundaries for selecting and approving the same Eclipse formatter profile. */
object JavaFormatterProfileProtocol {
    private val fields = listOf("path", "profileName", "xml")

    fun decode(value: JsonElement): JavaFormatterProfile {
        val profile = value as? JsonObject ?: invalid("formatterProfile must be an object")
        if (profile.keys != fields.toSet()) invalid("formatterProfile requires exactly path, profileName, and xml")
        fun stringField(name: String): String = (profile[name] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)
            ?.content ?: invalid("formatterProfile.$name must be a string")
        return try {
            JavaFormatterProfile.create(stringField("path"), stringField("profileName"), stringField("xml"))
        } catch (failure: IllegalArgumentException) {
            invalid(failure.message ?: "Invalid formatterProfile")
        }
    }

    fun metadata(profile: JavaFormatterProfile): Map<String, JsonPrimitive> = mapOf(
        "formatterProfilePath" to JsonPrimitive(profile.path),
        "formatterProfileName" to JsonPrimitive(profile.profileName),
        "formatterProfileSha256" to JsonPrimitive(profile.sha256),
    )

    fun approvalError(expected: String?, approved: String?): JsonRpcException? {
        if (expected == null || expected == approved) return null
        val refusal = if (approved == null) "java.formatterProfile.approvalMissing" else "java.formatterProfile.identityStale"
        return JsonRpcException(
            JsonRpcErrorCodes.PLAN_VALIDATION_FAILED,
            "Apply requires the exact Eclipse formatter profile identity from its preview",
            buildJsonObject { put("refusalCode", refusal) },
        )
    }

    fun schema(): JsonObject = buildJsonObject {
        put("type", "object")
        put("description", "Optional Eclipse profile for Java cleanupFile. Approve its returned digest at Apply.")
        put("properties", buildJsonObject {
            fields.forEach { name -> put(name, buildJsonObject { put("type", "string") }) }
        })
        put("required", buildJsonArray { fields.forEach { add(JsonPrimitive(it)) } })
        put("additionalProperties", false)
    }

    private fun invalid(message: String): Nothing = throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, message)
}
