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
import org.refactorkit.go.GoCompilerDiagnostics
import org.refactorkit.go.GoFormatter
import org.refactorkit.go.GoLanguageAdapter
import org.refactorkit.go.GoManagedRefactoringService
import org.refactorkit.go.GoToolchain
import org.refactorkit.go.GoplsSemanticClient
import java.nio.file.Path

/**
 * Additive JSON-RPC handlers for Go capabilities, offline `go vet` diagnostics,
 * `gofmt` formatting preview, and managed `gopls` semantic rename
 * (preview -> refactor.apply -> patch.rollback).
 */
internal object DaemonGoHandler {
    private val IDENTIFIER_PATTERN = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
    private const val MAX_LSP_OPEN_FILES = 256

    fun goCapabilities(): JsonElement {
        val toolchain = GoToolchain.fromPathOrNull()
        val versions = toolchain?.probeVersions()
        val descriptor = GoLanguageAdapter.descriptor(
            hasGofmt = toolchain?.gofmtExecutable != null,
            hasGopls = toolchain?.goplsExecutable != null,
        )
        return buildJsonObject {
            put("available", toolchain != null)
            put("schema", LanguageCapabilityProtocol.render(listOf(descriptor)))
            put("operations", buildJsonArray {
                if (toolchain != null) add(JsonPrimitive("go.diagnostics"))
                if (toolchain?.gofmtExecutable != null) add(JsonPrimitive("go.format.preview"))
                if (toolchain?.goplsExecutable != null) add(JsonPrimitive("go.rename.preview"))
            })
            put("toolchains", buildJsonObject {
                put("go", versions?.go?.let(::JsonPrimitive) ?: JsonNull)
                put("gofmt", toolchain?.gofmtExecutable != null)
                put("gopls", versions?.gopls?.let(::JsonPrimitive) ?: JsonNull)
            })
        }
    }

    fun goDiagnostics(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement {
        val toolchain = GoToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Go toolchain (go) is not installed on PATH.",
                buildJsonObject { put("refusalCode", "go.toolchainUnavailable") },
            )
        val requestedFile = params?.stringOrNull("file")
        val allDiagnostics = GoCompilerDiagnostics.analyzeWorkspace(toolchain, snapshot.workspace.root)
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
            put("languageId", "go")
            put("provider", "go-vet")
            put("diagnostics", renderDiagnostics(filtered))
        }
    }

    fun goFormatPreview(snapshot: ProjectSnapshot, params: JsonObject?): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val fileParam = p.requiredString("file")
        val toolchain = GoToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Go toolchain (go/gofmt) is not installed on PATH.",
                buildJsonObject { put("refusalCode", "go.toolchainUnavailable") },
            )
        val source = findTrackedFile(snapshot, fileParam)
        val plan = GoFormatter.previewFormat(toolchain, snapshot, source)
        if (plan.status == PatchStatus.REFUSED) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                plan.summary,
                buildJsonObject { plan.refusalCode?.let { put("refusalCode", it) } },
            )
        }
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = "go",
            providerName = "refactorkit-go",
            diagnosticsGate = GoManagedRefactoringService.diagnosticsGate(toolchain),
        )
    }

    fun goRenamePreview(snapshot: ProjectSnapshot, params: JsonObject?): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val fileParam = p.requiredString("file")
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val newName = p.requiredIdentifier("newName")
        val toolchain = GoToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Go toolchain (go) is not installed on PATH.",
                buildJsonObject { put("refusalCode", "go.toolchainUnavailable") },
            )
        if (toolchain.goplsExecutable == null) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "gopls is not installed on PATH.",
                buildJsonObject { put("refusalCode", "go.goplsUnavailable") },
            )
        }
        val target = findTrackedFile(snapshot, fileParam)
        val root = snapshot.workspace.root
        val position = SourcePosition(line, character)
        val plan: PatchPlan = GoplsSemanticClient.start(toolchain, root).use { client ->
            val goFiles = snapshot.trackedFiles
                .filter { it.languageId == "go" }
                .take(MAX_LSP_OPEN_FILES)
            for (gf in goFiles) {
                client.openDocument(gf.path, gf.content)
            }
            if (goFiles.none { it.path == target.path }) {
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
            languageId = "go",
            providerName = "refactorkit-go",
            diagnosticsGate = GoManagedRefactoringService.diagnosticsGate(toolchain),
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
