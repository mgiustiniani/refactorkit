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
import org.refactorkit.core.AdapterExecutionMode
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.LanguageAdapterDescriptor
import org.refactorkit.core.LanguageAdapterResourceLimits
import org.refactorkit.core.LanguageAdapterRuntime
import org.refactorkit.core.LanguageCapability
import org.refactorkit.core.LanguageCapabilityProtocol
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.typescript.TypeScriptAutoToolchain
import org.refactorkit.typescript.TypeScriptLanguageServiceClient
import org.refactorkit.typescript.TypeScriptManagedRefactoringService
import org.refactorkit.web.WebManagedRefactoringService
import java.nio.file.Path

/**
 * Zero-configuration managed TypeScript & JavaScript JSON-RPC handler
 * (`typescript.capabilities`, `typescript.diagnostics`, `typescript.rename.preview`,
 * `typescript.relocate.preview`), complementing the unified `language.*` handlers
 * while keeping legacy explicit-path `typescript.semantic.start` untouched.
 */
internal object DaemonTypeScriptManagedHandler {
    private val IDENTIFIER_PATTERN = Regex("""^[A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*$""")
    private const val MAX_OPEN_FILES = 256

    fun typescriptCapabilities(workspaceRoot: Path?): JsonElement {
        val toolchain = TypeScriptAutoToolchain.discover(workspaceRoot)
        val descriptor = managedDescriptor()
        return buildJsonObject {
            put("available", toolchain != null)
            put("schema", LanguageCapabilityProtocol.render(listOf(descriptor)))
            put(
                "operations",
                buildJsonArray {
                    if (toolchain != null) {
                        add(JsonPrimitive("typescript.diagnostics"))
                        add(JsonPrimitive("typescript.rename.preview"))
                        add(JsonPrimitive("typescript.relocate.preview"))
                        add(JsonPrimitive("language.organizeImports.preview"))
                        add(JsonPrimitive("language.extract.preview"))
                    }
                },
            )
            put(
                "toolchains",
                buildJsonObject {
                    put("node", toolchain?.nodeVersion?.let(::JsonPrimitive) ?: JsonNull)
                    put("typescript", toolchain?.typeScriptVersion?.let(::JsonPrimitive) ?: JsonNull)
                    put("tsc", toolchain?.tscEntrypoint?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                },
            )
        }
    }

    fun typescriptDiagnostics(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement {
        val toolchain = TypeScriptAutoToolchain.discover(snapshot.workspace.root)
            ?: refuse(
                "Node.js (>= 18) and TypeScript compiler package (`typescript/lib/typescript.js`) were not found.",
                "typescript.toolchainUnavailable",
            )
        val requestedFile = params?.stringOrNull("file")?.let { findTrackedFile(snapshot, it).path }
        val diags = TypeScriptManagedRefactoringService.analyzeSnapshot(
            toolchain = toolchain,
            originalWorkspaceRoot = snapshot.workspace.root,
            candidateSnapshot = snapshot,
            filterFile = requestedFile,
        )
        return buildJsonObject {
            put("available", true)
            put("languageId", "typescript")
            put("provider", "typescript-${toolchain.typeScriptVersion}")
            put("diagnostics", renderDiagnostics(diags))
        }
    }

    fun typescriptRenamePreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val target = findTrackedFile(snapshot, p.requiredString("file"))
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val rawNewName = p.requiredString("newName").trim()
        val position = SourcePosition(line, character)
        if (WebManagedRefactoringService.isValidWebIdentifierInput(rawNewName)) {
            val crossFileWebOutcome = DaemonWebHandler.tryCrossFileScriptWebRenamePreview(
                snapshot = snapshot,
                source = target,
                position = position,
                rawNewName = rawNewName,
            )
            if (crossFileWebOutcome != null) return crossFileWebOutcome
        }
        val newName = p.requiredIdentifier("newName")
        val toolchain = TypeScriptAutoToolchain.discover(snapshot.workspace.root)
            ?: refuse(
                "Node.js (>= 18) and TypeScript compiler package (`typescript/lib/typescript.js`) were not found.",
                "typescript.toolchainUnavailable",
            )
        val plan = TypeScriptLanguageServiceClient.start(toolchain, snapshot.workspace.root).use { client ->
            syncTrackedTypeScriptFiles(client, snapshot, target)
            client.previewRename(snapshot, target.path, SourcePosition(line, character), newName)
        }
        if (plan.status == PatchStatus.REFUSED) {
            refuse(plan.summary, plan.refusalCode ?: "typescript.renameRefused")
        }
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = "typescript",
            providerName = "refactorkit-typescript",
            diagnosticsGate = TypeScriptManagedRefactoringService.diagnosticsGate(toolchain, snapshot.workspace.root),
        )
    }

