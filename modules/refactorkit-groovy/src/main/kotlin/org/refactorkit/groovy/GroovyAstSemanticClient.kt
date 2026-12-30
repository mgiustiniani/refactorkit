package org.refactorkit.groovy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.StdioLspClient
import org.refactorkit.core.TextEdit
import org.refactorkit.core.WorkspaceEdit
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Persistent external-process Groovy semantic & refactoring proposal client
 * backed by Apache Groovy's official `org.codehaus.groovy.control.CompilationUnit`
 * AST (`Phases.CONVERSION`, with `GrabAnnotationTransformation` disabled so no
 * arbitrary bytecode or network macro executes).
 *
 * Supports unsaved in-memory buffer overlays, symbols, navigation, hierarchies,
 * hover/completion/signatureHelp, import organization, extraction, and rename.
 */
class GroovyAstSemanticClient private constructor(
    private val workspaceRoot: Path,
    private val workerDir: Path,
    private val process: Process,
) : Closeable {
    private val json = Json { ignoreUnknownKeys = true }
    private val ioLock = Any()
    private val writer = BufferedWriter(OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8))
    private val reader = BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8))
    private val syncedDocs = HashMap<String, String>()
    @Volatile
    private var closed = false

    init {
        Thread({
            val buf = ByteArray(4_096)
            while (!closed) {
                val n = runCatching { process.errorStream.read(buf) }.getOrDefault(-1)
                if (n <= 0) break
            }
        }, "refactorkit-groovy-ast-stderr").apply {
            isDaemon = true
            start()
        }
    }

    fun isAlive(): Boolean = !closed && process.isAlive

    fun syncDocument(relativePath: Path, content: String) {
        val key = ProtocolPath.serialize(relativePath.normalize())
        if (syncedDocs[key] == content) return
        callWorker(
            buildJsonObject {
                put("op", "sync")
                put("file", key)
                put("content", content)
            },
        )
        syncedDocs[key] = content
    }

    fun documentSymbols(
        relativePath: Path,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): List<StdioLspClient.LspDocumentSymbol> {
        val res = callWorker(
            buildJsonObject {
                put("op", "documentSymbols")
                put("file", ProtocolPath.serialize(relativePath.normalize()))
            },
            timeoutMs,
        )
        return (res as? JsonArray)?.mapNotNull(::parseDocSymbol).orEmpty()
    }

    fun workspaceSymbols(
        query: String,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): List<StdioLspClient.LspWorkspaceSymbol> {
        val res = callWorker(
            buildJsonObject {
                put("op", "workspaceSymbols")
                put("query", query)
            },
            timeoutMs,
        )
        return (res as? JsonArray)?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val name = obj.str("name") ?: return@mapNotNull null
            val kind = obj.str("kind") ?: "symbol"
            val container = obj.str("containerName")
            val file = safeRelPath(obj.str("file")) ?: return@mapNotNull null
            val range = parseRange(obj["range"] as? JsonObject) ?: return@mapNotNull null
            StdioLspClient.LspWorkspaceSymbol(name, kind, container, SourceLocation(file, range))
        }.orEmpty()
    }

    fun definition(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> = queryLocationsOp("definition", relativePath, position, true, timeoutMs)

    fun typeDefinition(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> = queryLocationsOp("typeDefinition", relativePath, position, true, timeoutMs)

    fun implementation(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> = queryLocationsOp("implementation", relativePath, position, true, timeoutMs)

    fun references(
        relativePath: Path,
        position: SourcePosition,
        includeDeclaration: Boolean = true,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> = queryLocationsOp("references", relativePath, position, includeDeclaration, timeoutMs)

    fun callHierarchy(
        relativePath: Path,
        position: SourcePosition,
        direction: String = "both",
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspCallHierarchyResult {
        val res = callWorker(
            buildJsonObject {
                put("op", "callHierarchy")
                put("file", ProtocolPath.serialize(relativePath.normalize()))
                put("line", position.line)
                put("character", position.character)
                put("direction", direction)
            },
            timeoutMs,
        ) as? JsonObject ?: return StdioLspClient.LspCallHierarchyResult(null, emptyList(), emptyList())

        val target = (res["target"] as? JsonObject)?.let(::parseHierarchyNode)
            ?: return StdioLspClient.LspCallHierarchyResult(null, emptyList(), emptyList())
        val incoming = (res["incoming"] as? JsonArray)?.mapNotNull(::parseHierarchyEdge).orEmpty()
        val outgoing = (res["outgoing"] as? JsonArray)?.mapNotNull(::parseHierarchyEdge).orEmpty()
        return StdioLspClient.LspCallHierarchyResult(target, incoming, outgoing)
    }

    fun hover(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspHoverResult? {
        val res = callWorker(
            buildJsonObject {
                put("op", "hover")
                put("file", ProtocolPath.serialize(relativePath.normalize()))
                put("line", position.line)
                put("character", position.character)
            },
            timeoutMs,
        ) as? JsonObject ?: return null
        val md = res.str("markdown") ?: return null
        val range = parseRange(res["range"] as? JsonObject)
        return StdioLspClient.LspHoverResult(md, range)
    }

    fun completion(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String? = null,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspCompletionResult {
        val res = callWorker(
            buildJsonObject {
                put("op", "completion")
                put("file", ProtocolPath.serialize(relativePath.normalize()))
                put("line", position.line)
                put("character", position.character)
                if (!triggerCharacter.isNullOrEmpty()) put("triggerCharacter", triggerCharacter)
            },
            timeoutMs,
        ) as? JsonObject ?: return StdioLspClient.LspCompletionResult(false, emptyList())
        val items = (res["items"] as? JsonArray)?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val label = obj.str("label") ?: return@mapNotNull null
            StdioLspClient.LspCompletionItem(
                label = label,
                kind = obj.str("kind") ?: "text",
                detail = obj.str("detail"),
                documentation = obj.str("documentation"),
                insertText = obj.str("insertText") ?: label,
                filterText = null,
                sortText = null,
                replaceRange = null,
            )
        }.orEmpty()
        return StdioLspClient.LspCompletionResult(false, items)
    }

    fun signatureHelp(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String? = null,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspSignatureHelpResult? {
        val res = callWorker(
            buildJsonObject {
                put("op", "signatureHelp")
                put("file", ProtocolPath.serialize(relativePath.normalize()))
                put("line", position.line)
                put("character", position.character)
                if (!triggerCharacter.isNullOrEmpty()) put("triggerCharacter", triggerCharacter)
            },
            timeoutMs,
        ) as? JsonObject ?: return null
        val sigs = (res["signatures"] as? JsonArray)?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val label = obj.str("label") ?: return@mapNotNull null
            val params = (obj["parameters"] as? JsonArray)?.mapNotNull { pElem ->
                val pObj = pElem as? JsonObject ?: return@mapNotNull null
                val pLabel = pObj.str("label") ?: return@mapNotNull null
                StdioLspClient.LspParameterInfo(pLabel, null)
            }.orEmpty()
            StdioLspClient.LspSignatureInfo(label, obj.str("documentation"), params)
        }.orEmpty()
        if (sigs.isEmpty()) return null
        val activeSig = ((res["activeSignature"] as? JsonPrimitive)?.intOrNull ?: 0).coerceIn(0, sigs.size - 1)
        val activeParam = ((res["activeParameter"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0)
        return StdioLspClient.LspSignatureHelpResult(sigs, activeSig, activeParam)
    }

    fun codeActions(
        relativePath: Path,
        range: SourceRange,
        diagnostics: List<StdioLspClient.LspDiagnosticInput> = emptyList(),
        only: List<String>? = null,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): List<StdioLspClient.LspCodeAction> {
        val res = callWorker(
            buildJsonObject {
                put("op", "codeActions")
                put("file", ProtocolPath.serialize(relativePath.normalize()))
                put("startLine", range.start.line)
                put("startCharacter", range.start.character)
                put("endLine", range.end.line)
                put("endCharacter", range.end.character)
                if (!only.isNullOrEmpty()) {
                    put("only", buildJsonArray { only.forEach { add(JsonPrimitive(it)) } })
                }
            },
            timeoutMs,
        ) as? JsonArray ?: return emptyList()

        return res.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val title = obj.str("title") ?: return@mapNotNull null
            val kind = obj.str("kind")
            val isPreferred = (obj["isPreferred"] as? JsonPrimitive)?.booleanOrNull ?: false
            val fileEdits = parseFileEdits(obj["edits"] as? JsonArray)
            if (fileEdits.isEmpty()) null
            else StdioLspClient.LspCodeAction(title, kind, isPreferred, fileEdits)
        }
    }

    fun previewRename(
        snapshot: ProjectSnapshot,
        relativePath: Path,
        position: SourcePosition,
        newName: String,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): PatchPlan {
        val res = runCatching {
            callWorker(
                buildJsonObject {
                    put("op", "rename")
                    put("file", ProtocolPath.serialize(relativePath.normalize()))
                    put("line", position.line)
                    put("character", position.character)
                    put("newName", newName)
                },
                timeoutMs,
            ) as? JsonObject
        }.getOrNull()
        val fileEdits = parseFileEdits(res?.get("edits") as? JsonArray)
        if (fileEdits.isEmpty()) {
            return refusedPlan(
                snapshot = snapshot,
                operation = "renameSymbol",
                code = "groovy.renameUnavailable",
                summary = res?.str("reason")
                    ?: "Groovy AST returned no rename edits at $relativePath:${position.line}:${position.character}",
            )
        }
        val wsEdit = WorkspaceEdit(fileEdits.map { FileEdit.Modify(it.path, it.edits) })
        val affected = wsEdit.edits.map { it.path }.toSet()
        return PatchPlan(
            operation = "renameSymbol",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Preview Groovy AST rename to '$newName' across ${affected.size} file(s)",
            affectedFiles = affected,
            workspaceEdit = wsEdit,
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Groovy Compiler AST proposal; staged groovyc compilation gate will run before apply."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    fun previewOrganizeImports(
        snapshot: ProjectSnapshot,
        relativePath: Path,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): PatchPlan {
        val actions = codeActions(
            relativePath = relativePath,
            range = SourceRange(SourcePosition(0, 0), SourcePosition(0, 0)),
            only = listOf("source.organizeImports"),
            timeoutMs = timeoutMs,
        )
        val act = actions.firstOrNull()
            ?: return refusedPlan(
                snapshot = snapshot,
                operation = "organizeImports",
                code = "groovy.organizeImportsNoChanges",
                summary = "Imports in ${ProtocolPath.serialize(relativePath)} are already organized.",
            )
        val wsEdit = WorkspaceEdit(act.edits.map { FileEdit.Modify(it.path, it.edits) })
        return PatchPlan(
            operation = "organizeImports",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Organize Groovy imports in ${ProtocolPath.serialize(relativePath)}",
            affectedFiles = wsEdit.edits.map { it.path }.toSet(),
            workspaceEdit = wsEdit,
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Staged groovyc compilation gate will run before apply."),
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    fun previewExtract(
        snapshot: ProjectSnapshot,
        relativePath: Path,
        range: SourceRange,
        kind: String,
        newName: String,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): PatchPlan {
        val opName = if (kind == "function") "extractFunction" else "extractVariable"
        val res = runCatching {
            callWorker(
                buildJsonObject {
                    put("op", "extract")
                    put("file", ProtocolPath.serialize(relativePath.normalize()))
                    put("startLine", range.start.line)
                    put("startCharacter", range.start.character)
                    put("endLine", range.end.line)
                    put("endCharacter", range.end.character)
                    put("kind", kind)
                    put("newName", newName)
                },
                timeoutMs,
            ) as? JsonObject
        }.getOrNull()
        val fileEdits = parseFileEdits(res?.get("edits") as? JsonArray)
        if (fileEdits.isEmpty()) {
            return refusedPlan(
                snapshot = snapshot,
                operation = opName,
                code = "groovy.extractUnavailable",
                summary = res?.str("reason")
                    ?: "Selected Groovy range is not an extractable expression.",
            )
        }
        val wsEdit = WorkspaceEdit(fileEdits.map { FileEdit.Modify(it.path, it.edits) })
        return PatchPlan(
            operation = opName,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Extract Groovy $kind '$newName' in ${ProtocolPath.serialize(relativePath)}",
            affectedFiles = wsEdit.edits.map { it.path }.toSet(),
            workspaceEdit = wsEdit,
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Verified by Groovy Compiler AST; staged groovyc gate will run before apply."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    private fun queryLocationsOp(
        op: String,
        relativePath: Path,
        position: SourcePosition,
        includeDeclaration: Boolean,
        timeoutMs: Long,
    ): List<SourceLocation> {
        val res = callWorker(
            buildJsonObject {
                put("op", op)
                put("file", ProtocolPath.serialize(relativePath.normalize()))
                put("line", position.line)
                put("character", position.character)
                put("includeDeclaration", includeDeclaration)
            },
            timeoutMs,
        ) as? JsonArray ?: return emptyList()
        return res.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val file = safeRelPath(obj.str("file")) ?: return@mapNotNull null
            val range = parseRange(obj["range"] as? JsonObject) ?: return@mapNotNull null
            SourceLocation(file, range)
        }
    }

    private fun callWorker(
        request: JsonObject,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): JsonElement? = synchronized(ioLock) {
        if (!isAlive()) throw IOException("Groovy AST worker process is not running.")
        val future = CompletableFuture.supplyAsync {
            writer.write(request.toString())
            writer.newLine()
            writer.flush()
            while (true) {
                val line = reader.readLine() ?: throw IOException("Groovy AST worker closed stdout unexpectedly.")
                if (line.startsWith(FRAME_PREFIX)) {
                    return@supplyAsync line.removePrefix(FRAME_PREFIX)
                }
            }
            @Suppress("UNREACHABLE_CODE")
            ""
        }
        val raw = try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (ex: Exception) {
            close()
            throw IOException("Groovy AST worker timed out or failed: ${ex.message}", ex)
        }
        val parsed = json.parseToJsonElement(raw).jsonObject
        val ok = (parsed["ok"] as? JsonPrimitive)?.booleanOrNull ?: false
        if (!ok) {
            val err = parsed.str("error") ?: "Groovy AST worker error"
            throw IOException(err)
        }
        parsed["result"]
    }

    private fun parseDocSymbol(elem: JsonElement): StdioLspClient.LspDocumentSymbol? {
        val obj = elem as? JsonObject ?: return null
        val name = obj.str("name") ?: return null
        val kind = obj.str("kind") ?: "symbol"
        val detail = obj.str("detail")
        val range = parseRange(obj["range"] as? JsonObject) ?: return null
        val selRange = parseRange(obj["selectionRange"] as? JsonObject) ?: range
        val children = (obj["children"] as? JsonArray)?.mapNotNull(::parseDocSymbol).orEmpty()
        return StdioLspClient.LspDocumentSymbol(name, kind, detail, range, selRange, children)
    }

    private fun parseHierarchyNode(obj: JsonObject): StdioLspClient.LspCallHierarchyNode? {
        val name = obj.str("name") ?: return null
        val kind = obj.str("kind") ?: "method"
        val detail = obj.str("detail")
        val file = safeRelPath(obj.str("file")) ?: return null
        val range = parseRange(obj["range"] as? JsonObject) ?: return null
        val selRange = parseRange(obj["selectionRange"] as? JsonObject) ?: range
        return StdioLspClient.LspCallHierarchyNode(name, kind, detail, file, range, selRange)
    }

    private fun parseHierarchyEdge(elem: JsonElement): StdioLspClient.LspCallHierarchyEdge? {
        val obj = elem as? JsonObject ?: return null
        val node = (obj["node"] as? JsonObject)?.let(::parseHierarchyNode) ?: return null
        val ranges = (obj["fromRanges"] as? JsonArray)
            ?.mapNotNull { parseRange(it as? JsonObject) }
            .orEmpty()
            .ifEmpty { listOf(node.selectionRange) }
        return StdioLspClient.LspCallHierarchyEdge(node, ranges)
    }

    private fun parseFileEdits(arr: JsonArray?): List<StdioLspClient.LspFileTextEdits> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val path = safeRelPath(obj.str("file")) ?: return@mapNotNull null
            val edits = (obj["textEdits"] as? JsonArray)?.mapNotNull { teElem ->
                val teObj = teElem as? JsonObject ?: return@mapNotNull null
                val range = parseRange(teObj["range"] as? JsonObject) ?: return@mapNotNull null
                val newText = (teObj["newText"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
                TextEdit(range, newText)
            }.orEmpty()
            if (edits.isEmpty()) null else StdioLspClient.LspFileTextEdits(path, edits)
        }
    }

    private fun parseRange(obj: JsonObject?): SourceRange? {
        if (obj == null) return null
        val sLine = (obj["startLine"] as? JsonPrimitive)?.intOrNull ?: return null
        val sChar = (obj["startCharacter"] as? JsonPrimitive)?.intOrNull ?: return null
        val eLine = ((obj["endLine"] as? JsonPrimitive)?.intOrNull ?: sLine).coerceAtLeast(sLine)
        val eCharRaw = ((obj["endCharacter"] as? JsonPrimitive)?.intOrNull ?: sChar).coerceAtLeast(0)
        val eChar = if (eLine == sLine && eCharRaw < sChar) sChar else eCharRaw
        if (sLine < 0 || sChar < 0) return null
        return SourceRange(SourcePosition(sLine, sChar), SourcePosition(eLine, eChar))
    }

    private fun safeRelPath(raw: String?): Path? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.startsWith("/") || trimmed.contains("\\") || trimmed.contains('\u0000')) return null
        val rel = Path.of(trimmed).normalize()
        if (rel.isAbsolute || rel.startsWith("..")) return null
        val resolved = workspaceRoot.resolve(rel).normalize()
        return if (resolved.startsWith(workspaceRoot)) rel else null
    }

    private fun refusedPlan(
        snapshot: ProjectSnapshot,
        operation: String,
        code: String,
        summary: String,
    ): PatchPlan = PatchPlan(
        operation = operation,
        status = PatchStatus.REFUSED,
        snapshotHash = snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = false,
        summary = summary,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(),
        diagnosticsAfterPreview = listOf(Diagnostic(summary, Diagnostic.Severity.ERROR, code = code)),
        warnings = emptyList(),
        riskLevel = RiskLevel.HIGH,
        evidence = RefactoringEvidence.NATIVE_AST,
        refusalCode = code,
    )

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

    override fun close() {
        if (closed) return
        closed = true
        runCatching {
            writer.write("""{"op":"shutdown"}""")
            writer.newLine()
            writer.flush()
        }
        runCatching { process.waitFor(1_500L, TimeUnit.MILLISECONDS) }
        if (process.isAlive) process.destroyForcibly()
        runCatching { writer.close() }
        runCatching { reader.close() }
        runCatching {
            Files.walk(workerDir).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    companion object {
        private const val FRAME_PREFIX = "RFK_JSON:"

        fun start(toolchain: GroovyToolchain, workspaceRoot: Path): GroovyAstSemanticClient {
            val groovyBin = requireNotNull(toolchain.groovyExecutable) {
                "groovy runtime executable is required for GroovyAstSemanticClient"
            }
            val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
            val dir = Files.createTempDirectory("refactorkit-groovy-ast-worker-")
            val scriptFile = dir.resolve("worker.groovy")
            Files.writeString(scriptFile, WORKER_SCRIPT, StandardCharsets.UTF_8)
            val builder = ProcessBuilder(listOf(groovyBin.toString(), scriptFile.toString()))
            builder.directory(normalizedRoot.toFile())
            toolchain.applyMinimalEnvironment(builder)
            val proc = try {
                builder.start()
            } catch (ex: Exception) {
                runCatching {
                    Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                }
                throw ex
            }
            return GroovyAstSemanticClient(normalizedRoot, dir, proc)
        }

        private val WORKER_SCRIPT: String = """
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.codehaus.groovy.ast.*
import org.codehaus.groovy.ast.expr.*
import org.codehaus.groovy.ast.stmt.*
import org.codehaus.groovy.control.*

class WorkspaceState {
    Map<String, String> docs = new LinkedHashMap<>()
    boolean dirty = true
    List<Map> declarations = []
    List<Map> references = []
    List<Map> calls = []
    Map<String, ModuleNode> modulesByFile = [:]

    static Map mkRange(int sLine, int sChar, int eLine, int eChar) {
        int sl = Math.max(0, sLine)
        int sc = Math.max(0, sChar)
        int el = Math.max(sl, eLine)
        int ec = (el == sl && eChar < sc) ? sc : Math.max(0, eChar)
        return [startLine: sl, startCharacter: sc, endLine: el, endCharacter: ec]
    }

    static Map nodeFullRange(ASTNode node, List<String> lines) {
        if (node == null || node.lineNumber <= 0) return mkRange(0, 0, 0, 0)
        int sl = Math.max(0, node.lineNumber - 1)
        int sc = Math.max(0, node.columnNumber - 1)
        int el = node.lastLineNumber > 0 ? Math.max(sl, node.lastLineNumber - 1) : sl
        int maxCol = (el < lines.size()) ? lines[el].length() : sc
        int ec = node.lastColumnNumber > 0 ? Math.min(maxCol, Math.max(0, node.lastColumnNumber - 1)) : maxCol
        return mkRange(sl, sc, el, ec)
    }

    static Map findNameRange(List<String> lines, int startLine0, int endLine0, String simpleName, int minCol0 = 0) {
        if (!simpleName || lines.isEmpty()) return mkRange(Math.max(0, startLine0), 0, Math.max(0, startLine0), 0)
        def pat = ~/(?<![A-Za-z0-9_${'$'}])${'$'}{java.util.regex.Pattern.quote(simpleName)}(?![A-Za-z0-9_${'$'}])/
        int maxL = Math.min(lines.size() - 1, Math.max(startLine0, Math.min(endLine0, startLine0 + 4)))
        for (int ln = Math.max(0, startLine0); ln <= maxL; ln++) {
            String lineText = lines[ln]
            def m = pat.matcher(lineText)
            while (m.find()) {
                if (ln > startLine0 || m.start() >= minCol0) {
                    return mkRange(ln, m.start(), ln, m.end())
                }
            }
        }
        return mkRange(Math.max(0, startLine0), Math.max(0, minCol0), Math.max(0, startLine0), Math.max(0, minCol0 + simpleName.length()))
    }

    static String formatType(ClassNode t) {
        if (t == null) return "Object"
        String n = t.nameWithoutPackage ?: t.name ?: "Object"
        return n == "java.lang.Object" ? "def" : n
    }

    void rebuildIfNeeded() {
        if (!dirty) return
        declarations.clear()
        references.clear()
        calls.clear()
        modulesByFile.clear()

        for (entry in docs.entrySet()) {
            String file = entry.key
            String text = entry.value ?: ""
            def cfg = new CompilerConfiguration()
            cfg.disabledGlobalASTTransformations = ["groovy.grape.GrabAnnotationTransformation"] as Set
            def cu = new CompilationUnit(cfg)
            cu.addSource(file, text)
            try {
                cu.compile(Phases.CONVERSION)
            } catch (Throwable ignored) {
                continue
            }
            ModuleNode mod = cu.ast?.modules?.find { true }
            if (mod == null) continue
            modulesByFile[file] = mod
            List<String> lines = text.split("\n", -1).toList()

            for (ClassNode cn : mod.classes) {
                boolean isScript = cn.isScript()
                String classSimple = cn.nameWithoutPackage
                Map classRange = nodeFullRange(cn, lines)
                Map classSel = isScript ? mkRange(0, 0, 0, 0) : findNameRange(lines, Math.max(0, cn.lineNumber - 1), classRange.endLine, classSimple)
                String classKind = cn.isInterface() ? "interface" : (cn.isEnum() ? "enum" : "class")
                List<String> supers = []
                if (cn.superClass != null && cn.superClass.name != "java.lang.Object" && cn.superClass.name != "groovy.lang.Script") {
                    supers << (cn.superClass.nameWithoutPackage ?: cn.superClass.name)
                }
                cn.interfaces?.each { iface ->
                    if (iface?.name) supers << (iface.nameWithoutPackage ?: iface.name)
                }
                List<Map> memberSymbols = []

                if (!isScript) {
                    declarations << [
                        id: "type:${'$'}{classSimple}:${'$'}{file}:${'$'}{classSel.startLine}",
                        name: classSimple,
                        fqcn: cn.name,
                        kind: classKind,
                        typeName: classSimple,
                        detail: supers.isEmpty() ? classKind : "${'$'}classKind : ${'$'}{supers.join(', ')}",
                        signature: "${'$'}classKind ${'$'}{cn.name}" + (supers.isEmpty() ? "" : " extends/implements ${'$'}{supers.join(', ')}"),
                        supers: supers,
                        file: file,
                        range: classRange,
                        selectionRange: classSel,
                        containerName: mod.packageName ? mod.packageName.replaceAll('\\.${'$'}', '') : null,
                        parameters: []
                    ]
                    references << [name: classSimple, file: file, range: classSel, isDecl: true]
                    supers.each { sup ->
                        Map sr = findNameRange(lines, Math.max(0, cn.lineNumber - 1), Math.min(classRange.endLine, Math.max(0, cn.lineNumber + 2)), sup)
                        references << [name: sup, file: file, range: sr, isDecl: false]
                    }
                }

                Set<String> propNames = (cn.properties?.collect { it.name } ?: []) as Set
                cn.properties?.each { PropertyNode pn ->
                    if (pn.lineNumber > 0) {
                        Map pr = nodeFullRange(pn, lines)
                        Map ps = findNameRange(lines, Math.max(0, pn.lineNumber - 1), pr.endLine, pn.name)
                        String tName = formatType(pn.type)
                        Map sym = [
                            id: "prop:${'$'}{classSimple}.${'$'}{pn.name}:${'$'}{file}:${'$'}{ps.startLine}",
                            name: pn.name,
                            kind: "property",
                            typeName: tName,
                            detail: tName,
                            signature: "${'$'}tName ${'$'}{classSimple}.${'$'}{pn.name}",
                            supers: [],
                            file: file,
                            range: pr,
                            selectionRange: ps,
                            containerName: isScript ? null : classSimple,
                            parameters: [],
                            children: []
                        ]
                        declarations << sym
                        memberSymbols << sym
                        references << [name: pn.name, file: file, range: ps, isDecl: true]
                        if (tName != "def" && tName != "Object") {
                            Map tr = findNameRange(lines, Math.max(0, pn.lineNumber - 1), pr.endLine, tName)
                            references << [name: tName, file: file, range: tr, isDecl: false]
                        }
                    }
                }

                cn.fields?.each { FieldNode fn ->
                    if (fn.lineNumber > 0 && !fn.synthetic && !propNames.contains(fn.name) && !fn.name.startsWith('${'$'}')) {
                        Map fr = nodeFullRange(fn, lines)
                        Map fs = findNameRange(lines, Math.max(0, fn.lineNumber - 1), fr.endLine, fn.name)
                        String tName = formatType(fn.type)
                        Map sym = [
                            id: "field:${'$'}{classSimple}.${'$'}{fn.name}:${'$'}{file}:${'$'}{fs.startLine}",
                            name: fn.name,
                            kind: "field",
                            typeName: tName,
                            detail: tName,
                            signature: "${'$'}tName ${'$'}{classSimple}.${'$'}{fn.name}",
                            supers: [],
                            file: file,
                            range: fr,
                            selectionRange: fs,
                            containerName: isScript ? null : classSimple,
                            parameters: [],
                            children: []
                        ]
                        declarations << sym
                        memberSymbols << sym
                        references << [name: fn.name, file: file, range: fs, isDecl: true]
                    }
                }

                List<MethodNode> allMethods = []
                if (cn.declaredConstructors) allMethods.addAll(cn.declaredConstructors)
                if (cn.methods) allMethods.addAll(cn.methods)

                for (MethodNode mn : allMethods) {
                    if (mn.lineNumber <= 0 || mn.synthetic) continue
                    if (isScript && (mn.name == "main" || mn.name == "run")) continue
                    boolean isCtor = mn instanceof ConstructorNode || mn.name == "<init>"
                    String mName = isCtor ? classSimple : mn.name
                    Map mr = nodeFullRange(mn, lines)
                    Map ms = findNameRange(lines, Math.max(0, mn.lineNumber - 1), mr.endLine, mName)
                    List<Map> paramsList = (mn.parameters ?: []).collect { Parameter p ->
                        String pt = formatType(p.type)
                        Map pSel = p.lineNumber > 0
                            ? findNameRange(lines, Math.max(0, p.lineNumber - 1), Math.max(0, (p.lastLineNumber ?: p.lineNumber) - 1), p.name)
                            : ms
                        declarations << [
                            id: "param:${'$'}{mName}.${'$'}{p.name}:${'$'}{file}:${'$'}{pSel.startLine}:${'$'}{pSel.startCharacter}",
                            name: p.name,
                            kind: "variable",
                            typeName: pt,
                            detail: pt,
                            signature: "${'$'}pt ${'$'}{p.name}",
                            supers: [],
                            file: file,
                            range: pSel,
                            selectionRange: pSel,
                            containerName: mName,
                            enclosingRange: mr,
                            parameters: []
                        ]
                        references << [name: p.name, file: file, range: pSel, isDecl: true]
                        if (pt != "def" && pt != "Object") {
                            Map ptr = findNameRange(lines, Math.max(0, (p.lineNumber > 0 ? p.lineNumber : mn.lineNumber) - 1), mr.endLine, pt)
                            references << [name: pt, file: file, range: ptr, isDecl: false]
                        }
                        [name: p.name, typeName: pt, label: "${'$'}pt ${'$'}{p.name}"]
                    }
                    String retType = isCtor ? classSimple : formatType(mn.returnType)
                    String sigDetail = "(${'$'}{paramsList.collect { it.label }.join(', ')})" + (isCtor ? "" : " : ${'$'}retType")
                    Map mSym = [
                        id: "method:${'$'}{classSimple}.${'$'}{mName}:${'$'}{file}:${'$'}{ms.startLine}",
                        name: mName,
                        kind: isCtor ? "constructor" : (isScript ? "function" : "method"),
                        typeName: retType,
                        detail: sigDetail,
                        signature: (isCtor ? "${'$'}mName(${'$'}{paramsList.collect { it.label }.join(', ')})" : "${'$'}retType ${'$'}mName(${'$'}{paramsList.collect { it.label }.join(', ')})"),
                        supers: supers,
                        file: file,
                        range: mr,
                        selectionRange: ms,
                        containerName: isScript ? null : classSimple,
                        parameters: paramsList,
                        children: []
                    ]
                    declarations << mSym
                    memberSymbols << mSym
                    references << [name: mName, file: file, range: ms, isDecl: true]

                    def visitor = new ClassCodeVisitorSupport() {
                        @Override
                        protected SourceUnit getSourceUnit() { return null }

                        @Override
                        void visitDeclarationExpression(DeclarationExpression expr) {
                            if (expr.leftExpression instanceof VariableExpression) {
                                VariableExpression ve = (VariableExpression) expr.leftExpression
                                if (ve.lineNumber > 0 && ve.name && ve.name != "this" && ve.name != "super") {
                                    Map vs = findNameRange(lines, Math.max(0, ve.lineNumber - 1), Math.max(0, (ve.lastLineNumber ?: ve.lineNumber) - 1), ve.name, Math.max(0, ve.columnNumber - 1))
                                    String vt = formatType(ve.originType ?: ve.type)
                                    declarations << [
                                        id: "local:${'$'}{mName}.${'$'}{ve.name}:${'$'}{file}:${'$'}{vs.startLine}:${'$'}{vs.startCharacter}",
                                        name: ve.name,
                                        kind: "variable",
                                        typeName: vt,
                                        detail: vt,
                                        signature: "${'$'}vt ${'$'}{ve.name}",
                                        supers: [],
                                        file: file,
                                        range: vs,
                                        selectionRange: vs,
                                        containerName: mName,
                                        enclosingRange: mr,
                                        parameters: []
                                    ]
                                    references << [name: ve.name, file: file, range: vs, isDecl: true]
                                }
                            }
                            if (expr.rightExpression != null) expr.rightExpression.visit(this)
                        }

                        @Override
                        void visitVariableExpression(VariableExpression expr) {
                            if (expr.lineNumber > 0 && expr.name && expr.name != "this" && expr.name != "super") {
                                Map vr = findNameRange(lines, Math.max(0, expr.lineNumber - 1), Math.max(0, (expr.lastLineNumber ?: expr.lineNumber) - 1), expr.name, Math.max(0, expr.columnNumber - 1))
                                references << [name: expr.name, file: file, range: vr, isDecl: false]
                            }
                            super.visitVariableExpression(expr)
                        }

                        @Override
                        void visitPropertyExpression(PropertyExpression expr) {
                            String prop = expr.propertyAsString
                            if (prop && expr.property?.lineNumber > 0) {
                                Map pr = findNameRange(lines, Math.max(0, expr.property.lineNumber - 1), Math.max(0, (expr.property.lastLineNumber ?: expr.property.lineNumber) - 1), prop, Math.max(0, expr.property.columnNumber - 1))
                                references << [name: prop, file: file, range: pr, isDecl: false]
                            }
                            super.visitPropertyExpression(expr)
                        }

                        @Override
                        void visitMethodCallExpression(MethodCallExpression call) {
                            String callee = call.methodAsString
                            if (callee && call.method?.lineNumber > 0) {
                                Map cr = findNameRange(lines, Math.max(0, call.method.lineNumber - 1), Math.max(0, (call.method.lastLineNumber ?: call.method.lineNumber) - 1), callee, Math.max(0, call.method.columnNumber - 1))
                                references << [name: callee, file: file, range: cr, isDecl: false]
                                calls << [caller: mSym, calleeName: callee, file: file, callRange: cr]
                            }
                            super.visitMethodCallExpression(call)
                        }

                        @Override
                        void visitConstructorCallExpression(ConstructorCallExpression call) {
                            String tName = call.type?.nameWithoutPackage
                            if (tName && call.lineNumber > 0) {
                                Map cr = findNameRange(lines, Math.max(0, call.lineNumber - 1), Math.max(0, (call.lastLineNumber ?: call.lineNumber) - 1), tName, Math.max(0, call.columnNumber - 1))
                                references << [name: tName, file: file, range: cr, isDecl: false]
                                calls << [caller: mSym, calleeName: tName, file: file, callRange: cr]
                            }
                            super.visitConstructorCallExpression(call)
                        }

                        @Override
                        void visitClassExpression(ClassExpression expr) {
                            String tName = expr.type?.nameWithoutPackage
                            if (tName && expr.lineNumber > 0) {
                                Map cr = findNameRange(lines, Math.max(0, expr.lineNumber - 1), Math.max(0, (expr.lastLineNumber ?: expr.lineNumber) - 1), tName, Math.max(0, expr.columnNumber - 1))
                                references << [name: tName, file: file, range: cr, isDecl: false]
                            }
                            super.visitClassExpression(expr)
                        }
                    }
                    mn.code?.visit(visitor)
                }

                if (isScript && cn.code != null) {
                    // Also visit top-level script statements for variable/call references
                    def scriptVisitor = new ClassCodeVisitorSupport() {
                        @Override
                        protected SourceUnit getSourceUnit() { return null }
                        @Override
                        void visitMethodCallExpression(MethodCallExpression call) {
                            String callee = call.methodAsString
                            if (callee && call.method?.lineNumber > 0) {
                                Map cr = findNameRange(lines, Math.max(0, call.method.lineNumber - 1), Math.max(0, (call.method.lastLineNumber ?: call.method.lineNumber) - 1), callee, Math.max(0, call.method.columnNumber - 1))
                                references << [name: callee, file: file, range: cr, isDecl: false]
                            }
                            super.visitMethodCallExpression(call)
                        }
                    }
                    cn.code.visit(scriptVisitor)
                }

                if (!isScript) {
                    def classDecl = declarations.find { it.id == "type:${'$'}{classSimple}:${'$'}{file}:${'$'}{classSel.startLine}" }
                    if (classDecl != null) classDecl.children = memberSymbols
                } else {
                    memberSymbols.each { it.topLevelScriptMember = true }
                }
            }
        }
        dirty = false
    }

    static boolean rangeContains(Map r, int line, int col) {
        if (r == null) return false
        if (line < r.startLine || line > r.endLine) return false
        if (line == r.startLine && col < r.startCharacter) return false
        if (line == r.endLine && col > r.endCharacter) return false
        return true
    }

    String identifierAt(String file, int line, int col) {
        String text = docs[file]
        if (!text) return null
        List<String> lines = text.split("\n", -1).toList()
        if (line < 0 || line >= lines.size()) return null
        String ln = lines[line]
        int idx = Math.min(Math.max(0, col), ln.length())
        def isIdent = { char c -> Character.isJavaIdentifierPart(c) && c != ('${'$'}' as char) }
        if (idx == ln.length() || !isIdent(ln.charAt(idx))) {
            if (idx > 0 && isIdent(ln.charAt(idx - 1))) idx -= 1
            else return null
        }
        int s = idx
        while (s > 0 && isIdent(ln.charAt(s - 1))) s--
        int e = idx + 1
        while (e < ln.length() && isIdent(ln.charAt(e))) e++
        return ln.substring(s, e)
    }

    List<Map> resolveDeclarationsAt(String file, int line, int col) {
        rebuildIfNeeded()
        String ident = identifierAt(file, line, col)
        if (!ident) return []
        def localMatches = declarations.findAll { d ->
            d.name == ident && d.file == file && d.enclosingRange != null && rangeContains(d.enclosingRange, line, col)
        }
        if (!localMatches.isEmpty()) return localMatches
        def sameFileNonLocal = declarations.findAll { d ->
            d.name == ident && d.file == file && d.enclosingRange == null
        }
        if (!sameFileNonLocal.isEmpty()) return sameFileNonLocal
        return declarations.findAll { d -> d.name == ident && d.enclosingRange == null }
    }
}

def state = new WorkspaceState()
def slurper = new JsonSlurper()

System.in.eachLine("UTF-8") { String rawLine ->
    if (!rawLine?.trim()) return
    Map resp
    try {
        Map req = (Map) slurper.parseText(rawLine)
        String op = req.op
        if (op == "shutdown") {
            System.out.println("RFK_JSON:" + JsonOutput.toJson([ok: true, result: null]))
            System.out.flush()
            System.exit(0)
        } else if (op == "sync") {
            String f = req.file
            String c = req.content ?: ""
            if (state.docs[f] != c) {
                state.docs[f] = c
                state.dirty = true
            }
            resp = [ok: true, result: true]
        } else if (op == "documentSymbols") {
            state.rebuildIfNeeded()
            String f = req.file
            def top = state.declarations.findAll { d ->
                d.file == f && (d.kind in ["class", "interface", "enum"] || d.topLevelScriptMember == true)
            }.collect { d ->
                [
                    name: d.name,
                    kind: d.kind,
                    detail: d.detail,
                    range: d.range,
                    selectionRange: d.selectionRange,
                    children: (d.children ?: []).collect { ch ->
                        [
                            name: ch.name,
                            kind: ch.kind,
                            detail: ch.detail,
                            range: ch.range,
                            selectionRange: ch.selectionRange,
                            children: []
                        ]
                    }
                ]
            }
            resp = [ok: true, result: top]
        } else if (op == "workspaceSymbols") {
            state.rebuildIfNeeded()
            String q = ((String) (req.query ?: "")).trim().toLowerCase()
            def syms = state.declarations.findAll { d ->
                d.enclosingRange == null && (!q || d.name.toLowerCase().contains(q) || (d.containerName ?: "").toLowerCase().contains(q))
            }.take(100).collect { d ->
                [name: d.name, kind: d.kind, containerName: d.containerName, file: d.file, range: d.selectionRange]
            }
            resp = [ok: true, result: syms]
        } else if (op == "definition") {
            def decls = state.resolveDeclarationsAt((String) req.file, (int) req.line, (int) req.character)
            resp = [ok: true, result: decls.collect { [file: it.file, range: it.selectionRange] }]
        } else if (op == "typeDefinition") {
            def decls = state.resolveDeclarationsAt((String) req.file, (int) req.line, (int) req.character)
            Set<String> typeNames = decls.collect { (String) it.typeName }.findAll { it && it != "def" && it != "Object" } as Set
            def typeDecls = state.declarations.findAll { d -> d.kind in ["class", "interface", "enum"] && typeNames.contains(d.name) }
            resp = [ok: true, result: (typeDecls.isEmpty() ? decls : typeDecls).collect { [file: it.file, range: it.selectionRange] }]
        } else if (op == "implementation") {
            def decls = state.resolveDeclarationsAt((String) req.file, (int) req.line, (int) req.character)
            List<Map> impls = []
            for (Map d : decls) {
                if (d.kind in ["class", "interface", "enum"]) {
                    impls.addAll(state.declarations.findAll { cand ->
                        cand.kind in ["class", "enum"] && (cand.supers ?: []).contains(d.name)
                    })
                } else if (d.kind in ["method", "function"] && d.containerName) {
                    def subTypes = state.declarations.findAll { cand ->
                        cand.kind == "class" && (cand.supers ?: []).contains(d.containerName)
                    }.collect { it.name } as Set
                    impls.addAll(state.declarations.findAll { cand ->
                        cand.kind == "method" && cand.name == d.name && subTypes.contains(cand.containerName)
                    })
                }
            }
            resp = [ok: true, result: impls.collect { [file: it.file, range: it.selectionRange] }]
        } else if (op == "references") {
            state.rebuildIfNeeded()
            String f = req.file
            int ln = (int) req.line
            int ch = (int) req.character
            boolean incl = req.includeDeclaration != false
            String ident = state.identifierAt(f, ln, ch)
            if (!ident) {
                resp = [ok: true, result: []]
            } else {
                def decls = state.resolveDeclarationsAt(f, ln, ch)
                def localScope = decls.find { it.enclosingRange != null }?.enclosingRange
                def matched = state.references.findAll { r ->
                    r.name == ident &&
                    (incl || !r.isDecl) &&
                    (localScope == null || (r.file == f && WorkspaceState.rangeContains(localScope, r.range.startLine, r.range.startCharacter)))
                }.unique { "${'$'}{it.file}:${'$'}{it.range.startLine}:${'$'}{it.range.startCharacter}" }
                resp = [ok: true, result: matched.collect { [file: it.file, range: it.range] }]
            }
        } else if (op == "callHierarchy") {
            state.rebuildIfNeeded()
            String f = req.file
            int ln = (int) req.line
            int ch = (int) req.character
            def target = state.declarations.find { d ->
                d.kind in ["method", "function", "constructor"] &&
                ((d.file == f && WorkspaceState.rangeContains(d.selectionRange, ln, ch)) ||
                 (d.file == f && WorkspaceState.rangeContains(d.range, ln, ch)))
            }
            if (target == null) {
                def byIdent = state.resolveDeclarationsAt(f, ln, ch).find { it.kind in ["method", "function", "constructor"] }
                target = byIdent
            }
            if (target == null) {
                resp = [ok: true, result: null]
            } else {
                def toNode = { Map m ->
                    [name: m.name, kind: m.kind, detail: m.detail, file: m.file, range: m.range, selectionRange: m.selectionRange]
                }
                Map incomingByCaller = [:].withDefault { [] }
                state.calls.findAll { it.calleeName == target.name }.each { c ->
                    incomingByCaller[c.caller.id] << c
                }
                List<Map> incoming = incomingByCaller.values().collect { List<Map> group ->
                    [node: toNode(group[0].caller), fromRanges: group.collect { it.callRange }]
                }
                Map outgoingByCallee = [:].withDefault { [] }
                state.calls.findAll { it.caller.id == target.id }.each { c ->
                    def calleeDecl = state.declarations.find { d -> d.kind in ["method", "function", "constructor"] && d.name == c.calleeName }
                    if (calleeDecl != null) {
                        outgoingByCallee[calleeDecl.id] << [decl: calleeDecl, callRange: c.callRange]
                    }
                }
                List<Map> outgoing = outgoingByCallee.values().collect { List<Map> group ->
                    [node: toNode(group[0].decl), fromRanges: group.collect { it.callRange }]
                }
                resp = [ok: true, result: [target: toNode(target), incoming: incoming, outgoing: outgoing]]
            }
        } else if (op == "hover") {
            def decls = state.resolveDeclarationsAt((String) req.file, (int) req.line, (int) req.character)
            if (decls.isEmpty()) {
                resp = [ok: true, result: null]
            } else {
                Map d = decls[0]
                String md = "```groovy\n${'$'}{d.signature}\n```"
                resp = [ok: true, result: [markdown: md, range: null]]
            }
        } else if (op == "completion") {
            state.rebuildIfNeeded()
            String f = req.file
            int ln = (int) req.line
            int ch = (int) req.character
            String text = state.docs[f] ?: ""
            List<String> lines = text.split("\n", -1).toList()
            String curLine = (ln >= 0 && ln < lines.size()) ? lines[ln] : ""
            String before = curLine.substring(0, Math.min(Math.max(0, ch), curLine.length()))
            def m = (before =~ /[A-Za-z0-9_]+${'$'}/)
            String prefix = m.find() ? m.group(0).toLowerCase() : ""
            def candidates = state.declarations.findAll { d ->
                (d.enclosingRange == null || (d.file == f && WorkspaceState.rangeContains(d.enclosingRange, ln, ch))) &&
                (!prefix || d.name.toLowerCase().startsWith(prefix))
            }.unique { "${'$'}{it.name}:${'$'}{it.kind}" }.take(80).collect { d ->
                [label: d.name, kind: d.kind, detail: d.detail, documentation: d.signature, insertText: d.name]
            }
            resp = [ok: true, result: [items: candidates]]
        } else if (op == "signatureHelp") {
            state.rebuildIfNeeded()
            String f = req.file
            int ln = (int) req.line
            int ch = (int) req.character
            String text = state.docs[f] ?: ""
            List<String> lines = text.split("\n", -1).toList()
            String curLine = (ln >= 0 && ln < lines.size()) ? lines[ln] : ""
            String before = curLine.substring(0, Math.min(Math.max(0, ch), curLine.length()))
            int depth = 0
            int commas = 0
            int openIdx = -1
            for (int i = before.length() - 1; i >= 0; i--) {
                char c = before.charAt(i)
                if (c == (')' as char)) depth++
                else if (c == ('(' as char)) {
                    if (depth == 0) { openIdx = i; break }
                    depth--
                } else if (c == (',' as char) && depth == 0) commas++
            }
            if (openIdx <= 0) {
                resp = [ok: true, result: null]
            } else {
                def fm = (before.substring(0, openIdx) =~ /([A-Za-z_][A-Za-z0-9_]*)\s*${'$'}/)
                if (!fm.find()) {
                    resp = [ok: true, result: null]
                } else {
                    String fnName = fm.group(1)
                    def methods = state.declarations.findAll { d ->
                        d.name == fnName && d.kind in ["method", "function", "constructor"]
                    }
                    if (methods.isEmpty()) {
                        resp = [ok: true, result: null]
                    } else {
                        def sigs = methods.collect { m ->
                            [
                                label: m.signature,
                                documentation: null,
                                parameters: (m.parameters ?: []).collect { p -> [label: p.label] }
                            ]
                        }
                        resp = [ok: true, result: [activeSignature: 0, activeParameter: commas, signatures: sigs]]
                    }
                }
            }
        } else if (op == "codeActions") {
            state.rebuildIfNeeded()
            String f = req.file
            String text = state.docs[f] ?: ""
            List<String> only = (req.only ?: []) as List<String>
            boolean wantOrganize = only.isEmpty() || only.any { it == "source" || it.startsWith("source.organizeImports") }
            List<Map> actions = []
            if (wantOrganize && text) {
                List<String> lines = text.split("\n", -1).toList()
                int firstImp = -1
                int lastImp = -1
                List<String> regularImps = []
                List<String> staticImps = []
                for (int i = 0; i < lines.size(); i++) {
                    String trimmed = lines[i].trim()
                    if (trimmed.startsWith("import ")) {
                        if (firstImp < 0) firstImp = i
                        lastImp = i
                        String clean = trimmed.replaceAll(/;+$/, '').replaceAll(/\s+/, ' ')
                        if (clean.startsWith("import static ")) staticImps << clean
                        else regularImps << clean
                    } else if (firstImp >= 0 && !trimmed.isEmpty() && !trimmed.startsWith("//")) {
                        break
                    }
                }
                if (firstImp >= 0) {
                    String bodyWithoutImports = (lines.subList(0, firstImp) + lines.subList(lastImp + 1, lines.size())).join("\n")
                    def isUsed = { String imp ->
                        if (imp.endsWith(".*")) return true
                        def aliasMatch = (imp =~ /\s+as\s+([A-Za-z_][A-Za-z0-9_]*)${'$'}/)
                        String sym = aliasMatch.find() ? aliasMatch.group(1) : imp.tokenize('.').last()
                        return (bodyWithoutImports =~ /(?<![A-Za-z0-9_${'$'}])${'$'}{java.util.regex.Pattern.quote(sym)}(?![A-Za-z0-9_${'$'}])/).find()
                    }
                    List<String> keptReg = regularImps.unique().findAll(isUsed).sort()
                    List<String> keptStat = staticImps.unique().findAll(isUsed).sort()
                    List<String> combined = []
                    combined.addAll(keptReg)
                    if (!keptReg.isEmpty() && !keptStat.isEmpty()) combined << ""
                    combined.addAll(keptStat)
                    String existingBlock = lines.subList(firstImp, lastImp + 1).join("\n")
                    String newBlock = combined.join("\n")
                    if (newBlock != existingBlock) {
                        Map editRange = combined.isEmpty() && lastImp + 1 < lines.size()
                            ? WorkspaceState.mkRange(firstImp, 0, lastImp + 1, 0)
                            : WorkspaceState.mkRange(firstImp, 0, lastImp, lines[lastImp].length())
                        actions << [
                            title: "Organize Groovy imports",
                            kind: "source.organizeImports",
                            isPreferred: true,
                            edits: [[file: f, textEdits: [[range: editRange, newText: newBlock]]]]
                        ]
                    }
                }
            }
            resp = [ok: true, result: actions]
        } else if (op == "rename") {
            state.rebuildIfNeeded()
            String f = req.file
            int ln = (int) req.line
            int ch = (int) req.character
            String newName = ((String) (req.newName ?: "")).trim()
            String ident = state.identifierAt(f, ln, ch)
            if (!ident || !(newName ==~ /[A-Za-z_][A-Za-z0-9_]*/)) {
                resp = [ok: true, result: [edits: [], reason: "Place cursor on a valid Groovy symbol identifier."]]
            } else {
                def decls = state.resolveDeclarationsAt(f, ln, ch)
                if (decls.isEmpty()) {
                    resp = [ok: true, result: [edits: [], reason: "No workspace Groovy declaration resolved for '${'$'}ident'."]]
                } else {
                    def localScope = decls.find { it.enclosingRange != null }?.enclosingRange
                    def matched = state.references.findAll { r ->
                        r.name == ident &&
                        (localScope == null || (r.file == f && WorkspaceState.rangeContains(localScope, r.range.startLine, r.range.startCharacter)))
                    }.unique { "${'$'}{it.file}:${'$'}{it.range.startLine}:${'$'}{it.range.startCharacter}" }
                    Map byFile = matched.groupBy { it.file }
                    List<Map> fileEdits = byFile.collect { String targetFile, List<Map> refs ->
                        [file: targetFile, textEdits: refs.collect { [range: it.range, newText: newName] }]
                    }
                    resp = [ok: true, result: [edits: fileEdits]]
                }
            }
        } else if (op == "extract") {
            String f = req.file
            String text = state.docs[f] ?: ""
            int sl = (int) req.startLine
            int sc = (int) req.startCharacter
            int el = (int) req.endLine
            int ec = (int) req.endCharacter
            String kind = req.kind ?: "variable"
            String newName = ((String) (req.newName ?: (kind == "function" ? "extractedHelper" : "extractedValue"))).trim()
            List<String> lines = text.split("\n", -1).toList()
            if (sl < 0 || el >= lines.size() || (sl == el && ec <= sc) || !(newName ==~ /[A-Za-z_][A-Za-z0-9_]*/)) {
                resp = [ok: true, result: [edits: [], reason: "Select a non-empty Groovy expression and valid identifier."]]
            } else {
                String exprText
                if (sl == el) {
                    exprText = lines[sl].substring(Math.min(sc, lines[sl].length()), Math.min(ec, lines[sl].length()))
                } else {
                    List<String> parts = [lines[sl].substring(Math.min(sc, lines[sl].length()))]
                    for (int i = sl + 1; i < el; i++) parts << lines[i]
                    parts << lines[el].substring(0, Math.min(ec, lines[el].length()))
                    exprText = parts.join("\n")
                }
                String trimmedExpr = exprText.trim()
                boolean exprValid = false
                if (trimmedExpr) {
                    def cfg = new CompilerConfiguration()
                    cfg.disabledGlobalASTTransformations = ["groovy.grape.GrabAnnotationTransformation"] as Set
                    def cu = new CompilationUnit(cfg)
                    cu.addSource("ExprCheck.groovy", "def __probe = (${'$'}trimmedExpr)\n")
                    try {
                        cu.compile(Phases.CONVERSION)
                        exprValid = true
                    } catch (Throwable ignored) {
                        exprValid = false
                    }
                }
                if (!exprValid) {
                    resp = [ok: true, result: [edits: [], reason: "Selected Groovy text is not a valid standalone expression."]]
                } else {
                    String indent = (lines[sl] =~ /^(\s*)/)[0][1]
                    String declLine = kind == "function"
                        ? "${'$'}{indent}def ${'$'}newName = { -> return ${'$'}trimmedExpr }\n"
                        : "${'$'}{indent}def ${'$'}newName = ${'$'}trimmedExpr\n"
                    String replacementCall = kind == "function" ? "${'$'}newName()" : newName
                    List<Map> tEdits = [
                        [range: WorkspaceState.mkRange(sl, 0, sl, 0), newText: declLine],
                        [range: WorkspaceState.mkRange(sl, sc, el, ec), newText: replacementCall]
                    ]
                    resp = [ok: true, result: [edits: [[file: f, textEdits: tEdits]]]]
                }
            }
        } else {
            resp = [ok: false, error: "Unsupported op: ${'$'}op"]
        }
    } catch (Throwable t) {
        resp = [ok: false, error: (t.message ?: t.class.simpleName)]
    }
    System.out.println("RFK_JSON:" + JsonOutput.toJson(resp))
    System.out.flush()
}
""".trimIndent()
    }
}
