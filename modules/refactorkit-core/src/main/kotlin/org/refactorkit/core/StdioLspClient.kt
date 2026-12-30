package org.refactorkit.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded stdio JSON-RPC 2.0 client for LSP proposal providers (`rust-analyzer`,
 * `pyright-langserver`, etc.).
 *
 * Server responses are strictly read-only proposals converted into validated
 * RefactorKit locations/edits; this client never writes to workspace files.
 */
class StdioLspClient(
    command: List<String>,
    workingDirectory: Path,
    environment: Map<String, String>,
    private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
) : Closeable {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonRpcResponse>>()
    private val openedDocuments = ConcurrentHashMap<String, Pair<Int, String>>()
    private val writeLock = Any()
    private val process: Process
    private val input: BufferedInputStream
    private val output: BufferedOutputStream
    private val readerThread: Thread
    private val stderrBuffer = ByteArrayOutputStream()
    private val stderrThread: Thread
    @Volatile
    private var closed = false

    init {
        val builder = ProcessBuilder(command)
        builder.directory(workingDirectory.toAbsolutePath().normalize().toFile())
        val env = builder.environment()
        env.clear()
        env.putAll(environment)
        process = builder.start()
        input = BufferedInputStream(process.inputStream)
        output = BufferedOutputStream(process.outputStream)
        stderrThread = Thread({
            val buf = ByteArray(4_096)
            var total = 0
            while (total < MAX_STDERR_BYTES) {
                val read = runCatching { process.errorStream.read(buf, 0, minOf(buf.size, MAX_STDERR_BYTES - total)) }
                    .getOrDefault(-1)
                if (read <= 0) break
                synchronized(stderrBuffer) { stderrBuffer.write(buf, 0, read) }
                total += read
            }
        }, "refactorkit-lsp-stderr").apply { isDaemon = true; start() }
        readerThread = Thread(::readLoop, "refactorkit-lsp-reader").apply { isDaemon = true; start() }
    }

    fun initialize(rootPath: Path, timeoutMs: Long = DEFAULT_TIMEOUT_MS): JsonElement? {
        val rootUri = rootPath.toAbsolutePath().normalize().toUri().toString()
        val params = buildJsonObject {
            put("processId", ProcessHandle.current().pid())
            put("rootUri", rootUri)
            put("capabilities", buildJsonObject {
                put("workspace", buildJsonObject {
                    put("applyEdit", false)
                    put("symbol", buildJsonObject { put("dynamicRegistration", false) })
                    put("workspaceEdit", buildJsonObject {
                        put("documentChanges", true)
                    })
                })
                put("textDocument", buildJsonObject {
                    put("synchronization", buildJsonObject {
                        put("dynamicRegistration", false)
                        put("willSave", false)
                        put("didSave", false)
                    })
                    put("rename", buildJsonObject { put("prepareSupport", true) })
                    put("definition", buildJsonObject { put("dynamicRegistration", false) })
                    put("typeDefinition", buildJsonObject { put("dynamicRegistration", false) })
                    put("implementation", buildJsonObject { put("dynamicRegistration", false) })
                    put("references", buildJsonObject { put("dynamicRegistration", false) })
                    put("callHierarchy", buildJsonObject { put("dynamicRegistration", false) })
                    put("documentSymbol", buildJsonObject { put("hierarchicalDocumentSymbolSupport", true) })
                    put("hover", buildJsonObject {
                        put("dynamicRegistration", false)
                        put("contentFormat", buildJsonArray { add(JsonPrimitive("markdown")); add(JsonPrimitive("plaintext")) })
                    })
                    put("completion", buildJsonObject {
                        put("dynamicRegistration", false)
                        put("completionItem", buildJsonObject {
                            put("snippetSupport", false)
                            put("documentationFormat", buildJsonArray { add(JsonPrimitive("markdown")); add(JsonPrimitive("plaintext")) })
                        })
                    })
                    put("signatureHelp", buildJsonObject {
                        put("dynamicRegistration", false)
                        put("signatureInformation", buildJsonObject {
                            put("documentationFormat", buildJsonArray { add(JsonPrimitive("markdown")); add(JsonPrimitive("plaintext")) })
                            put("parameterInformation", buildJsonObject { put("labelOffsetSupport", true) })
                        })
                    })
                    put("codeAction", buildJsonObject {
                        put("dynamicRegistration", false)
                        put("resolveSupport", buildJsonObject {
                            put("properties", buildJsonArray { add(JsonPrimitive("edit")) })
                        })
                        put("codeActionLiteralSupport", buildJsonObject {
                            put("codeActionKind", buildJsonObject {
                                put("valueSet", buildJsonArray {
                                    add(JsonPrimitive("quickfix"))
                                    add(JsonPrimitive("refactor"))
                                    add(JsonPrimitive("refactor.extract"))
                                    add(JsonPrimitive("refactor.inline"))
                                    add(JsonPrimitive("refactor.rewrite"))
                                    add(JsonPrimitive("source"))
                                    add(JsonPrimitive("source.organizeImports"))
                                })
                            })
                        })
                    })
                })
            })
            put("workspaceFolders", buildJsonArray {
                add(buildJsonObject {
                    put("uri", rootUri)
                    put("name", rootPath.fileName?.toString() ?: "workspace")
                })
            })
        }
        val result = request("initialize", params, timeoutMs)
        notify("initialized", buildJsonObject {})
        return result
    }

    fun isAlive(): Boolean = !closed && process.isAlive

    fun didOpen(path: Path, languageId: String, content: String, version: Int = 1) {
        val uri = path.toAbsolutePath().normalize().toUri().toString()
        openedDocuments[uri] = version to content
        notify("textDocument/didOpen", buildJsonObject {
            put("textDocument", buildJsonObject {
                put("uri", uri)
                put("languageId", languageId)
                put("version", version)
                put("text", content)
            })
        })
    }

    fun syncDocument(path: Path, languageId: String, content: String) {
        val uri = path.toAbsolutePath().normalize().toUri().toString()
        val existing = openedDocuments[uri]
        if (existing == null) {
            didOpen(path, languageId, content, 1)
            return
        }
        if (existing.second == content) return
        val nextVersion = existing.first + 1
        openedDocuments[uri] = nextVersion to content
        notify("textDocument/didChange", buildJsonObject {
            put("textDocument", buildJsonObject {
                put("uri", uri)
                put("version", nextVersion)
            })
            put("contentChanges", buildJsonArray {
                add(buildJsonObject { put("text", content) })
            })
        })
    }

    fun definition(path: Path, position: SourcePosition, workspaceRoot: Path, timeoutMs: Long = DEFAULT_TIMEOUT_MS): List<SourceLocation> {
        val result = request("textDocument/definition", textDocPositionParams(path, position), timeoutMs)
        return parseLocations(result, workspaceRoot)
    }

    fun typeDefinition(path: Path, position: SourcePosition, workspaceRoot: Path, timeoutMs: Long = DEFAULT_TIMEOUT_MS): List<SourceLocation> {
        val result = request("textDocument/typeDefinition", textDocPositionParams(path, position), timeoutMs)
        return parseLocations(result, workspaceRoot)
    }

    fun implementation(path: Path, position: SourcePosition, workspaceRoot: Path, timeoutMs: Long = DEFAULT_TIMEOUT_MS): List<SourceLocation> {
        val result = request("textDocument/implementation", textDocPositionParams(path, position), timeoutMs)
        return parseLocations(result, workspaceRoot)
    }

    fun references(
        path: Path,
        position: SourcePosition,
        workspaceRoot: Path,
        includeDeclaration: Boolean = true,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> {
        val params = buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", path.toAbsolutePath().normalize().toUri().toString()) })
            put("position", buildJsonObject {
                put("line", position.line)
                put("character", position.character)
            })
            put("context", buildJsonObject { put("includeDeclaration", includeDeclaration) })
        }
        val result = request("textDocument/references", params, timeoutMs)
        return parseLocations(result, workspaceRoot)
    }

    data class LspDocumentSymbol(
        val name: String,
        val kind: String,
        val detail: String?,
        val range: SourceRange,
        val selectionRange: SourceRange,
        val children: List<LspDocumentSymbol>,
    )

    data class LspWorkspaceSymbol(
        val name: String,
        val kind: String,
        val containerName: String?,
        val location: SourceLocation,
    )

    data class LspHoverResult(
        val markdown: String,
        val range: SourceRange?,
    )

    data class LspCompletionItem(
        val label: String,
        val kind: String,
        val detail: String?,
        val documentation: String?,
        val insertText: String,
        val filterText: String?,
        val sortText: String?,
        val replaceRange: SourceRange?,
    )

    data class LspCompletionResult(
        val isIncomplete: Boolean,
        val items: List<LspCompletionItem>,
    )

    data class LspParameterInfo(
        val label: String,
        val documentation: String?,
    )

    data class LspSignatureInfo(
        val label: String,
        val documentation: String?,
        val parameters: List<LspParameterInfo>,
    )

    data class LspSignatureHelpResult(
        val signatures: List<LspSignatureInfo>,
        val activeSignature: Int,
        val activeParameter: Int,
    )

    data class LspDiagnosticInput(
        val message: String,
        val range: SourceRange,
        val severity: Int = 1,
        val code: String? = null,
    )

    data class LspFileTextEdits(
        val path: Path,
        val edits: List<TextEdit>,
    )

    data class LspCodeAction(
        val title: String,
        val kind: String?,
        val isPreferred: Boolean,
        val edits: List<LspFileTextEdits>,
    )

    data class LspCallHierarchyNode(
        val name: String,
        val kind: String,
        val detail: String?,
        val file: Path,
        val range: SourceRange,
        val selectionRange: SourceRange,
    )

    data class LspCallHierarchyEdge(
        val node: LspCallHierarchyNode,
        val fromRanges: List<SourceRange>,
    )

    data class LspCallHierarchyResult(
        val target: LspCallHierarchyNode?,
        val incoming: List<LspCallHierarchyEdge>,
        val outgoing: List<LspCallHierarchyEdge>,
    )

    fun callHierarchy(
        path: Path,
        position: SourcePosition,
        direction: String = "both",
        workspaceRoot: Path,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): LspCallHierarchyResult {
        val root = workspaceRoot.toAbsolutePath().normalize()
        val prepared = request("textDocument/prepareCallHierarchy", textDocPositionParams(path, position), timeoutMs)
        val rawItems = (prepared as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val (primaryRaw, targetNode) = rawItems.firstNotNullOfOrNull { itemObj ->
            parseCallHierarchyNode(itemObj, root)?.let { itemObj to it }
        } ?: return LspCallHierarchyResult(target = null, incoming = emptyList(), outgoing = emptyList())

        val wantIncoming = direction == "incoming" || direction == "both"
        val wantOutgoing = direction == "outgoing" || direction == "both"

        val incomingEdges = if (wantIncoming) {
            val res = runCatching {
                request("callHierarchy/incomingCalls", buildJsonObject { put("item", primaryRaw) }, timeoutMs)
            }.getOrNull()
            parseCallHierarchyEdges(res, "from", root)
        } else {
            emptyList()
        }

        val outgoingEdges = if (wantOutgoing) {
            val res = runCatching {
                request("callHierarchy/outgoingCalls", buildJsonObject { put("item", primaryRaw) }, timeoutMs)
            }.getOrNull()
            parseCallHierarchyEdges(res, "to", root)
        } else {
            emptyList()
        }

        return LspCallHierarchyResult(
            target = targetNode,
            incoming = incomingEdges,
            outgoing = outgoingEdges,
        )
    }

    fun hover(
        path: Path,
        position: SourcePosition,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): LspHoverResult? {
        val result = request("textDocument/hover", textDocPositionParams(path, position), timeoutMs) ?: return null
        if (result is JsonNull) return null
        val obj = result as? JsonObject ?: return null
        val markdown = extractMarkupText(obj["contents"])?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val range = (obj["range"] as? JsonObject)?.let(::parseRange)
        return LspHoverResult(markdown.take(MAX_HOVER_CHARS), range)
    }

    fun completion(
        path: Path,
        position: SourcePosition,
        triggerCharacter: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): LspCompletionResult {
        val params = buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", path.toAbsolutePath().normalize().toUri().toString()) })
            put("position", buildJsonObject {
                put("line", position.line)
                put("character", position.character)
            })
            put("context", buildJsonObject {
                if (!triggerCharacter.isNullOrEmpty()) {
                    put("triggerKind", 2)
                    put("triggerCharacter", triggerCharacter.take(1))
                } else {
                    put("triggerKind", 1)
                }
            })
        }
        val result = request("textDocument/completion", params, timeoutMs)
        return parseCompletions(result)
    }

    fun signatureHelp(
        path: Path,
        position: SourcePosition,
        triggerCharacter: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): LspSignatureHelpResult? {
        val params = buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", path.toAbsolutePath().normalize().toUri().toString()) })
            put("position", buildJsonObject {
                put("line", position.line)
                put("character", position.character)
            })
            if (!triggerCharacter.isNullOrEmpty()) {
                put("context", buildJsonObject {
                    put("triggerKind", 2)
                    put("triggerCharacter", triggerCharacter.take(1))
                    put("isRetrigger", false)
                })
            }
        }
        val result = request("textDocument/signatureHelp", params, timeoutMs) ?: return null
        if (result is JsonNull) return null
        return parseSignatureHelp(result as? JsonObject ?: return null)
    }

    fun codeActions(
        path: Path,
        range: SourceRange,
        diagnostics: List<LspDiagnosticInput> = emptyList(),
        workspaceRoot: Path,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        only: List<String>? = null,
    ): List<LspCodeAction> {
        val params = buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", path.toAbsolutePath().normalize().toUri().toString()) })
            put("range", encodeRange(range))
            put("context", buildJsonObject {
                put("diagnostics", buildJsonArray {
                    for (diag in diagnostics.take(32)) {
                        add(buildJsonObject {
                            put("range", encodeRange(diag.range))
                            put("severity", diag.severity.coerceIn(1, 4))
                            put("message", diag.message.take(1024))
                            if (!diag.code.isNullOrBlank()) put("code", diag.code.take(128))
                        })
                    }
                })
                if (!only.isNullOrEmpty()) {
                    put("only", buildJsonArray {
                        for (kind in only) {
                            if (kind.isNotBlank()) add(JsonPrimitive(kind.trim()))
                        }
                    })
                }
            })
        }
        val result = request("textDocument/codeAction", params, timeoutMs)
        return parseCodeActions(result, workspaceRoot, timeoutMs)
    }

    fun documentSymbols(
        path: Path,
        workspaceRoot: Path,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): List<LspDocumentSymbol> {
        val params = buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", path.toAbsolutePath().normalize().toUri().toString()) })
        }
        val result = request("textDocument/documentSymbol", params, timeoutMs)
        return parseDocumentSymbols(result, workspaceRoot)
    }

    fun workspaceSymbols(
        query: String,
        workspaceRoot: Path,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): List<LspWorkspaceSymbol> {
        val params = buildJsonObject { put("query", query) }
        val result = request("workspace/symbol", params, timeoutMs)
        return parseWorkspaceSymbols(result, workspaceRoot)
    }

    fun rename(
        path: Path,
        position: SourcePosition,
        newName: String,
        workspaceRoot: Path,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): WorkspaceEdit? {
        val params = buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", path.toAbsolutePath().normalize().toUri().toString()) })
            put("position", buildJsonObject {
                put("line", position.line)
                put("character", position.character)
            })
            put("newName", newName)
        }
        val result = request("textDocument/rename", params, timeoutMs) ?: return null
        if (result is JsonNull) return null
        return parseWorkspaceEdit(result.jsonObject, workspaceRoot)
    }

    fun request(method: String, params: JsonElement?, timeoutMs: Long = DEFAULT_TIMEOUT_MS): JsonElement? {
        val id = nextId.getAndIncrement()
        val future = CompletableFuture<JsonRpcResponse>()
        pending[id] = future
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            if (params != null) put("params", params)
        }
        sendMessage(payload.toString())
        val response = try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (ex: Exception) {
            pending.remove(id)
            throw IOException("LSP request '$method' failed or timed out: ${ex.message}", ex)
        }
        val error = response.error
        if (error != null) {
            throw IOException("LSP request '$method' returned error ${error.code}: ${error.message}")
        }
        return response.result
    }

    fun notify(method: String, params: JsonElement?) {
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            if (params != null) put("params", params)
        }
        sendMessage(payload.toString())
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { request("shutdown", null, 3_000L) }
        runCatching { notify("exit", null) }
        runCatching { process.waitFor(2_000L, TimeUnit.MILLISECONDS) }
        if (process.isAlive) process.destroyForcibly()
        val err = IOException("LSP client closed")
        pending.values.forEach { it.completeExceptionally(err) }
        pending.clear()
        runCatching { input.close() }
        runCatching { output.close() }
    }

    private fun textDocPositionParams(path: Path, position: SourcePosition) = buildJsonObject {
        put("textDocument", buildJsonObject { put("uri", path.toAbsolutePath().normalize().toUri().toString()) })
        put("position", buildJsonObject {
            put("line", position.line)
            put("character", position.character)
        })
    }

    private fun sendMessage(body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val header = "Content-Length: ${bytes.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        synchronized(writeLock) {
            output.write(header)
            output.write(bytes)
            output.flush()
        }
    }

    private fun readLoop() {
        try {
            while (!closed) {
                val length = readContentLength() ?: break
                if (length < 0 || length > maxFrameBytes) {
                    throw IOException("LSP frame length out of bounds: $length")
                }
                val body = ByteArray(length)
                var offset = 0
                while (offset < length) {
                    val read = input.read(body, offset, length - offset)
                    if (read < 0) throw IOException("Unexpected EOF while reading LSP frame")
                    offset += read
                }
                val obj = runCatching { json.parseToJsonElement(String(body, StandardCharsets.UTF_8)).jsonObject }
                    .getOrNull() ?: continue
                val idElem = obj["id"]
                val method = obj["method"]?.jsonPrimitive?.content
                if (method != null && idElem != null && idElem !is JsonNull) {
                    handleServerRequest(idElem, method, obj["params"])
                } else if (idElem != null && idElem !is JsonNull) {
                    val id = idElem.jsonPrimitive.intOrNull ?: continue
                    val response = json.decodeFromJsonElement(JsonRpcResponse.serializer(), obj)
                    pending.remove(id)?.complete(response)
                }
            }
        } catch (ex: Exception) {
            if (!closed) {
                pending.values.forEach { it.completeExceptionally(ex) }
                pending.clear()
            }
        }
    }

    private fun handleServerRequest(id: JsonElement, method: String, params: JsonElement?) {
        val result: JsonElement = when (method) {
            "workspace/configuration" -> {
                val count = (params as? JsonObject)?.get("items")?.jsonArray?.size ?: 0
                buildJsonArray { repeat(count) { add(JsonNull) } }
            }
            else -> JsonNull
        }
        val reply = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }
        runCatching { sendMessage(reply.toString()) }
    }

    private fun readContentLength(): Int? {
        var contentLength: Int? = null
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) {
                val text = line.toString(StandardCharsets.US_ASCII).trimEnd('\r')
                line.reset()
                if (text.isEmpty()) return contentLength
                if (text.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = text.substringAfter(':').trim().toIntOrNull()
                }
            } else {
                if (line.size() > 4_096) throw IOException("LSP header line exceeded limit")
                line.write(b)
            }
        }
    }

    private fun parseLocations(element: JsonElement?, workspaceRoot: Path): List<SourceLocation> {
        if (element == null || element is JsonNull) return emptyList()
        val items: List<JsonObject> = when (element) {
            is JsonArray -> element.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(element)
            else -> emptyList()
        }
        val root = workspaceRoot.toAbsolutePath().normalize()
        return items.mapNotNull { obj ->
            val uriStr = obj["uri"]?.jsonPrimitive?.content ?: obj["targetUri"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val rangeObj = (obj["range"] ?: obj["targetSelectionRange"] ?: obj["targetRange"]) as? JsonObject ?: return@mapNotNull null
            val relPath = uriToWorkspaceRelative(uriStr, root) ?: return@mapNotNull null
            val range = parseRange(rangeObj) ?: return@mapNotNull null
            SourceLocation(relPath, range)
        }
    }

    private fun parseWorkspaceEdit(obj: JsonObject, workspaceRoot: Path): WorkspaceEdit {
        val root = workspaceRoot.toAbsolutePath().normalize()
        val editsByPath = linkedMapOf<Path, MutableList<TextEdit>>()
        val changes = obj["changes"] as? JsonObject
        if (changes != null) {
            for ((uriStr, editElem) in changes) {
                val relPath = uriToWorkspaceRelative(uriStr, root)
                    ?: throw IOException("Refusing LSP edit outside workspace root: $uriStr")
                val list = editsByPath.getOrPut(relPath) { mutableListOf() }
                for (entry in editElem.jsonArray) {
                    val te = entry.jsonObject
                    val range = parseRange(te.getValue("range").jsonObject) ?: continue
                    val newText = te.getValue("newText").jsonPrimitive.content
                    list += TextEdit(range, newText)
                }
            }
        }
        val docChanges = obj["documentChanges"] as? JsonArray
        if (docChanges != null) {
            for (entry in docChanges) {
                val dc = entry.jsonObject
                if (dc["kind"] != null) {
                    throw IOException("Unsupported LSP resource operation in rename edit: ${dc["kind"]}")
                }
                val uriStr = dc.getValue("textDocument").jsonObject.getValue("uri").jsonPrimitive.content
                val relPath = uriToWorkspaceRelative(uriStr, root)
                    ?: throw IOException("Refusing LSP edit outside workspace root: $uriStr")
                val list = editsByPath.getOrPut(relPath) { mutableListOf() }
                for (teElem in dc.getValue("edits").jsonArray) {
                    val te = teElem.jsonObject
                    val range = parseRange(te.getValue("range").jsonObject) ?: continue
                    val newText = te.getValue("newText").jsonPrimitive.content
                    list += TextEdit(range, newText)
                }
            }
        }
        val fileEdits = editsByPath.entries.map { (path, edits) ->
            FileEdit.Modify(path = path, textEdits = edits)
        }
        return WorkspaceEdit(edits = fileEdits)
    }

    private fun parseDocumentSymbols(element: JsonElement?, workspaceRoot: Path): List<LspDocumentSymbol> {
        val arr = element as? JsonArray ?: return emptyList()
        val root = workspaceRoot.toAbsolutePath().normalize()
        var budget = 500

        fun parseNode(obj: JsonObject, depth: Int): LspDocumentSymbol? {
            if (budget <= 0 || depth > 8) return null
            val name = obj["name"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val kindNum = obj["kind"]?.jsonPrimitive?.intOrNull ?: 13
            val kind = symbolKindName(kindNum)
            // Hierarchical DocumentSymbol shape has `range` + `selectionRange`
            val directRangeObj = obj["range"] as? JsonObject
            if (directRangeObj != null) {
                val range = parseRange(directRangeObj) ?: return null
                val selRange = (obj["selectionRange"] as? JsonObject)?.let(::parseRange) ?: range
                val detail = (obj["detail"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                budget -= 1
                val children = (obj["children"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonObject)?.let { child -> parseNode(child, depth + 1) } }
                    ?: emptyList()
                return LspDocumentSymbol(name, kind, detail, range, selRange, children)
            }
            // Flat SymbolInformation fallback shape has `location.uri` + `location.range`
            val locObj = obj["location"] as? JsonObject ?: return null
            val uriStr = locObj["uri"]?.jsonPrimitive?.content ?: return null
            if (uriToWorkspaceRelative(uriStr, root) == null) return null
            val range = (locObj["range"] as? JsonObject)?.let(::parseRange) ?: return null
            val container = (obj["containerName"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            budget -= 1
            return LspDocumentSymbol(name, kind, container, range, range, emptyList())
        }

        return arr.mapNotNull { (it as? JsonObject)?.let { obj -> parseNode(obj, 0) } }
    }

    private fun parseWorkspaceSymbols(element: JsonElement?, workspaceRoot: Path): List<LspWorkspaceSymbol> {
        val arr = element as? JsonArray ?: return emptyList()
        val root = workspaceRoot.toAbsolutePath().normalize()
        val out = ArrayList<LspWorkspaceSymbol>()
        for (item in arr) {
            if (out.size >= 100) break
            val obj = item as? JsonObject ?: continue
            val name = obj["name"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val kindNum = obj["kind"]?.jsonPrimitive?.intOrNull ?: 13
            val container = (obj["containerName"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            val locObj = obj["location"] as? JsonObject ?: continue
            val uriStr = locObj["uri"]?.jsonPrimitive?.content ?: continue
            val relPath = uriToWorkspaceRelative(uriStr, root) ?: continue
            val rangeObj = locObj["range"] as? JsonObject
            val range = if (rangeObj != null) {
                parseRange(rangeObj) ?: continue
            } else {
                SourceRange(SourcePosition(0, 0), SourcePosition(0, 0))
            }
            out += LspWorkspaceSymbol(name, symbolKindName(kindNum), container, SourceLocation(relPath, range))
        }
        return out
    }

    private fun symbolKindName(kind: Int): String = when (kind) {
        1 -> "file"
        2 -> "module"
        3 -> "namespace"
        4 -> "package"
        5 -> "class"
        6 -> "method"
        7 -> "property"
        8 -> "field"
        9 -> "constructor"
        10 -> "enum"
        11 -> "interface"
        12 -> "function"
        13 -> "variable"
        14 -> "constant"
        15 -> "string"
        16 -> "number"
        17 -> "boolean"
        18 -> "array"
        19 -> "object"
        20 -> "key"
        21 -> "null"
        22 -> "enum-member"
        23 -> "struct"
        24 -> "event"
        25 -> "operator"
        26 -> "type-parameter"
        else -> "symbol"
    }

    private fun completionKindName(kind: Int?): String = when (kind) {
        1 -> "text"
        2 -> "method"
        3 -> "function"
        4 -> "constructor"
        5 -> "field"
        6 -> "variable"
        7 -> "class"
        8 -> "interface"
        9 -> "module"
        10 -> "property"
        11 -> "unit"
        12 -> "value"
        13 -> "enum"
        14 -> "keyword"
        15 -> "snippet"
        16 -> "color"
        17 -> "file"
        18 -> "reference"
        19 -> "folder"
        20 -> "enum-member"
        21 -> "constant"
        22 -> "struct"
        23 -> "event"
        24 -> "operator"
        25 -> "type-parameter"
        else -> "text"
    }

    private fun extractMarkupText(elem: JsonElement?): String? = when (elem) {
        null, is JsonNull -> null
        is JsonPrimitive -> if (elem.isString) elem.content else null
        is JsonArray -> elem.mapNotNull(::extractMarkupText).filter { it.isNotBlank() }.joinToString("\n\n")
        is JsonObject -> {
            val lang = (elem["language"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            val value = (elem["value"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (value == null) null
            else if (!lang.isNullOrEmpty()) "```$lang\n$value\n```"
            else value
        }
    }

    private fun stripLspSnippetTabstops(raw: String): String =
        raw
            .replace(Regex("""\$\{\d+:([^}]*)\}"""), "$1")
            .replace(Regex("""\$\{\d+\}"""), "")
            .replace(Regex("""\$\d+"""), "")

    private fun parseCompletions(element: JsonElement?): LspCompletionResult {
        if (element == null || element is JsonNull) return LspCompletionResult(isIncomplete = false, items = emptyList())
        val (rawItems, rawIncomplete) = when (element) {
            is JsonArray -> element to false
            is JsonObject -> (element["items"] as? JsonArray ?: JsonArray(emptyList())) to
                ((element["isIncomplete"] as? JsonPrimitive)?.booleanOrNull ?: false)
            else -> return LspCompletionResult(isIncomplete = false, items = emptyList())
        }
        val items = ArrayList<LspCompletionItem>(minOf(rawItems.size, MAX_COMPLETION_ITEMS))
        for (entry in rawItems) {
            if (items.size >= MAX_COMPLETION_ITEMS) break
            val obj = entry as? JsonObject ?: continue
            val label = (obj["label"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            val kind = completionKindName((obj["kind"] as? JsonPrimitive)?.intOrNull)
            val detail = (obj["detail"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                ?.take(512)
            val doc = extractMarkupText(obj["documentation"])?.trim()?.takeIf { it.isNotEmpty() }?.take(4096)
            val textEdit = obj["textEdit"] as? JsonObject
            val editRange = (textEdit?.get("range") as? JsonObject ?: textEdit?.get("replace") as? JsonObject)?.let(::parseRange)
            val rawInsert = ((textEdit?.get("newText") as? JsonPrimitive)?.takeIf { it.isString }?.content)
                ?: ((obj["insertText"] as? JsonPrimitive)?.takeIf { it.isString }?.content)
                ?: label
            val insertFormat = (obj["insertTextFormat"] as? JsonPrimitive)?.intOrNull
            val insertText = (if (insertFormat == 2) stripLspSnippetTabstops(rawInsert) else rawInsert).take(4096)
            val filterText = (obj["filterText"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.take(256)
            val sortText = (obj["sortText"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.take(256)
            items += LspCompletionItem(
                label = label.take(256),
                kind = kind,
                detail = detail,
                documentation = doc,
                insertText = insertText,
                filterText = filterText,
                sortText = sortText,
                replaceRange = editRange,
            )
        }
        return LspCompletionResult(
            isIncomplete = rawIncomplete || rawItems.size > MAX_COMPLETION_ITEMS,
            items = items,
        )
    }

    private fun parseSignatureHelp(obj: JsonObject): LspSignatureHelpResult? {
        val rawSigs = obj["signatures"] as? JsonArray ?: return null
        if (rawSigs.isEmpty()) return null
        val signatures = ArrayList<LspSignatureInfo>(minOf(rawSigs.size, 16))
        for (entry in rawSigs.take(16)) {
            val sObj = entry as? JsonObject ?: continue
            val sigLabel = (sObj["label"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            val sigDoc = extractMarkupText(sObj["documentation"])?.trim()?.takeIf { it.isNotEmpty() }?.take(4096)
            val rawParams = sObj["parameters"] as? JsonArray ?: JsonArray(emptyList())
            val params = rawParams.take(32).mapNotNull { pElem ->
                val pObj = pElem as? JsonObject ?: return@mapNotNull null
                val pLabelElem = pObj["label"]
                val pLabel = when (pLabelElem) {
                    is JsonPrimitive -> if (pLabelElem.isString) pLabelElem.content else null
                    is JsonArray -> if (pLabelElem.size == 2) {
                        val s = pLabelElem[0].jsonPrimitive.intOrNull
                        val e = pLabelElem[1].jsonPrimitive.intOrNull
                        if (s != null && e != null && s >= 0 && e >= s && e <= sigLabel.length) sigLabel.substring(s, e)
                        else null
                    } else null
                    else -> null
                }?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val pDoc = extractMarkupText(pObj["documentation"])?.trim()?.takeIf { it.isNotEmpty() }?.take(2048)
                LspParameterInfo(pLabel.take(256), pDoc)
            }
            signatures += LspSignatureInfo(sigLabel.take(1024), sigDoc, params)
        }
        if (signatures.isEmpty()) return null
        val activeSig = ((obj["activeSignature"] as? JsonPrimitive)?.intOrNull ?: 0).coerceIn(0, signatures.size - 1)
        val activeParam = ((obj["activeParameter"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0)
        return LspSignatureHelpResult(signatures, activeSig, activeParam)
    }

    private fun parseCallHierarchyNode(obj: JsonObject, root: Path): LspCallHierarchyNode? {
        val name = (obj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val uriStr = (obj["uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val relPath = uriToWorkspaceRelative(uriStr, root) ?: return null
        val range = (obj["range"] as? JsonObject)?.let(::parseRange) ?: return null
        val selRange = (obj["selectionRange"] as? JsonObject)?.let(::parseRange) ?: range
        val kind = symbolKindName((obj["kind"] as? JsonPrimitive)?.intOrNull ?: 12)
        val detail = (obj["detail"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?.take(256)
        return LspCallHierarchyNode(
            name = name.take(160),
            kind = kind,
            detail = detail,
            file = relPath,
            range = range,
            selectionRange = selRange,
        )
    }

    private fun parseCallHierarchyEdges(
        element: JsonElement?,
        peerKey: String,
        root: Path,
    ): List<LspCallHierarchyEdge> {
        val arr = element as? JsonArray ?: return emptyList()
        val out = ArrayList<LspCallHierarchyEdge>()
        for (entry in arr) {
            if (out.size >= 100) break
            val obj = entry as? JsonObject ?: continue
            val peerObj = obj[peerKey] as? JsonObject ?: continue
            val node = parseCallHierarchyNode(peerObj, root) ?: continue
            val fromRanges = (obj["fromRanges"] as? JsonArray)
                ?.take(16)
                ?.mapNotNull { (it as? JsonObject)?.let(::parseRange) }
                .orEmpty()
                .ifEmpty { listOf(node.selectionRange) }
            out += LspCallHierarchyEdge(node = node, fromRanges = fromRanges)
        }
        return out
    }

    private fun parseCodeActions(
        element: JsonElement?,
        workspaceRoot: Path,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): List<LspCodeAction> {
        val arr = element as? JsonArray ?: return emptyList()
        val actions = ArrayList<LspCodeAction>()
        var resolveAttempts = 0
        for (entry in arr) {
            if (actions.size >= 32) break
            val obj = entry as? JsonObject ?: continue
            val title = (obj["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            var editObj = obj["edit"] as? JsonObject
            if (editObj == null && obj["data"] != null && obj["data"] !is JsonNull && resolveAttempts < 8) {
                resolveAttempts += 1
                val resolved = runCatching {
                    request("codeAction/resolve", obj, minOf(timeoutMs, 10_000L)) as? JsonObject
                }.getOrNull()
                editObj = resolved?.get("edit") as? JsonObject
            }
            if (editObj == null) continue
            val wsEdit = runCatching { parseWorkspaceEdit(editObj, workspaceRoot) }.getOrNull() ?: continue
            val fileEdits = wsEdit.edits.mapNotNull { fe ->
                (fe as? FileEdit.Modify)?.takeIf { it.textEdits.isNotEmpty() }?.let {
                    LspFileTextEdits(it.path, it.textEdits)
                }
            }
            if (fileEdits.isEmpty()) continue
            val kind = (obj["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            val isPreferred = (obj["isPreferred"] as? JsonPrimitive)?.booleanOrNull ?: false
            actions += LspCodeAction(
                title = title.take(256),
                kind = kind?.take(64),
                isPreferred = isPreferred,
                edits = fileEdits,
            )
        }
        return actions
    }

    private fun encodeRange(range: SourceRange): JsonObject = buildJsonObject {
        put("start", buildJsonObject {
            put("line", range.start.line)
            put("character", range.start.character)
        })
        put("end", buildJsonObject {
            put("line", range.end.line)
            put("character", range.end.character)
        })
    }

    private fun uriToWorkspaceRelative(uriStr: String, root: Path): Path? {
        val uri = runCatching { URI.create(uriStr) }.getOrNull() ?: return null
        if (uri.scheme != "file") return null
        val abs = runCatching { Path.of(uri).toAbsolutePath().normalize() }.getOrNull() ?: return null
        return if (abs.startsWith(root)) root.relativize(abs) else null
    }

    private fun parseRange(obj: JsonObject): SourceRange? {
        val start = obj["start"] as? JsonObject ?: return null
        val end = obj["end"] as? JsonObject ?: return null
        val sLine = (start["line"]?.jsonPrimitive?.int ?: return null).coerceAtLeast(0)
        val sChar = (start["character"]?.jsonPrimitive?.int ?: return null).coerceAtLeast(0)
        val eLine = (end["line"]?.jsonPrimitive?.int ?: return null).coerceAtLeast(sLine)
        val eCharRaw = (end["character"]?.jsonPrimitive?.int ?: return null).coerceAtLeast(0)
        val eChar = if (eLine == sLine && eCharRaw < sChar) sChar else eCharRaw
        return SourceRange(SourcePosition(sLine, sChar), SourcePosition(eLine, eChar))
    }

    companion object {
        const val DEFAULT_MAX_FRAME_BYTES: Int = 8 * 1024 * 1024
        const val DEFAULT_TIMEOUT_MS: Long = 30_000L
        private const val MAX_STDERR_BYTES: Int = 1 * 1024 * 1024
        private const val MAX_HOVER_CHARS: Int = 16_384
        private const val MAX_COMPLETION_ITEMS: Int = 150
    }
}
