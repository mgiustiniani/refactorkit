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
import org.refactorkit.core.RefactorKitVersion
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.enterprise.EnterpriseManagedRefactoringService
import org.refactorkit.enterprise.EnterpriseWorkspaceClient
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * In-process Enterprise JVM (Spring Boot, Jakarta EE, Micronaut, Quarkus) and
 * structured configuration (`.yml`/`.yaml`, `.properties`) daemon handler.
 */
internal object DaemonEnterpriseHandler {
    private const val MAX_ENTERPRISE_FILES = 1024
    private const val MAX_OVERLAY_FILES = 16
    private const val MAX_OVERLAY_FILE_BYTES = 2 * 1024 * 1024
    private const val MAX_TOTAL_OVERLAY_BYTES = 4 * 1024 * 1024

    fun yamlCapabilities(): JsonElement = renderCapabilities("yaml", setOf("yml", "yaml"))

    fun propertiesCapabilities(): JsonElement = renderCapabilities("properties", setOf("properties"))

    fun yamlDiagnostics(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement =
        runDiagnostics("yaml", snapshot, params)

    fun propertiesDiagnostics(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement =
        runDiagnostics("properties", snapshot, params)

    fun yamlFormatPreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome = runFormatPreview("yaml", snapshot, params)

    fun propertiesFormatPreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome = runFormatPreview("properties", snapshot, params)

    fun yamlRenamePreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome = runCursorRenamePreview("yaml", snapshot, params)

    fun propertiesRenamePreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome = runCursorRenamePreview("properties", snapshot, params)

    fun enterpriseInspect(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): JsonElement {
        val overlays = parseOverlays(snapshot, params)
        val client = buildClientForSnapshot(snapshot, overlays = overlays)
        val model = client.inspectModel()

        return buildJsonObject {
            put("available", true)
            put("provider", "refactorkit-enterprise-${RefactorKitVersion.VERSION}")
            put("frameworks", buildJsonArray { model.frameworks.forEach { add(JsonPrimitive(it)) } })
            put("serverPort", model.serverPort)
            put("contextPath", model.contextPath)
            put(
                "beans",
                buildJsonArray {
                    for (rb in model.beans) {
                        val b = rb.declaration
                        add(
                            buildJsonObject {
                                put("id", b.id)
                                put("beanName", b.beanName)
                                put("declaredType", b.declaredTypeSimple)
                                put("packageName", b.packageName)
                                put("supertypes", buildJsonArray { b.supertypesSimple.forEach { add(JsonPrimitive(it)) } })
                                put("stereotype", b.stereotype)
                                put("qualifiers", buildJsonArray { b.qualifiers.forEach { add(JsonPrimitive(it)) } })
                                put("profiles", buildJsonArray { b.profiles.forEach { add(JsonPrimitive(it)) } })
                                put("isPrimary", b.isPrimary)
                                put("ownerClass", b.ownerClass)
                                put("factoryMethod", b.factoryMethod?.let(::JsonPrimitive) ?: JsonNull)
                                put("dependencies", buildJsonArray { rb.dependencies.forEach { add(JsonPrimitive(it)) } })
                                put("consumers", buildJsonArray { rb.consumers.forEach { add(JsonPrimitive(it)) } })
                                put("file", ProtocolPath.serialize(b.file))
                                put("line", b.selectionRange.start.line)
                                put("character", b.selectionRange.start.character)
                            },
                        )
                    }
                },
            )
            put(
                "injections",
                buildJsonArray {
                    for (ri in model.injections) {
                        val p = ri.point
                        add(
                            buildJsonObject {
                                put("ownerClass", p.ownerClass)
                                put("memberName", p.memberName)
                                put("targetType", p.targetTypeSimple)
                                put("qualifier", p.qualifier?.let(::JsonPrimitive) ?: JsonNull)
                                put("optional", p.optional)
                                put("isConstructorInjection", p.isConstructorInjection)
                                put("candidateBeanNames", buildJsonArray { ri.candidateBeanNames.forEach { add(JsonPrimitive(it)) } })
                                put("status", ri.status)
                                put("file", ProtocolPath.serialize(p.file))
                                put("line", p.range.start.line)
                                put("character", p.range.start.character)
                            },
                        )
                    }
                },
            )
            put(
                "endpoints",
                buildJsonArray {
                    for (ep in model.endpoints) {
                        add(
                            buildJsonObject {
                                put("httpMethod", ep.httpMethod)
                                put("fullPath", ep.fullPath)
                                put("consumes", buildJsonArray { ep.consumes.forEach { add(JsonPrimitive(it)) } })
                                put("produces", buildJsonArray { ep.produces.forEach { add(JsonPrimitive(it)) } })
                                put(
                                    "parameters",
                                    buildJsonArray {
                                        for (param in ep.parameters) {
                                            add(
                                                buildJsonObject {
                                                    put("name", param.name)
                                                    put("kind", param.kind)
                                                    put("declaredType", param.declaredType)
                                                    put("required", param.required)
                                                },
                                            )
                                        }
                                    },
                                )
                                put("hasRequestBody", ep.hasRequestBody)
                                put("controllerClass", ep.controllerClass)
                                put("handlerMethod", ep.handlerMethod)
                                put("framework", ep.framework)
                                put("file", ProtocolPath.serialize(ep.file))
                                put("line", ep.selectionRange.start.line)
                                put("character", ep.selectionRange.start.character)
                            },
                        )
                    }
                },
            )
            put(
                "configProperties",
                buildJsonArray {
                    for (cp in model.configProperties) {
                        add(
                            buildJsonObject {
                                put("canonicalKey", cp.canonicalKey)
                                put("displayKey", cp.displayKey)
                                put("declaredType", cp.declaredType?.let(::JsonPrimitive) ?: JsonNull)
                                put("ownerClass", cp.ownerClass?.let(::JsonPrimitive) ?: JsonNull)
                                val jLoc = cp.javaFieldLocation
                                put("javaFile", jLoc?.path?.let { JsonPrimitive(ProtocolPath.serialize(it)) } ?: JsonNull)
                                put("javaLine", jLoc?.range?.start?.line?.let(::JsonPrimitive) ?: JsonNull)
                                put("javaCharacter", jLoc?.range?.start?.character?.let(::JsonPrimitive) ?: JsonNull)
                                put("valueAnnotationCount", cp.valueAnnotationCount)
                                put("typeMismatchWarning", cp.typeMismatchWarning?.let(::JsonPrimitive) ?: JsonNull)
                                put(
                                    "profileValues",
                                    buildJsonArray {
                                        for (pv in cp.profileValues) {
                                            add(
                                                buildJsonObject {
                                                    put("profile", pv.profile)
                                                    put("value", pv.value)
                                                    put("file", ProtocolPath.serialize(pv.file))
                                                    put("line", pv.range.start.line)
                                                    put("character", pv.range.start.character)
                                                },
                                            )
                                        }
                                    },
                                )
                            },
                        )
                    }
                },
            )
            put("inspections", renderDiagnostics(model.inspections))
        }
    }

    fun enterpriseRenameConfigPreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val oldKey = p.requiredConfigKey("key")
        val newKey = p.requiredConfigKey("newKey")
        val client = buildClientForSnapshot(snapshot)
        val plan = EnterpriseManagedRefactoringService.previewRenameConfigProperty(
            snapshot = snapshot,
            client = client,
            relativePath = null,
            position = null,
            explicitOldKey = oldKey,
            rawNewName = newKey,
        )
        if (plan.status == PatchStatus.REFUSED) {
            refuse(plan.summary, plan.refusalCode ?: "enterprise.renameRefused")
        }
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = "properties",
            providerName = "refactorkit-enterprise",
            diagnosticsGate = EnterpriseManagedRefactoringService.diagnosticsGate(snapshot.workspace.root),
        )
    }

