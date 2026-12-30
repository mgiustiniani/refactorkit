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
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.typescript.TypeScriptAutoToolchain
import org.refactorkit.typescript.TypeScriptLanguageServiceClient
import org.refactorkit.typescript.TypeScriptManagedRefactoringService
import org.refactorkit.web.JsxCssReferenceScanner
import org.refactorkit.web.TextLineIndex
import org.refactorkit.web.WebFrameworkComponentAnalyzer
import org.refactorkit.web.WebManagedRefactoringService
import org.refactorkit.web.WebSymbolKind
import org.refactorkit.web.WebWorkspaceSemanticClient
import java.nio.file.Path

/**
 * In-process HTML5, CSS3, CSS Modules, and cross-file JSX/TSX web resource handler
 * (`html.capabilities`, `html.diagnostics`, `html.format.preview`, `html.rename.preview`,
 * `css.capabilities`, `css.diagnostics`, `css.format.preview`, `css.rename.preview`).
 */
internal object DaemonWebHandler {
    private const val MAX_WEB_FILES = 512

    fun htmlCapabilities(): JsonElement = renderCapabilities("html", setOf("html", "htm", "vue", "svelte"))

    fun cssCapabilities(): JsonElement = renderCapabilities("css", setOf("css", "scss"))

    fun htmlDiagnostics(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement =
        runDiagnostics("html", snapshot, params)

    fun cssDiagnostics(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement =
        runDiagnostics("css", snapshot, params)

    fun htmlFormatPreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome = runFormatPreview("html", snapshot, params)

    fun cssFormatPreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome = runFormatPreview("css", snapshot, params)

    fun htmlRenamePreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome = runRenamePreview("html", snapshot, params)

    fun cssRenamePreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome = runRenamePreview("css", snapshot, params)

    /**
     * When a user invokes Rename (`F2`) inside a `.tsx` or `.jsx` file specifically on a
     * static `className="..."`, `id="..."`, `htmlFor="..."`, or `styles.<member>` CSS-Module
     * token, resolves the cross-file web rename plan across `.css`/`.module.css`, `.html`,
     * and `.tsx`/`.jsx` under both web and TypeScript compiler gates. Returns `null` when
     * the cursor is on an ordinary TypeScript/JavaScript symbol.
     */
    fun tryCrossFileScriptWebRenamePreview(
        snapshot: ProjectSnapshot,
        source: SourceFile,
        position: SourcePosition,
        rawNewName: String,
    ): DaemonRustPythonHandler.PreviewOutcome? {
        if (!JsxCssReferenceScanner.isScriptPath(source.path)) return null
        val jsx = JsxCssReferenceScanner.scan(source.path, source.content)
        val onWebToken = jsx.classTokens.any { TextLineIndex.contains(it.range, position) } ||
            jsx.idDeclarations.any { TextLineIndex.contains(it.range, position) } ||
            jsx.idReferences.any { TextLineIndex.contains(it.range, position) } ||
            jsx.moduleAccesses.any { TextLineIndex.contains(it.memberRange, position) }

        val client = if (onWebToken || WebFrameworkComponentAnalyzer.isAngularComponentScript(source.path)) {
            buildClientForSnapshot(snapshot, source)
        } else {
            return null
        }

        val angularResolved = if (!onWebToken && client.hasAngularCompanionTemplate(source.path)) {
            client.resolveCursorTargetForRefactoring(source.path, position)
                ?.takeIf { (target, occs) ->
                    target.kind == WebSymbolKind.FRAMEWORK_BINDING &&
                        occs.any { WebFrameworkComponentAnalyzer.isAngularTemplatePath(it.file) }
                }
        } else {
            null
        }

        if (!onWebToken && angularResolved == null) return null

        val webPlan = WebManagedRefactoringService.previewRename(
            snapshot = snapshot,
            client = client,
            relativePath = source.path,
            position = position,
            rawNewName = rawNewName,
        )
        if (webPlan.status == PatchStatus.REFUSED) {
            refuse(webPlan.summary, webPlan.refusalCode ?: "web.renameRefused")
        }

        // When renaming an Angular component member from `.component.ts`, merge full TypeScript
        // compiler rename edits (if TypeScript is available) with Angular `.component.html` edits.
        val finalPlan = if (angularResolved != null) {
            val tsToolchain = TypeScriptAutoToolchain.discover(snapshot.workspace.root)
            val tsPlan = if (tsToolchain != null && JsxCssReferenceScanner.isValidJsIdentifier(rawNewName.trim())) {
                runCatching {
                    TypeScriptLanguageServiceClient.start(tsToolchain, snapshot.workspace.root).use { tsClient ->
                        DaemonTypeScriptManagedHandler.syncTrackedTypeScriptFiles(tsClient, snapshot, source)
                        tsClient.previewRename(snapshot, source.path, position, rawNewName.trim())
                    }
                }.getOrNull()?.takeIf { it.status == PatchStatus.PREVIEW }
            } else {
                null
            }
            if (tsPlan != null) {
                val htmlEdits = webPlan.workspaceEdit.edits.filter {
                    WebFrameworkComponentAnalyzer.isAngularTemplatePath(it.path)
                }
                val mergedEdits = tsPlan.workspaceEdit.edits + htmlEdits
                tsPlan.copy(
                    summary = "${tsPlan.summary} (+ Angular template)",
                    affectedFiles = mergedEdits.map { it.path }.toSet(),
                    workspaceEdit = WorkspaceEdit(mergedEdits),
                )
            } else {
                webPlan
            }
        } else {
            webPlan
        }

        return DaemonRustPythonHandler.PreviewOutcome(
            plan = finalPlan,
            languageId = "typescript",
            providerName = "refactorkit-web",
            diagnosticsGate = gateForAffectedFiles(snapshot.workspace.root, finalPlan.affectedFiles),
        )
    }

    internal fun buildClientForSnapshot(
        snapshot: ProjectSnapshot,
        ensureTarget: SourceFile? = null,
    ): WebWorkspaceSemanticClient {
        val client = WebWorkspaceSemanticClient(snapshot.workspace.root)
        val webFiles = snapshot.trackedFiles
            .filter { WebWorkspaceSemanticClient.isWebGraphPath(it.path) }
            .take(MAX_WEB_FILES)
        for (sf in webFiles) {
            client.syncDocument(sf.path, sf.content)
        }
        if (ensureTarget != null && webFiles.none { it.path == ensureTarget.path }) {
            client.syncDocument(ensureTarget.path, ensureTarget.content)
        }
        return client
    }

    internal fun gateForAffectedFiles(
        workspaceRoot: Path,
        affectedFiles: Set<Path>,
    ) = run {
        val touchesScripts = affectedFiles.any { TypeScriptAutoToolchain.isManagedSourcePath(it) }
        val tsGate = if (touchesScripts) {
            TypeScriptAutoToolchain.discover(workspaceRoot)?.let { tc ->
                TypeScriptManagedRefactoringService.diagnosticsGate(tc, workspaceRoot)
            }
        } else {
            null
        }
        WebManagedRefactoringService.diagnosticsGate(workspaceRoot, tsGate)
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
            put("provider", "refactorkit-web-${RefactorKitVersion.VERSION}")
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
        val plan = WebManagedRefactoringService.previewFormat(snapshot, source)
        if (plan.status == PatchStatus.REFUSED) {
            refuse(plan.summary, plan.refusalCode ?: "$languageId.formatRefused")
        }
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = languageId,
            providerName = "refactorkit-web",
            diagnosticsGate = WebManagedRefactoringService.diagnosticsGate(snapshot.workspace.root),
        )
    }

    private fun runRenamePreview(
        languageId: String,
        snapshot: ProjectSnapshot,
        params: JsonObject?,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val source = findTrackedFile(snapshot, p.requiredString("file"))
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val rawNewName = p.requiredWebIdentifier("newName")
        val client = buildClientForSnapshot(snapshot, source)
        val plan = WebManagedRefactoringService.previewRename(
            snapshot = snapshot,
            client = client,
            relativePath = source.path,
            position = SourcePosition(line, character),
            rawNewName = rawNewName,
        )
        if (plan.status == PatchStatus.REFUSED) {
            refuse(plan.summary, plan.refusalCode ?: "$languageId.renameRefused")
        }
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = languageId,
            providerName = "refactorkit-web",
            diagnosticsGate = gateForAffectedFiles(snapshot.workspace.root, plan.affectedFiles),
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
                    add(JsonPrimitive("language.extract.preview"))
                },
            )
            put(
                "toolchains",
                buildJsonObject {
                    put("engine", JsonPrimitive("refactorkit-web-ast (${RefactorKitVersion.VERSION})"))
                    put("cssModules", JsonPrimitive(true))
                    put("jsxCrossFile", JsonPrimitive(true))
                    put("vueSfc", JsonPrimitive(true))
                    put("svelteRunes", JsonPrimitive(true))
                    put("angularTemplates", JsonPrimitive(true))
                    put("tailwindCss", JsonPrimitive(true))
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
            backend = "refactorkit-web-ast",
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
                LanguageCapability("signatureHelp", CapabilityStability.STABLE, SemanticEvidenceKind.NATIVE_AST),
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
                LanguageCapability(
                    "extractVariable",
                    CapabilityStability.STABLE,
                    SemanticEvidenceKind.NATIVE_AST,
                    MutationAuthority.MANAGED_STABLE,
                ),
            ),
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

    private fun JsonObject.requiredWebIdentifier(key: String): String {
        val value = requiredString(key).trim()
        if (!WebManagedRefactoringService.isValidWebIdentifierInput(value)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid HTML/CSS selector or custom property name for $key: $value")
        }
        return value
    }
}
