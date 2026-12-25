package org.refactorkit.c

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Translates the shared RPC fields before opening any native toolchain inputs. */
object CToolchainRequestJson {
    fun discover(workspaceRoot: Path, params: JsonObject): ClangSemanticToolchain =
        available(ClangToolchainDiscoverer().discover(request(workspaceRoot, params)))

    fun discoverRead(workspaceRoot: Path, params: JsonObject, session: CReadToolchainSession): ClangSemanticToolchain =
        available(session.discover(request(workspaceRoot, params)))

    private fun request(workspaceRoot: Path, params: JsonObject): ClangToolchainRequest =
        ClangToolchainRequest(
            workspaceRoot = workspaceRoot,
            clangExecutable = executable(params, "clang"),
            clangdExecutable = executable(params, "clangd"),
            clangFormatExecutable = executable(params, "clangFormat"),
            readOnlySdks = CReadOnlySdkRequestJson.decode(params["readOnlySdks"]),
        )

    private fun available(discovery: ClangToolchainDiscovery): ClangSemanticToolchain =
        when (discovery) {
            is ClangToolchainDiscovery.Available -> discovery.toolchain
            is ClangToolchainDiscovery.Refused -> throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                discovery.diagnostics.joinToString("; ") { it.message },
            )
        }

    private fun executable(params: JsonObject, field: String): Path? {
        val value = params[field] ?: return null
        val path = (value as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
            ?: invalid(field)
        return try {
            Path.of(path)
        } catch (_: InvalidPathException) {
            invalid(field)
        }
    }

    private fun invalid(field: String): Nothing = throw JsonRpcException(
        JsonRpcErrorCodes.INVALID_PARAMS,
        "Expected a non-empty executable path in C toolchain field '$field'",
        buildJsonObject { put("refusalCode", "c.toolchainConfigurationInvalid"); put("field", field) },
    )
}
