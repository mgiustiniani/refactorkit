package org.refactorkit.lsp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.ProtocolPath
import org.refactorkit.java.JavaFormatterProfile
import org.refactorkit.java.JavaFormatterProfileProtocol
import org.refactorkit.java.JavaOrderedCleanupProtocol
import java.nio.file.Path

internal data class LspJavaOrderedCleanupRequest(
    val path: Path,
    val documentVersion: Int,
    val snapshotHash: String,
    val sdkHome: Path?,
    val formatterProfile: JavaFormatterProfile?,
) {
    companion object {
        const val COMMAND = "refactorkit.cleanupFile"
        private val fields = setOf("file", "expectedDocumentVersion", "expectedSnapshotHash", "sdkHome", "formatterProfile", "sourceAuthority")

        fun decode(arguments: JsonElement?): LspJavaOrderedCleanupRequest {
            val values = (arguments as? JsonArray)?.singleOrNull() as? JsonObject
                ?: invalid("cleanupFile requires one arguments object")
            if (!fields.containsAll(values.keys)) invalid("cleanupFile has unsupported arguments")
            fun string(name: String): String = (values[name] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)
                ?.content ?: invalid("cleanupFile requires a string $name")

            val path = try {
                ProtocolPath.parseRelative(string("file"))
            } catch (failure: IllegalArgumentException) {
                invalid(failure.message.orEmpty())
            }
            val version = (values["expectedDocumentVersion"] as? JsonPrimitive)
                ?.takeUnless(JsonPrimitive::isString)?.intOrNull
                ?: invalid("cleanupFile requires an integer expectedDocumentVersion")
            val sdkHome = values["sdkHome"]?.let {
                val home = try {
                    Path.of(string("sdkHome"))
                } catch (_: IllegalArgumentException) {
                    invalid("sdkHome must be an absolute path")
                }
                if (!home.isAbsolute) invalid("sdkHome must be an absolute path")
                home
            }
            values["sourceAuthority"]?.let(JavaOrderedCleanupProtocol::requireSavedAuthority)
            return LspJavaOrderedCleanupRequest(
                path, version, string("expectedSnapshotHash"), sdkHome,
                values["formatterProfile"]?.let(JavaFormatterProfileProtocol::decode),
            )
        }

        private fun invalid(message: String): Nothing = throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, message)
    }
}
