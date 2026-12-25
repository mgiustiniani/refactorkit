package org.refactorkit.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.CodeSelection
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.OwnedSourceCaptureException
import org.refactorkit.core.OwnedSourceInventoryReader
import org.refactorkit.core.LanguageCapabilityProtocol
import org.refactorkit.core.ManagedRollbackExecutor
import org.refactorkit.core.ManagedRollbackOutcome
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.PendingPlanStore
import org.refactorkit.core.PlanId
import org.refactorkit.core.ProjectDependencyCycleProtocol
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolLimits
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.RefactorKitVersion
import org.refactorkit.core.RefactoringApplyIdentity
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.RollbackLookupVisibility
import org.refactorkit.core.RollbackMode
import org.refactorkit.core.RollbackPreflightDecision
import org.refactorkit.core.RollbackPreflightGuard
import org.refactorkit.core.TransactionLog
import org.refactorkit.core.WorkspaceRefreshCoordinator
import org.refactorkit.core.WorkspaceSnapshotComposer
import org.refactorkit.c.CMakeManifestCapture
import org.refactorkit.c.CCompilationSnapshotCapture
import org.refactorkit.c.CFormattingStyleSnapshot
import org.refactorkit.c.CManagedPreview
import org.refactorkit.c.CRefactoringFacade
import org.refactorkit.c.CSavedCompilerQuerySession
import org.refactorkit.c.CToolchainRequestJson
import org.refactorkit.c.ClangSemanticToolchain
import org.refactorkit.c.CReadOnlySdkRequestJson
import org.refactorkit.java.JavaSafeDeleteManagedApplyPolicy
import org.refactorkit.java.JavaExtractMethodPreview
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.java.JavaFormatFilePlanner
import org.refactorkit.java.JavaFormatterProfileProtocol
import org.refactorkit.java.JavaOrderedCleanupProtocol
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaDiagnosticsPlatformSelection
import org.refactorkit.webimporter.ExternalJavaClassImporter
import org.refactorkit.webimporter.ImportRequest
import org.refactorkit.webimporter.LicensePolicy
import org.refactorkit.webimporter.SourceKind
import org.refactorkit.java.JavaMoveAcrossMavenModulesPlanner
import org.refactorkit.java.JavaMoveClassLexicalFallbackReviewEnvelope
import org.refactorkit.java.JavaMoveClassLexicalFallbackReviewJsonProjection
import org.refactorkit.java.JavaMoveClassOperationDispatcher
import org.refactorkit.java.JavaMoveClassOperationOutcome
import org.refactorkit.java.JavaMoveClassPromotionAttemptMetadata
import org.refactorkit.java.JavaRenameMavenModulePlanner
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.java.JavaRefactoringPreviewCommand
import org.refactorkit.java.JavaRefactoringPreviewDispatcher
import org.refactorkit.core.RegisteredLanguageAdapter
import org.refactorkit.core.SnapshotQueryAuthorityException
import org.refactorkit.core.SnapshotSymbolQueries
import org.refactorkit.core.SymbolId
import org.refactorkit.jvm.JavaSnapshotContextService
import org.refactorkit.jvm.KotlinSavedCompilerDeclarations
import org.refactorkit.jvm.JvmLanguageAdapters
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerSymbolsResult
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.kotlin.KotlinExtractMethodPlanner
import org.refactorkit.kotlin.KotlinInlineMethodPlanner
import org.refactorkit.kotlin.KotlinOrganizeImportsPlanner
import org.refactorkit.jvm.JavaKotlinPublicTypeRenamePlanner
import org.refactorkit.jvm.KotlinJvmChangeSignaturePlanner
import org.refactorkit.jvm.KotlinJvmMoveDeclarationPlanner
import org.refactorkit.jvm.ManagedApplyDiagnosticsGateSelector
import org.refactorkit.jvm.KotlinManagedDeclarationRenamePlanner
import org.refactorkit.kotlin.KotlinSemanticToolchain
import org.refactorkit.kotlin.KotlinToolchainDiscoverer
import org.refactorkit.kotlin.KotlinToolchainDiscovery
import org.refactorkit.kotlin.KotlinToolchainDiscoveryPolicy
import org.refactorkit.kotlin.KotlinToolchainRequest
import org.refactorkit.treesitter.GenericProjectScanner
import org.refactorkit.typescript.TypeScriptAdapterDescriptors
import org.refactorkit.typescript.TypeScriptBuildModelIntegration
import org.refactorkit.typescript.TypeScriptDiagnosticsProtocol
import org.refactorkit.typescript.TypeScriptProjectModelBuilder
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.java.recipe.ManagedRecipeContext
import org.refactorkit.java.recipe.ManagedRecipePreview
import org.refactorkit.typescript.TypeScriptRefactoringProtocol
import org.refactorkit.typescript.TypeScriptSemanticAdapter
import org.refactorkit.typescript.TypeScriptSemanticStart
import org.refactorkit.typescript.TypeScriptSemanticToolchain
import org.refactorkit.typescript.TypeScriptToolchainDiscoverer
import org.refactorkit.typescript.TypeScriptToolchainDiscovery
import org.refactorkit.typescript.TypeScriptToolchainDiscoveryPolicy
import org.refactorkit.typescript.TypeScriptToolchainRequest
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID

private const val PROTOCOL_VERSION = "2024-11-05"

/**
 * MCP (Model Context Protocol) session for RefactorKit.
 *
 * Exposes deterministic refactoring tools to local LLM agents via the MCP protocol
 * (JSON-RPC 2.0 over stdio with NDJSON framing).
 */
