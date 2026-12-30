package org.refactorkit.daemon

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.refactorkit.clojure.ClojureLspSemanticClient
import org.refactorkit.clojure.ClojureToolchain
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.StdioLspClient
import org.refactorkit.cpp.CLanguageStandards
import org.refactorkit.cpp.CppSemanticClient
import org.refactorkit.cpp.CppToolchain
import org.refactorkit.csharp.CSharpLspSemanticClient
import org.refactorkit.csharp.CSharpToolchain
import org.refactorkit.go.GoToolchain
import org.refactorkit.go.GoplsSemanticClient
import org.refactorkit.groovy.GroovyAstSemanticClient
import org.refactorkit.groovy.GroovyToolchain
import org.refactorkit.python.PyrightSemanticClient
import org.refactorkit.python.PythonToolchain
import org.refactorkit.rust.RustAnalyzerSemanticClient
import org.refactorkit.rust.RustToolchain
import org.refactorkit.scala.ScalaMetalsSemanticClient
import org.refactorkit.scala.ScalaToolchain
import org.refactorkit.swift.SourceKitLspSemanticClient
import org.refactorkit.swift.SwiftToolchain
import org.refactorkit.typescript.TypeScriptAutoToolchain
import org.refactorkit.typescript.TypeScriptLanguageServiceClient
import org.refactorkit.enterprise.EnterpriseWorkspaceClient
import org.refactorkit.web.WebFrameworkComponentAnalyzer
import org.refactorkit.web.WebWorkspaceSemanticClient
import java.io.Closeable
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Unified read-only JSON-RPC handler for multi-language LSP navigation, symbols,
 * live editor assistance (`hover`, `completion`, `signatureHelp`, `codeActions`),
 * and in-memory unsaved editor overlays (`unsavedContent` / `unsavedOverlays`).
 *
 * Unsaved editor overlays are synchronized purely in memory over LSP
 * `textDocument/didOpen` and `textDocument/didChange`; workspace files on disk
 * are never modified by these read-only queries.
 */
internal object DaemonLanguageNavigationHandler {
    private const val MAX_LSP_OPEN_FILES = 256
    private const val MAX_PREVIEW_CHARS = 200
    private const val MAX_PREVIEW_FILE_BYTES = 1_048_576L
    private const val MAX_SYMBOL_QUERY_CHARS = 256
    private const val MAX_OVERLAY_FILES = 16
    private const val MAX_OVERLAY_FILE_BYTES = 2 * 1024 * 1024
    private const val MAX_TOTAL_OVERLAY_BYTES = 4 * 1024 * 1024
    private val CLOJURE_EXTENSIONS = setOf(".clj", ".cljs", ".cljc", ".edn")

    private enum class NavigationKind { DEFINITION, TYPE_DEFINITION, IMPLEMENTATION, REFERENCES }

