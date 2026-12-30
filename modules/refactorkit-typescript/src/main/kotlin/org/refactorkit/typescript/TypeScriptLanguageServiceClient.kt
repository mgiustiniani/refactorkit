package org.refactorkit.typescript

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
import kotlinx.serialization.json.put
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ExternalFileEditProposal
import org.refactorkit.core.ExternalWorkspaceEditNormalization
import org.refactorkit.core.ExternalWorkspaceEditNormalizer
import org.refactorkit.core.ExternalWorkspaceEditProposal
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
 * Persistent external-process TypeScript & JavaScript semantic and refactoring
 * proposal client backed directly by the official TypeScript Compiler API
 * (`ts.createLanguageService`).
 *
 * Supports bounded in-memory unsaved buffer overlays (`syncDocument`),
 * diagnostics, document/workspace symbols, Go to Definition, Go to Type Definition,
 * Go to Implementation, Find References, Call Hierarchy (incoming & outgoing),
 * Hover, Completion, Signature Help, Code Actions / Quick Fixes, Organize Imports
 * (`All`, `SortAndCombine`, `RemoveUnused`), Rename Symbol, Extract Variable /
 * Function, and Source File Relocation (`getEditsForFileRename`) without ever
 * mutating workspace files on disk.
 */
class TypeScriptLanguageServiceClient private constructor(
    private val toolchain: TypeScriptAutoToolchain,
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
        }, "refactorkit-ts-ls-stderr").apply {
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

    fun diagnostics(
        relativePath: Path? = null,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): List<Diagnostic> {
        val res = callWorker(
            buildJsonObject {
                put("op", "diagnostics")
                if (relativePath != null) {
                    put("file", ProtocolPath.serialize(relativePath.normalize()))
                }
            },
            timeoutMs,
        )
        return (res as? JsonArray)?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val message = obj.str("message") ?: return@mapNotNull null
            val sev = when (obj.str("severity")?.uppercase()) {
                "WARNING" -> Diagnostic.Severity.WARNING
                "INFO" -> Diagnostic.Severity.INFO
                else -> Diagnostic.Severity.ERROR
            }
            val code = obj.str("code")
            val file = safeRelPath(obj.str("file"))
            val range = parseRange(obj["range"] as? JsonObject)
            val loc = if (file != null && range != null) SourceLocation(file, range) else null
            Diagnostic(message = message, severity = sev, location = loc, code = code)
        }.orEmpty()
    }

    fun documentSymbols(
        relativePath: Path,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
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
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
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
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> = queryLocationsOp("definition", relativePath, position, true, timeoutMs)

    fun typeDefinition(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> = queryLocationsOp("typeDefinition", relativePath, position, true, timeoutMs)

    fun implementation(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> = queryLocationsOp("implementation", relativePath, position, true, timeoutMs)

    fun references(
        relativePath: Path,
        position: SourcePosition,
        includeDeclaration: Boolean = true,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> = queryLocationsOp("references", relativePath, position, includeDeclaration, timeoutMs)

    fun callHierarchy(
        relativePath: Path,
        position: SourcePosition,
        direction: String = "both",
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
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
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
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
        val markdown = res.str("markdown")?.takeIf { it.isNotBlank() } ?: return null
        return StdioLspClient.LspHoverResult(markdown, parseRange(res["range"] as? JsonObject))
    }

    fun completion(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String? = null,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspCompletionResult {
        val res = callWorker(
            buildJsonObject {
                put("op", "completion")
                put("file", ProtocolPath.serialize(relativePath.normalize()))
                put("line", position.line)
                put("character", position.character)
                if (triggerCharacter != null) put("triggerCharacter", triggerCharacter)
            },
            timeoutMs,
        ) as? JsonObject ?: return StdioLspClient.LspCompletionResult(false, emptyList())
        val isIncomplete = (res["isIncomplete"] as? JsonPrimitive)?.booleanOrNull ?: false
        val items = (res["items"] as? JsonArray)?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val label = obj.str("label") ?: return@mapNotNull null
            StdioLspClient.LspCompletionItem(
                label = label,
                kind = obj.str("kind") ?: "text",
                detail = obj.str("detail"),
                documentation = obj.str("documentation"),
                insertText = obj.str("insertText") ?: label,
                filterText = obj.str("filterText"),
                sortText = obj.str("sortText"),
                replaceRange = null,
            )
        }.orEmpty()
        return StdioLspClient.LspCompletionResult(isIncomplete, items)
    }

    fun signatureHelp(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String? = null,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspSignatureHelpResult? {
        val res = callWorker(
            buildJsonObject {
                put("op", "signatureHelp")
                put("file", ProtocolPath.serialize(relativePath.normalize()))
                put("line", position.line)
                put("character", position.character)
                if (triggerCharacter != null) put("triggerCharacter", triggerCharacter)
            },
            timeoutMs,
        ) as? JsonObject ?: return null
        val sigs = (res["signatures"] as? JsonArray)?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val label = obj.str("label") ?: return@mapNotNull null
            val params = (obj["parameters"] as? JsonArray)?.mapNotNull { pElem ->
                val pObj = pElem as? JsonObject ?: return@mapNotNull null
                val pLabel = pObj.str("label") ?: return@mapNotNull null
                StdioLspClient.LspParameterInfo(pLabel, pObj.str("documentation"))
            }.orEmpty()
            StdioLspClient.LspSignatureInfo(label, obj.str("documentation"), params)
        }.orEmpty()
        if (sigs.isEmpty()) return null
        return StdioLspClient.LspSignatureHelpResult(
            signatures = sigs,
            activeSignature = (res["activeSignature"] as? JsonPrimitive)?.intOrNull ?: 0,
            activeParameter = (res["activeParameter"] as? JsonPrimitive)?.intOrNull ?: 0,
        )
    }

    fun codeActions(
        relativePath: Path,
        range: SourceRange,
        diagnostics: List<StdioLspClient.LspDiagnosticInput>,
        only: List<String>? = null,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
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
                    put("only", buildJsonArray { for (o in only) add(JsonPrimitive(o)) })
                }
            },
            timeoutMs,
        )
        return (res as? JsonArray)?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val title = obj.str("title") ?: return@mapNotNull null
            val kind = obj.str("kind")
            val isPreferred = (obj["isPreferred"] as? JsonPrimitive)?.booleanOrNull ?: false
            val fileEdits = (obj["edits"] as? JsonArray)?.mapNotNull { feElem ->
                val feObj = feElem as? JsonObject ?: return@mapNotNull null
                val file = safeRelPath(feObj.str("file")) ?: return@mapNotNull null
                val edits = (feObj["edits"] as? JsonArray)?.mapNotNull { teElem ->
                    val teObj = teElem as? JsonObject ?: return@mapNotNull null
                    val r = parseRange(teObj["range"] as? JsonObject) ?: return@mapNotNull null
                    val newText = (teObj["newText"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
                    TextEdit(r, newText)
                }.orEmpty()
                if (edits.isEmpty()) null else StdioLspClient.LspFileTextEdits(file, edits)
            }.orEmpty()
            if (fileEdits.isEmpty()) null else StdioLspClient.LspCodeAction(title, kind, isPreferred, fileEdits)
        }.orEmpty()
    }

    fun previewOrganizeImports(
        snapshot: ProjectSnapshot,
        relativePath: Path,
        mode: String = "All",
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): PatchPlan {
        val normalizedMode = when (mode.trim()) {
            "", "All", "all" -> "All"
            "SortAndCombine", "sortAndCombine", "sort" -> "SortAndCombine"
            "RemoveUnused", "removeUnused", "unused" -> "RemoveUnused"
            else -> return refusedPlan(
                snapshot,
                "organizeImports",
                "Unsupported TypeScript organizeImports mode: $mode",
                "typescript.organizeImportsModeUnsupported",
            )
        }
        val fileStr = ProtocolPath.serialize(relativePath.normalize())
        val res = callWorker(
            buildJsonObject {
                put("op", "organizeImports")
                put("file", fileStr)
                put("mode", normalizedMode)
            },
            timeoutMs,
        ) as? JsonObject ?: return refusedPlan(
            snapshot,
            "organizeImports",
            "TypeScript LanguageService failed to compute organizeImports.",
            "typescript.organizeImportsUnavailable",
        )
        if ((res["refused"] as? JsonPrimitive)?.booleanOrNull == true) {
            return refusedPlan(
                snapshot,
                "organizeImports",
                res.str("message") ?: "Imports in $fileStr are already organized.",
                res.str("code") ?: "typescript.organizeImportsNoChanges",
            )
        }
        val proposals = parseFileChangeProposals(snapshot, res["fileChanges"] as? JsonArray)
        if (proposals == null || proposals.isEmpty()) {
            return refusedPlan(
                snapshot,
                "organizeImports",
                "Imports in $fileStr are already organized.",
                "typescript.organizeImportsNoChanges",
            )
        }
        return normalizeIntoPlan(
            snapshot = snapshot,
            proposals = proposals,
            operation = "organizeImports",
            summary = "Organize imports ($normalizedMode) in $fileStr",
            riskLevel = RiskLevel.LOW,
            warning = "TypeScript LanguageService organizeImports ($normalizedMode); staged compiler gate runs before WAL apply.",
            defaultRefusalCode = "typescript.organizeImportsRefused",
        )
    }

    fun previewRename(
        snapshot: ProjectSnapshot,
        relativePath: Path,
        position: SourcePosition,
        newName: String,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): PatchPlan {
        val fileStr = ProtocolPath.serialize(relativePath.normalize())
        val res = callWorker(
            buildJsonObject {
                put("op", "rename")
                put("file", fileStr)
                put("line", position.line)
                put("character", position.character)
                put("newName", newName)
            },
            timeoutMs,
        ) as? JsonObject ?: return refusedPlan(
            snapshot,
            "renameSymbol",
            "TypeScript LanguageService failed to compute rename.",
            "typescript.renameUnavailable",
        )
        if ((res["refused"] as? JsonPrimitive)?.booleanOrNull == true) {
            return refusedPlan(
                snapshot,
                "renameSymbol",
                res.str("message") ?: "Symbol at $fileStr:${position.line + 1}:${position.character + 1} cannot be renamed.",
                res.str("code") ?: "typescript.renameRefused",
            )
        }
        val proposals = parseFileChangeProposals(snapshot, res["fileChanges"] as? JsonArray)
        if (proposals == null || proposals.isEmpty()) {
            return refusedPlan(
                snapshot,
                "renameSymbol",
                "No rename occurrences resolved at $fileStr:${position.line + 1}:${position.character + 1}.",
                "typescript.renameEmpty",
            )
        }
        val oldSymbol = res.str("oldName") ?: "symbol"
        return normalizeIntoPlan(
            snapshot = snapshot,
            proposals = proposals,
            operation = "renameSymbol",
            summary = "Rename '$oldSymbol' to '$newName' across ${proposals.size} file(s)",
            riskLevel = RiskLevel.LOW,
            warning = "TypeScript Compiler API semantic rename; staged compiler gate runs before WAL apply.",
            defaultRefusalCode = "typescript.renameRefused",
        )
    }

    fun previewExtract(
        snapshot: ProjectSnapshot,
        relativePath: Path,
        range: SourceRange,
        kind: String,
        newName: String,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): PatchPlan {
        val opName = if (kind == "function") "extractFunction" else "extractVariable"
        val fileStr = ProtocolPath.serialize(relativePath.normalize())
        val res = callWorker(
            buildJsonObject {
                put("op", "extract")
                put("file", fileStr)
                put("startLine", range.start.line)
                put("startCharacter", range.start.character)
                put("endLine", range.end.line)
                put("endCharacter", range.end.character)
                put("kind", kind)
                put("newName", newName)
            },
            timeoutMs,
        ) as? JsonObject ?: return refusedPlan(
            snapshot,
            opName,
            "TypeScript LanguageService failed to compute Extract ${kind.replaceFirstChar(Char::uppercase)}.",
            "typescript.extractUnavailable",
        )
        if ((res["refused"] as? JsonPrimitive)?.booleanOrNull == true) {
            return refusedPlan(
                snapshot,
                opName,
                res.str("message") ?: "Selected range in $fileStr cannot be extracted as a $kind.",
                res.str("code") ?: "typescript.extractUnavailable",
            )
        }
        val proposals = parseFileChangeProposals(snapshot, res["fileChanges"] as? JsonArray)
        if (proposals == null || proposals.isEmpty()) {
            return refusedPlan(
                snapshot,
                opName,
                "TypeScript Extract ${kind.replaceFirstChar(Char::uppercase)} produced no edits.",
                "typescript.extractUnavailable",
            )
        }
        val desc = res.str("description") ?: "Extract $kind '$newName'"
        return normalizeIntoPlan(
            snapshot = snapshot,
            proposals = proposals,
            operation = opName,
            summary = "$desc ('$newName') in $fileStr",
            riskLevel = RiskLevel.MEDIUM,
            warning = "TypeScript Compiler API Extract Symbol; staged compiler gate runs before WAL apply.",
            defaultRefusalCode = "typescript.extractRefused",
        )
    }

    fun previewRelocateFile(
        snapshot: ProjectSnapshot,
        oldRelativePath: Path,
        newRelativePath: Path,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): PatchPlan {
        val oldNorm = oldRelativePath.normalize()
        val newNorm = newRelativePath.normalize()
        val oldStr = ProtocolPath.serialize(oldNorm)
        val newStr = ProtocolPath.serialize(newNorm)
        if (oldNorm == newNorm) {
            return refusedPlan(
                snapshot,
                "sourceFileRelocation",
                "Destination path matches source path: $oldStr",
                "typescript.relocateSamePath",
            )
        }
        if (!TypeScriptAutoToolchain.isManagedSourcePath(oldNorm) ||
            !TypeScriptAutoToolchain.isManagedSourcePath(newNorm)
        ) {
            return refusedPlan(
                snapshot,
                "sourceFileRelocation",
                "Source and destination must be recognized TypeScript or JavaScript files.",
                "typescript.relocateInvalidExtension",
            )
        }
        val root = snapshot.workspace.root.toAbsolutePath().normalize()
        val newDisk = root.resolve(newNorm).normalize()
        if (!newDisk.startsWith(root) || Files.exists(newDisk) ||
            snapshot.trackedFiles.any { it.path.normalize() == newNorm }
        ) {
            return refusedPlan(
                snapshot,
                "sourceFileRelocation",
                "Relocation destination already exists: $newStr",
                "typescript.relocateTargetExists",
            )
        }

        val res = callWorker(
            buildJsonObject {
                put("op", "relocateFile")
                put("file", oldStr)
                put("targetFile", newStr)
            },
            timeoutMs,
        ) as? JsonObject ?: return refusedPlan(
            snapshot,
            "sourceFileRelocation",
            "TypeScript LanguageService failed to compute getEditsForFileRename.",
            "typescript.relocateUnavailable",
        )
        if ((res["refused"] as? JsonPrimitive)?.booleanOrNull == true) {
            return refusedPlan(
                snapshot,
                "sourceFileRelocation",
                res.str("message") ?: "TypeScript refused source file relocation.",
                res.str("code") ?: "typescript.relocateRefused",
            )
        }
        val modifyProposals = parseFileChangeProposals(snapshot, res["fileChanges"] as? JsonArray)
            ?: return refusedPlan(
                snapshot,
                "sourceFileRelocation",
                "TypeScript returned malformed getEditsForFileRename edits.",
                "typescript.relocateMalformed",
            )
        val renameProposal = ExternalFileEditProposal.Rename(
            path = root.resolve(oldNorm).normalize(),
            newPath = newDisk,
        )
        return normalizeIntoPlan(
            snapshot = snapshot,
            proposals = modifyProposals + renameProposal,
            operation = "sourceFileRelocation",
            summary = "Relocate $oldStr to $newStr and rewrite ${modifyProposals.size} module import/export file(s)",
            riskLevel = RiskLevel.LOW,
            warning = "TypeScript getEditsForFileRename applied compiler-proven import/export updates; staged compiler gate runs before WAL apply.",
            defaultRefusalCode = "typescript.relocateRefused",
        )
    }

    private fun parseFileChangeProposals(
        snapshot: ProjectSnapshot,
        changesArray: JsonArray?,
    ): List<ExternalFileEditProposal.Modify>? {
        if (changesArray == null) return emptyList()
        val root = snapshot.workspace.root.toAbsolutePath().normalize()
        val result = mutableListOf<ExternalFileEditProposal.Modify>()
        for (elem in changesArray) {
            val fileObj = elem as? JsonObject ?: return null
            val relFile = safeRelPath(fileObj.str("file")) ?: return null
            val textEdits = (fileObj["edits"] as? JsonArray)?.map { teElem ->
                val teObj = teElem as? JsonObject ?: return null
                val range = parseRange(teObj["range"] as? JsonObject) ?: return null
                val newText = (teObj["newText"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                TextEdit(range, newText)
            }.orEmpty()
            if (textEdits.isNotEmpty()) {
                result += ExternalFileEditProposal.Modify(
                    path = root.resolve(relFile).normalize(),
                    edits = textEdits,
                )
            }
        }
        return result
    }

    private fun normalizeIntoPlan(
        snapshot: ProjectSnapshot,
        proposals: List<ExternalFileEditProposal>,
        operation: String,
        summary: String,
        riskLevel: RiskLevel,
        warning: String,
        defaultRefusalCode: String,
    ): PatchPlan {
        val normalization = ExternalWorkspaceEditNormalizer().normalize(
            snapshot,
            ExternalWorkspaceEditProposal(
                providerId = "ts-language-service",
                providerVersion = toolchain.typeScriptVersion,
                edits = proposals,
            ),
        )
        return when (normalization) {
            is ExternalWorkspaceEditNormalization.Accepted -> {
                val wsEdit = normalization.normalized.workspaceEdit
                if (wsEdit.edits.isEmpty()) {
                    refusedPlan(snapshot, operation, "No compiler changes were needed.", defaultRefusalCode)
                } else {
                    PatchPlan(
                        operation = operation,
                        status = PatchStatus.PREVIEW,
                        snapshotHash = snapshot.hash,
                        confidence = 1.0,
                        requiresUserApproval = true,
                        summary = summary,
                        affectedFiles = wsEdit.affectedFiles(),
                        workspaceEdit = wsEdit,
                        diagnosticsAfterPreview = emptyList(),
                        warnings = listOf(warning),
                        riskLevel = riskLevel,
                        evidence = RefactoringEvidence.COMPILER_PROVEN,
                    )
                }
            }
            is ExternalWorkspaceEditNormalization.Refused -> {
                val first = normalization.diagnostics.firstOrNull()
                refusedPlan(
                    snapshot,
                    operation,
                    normalization.diagnostics.joinToString("; ") { it.message },
                    first?.code ?: defaultRefusalCode,
                )
            }
        }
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
        )
        return (res as? JsonArray)?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val file = safeRelPath(obj.str("file")) ?: return@mapNotNull null
            val range = parseRange(obj["range"] as? JsonObject) ?: return@mapNotNull null
            SourceLocation(file, range)
        }.orEmpty()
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
        val kind = obj.str("kind") ?: "function"
        val file = safeRelPath(obj.str("file")) ?: return null
        val range = parseRange(obj["range"] as? JsonObject) ?: return null
        val selRange = parseRange(obj["selectionRange"] as? JsonObject) ?: range
        return StdioLspClient.LspCallHierarchyNode(name, kind, obj.str("detail"), file, range, selRange)
    }

    private fun parseHierarchyEdge(elem: JsonElement): StdioLspClient.LspCallHierarchyEdge? {
        val obj = elem as? JsonObject ?: return null
        val node = (obj["node"] as? JsonObject)?.let(::parseHierarchyNode) ?: return null
        val fromRanges = (obj["fromRanges"] as? JsonArray)?.mapNotNull { parseRange(it as? JsonObject) }.orEmpty()
        return StdioLspClient.LspCallHierarchyEdge(node, fromRanges)
    }

    private fun parseRange(obj: JsonObject?): SourceRange? {
        if (obj == null) return null
        val sLine = (obj["startLine"] as? JsonPrimitive)?.intOrNull ?: return null
        val sChar = (obj["startCharacter"] as? JsonPrimitive)?.intOrNull ?: return null
        val eLine = (obj["endLine"] as? JsonPrimitive)?.intOrNull ?: return null
        val eChar = (obj["endCharacter"] as? JsonPrimitive)?.intOrNull ?: return null
        return SourceRange(
            SourcePosition(sLine.coerceAtLeast(0), sChar.coerceAtLeast(0)),
            SourcePosition(eLine.coerceAtLeast(0), eChar.coerceAtLeast(0)),
        )
    }

    private fun safeRelPath(raw: String?): Path? {
        val cleaned = raw?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("/") && !it.contains("\\") } ?: return null
        val p = Path.of(cleaned).normalize()
        if (p.isAbsolute || p.startsWith("..")) return null
        return p
    }

    private fun refusedPlan(
        snapshot: ProjectSnapshot,
        operation: String,
        reason: String,
        code: String,
    ): PatchPlan = PatchPlan(
        operation = operation,
        status = PatchStatus.REFUSED,
        snapshotHash = snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = false,
        summary = reason,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(),
        diagnosticsAfterPreview = listOf(Diagnostic(reason, Diagnostic.Severity.ERROR, code = code)),
        warnings = listOf(reason),
        riskLevel = RiskLevel.HIGH,
        evidence = RefactoringEvidence.COMPILER_PROVEN,
        refusalCode = code,
    )

    private fun callWorker(
        payload: JsonObject,
        timeoutMs: Long = TypeScriptAutoToolchain.DEFAULT_TIMEOUT_MS,
    ): JsonElement? {
        if (closed) throw IOException("TypeScriptLanguageServiceClient is closed")
        synchronized(ioLock) {
            val lineFuture = CompletableFuture.supplyAsync {
                writer.write(payload.toString())
                writer.newLine()
                writer.flush()
                while (true) {
                    val line = reader.readLine() ?: throw IOException("TypeScript worker closed stdout")
                    if (line.startsWith("RFK_JSON:")) {
                        return@supplyAsync line.removePrefix("RFK_JSON:")
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                ""
            }
            val raw = try {
                lineFuture.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (ex: Exception) {
                close()
                throw IOException("TypeScript worker timed out or failed: ${ex.message}", ex)
            }
            val parsed = json.parseToJsonElement(raw) as? JsonObject
                ?: throw IOException("Invalid JSON envelope from TypeScript worker")
            val ok = (parsed["ok"] as? JsonPrimitive)?.booleanOrNull ?: false
            if (!ok) {
                val err = parsed.str("error") ?: "TypeScript worker error"
                throw IOException(err)
            }
            return parsed["result"]?.takeUnless { it is JsonNull }
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    override fun close() {
        if (closed) return
        closed = true
        runCatching { writer.close() }
        runCatching { reader.close() }
        if (process.isAlive) {
            process.destroy()
            if (!runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                process.destroyForcibly()
            }
        }
        runCatching {
            Files.walk(workerDir).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    companion object {
        fun start(
            toolchain: TypeScriptAutoToolchain,
            workspaceRoot: Path,
        ): TypeScriptLanguageServiceClient {
            val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
            val workerDir = Files.createTempDirectory("refactorkit-ts-ls-worker-")
            val scriptPath = workerDir.resolve("rfk-ts-worker.cjs")
            Files.writeString(scriptPath, WORKER_SCRIPT, StandardCharsets.UTF_8)
            val pb = ProcessBuilder(
                listOf(
                    toolchain.nodeExecutable.toString(),
                    "--max-old-space-size=512",
                    scriptPath.toString(),
                    normalizedRoot.toString(),
                    toolchain.compilerJs.toString(),
                ),
            )
            pb.directory(normalizedRoot.toFile())
            val proc = pb.start()
            return TypeScriptLanguageServiceClient(toolchain, normalizedRoot, workerDir, proc)
        }

        private val WORKER_SCRIPT = """
            'use strict';

            const fs = require('fs');
            const path = require('path');
            const readline = require('readline');

            const workspaceRoot = path.resolve(process.argv[2]);
            const compilerJsPath = path.resolve(process.argv[3]);
            const tsLibDir = path.dirname(compilerJsPath);
            const ts = require(compilerJsPath);

            const MANAGED_EXTS = new Set(['.ts', '.tsx', '.mts', '.cts', '.js', '.jsx', '.mjs', '.cjs']);
            const TS_EXTS = new Set(['.ts', '.tsx', '.mts', '.cts']);
            const IGNORED_DIRS = new Set(['.git', '.gradle', '.idea', '.refactorkit', 'node_modules', 'dist', 'build', 'target', 'out', 'coverage']);

            const docs = new Map();
            const extraRoots = new Set();

            function toPosix(p) {
              return p.split(path.sep).join('/');
            }

            function toWorkspaceRel(absOrRel) {
              const abs = path.resolve(workspaceRoot, absOrRel);
              const rel = path.relative(workspaceRoot, abs);
              if (!rel || rel.startsWith('..') || path.isAbsolute(rel)) return null;
              return toPosix(rel);
            }

            function isUserWorkspaceSource(absPath) {
              const rel = toWorkspaceRel(absPath);
              if (!rel) return false;
              const segments = rel.split('/');
              for (let i = 0; i < segments.length - 1; i++) {
                if (IGNORED_DIRS.has(segments[i])) return false;
              }
              return true;
            }

            function isAllowedRead(candidate) {
              const abs = path.resolve(candidate);
              return (
                abs === workspaceRoot ||
                abs.startsWith(workspaceRoot + path.sep) ||
                abs === tsLibDir ||
                abs.startsWith(tsLibDir + path.sep)
              );
            }

            function scanManagedWorkspaceFiles(dir, acc) {
              if (acc.length >= 512) return;
              let entries = [];
              try {
                entries = fs.readdirSync(dir, { withFileTypes: true });
              } catch (_) {
                return;
              }
              for (const ent of entries) {
                if (acc.length >= 512) break;
                if (ent.isSymbolicLink()) continue;
                const full = path.join(dir, ent.name);
                if (ent.isDirectory()) {
                  if (!IGNORED_DIRS.has(ent.name)) {
                    scanManagedWorkspaceFiles(full, acc);
                  }
                } else if (ent.isFile()) {
                  const ext = path.extname(ent.name).toLowerCase();
                  if (MANAGED_EXTS.has(ext)) {
                    acc.push(path.resolve(full));
                  }
                }
              }
            }

            function loadCompilerConfig() {
              const defaults = {
                allowJs: true,
                checkJs: false,
                jsx: ts.JsxEmit.ReactJSX,
                target: ts.ScriptTarget.ES2022,
                module: ts.ModuleKind.ESNext,
                moduleResolution: ts.ModuleResolutionKind.Bundler || ts.ModuleResolutionKind.Node10,
                esModuleInterop: true,
                allowSyntheticDefaultImports: true,
                resolveJsonModule: true,
                skipLibCheck: true,
                noEmit: true,
              };
              const configPath = ['tsconfig.json', 'jsconfig.json']
                .map(n => path.join(workspaceRoot, n))
                .find(p => fs.existsSync(p) && fs.statSync(p).isFile());
              if (!configPath) {
                const discovered = [];
                scanManagedWorkspaceFiles(workspaceRoot, discovered);
                return { options: defaults, fileNames: discovered };
              }
              const readRes = ts.readConfigFile(configPath, p => isAllowedRead(p) ? ts.sys.readFile(p) : undefined);
              if (readRes.error) {
                const discovered = [];
                scanManagedWorkspaceFiles(workspaceRoot, discovered);
                return { options: defaults, fileNames: discovered };
              }
              const parseHost = {
                useCaseSensitiveFileNames: ts.sys.useCaseSensitiveFileNames,
                readDirectory: (rootDir, exts, excludes, includes, depth) =>
                  isAllowedRead(rootDir) ? ts.sys.readDirectory(rootDir, exts, excludes, includes, depth) : [],
                fileExists: p => docs.has(path.resolve(p)) || (isAllowedRead(p) && ts.sys.fileExists(p)),
                readFile: p => {
                  const norm = path.resolve(p);
                  if (docs.has(norm)) return docs.get(norm).content;
                  return isAllowedRead(norm) ? ts.sys.readFile(norm) : undefined;
                },
              };
              const parsed = ts.parseJsonConfigFileContent(
                readRes.config,
                parseHost,
                workspaceRoot,
                { allowJs: true, noEmit: true },
                configPath
              );
              const discovered = [];
              scanManagedWorkspaceFiles(workspaceRoot, discovered);
              const allFiles = Array.from(new Set([...parsed.fileNames.map(f => path.resolve(f)), ...discovered]));
              const mergedOptions = Object.assign({}, defaults, parsed.options, {
                allowJs: true,
                noEmit: true,
              });
              return { options: mergedOptions, fileNames: allFiles };
            }

            let configState = loadCompilerConfig();

            const formatOptions = {
              indentSize: 2,
              tabSize: 2,
              newLineCharacter: '\n',
              convertTabsToSpaces: true,
              insertSpaceAfterCommaDelimiter: true,
              insertSpaceAfterSemicolonInForStatements: true,
              insertSpaceBeforeAndAfterBinaryOperators: true,
              insertSpaceAfterKeywordsInControlFlowStatements: true,
              insertSpaceAfterOpeningAndBeforeClosingNonemptyBraces: true,
            };

            const userPreferences = {
              quotePreference: 'double',
              includeCompletionsForModuleExports: true,
              includeCompletionsWithInsertText: true,
              allowTextChangesInNewFiles: false,
              providePrefixAndSuffixTextForRename: false,
            };

            const lsHost = {
              getScriptFileNames: () => {
                const set = new Set(configState.fileNames.filter(f => docs.has(f) || ts.sys.fileExists(f)));
                for (const extra of extraRoots) {
                  if (docs.has(extra) || ts.sys.fileExists(extra)) set.add(extra);
                }
                for (const k of docs.keys()) set.add(k);
                return Array.from(set);
              },
              getScriptVersion: fileName => {
                const norm = path.resolve(fileName);
                if (docs.has(norm)) return String(docs.get(norm).version);
                try {
                  return String(fs.statSync(norm).mtimeMs);
                } catch (_) {
                  return '0';
                }
              },
              getScriptSnapshot: fileName => {
                const norm = path.resolve(fileName);
                if (docs.has(norm)) return ts.ScriptSnapshot.fromString(docs.get(norm).content);
                if (!isAllowedRead(norm) || !ts.sys.fileExists(norm)) return undefined;
                const text = ts.sys.readFile(norm);
                return text != null ? ts.ScriptSnapshot.fromString(text) : undefined;
              },
              getCurrentDirectory: () => workspaceRoot,
              getCompilationSettings: () => configState.options,
              getDefaultLibFileName: options => path.join(tsLibDir, ts.getDefaultLibFileName(options)),
              fileExists: fileName => {
                const norm = path.resolve(fileName);
                return docs.has(norm) || (isAllowedRead(norm) && ts.sys.fileExists(norm));
              },
              readFile: (fileName, encoding) => {
                const norm = path.resolve(fileName);
                if (docs.has(norm)) return docs.get(norm).content;
                return isAllowedRead(norm) ? ts.sys.readFile(norm, encoding) : undefined;
              },
              directoryExists: dirName => isAllowedRead(dirName) && !!ts.sys.directoryExists(dirName),
              getDirectories: dirName => isAllowedRead(dirName) ? (ts.sys.getDirectories(dirName) || []) : [],
              realpath: p => (isAllowedRead(p) && ts.sys.realpath) ? ts.sys.realpath(p) : path.resolve(p),
            };

            const service = ts.createLanguageService(lsHost, ts.createDocumentRegistry());

            function readCurrentText(absPath) {
              const norm = path.resolve(absPath);
              if (docs.has(norm)) return docs.get(norm).content;
              return isAllowedRead(norm) ? ts.sys.readFile(norm) : undefined;
            }

            function getSourceFile(absPath) {
              const norm = path.resolve(absPath);
              const prog = service.getProgram();
              const sf = prog && prog.getSourceFile(norm);
              if (sf) return sf;
              const text = readCurrentText(norm);
              if (text == null) return null;
              return ts.createSourceFile(norm, text, ts.ScriptTarget.Latest, true);
            }

            function posToOffset(sf, line, character) {
              const lineStarts = sf.getLineStarts();
              if (!lineStarts || lineStarts.length === 0) return 0;
              const clampedLine = Math.max(0, Math.min(line | 0, lineStarts.length - 1));
              const lineStart = lineStarts[clampedLine];
              const nextStart = clampedLine + 1 < lineStarts.length ? lineStarts[clampedLine + 1] : sf.text.length;
              let lineEnd = nextStart;
              while (lineEnd > lineStart && (sf.text[lineEnd - 1] === '\n' || sf.text[lineEnd - 1] === '\r')) {
                lineEnd--;
              }
              const clampedChar = Math.max(0, Math.min(character | 0, lineEnd - lineStart));
              return lineStart + clampedChar;
            }

            function spanToRange(sf, start, length) {
              const safeStart = Math.max(0, Math.min(start || 0, sf.text.length));
              const safeEnd = Math.max(safeStart, Math.min(safeStart + Math.max(0, length || 0), sf.text.length));
              const s = ts.getLineAndCharacterOfPosition(sf, safeStart);
              const e = ts.getLineAndCharacterOfPosition(sf, safeEnd);
              return {
                startLine: s.line,
                startCharacter: s.character,
                endLine: e.line,
                endCharacter: e.character,
              };
            }

            function mapScriptKindToLsp(kind) {
              switch (kind) {
                case ts.ScriptElementKind.classElement:
                case ts.ScriptElementKind.localClassElement:
                  return 'class';
                case ts.ScriptElementKind.interfaceElement:
                case ts.ScriptElementKind.typeElement:
                  return 'interface';
                case ts.ScriptElementKind.enumElement:
                  return 'enum';
                case ts.ScriptElementKind.enumMemberElement:
                  return 'enumMember';
                case ts.ScriptElementKind.functionElement:
                case ts.ScriptElementKind.localFunctionElement:
                  return 'function';
                case ts.ScriptElementKind.memberFunctionElement:
                case ts.ScriptElementKind.memberGetAccessorElement:
                case ts.ScriptElementKind.memberSetAccessorElement:
                  return 'method';
                case ts.ScriptElementKind.constructorImplementationElement:
                  return 'constructor';
                case ts.ScriptElementKind.memberVariableElement:
                case ts.ScriptElementKind.memberAccessorVariableElement:
                  return 'property';
                case ts.ScriptElementKind.constElement:
                  return 'constant';
                case ts.ScriptElementKind.moduleElement:
                  return 'module';
                case ts.ScriptElementKind.parameterElement:
                  return 'variable';
                default:
                  return 'variable';
              }
            }

            function mapCompletionKind(kind) {
              const m = mapScriptKindToLsp(kind);
              if (kind === ts.ScriptElementKind.keyword) return 'keyword';
              return m;
            }

            function convertFileTextChanges(fileTextChanges) {
              const out = [];
              for (const fc of (fileTextChanges || [])) {
                const abs = path.resolve(fc.fileName);
                if (!isUserWorkspaceSource(abs)) return null;
                const rel = toWorkspaceRel(abs);
                if (!rel) return null;
                const sf = getSourceFile(abs);
                if (!sf) return null;
                const edits = [];
                for (const tc of (fc.textChanges || [])) {
                  edits.push({
                    range: spanToRange(sf, tc.span.start, tc.span.length),
                    newText: tc.newText != null ? String(tc.newText) : '',
                  });
                }
                if (edits.length > 0) {
                  out.push({ file: rel, edits });
                }
              }
              return out;
            }

            function handleSync(req) {
              const rel = toWorkspaceRel(req.file);
              if (!rel) throw new Error('Invalid workspace file: ' + req.file);
              const abs = path.resolve(workspaceRoot, rel);
              const content = String(req.content != null ? req.content : '');
              const prev = docs.get(abs);
              if (!prev || prev.content !== content) {
                docs.set(abs, { content, version: (prev ? prev.version : 0) + 1 });
              }
              extraRoots.add(abs);
              return true;
            }

            function collectFileDiagnostics(absPath) {
              const sf = getSourceFile(absPath);
              if (!sf) return [];
              const ext = path.extname(absPath).toLowerCase();
              const checkSemantic = TS_EXTS.has(ext) || !!configState.options.checkJs || /\/\/\s*@ts-check\b/.test(sf.text);
              const raw = [
                ...(service.getSyntacticDiagnostics(absPath) || []),
                ...(checkSemantic ? (service.getSemanticDiagnostics(absPath) || []) : []),
              ];
              const rel = toWorkspaceRel(absPath);
              const items = [];
              for (const d of raw) {
                if (items.length >= 250) break;
                const sev = d.category === ts.DiagnosticCategory.Error
                  ? 'ERROR'
                  : (d.category === ts.DiagnosticCategory.Warning ? 'WARNING' : 'INFO');
                const range = (d.file && typeof d.start === 'number')
                  ? spanToRange(d.file, d.start, d.length || 0)
                  : spanToRange(sf, 0, 0);
                items.push({
                  file: rel,
                  severity: sev,
                  code: 'TS' + d.code,
                  message: ts.flattenDiagnosticMessageText(d.messageText, '\n'),
                  range,
                });
              }
              return items;
            }

            function handleDiagnostics(req) {
              if (req.file) {
                const rel = toWorkspaceRel(req.file);
                if (!rel) return [];
                return collectFileDiagnostics(path.resolve(workspaceRoot, rel));
              }
              const targets = lsHost.getScriptFileNames().filter(isUserWorkspaceSource);
              const all = [];
              for (const f of targets) {
                if (all.length >= 250) break;
                all.push(...collectFileDiagnostics(f));
              }
              return all.slice(0, 250);
            }

            function mapNavTreeNode(sf, node) {
              if (!node || !node.text || node.text === '<global>' || node.text === '<function>') return null;
              const spans = node.spans || [];
              if (spans.length === 0) return null;
              const fullSpan = spans[0];
              const nameSpan = node.nameSpan || fullSpan;
              const children = [];
              for (const child of (node.childItems || [])) {
                const mapped = mapNavTreeNode(sf, child);
                if (mapped) children.push(mapped);
              }
              return {
                name: node.text,
                kind: mapScriptKindToLsp(node.kind),
                detail: node.kindModifiers || null,
                range: spanToRange(sf, fullSpan.start, fullSpan.length),
                selectionRange: spanToRange(sf, nameSpan.start, nameSpan.length),
                children,
              };
            }

            function handleDocumentSymbols(req) {
              const rel = toWorkspaceRel(req.file);
              if (!rel) return [];
              const abs = path.resolve(workspaceRoot, rel);
              extraRoots.add(abs);
              const sf = getSourceFile(abs);
              if (!sf) return [];
              const tree = service.getNavigationTree(abs);
              if (!tree) return [];
              if (tree.childItems && tree.childItems.length > 0 && (tree.kind === ts.ScriptElementKind.moduleElement || tree.kind === ts.ScriptElementKind.scriptElement || tree.text === '<global>' || tree.text.startsWith('"'))) {
                return tree.childItems.map(c => mapNavTreeNode(sf, c)).filter(Boolean);
              }
              const single = mapNavTreeNode(sf, tree);
              return single ? [single] : [];
            }

            function handleWorkspaceSymbols(req) {
              const query = String(req.query || '').trim();
              if (!query) return [];
              const items = service.getNavigateToItems(query, 100) || [];
              const out = [];
              for (const item of items) {
                const abs = path.resolve(item.fileName);
                if (!isUserWorkspaceSource(abs)) continue;
                const rel = toWorkspaceRel(abs);
                const sf = getSourceFile(abs);
                if (!rel || !sf) continue;
                out.push({
                  name: item.name,
                  kind: mapScriptKindToLsp(item.kind),
                  containerName: item.containerName || null,
                  file: rel,
                  range: spanToRange(sf, item.textSpan.start, item.textSpan.length),
                });
              }
              return out;
            }

            function convertDefInfos(defs) {
              const out = [];
              const seen = new Set();
              for (const d of (defs || [])) {
                const abs = path.resolve(d.fileName);
                if (!isUserWorkspaceSource(abs)) continue;
                const rel = toWorkspaceRel(abs);
                const sf = getSourceFile(abs);
                if (!rel || !sf) continue;
                const span = d.textSpan || d.contextSpan || { start: 0, length: 0 };
                const range = spanToRange(sf, span.start, span.length);
                const key = rel + ':' + range.startLine + ':' + range.startCharacter;
                if (seen.has(key)) continue;
                seen.add(key);
                out.push({ file: rel, range });
              }
              return out;
            }

            function handleLocations(req) {
              const rel = toWorkspaceRel(req.file);
              if (!rel) return [];
              const abs = path.resolve(workspaceRoot, rel);
              extraRoots.add(abs);
              const sf = getSourceFile(abs);
              if (!sf) return [];
              const offset = posToOffset(sf, req.line, req.character);
              if (req.op === 'definition') {
                const res = service.getDefinitionAndBoundSpan(abs, offset);
                return convertDefInfos(res && res.definitions);
              }
              if (req.op === 'typeDefinition') {
                return convertDefInfos(service.getTypeDefinitionAtPosition(abs, offset));
              }
              if (req.op === 'implementation') {
                return convertDefInfos(service.getImplementationAtPosition(abs, offset));
              }
              if (req.op === 'references') {
                const includeDecl = req.includeDeclaration !== false;
                const groups = service.findReferences(abs, offset) || [];
                const flat = [];
                for (const g of groups) {
                  for (const r of (g.references || [])) {
                    if (!includeDecl && r.isDefinition) continue;
                    flat.push(r);
                  }
                }
                return convertDefInfos(flat);
              }
              return [];
            }

            function mapHierarchyItem(item) {
              if (!item || !item.file) return null;
              const abs = path.resolve(item.file);
              if (!isUserWorkspaceSource(abs)) return null;
              const rel = toWorkspaceRel(abs);
              const sf = getSourceFile(abs);
              if (!rel || !sf) return null;
              return {
                name: item.name || path.basename(rel),
                kind: mapScriptKindToLsp(item.kind),
                detail: item.containerName || null,
                file: rel,
                range: spanToRange(sf, item.span.start, item.span.length),
                selectionRange: spanToRange(sf, item.selectionSpan.start, item.selectionSpan.length),
              };
            }

            function handleCallHierarchy(req) {
              const rel = toWorkspaceRel(req.file);
              if (!rel) return null;
              const abs = path.resolve(workspaceRoot, rel);
              extraRoots.add(abs);
              const sf = getSourceFile(abs);
              if (!sf) return null;
              const offset = posToOffset(sf, req.line, req.character);
              const prepared = service.prepareCallHierarchy(abs, offset);
              const item = Array.isArray(prepared) ? prepared[0] : prepared;
              const target = mapHierarchyItem(item);
              if (!target) return null;
              const itemAbs = path.resolve(item.file);
              const itemOffset = item.selectionSpan.start;
              const direction = req.direction || 'both';
              const incoming = [];
              const outgoing = [];
              if (direction !== 'outgoing') {
                for (const inc of (service.provideCallHierarchyIncomingCalls(itemAbs, itemOffset) || [])) {
                  const node = mapHierarchyItem(inc.from);
                  if (!node) continue;
                  const fromSf = getSourceFile(path.resolve(inc.from.file));
                  const fromRanges = fromSf
                    ? (inc.fromSpans || []).map(sp => spanToRange(fromSf, sp.start, sp.length))
                    : [];
                  incoming.push({ node, fromRanges });
                }
              }
              if (direction !== 'incoming') {
                for (const out of (service.provideCallHierarchyOutgoingCalls(itemAbs, itemOffset) || [])) {
                  const node = mapHierarchyItem(out.to);
                  if (!node) continue;
                  const fromRanges = (out.fromSpans || []).map(sp => spanToRange(sf, sp.start, sp.length));
                  outgoing.push({ node, fromRanges });
                }
              }
              return { target, incoming, outgoing };
            }

            function handleHover(req) {
              const rel = toWorkspaceRel(req.file);
              if (!rel) return null;
              const abs = path.resolve(workspaceRoot, rel);
              extraRoots.add(abs);
              const sf = getSourceFile(abs);
              if (!sf) return null;
              const offset = posToOffset(sf, req.line, req.character);
              const info = service.getQuickInfoAtPosition(abs, offset);
              if (!info) return null;
              const sig = ts.displayPartsToString(info.displayParts || []).trim();
              const doc = ts.displayPartsToString(info.documentation || []).trim();
              const tags = (info.tags || [])
                .map(t => '@' + t.name + (t.text ? ' ' + ts.displayPartsToString(t.text) : ''))
                .join('\n')
                .trim();
              const sections = [];
              if (sig) sections.push('```typescript\n' + sig + '\n```');
              if (doc) sections.push(doc);
              if (tags) sections.push(tags);
              if (sections.length === 0) return null;
              return {
                markdown: sections.join('\n\n'),
                range: info.textSpan ? spanToRange(sf, info.textSpan.start, info.textSpan.length) : null,
              };
            }

            function handleCompletion(req) {
              const rel = toWorkspaceRel(req.file);
              if (!rel) return { isIncomplete: false, items: [] };
              const abs = path.resolve(workspaceRoot, rel);
              extraRoots.add(abs);
              const sf = getSourceFile(abs);
              if (!sf) return { isIncomplete: false, items: [] };
              const offset = posToOffset(sf, req.line, req.character);
              const comp = service.getCompletionsAtPosition(abs, offset, Object.assign({}, userPreferences, {
                triggerCharacter: req.triggerCharacter || undefined,
              }));
              if (!comp || !Array.isArray(comp.entries)) return { isIncomplete: false, items: [] };
              const sorted = comp.entries.slice(0, 80);
              const items = sorted.map((entry, idx) => {
                let detail = entry.kindModifiers || null;
                let documentation = null;
                if (idx < 30) {
                  try {
                    const d = service.getCompletionEntryDetails(
                      abs, offset, entry.name, formatOptions, entry.source, userPreferences, entry.data
                    );
                    if (d) {
                      const sig = ts.displayPartsToString(d.displayParts || []).trim();
                      if (sig) detail = sig;
                      const doc = ts.displayPartsToString(d.documentation || []).trim();
                      if (doc) documentation = doc;
                    }
                  } catch (_) {}
                }
                return {
                  label: entry.name,
                  kind: mapCompletionKind(entry.kind),
                  detail,
                  documentation,
                  insertText: entry.insertText || entry.name,
                  sortText: entry.sortText || null,
                  filterText: entry.filterText || null,
                };
              });
              return { isIncomplete: comp.entries.length > 80 || !!comp.isIncomplete, items };
            }

            function handleSignatureHelp(req) {
              const rel = toWorkspaceRel(req.file);
              if (!rel) return null;
              const abs = path.resolve(workspaceRoot, rel);
              extraRoots.add(abs);
              const sf = getSourceFile(abs);
              if (!sf) return null;
              const offset = posToOffset(sf, req.line, req.character);
              const reason = req.triggerCharacter
                ? { kind: 'characterTyped', triggerCharacter: req.triggerCharacter }
                : { kind: 'invoked' };
              const help = service.getSignatureHelpItems(abs, offset, { triggerReason: reason });
              if (!help || !Array.isArray(help.items) || help.items.length === 0) return null;
              const signatures = help.items.map(item => {
                const prefix = ts.displayPartsToString(item.prefixDisplayParts || []);
                const sep = ts.displayPartsToString(item.separatorDisplayParts || []) || ', ';
                const suffix = ts.displayPartsToString(item.suffixDisplayParts || []);
                const params = (item.parameters || []).map(p => ({
                  label: ts.displayPartsToString(p.displayParts || []),
                  documentation: ts.displayPartsToString(p.documentation || '') || null,
                }));
                const label = prefix + params.map(p => p.label).join(sep) + suffix;
                return {
                  label,
                  documentation: ts.displayPartsToString(item.documentation || []) || null,
                  parameters: params,
                };
              });
              return {
                signatures,
                activeSignature: help.selectedItemIndex || 0,
                activeParameter: help.argumentIndex || 0,
              };
            }

            function handleCodeActions(req) {
              const rel = toWorkspaceRel(req.file);
              if (!rel) return [];
              const abs = path.resolve(workspaceRoot, rel);
              extraRoots.add(abs);
              const sf = getSourceFile(abs);
              if (!sf) return [];
              const startOffset = posToOffset(sf, req.startLine, req.startCharacter);
              const endOffset = posToOffset(sf, req.endLine, req.endCharacter);
              const only = Array.isArray(req.only) ? req.only.map(s => String(s).toLowerCase()) : null;
              const wants = prefix => !only || only.some(o => o === prefix || prefix.startsWith(o + '.') || o.startsWith(prefix));
              const actions = [];

              if (wants('quickfix')) {
                const diags = [
                  ...(service.getSyntacticDiagnostics(abs) || []),
                  ...(service.getSemanticDiagnostics(abs) || []),
                ];
                const codes = Array.from(new Set(
                  diags
                    .filter(d => typeof d.start === 'number' && (d.start + (d.length || 0)) >= startOffset && d.start <= endOffset)
                    .map(d => d.code)
                ));
                if (codes.length > 0) {
                  const fixes = service.getCodeFixesAtPosition(abs, startOffset, endOffset, codes, formatOptions, userPreferences) || [];
                  for (const fix of fixes.slice(0, 20)) {
                    const edits = convertFileTextChanges(fix.changes);
                    if (edits && edits.length > 0) {
                      actions.push({
                        title: fix.description,
                        kind: 'quickfix',
                        isPreferred: actions.length === 0,
                        edits,
                      });
                    }
                  }
                }
              }

              if (wants('source.organizeimports') || wants('source')) {
                const orgChanges = service.organizeImports({ type: 'file', fileName: abs }, formatOptions, userPreferences);
                const orgEdits = convertFileTextChanges(orgChanges);
                if (orgEdits && orgEdits.length > 0) {
                  actions.push({
                    title: 'Organize Imports',
                    kind: 'source.organizeImports',
                    isPreferred: false,
                    edits: orgEdits,
                  });
                }
              }

              if (endOffset > startOffset && wants('refactor')) {
                const refactors = service.getApplicableRefactors(abs, { pos: startOffset, end: endOffset }, userPreferences, 'invoked') || [];
                for (const ref of refactors) {
                  for (const act of (ref.actions || [])) {
                    if (act.notApplicableReason || act.isInteractive) continue;
                    try {
                      const info = service.getEditsForRefactor(
                        abs, formatOptions, { pos: startOffset, end: endOffset }, ref.name, act.name, userPreferences
                      );
                      const edits = info && !info.commands ? convertFileTextChanges(info.edits) : null;
                      if (edits && edits.length > 0) {
                        actions.push({
                          title: act.description || ref.description,
                          kind: act.kind || 'refactor',
                          isPreferred: false,
                          edits,
                        });
                      }
                    } catch (_) {}
                    if (actions.length >= 25) break;
                  }
                  if (actions.length >= 25) break;
                }
              }

              return actions;
            }

            function handleOrganizeImports(req) {
              const rel = toWorkspaceRel(req.file);
              if (!rel) return { refused: true, code: 'typescript.invalidFile', message: 'Invalid workspace path' };
              const abs = path.resolve(workspaceRoot, rel);
              extraRoots.add(abs);
              const modeMap = ts.OrganizeImportsMode || {};
              const tsMode = req.mode === 'RemoveUnused'
                ? (modeMap.RemoveUnused || 'RemoveUnused')
                : (req.mode === 'SortAndCombine' ? (modeMap.SortAndCombine || 'SortAndCombine') : (modeMap.All || 'All'));
              const changes = service.organizeImports({ type: 'file', fileName: abs, mode: tsMode }, formatOptions, userPreferences);
              const converted = convertFileTextChanges(changes);
              if (!converted || converted.length === 0) {
                return { refused: true, code: 'typescript.organizeImportsNoChanges', message: 'Imports are already organized.' };
              }
              return { fileChanges: converted };
            }

            function handleRename(req) {
              const rel = toWorkspaceRel(req.file);
              if (!rel) return { refused: true, code: 'typescript.invalidFile', message: 'Invalid workspace path' };
              const abs = path.resolve(workspaceRoot, rel);
              extraRoots.add(abs);
              const sf = getSourceFile(abs);
              if (!sf) return { refused: true, code: 'typescript.fileNotFound', message: 'Source file not found' };
              const offset = posToOffset(sf, req.line, req.character);
              const info = service.getRenameInfo(abs, offset, { allowRenameOfImportPath: false });
              if (!info || !info.canRename) {
                return {
                  refused: true,
                  code: 'typescript.renameRefused',
                  message: (info && info.localizedErrorMessage) || 'Symbol at cursor cannot be renamed.',
                };
              }
              const locs = service.findRenameLocations(abs, offset, false, false, userPreferences) || [];
              if (locs.length === 0) {
                return { refused: true, code: 'typescript.renameEmpty', message: 'No rename locations resolved.' };
              }
              const byFile = new Map();
              for (const loc of locs) {
                const locAbs = path.resolve(loc.fileName);
                if (!isUserWorkspaceSource(locAbs)) {
                  return {
                    refused: true,
                    code: 'typescript.renameExternalDeclarationRefused',
                    message: 'Refusing to rename symbol bound to an external package or standard library declaration.',
                  };
                }
                if (!byFile.has(locAbs)) byFile.set(locAbs, []);
                const replacement = (loc.prefixText || '') + req.newName + (loc.suffixText || '');
                byFile.get(locAbs).push({ span: loc.textSpan, newText: replacement });
              }
              const rawChanges = Array.from(byFile.entries()).map(([fileName, textChanges]) => ({ fileName, textChanges }));
              const converted = convertFileTextChanges(rawChanges);
              if (!converted || converted.length === 0) {
                return { refused: true, code: 'typescript.renameEmpty', message: 'No workspace edits produced for rename.' };
              }
              return { oldName: info.displayName || 'symbol', fileChanges: converted };
            }

            function substituteGeneratedExtractIdentifier(absPath, fileTextChanges, renameFilename, renameLocation, requestedName) {
              if (!requestedName || typeof renameLocation !== 'number' || !renameFilename) return fileTextChanges;
              const targetAbs = path.resolve(renameFilename);
              if (targetAbs !== absPath) return fileTextChanges;
              const sf = getSourceFile(absPath);
              if (!sf) return fileTextChanges;
              const original = sf.text;
              if (new RegExp('\\b' + requestedName + '\\b').test(original)) {
                return fileTextChanges;
              }
              const targetEntry = (fileTextChanges || []).find(fc => path.resolve(fc.fileName) === absPath);
              if (!targetEntry) return fileTextChanges;
              const sortedDesc = [...(targetEntry.textChanges || [])].sort((a, b) => b.span.start - a.span.start);
              let postText = original;
              for (const tc of sortedDesc) {
                postText = postText.slice(0, tc.span.start) + tc.newText + postText.slice(tc.span.start + tc.span.length);
              }
              const m = /^[A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*/.exec(postText.slice(renameLocation));
              if (!m) return fileTextChanges;
              const generated = m[0];
              if (!generated || generated === requestedName || new RegExp('\\b' + generated + '\\b').test(original)) {
                return fileTextChanges;
              }
              const replaceRe = new RegExp('\\b' + generated + '\\b', 'g');
              return fileTextChanges.map(fc => ({
                fileName: fc.fileName,
                textChanges: (fc.textChanges || []).map(tc => ({
                  span: tc.span,
                  newText: String(tc.newText).replace(replaceRe, requestedName),
                })),
              }));
            }

            function handleExtract(req) {
              const rel = toWorkspaceRel(req.file);
              if (!rel) return { refused: true, code: 'typescript.invalidFile', message: 'Invalid workspace path' };
              const abs = path.resolve(workspaceRoot, rel);
              extraRoots.add(abs);
              const sf = getSourceFile(abs);
              if (!sf) return { refused: true, code: 'typescript.fileNotFound', message: 'Source file not found' };
              const startOffset = posToOffset(sf, req.startLine, req.startCharacter);
              const endOffset = posToOffset(sf, req.endLine, req.endCharacter);
              const range = { pos: startOffset, end: endOffset };
              const refactors = service.getApplicableRefactors(abs, range, userPreferences, 'invoked') || [];
              const wantFunction = req.kind === 'function';
              let chosenRefactor = null;
              let chosenAction = null;
              const candidates = [];
              for (const ref of refactors) {
                for (const act of (ref.actions || [])) {
                  if (act.notApplicableReason || act.isInteractive) continue;
                  const k = String(act.kind || '').toLowerCase();
                  const n = String(act.name || '').toLowerCase();
                  const d = String(act.description || '').toLowerCase();
                  if (wantFunction) {
                    if (k.includes('extract.function') || n.startsWith('function_') || d.includes('extract to function') || d.includes('extract to method') || d.includes('inner function')) {
                      candidates.push({ ref, act });
                    }
                  } else {
                    if (k.includes('extract.constant') || k.includes('extract.variable') || n.startsWith('constant_') || d.includes('extract to constant') || d.includes('extract to variable') || d.includes('enclosing scope')) {
                      candidates.push({ ref, act });
                    }
                  }
                }
              }
              if (candidates.length > 0) {
                if (wantFunction) {
                  const moduleOrClass = candidates.find(c =>
                    String(c.act.description || '').toLowerCase().includes('module scope') ||
                    String(c.act.description || '').toLowerCase().includes('method in class')
                  );
                  const pick = moduleOrClass || candidates[0];
                  chosenRefactor = pick.ref;
                  chosenAction = pick.act;
                } else {
                  chosenRefactor = candidates[0].ref;
                  chosenAction = candidates[0].act;
                }
              }
              if (!chosenRefactor || !chosenAction) {
                return {
                  refused: true,
                  code: 'typescript.extractUnavailable',
                  message: 'TypeScript Compiler API did not offer Extract ' + req.kind + ' for the selected range.',
                };
              }
              const info = service.getEditsForRefactor(abs, formatOptions, range, chosenRefactor.name, chosenAction.name, userPreferences);
              if (!info || info.notApplicableReason || info.commands) {
                return {
                  refused: true,
                  code: 'typescript.extractRefused',
                  message: (info && info.notApplicableReason) || 'TypeScript refused the requested extraction.',
                };
              }
              const renamedChanges = substituteGeneratedExtractIdentifier(
                abs,
                info.edits || [],
                info.renameFilename,
                info.renameLocation,
                req.newName
              );
              const converted = convertFileTextChanges(renamedChanges);
              if (!converted || converted.length === 0) {
                return { refused: true, code: 'typescript.extractEmpty', message: 'Extraction produced no edits.' };
              }
              return {
                description: chosenAction.description || chosenRefactor.description || ('Extract ' + req.kind),
                fileChanges: converted,
              };
            }

            function handleRelocateFile(req) {
              const oldRel = toWorkspaceRel(req.file);
              const newRel = toWorkspaceRel(req.targetFile);
              if (!oldRel || !newRel) {
                return { refused: true, code: 'typescript.relocateInvalidPath', message: 'Invalid workspace-relative path' };
              }
              const oldAbs = path.resolve(workspaceRoot, oldRel);
              const newAbs = path.resolve(workspaceRoot, newRel);
              extraRoots.add(oldAbs);
              const rawChanges = service.getEditsForFileRename(oldAbs, newAbs, formatOptions, userPreferences) || [];
              const converted = convertFileTextChanges(rawChanges);
              if (converted === null) {
                return {
                  refused: true,
                  code: 'typescript.relocateOutsideWorkspace',
                  message: 'Relocation edits referenced a file outside workspace source scope.',
                };
              }
              return { fileChanges: converted };
            }

            function dispatch(req) {
              switch (req.op) {
                case 'sync': return handleSync(req);
                case 'diagnostics': return handleDiagnostics(req);
                case 'documentSymbols': return handleDocumentSymbols(req);
                case 'workspaceSymbols': return handleWorkspaceSymbols(req);
                case 'definition':
                case 'typeDefinition':
                case 'implementation':
                case 'references':
                  return handleLocations(req);
                case 'callHierarchy': return handleCallHierarchy(req);
                case 'hover': return handleHover(req);
                case 'completion': return handleCompletion(req);
                case 'signatureHelp': return handleSignatureHelp(req);
                case 'codeActions': return handleCodeActions(req);
                case 'organizeImports': return handleOrganizeImports(req);
                case 'rename': return handleRename(req);
                case 'extract': return handleExtract(req);
                case 'relocateFile': return handleRelocateFile(req);
                default:
                  throw new Error('Unsupported TypeScript worker op: ' + req.op);
              }
            }

            const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
            rl.on('line', line => {
              if (!line || !line.trim()) return;
              let out;
              try {
                const req = JSON.parse(line);
                const result = dispatch(req);
                out = { ok: true, result: result === undefined ? null : result };
              } catch (err) {
                out = { ok: false, error: err && err.message ? err.message : String(err) };
              }
              process.stdout.write('RFK_JSON:' + JSON.stringify(out) + '\n');
            });
        """.trimIndent()
    }
}
