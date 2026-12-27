package org.refactorkit.daemon

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.LanguageCapabilityProtocol
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceFile
import org.refactorkit.groovy.GroovyCompilerDiagnostics
import org.refactorkit.groovy.GroovyLanguageAdapter
import org.refactorkit.groovy.GroovyToolchain
import java.nio.file.Path

internal object DaemonGroovyHandler {
    fun groovyCapabilities(): JsonElement {
        val toolchain = GroovyToolchain.fromPathOrNull()
        val versions = toolchain?.probeVersions()
        val descriptor = GroovyLanguageAdapter.descriptor()
        return buildJsonObject {
            put("available", toolchain != null)
            put("schema", LanguageCapabilityProtocol.render(listOf(descriptor)))
            put("operations", buildJsonArray {
                if (toolchain != null) add(JsonPrimitive("groovy.diagnostics"))
            })
            put("toolchains", buildJsonObject {
                put("groovyc", versions?.groovyc?.let(::JsonPrimitive) ?: JsonNull)
                put("groovy", versions?.groovy?.let(::JsonPrimitive) ?: JsonNull)
            })
        }
    }

    fun groovyDiagnostics(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement {
        val toolchain = GroovyToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Groovy toolchain (groovyc) is not installed on PATH.",
                buildJsonObject { put("refusalCode", "groovy.toolchainUnavailable") },
            )
        val requestedFile = params?.stringOrNull("file")
        val targetFiles = if (requestedFile != null) {
            val tracked = findTrackedFile(snapshot, requestedFile)
            val allGroovy = snapshot.trackedFiles
                .filter { it.path.toString().endsWith(".groovy") }
                .map { it.path }
            if (tracked.path in allGroovy) allGroovy else listOf(tracked.path)
        } else {
            snapshot.trackedFiles
                .filter { it.path.toString().endsWith(".groovy") }
                .map { it.path }
        }
        val all = GroovyCompilerDiagnostics.analyzeFiles(toolchain, snapshot.workspace.root, targetFiles)
        val filtered = if (requestedFile != null) {
            val normalized = ProtocolPath.serialize(findTrackedFile(snapshot, requestedFile).path)
            all.filter { it.location == null || ProtocolPath.serialize(it.location!!.path) == normalized }
        } else {
            all
        }
        return buildJsonObject {
            put("available", true)
            put("languageId", "groovy")
            put("provider", "groovyc")
            put("diagnostics", renderDiagnostics(filtered))
        }
    }

    private fun findTrackedFile(snapshot: ProjectSnapshot, rawPath: String): SourceFile {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.contains("\\") || trimmed.contains("\u0000")) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid workspace-relative file path: $rawPath")
        }
        val normalized = Path.of(trimmed).normalize()
        if (normalized.isAbsolute || normalized.startsWith("..")) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "File path escapes workspace: $rawPath")
        }
        val serialized = ProtocolPath.serialize(normalized)
        return snapshot.trackedFiles.firstOrNull { ProtocolPath.serialize(it.path) == serialized }
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "File not found in saved workspace snapshot: $serialized")
    }

    private fun renderDiagnostics(diagnostics: List<Diagnostic>): JsonArray = buildJsonArray {
        for (diag in diagnostics) {
            add(buildJsonObject {
                put("message", diag.message)
                put("severity", diag.severity.name)
                put("code", diag.code?.let(::JsonPrimitive) ?: JsonNull)
                val loc = diag.location
                if (loc != null) {
                    put("file", ProtocolPath.serialize(loc.path))
                    put("line", loc.range.start.line)
                    put("character", loc.range.start.character)
                    put("endLine", loc.range.end.line)
                    put("endCharacter", loc.range.end.character)
                } else {
                    put("file", JsonNull); put("line", JsonNull); put("character", JsonNull)
                    put("endLine", JsonNull); put("endCharacter", JsonNull)
                }
            })
        }
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
}