    fun typescriptRelocatePreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val source = findTrackedFile(snapshot, p.requiredString("file"))
        val targetRel = normalizeSafeRelativePath(p.requiredString("targetFile"))
        val toolchain = TypeScriptAutoToolchain.discover(snapshot.workspace.root)
            ?: refuse(
                "Node.js (>= 18) and TypeScript compiler package (`typescript/lib/typescript.js`) were not found.",
                "typescript.toolchainUnavailable",
            )
        val plan = TypeScriptLanguageServiceClient.start(toolchain, snapshot.workspace.root).use { client ->
            syncTrackedTypeScriptFiles(client, snapshot, source)
            client.previewRelocateFile(snapshot, source.path, targetRel)
        }
        if (plan.status == PatchStatus.REFUSED) {
            refuse(plan.summary, plan.refusalCode ?: "typescript.relocateRefused")
        }
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = "typescript",
            providerName = "refactorkit-typescript",
            diagnosticsGate = TypeScriptManagedRefactoringService.diagnosticsGate(toolchain, snapshot.workspace.root),
        )
    }

    internal fun syncTrackedTypeScriptFiles(
        client: TypeScriptLanguageServiceClient,
        snapshot: ProjectSnapshot,
        ensureTarget: SourceFile? = null,
    ) {
        val files = snapshot.trackedFiles
            .filter { TypeScriptAutoToolchain.isManagedSourcePath(it.path) }
            .take(MAX_OPEN_FILES)
        for (sf in files) {
            client.syncDocument(sf.path, sf.content)
        }
        if (ensureTarget != null && files.none { it.path == ensureTarget.path }) {
            client.syncDocument(ensureTarget.path, ensureTarget.content)
        }
    }

    private fun managedDescriptor(): LanguageAdapterDescriptor {
        val runtime = LanguageAdapterRuntime(
            executionMode = AdapterExecutionMode.EXTERNAL_PROCESS,
            supportsTimeout = true,
            supportsCancellation = false,
            usesWorkspaceOverlay = true,
            recordsProcessProvenance = false,
            limits = LanguageAdapterResourceLimits(
                requestTimeoutMillis = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
                maxInputBytes = 4L * 1024 * 1024,
                maxOutputBytes = 4L * 1024 * 1024,
                maxProcesses = 2,
            ),
        )
        return LanguageAdapterDescriptor(
            languageId = "typescript",
            extensions = TypeScriptAutoToolchain.MANAGED_EXTENSIONS,
            backend = "typescript-language-service",
            runtime = runtime,
            capabilities = listOf(
                LanguageCapability("diagnostics", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER),
                LanguageCapability("definition", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER),
                LanguageCapability("typeDefinition", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER),
                LanguageCapability("implementations", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER),
                LanguageCapability("references", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER),
                LanguageCapability("callHierarchy", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER),
                LanguageCapability("documentSymbols", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER),
                LanguageCapability("workspaceSymbols", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER),
                LanguageCapability("hover", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER),
                LanguageCapability("completion", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER),
                LanguageCapability("signatureHelp", CapabilityStability.STABLE, SemanticEvidenceKind.COMPILER),
                LanguageCapability(
                    "organizeImports",
                    CapabilityStability.STABLE,
                    SemanticEvidenceKind.COMPILER,
                    MutationAuthority.MANAGED_STABLE,
                ),
                LanguageCapability(
                    "renameSymbol",
                    CapabilityStability.STABLE,
                    SemanticEvidenceKind.COMPILER,
                    MutationAuthority.MANAGED_STABLE,
                ),
                LanguageCapability(
                    "extractVariable",
                    CapabilityStability.STABLE,
                    SemanticEvidenceKind.COMPILER,
                    MutationAuthority.MANAGED_STABLE,
                ),
                LanguageCapability(
                    "extractFunction",
                    CapabilityStability.STABLE,
                    SemanticEvidenceKind.COMPILER,
                    MutationAuthority.MANAGED_STABLE,
                ),
                LanguageCapability(
                    "sourceFileRelocation",
                    CapabilityStability.STABLE,
                    SemanticEvidenceKind.COMPILER,
                    MutationAuthority.MANAGED_STABLE,
                ),
            ),
        )
    }

    private fun normalizeSafeRelativePath(rawPath: String): Path {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.contains("\\") || trimmed.contains("\u0000")) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid workspace-relative path: $rawPath")
        }
        val normalized = Path.of(trimmed).normalize()
        if (normalized.isAbsolute || normalized.startsWith("..")) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "File path escapes workspace: $rawPath")
        }
        return normalized
    }

    private fun findTrackedFile(snapshot: ProjectSnapshot, rawPath: String): SourceFile {
        val normalized = normalizeSafeRelativePath(rawPath)
        val serialized = ProtocolPath.serialize(normalized)
        return snapshot.trackedFiles.firstOrNull { ProtocolPath.serialize(it.path) == serialized }
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                "File not found in saved workspace snapshot: $serialized",
            )
    }

    private fun renderDiagnostics(diagnostics: List<Diagnostic>): JsonArray = buildJsonArray {
        for (diag in diagnostics) {
            add(
                buildJsonObject {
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
                },
            )
        }
    }

    private fun refuse(message: String, refusalCode: String): Nothing =
        throw JsonRpcException(
            JsonRpcErrorCodes.PLAN_REFUSED,
            message,
            buildJsonObject { put("refusalCode", refusalCode) },
        )

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

    private fun JsonObject.requiredString(key: String): String =
        stringOrNull(key) ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing required parameter: $key")

    private fun JsonObject.requiredNonNegativeInt(key: String): Int {
        val value = (this[key] as? JsonPrimitive)?.intOrNull
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing or invalid integer parameter: $key")
        if (value < 0) throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Parameter $key must be >= 0")
        return value
    }

    private fun JsonObject.requiredIdentifier(key: String): String {
        val value = requiredString(key).trim()
        if (value.length > 128 || !IDENTIFIER_PATTERN.matches(value)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid TypeScript/JavaScript identifier for $key: $value")
        }
        return value
    }
}