class McpSession(
    private val toolchainDiscovery: (TypeScriptToolchainRequest, TypeScriptToolchainDiscoveryPolicy) -> TypeScriptToolchainDiscovery =
        { request, policy -> TypeScriptToolchainDiscoverer(policy).discover(request) },
    private val semanticAdapterFactory: (String, TypeScriptSemanticToolchain, org.refactorkit.typescript.TypeScriptProjectModel) -> TypeScriptSemanticAdapter =
        { languageId, toolchain, model -> TypeScriptSemanticAdapter(languageId, toolchain, model) },
    private val kotlinToolchainDiscovery: (KotlinToolchainRequest, KotlinToolchainDiscoveryPolicy) -> KotlinToolchainDiscovery =
        { request, policy -> KotlinToolchainDiscoverer(policy).discover(request) },
) : AutoCloseable {
    private val adapter = JavaLanguageAdapter()
    private val javaSnapshotContext = JavaSnapshotContextService(adapter)
    private val javaRefactoringRegistry = JvmLanguageAdapters.javaRegistry(adapter)
    private val moveClassDispatcher = JavaMoveClassOperationDispatcher(adapter)
    private val cSavedQueries = CSavedCompilerQuerySession()
    private val scanner = JavaProjectScanner()

    @Volatile private var snapshot: ProjectSnapshot? = null
    @Volatile private var workspaceRoot: Path? = null
    private val semanticAdapters = linkedMapOf<String, TypeScriptSemanticAdapter>()
    private val semanticLeases = linkedMapOf<String, String>()
    private var kotlinAdapter = KotlinLanguageAdapter()
    private var kotlinToolchain: KotlinSemanticToolchain? = null
    private var kotlinSemanticLease: String? = null
    private val pendingPlans = PendingPlanStore<PendingPlan>()

    var onExit: () -> Unit = {}

    // ── protocol dispatcher ───────────────────────────────────────────────────

    fun dispatch(method: String, params: JsonObject?): JsonElement = when (method) {
        "initialize"              -> initialize(params)
        "notifications/initialized" -> JsonNull
        "ping"                    -> buildJsonObject {}
        "tools/list"              -> toolsList()
        "tools/call"              -> toolsCall(params)
        "resources/list"          -> resourcesList()
        "resources/templates/list" -> resourcesTemplatesList()
        "resources/read"          -> resourcesRead(params)
        "prompts/list"            -> promptsList()
        "prompts/get"             -> promptsGet(params)
        else -> throw JsonRpcException(JsonRpcErrorCodes.METHOD_NOT_FOUND, "Method not found: $method")
    }

    // ── MCP lifecycle ─────────────────────────────────────────────────────────

    private fun initialize(params: JsonObject?): JsonElement {
        moveClassDispatcher.clearLexicalReviewAudit()
        return buildJsonObject {
        put("protocolVersion", PROTOCOL_VERSION)
        put("capabilities", buildJsonObject {
            put("tools", buildJsonObject { put("listChanged", false) })
            put("resources", buildJsonObject { put("subscribe", false); put("listChanged", false) })
            put("prompts", buildJsonObject { put("listChanged", false) })
        })
        put("serverInfo", buildJsonObject {
            put("name", "refactorkit")
            put("version", RefactorKitVersion.VERSION)
        })
        put("refactorkitLanguageKernel", LanguageCapabilityProtocol.render(
            JvmLanguageAdapters.descriptors(adapter, kotlinAdapter, ::mcpJavaAdapterDescriptor) +
                TypeScriptAdapterDescriptors.descriptors(),
        ))
        }
    }

    /** MCP dispatch is synchronous and every response is subject to the stdio output ceiling. */
    private fun mcpJavaAdapterDescriptor(
        descriptor: org.refactorkit.core.LanguageAdapterDescriptor,
    ): org.refactorkit.core.LanguageAdapterDescriptor {
        fun mcpRuntime(runtime: org.refactorkit.core.LanguageAdapterRuntime) = runtime.copy(
            supportsCancellation = false,
            limits = runtime.limits.copy(
                maxOutputBytes = ProtocolLimits.MAX_MCP_RESPONSE_BYTES.toLong(),
            ),
        )
        return descriptor.copy(
            runtime = mcpRuntime(descriptor.runtime),
            capabilities = descriptor.capabilities.map { capability ->
                capability.copy(runtime = mcpRuntime(capability.runtime ?: descriptor.runtime))
            },
        )
    }

    // ── tools ─────────────────────────────────────────────────────────────────

    private fun toolsList(): JsonElement = buildJsonObject {
        put("tools", buildJsonArray {
            add(tool("project_scan", "Scan and index a Java project.",
                required = listOf("root"),
                props = mapOf("root" to "string: absolute path to project root")))
            add(tool("java_project_context", "Acquire an explicit SDK-bound Java project context for compiler-backed operations.",
                required = listOf("sdkHome"),
                props = mapOf("sdkHome" to "string: absolute configured JDK home")))
            add(tool("project_summary", "Return summary of the currently open project.",
                required = emptyList(), props = emptyMap()))
            add(buildJsonObject {
                put("name", "project_dependency_cycles")
                put("description", "Inspect saved main compile module dependencies for cycles using a captured build provider.")
                put("inputSchema", ProjectDependencyCycleProtocol.requestSchema())
                put("annotations", buildJsonObject { put("readOnlyHint", true) })
            })
            add(tool("typescript_semantic_start", "Start an explicit bounded TypeScript/JavaScript semantic session.",
                required = listOf("languageId", "nodeExecutable", "languageServerPackageRoot", "typeScriptPackageRoot"),
                props = mapOf(
                    "languageId" to "string: typescript | javascript",
                    "nodeExecutable" to "string: explicit Node executable path",
                    "languageServerPackageRoot" to "string: explicit typescript-language-server package root",
                    "typeScriptPackageRoot" to "string: explicit typescript package root",
                    "allowWorkspaceLocalToolchain" to "boolean: explicit workspace executable trust (default false)",
                )))
            add(tool("typescript_semantic_stop", "Stop a TypeScript/JavaScript semantic session.",
                required = listOf("languageId"), props = mapOf("languageId" to "string: typescript | javascript")))
            add(tool("kotlin_semantic_start", "Configure an explicit bounded Kotlin/JVM compiler diagnostics session.",
                required = listOf("jdkHome", "compilerJar", "compilerClasspath"),
                props = mapOf(
                    "jdkHome" to "string: explicit qualified JDK 21 home",
                    "compilerJar" to "string: kotlin-compiler-embeddable 2.0.21 JAR",
                    "compilerClasspath" to "array: explicit compiler runtime JAR paths",
                    "allowWorkspaceLocalToolchain" to "boolean: explicit workspace-local trust (default false)",
                )))
            add(tool("kotlin_semantic_stop", "Stop the configured Kotlin compiler diagnostics session.",
                required = emptyList(), props = emptyMap()))
            add(tool("kotlin_diagnostics", "Return compiler-backed Kotlin diagnostics and process attestation.",
                required = listOf("semanticLease", "expectedSnapshotHash"),
                props = mapOf(
                    "semanticLease" to "string: lease returned by kotlin_semantic_start",
                    "expectedSnapshotHash" to "string: configured Kotlin snapshot hash",
                )))
            add(tool("kotlin_symbols", "Return compiler-proven Kotlin/JVM type and function symbols with exact UTF-16 declaration ranges.",
                required = listOf("semanticLease", "expectedSnapshotHash"),
                props = mapOf(
                    "semanticLease" to "string: lease returned by kotlin_semantic_start",
                    "expectedSnapshotHash" to "string: configured Kotlin snapshot hash",
                    "query" to "string: optional case-insensitive declaration-name filter",
                    "file" to "string: optional normalized workspace-relative Kotlin source",
                )))
            add(tool("kotlin_definition", "Resolve an opaque Kotlin symbol ID against the attested saved snapshot.",
                required = listOf("semanticLease", "expectedSnapshotHash", "symbol"),
                props = mapOf(
                    "semanticLease" to "string: lease returned by kotlin_semantic_start",
                    "expectedSnapshotHash" to "string: configured Kotlin snapshot hash",
                    "symbol" to "string: opaque ID returned by kotlin_symbols",
                )))
            add(tool("kotlin_usage_definition", "Resolve a compiler-proven Kotlin function or type usage to its declaration.",
                required = listOf("semanticLease", "expectedSnapshotHash", "file", "line", "character"),
                props = mapOf(
                    "semanticLease" to "string: lease returned by kotlin_semantic_start",
                    "expectedSnapshotHash" to "string: configured Kotlin snapshot hash",
                    "file" to "string: normalized workspace-relative Kotlin source",
                    "line" to "integer: zero-based line", "character" to "integer: zero-based UTF-16 character",
                )))
            add(tool("kotlin_references", "Return bounded partial references for a compiler-proven Kotlin function or type usage.",
                required = listOf("semanticLease", "expectedSnapshotHash", "file", "line", "character"),
                props = mapOf(
                    "semanticLease" to "string: lease returned by kotlin_semantic_start",
                    "expectedSnapshotHash" to "string: configured Kotlin snapshot hash",
                    "file" to "string: normalized workspace-relative Kotlin source",
                    "line" to "integer: zero-based line", "character" to "integer: zero-based UTF-16 character",
                    "includeDeclaration" to "boolean: include the declaration (default true)",
                    "limit" to "integer: maximum returned locations",
                )))
            add(tool("symbol_search", "Search for symbols in the project by name.",
                required = listOf("query"),
                props = mapOf(
                    "query" to "string: name or partial FQN to search",
                    "languageId" to "string: java | typescript | javascript | c (default java); C returns compiler declaration JSON",
                    "expectedSnapshotHash" to "string: required for C search; exact project_scan snapshot",
                    "clang" to "string: explicitly configured C compiler path, required for C search",
                    "clangd" to "string: explicitly configured clangd path, required for C search",
                    "clangFormat" to "string: explicitly configured clang-format path, required for C search",
                    "limit" to "integer: C search result bound, 1..200 (default 200)",
                ), propertySchemas = mapOf("readOnlySdks" to CReadOnlySdkRequestJson.schema())))
            add(tool("symbol_definition", "Return the definition location of a symbol.",
                required = listOf("symbol"),
                props = mapOf(
                    "symbol" to "string: fully-qualified or opaque symbol ID",
                    "languageId" to "string: java | typescript | javascript | c (default java)",
                    "expectedSnapshotHash" to "string: required for C navigation, exact project_scan snapshot",
                    "clang" to "string: explicit compiler path required for C navigation",
                    "clangd" to "string: explicit clangd path required for C navigation",
                    "clangFormat" to "string: explicit clang-format path required for C navigation",
                ), propertySchemas = mapOf("readOnlySdks" to CReadOnlySdkRequestJson.schema())))
            add(tool("symbol_references", "Find all references to a symbol.",
                required = listOf("symbol"),
                props = mapOf("symbol" to "string: fully-qualified or opaque symbol ID",
                    "languageId" to "string: java | typescript | javascript | c (default java)",
                    "expectedSnapshotHash" to "string: required for C navigation, exact project_scan snapshot",
                    "clang" to "string: explicit compiler path required for C navigation",
                    "clangd" to "string: explicit clangd path required for C navigation",
                    "clangFormat" to "string: explicit clang-format path required for C navigation",
                    "includeDeclaration" to "boolean: include C declaration sites (default false)",
                    "limit" to "integer: maximum C reference locations, 1..200 (default 200)"), propertySchemas = mapOf("readOnlySdks" to CReadOnlySdkRequestJson.schema())))
            add(tool("diagnostics", "Return legacy human-readable diagnostics for the project.",
                required = emptyList(), props = emptyMap()))
            add(tool("diagnostics_v2", "Return IDE-grade exact compiler diagnostics with snapshot, lease, authority, ranges, and attestation.",
                required = listOf("requestId", "languageId", "expectedSnapshotHash", "semanticLease", "sourceAuthority"),
                props = mapOf(
                    "requestId" to "string: caller correlation ID",
                    "languageId" to "string: typescript | javascript",
                    "expectedSnapshotHash" to "string: opened project SHA-256",
                    "semanticLease" to "string: lease returned by typescript_semantic_start",
                    "sourceAuthority" to "object: saved-disk or immutable-editor-overlay authority",
                )))
            add(tool("available_refactorings", "List bounded operation families; applicability still requires a semantic preview.",
                required = emptyList(),
                props = mapOf("symbol" to "string: fully-qualified symbol name (required for Java)",
                    "languageId" to "string: java | kotlin | typescript | javascript | c (default java)")))
            add(tool("preview_refactoring", "Preview a refactoring operation without applying it.",
                required = listOf("operation"),
                props = mapOf(
                    "operation" to "string: renameSymbol | renameClass | renameMember | extractMethod | extractVariable | inlineMethod | changeSignature.renameParameter | changeSignature.changeParameterType | changeSignature.addParameter | changeSignature.reorderParameters | changeSignature.removeParameter | changeVisibility | batchCleanup | cleanupFile | moveClass | movePackage | moveSourceRoot | java.moveAcrossMavenModules | java.renameMavenModule | organizeImports | formatFile | safeDelete | sourceFileRelocation | extractFunction | extractConstant | extractField | encapsulateField | extractInterface | extractSuperclass | extractParameter | inlineVariable | inlineConstant | moveDeclaration | projectReferenceMigration | recipe | renamePrefix | moveSource | organizeIncludes | changeSignature | reorderParameters | addParameter | extractStatements | extractExpression | inlineFunction | inlineLocalVariable | relocateComponent",
                    "symbol" to "string: fully-qualified symbol name",
                    "languageId" to "string: java | kotlin | typescript | javascript | c (default java); c requires clang/clangd/clangFormat",
                    "clang" to "string: explicit clang executable path (required for languageId=c)",
                    "clangd" to "string: explicit clangd executable path (required for languageId=c)",
                    "clangFormat" to "string: explicit clang-format executable path (required for languageId=c)",
                    "expectedSnapshotHash" to "string: required for cleanupFile, Kotlin mutations and advanced TypeScript/JavaScript previews",
                    "semanticLease" to "string: required for Kotlin mutations and advanced TypeScript/JavaScript previews",
                    "javaContext" to "object: explicit SDK-bound Java context returned by java_project_context; required for compiler-backed Java mutations",
                    "arguments" to "object: operation-specific arguments (newName, targetPackage, file/line/character, safety overrides, etc.)",
                ), propertySchemas = mapOf(
                    "readOnlySdks" to CReadOnlySdkRequestJson.schema(),
                    "formatterProfile" to JavaFormatterProfileProtocol.schema(),
                )))
            add(tool("apply_refactoring", "Apply a managed plan or refuse a known review-only operation.",
                required = emptyList(),
                props = mapOf(
                    "operationId" to "string: non-capability ID returned by lexical review",
                    "planId" to "string: managed plan ID returned by preview_refactoring",
                    "formatterProfileSha256" to "string: exact digest required when the preview used a selected Java formatter profile",
                    "semanticLease" to "string: required for Kotlin rename apply",
                    "javaContext" to "object: same explicit SDK-bound Java context returned by java_project_context",
                ),
                exactlyOneOf = listOf("operationId", "planId")))
            add(tool("rollback_refactoring", "Roll back a previously applied transaction; normal mode refuses post-apply changes.",
                required = listOf("transactionId"),
                props = mapOf(
                    "transactionId" to "string: transaction ID returned by apply_refactoring",
                    "force" to "boolean: explicitly overwrite post-apply changes (default false)",
                    "javaContext" to "object: required to roll back an SDK-authorized Java transaction",
                )))
            add(tool("import_external_java_class", "Import an external Java class into the project with license/conflict checks.",
                required = listOf("code", "targetPackage"),
                props = mapOf(
                    "code" to "string: Java source code to import (may contain markdown fences)",
                    "targetPackage" to "string: fully-qualified target package (e.g. com.example.util)",
                    "sourceUrl" to "string: optional URL where the code was obtained",
                    "licensePolicy" to "string: warn | block-unknown | allow (default: warn)",
                )))
            add(tool("generate_context_bundle", "Generate a structured context bundle for AI assistance.",
                required = emptyList(),
                props = mapOf(
                    "query" to "string: optional symbol search query to focus the bundle",
                    "maxSymbols" to "number: maximum symbols to include (default 50)",
                    "includeSnippets" to "boolean: include declaration snippets (default true)",
                )))
        })
    }

    private fun toolsCall(params: JsonObject?): JsonElement {
        val name = params?.string("name") ?: missing("name")
        val args = (params?.get("arguments") as? JsonObject) ?: JsonObject(emptyMap())
        return try {
            when (name) {
                "preview_refactoring" -> previewToolContent(toolPreviewRefactoring(args))
                "apply_refactoring" -> toolApplyRefactoringContent(args)
                else -> textContent(callTool(name, args))
            }
        } catch (failure: JsonRpcException) {
            if (name == "apply_refactoring") throw failure
            toolErrorContent(failure)
        } catch (failure: SnapshotQueryAuthorityException) {
            toolErrorContent(JsonRpcException(JsonRpcErrorCodes.SNAPSHOT_CHANGED, failure.message.orEmpty(), buildJsonObject {
                put("refusalCode", failure.refusalCode)
            }))
        } catch (failure: Exception) {
            toolErrorContent(failure)
        }
    }

    private fun callTool(name: String, args: JsonObject): String = when (name) {
        "project_scan"          -> toolProjectScan(args)
        "java_project_context" -> toolJavaProjectContext(args)
        "project_summary"       -> toolProjectSummary()
        "project_dependency_cycles" -> toolProjectDependencyCycles(args)
        "typescript_semantic_start" -> toolTypeScriptSemanticStart(args)
        "typescript_semantic_stop" -> toolTypeScriptSemanticStop(args)
        "kotlin_semantic_start" -> toolKotlinSemanticStart(args)
        "kotlin_semantic_stop" -> toolKotlinSemanticStop()
        "kotlin_diagnostics" -> toolKotlinDiagnostics(args)
        "kotlin_symbols" -> toolKotlinSymbols(args)
        "kotlin_definition" -> toolKotlinDefinition(args)
        "kotlin_usage_definition" -> toolKotlinUsageNavigation(args, references = false)
        "kotlin_references" -> toolKotlinUsageNavigation(args, references = true)
        "symbol_search"         -> toolSymbolSearch(args)
        "symbol_definition"     -> toolSymbolDefinition(args)
        "symbol_references"     -> toolSymbolReferences(args)
        "diagnostics"           -> toolDiagnostics(args)
        "diagnostics_v2"        -> toolDiagnosticsV2(args)
        "available_refactorings"-> toolAvailableRefactorings(args)
        "rollback_refactoring"  -> toolRollbackRefactoring(args)
        "import_external_java_class" -> toolImportExternalJavaClass(args)
        "generate_context_bundle" -> toolGenerateContextBundle(args)
        else -> throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unknown tool: $name")
    }

    private fun toolTypeScriptSemanticStart(args: JsonObject): String {
        val snap = requireSnapshot()
        val root = workspaceRoot ?: error("workspace root missing")
        val languageId = args.string("languageId") ?: missing("languageId")
        if (languageId !in setOf("typescript", "javascript")) missing("languageId=typescript|javascript")
        if (languageId in semanticAdapters) throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS, "Semantic adapter is already started for $languageId",
        )
        fun configuredPath(name: String): Path {
            val raw = args.string(name) ?: missing(name)
            val candidate = Paths.get(raw)
            return if (candidate.isAbsolute) candidate.normalize() else root.resolve(candidate).normalize()
        }
        val policy = TypeScriptToolchainDiscoveryPolicy(
            allowPathNodeDiscovery = false,
            allowWorkspaceLocalToolchain = args.string("allowWorkspaceLocalToolchain")?.toBooleanStrictOrNull() ?: false,
        )
        val discovery = toolchainDiscovery(TypeScriptToolchainRequest(
            root,
            configuredPath("nodeExecutable"),
            configuredPath("languageServerPackageRoot"),
            configuredPath("typeScriptPackageRoot"),
        ), policy)
        val toolchain = when (discovery) {
            is TypeScriptToolchainDiscovery.Available -> discovery.toolchain
            is TypeScriptToolchainDiscovery.Refused -> throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                discovery.diagnostics.joinToString("; ") { "${it.code}: ${it.message}" },
            )
        }
        val semantic = semanticAdapterFactory(languageId, toolchain, TypeScriptProjectModelBuilder().build(root))
        return when (val started = semantic.start(snap)) {
            is TypeScriptSemanticStart.Refused -> {
                semantic.close()
                throw JsonRpcException(
                    JsonRpcErrorCodes.INVALID_PARAMS,
                    started.diagnostics.joinToString("; ") { "${it.code}: ${it.message}" },
                )
            }
            is TypeScriptSemanticStart.Started -> {
                semanticAdapters[languageId] = semantic
                val lease = "semantic-${UUID.randomUUID()}"
                semanticLeases[languageId] = lease
                "Started $languageId semantic session. Completeness: ${semantic.semanticCompleteness().mode}. " +
                    "Semantic lease: $lease. Snapshot: ${snap.hash}. " +
                    "Capabilities SHA-256: ${started.provenance?.capabilitiesSha256 ?: "test-provider"}"
            }
        }
    }

    private fun toolTypeScriptSemanticStop(args: JsonObject): String {
        val languageId = args.string("languageId") ?: missing("languageId")
        val stopped = semanticAdapters.remove(languageId)?.let {
            it.close()
            semanticLeases.remove(languageId)
            true
        } ?: false
        return if (stopped) "Stopped $languageId semantic session." else "No $languageId semantic session was running."
    }

    private fun toolKotlinSemanticStart(args: JsonObject): String {
        if (kotlinToolchain != null) throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin semantic toolchain is already configured",
        )
        val current = requireSnapshot()
        val root = workspaceRoot ?: error("workspace root missing")
        fun configured(name: String): Path {
            val value = args.string(name) ?: missing(name)
            val candidate = Paths.get(value)
            return if (candidate.isAbsolute) candidate.normalize() else root.resolve(candidate).normalize()
        }
        val classpath = (args["compilerClasspath"] as? JsonArray)?.map { value ->
            val raw = (value as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: missing("compilerClasspath")
            val candidate = Paths.get(raw)
            if (candidate.isAbsolute) candidate.normalize() else root.resolve(candidate).normalize()
        } ?: missing("compilerClasspath")
        val discovered = kotlinToolchainDiscovery(KotlinToolchainRequest(
            workspaceRoot = root,
            jdkHome = configured("jdkHome"),
            compilerJar = configured("compilerJar"),
            compilerClasspath = classpath,
        ), KotlinToolchainDiscoveryPolicy(
            allowWorkspaceLocalToolchain = args.boolean("allowWorkspaceLocalToolchain") ?: false,
        ))
        val toolchain = when (discovered) {
            is KotlinToolchainDiscovery.Available -> discovered.toolchain
            is KotlinToolchainDiscovery.Refused -> throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                discovered.diagnostics.joinToString("; ") { "${it.code}: ${it.message}" },
            )
        }
        val attached = KotlinJvmBuildModelIntegration.attach(current, toolchain)
        val model = attached.buildModels.single { it.providerId == org.refactorkit.kotlin.KotlinJvmBuildModelProjector.PROVIDER_ID }
        if (model.status != org.refactorkit.core.BuildModelStatus.AVAILABLE) throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS,
            model.diagnostics.joinToString("; ") { "${it.code}: ${it.message}" },
        )
        val lease = "semantic-${UUID.randomUUID()}"
        kotlinToolchain = toolchain
        kotlinAdapter = KotlinLanguageAdapter(KotlinCompilerDiagnostics(toolchain))
        kotlinSemanticLease = lease
        snapshot = attached
        moveClassDispatcher.clearLexicalReviewAudit()
        return "Started Kotlin compiler diagnostics. Semantic lease: $lease. Snapshot: ${attached.hash}. " +
            "Toolchain SHA-256: ${toolchain.provenance.projectionHash}. Build SHA-256: ${model.attributes["projectionHash"]}."
    }

    private fun toolKotlinSemanticStop(): String {
        val stopped = kotlinToolchain != null
        snapshot = snapshot?.let { current -> current.copy(buildModels = current.buildModels.filterNot {
            it.providerId == org.refactorkit.kotlin.KotlinJvmBuildModelProjector.PROVIDER_ID
        }) }
        kotlinAdapter = KotlinLanguageAdapter()
        kotlinToolchain = null
        kotlinSemanticLease = null
        moveClassDispatcher.clearLexicalReviewAudit()
        return if (stopped) "Stopped Kotlin compiler diagnostics." else "No Kotlin compiler diagnostics session was configured."
    }

    private fun toolKotlinDiagnostics(args: JsonObject): String {
        val current = requireSnapshot()
        val lease = args.string("semanticLease") ?: missing("semanticLease")
        val expected = args.string("expectedSnapshotHash") ?: missing("expectedSnapshotHash")
        if (expected != current.hash) return "Refused [kotlin.diagnosticsSnapshotStale]: expected Kotlin snapshot is stale."
        if (kotlinToolchain == null || lease != kotlinSemanticLease) {
            return "Refused [kotlin.diagnosticsSessionStale]: Kotlin semantic lease is missing or stale."
        }
        val result = kotlinAdapter.compilerDiagnostics(current)
        return buildJsonObject {
            put("status", when (result) {
                is KotlinCompilerDiagnosticsResult.Available -> "ready"
                is KotlinCompilerDiagnosticsResult.Refused -> "refused"
                is KotlinCompilerDiagnosticsResult.Error -> "error"
            })
            put("snapshotHash", current.hash)
            put("backend", result.attestation.backend)
            put("toolchainProjectionHash", result.attestation.toolchainProjectionHash)
            put("buildProjectionHash", result.attestation.buildProjectionHash)
            put("process", result.attestation.process?.let { provenance -> buildJsonObject {
                put("executableSha256", provenance.executableSha256)
                put("argumentsSha256", provenance.argumentsSha256)
                put("processId", provenance.pid)
            } } ?: JsonNull)
            put("diagnostics", buildJsonArray {
                result.diagnostics.forEach { diagnostic -> add(buildJsonObject {
                    put("severity", diagnostic.severity.name.lowercase())
                    put("message", diagnostic.message)
                    diagnostic.code?.let { put("code", it) }
                    diagnostic.location?.let { location ->
                        put("file", ProtocolPath.serialize(location.path))
                        put("line", location.range.start.line)
                    }
                }) }
            })
        }.toString()
    }

    private fun toolKotlinSymbols(args: JsonObject): String = toolKotlinSymbolRead(args, null)

    private fun toolKotlinDefinition(args: JsonObject): String {
        val symbol = args.string("symbol") ?: missing("symbol")
        if (!Regex("kotlin-jvm-(?:type|callable|constructor|property|parameter|type-parameter)-v1:[0-9a-f]{64}").matches(symbol)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin definition requires a valid opaque JVM declaration ID")
        }
        return toolKotlinSymbolRead(args, org.refactorkit.core.SymbolId(symbol))
    }

    private fun toolKotlinUsageNavigation(args: JsonObject, references: Boolean): String {
        val current = requireSnapshot()
        val lease = args.string("semanticLease") ?: missing("semanticLease")
        val expected = args.string("expectedSnapshotHash") ?: missing("expectedSnapshotHash")
        if (expected != current.hash) return "Refused [kotlin.symbolsSnapshotStale]: expected Kotlin snapshot is stale."
        if (kotlinToolchain == null || lease != kotlinSemanticLease) {
            return "Refused [kotlin.symbolsSessionStale]: Kotlin semantic lease is missing or stale."
        }
        val path = runCatching { ProtocolPath.parseRelative(args.string("file") ?: missing("file")) }.getOrElse {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, it.message ?: "Kotlin usage file is invalid")
        }
        if (current.files.none { it.languageId == "kotlin" && it.path.normalize() == path }) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin usage file is not an attested source")
        }
        val line = (args["line"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin usage line must be an integer")
        val character = (args["character"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin usage character must be an integer")
        if (line < 0 || character < 0) throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin usage position must be non-negative",
        )
        val point = SourcePosition(line, character)
        val result = kotlinAdapter.compilerSymbols(current)
        if (result !is KotlinCompilerSymbolsResult.Available) return when (result) {
            is KotlinCompilerSymbolsResult.Refused -> "Refused [${result.reason.code}]: ${result.reason.message}"
            is KotlinCompilerSymbolsResult.Error -> "Error [${result.failure.code}]: ${result.failure.message}"
            else -> error("unreachable")
        }
        fun contains(location: SourceLocation): Boolean {
            if (location.path.normalize() != path) return false
            val start = location.range.start; val end = location.range.end
            return (point.line > start.line || point.line == start.line && point.character >= start.character) &&
                (point.line < end.line || point.line == end.line && point.character < end.character)
        }
        val ids = buildList {
            result.index.symbols.filter { contains(it.location) }.forEach { add(it.id) }
            result.usages.filter { contains(it.location) }.forEach { add(it.targetId) }
        }.distinct()
        if (ids.size != 1) return "Refused [kotlin.usageNotFound]: no unique compiler-proven Kotlin declaration or usage at position."
        val target = result.index.symbols.single { it.id == ids.single() }
        val includeDeclaration = if ("includeDeclaration" in args) {
            (args["includeDeclaration"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.booleanOrNull
                ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "includeDeclaration must be boolean")
        } else true
        val limit = if ("limit" in args) {
            (args["limit"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull
                ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin reference limit must be an integer")
        } else ProtocolLimits.MAX_REFERENCE_RESULTS
        if (limit !in 1..ProtocolLimits.MAX_REFERENCE_RESULTS) throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin reference limit is invalid",
        )
        val locations = if (!references) listOf(target.location) else buildList {
            if (includeDeclaration) add(target.location)
            result.usages.filter { it.targetId == target.id }.forEach { add(it.location) }
        }.distinct().sortedWith(compareBy({ ProtocolPath.serialize(it.path) },
            { it.range.start.line }, { it.range.start.character }))
        val returned = locations.take(limit)
        return buildJsonObject {
            put("status", "ready"); put("backend", result.attestation.backend)
            put("targetId", target.id.value); put("targetName", target.name)
            put("complete", !references); put("completeness", if (references) "partial" else "semantic")
            put("total", locations.size); put("returned", returned.size); put("truncated", locations.size > returned.size)
            put("locations", buildJsonArray { returned.forEach { location -> add(buildJsonObject {
                put("path", ProtocolPath.serialize(location.path)); put("startLine", location.range.start.line)
                put("startCharacter", location.range.start.character); put("endLine", location.range.end.line)
                put("endCharacter", location.range.end.character)
            }) } })
        }.toString()
    }

    private fun toolKotlinSymbolRead(args: JsonObject, requestedSymbol: org.refactorkit.core.SymbolId?): String {
        val current = requireSnapshot()
        val lease = args.string("semanticLease") ?: missing("semanticLease")
        val expected = args.string("expectedSnapshotHash") ?: missing("expectedSnapshotHash")
        if (expected != current.hash) return "Refused [kotlin.symbolsSnapshotStale]: expected Kotlin snapshot is stale."
        if (kotlinToolchain == null || lease != kotlinSemanticLease) {
            return "Refused [kotlin.symbolsSessionStale]: Kotlin semantic lease is missing or stale."
        }
        val requestedFile = args.string("file")?.let { raw ->
            if (raw.length > 4_096) throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin symbol file is too long")
            val path = runCatching { Paths.get(raw) }.getOrNull()
            if (path == null || path.isAbsolute || raw.contains('\\') || Regex("^[A-Za-z]:[/\\\\]").containsMatchIn(raw)) {
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin symbol file must be a normalized workspace-relative '/' path")
            }
            val normalized = path.normalize()
            if (normalized.toString().isBlank() || normalized.startsWith("..") ||
                current.files.none { it.languageId == "kotlin" && it.path.normalize() == normalized }) {
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin symbol file is not an attested Kotlin source")
            }
            normalized
        }
        val query = if (requestedSymbol == null) args.string("query").orEmpty() else ""
        if (query.length > 512) throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Kotlin symbol query is too long")
        val selection = KotlinSavedCompilerDeclarations.Selection(query, requestedFile, requestedSymbol)
        val registry = JvmLanguageAdapters.registry(adapter, kotlinAdapter)
        val read = KotlinSavedCompilerDeclarations.read(registry, current, selection)
            ?: return "Refused [kotlin.symbolCapabilityUnavailable]: The active Kotlin adapter cannot provide this compiler declaration read."
        val result = read.compiler
        val selected = read.symbols
        return buildJsonObject {
            put("status", when {
                result is KotlinCompilerSymbolsResult.Available && requestedSymbol != null && selected.isEmpty() -> "refused"
                result is KotlinCompilerSymbolsResult.Available -> "ready"
                result is KotlinCompilerSymbolsResult.Refused -> "refused"
                else -> "error"
            })
            put("snapshotHash", current.hash)
            put("backend", result.attestation.backend)
            put("toolchainProjectionHash", result.attestation.toolchainProjectionHash)
            put("buildProjectionHash", result.attestation.buildProjectionHash)
            val failure = when (result) {
                is KotlinCompilerSymbolsResult.Available -> if (requestedSymbol != null && selected.isEmpty()) {
                    "kotlin.symbolNotFound"
                } else null
                is KotlinCompilerSymbolsResult.Refused -> result.reason.code
                is KotlinCompilerSymbolsResult.Error -> result.failure.code
            }
            put("failureCode", failure?.let(::JsonPrimitive) ?: JsonNull)
            put("process", result.attestation.process?.let { provenance -> buildJsonObject {
                put("executableSha256", provenance.executableSha256)
                put("argumentsSha256", provenance.argumentsSha256)
                put("processId", provenance.pid)
            } } ?: JsonNull)
            put("symbols", buildJsonArray {
                selected.take(ProtocolLimits.MAX_SYMBOL_RESULTS).forEach { symbol -> add(buildJsonObject {
                    put("id", symbol.id.value)
                    put("name", symbol.name)
                    put("kind", symbol.kind.name.lowercase())
                    put("file", ProtocolPath.serialize(symbol.location.path))
                    put("startLine", symbol.location.range.start.line)
                    put("startCharacter", symbol.location.range.start.character)
                    put("endLine", symbol.location.range.end.line)
                    put("endCharacter", symbol.location.range.end.character)
                }) }
            })
            put("truncated", selected.size > ProtocolLimits.MAX_SYMBOL_RESULTS)
        }.toString()
    }

    private fun toolProjectScan(args: JsonObject): String {
        val root = args.string("root") ?: missing("root")
        val path = Paths.get(root).toAbsolutePath().normalize()
        withSourceCaptureRefusal { OwnedSourceInventoryReader.requireOwnedRoot(path) }
        val recoveryErrors = PatchEngine(path).inspectRecovery()
        if (recoveryErrors.isNotEmpty()) {
            throw JsonRpcException(
                JsonRpcErrorCodes.INTERNAL_ERROR,
                "Workspace recovery required; run explicit CLI/daemon patch recovery first: ${recoveryErrors.joinToString("; ") { it.message }}",
            )
        }
        closeSemanticAdapters()
        pendingPlans.clear()
        moveClassDispatcher.clearLexicalReviewAudit()
        val snap = scanWorkspace(path)
        snapshot = snap
        workspaceRoot = path
        return "Scanned ${snap.workspace.root}\nFiles: ${snap.files.size}\nModules: ${snap.modules.size}\nSnapshot: ${snap.hash}"
    }

    private fun toolJavaProjectContext(args: JsonObject): String {
        val root = workspaceRoot ?: throw JsonRpcException(JsonRpcErrorCodes.PROJECT_NOT_OPEN, "No project open. Call project_scan first.")
        val sdkHome = args.string("sdkHome")?.let(Paths::get) ?: missing("sdkHome")
        if (!sdkHome.isAbsolute) throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS, "sdkHome must be an absolute configured JDK home",
        )
        val current = scanWorkspace(root)
        val request = org.refactorkit.java.JavaProjectContextRequest(
            expectedSnapshotHash = current.hash,
            sdkHome = sdkHome,
        )
        return when (val result = org.refactorkit.java.JavaBoundContext.acquire(request, { scanWorkspace(root) })) {
            is org.refactorkit.java.JavaBoundContextResolution.Refused ->
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, result.message,
                    buildJsonObject { put("refusalCode", result.code) })
            is org.refactorkit.java.JavaBoundContextResolution.Available -> buildJsonObject {
                put("status", "available")
                put("javaContext", buildJsonObject {
                    put("expectedSnapshotHash", result.context.snapshot.hash)
                    put("expectedContextHash", result.context.view.contextHash)
                    put("sdkHome", sdkHome.toRealPath().toString())
                })
            }.toString()
        }
    }

    private fun toolProjectSummary(): String {
        val snap = requireSnapshot()
        return buildString {
            appendLine("Project: ${snap.workspace.root}")
            appendLine("Files  : ${snap.files.size}")
            appendLine("Modules: ${snap.modules.size}")
            snap.modules.forEach { appendLine("  - ${it.name} (${it.root})") }
            appendLine("Build models:")
            snap.buildModels.sortedBy { it.providerId }.forEach { model ->
                val ecosystem = model.attributes["ecosystem"] ?: model.attributes["providers"].orEmpty()
                appendLine("  - ${model.providerId}: ${model.status} ecosystem=$ecosystem strategy=${model.attributes["strategy"].orEmpty()}")
                appendLine("    execution=${model.attributes["buildCodeExecution"].orEmpty()} credentials=${model.attributes["credentialsAccess"].orEmpty()} networkDefault=${model.attributes["networkDefault"].orEmpty()} networkAccess=${model.attributes["networkAccess"].orEmpty()}")
                model.modules.sortedBy { it.id }.forEach { module ->
                    appendLine("    module ${module.id}: ${module.sourceSets.joinToString { "${it.id}:${it.kind}" }}")
                }
                if (model.diagnostics.isNotEmpty()) {
                    appendLine("    diagnostics: ${model.diagnostics.joinToString { "${it.code}:${it.moduleId.orEmpty()}" }}")
                }
            }
            appendLine("Snapshot: ${snap.hash}")
        }.trim()
    }

    private fun toolProjectDependencyCycles(args: JsonObject): String {
        val request = ProjectDependencyCycleProtocol.decode(args)
        val current = scanWorkspace(requireSnapshot().workspace.root)
        return ProjectDependencyCycleProtocol.inspect(current, request).toString()
    }

    private fun toolSymbolSearch(args: JsonObject): String {
        val query = args.string("query") ?: ""
        val snap = requireSnapshot()
        val languageId = args.string("languageId") ?: "java"
        if (languageId == "c") return cSavedQueries.search(snap, args).toString()
        val results = snapshotSymbolQueries(languageId, "snapshotSymbolSearch").searchSymbols(snap, query)
        if (results.isEmpty()) return "No symbols found for query: $query"
        return results.take(100).joinToString("\n") { "${it.kind} ${it.id.value} at ${it.location.path}:${it.location.range.start.line + 1}" }
    }

    private fun toolSymbolDefinition(args: JsonObject): String {
        val symbolId = args.string("symbol") ?: missing("symbol")
        val snap = requireSnapshot()
        val languageId = args.string("languageId") ?: "java"
        if (languageId == "c") return cSavedQueries.definition(snap, args).toString()
        val sym = snapshotSymbolQueries(languageId, "definition").findSymbol(snap, SymbolId(symbolId))
        sym ?: return "Symbol not found: $symbolId"
        return "${sym.kind} ${sym.id.value}\nFile: ${sym.location.path}:${sym.location.range.start.line + 1}"
    }

    private fun toolSymbolReferences(args: JsonObject): String {
        val symbolId = args.string("symbol") ?: missing("symbol")
        val snap = requireSnapshot()
        val languageId = args.string("languageId") ?: "java"
        if (languageId == "c") return cSavedQueries.references(snap, args).toString()
        val refs = snapshotSymbolQueries(languageId, "references").findReferences(snap, SymbolId(symbolId))
        if (refs.isEmpty()) return "No references found for: $symbolId"
        return refs.joinToString("\n") { "${it.location.path}:${it.location.range.start.line + 1}" }
    }

    private fun toolDiagnostics(args: JsonObject = JsonObject(emptyMap())): String {
        val snap = requireSnapshot()
        val languageId = args.string("languageId") ?: "java"
        val diags = if (languageId == "java") {
            val platformSelection = JavaDiagnosticsPlatformSelection.withConfiguredReleaseFallback(
                args.string("jdkHome")?.let(Paths::get),
            )
            val all = adapter.authoritativeDiagnosticsWithPlatformSelection(snap, platformSelection)
            args.string("module")?.let { adapter.filterDiagnosticsForModule(snap, all, it) } ?: all
        } else requireSemanticAdapter(languageId).diagnostics(snap)
        if (diags.isEmpty()) return "No diagnostics."
        return diags.joinToString("\n") { "[${it.severity}] ${it.message}${it.location?.let { loc -> " at ${loc.path}:${loc.range.start.line + 1}" } ?: ""}" }
    }

    private fun toolDiagnosticsV2(args: JsonObject): String {
        val request = try {
            TypeScriptDiagnosticsProtocol.parse(args)
        } catch (failure: IllegalArgumentException) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, failure.message ?: "Invalid diagnostics_v2 request")
        }
        val snap = requireSnapshot()
        val semantic = semanticAdapters[request.languageId]
            ?: return TypeScriptDiagnosticsProtocol.notReady(request, snap.hash, semanticLeases[request.languageId]).toString()
        val lease = semanticLeases[request.languageId]
            ?: return TypeScriptDiagnosticsProtocol.notReady(request, snap.hash).toString()
        return TypeScriptDiagnosticsProtocol.execute(request, snap, lease, semantic).toString()
    }

    private fun toolAvailableRefactorings(args: JsonObject): String {
        val language = args.string("languageId") ?: "java"
        if (language in setOf("typescript", "javascript")) return TypeScriptRefactoringProtocol.catalogue(requireSemanticAdapter(language)).toString()
        if (language == "c") return "Available C refactorings:\n" +
            "- renameSymbol: rename one compiler-proven C symbol and its binding-matched references\n" +
            "- renamePrefix: rename an explicit mapping of compiler-proven C API symbols\n" +
            "- moveSource: move a C source/header and update proven literal includes\n" +
            "- formatFile: format one C file with the explicit clang-format\n" +
            "- organizeIncludes: organize one C include block, preserving comments\n" +
            "- safeDelete: delete a C symbol only with proven absence of uses\n" +
            "- changeSignature: rename a C function parameter (fully-prototyped, non-variadic)\n" +
            "- reorderParameters: reorder a captured one-file static integer family with a complete original-index mapping\n" +
            "- addParameter: insert an integer parameter in a captured one-file static family; supply parameterName, parameterOrdinal and callerExpression explicitly\n" +
            "- extractStatements: extract integer declarations in a captured one-file static family; supply file, symbol, helperName and UTF-8 startByte/endByte explicitly\n" +
            "- extractExpression: extract a captured eager native int initializer into a const int temporary; supply file and zero-based UTF-16 startLine/startChar/endLine/endChar, with optional tempName\n" +
            "- inlineFunction: inline one compiler-bound static int C function in captured C11/C17 inputs, with one direct call and atomic int arguments; supply file and symbol explicitly\n" +
            "- inlineLocalVariable: inline a single-use literal C scalar local\n" +
            "- relocateComponent: move a C component directory and update literal includes"
        val symbolId = args.string("symbol") ?: missing("symbol")
        return "Available refactorings for $symbolId:\n" +
            "- renameClass: rename to a new simple name\n" +
            "- renameMember: rename a method or field\n" +
            "- extractMethod: extract selected Java lines into a private void method\n" +
            "- extractMethod: bounded Java or Kotlin expression extraction\n" +
            "- extractVariable: extract one complete JDT-bound primitive-int return expression into a local\n" +
            "- extractConstant: move one JDT-bound primitive-int compile-time constant expression into a private static final field\n" +
            "- extractInterface: extract one JDT-bound primitive-signature public method into a new interface\n" +
            "- extractSuperclass: move one JDT-bound pure int-returning method into a new superclass\n" +
            "- changeVisibility: promote one exact JDT-bound final method to public visibility\n" +
            "- inlineConstant: inline a private static final primitive-int literal at binding-matched reads in its declaring compilation unit\n" +
            "- extractField: move one JDT-bound primitive-int compile-time constant expression from an instance method into a private final instance field\n" +
            "- encapsulateField: make one public final JDT-bound primitive-int field private and update bound Java reads through a generated public getter\n" +
            "- encapsulateField: make one public final JDT-bound primitive-int field private and update bound Java reads through a generated public getter\n" +
            "- extractParameter: promote one JDT-bound primitive-int return addition into a parameter and update its unique caller\n" +
            "- extractParameter: promote one JDT-bound primitive-int return addition into a parameter and update its unique caller\n" +
            "- inlineMethod: bounded Kotlin private helper inline\n" +
            "- changeSignature.renameParameter: rename a method parameter\n" +
            "- changeSignature.changeParameterType: change one JDT-bound method parameter type\n" +
            "- changeSignature.addParameter: add a method parameter with a default call-site expression\n" +
            "- changeSignature.reorderParameters: reorder method parameters and call-site arguments\n" +
            "- changeSignature.removeParameter: remove an unused method parameter and call-site argument\n" +
            "- moveClass: move a Java class to a different package\n" +
            "- movePackage: move exact-package Java compilation units with staged diagnostics\n" +
            "- moveDeclaration: move one supported public Kotlin/JVM type to a different package\n" +
            "- safeDelete: delete if no references exist\n" +
            "- organizeImports: organize one Java or compiler-proven Kotlin import block"
    }

    private fun cPreview(
        snap: ProjectSnapshot,
        operation: String,
        symbol: String?,
        opArgs: Map<String, String>,
        args: JsonObject,
    ): CManagedPreview {
        val toolchain = discoverCToolchain(args)
        if (!CRefactoringFacade.supportsManagedOperation(operation)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unknown C operation: $operation")
        }
        val resolvedArgs = opArgs + (symbol?.let { mapOf("symbol" to it) } ?: emptyMap())
        return CRefactoringFacade(toolchain).use { facade ->
            facade.prepareManagedPreview(snap, operation, resolvedArgs)
        }
    }

    private fun discoverCToolchain(args: JsonObject): ClangSemanticToolchain {
        val root = workspaceRoot ?: throw JsonRpcException(JsonRpcErrorCodes.PROJECT_NOT_OPEN, "No project open")
        return CToolchainRequestJson.discover(root, args)
    }

    private fun moveClassPromotionAttempt(args: Map<String, String>): JavaMoveClassPromotionAttemptMetadata =
        try {
            JavaMoveClassPromotionAttemptMetadata.fromRaw(
                approval = args["approval"],
                warningAcknowledgement = args["warningAcknowledgement"],
                confidence = args["confidence"],
                force = args["force"],
            )
        } catch (failure: IllegalArgumentException) {
            throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                "arguments.${failure.message ?: "promotion metadata is invalid"}",
            )
        }

    private fun toolPreviewRefactoring(args: JsonObject): PreviewToolResult {
        val operation = args.string("operation") ?: missing("operation")
        val symbol = args.string("symbol")
        val languageId = args.string("languageId") ?: "java"
        val orderedCleanup = operation == JavaOrderedCleanupProtocol.OPERATION
        if (orderedCleanup && languageId != "java") throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS, "cleanupFile requires languageId=java",
        )
        if (orderedCleanup) args["sourceAuthority"]?.let(JavaOrderedCleanupProtocol::requireSavedAuthority)
        val formatterProfile = if (orderedCleanup) args["formatterProfile"]?.let(JavaFormatterProfileProtocol::decode) else null
        val opArgs = if (orderedCleanup) {
            JavaOrderedCleanupProtocol.fileArguments(args["arguments"], symbol != null || "javaSelection" in args) +
                formatterProfile?.arguments().orEmpty()
        } else (args["arguments"] as? JsonObject)?.entries?.associate { (k, v) ->
            k to if (operation == "batchCleanup" && k == "actions") {
                (v as? JsonArray)?.toString() ?: throw JsonRpcException(
                    JsonRpcErrorCodes.INVALID_PARAMS, "batchCleanup arguments.actions must be an array",
                )
            } else (v as? JsonPrimitive)?.content.orEmpty()
        } ?: emptyMap()
        val root = workspaceRoot ?: throw JsonRpcException(JsonRpcErrorCodes.PROJECT_NOT_OPEN, "No project open")
        val cleanupSnapshot = if (orderedCleanup) scanWorkspace(root).also { current ->
            JavaOrderedCleanupProtocol.requireSnapshot(current, args.string("expectedSnapshotHash"))
        } else null
        val javaContextRequest = args["javaContext"]?.let(::parseJavaContextRequest)
        val javaContext = javaContextRequest?.let { request ->
            when (val acquired = org.refactorkit.java.JavaBoundContext.acquire(request, scan = { scanWorkspace(root) })) {
                is org.refactorkit.java.JavaBoundContextResolution.Available -> acquired.context
                is org.refactorkit.java.JavaBoundContextResolution.Refused -> throw JsonRpcException(
                    if (orderedCleanup) JsonRpcErrorCodes.PLAN_REFUSED else JsonRpcErrorCodes.INVALID_PARAMS,
                    acquired.message, buildJsonObject { put("refusalCode", acquired.code) },
                )
            }
        }
        if (operation == "batchCleanup" && languageId != "java") throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS, "batchCleanup requires languageId=java",
        )
        val snap = if (operation == "batchCleanup" && javaContext == null) scanWorkspace(root)
        else javaContext?.snapshot ?: cleanupSnapshot ?: requireSnapshot()
        if (orderedCleanup) JavaOrderedCleanupProtocol.requireSnapshot(snap, args.string("expectedSnapshotHash"))
        if (operation == "batchCleanup" && args.string("expectedSnapshotHash") != snap.hash) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "batchCleanup requires the exact current saved-project snapshot hash",
                buildJsonObject { put("refusalCode", "java.batchCleanup.snapshotStale") },
            )
        }

        val semanticOwner = if (languageId in setOf("typescript", "javascript") && operation != "renameSymbol") requireSemanticAdapter(languageId) else null
        val retainedGate = semanticOwner?.diagnosticsGate()
        val cPreparedPreview = if (languageId == "c") cPreview(snap, operation, symbol, opArgs, args) else null
        val plan = cPreparedPreview?.plan ?: if (semanticOwner != null) {
            val request = RefactoringRequest(operation, symbolId = symbol?.let { org.refactorkit.core.SymbolId(it) }, arguments = opArgs, snapshot = snap)
            if (operation == "recipe") ManagedRecipePreview.preview(request, ManagedRecipeContext(snap, semanticOwner, requireNotNull(retainedGate)),
                args.string("expectedSnapshotHash"), args.string("semanticLease"), semanticLeases[languageId])
            else TypeScriptRefactoringProtocol.preview(semanticOwner, request,
                args.string("expectedSnapshotHash"), args.string("semanticLease"), semanticLeases[languageId])
        } else when (operation) {
            "renameSymbol" -> {
                if (languageId == "java") missing("languageId=kotlin|typescript|javascript")
                if (languageId == "kotlin") {
                    val lease = args.string("semanticLease") ?: missing("semanticLease")
                    val expected = args.string("expectedSnapshotHash") ?: missing("expectedSnapshotHash")
                    if (lease != kotlinSemanticLease || expected != snap.hash) {
                        return PreviewToolResult.Text(
                            "Refused [kotlin.renameAuthorityStale]: Kotlin rename authority is stale.",
                        )
                    }
                    KotlinManagedDeclarationRenamePlanner(kotlinAdapter).preview(
                        snap, org.refactorkit.core.SymbolId(symbol ?: missing("symbol")),
                        opArgs["newName"] ?: missing("arguments.newName"),
                        opArgs["acceptExternalConsumerRisk"]?.toBooleanStrictOrNull() ?: false,
                    )
                } else {
                val semantic = requireSemanticAdapter(languageId)
                val index = semantic.buildSymbols(snap)
                val selected = symbol?.let { id -> index.symbols.singleOrNull { it.id.value == id } }
                val location = selected?.location ?: SourceLocation(
                    Paths.get(opArgs["file"] ?: missing("arguments.file")),
                    SourceRange(
                        SourcePosition(opArgs["line"]?.toIntOrNull() ?: missing("arguments.line"),
                            opArgs["character"]?.toIntOrNull() ?: missing("arguments.character")),
                        SourcePosition(opArgs["line"]?.toIntOrNull() ?: missing("arguments.line"),
                            opArgs["character"]?.toIntOrNull() ?: missing("arguments.character")),
                    ),
                )
                semantic.applyRefactoring(RefactoringRequest(
                    "renameSymbol", selected?.id, CodeSelection(location), opArgs, snap,
                ))
                }
            }
            "moveDeclaration" -> {
                if (languageId != "kotlin") missing("languageId=kotlin")
                val lease = args.string("semanticLease") ?: missing("semanticLease")
                val expected = args.string("expectedSnapshotHash") ?: missing("expectedSnapshotHash")
                if (lease != kotlinSemanticLease || expected != snap.hash) {
                    return PreviewToolResult.Text(
                        "Refused [kotlin.moveAuthorityStale]: Kotlin move authority is stale.",
                    )
                }
                KotlinJvmMoveDeclarationPlanner(kotlinAdapter).preview(
                    snap, org.refactorkit.core.SymbolId(symbol ?: missing("symbol")),
                    opArgs["targetPackage"] ?: missing("arguments.targetPackage"),
                    opArgs["acceptExternalConsumerRisk"]?.toBooleanStrictOrNull() ?: false,
                )
            }
            "renameClass" -> {
                JvmLanguageAdapters.applyJavaRenamePreservingLexicalFallback(adapter, RefactoringRequest(
                    operation = operation,
                    symbolId = org.refactorkit.core.SymbolId(symbol ?: missing("symbol")),
                    arguments = mapOf("newName" to (opArgs["newName"] ?: missing("arguments.newName"))),
                    snapshot = snap,
                ))
            }
            "renameMember" -> {
                JvmLanguageAdapters.applyJavaRenamePreservingLexicalFallback(adapter, RefactoringRequest(
                    operation = operation,
                    symbolId = org.refactorkit.core.SymbolId(symbol ?: missing("symbol")),
                    arguments = mapOf("newName" to (opArgs["newName"] ?: missing("arguments.newName"))),
                    snapshot = snap,
                ))
            }
            "makeStatic" -> {
                if (languageId != "java") missing("languageId=java")
                JvmLanguageAdapters.applyJavaRefactoring(
                    javaContext?.adapter ?: adapter,
                    RefactoringRequest(
                        operation = "makeStatic",
                        symbolId = org.refactorkit.core.SymbolId(symbol ?: missing("symbol")),
                        arguments = opArgs,
                        snapshot = snap,
                    ),
                )
            }
            "extractVariable" -> {
                if (languageId != "java") missing("languageId=java")
                javaRefactoringRegistry.applyRefactoring(
                    languageId = "java",
                    request = RefactoringRequest(operation = operation, arguments = opArgs, snapshot = snap),
                )
            }
            "extractInterface", "extractSuperclass" -> {
                if (languageId != "java") missing("languageId=java")
                JvmLanguageAdapters.javaRegistry(javaContext?.adapter ?: adapter).applyRefactoring(
                    languageId = "java",
                    request = RefactoringRequest(
                        operation = operation,
                        symbolId = org.refactorkit.core.SymbolId(symbol ?: missing("symbol")),
                        arguments = opArgs,
                        snapshot = snap,
                    ),
                )
            }
            "changeVisibility" -> {
                if (languageId != "java") missing("languageId=java")
                JvmLanguageAdapters.javaRegistry(javaContext?.adapter ?: adapter).applyRefactoring(
                    languageId = "java",
                    request = RefactoringRequest(
                        operation = operation,
                        symbolId = org.refactorkit.core.SymbolId(symbol ?: missing("symbol")),
                        arguments = opArgs,
                        snapshot = snap,
                    ),
                )
            }
            "extractConstant", "extractField", "extractParameter", "inlineConstant" -> {
                if (languageId != "java") missing("languageId=java")
                val registry = javaContext?.adapter?.let(JvmLanguageAdapters::javaRegistry) ?: javaRefactoringRegistry
                registry.applyRefactoring(
                    languageId = "java",
                    request = RefactoringRequest(operation = operation, arguments = opArgs, snapshot = snap),
                )
            }
            "encapsulateField" -> {
                if (languageId != "java") missing("languageId=java")
                JvmLanguageAdapters.javaRegistry(javaContext?.adapter ?: adapter).applyRefactoring(
                    languageId = "java",
                    request = RefactoringRequest(
                        operation = operation,
                        symbolId = org.refactorkit.core.SymbolId(symbol ?: missing("symbol")),
                        arguments = opArgs,
                        snapshot = snap,
                    ),
                )
            }
            "extractMethod" -> {
                val file = Paths.get(opArgs["file"] ?: symbol ?: missing("arguments.file"))
                val startLine = opArgs["startLine"]?.toIntOrNull() ?: missing("arguments.startLine")
                val endLine = opArgs["endLine"]?.toIntOrNull() ?: missing("arguments.endLine")
                val methodName = opArgs["methodName"] ?: missing("arguments.methodName")
                if (languageId == "kotlin") {
                    if (!validKotlinMutationAuthority(args, snap)) return PreviewToolResult.Text(
                        "Refused [kotlin.extractAuthorityStale]: Kotlin extract authority is stale.",
                    )
                    KotlinExtractMethodPlanner(kotlinAdapter).preview(snap, file, startLine, endLine, methodName)
                } else {
                    val registry = javaContext?.adapter?.let(JvmLanguageAdapters::javaRegistry) ?: javaRefactoringRegistry
                    JavaExtractMethodPreview.preview(registry, snap, file, startLine, endLine, methodName)
                }
            }
            "inlineMethod" -> {
                if (languageId != "kotlin") missing("languageId=kotlin")
                if (!validKotlinMutationAuthority(args, snap)) return PreviewToolResult.Text(
                    "Refused [kotlin.inlineAuthorityStale]: Kotlin inline authority is stale.",
                )
                KotlinInlineMethodPlanner(kotlinAdapter).preview(
                    snap, org.refactorkit.core.SymbolId(symbol ?: missing("symbol")),
                )
            }
            "changeSignature.renameParameter", "renameParameter" -> {
                val target = symbol ?: missing("symbol")
                val oldName = opArgs["oldName"] ?: opArgs["oldParameterName"] ?: missing("arguments.oldName")
                val newName = opArgs["newName"] ?: opArgs["newParameterName"] ?: missing("arguments.newName")
                if (languageId == "kotlin") {
                    val lease = args.string("semanticLease") ?: missing("semanticLease")
                    val expected = args.string("expectedSnapshotHash") ?: missing("expectedSnapshotHash")
                    if (lease != kotlinSemanticLease || expected != snap.hash) {
                        return PreviewToolResult.Text(
                            "Refused [kotlin.changeSignatureAuthorityStale]: Kotlin change-signature authority is stale.",
                        )
                    }
                    KotlinJvmChangeSignaturePlanner(kotlinAdapter).previewRenameParameter(
                        snap,
                        org.refactorkit.core.SymbolId(target),
                        oldName,
                        newName,
                        acceptExternalConsumerRisk = opArgs["acceptExternalConsumerRisk"]?.toBooleanStrictOrNull() ?: false,
                    )
                } else JvmLanguageAdapters.applyJavaRefactoring(
                    javaContext?.adapter ?: adapter,
                    RefactoringRequest(
                        operation = "changeSignature.renameParameter",
                        symbolId = SymbolId(target),
                        arguments = mapOf(
                            "oldName" to oldName,
                            "newName" to newName,
                            "acceptExternalConsumerRisk" to (opArgs["acceptExternalConsumerRisk"]?.toBooleanStrictOrNull() ?: false).toString(),
                        ),
                        snapshot = snap,
                    ),
                )
            }
            "changeSignature.changeParameterType", "changeParameterType" -> JvmLanguageAdapters.applyJavaRefactoring(
                javaContext?.adapter ?: adapter,
                RefactoringRequest(
                    operation = "changeSignature.changeParameterType",
                    symbolId = SymbolId(symbol ?: missing("symbol")),
                    arguments = mapOf(
                        "name" to (opArgs["name"] ?: opArgs["parameterName"] ?: missing("arguments.name")),
                        "type" to (opArgs["type"] ?: opArgs["newType"] ?: missing("arguments.type")),
                        "includeHierarchy" to (opArgs["includeHierarchy"]?.toBooleanStrictOrNull() ?: false).toString(),
                        "acceptExternalConsumerRisk" to (opArgs["acceptExternalConsumerRisk"]?.toBooleanStrictOrNull() ?: false).toString(),
                    ),
                    snapshot = snap,
                ),
            )
            "changeSignature.addParameter", "addParameter" -> {
                val target = symbol ?: missing("symbol")
                val type = opArgs["type"] ?: opArgs["parameterType"] ?: missing("arguments.type")
                val name = opArgs["name"] ?: opArgs["parameterName"] ?: missing("arguments.name")
                val defaultExpression = opArgs["default"] ?: opArgs["defaultExpression"] ?: missing("arguments.default")
                if (opArgs["includeKotlinCallers"]?.toBooleanStrictOrNull() == true) {
                    JavaKotlinPublicTypeRenamePlanner(kotlinAdapter).previewAddParameter(
                        snap, org.refactorkit.core.SymbolId(target), type, name, defaultExpression,
                        acceptExternalConsumerRisk = opArgs["acceptExternalConsumerRisk"]?.toBooleanStrictOrNull() ?: false,
                    )
                } else JvmLanguageAdapters.applyJavaRefactoring(
                    javaContext?.adapter ?: adapter,
                    RefactoringRequest(
                        operation = "changeSignature.addParameter",
                        symbolId = SymbolId(target),
                        arguments = mapOf(
                            "type" to type,
                            "name" to name,
                            "default" to defaultExpression,
                            "includeHierarchy" to (opArgs["includeHierarchy"]?.toBooleanStrictOrNull() ?: false).toString(),
                            "acceptExternalConsumerRisk" to (opArgs["acceptExternalConsumerRisk"]?.toBooleanStrictOrNull() ?: false).toString(),
                            "migrateFunctionalReferences" to (opArgs["migrateFunctionalReferences"]?.toBooleanStrictOrNull() ?: false).toString(),
                        ),
                        snapshot = snap,
                    ),
                )
            }
            "changeSignature.reorderParameters", "reorderParameters" -> JvmLanguageAdapters.applyJavaRefactoring(
                javaContext?.adapter ?: adapter,
                RefactoringRequest(
                    operation = "changeSignature.reorderParameters",
                    symbolId = SymbolId(symbol ?: missing("symbol")),
                    arguments = mapOf(
                        "order" to (opArgs["order"] ?: opArgs["newOrder"] ?: missing("arguments.order")).split(',').joinToString(","),
                        "includeHierarchy" to (opArgs["includeHierarchy"]?.toBooleanStrictOrNull() ?: false).toString(),
                        "acceptExternalConsumerRisk" to (opArgs["acceptExternalConsumerRisk"]?.toBooleanStrictOrNull() ?: false).toString(),
                    ),
                    snapshot = snap,
                ),
            )
            "changeSignature.removeParameter", "removeParameter" -> JvmLanguageAdapters.applyJavaRefactoring(
                javaContext?.adapter ?: adapter,
                RefactoringRequest(
                    operation = "changeSignature.removeParameter",
                    symbolId = SymbolId(symbol ?: missing("symbol")),
                    arguments = mapOf(
                        "name" to (opArgs["name"] ?: opArgs["parameterName"] ?: missing("arguments.name")),
                        "includeHierarchy" to (opArgs["includeHierarchy"]?.toBooleanStrictOrNull() ?: false).toString(),
                        "acceptExternalConsumerRisk" to (opArgs["acceptExternalConsumerRisk"]?.toBooleanStrictOrNull() ?: false).toString(),
                    ),
                    snapshot = snap,
                ),
            )
            "moveClass" -> when (val outcome = moveClassDispatcher.preview(
                snap,
                symbol ?: missing("symbol"),
                opArgs["targetPackage"] ?: missing("arguments.targetPackage"),
                moveClassPromotionAttempt(opArgs),
            )) {
                is JavaMoveClassOperationOutcome.Plan -> outcome.preview.plan
                is JavaMoveClassOperationOutcome.Guidance -> return PreviewToolResult.Text(
                    "Non-managed ${outcome.guidance.resultType.name} [guidance.nonManaged].",
                )
                is JavaMoveClassOperationOutcome.LexicalReview ->
                    return PreviewToolResult.LexicalReview(outcome.envelope)
            }
            "movePackage" -> {
                if (languageId != "java") missing("languageId=java")
                JvmLanguageAdapters.applyJavaRefactoring(
                    javaContext?.adapter ?: adapter,
                    RefactoringRequest(
                        operation = "movePackage",
                        arguments = opArgs,
                        snapshot = snap,
                    ),
                )
            }
            "moveSourceRoot" -> {
                val from = Paths.get(opArgs["from"] ?: missing("arguments.from"))
                val to = Paths.get(opArgs["to"] ?: missing("arguments.to"))
                JvmLanguageAdapters.javaRegistry(adapter).applyRefactoring(
                    languageId = "java",
                    request = RefactoringRequest(
                        operation = operation,
                        arguments = mapOf("from" to from.toString(), "to" to to.toString()),
                        snapshot = snap,
                    ),
                )
            }
            JavaMoveAcrossMavenModulesPlanner.OPERATION -> adapter.applyRefactoring(
                RefactoringRequest(operation = operation, arguments = opArgs, snapshot = snap),
            )
            "java.renameMavenModule", "renameMavenModule" -> {
                val oldModuleDir = opArgs["oldModuleDir"] ?: missing("arguments.oldModuleDir")
                val newModuleDir = opArgs["newModuleDir"] ?: missing("arguments.newModuleDir")
                val newArtifactId = opArgs["newArtifactId"]
                JavaRenameMavenModulePlanner().preview(snap, oldModuleDir, newModuleDir, newArtifactId)
            }
            "organizeImports" -> {
                val file = Paths.get(opArgs["file"] ?: symbol ?: missing("arguments.file"))
                if (languageId == "kotlin") {
                    val lease = args.string("semanticLease") ?: missing("semanticLease")
                    val expected = args.string("expectedSnapshotHash") ?: missing("expectedSnapshotHash")
                    if (lease != kotlinSemanticLease || expected != snap.hash) {
                        return PreviewToolResult.Text(
                            "Refused [kotlin.organizeImportsAuthorityStale]: Kotlin organize-imports authority is stale.",
                        )
                    }
                    KotlinOrganizeImportsPlanner(kotlinAdapter).preview(snap, file)
                } else {
                    JvmLanguageAdapters.applyJavaRefactoring(
                        javaContext?.adapter ?: adapter,
                        RefactoringRequest(
                            operation = "organizeImports",
                            arguments = mapOf("file" to file.toString()),
                            snapshot = snap,
                        ),
                    )
                }
            }
            JavaOrderedCleanupProtocol.OPERATION -> JvmLanguageAdapters.javaRegistry(adapter).applyRefactoring(
                languageId = "java",
                request = RefactoringRequest(operation = operation, arguments = opArgs, snapshot = snap),
            )
            "batchCleanup" -> JvmLanguageAdapters.javaRegistry(javaContext?.adapter ?: adapter).applyRefactoring(
                languageId = "java",
                request = RefactoringRequest(operation = operation, arguments = opArgs, snapshot = snap),
            )
            "formatFile" -> {
                val file = opArgs["file"] ?: symbol ?: missing("arguments.file")
                if (languageId == "java") {
                    JvmLanguageAdapters.applyJavaRefactoring(
                        adapter,
                        RefactoringRequest(
                            operation = operation,
                            arguments = mapOf("file" to file),
                            snapshot = snap,
                        ),
                    )
                } else {
                    JavaFormatFilePlanner(adapter).preview(snap, Paths.get(file))
                }
            }
            "safeDelete" -> {
                val target = org.refactorkit.core.SymbolId(symbol ?: missing("symbol"))
                val force = opArgs["force"]?.toBoolean() ?: false
                if (languageId == "java") {
                    JvmLanguageAdapters.previewJavaSafeDelete(javaContext?.adapter ?: adapter, snap, target, force)
                } else {
                    val command = JavaRefactoringPreviewCommand.SafeDelete(target, force)
                    JavaRefactoringPreviewDispatcher().preview(snap, adapter, command)
                }
            }
            else -> throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unknown operation: $operation")
        }

        val retainedPlan = if (javaContext != null && languageId == "java") {
            javaContext.attestPreview(plan) { scanWorkspace(root) }.plan
        } else plan
        val cleanupReview = if (orderedCleanup) JavaOrderedCleanupProtocol.review(retainedPlan, snap, formatterProfile) else null
        if (retainedPlan.status == PatchStatus.PREVIEW) {
            val previewGate = when {
                javaContext != null && languageId == "java" -> javaContext.diagnosticsGate()
                cPreparedPreview != null -> requireNotNull(cPreparedPreview.diagnosticsGate)
                else -> retainedGate
            }
            pendingPlans.insert(retainedPlan.id, PendingPlan(
                retainedPlan, languageId, if (languageId == "kotlin") args.string("semanticLease") else null,
                previewGate, javaContextRequest, formatterProfileSha256 = formatterProfile?.sha256,
            ))
        }
        val previewText = buildString {
            appendLine("Plan ID  : ${retainedPlan.id.value}")
            appendLine("Operation: ${retainedPlan.operation}")
            appendLine("Status   : ${retainedPlan.status}")
            appendLine("Summary  : ${retainedPlan.summary}")
            appendLine("Risk     : ${retainedPlan.riskLevel}")
            appendLine("Evidence : ${retainedPlan.evidence}")
            retainedPlan.refusalCode?.let { appendLine("Refusal  : $it") }
            appendLine("Confidence: ${retainedPlan.confidence}")
            appendLine("Affected : ${retainedPlan.affectedFiles.size} file(s)")
            retainedPlan.affectedFiles.forEach { appendLine("  $it") }
            if (retainedPlan.warnings.isNotEmpty()) {
                appendLine("Warnings:")
                retainedPlan.warnings.forEach { appendLine("  - $it") }
            }
            if (retainedPlan.diagnosticsAfterPreview.isNotEmpty()) {
                appendLine("Post-edit diagnostics:")
                retainedPlan.diagnosticsAfterPreview.forEach { d ->
                    val loc = d.location?.let { " at ${it.path}:${it.range.start.line + 1}" } ?: ""
                    appendLine("  [${d.severity}]${d.code?.let { " (${it})" } ?: ""} ${d.message}$loc")
                }
            }
            if (retainedPlan.status == PatchStatus.REFUSED) appendLine("\nRefused. Do NOT apply.")
            else {
                appendLine("\nTo apply: use tool apply_refactoring with planId=${retainedPlan.id.value}")
                formatterProfile?.let { appendLine("Required formatterProfileSha256: ${it.sha256}") }
            }
        }.trim()
        if (cleanupReview != null) {
            val diff = cleanupReview.getValue("renderedDiff").jsonPrimitive.content
            return PreviewToolResult.StructuredText("$previewText\n\n$diff", cleanupReview)
        }
        return if (languageId == "java" && operation == "safeDelete") {
            val analysis = org.refactorkit.java.JavaSafeDeleteReferenceAnalysis.from(snap)
            PreviewToolResult.StructuredText(
                previewText,
                buildJsonObject { put("referenceAnalysis", safeDeleteReferenceAnalysisJson(analysis)) },
            )
        } else {
            PreviewToolResult.Text(previewText)
        }
    }

    private fun previewToolContent(result: PreviewToolResult): JsonElement = when (result) {
        is PreviewToolResult.Text -> textContent(result.value)
        is PreviewToolResult.StructuredText -> structuredToolContent(result.value, result.structured, isError = false)
        is PreviewToolResult.LexicalReview -> structuredToolContent(
            JavaMoveClassLexicalFallbackReviewJsonProjection.render(result.envelope, pretty = false),
            JavaMoveClassLexicalFallbackReviewJsonProjection.toJson(result.envelope),
            isError = false,
        )
    }

    private fun toolApplyRefactoringContent(args: JsonObject): JsonElement =
        when (val identity = RefactoringApplyIdentity.parse(args)) {
            is RefactoringApplyIdentity.OperationCorrelation -> {
                val operationId = identity.operationId
                val envelope = moveClassDispatcher.findLexicalReview(operationId)
                    ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Operation not found: $operationId")
                structuredToolContent(
                    "Apply refused [${envelope.blockerCode}]: lexical fallback review is non-managed.",
                    JavaMoveClassLexicalFallbackReviewJsonProjection.refusalData(envelope),
                    isError = true,
                )
            }
            is RefactoringApplyIdentity.ManagedPlan ->
                textContent(toolApplyRefactoring(args, identity.planId))
        }

    private fun toolApplyRefactoring(args: JsonObject, planId: PlanId): String {
        val pending = pendingPlans.lookup(planId)
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Plan not found: ${planId.value}")
        val plan = pending.plan
        JavaFormatterProfileProtocol.approvalError(pending.formatterProfileSha256, args.string("formatterProfileSha256"))?.let { failure ->
            pendingPlans.remove(planId)
            throw failure
        }
        if (pending.languageId == "java" && plan.operation == "safeDelete") {
            pendingPlans.remove(planId)
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_VALIDATION_FAILED,
                JavaSafeDeleteManagedApplyPolicy.REFUSAL_MESSAGE,
                buildJsonObject { put("refusalCode", JavaSafeDeleteManagedApplyPolicy.REFUSAL_CODE) },
            )
        }
        if (pending.languageId == "java") {
            val capability = org.refactorkit.java.JavaAdapterRegistration.capability(plan.operation)
            if (capability != null && capability.mutationAuthority != org.refactorkit.core.MutationAuthority.MANAGED_STABLE) {
                pendingPlans.remove(planId)
                val refusalCode = if (capability.mutationAuthority == org.refactorkit.core.MutationAuthority.PROPOSAL_ONLY) {
                    "java.refactoring.proposalOnly"
                } else {
                    "java.refactoring.notManaged"
                }
                throw JsonRpcException(
                    JsonRpcErrorCodes.PLAN_VALIDATION_FAILED,
                    "${plan.operation} is preview-only and cannot be applied as a managed Java refactoring",
                    buildJsonObject { put("refusalCode", refusalCode) },
                )
            }
        }
        if (pending.languageId == "kotlin") {
            val lease = args.string("semanticLease") ?: missing("semanticLease")
            if (lease != pending.semanticLease || lease != kotlinSemanticLease) {
                pendingPlans.remove(planId)
                return "Apply refused [kotlin.renameAuthorityStale]: Kotlin semantic lease is stale."
            }
        }
        val root = workspaceRoot ?: throw JsonRpcException(JsonRpcErrorCodes.PROJECT_NOT_OPEN, "No project open")
        val current = scanWorkspace(root)
        val applyDiagnosticsGate = if (pending.javaContextRequest != null) {
            val request = args["javaContext"]?.let(::parseJavaContextRequest)
            if (request == null && plan.operation != JavaOrderedCleanupProtocol.OPERATION) throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS, "SDK-bound preview requires javaContext at apply",
            )
            try {
                org.refactorkit.java.JavaBoundContext.validateApply(plan, request) { current }
            } catch (failure: JavaContextAuthorityException) {
                if (plan.operation != JavaOrderedCleanupProtocol.OPERATION) throw failure
                pendingPlans.remove(planId)
                throw JsonRpcException(
                    JsonRpcErrorCodes.PLAN_VALIDATION_FAILED, failure.message.orEmpty(),
                    buildJsonObject { put("refusalCode", failure.code) },
                )
            }
            pending.diagnosticsGate ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_VALIDATION_FAILED, "SDK-bound preview has no retained diagnostics authority",
            )
        } else ManagedApplyDiagnosticsGateSelector.select(
            plan = plan,
            languageId = pending.languageId,
            javaAdapter = adapter,
            kotlinAdapter = kotlinAdapter,
            externalGateResolver = { languageId -> pending.diagnosticsGate ?: requireSemanticAdapter(languageId).diagnosticsGate() },
        )
        return when (val result = PatchEngine(root).apply(
            plan,
            current,
            ApplyAuthorization.explicit("mcp-tool"),
            applyDiagnosticsGate,
        )) {
            is ApplyResult.Applied -> {
                pendingPlans.remove(planId)
                // Refresh snapshot and close sessions bound to the pre-apply image.
                refreshStoredSnapshot(root)
                closeSemanticAdapters()
                moveClassDispatcher.clearLexicalReviewAudit()
                "Applied successfully.\nTransaction ID: ${result.transaction.id.value}\nTo rollback: use tool rollback_refactoring with transactionId=${result.transaction.id.value}"
            }
            is ApplyResult.Refused -> {
                val code = JsonRpcErrorCodes.applyRefusalCode(result.diagnostics)
                "Apply refused [$code]: ${result.diagnostics.joinToString("; ") { it.message }}"
            }
        }
    }

    private fun toolRollbackRefactoring(args: JsonObject): String {
        val txId = args.string("transactionId") ?: missing("transactionId")
        val root = workspaceRoot ?: throw JsonRpcException(JsonRpcErrorCodes.PROJECT_NOT_OPEN, "No project open")
        val javaContextRequest = args["javaContext"]?.let(::parseJavaContextRequest)
        val mode = if (args["force"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true) {
            RollbackMode.FORCE
        } else RollbackMode.NORMAL
        val log = TransactionLog(root.resolve(".refactorkit/transactions"))
        val outcome = ManagedRollbackExecutor(log, PatchEngine(root), rollbackCall = { engine, transaction, rollbackMode ->
            engine.rollback(transaction, rollbackMode) { record ->
                org.refactorkit.java.JavaBoundContext.rollbackAuthority(
                    record,
                    javaContextRequest?.copy(expectedSnapshotHash = requireNotNull(record.postSnapshotHash)),
                ) { scanWorkspace(root) }
            }
        }).execute(
            txId,
            RollbackLookupVisibility.JOURNAL_RECORD,
            mode,
            RollbackPreflightGuard<Nothing> { RollbackPreflightDecision.Allow },
        )
        return when (outcome) {
            is ManagedRollbackOutcome.InvalidTransactionId -> "Invalid transaction ID: $txId"
            is ManagedRollbackOutcome.TransactionNotFound -> "Transaction not found: $txId"
            is ManagedRollbackOutcome.JournalLookupFailed -> throw outcome.failure
            is ManagedRollbackOutcome.PreflightRejected ->
                error("Allow rollback preflight guard unexpectedly rejected")
            is ManagedRollbackOutcome.RollbackCallJournalFailed -> throw outcome.failure
            is ManagedRollbackOutcome.RolledBack -> {
                refreshStoredSnapshot(root)
                moveClassDispatcher.clearLexicalReviewAudit()
                "${if (mode == RollbackMode.FORCE) "Force rolled back" else "Rolled back"} transaction $txId."
            }
            is ManagedRollbackOutcome.Refused -> {
                val code = JsonRpcErrorCodes.rollbackRefusalCode(outcome.diagnostics)
                "Rollback refused [$code]: ${outcome.diagnostics.joinToString("; ") { it.message }}"
            }
        }
    }

    private fun toolImportExternalJavaClass(args: JsonObject): String {
        val code = args.string("code") ?: missing("code")
        val targetPackage = args.string("targetPackage") ?: missing("targetPackage")
        val licensePolicy = when (args.string("licensePolicy")) {
            "block-unknown" -> LicensePolicy.BLOCK_UNKNOWN
            "allow" -> LicensePolicy.ALLOW
            else -> LicensePolicy.WARN
        }
        val snap = requireSnapshot()
        val plan = ExternalJavaClassImporter().preview(ImportRequest(
            code = code,
            targetPackage = targetPackage,
            sourceUrl = args.string("sourceUrl"),
            sourceKind = SourceKind.LLM,
            licensePolicy = licensePolicy,
            snapshot = snap,
        ))

        pendingPlans.insert(plan.id, PendingPlan(plan))
        return buildString {
            appendLine("Plan ID  : ${plan.id.value}")
            appendLine("Status   : ${plan.status}")
            appendLine("Summary  : ${plan.summary}")
            appendLine("Risk     : ${plan.riskLevel}")
            appendLine("Evidence : ${plan.evidence}")
            appendLine("Confidence: ${plan.confidence}")
            appendLine("Affected : ${plan.affectedFiles.size} file(s)")
            plan.affectedFiles.forEach { appendLine("  $it") }
            if (plan.warnings.isNotEmpty()) {
                appendLine("Warnings:")
                plan.warnings.forEach { appendLine("  - $it") }
            }
            if (plan.status == PatchStatus.REFUSED) appendLine("\nRefused. Do NOT apply.")
            else appendLine("\nTo apply: use tool apply_refactoring with planId=${plan.id.value}")
        }.trim()
    }

    private fun toolGenerateContextBundle(args: JsonObject): String {
        val snap = requireSnapshot()
        val query = args.string("query") ?: ""
        val maxSymbols = args.string("maxSymbols")?.toIntOrNull() ?: 50
        val includeSnippets = args.string("includeSnippets")?.toBooleanStrictOrNull() ?: true
        val context = javaSnapshotContext.collect(snap, query, maxSymbols)
        return buildString {
            appendLine("## Project")
            appendLine("Root: ${snap.workspace.root}")
            appendLine("Files: ${snap.files.size}")
            appendLine("Modules: ${snap.modules.joinToString { it.name }}")
            appendLine("Build files: ${context.buildDescriptors.joinToString().ifBlank { "none detected" }}")
            appendLine()
            appendLine("## Symbols (${context.symbols.size}/${context.totalSymbols})")
            context.symbols.forEach { sym ->
                appendLine("${sym.kind} ${sym.id.value} at ${sym.location.path}:${sym.location.range.start.line + 1}")
                if (includeSnippets) snippetFor(snap, sym.location.path, sym.location.range.start.line)?.let { snippet ->
                    appendLine("```java")
                    appendLine(snippet)
                    appendLine("```")
                }
            }
            context.references?.let { refs ->
                appendLine()
                appendLine("## References (${refs.size}${if (refs.size == 25) "+" else ""})")
                refs.forEach { appendLine("${it.location.path}:${it.location.range.start.line + 1}") }
            }
            appendLine()
            if (context.diagnostics.isNotEmpty()) {
                appendLine("## Diagnostics")
                context.diagnostics.forEach { appendLine("[${it.severity}] ${it.message}") }
            } else {
                appendLine("## Diagnostics: none")
            }
        }.trim()
    }

    // ── resources ─────────────────────────────────────────────────────────────

    private fun resourcesList(): JsonElement = buildJsonObject {
        val snap = snapshot
        put("resources", buildJsonArray {
            add(resource("project://summary", "Project Summary"))
            add(resource("project://symbols", "Symbol Index"))
            add(resource("project://dependencies", "Project Dependencies / Build Files"))
            add(resource("diagnostics://latest", "Latest Diagnostics"))
            if (snap != null) {
                val index = checkNotNull(JvmLanguageAdapters.registry(adapter, kotlinAdapter).snapshotIndex("java", snap))
                index.symbols.take(200).forEach { sym ->
                    add(resource("symbol://${sym.id.value}", "Symbol ${sym.id.value}"))
                }
                snap.files.filter { it.languageId == "java" }.take(200).forEach { file ->
                    add(resource(snap.workspace.root.resolve(file.path).toUri().toString(), "File ${file.path}"))
                }
            }
        })
    }

    private fun resourcesTemplatesList(): JsonElement = buildJsonObject {
        put("resourceTemplates", buildJsonArray {
            add(buildJsonObject {
                put("uriTemplate", "symbol://{fullyQualifiedName}")
                put("name", "Java Symbol")
                put("description", "Definition and references for a Java symbol in the open project.")
                put("mimeType", "text/plain")
            })
            add(buildJsonObject {
                put("uriTemplate", "file://{absolutePathWithinWorkspace}")
                put("name", "Workspace File")
                put("description", "Read a file that belongs to the currently scanned workspace snapshot.")
                put("mimeType", "text/plain")
            })
        })
    }

    private fun resourcesRead(params: JsonObject?): JsonElement {
        val uri = params?.string("uri") ?: missing("uri")
        val content = when {
            uri == "project://summary" -> toolProjectSummary()
            uri == "project://symbols" -> toolSymbolSearch(JsonObject(emptyMap()))
            uri == "project://dependencies" -> projectDependencies()
            uri == "diagnostics://latest" -> toolDiagnostics()
            uri.startsWith("symbol://") -> readSymbolResource(uri)
            uri.startsWith("file://") -> readFile(uri)
            else -> "Unknown resource: $uri"
        }
        return buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject { put("uri", uri); put("mimeType", "text/plain"); put("text", content) })
            })
        }
    }

    private fun readSymbolResource(uri: String): String {
        val snap = requireSnapshot()
        val symbolId = URLDecoder.decode(uri.removePrefix("symbol://"), "UTF-8")
        val registry = JvmLanguageAdapters.registry(adapter, kotlinAdapter)
        val sym = checkNotNull(registry.scopedSymbolQueries("java", "definition"))
            .findSymbol(snap, org.refactorkit.core.SymbolId(symbolId))
            ?: return "Symbol not found: $symbolId"
        val refs = checkNotNull(registry.scopedSymbolQueries("java", "references")).findReferences(snap, sym.id)
        return buildString {
            appendLine("${sym.kind} ${sym.id.value}")
            appendLine("Definition: ${sym.location.path}:${sym.location.range.start.line + 1}:${sym.location.range.start.character + 1}")
            snippetFor(snap, sym.location.path, sym.location.range.start.line)?.let {
                appendLine()
                appendLine("```java")
                appendLine(it)
                appendLine("```")
            }
            appendLine()
            appendLine("References: ${refs.size}")
            refs.take(100).forEach { appendLine("  ${it.location.path}:${it.location.range.start.line + 1}:${it.location.range.start.character + 1}") }
        }.trim()
    }

    private fun readFile(uri: String): String {
        val snap = requireSnapshot()
        return try {
            val root = snap.workspace.root.toAbsolutePath().normalize()
            val path = Paths.get(URI(uri)).toAbsolutePath().normalize()
            if (!path.startsWith(root)) return "Access denied: file is outside the workspace root."
            val rel = root.relativize(path)
            val file = snap.files.find { it.path.normalize() == rel }
                ?: return "Access denied: file is not part of the scanned workspace snapshot."
            file.content
        } catch (e: Exception) {
            "Error reading file: ${e.message}"
        }
    }

    // ── prompts ───────────────────────────────────────────────────────────────

    private fun promptsList(): JsonElement = buildJsonObject {
        put("prompts", buildJsonArray {
            add(buildJsonObject { put("name", "refactor_safely"); put("description", "Perform a safe, previewable refactoring.") })
            add(buildJsonObject { put("name", "import_external_class_safely"); put("description", "Import an external Java class safely.") })
            add(buildJsonObject { put("name", "explain_patch"); put("description", "Explain a patch plan in detail.") })
            add(buildJsonObject { put("name", "generate_tests_for_refactor"); put("description", "Plan tests that validate a previewed or applied refactoring.") })
        })
    }

    private fun promptsGet(params: JsonObject?): JsonElement {
        val name = params?.string("name") ?: missing("name")
        val text = when (name) {
            "refactor_safely" -> "Use RefactorKit tools to perform a safe, previewable, rollbackable refactoring.\n1. Call project_scan.\n2. Call symbol_search to locate the target.\n3. Call preview_refactoring.\n4. Inspect the plan, affected files, and warnings.\n5. Call apply_refactoring only if the plan is safe and the risk level is acceptable.\n6. If apply causes issues, call rollback_refactoring."
            "import_external_class_safely" -> "When importing external Java code:\n1. Record the source URL and license.\n2. Parse the code.\n3. Detect top-level types.\n4. Determine target package.\n5. Preview the import as a patch.\n6. Apply only after confirming no naming conflicts and acceptable license."
            "explain_patch" -> "Examine the plan: id, operation, summary, affectedFiles, warnings, riskLevel, confidence. Explain what will change and why, and identify any risks."
            "generate_tests_for_refactor" -> "Generate tests for a RefactorKit refactoring safely. Use project_scan, inspect symbol_definition and symbol_references, preview_refactoring, then propose unit/golden/integration tests that verify affected files, diagnostics, rollback, and no unrelated edits. Do not apply changes unless explicitly requested."
            else -> "Unknown prompt: $name"
        }
        return buildJsonObject {
            put("description", name)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonObject { put("type", "text"); put("text", text) })
                })
            })
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private fun textContent(text: String): JsonElement = structuredToolContent(
        text,
        structured = null,
        isError = false,
    )

    private fun toolErrorContent(failure: Throwable): JsonElement = buildJsonObject {
        put("content", buildJsonArray {
            add(buildJsonObject { put("type", "text"); put("text", "Error: ${failure.message}") })
        })
        put("isError", true)
        if (failure is JsonRpcException) put("structuredContent", buildJsonObject {
            put("error", buildJsonObject {
                put("code", failure.code); put("message", failure.message)
                failure.data?.let { put("data", it) }
            })
        })
    }

    private fun structuredToolContent(
        text: String,
        structured: JsonObject?,
        isError: Boolean,
    ): JsonElement = buildJsonObject {
        put("content", buildJsonArray {
            add(buildJsonObject { put("type", "text"); put("text", text) })
        })
        structured?.let { put("structuredContent", it) }
        put("isError", isError)
    }

    private fun safeDeleteReferenceAnalysisJson(
        analysis: org.refactorkit.java.JavaSafeDeleteReferenceAnalysis,
    ): JsonObject = buildJsonObject {
        put("schemaVersion", analysis.schemaVersion)
        put("operation", analysis.operation)
        put("scope", analysis.scope)
        put("status", analysis.status.wire)
        if (analysis.inputCount == null) {
            put("inputCount", kotlinx.serialization.json.JsonNull)
        } else {
            put("inputCount", analysis.inputCount)
        }
        if (analysis.verifiedBytes == null) {
            put("verifiedBytes", kotlinx.serialization.json.JsonNull)
        } else {
            put("verifiedBytes", analysis.verifiedBytes)
        }
        put("snapshotHash", analysis.snapshotHash)
        put("managedApplyAuthority", analysis.managedApplyAuthority)
        put("completeProject", analysis.completeProject)
        put("referenceClosure", "incomplete")
    }

    private fun tool(
        name: String,
        description: String,
        required: List<String>,
        props: Map<String, String>,
        exactlyOneOf: List<String> = emptyList(),
        propertySchemas: Map<String, JsonObject> = emptyMap(),
    ): JsonElement = buildJsonObject {
            put("name", name)
            put("description", description)
            put("inputSchema", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    props.forEach { (k, v) ->
                        val type = v.substringBefore(":", "string").trim().takeIf { it in JSON_SCHEMA_TYPES } ?: "string"
                        val descriptionText = v.substringAfter(":", v).trim()
                        put(k, buildJsonObject { put("type", type); put("description", descriptionText) })
                    }
                    propertySchemas.forEach { (key, schema) -> put(key, schema) }
                })
                put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
                if (exactlyOneOf.isNotEmpty()) {
                    put("oneOf", buildJsonArray {
                        exactlyOneOf.forEach { field ->
                            add(buildJsonObject {
                                put("required", buildJsonArray { add(JsonPrimitive(field)) })
                            })
                        }
                    })
                }
            })
        }

    private fun resource(uri: String, name: String): JsonObject = buildJsonObject {
        put("uri", uri)
        put("name", name)
        put("mimeType", "text/plain")
    }

    private fun projectDependencies(): String {
        val snap = requireSnapshot()
        return buildString {
            appendLine("Project: ${snap.workspace.root}")
            appendLine("Modules:")
            snap.modules.forEach { module ->
                appendLine("  - ${module.name}")
                appendLine("    root: ${module.root}")
                appendLine("    sourceRoots: ${module.sourceRoots.joinToString().ifBlank { "none" }}")
            }
            appendLine("Build files:")
            javaSnapshotContext.buildDescriptors(snap).forEach { appendLine("  - $it") }
        }.trim()
    }

    private fun snippetFor(snap: ProjectSnapshot, path: Path, line: Int, radius: Int = 2): String? {
        val file = snap.files.find { it.path == path } ?: return null
        val lines = file.content.lines()
        if (line !in lines.indices) return null
        val start = (line - radius).coerceAtLeast(0)
        val end = (line + radius).coerceAtMost(lines.lastIndex)
        return (start..end).joinToString("\n") { idx ->
            val marker = if (idx == line) ">" else " "
            "$marker ${idx + 1}: ${lines[idx]}"
        }
    }

    private fun refreshStoredSnapshot(root: Path) {
        val current = snapshot
        snapshot = if (current == null) scanWorkspace(root)
        else WorkspaceRefreshCoordinator.refresh(current) { scanWorkspace(root) }.snapshot
    }

    private inline fun <T> withSourceCaptureRefusal(action: () -> T): T = try {
        action()
    } catch (failure: OwnedSourceCaptureException) {
        throw JsonRpcException(JsonRpcErrorCodes.PLAN_REFUSED,
            "workspace.sourceCapture.unavailable: ${failure.code.name}", buildJsonObject {
                put("refusalCode", "workspace.sourceCapture.unavailable")
                put("sourceCaptureFailure", failure.code.name)
            })
    }

    private fun scanWorkspace(root: Path): ProjectSnapshot = withSourceCaptureRefusal {
        val currentKotlinToolchain = kotlinToolchain
        val snapshot = WorkspaceSnapshotComposer().composeInventoryFirst(
            root = root,
            authoritativeBaseScanner = scanner::scan,
            sourceInventoryScanner = GenericProjectScanner(SCRIPT_EXTENSIONS)::scan,
            conditionalEvidenceAttacher = { snapshot -> TypeScriptBuildModelIntegration.attach(snapshot) },
            finalEvidenceAttacher = currentKotlinToolchain?.let { toolchain ->
                { snapshot: ProjectSnapshot -> KotlinJvmBuildModelIntegration.attach(snapshot, toolchain) }
            },
        )
        CFormattingStyleSnapshot.captureForSources(CCompilationSnapshotCapture.capture(CMakeManifestCapture.capture(snapshot)))
    }

    private fun closeSemanticAdapters() {
        semanticAdapters.values.forEach { runCatching { it.close() } }
        semanticAdapters.clear()
        semanticLeases.clear()
        kotlinAdapter = KotlinLanguageAdapter()
        kotlinToolchain = null
        kotlinSemanticLease = null
    }

    private fun snapshotSymbolQueries(languageId: String, operation: String): SnapshotSymbolQueries {
        val activeRegistrations = semanticAdapters.map { (id, adapter) ->
            RegisteredLanguageAdapter(TypeScriptSemanticAdapter.descriptor(id), adapter)
        }
        val registry = JvmLanguageAdapters.registry(adapter, kotlinAdapter).withAdapters(activeRegistrations)
        return registry.scopedSymbolQueries(languageId, operation)
            ?: throw unavailableSemanticAdapter(languageId)
    }

    private fun requireSemanticAdapter(languageId: String): TypeScriptSemanticAdapter =
        semanticAdapters[languageId] ?: throw unavailableSemanticAdapter(languageId)

    private fun unavailableSemanticAdapter(languageId: String) = JsonRpcException(
        JsonRpcErrorCodes.INVALID_PARAMS,
        "Semantic adapter for $languageId is not started; call typescript_semantic_start",
    )

    private fun validKotlinMutationAuthority(params: JsonObject, current: ProjectSnapshot): Boolean =
        params.string("semanticLease") == kotlinSemanticLease &&
            params.string("expectedSnapshotHash") == current.hash

    private fun parseJavaContextRequest(value: JsonElement): org.refactorkit.java.JavaProjectContextRequest {
        val context = value as? JsonObject
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "javaContext must be an object")
        if (context.keys != setOf("expectedSnapshotHash", "expectedContextHash", "sdkHome")) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS,
                "javaContext requires exactly expectedSnapshotHash, expectedContextHash, and sdkHome")
        }
        fun field(name: String): String = context.string(name)
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "javaContext.$name must be a string")
        val sdkHome = try { Paths.get(field("sdkHome")) } catch (_: Exception) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "javaContext.sdkHome must be an absolute JDK path")
        }
        if (!sdkHome.isAbsolute) throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS, "javaContext.sdkHome must be an absolute JDK path",
        )
        return try {
            org.refactorkit.java.JavaProjectContextRequest(
                expectedSnapshotHash = field("expectedSnapshotHash"),
                sdkHome = sdkHome,
                expectedContextHash = field("expectedContextHash"),
            )
        } catch (failure: IllegalArgumentException) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid javaContext: ${failure.message}")
        }
    }

    private fun requireSnapshot(): ProjectSnapshot =
        snapshot ?: throw JsonRpcException(JsonRpcErrorCodes.PROJECT_NOT_OPEN, "No project open. Call project_scan first.")

    private fun missing(field: String): Nothing =
        throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing required field: $field")

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.content
    private fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    override fun close() {
        closeSemanticAdapters()
        pendingPlans.clear()
        moveClassDispatcher.clearLexicalReviewAudit()
        snapshot = null
        workspaceRoot = null
    }

    private sealed interface PreviewToolResult {
        data class Text(val value: String) : PreviewToolResult
        data class StructuredText(val value: String, val structured: JsonObject) : PreviewToolResult
        data class LexicalReview(
            val envelope: JavaMoveClassLexicalFallbackReviewEnvelope,
        ) : PreviewToolResult
    }

    private data class PendingPlan(
        val plan: PatchPlan,
        val languageId: String = "java",
        val semanticLease: String? = null,
        val diagnosticsGate: DiagnosticsGate? = null,
        val javaContextRequest: org.refactorkit.java.JavaProjectContextRequest? = null,
        val formatterProfileSha256: String? = null,
    )

    companion object {
        private val SCRIPT_EXTENSIONS = mapOf(
            "ts" to "typescript", "tsx" to "typescript",
            "js" to "javascript", "jsx" to "javascript",
            // C is the admitted 0.8.0 language: its sources/headers must enter the
            // MCP workspace inventory so C previews run against the real snapshot.
            "c" to "c", "h" to "c",
        )
        private val JSON_SCHEMA_TYPES = setOf("string", "number", "integer", "boolean", "object", "array")
    }
}