    internal interface SemanticOps : Closeable {
        val provider: String
        val retryAttempts: Int
        val retrySleepMs: Long
        var warmedUp: Boolean
        fun isAlive(): Boolean
        fun syncDocument(relativePath: Path, content: String)
        fun definition(relativePath: Path, position: SourcePosition): List<SourceLocation>
        fun typeDefinition(relativePath: Path, position: SourcePosition): List<SourceLocation>
        fun implementation(relativePath: Path, position: SourcePosition): List<SourceLocation>
        fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean): List<SourceLocation>
        fun callHierarchy(
            relativePath: Path,
            position: SourcePosition,
            direction: String,
        ): StdioLspClient.LspCallHierarchyResult
        fun documentSymbols(relativePath: Path): List<StdioLspClient.LspDocumentSymbol>
        fun workspaceSymbols(query: String): List<StdioLspClient.LspWorkspaceSymbol>
        fun hover(relativePath: Path, position: SourcePosition): StdioLspClient.LspHoverResult?
        fun completion(
            relativePath: Path,
            position: SourcePosition,
            triggerCharacter: String?,
        ): StdioLspClient.LspCompletionResult
        fun signatureHelp(
            relativePath: Path,
            position: SourcePosition,
            triggerCharacter: String?,
        ): StdioLspClient.LspSignatureHelpResult?
        fun codeActions(
            relativePath: Path,
            range: SourceRange,
            diagnostics: List<StdioLspClient.LspDiagnosticInput>,
            only: List<String>? = null,
        ): List<StdioLspClient.LspCodeAction>
    }

    /**
     * Workspace-scoped cache of warm LSP sessions owned by one `DaemonSession`
     * and closed whenever the project changes or the daemon exits.
     */
    internal class LspSessionPool : Closeable {
        private val lock = Any()
        private var boundRoot: Path? = null
        private val clients = LinkedHashMap<String, SemanticOps>()

        fun <T> withSession(
            workspaceRoot: Path,
            cacheKey: String,
            create: () -> SemanticOps,
            block: (SemanticOps) -> T,
        ): T {
            val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
            val ops = synchronized(lock) {
                if (boundRoot != null && boundRoot != normalizedRoot) {
                    closeAllLocked()
                }
                boundRoot = normalizedRoot
                val existing = clients[cacheKey]
                if (existing != null && existing.isAlive()) {
                    existing
                } else {
                    if (existing != null) {
                        clients.remove(cacheKey)
                        runCatching { existing.close() }
                    }
                    val created = create()
                    clients[cacheKey] = created
                    created
                }
            }
            return try {
                block(ops)
            } catch (ex: Exception) {
                if (ex is IOException || !ops.isAlive()) {
                    synchronized(lock) {
                        if (clients[cacheKey] === ops) {
                            clients.remove(cacheKey)
                        }
                    }
                    runCatching { ops.close() }
                }
                throw ex
            }
        }

        override fun close() {
            synchronized(lock) {
                closeAllLocked()
                boundRoot = null
            }
        }

        private fun closeAllLocked() {
            val toClose = clients.values.toList()
            clients.clear()
            for (client in toClose) {
                runCatching { client.close() }
            }
        }
    }

    fun definition(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: LspSessionPool? = null,
    ): JsonElement = queryLocations(snapshot, params, NavigationKind.DEFINITION, pool)

    fun typeDefinition(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: LspSessionPool? = null,
    ): JsonElement = queryLocations(snapshot, params, NavigationKind.TYPE_DEFINITION, pool)

    fun implementation(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: LspSessionPool? = null,
    ): JsonElement = queryLocations(snapshot, params, NavigationKind.IMPLEMENTATION, pool)

    fun references(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: LspSessionPool? = null,
    ): JsonElement = queryLocations(snapshot, params, NavigationKind.REFERENCES, pool)

    fun callHierarchy(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: LspSessionPool? = null,
    ): JsonElement {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = p.requiredString("languageId").trim().lowercase()
        val fileParam = p.requiredString("file")
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val direction = when (val raw = p.stringOrNull("direction")?.trim()?.lowercase()) {
            null, "both" -> "both"
            "incoming", "outgoing" -> raw
            else -> throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unsupported callHierarchy direction: $raw")
        }
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val overlays = parseOverlays(snapshot, p, fileParam)
        val targetPath = resolveTargetPath(snapshot, fileParam, overlays)
        val position = SourcePosition(line, character)

        return withSemanticOps(pool, languageId, snapshot, targetPath, overlays, explicitStandard) { ops ->
            val attempts = if (ops.warmedUp) 2 else minOf(ops.retryAttempts, 10)
            var result = StdioLspClient.LspCallHierarchyResult(null, emptyList(), emptyList())
            for (attempt in 0 until attempts) {
                result = runCatching { ops.callHierarchy(targetPath, position, direction) }
                    .getOrDefault(StdioLspClient.LspCallHierarchyResult(null, emptyList(), emptyList()))
                if (result.target != null) break
                if (attempt + 1 < attempts) Thread.sleep(ops.retrySleepMs)
            }
            if (result.target != null) ops.warmedUp = true
            buildJsonObject {
                put("languageId", languageId)
                put("provider", ops.provider)
                put("target", result.target?.let(::renderCallHierarchyNode) ?: JsonNull)
                put(
                    "incoming",
                    buildJsonArray {
                        for (edge in result.incoming) add(renderCallHierarchyEdge(edge))
                    },
                )
                put(
                    "outgoing",
                    buildJsonArray {
                        for (edge in result.outgoing) add(renderCallHierarchyEdge(edge))
                    },
                )
            }
        }
    }

    fun documentSymbols(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: LspSessionPool? = null,
    ): JsonElement {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = p.requiredString("languageId").trim().lowercase()
        val fileParam = p.requiredString("file")
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val overlays = parseOverlays(snapshot, p, fileParam)
        val targetPath = resolveTargetPath(snapshot, fileParam, overlays)

        return withSemanticOps(pool, languageId, snapshot, targetPath, overlays, explicitStandard) { ops ->
            val attempts = if (ops.warmedUp) 2 else ops.retryAttempts
            val symbols = retryIfEmpty(attempts, ops.retrySleepMs) {
                ops.documentSymbols(targetPath)
            }
            if (symbols.isNotEmpty()) ops.warmedUp = true
            buildJsonObject {
                put("languageId", languageId)
                put("provider", ops.provider)
                put("file", ProtocolPath.serialize(targetPath))
                put("symbols", renderDocumentSymbols(symbols))
            }
        }
    }

    fun workspaceSymbols(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: LspSessionPool? = null,
    ): JsonElement {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = p.requiredString("languageId").trim().lowercase()
        val query = (p.stringOrNull("query") ?: "").trim()
        if (query.length > MAX_SYMBOL_QUERY_CHARS || query.contains('\u0000')) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid workspace symbol query")
        }
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val overlays = parseOverlays(snapshot, p, primaryFile = null)

        return withSemanticOps(pool, languageId, snapshot, targetPath = null, overlays = overlays, explicitStandard = explicitStandard) { ops ->
            val symbols = if (query.isEmpty()) {
                emptyList()
            } else {
                val attempts = if (ops.warmedUp) 2 else minOf(ops.retryAttempts, 10)
                retryIfEmpty(attempts, ops.retrySleepMs) {
                    ops.workspaceSymbols(query)
                }
            }
            if (symbols.isNotEmpty()) ops.warmedUp = true
            buildJsonObject {
                put("languageId", languageId)
                put("provider", ops.provider)
                put("symbols", renderWorkspaceSymbols(symbols))
            }
        }
    }

    fun hover(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: LspSessionPool? = null,
    ): JsonElement {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = p.requiredString("languageId").trim().lowercase()
        val fileParam = p.requiredString("file")
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val overlays = parseOverlays(snapshot, p, fileParam)
        val targetPath = resolveTargetPath(snapshot, fileParam, overlays)
        val position = SourcePosition(line, character)

        return withSemanticOps(pool, languageId, snapshot, targetPath, overlays, explicitStandard) { ops ->
            val attempts = if (ops.warmedUp) 1 else minOf(ops.retryAttempts, 8)
            var hoverRes: StdioLspClient.LspHoverResult? = null
            for (attempt in 0 until attempts) {
                hoverRes = runCatching { ops.hover(targetPath, position) }.getOrNull()
                if (hoverRes != null) break
                if (attempt + 1 < attempts) Thread.sleep(ops.retrySleepMs)
            }
            if (hoverRes != null) ops.warmedUp = true
            buildJsonObject {
                put("languageId", languageId)
                put("provider", ops.provider)
                put(
                    "hover",
                    if (hoverRes == null) {
                        JsonNull
                    } else {
                        buildJsonObject {
                            put("markdown", hoverRes.markdown)
                            put("range", hoverRes.range?.let(::renderRange) ?: JsonNull)
                        }
                    },
                )
            }
        }
    }

    fun completion(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: LspSessionPool? = null,
    ): JsonElement {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = p.requiredString("languageId").trim().lowercase()
        val fileParam = p.requiredString("file")
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val triggerChar = p.stringOrNull("triggerCharacter")?.take(1)
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val overlays = parseOverlays(snapshot, p, fileParam)
        val targetPath = resolveTargetPath(snapshot, fileParam, overlays)
        val position = SourcePosition(line, character)

        return withSemanticOps(pool, languageId, snapshot, targetPath, overlays, explicitStandard) { ops ->
            val attempts = if (ops.warmedUp) 1 else minOf(ops.retryAttempts, 8)
            var comp = StdioLspClient.LspCompletionResult(isIncomplete = false, items = emptyList())
            for (attempt in 0 until attempts) {
                comp = runCatching { ops.completion(targetPath, position, triggerChar) }
                    .getOrDefault(StdioLspClient.LspCompletionResult(isIncomplete = false, items = emptyList()))
                if (comp.items.isNotEmpty()) break
                if (attempt + 1 < attempts) Thread.sleep(ops.retrySleepMs)
            }
            if (comp.items.isNotEmpty()) ops.warmedUp = true
            buildJsonObject {
                put("languageId", languageId)
                put("provider", ops.provider)
                put("isIncomplete", comp.isIncomplete)
                put(
                    "items",
                    buildJsonArray {
                        for (item in comp.items) {
                            add(
                                buildJsonObject {
                                    put("label", item.label)
                                    put("kind", item.kind)
                                    put("detail", item.detail?.let(::JsonPrimitive) ?: JsonNull)
                                    put("documentation", item.documentation?.let(::JsonPrimitive) ?: JsonNull)
                                    put("insertText", item.insertText)
                                    put("filterText", item.filterText?.let(::JsonPrimitive) ?: JsonNull)
                                    put("sortText", item.sortText?.let(::JsonPrimitive) ?: JsonNull)
                                    put("replaceRange", item.replaceRange?.let(::renderRange) ?: JsonNull)
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    fun signatureHelp(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: LspSessionPool? = null,
    ): JsonElement {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = p.requiredString("languageId").trim().lowercase()
        val fileParam = p.requiredString("file")
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val triggerChar = p.stringOrNull("triggerCharacter")?.take(1)
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val overlays = parseOverlays(snapshot, p, fileParam)
        val targetPath = resolveTargetPath(snapshot, fileParam, overlays)
        val position = SourcePosition(line, character)

        return withSemanticOps(pool, languageId, snapshot, targetPath, overlays, explicitStandard) { ops ->
            val attempts = if (ops.warmedUp) 1 else minOf(ops.retryAttempts, 8)
            var sigRes: StdioLspClient.LspSignatureHelpResult? = null
            for (attempt in 0 until attempts) {
                sigRes = runCatching { ops.signatureHelp(targetPath, position, triggerChar) }.getOrNull()
                if (sigRes != null) break
                if (attempt + 1 < attempts) Thread.sleep(ops.retrySleepMs)
            }
            if (sigRes != null) ops.warmedUp = true
            buildJsonObject {
                put("languageId", languageId)
                put("provider", ops.provider)
                put(
                    "signatureHelp",
                    if (sigRes == null) {
                        JsonNull
                    } else {
                        buildJsonObject {
                            put("activeSignature", sigRes.activeSignature)
                            put("activeParameter", sigRes.activeParameter)
                            put(
                                "signatures",
                                buildJsonArray {
                                    for (sig in sigRes.signatures) {
                                        add(
                                            buildJsonObject {
                                                put("label", sig.label)
                                                put("documentation", sig.documentation?.let(::JsonPrimitive) ?: JsonNull)
                                                put(
                                                    "parameters",
                                                    buildJsonArray {
                                                        for (param in sig.parameters) {
                                                            add(
                                                                buildJsonObject {
                                                                    put("label", param.label)
                                                                    put("documentation", param.documentation?.let(::JsonPrimitive) ?: JsonNull)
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
                        }
                    },
                )
            }
        }
    }

    fun codeActions(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: LspSessionPool? = null,
    ): JsonElement {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = p.requiredString("languageId").trim().lowercase()
        val fileParam = p.requiredString("file")
        val startLine = p.requiredNonNegativeInt("startLine")
        val startCharacter = p.requiredNonNegativeInt("startCharacter")
        val endLine = (p["endLine"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(startLine) ?: startLine
        val endCharacterRaw = (p["endCharacter"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: startCharacter
        val endCharacter = if (endLine == startLine && endCharacterRaw < startCharacter) startCharacter else endCharacterRaw
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val overlays = parseOverlays(snapshot, p, fileParam)
        val targetPath = resolveTargetPath(snapshot, fileParam, overlays)
        val range = SourceRange(SourcePosition(startLine, startCharacter), SourcePosition(endLine, endCharacter))
        val diagnostics = parseDiagnosticInputs(p["diagnostics"])

        return withSemanticOps(pool, languageId, snapshot, targetPath, overlays, explicitStandard) { ops ->
            val attempts = if (ops.warmedUp) 1 else minOf(ops.retryAttempts, 6)
            val actions = retryIfEmpty(attempts, ops.retrySleepMs) {
                ops.codeActions(targetPath, range, diagnostics)
            }
            if (actions.isNotEmpty()) ops.warmedUp = true
            buildJsonObject {
                put("languageId", languageId)
                put("provider", ops.provider)
                put(
                    "actions",
                    buildJsonArray {
                        for (act in actions) {
                            add(
                                buildJsonObject {
                                    put("title", act.title)
                                    put("kind", act.kind?.let(::JsonPrimitive) ?: JsonNull)
                                    put("isPreferred", act.isPreferred)
                                    put(
                                        "edits",
                                        buildJsonArray {
                                            for (fe in act.edits) {
                                                add(
                                                    buildJsonObject {
                                                        put("file", ProtocolPath.serialize(fe.path))
                                                        put(
                                                            "textEdits",
                                                            buildJsonArray {
                                                                for (te in fe.edits) {
                                                                    add(
                                                                        buildJsonObject {
                                                                            put("startLine", te.range.start.line)
                                                                            put("startCharacter", te.range.start.character)
                                                                            put("endLine", te.range.end.line)
                                                                            put("endCharacter", te.range.end.character)
                                                                            put("newText", te.newText)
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
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    private fun queryLocations(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        kind: NavigationKind,
        pool: LspSessionPool?,
    ): JsonElement {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = p.requiredString("languageId").trim().lowercase()
        val fileParam = p.requiredString("file")
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val includeDeclaration = p.booleanOrDefault("includeDeclaration", true)
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val overlays = parseOverlays(snapshot, p, fileParam)
        val targetPath = resolveTargetPath(snapshot, fileParam, overlays)
        val position = SourcePosition(line, character)

        return withSemanticOps(pool, languageId, snapshot, targetPath, overlays, explicitStandard) { ops ->
            val attempts = if (ops.warmedUp) 2 else ops.retryAttempts
            val locations = retryIfEmpty(attempts, ops.retrySleepMs) {
                when (kind) {
                    NavigationKind.DEFINITION -> ops.definition(targetPath, position)
                    NavigationKind.TYPE_DEFINITION -> ops.typeDefinition(targetPath, position)
                    NavigationKind.IMPLEMENTATION -> ops.implementation(targetPath, position)
                    NavigationKind.REFERENCES -> ops.references(targetPath, position, includeDeclaration)
                }
            }
            if (locations.isNotEmpty()) ops.warmedUp = true
            buildJsonObject {
                put("languageId", languageId)
                put("provider", ops.provider)
                put("locations", renderLocations(snapshot, locations, overlays))
            }
        }
    }

    internal fun <T> withPooledSemanticOps(
        pool: LspSessionPool?,
        languageId: String,
        snapshot: ProjectSnapshot,
        targetPath: Path?,
        overlays: Map<Path, String> = emptyMap(),
        explicitStandard: String? = null,
        block: (SemanticOps) -> T,
    ): T = withSemanticOps(pool, languageId, snapshot, targetPath, overlays, explicitStandard, block)

    private fun <T> withSemanticOps(
        pool: LspSessionPool?,
        languageId: String,
        snapshot: ProjectSnapshot,
        targetPath: Path?,
        overlays: Map<Path, String>,
        explicitStandard: String?,
        block: (SemanticOps) -> T,
    ): T {
        val cacheKey = when (languageId) {
            "cpp", "objc" -> "cfamily:${explicitStandard ?: "default"}"
            "javascript" -> "typescript"
            "html", "css", "vue", "svelte" -> "web"
            "yaml", "yml", "properties" -> "enterprise"
            else -> languageId
        }
        val create = { createSemanticOps(languageId, snapshot, targetPath, overlays, explicitStandard) }
        return if (pool != null) {
            pool.withSession(snapshot.workspace.root, cacheKey, create) { ops ->
                syncWorkspaceDocuments(ops, languageId, snapshot, targetPath, overlays)
                block(ops)
            }
        } else {
            create().use { ops ->
                syncWorkspaceDocuments(ops, languageId, snapshot, targetPath, overlays)
                block(ops)
            }
        }
    }

    private fun syncWorkspaceDocuments(
        ops: SemanticOps,
        languageId: String,
        snapshot: ProjectSnapshot,
        targetPath: Path?,
        overlays: Map<Path, String>,
    ) {
        val matchingFiles = snapshot.trackedFiles
            .filter { fileMatchesLanguage(it, languageId) }
            .take(MAX_LSP_OPEN_FILES)
        val synced = HashSet<Path>()
        for (sf in matchingFiles) {
            ops.syncDocument(sf.path, overlays[sf.path] ?: sf.content)
            synced.add(sf.path)
        }
        for ((overlayPath, overlayContent) in overlays) {
            if (overlayPath !in synced) {
                ops.syncDocument(overlayPath, overlayContent)
                synced.add(overlayPath)
            }
        }
        if (targetPath != null && targetPath !in synced) {
            val tracked = snapshot.trackedFiles.firstOrNull { it.path == targetPath }
            if (tracked != null) {
                ops.syncDocument(tracked.path, tracked.content)
            }
        }
    }

    private fun fileMatchesLanguage(sf: SourceFile, languageId: String): Boolean = when (languageId) {
        "cpp", "objc" -> isCFamilyFile(sf)
        "clojure" -> sf.languageId == "clojure" || CLOJURE_EXTENSIONS.any { sf.path.toString().endsWith(it) }
        "groovy" -> sf.languageId == "groovy" || sf.path.toString().endsWith(".groovy") || sf.path.toString().endsWith(".gradle")
        "typescript", "javascript" ->
            TypeScriptAutoToolchain.isManagedSourcePath(sf.path) || WebWorkspaceSemanticClient.isWebGraphPath(sf.path)
        "html", "css", "vue", "svelte" -> WebWorkspaceSemanticClient.isWebGraphPath(sf.path)
        "yaml", "yml", "properties" -> EnterpriseWorkspaceClient.isEnterpriseGraphPath(sf.path)
        else -> sf.languageId == languageId
    }

    private fun createSemanticOps(
        languageId: String,
        snapshot: ProjectSnapshot,
        targetPath: Path?,
        overlays: Map<Path, String>,
        explicitStandard: String?,
    ): SemanticOps = when (languageId) {
        "rust" -> {
            val toolchain = RustToolchain.fromPathOrNull()
                ?: refuse("Rust toolchain is not installed on PATH.", "rust.toolchainUnavailable")
            if (toolchain.rustAnalyzerExecutable == null) {
                refuse("rust-analyzer is not installed on PATH.", "rust.rustAnalyzerUnavailable")
            }
            val client = RustAnalyzerSemanticClient.start(toolchain, snapshot.workspace.root)
            object : SemanticOps {
                override val provider = "rust-analyzer"
                override val retryAttempts = 25
                override val retrySleepMs = 300L
                override var warmedUp = false
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) = client.syncDocument(relativePath, content)
                override fun definition(relativePath: Path, position: SourcePosition) = client.definition(relativePath, position)
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition) = client.implementation(relativePath, position)
                override fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean) =
                    client.references(relativePath, position, includeDeclaration)
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query)
                override fun hover(relativePath: Path, position: SourcePosition) = client.hover(relativePath, position)
                override fun completion(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.completion(relativePath, position, triggerCharacter)
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() = client.close()
            }
        }
        "python" -> {
            val toolchain = PythonToolchain.fromPathOrNull()
                ?: refuse("Python interpreter is not installed on PATH.", "python.toolchainUnavailable")
            val langServer = toolchain.pyrightLangServerExecutable
                ?: refuse("pyright-langserver is not installed on PATH.", "python.pyrightLangServerUnavailable")
            val client = PyrightSemanticClient.start(langServer, snapshot.workspace.root)
            object : SemanticOps {
                override val provider = "pyright-langserver"
                override val retryAttempts = 8
                override val retrySleepMs = 200L
                override var warmedUp = false
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) = client.syncDocument(relativePath, content)
                override fun definition(relativePath: Path, position: SourcePosition) = client.definition(relativePath, position)
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition) = client.implementation(relativePath, position)
                override fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean) =
                    client.references(relativePath, position, includeDeclaration)
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query)
                override fun hover(relativePath: Path, position: SourcePosition) = client.hover(relativePath, position)
                override fun completion(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.completion(relativePath, position, triggerCharacter)
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() = client.close()
            }
        }
        "cpp", "objc" -> {
            val toolchain = CppToolchain.fromPathOrNull()
                ?: refuse("Clang C/C++ toolchain is not installed on PATH.", "cpp.toolchainUnavailable")
            if (toolchain.clangdExecutable == null) {
                refuse("clangd is not installed on PATH.", "cpp.clangdUnavailable")
            }
            val cFamilyFiles = snapshot.trackedFiles.filter(::isCFamilyFile).take(MAX_LSP_OPEN_FILES)
            val trackedPaths = (cFamilyFiles.map { it.path } + overlays.keys + listOfNotNull(targetPath)).distinct()
            val client = CppSemanticClient.start(
                toolchain = toolchain,
                workspaceRoot = snapshot.workspace.root,
                trackedRelativePaths = trackedPaths,
                explicitStandard = explicitStandard,
            )
            object : SemanticOps {
                override val provider = "clangd"
                override val retryAttempts = 20
                override val retrySleepMs = 250L
                override var warmedUp = false
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) = client.syncDocument(relativePath, content)
                override fun definition(relativePath: Path, position: SourcePosition) = client.definition(relativePath, position)
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition) = client.implementation(relativePath, position)
                override fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean) =
                    client.references(relativePath, position, includeDeclaration)
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query)
                override fun hover(relativePath: Path, position: SourcePosition) = client.hover(relativePath, position)
                override fun completion(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.completion(relativePath, position, triggerCharacter)
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() = client.close()
            }
        }
        "go" -> {
            val toolchain = GoToolchain.fromPathOrNull()
                ?: refuse("Go toolchain (go) is not installed on PATH.", "go.toolchainUnavailable")
            if (toolchain.goplsExecutable == null) {
                refuse("gopls is not installed on PATH.", "go.goplsUnavailable")
            }
            val client = GoplsSemanticClient.start(toolchain, snapshot.workspace.root)
            object : SemanticOps {
                override val provider = "gopls"
                override val retryAttempts = 10
                override val retrySleepMs = 200L
                override var warmedUp = false
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) = client.syncDocument(relativePath, content)
                override fun definition(relativePath: Path, position: SourcePosition) = client.definition(relativePath, position)
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition) = client.implementation(relativePath, position)
                override fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean) =
                    client.references(relativePath, position, includeDeclaration)
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query)
                override fun hover(relativePath: Path, position: SourcePosition) = client.hover(relativePath, position)
                override fun completion(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.completion(relativePath, position, triggerCharacter)
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() = client.close()
            }
        }
        "scala" -> {
            val toolchain = ScalaToolchain.fromPathOrNull()
                ?: refuse("Scala toolchain (scalac) is not installed.", "scala.toolchainUnavailable")
            if (toolchain.metalsExecutable == null) {
                refuse("Metals language server is not installed.", "scala.metalsUnavailable")
            }
            val client = ScalaMetalsSemanticClient.start(toolchain, snapshot.workspace.root)
            object : SemanticOps {
                override val provider = "metals"
                override val retryAttempts = 12
                override val retrySleepMs = 250L
                override var warmedUp = false
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) = client.syncDocument(relativePath, content)
                override fun definition(relativePath: Path, position: SourcePosition) = client.definition(relativePath, position)
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition) = client.implementation(relativePath, position)
                override fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean) =
                    client.references(relativePath, position, includeDeclaration)
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query)
                override fun hover(relativePath: Path, position: SourcePosition) = client.hover(relativePath, position)
                override fun completion(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.completion(relativePath, position, triggerCharacter)
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() = client.close()
            }
        }
        "swift" -> {
            val toolchain = SwiftToolchain.fromPathOrNull()
                ?: refuse("Swift toolchain (swiftc) is not installed.", "swift.toolchainUnavailable")
            if (toolchain.sourceKitLspExecutable == null) {
                refuse("sourcekit-lsp is not installed.", "swift.sourceKitLspUnavailable")
            }
            val client = SourceKitLspSemanticClient.start(toolchain, snapshot.workspace.root)
            object : SemanticOps {
                override val provider = "sourcekit-lsp"
                override val retryAttempts = 8
                override val retrySleepMs = 200L
                override var warmedUp = false
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) = client.syncDocument(relativePath, content)
                override fun definition(relativePath: Path, position: SourcePosition) = client.definition(relativePath, position)
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition) = client.implementation(relativePath, position)
                override fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean) =
                    client.references(relativePath, position, includeDeclaration)
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query)
                override fun hover(relativePath: Path, position: SourcePosition) = client.hover(relativePath, position)
                override fun completion(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.completion(relativePath, position, triggerCharacter)
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() = client.close()
            }
        }
        "csharp" -> {
            val toolchain = CSharpToolchain.fromPathOrNull()
                ?: refuse(".NET SDK (dotnet) is not installed.", "csharp.toolchainUnavailable")
            if (toolchain.csharpLsExecutable == null) {
                refuse("csharp-ls is not installed.", "csharp.lspUnavailable")
            }
            val client = CSharpLspSemanticClient.start(toolchain, snapshot.workspace.root)
            object : SemanticOps {
                override val provider = "csharp-ls"
                override val retryAttempts = 16
                override val retrySleepMs = 250L
                override var warmedUp = false
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) = client.syncDocument(relativePath, content)
                override fun definition(relativePath: Path, position: SourcePosition) = client.definition(relativePath, position)
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition) = client.implementation(relativePath, position)
                override fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean) =
                    client.references(relativePath, position, includeDeclaration)
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query)
                override fun hover(relativePath: Path, position: SourcePosition) = client.hover(relativePath, position)
                override fun completion(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.completion(relativePath, position, triggerCharacter)
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() = client.close()
            }
        }
        "clojure" -> {
            val toolchain = ClojureToolchain.fromPathOrNull()
                ?: refuse("Clojure toolchain is not installed.", "clojure.toolchainUnavailable")
            if (toolchain.clojureLspExecutable == null) {
                refuse("clojure-lsp is not installed.", "clojure.lspUnavailable")
            }
            val client = ClojureLspSemanticClient.start(toolchain, snapshot.workspace.root)
            object : SemanticOps {
                override val provider = "clojure-lsp"
                override val retryAttempts = 10
                override val retrySleepMs = 250L
                override var warmedUp = false
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) = client.syncDocument(relativePath, content)
                override fun definition(relativePath: Path, position: SourcePosition) = client.definition(relativePath, position)
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition) = client.implementation(relativePath, position)
                override fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean) =
                    client.references(relativePath, position, includeDeclaration)
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query)
                override fun hover(relativePath: Path, position: SourcePosition) = client.hover(relativePath, position)
                override fun completion(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.completion(relativePath, position, triggerCharacter)
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() = client.close()
            }
        }
        "groovy" -> {
            val toolchain = GroovyToolchain.fromPathOrNull()
                ?: refuse("Groovy toolchain (groovyc) is not installed on PATH.", "groovy.toolchainUnavailable")
            if (toolchain.groovyExecutable == null) {
                refuse("groovy runtime executable is not installed on PATH.", "groovy.runtimeUnavailable")
            }
            val client = GroovyAstSemanticClient.start(toolchain, snapshot.workspace.root)
            object : SemanticOps {
                override val provider = "groovy-ast"
                override val retryAttempts = 2
                override val retrySleepMs = 50L
                override var warmedUp = true
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) = client.syncDocument(relativePath, content)
                override fun definition(relativePath: Path, position: SourcePosition) = client.definition(relativePath, position)
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition) = client.implementation(relativePath, position)
                override fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean) =
                    client.references(relativePath, position, includeDeclaration)
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query)
                override fun hover(relativePath: Path, position: SourcePosition) = client.hover(relativePath, position)
                override fun completion(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.completion(relativePath, position, triggerCharacter)
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() = client.close()
            }
        }
        "typescript", "javascript" -> {
            val toolchain = TypeScriptAutoToolchain.discover(snapshot.workspace.root)
                ?: refuse(
                    "Node.js (>= 18) and TypeScript compiler package (`typescript/lib/typescript.js`) were not found.",
                    "typescript.toolchainUnavailable",
                )
            val client = TypeScriptLanguageServiceClient.start(toolchain, snapshot.workspace.root)
            val webClient = WebWorkspaceSemanticClient(snapshot.workspace.root)
            object : SemanticOps {
                override val provider = "typescript-language-service"
                override val retryAttempts = 2
                override val retrySleepMs = 50L
                override var warmedUp = true
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) {
                    if (TypeScriptAutoToolchain.isManagedSourcePath(relativePath)) {
                        client.syncDocument(relativePath, content)
                    }
                    if (WebWorkspaceSemanticClient.isWebGraphPath(relativePath)) {
                        webClient.syncDocument(relativePath, content)
                    }
                }
                override fun definition(relativePath: Path, position: SourcePosition): List<SourceLocation> {
                    val webDefs = webClient.definition(relativePath, position)
                    if (webDefs.isNotEmpty()) return webDefs
                    return client.definition(relativePath, position)
                }
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition): List<SourceLocation> {
                    val webImpls = webClient.implementation(relativePath, position)
                    if (webImpls.isNotEmpty()) return webImpls
                    return client.implementation(relativePath, position)
                }
                override fun references(
                    relativePath: Path,
                    position: SourcePosition,
                    includeDeclaration: Boolean,
                ): List<SourceLocation> {
                    val webRefs = webClient.references(relativePath, position, includeDeclaration)
                    if (WebFrameworkComponentAnalyzer.isAngularComponentScript(relativePath) && webRefs.isNotEmpty()) {
                        val tsRefs = client.references(relativePath, position, includeDeclaration)
                        return (tsRefs + webRefs).distinctBy {
                            listOf(ProtocolPath.serialize(it.path), it.range.start.line, it.range.start.character)
                        }
                    }
                    if (webRefs.isNotEmpty()) return webRefs
                    return client.references(relativePath, position, includeDeclaration)
                }
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query)
                override fun hover(relativePath: Path, position: SourcePosition): StdioLspClient.LspHoverResult? {
                    val webHover = webClient.hover(relativePath, position)
                    if (webHover != null) return webHover
                    return client.hover(relativePath, position)
                }
                override fun completion(
                    relativePath: Path,
                    position: SourcePosition,
                    triggerCharacter: String?,
                ): StdioLspClient.LspCompletionResult {
                    val webComp = webClient.completion(relativePath, position, triggerCharacter)
                    val tsComp = client.completion(relativePath, position, triggerCharacter)
                    if (webComp.items.isEmpty()) return tsComp
                    return StdioLspClient.LspCompletionResult(
                        isIncomplete = tsComp.isIncomplete,
                        items = webComp.items + tsComp.items,
                    )
                }
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() {
                    runCatching { webClient.close() }
                    client.close()
                }
            }
        }
        "html", "css", "vue", "svelte" -> {
            val normalizedWebLang = if (languageId in setOf("vue", "svelte")) "html" else languageId
            val client = WebWorkspaceSemanticClient(snapshot.workspace.root)
            object : SemanticOps {
                override val provider = "refactorkit-web-ast"
                override val retryAttempts = 1
                override val retrySleepMs = 10L
                override var warmedUp = true
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) = client.syncDocument(relativePath, content)
                override fun definition(relativePath: Path, position: SourcePosition) = client.definition(relativePath, position)
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition) = client.implementation(relativePath, position)
                override fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean) =
                    client.references(relativePath, position, includeDeclaration)
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query, normalizedWebLang)
                override fun hover(relativePath: Path, position: SourcePosition) = client.hover(relativePath, position)
                override fun completion(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.completion(relativePath, position, triggerCharacter)
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() = client.close()
            }
        }
        "yaml", "yml", "properties" -> {
            val normalizedLang = if (languageId == "yml") "yaml" else languageId
            val client = EnterpriseWorkspaceClient(snapshot.workspace.root)
            object : SemanticOps {
                override val provider = "refactorkit-enterprise-ast"
                override val retryAttempts = 1
                override val retrySleepMs = 10L
                override var warmedUp = true
                override fun isAlive() = client.isAlive()
                override fun syncDocument(relativePath: Path, content: String) = client.syncDocument(relativePath, content)
                override fun definition(relativePath: Path, position: SourcePosition) = client.definition(relativePath, position)
                override fun typeDefinition(relativePath: Path, position: SourcePosition) = client.typeDefinition(relativePath, position)
                override fun implementation(relativePath: Path, position: SourcePosition) = client.implementation(relativePath, position)
                override fun references(relativePath: Path, position: SourcePosition, includeDeclaration: Boolean) =
                    client.references(relativePath, position, includeDeclaration)
                override fun callHierarchy(relativePath: Path, position: SourcePosition, direction: String) =
                    client.callHierarchy(relativePath, position, direction)
                override fun documentSymbols(relativePath: Path) = client.documentSymbols(relativePath)
                override fun workspaceSymbols(query: String) = client.workspaceSymbols(query, normalizedLang)
                override fun hover(relativePath: Path, position: SourcePosition) = client.hover(relativePath, position)
                override fun completion(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.completion(relativePath, position, triggerCharacter)
                override fun signatureHelp(relativePath: Path, position: SourcePosition, triggerCharacter: String?) =
                    client.signatureHelp(relativePath, position, triggerCharacter)
                override fun codeActions(
                    relativePath: Path,
                    range: SourceRange,
                    diagnostics: List<StdioLspClient.LspDiagnosticInput>,
                    only: List<String>?,
                ) = client.codeActions(relativePath, range, diagnostics, only)
                override fun close() = client.close()
            }
        }
        else -> throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS,
            "Unsupported languageId for LSP symbol/navigation query: $languageId",
        )
    }

    private fun parseOverlays(
        snapshot: ProjectSnapshot,
        params: JsonObject,
        primaryFile: String?,
    ): Map<Path, String> {
        val result = LinkedHashMap<Path, String>()
        var totalBytes = 0

        fun addOverlay(rawPath: String, content: String) {
            if (result.size >= MAX_OVERLAY_FILES) {
                throw JsonRpcException(
                    JsonRpcErrorCodes.INVALID_PARAMS,
                    "Too many unsaved overlays (max $MAX_OVERLAY_FILES files)",
                )
            }
            val bytes = content.toByteArray(StandardCharsets.UTF_8).size
            if (bytes > MAX_OVERLAY_FILE_BYTES || totalBytes + bytes > MAX_TOTAL_OVERLAY_BYTES) {
                throw JsonRpcException(
                    JsonRpcErrorCodes.INVALID_PARAMS,
                    "Unsaved overlay exceeds memory budget",
                )
            }
            val relPath = normalizeWorkspaceRelativePath(snapshot, rawPath)
            totalBytes += bytes
            result[relPath] = content
        }

        val rawUnsaved = (params["unsavedContent"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (rawUnsaved != null && primaryFile != null) {
            addOverlay(primaryFile, rawUnsaved)
        }

        val overlayArray = params["unsavedOverlays"] as? JsonArray
        if (overlayArray != null) {
            for (elem in overlayArray) {
                val obj = elem as? JsonObject
                    ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid unsavedOverlays entry")
                val file = obj.requiredString("file")
                val content = (obj["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing string content in unsavedOverlays")
                addOverlay(file, content)
            }
        }

        return result
    }

    private fun parseDiagnosticInputs(elem: JsonElement?): List<StdioLspClient.LspDiagnosticInput> {
        val arr = elem as? JsonArray ?: return emptyList()
        return arr.take(32).mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val message = obj.stringOrNull("message") ?: return@mapNotNull null
            val sLine = (obj["startLine"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: return@mapNotNull null
            val sChar = (obj["startCharacter"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: return@mapNotNull null
            val eLine = (obj["endLine"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(sLine) ?: sLine
            val eCharRaw = (obj["endCharacter"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: sChar
            val eChar = if (eLine == sLine && eCharRaw < sChar) sChar else eCharRaw
            val sevStr = obj.stringOrNull("severity")?.lowercase()
            val sev = when (sevStr) {
                "error" -> 1
                "warning" -> 2
                "information", "info" -> 3
                "hint" -> 4
                else -> (obj["severity"] as? JsonPrimitive)?.intOrNull?.coerceIn(1, 4) ?: 1
            }
            val code = obj.stringOrNull("code")
            StdioLspClient.LspDiagnosticInput(
                message = message,
                range = SourceRange(SourcePosition(sLine, sChar), SourcePosition(eLine, eChar)),
                severity = sev,
                code = code,
            )
        }
    }

    private fun normalizeWorkspaceRelativePath(snapshot: ProjectSnapshot, rawPath: String): Path {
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

    private fun resolveTargetPath(
        snapshot: ProjectSnapshot,
        rawPath: String,
        overlays: Map<Path, String>,
    ): Path {
        val normalized = normalizeWorkspaceRelativePath(snapshot, rawPath)
        if (normalized in overlays) return normalized
        val serialized = ProtocolPath.serialize(normalized)
        val tracked = snapshot.trackedFiles.firstOrNull { ProtocolPath.serialize(it.path) == serialized }
        if (tracked != null) return tracked.path
        val diskFile = snapshot.workspace.root.resolve(normalized).normalize()
        if (diskFile.startsWith(snapshot.workspace.root) && Files.isRegularFile(diskFile)) {
            return normalized
        }
        throw JsonRpcException(
            JsonRpcErrorCodes.INVALID_PARAMS,
            "File not found in saved workspace snapshot: $serialized",
        )
    }

    private fun <T> retryIfEmpty(
        attempts: Int,
        sleepMs: Long,
        block: () -> List<T>,
    ): List<T> {
        var result: List<T> = emptyList()
        for (attempt in 0 until attempts) {
            result = runCatching(block).getOrDefault(emptyList())
            if (result.isNotEmpty()) return result
            if (attempt + 1 < attempts) {
                Thread.sleep(sleepMs)
            }
        }
        return result
    }

    private fun renderCallHierarchyNode(node: StdioLspClient.LspCallHierarchyNode): JsonObject = buildJsonObject {
        put("name", node.name)
        put("kind", node.kind)
        put("detail", node.detail?.let(::JsonPrimitive) ?: JsonNull)
        put("file", ProtocolPath.serialize(node.file))
        put("range", renderRange(node.range))
        put("selectionRange", renderRange(node.selectionRange))
    }

    private fun renderCallHierarchyEdge(edge: StdioLspClient.LspCallHierarchyEdge): JsonObject = buildJsonObject {
        put("node", renderCallHierarchyNode(edge.node))
        put(
            "fromRanges",
            buildJsonArray {
                for (r in edge.fromRanges) add(renderRange(r))
            },
        )
    }

    private fun renderRange(range: SourceRange): JsonObject = buildJsonObject {
        put("startLine", range.start.line)
        put("startCharacter", range.start.character)
        put("endLine", range.end.line)
        put("endCharacter", range.end.character)
    }

    private fun renderDocumentSymbols(symbols: List<StdioLspClient.LspDocumentSymbol>): JsonArray = buildJsonArray {
        for (sym in symbols) {
            add(
                buildJsonObject {
                    put("name", sym.name)
                    put("kind", sym.kind)
                    put("detail", sym.detail?.let(::JsonPrimitive) ?: JsonNull)
                    put("range", renderRange(sym.range))
                    put("selectionRange", renderRange(sym.selectionRange))
                    put("children", renderDocumentSymbols(sym.children))
                },
            )
        }
    }

    private fun renderWorkspaceSymbols(symbols: List<StdioLspClient.LspWorkspaceSymbol>): JsonArray = buildJsonArray {
        for (sym in symbols) {
            val loc = sym.location
            add(
                buildJsonObject {
                    put("name", sym.name)
                    put("kind", sym.kind)
                    put("containerName", sym.containerName?.let(::JsonPrimitive) ?: JsonNull)
                    put("file", ProtocolPath.serialize(loc.path))
                    put("line", loc.range.start.line)
                    put("character", loc.range.start.character)
                    put("endLine", loc.range.end.line)
                    put("endCharacter", loc.range.end.character)
                },
            )
        }
    }

    private fun renderLocations(
        snapshot: ProjectSnapshot,
        locations: List<SourceLocation>,
        overlays: Map<Path, String>,
    ): JsonArray {
        val trackedByPath = snapshot.trackedFiles.associateBy { ProtocolPath.serialize(it.path) }
        val overlayByKey = overlays.entries.associate { (k, v) -> ProtocolPath.serialize(k) to v }
        val linesCache = HashMap<String, List<String>>()

        fun linePreview(fileKey: String, lineIndex: Int): String? {
            if (lineIndex < 0) return null
            val lines = linesCache.getOrPut(fileKey) {
                val overlayText = overlayByKey[fileKey]
                if (overlayText != null) {
                    overlayText.lines()
                } else {
                    val tracked = trackedByPath[fileKey]
                    if (tracked != null) {
                        tracked.content.lines()
                    } else {
                        val candidate = snapshot.workspace.root.resolve(fileKey).normalize()
                        if (
                            candidate.startsWith(snapshot.workspace.root) &&
                            Files.isRegularFile(candidate) &&
                            runCatching { Files.size(candidate) <= MAX_PREVIEW_FILE_BYTES }.getOrDefault(false)
                        ) {
                            runCatching { Files.readString(candidate, StandardCharsets.UTF_8).lines() }
                                .getOrDefault(emptyList())
                        } else {
                            emptyList()
                        }
                    }
                }
            }
            val raw = lines.getOrNull(lineIndex) ?: return null
            val sanitized = raw
                .replace(Regex("""[\u0000-\u001F\u007F]"""), " ")
                .trim()
            if (sanitized.isEmpty()) return null
            return if (sanitized.length > MAX_PREVIEW_CHARS) {
                sanitized.substring(0, MAX_PREVIEW_CHARS) + "…"
            } else {
                sanitized
            }
        }

        val uniqueSorted = locations
            .distinctBy { loc ->
                listOf(
                    ProtocolPath.serialize(loc.path),
                    loc.range.start.line,
                    loc.range.start.character,
                    loc.range.end.line,
                    loc.range.end.character,
                )
            }
            .sortedWith(
                compareBy<SourceLocation>(
                    { ProtocolPath.serialize(it.path) },
                    { it.range.start.line },
                    { it.range.start.character },
                ),
            )

        return buildJsonArray {
            for (loc in uniqueSorted) {
                val fileKey = ProtocolPath.serialize(loc.path)
                val preview = linePreview(fileKey, loc.range.start.line)
                add(
                    buildJsonObject {
                        put("file", fileKey)
                        put("line", loc.range.start.line)
                        put("character", loc.range.start.character)
                        put("endLine", loc.range.end.line)
                        put("endCharacter", loc.range.end.character)
                        put("preview", preview?.let(::JsonPrimitive) ?: JsonNull)
                    },
                )
            }
        }
    }

    private fun isCFamilyFile(file: SourceFile): Boolean {
        val ext = CLanguageStandards.extensionOf(file.path)
        return file.languageId in setOf("c", "cpp", "objective-c", "objective-c++") ||
            ext in CLanguageStandards.C_EXTENSIONS ||
            ext in CLanguageStandards.CPP_EXTENSIONS ||
            ext in CLanguageStandards.OBJC_FAMILY_EXTENSIONS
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

    private fun JsonObject.booleanOrDefault(key: String, defaultValue: Boolean): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: defaultValue

    private fun JsonObject.optionalValidStandard(key: String): String? {
        val value = stringOrNull(key)?.trim()?.lowercase() ?: return null
        if (!CLanguageStandards.isValidStandard(value)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unsupported C/C++ standard: $value")
        }
        return value
    }
}
