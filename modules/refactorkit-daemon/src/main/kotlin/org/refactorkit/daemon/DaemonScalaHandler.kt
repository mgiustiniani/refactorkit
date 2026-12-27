package org.refactorkit.daemon

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.LanguageCapabilityProtocol
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.scala.ScalaCompilerDiagnostics
import org.refactorkit.scala.ScalaLanguageAdapter
import org.refactorkit.scala.ScalaManagedRefactoringService
import org.refactorkit.scala.ScalaMetalsSemanticClient
import org.refactorkit.scala.ScalaToolchain
import java.nio.file.Path

/**
 * Additive JSON-RPC handlers for Scala capabilities, compiler-backed `scalac`
 * diagnostics, and managed Metals semantic rename
 * (preview -> refactor.apply -> patch.rollback).
 */
internal object DaemonScalaHandler {
    private val IDENTIFIER_PATTERN = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
    private const val MAX_LSP_OPEN_FILES = 256

    fun scalaCapabilities(): JsonElement {
        val toolchain = ScalaToolchain.fromPathOrNull()
        val versions = toolchain?.probeVersions()
        val descriptor = ScalaLanguageAdapter.descriptor(hasMetals = toolchain?.metalsExecutable != null)
        return buildJsonObject {
            put("available", toolchain != null)
            put("schema", LanguageCapabilityProtocol.render(listOf(descriptor)))
            put("operations", buildJsonArray {
                if (toolchain != null) add(JsonPrimitive("scala.diagnostics"))
                if (toolchain?.metalsExecutable != null) add(JsonPrimitive("scala.rename.preview"))
            })
            put("toolchains", buildJsonObject {
                put("scalac", versions?.scalac?.let(::JsonPrimitive) ?: JsonNull)
                put("scala", versions?.scala?.let(::JsonPrimitive) ?: JsonNull)
                put("sbt", versions?.sbt?.let(::JsonPrimitive) ?: JsonNull)
                put("metals", versions?.metals?.let(::JsonPrimitive) ?: JsonNull)
            })
        }
    }

    fun scalaDiagnostics(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement {
        val toolchain = ScalaToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Scala compiler (scalac) is not installed on PATH or Coursier bin.",
                buildJsonObject { put("refusalCode", "scala.toolchainUnavailable") },
            )
        val requestedFile = params?.stringOrNull("file")
        val scalaFiles = snapshot.trackedFiles
            .filter { it.languageId == "scala" || it.path.toString().endsWith(".scala") }
            .map { it.path }
        val allDiagnostics = ScalaCompilerDiagnostics.analyzeFiles(toolchain, snapshot.workspace.root, scalaFiles)
        val filtered = if (requestedFile != null) {
            val normalized = ProtocolPath.serialize(findTrackedFile(snapshot, requestedFile).path)
            allDiagnostics.filter { diag ->
                diag.location == null || ProtocolPath.serialize(diag.location!!.path) == normalized
            }
        } else {
            allDiagnostics
        }
        return buildJsonObject {
            put("available", true)
            put("languageId", "scala")
            put("provider", "scalac")
            put("diagnostics", renderDiagnostics(filtered))
        }
    }

    fun scalaRenamePreview(snapshot: ProjectSnapshot, params: JsonObject?): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val fileParam = p.requiredString("file")
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val newName = p.requiredIdentifier("newName")
        val toolchain = ScalaToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Scala toolchain (scalac) is not installed.",
                buildJsonObject { put("refusalCode", "scala.toolchainUnavailable") },
            )
        if (toolchain.metalsExecutable == null) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Metals language server is not installed.",
                buildJsonObject { put("refusalCode", "scala.metalsUnavailable") },
            )
        }
        val target = findTrackedFile(snapshot, fileParam)
        val root = snapshot.workspace.root
        val position = SourcePosition(line, character)
        val plan: PatchPlan = ScalaMetalsSemanticClient.start(toolchain, root).use { client ->
            val scalaFiles = snapshot.trackedFiles
                .filter { it.languageId == "scala" }
                .take(MAX_LSP_OPEN_FILES)
            for (sf in scalaFiles) {
                client.openDocument(sf.path, sf.content)
            }
            if (scalaFiles.none { it.path == target.path }) {
                client.openDocument(target.path, target.content)
            }
            client.previewRename(snapshot, target.path, position, newName)
        }
        if (plan.status == PatchStatus.REFUSED) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                plan.summary,
                buildJsonObject { plan.refusalCode?.let { put("refusalCode", it) } },
            )
        }
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = "scala",
            providerName = "refactorkit-scala",
            diagnosticsGate = ScalaManagedRefactoringService.diagnosticsGate(toolchain),
        )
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
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                "File not found in saved workspace snapshot: $serialized",
            )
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
                    put("file", JsonNull)
                    put("line", JsonNull)
                    put("character", JsonNull)
                    put("endLine", JsonNull)
                    put("endCharacter", JsonNull)
                }
            })
        }
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

    private fun JsonObject.requiredString(key: String): String =
        stringOrNull(key) ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing required parameter: $key")

    private fun JsonObject.requiredNonNegativeInt(key: String): Int {
        val value = (this[key] as? JsonPrimitive)?.intOrNull
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing or invalid integer parameter: $key")
        if (value < 0) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Parameter $key must be >= 0")
        }
        return value
    }

    private fun JsonObject.requiredIdentifier(key: String): String {
        val value = requiredString(key).trim()
        if (!IDENTIFIER_PATTERN.matches(value)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid identifier for $key: $value")
        }
        return value
    }
}