    internal fun buildClientForSnapshot(
        snapshot: ProjectSnapshot,
        ensureTarget: SourceFile? = null,
        overlays: Map<Path, String> = emptyMap(),
    ): EnterpriseWorkspaceClient {
        val client = EnterpriseWorkspaceClient(snapshot.workspace.root)
        val files = snapshot.trackedFiles
            .filter { EnterpriseWorkspaceClient.isEnterpriseGraphPath(it.path) }
            .take(MAX_ENTERPRISE_FILES)
        val synced = HashSet<Path>()
        for (sf in files) {
            val norm = sf.path.normalize()
            client.syncDocument(norm, overlays[norm] ?: sf.content)
            synced.add(norm)
        }
        for ((oPath, oContent) in overlays) {
            val norm = oPath.normalize()
            if (norm !in synced && EnterpriseWorkspaceClient.isEnterpriseGraphPath(norm)) {
                client.syncDocument(norm, oContent)
                synced.add(norm)
            }
        }
        if (ensureTarget != null && ensureTarget.path.normalize() !in synced) {
            client.syncDocument(ensureTarget.path, ensureTarget.content)
        }
        return client
    }

    private fun runDiagnostics(
        languageId: String,
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): JsonElement {
        val requestedFile = params?.stringOrNull("file")?.let { findTrackedFile(snapshot, it) }
        val client = buildClientForSnapshot(snapshot, requestedFile)
        val diags = client.diagnostics(
            relativePath = requestedFile?.path,
            languageFilter = if (requestedFile == null) languageId else null,
        )
        return buildJsonObject {
            put("available", true)
            put("languageId", languageId)
            put("provider", "refactorkit-enterprise-${RefactorKitVersion.VERSION}")
            put("diagnostics", renderDiagnostics(diags))
        }
    }

    private fun runFormatPreview(
        languageId: String,
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val source = findTrackedFile(snapshot, p.requiredString("file"))
        val plan = EnterpriseManagedRefactoringService.previewFormat(snapshot, source)
        if (plan.status == PatchStatus.REFUSED) {
            refuse(plan.summary, plan.refusalCode ?: "$languageId.formatRefused")
        }
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = languageId,
            providerName = "refactorkit-enterprise",
            diagnosticsGate = EnterpriseManagedRefactoringService.diagnosticsGate(snapshot.workspace.root),
        )
    }

    private fun runCursorRenamePreview(
        languageId: String,
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val source = findTrackedFile(snapshot, p.requiredString("file"))
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val rawNewName = p.requiredConfigKey("newName")
        val client = buildClientForSnapshot(snapshot, source)
        val plan = EnterpriseManagedRefactoringService.previewRenameConfigProperty(
            snapshot = snapshot,
            client = client,
            relativePath = source.path,
            position = SourcePosition(line, character),
            explicitOldKey = null,
            rawNewName = rawNewName,
        )
        if (plan.status == PatchStatus.REFUSED) {
            refuse(plan.summary, plan.refusalCode ?: "$languageId.renameRefused")
        }
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = languageId,
            providerName = "refactorkit-enterprise",
            diagnosticsGate = EnterpriseManagedRefactoringService.diagnosticsGate(snapshot.workspace.root),
        )
    }

    private fun renderCapabilities(languageId: String, extensions: Set<String>): JsonElement {
        val descriptor = descriptorFor(languageId, extensions)
        return buildJsonObject {
            put("available", true)
            put("schema", LanguageCapabilityProtocol.render(listOf(descriptor)))
            put(
                "operations",
                buildJsonArray {
                    add(JsonPrimitive("$languageId.diagnostics"))
                    add(JsonPrimitive("$languageId.format.preview"))
                    add(JsonPrimitive("$languageId.rename.preview"))
                    add(JsonPrimitive("language.organizeImports.preview"))
                    add(JsonPrimitive("enterprise.inspect"))
                    add(JsonPrimitive("enterprise.config.rename.preview"))
                },
            )
            put(
                "toolchains",
                buildJsonObject {
                    put("engine", JsonPrimitive("refactorkit-enterprise-ast (${RefactorKitVersion.VERSION})"))
                    put("springBoot", JsonPrimitive(true))
                    put("jakartaEe", JsonPrimitive(true))
                },
            )
        }
    }

    private fun descriptorFor(languageId: String, extensions: Set<String>): LanguageAdapterDescriptor {
        val runtime = LanguageAdapterRuntime(
            executionMode = AdapterExecutionMode.IN_PROCESS,
            supportsTimeout = true,
            supportsCancellation = true,
            usesWorkspaceOverlay = false,
            recordsProcessProvenance = false,
            limits = LanguageAdapterResourceLimits(
                requestTimeoutMillis = 15_000L,
                maxInputBytes = 4L * 1024 * 1024,
                maxOutputBytes = 4L * 1024 * 1024,
                maxProcesses = null,
            ),
        )
        return LanguageAdapterDescriptor(
            languageId = languageId,
            extensions = extensions,
            backend = "refactorkit-enterprise-ast",
            runtime = runtime,
            capabilities = listOf(
                LanguageCapability("diagnostics", CapabilityStability.STABLE, SemanticEvidenceKind.NATIVE_AST),
                LanguageCapability("definition", CapabilityStability.STABLE, SemanticEvidenceKind.NATIVE_AST),
                LanguageCapability("typeDefinition", CapabilityStability.STABLE, SemanticEvidenceKind.NATIVE_AST),
                LanguageCapability("implementations", CapabilityStability.STABLE, SemanticEvidenceKind.NATIVE_AST),
                LanguageCapability("references", CapabilityStability.STABLE, SemanticEvidenceKind.NATIVE_AST),
                LanguageCapability("callHierarchy", CapabilityStability.STABLE, SemanticEvidenceKind.NATIVE_AST),
                LanguageCapability("documentSymbols", CapabilityStability.STABLE, SemanticEvidenceKind.NATIVE_AST),
                LanguageCapability("workspaceSymbols", CapabilityStability.STABLE, SemanticEvidenceKind.NATIVE_AST),
                LanguageCapability("hover", CapabilityStability.STABLE, SemanticEvidenceKind.NATIVE_AST),
                LanguageCapability("completion", CapabilityStability.STABLE, SemanticEvidenceKind.NATIVE_AST),
                LanguageCapability(
                    "formatFile",
                    CapabilityStability.STABLE,
                    SemanticEvidenceKind.NATIVE_AST,
                    MutationAuthority.MANAGED_STABLE,
                ),
                LanguageCapability(
                    "organizeImports",
                    CapabilityStability.STABLE,
                    SemanticEvidenceKind.NATIVE_AST,
                    MutationAuthority.MANAGED_STABLE,
                ),
                LanguageCapability(
                    "renameSymbol",
                    CapabilityStability.STABLE,
                    SemanticEvidenceKind.NATIVE_AST,
                    MutationAuthority.MANAGED_STABLE,
                ),
            ),
        )
    }

    private fun parseOverlays(snapshot: ProjectSnapshot, params: JsonObject?): Map<Path, String> {
        val array = params?.get("unsavedOverlays") as? JsonArray ?: return emptyMap()
        val result = LinkedHashMap<Path, String>()
        var totalBytes = 0
        for (elem in array) {
            if (result.size >= MAX_OVERLAY_FILES) {
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Too many unsavedOverlays (max $MAX_OVERLAY_FILES)")
            }
            val obj = elem as? JsonObject
                ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid unsavedOverlays entry")
            val rawFile = obj.requiredString("file")
            val content = (obj["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing string content in unsavedOverlays")
            val bytes = content.toByteArray(StandardCharsets.UTF_8).size
            if (bytes > MAX_OVERLAY_FILE_BYTES || totalBytes + bytes > MAX_TOTAL_OVERLAY_BYTES) {
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unsaved overlay exceeds memory budget")
            }
            val norm = normalizeSafeRelativePath(snapshot, rawFile)
            totalBytes += bytes
            result[norm] = content
        }
        return result
    }

    private fun normalizeSafeRelativePath(snapshot: ProjectSnapshot, rawPath: String): Path {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.contains("\\") || trimmed.contains("\u0000")) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid workspace-relative file path: $rawPath")
        }
        val normalized = Path.of(trimmed).normalize()
        if (normalized.isAbsolute || normalized.startsWith("..")) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "File path escapes workspace: $rawPath")
        }
        val root = snapshot.workspace.root.toAbsolutePath().normalize()
        val resolved = root.resolve(normalized).normalize()
        if (!resolved.startsWith(root)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "File path escapes workspace: $rawPath")
        }
        var probe: Path? = resolved
        while (probe != null && probe != root && probe.startsWith(root)) {
            if (Files.isSymbolicLink(probe)) {
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Refusing symbolic link path: $rawPath")
            }
            probe = probe.parent
        }
        return normalized
    }

    private fun findTrackedFile(snapshot: ProjectSnapshot, rawPath: String): SourceFile {
        val normalized = normalizeSafeRelativePath(snapshot, rawPath)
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

    private fun JsonObject.requiredConfigKey(key: String): String {
        val value = requiredString(key).trim()
        if (!EnterpriseManagedRefactoringService.isValidConfigKeyInput(value)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid configuration property key for $key: $value")
        }
        return value
    }
}
