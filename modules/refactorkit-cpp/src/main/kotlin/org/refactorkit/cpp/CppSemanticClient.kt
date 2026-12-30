package org.refactorkit.cpp

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringPlan
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.StdioLspClient
import org.refactorkit.core.WorkspaceEdit
import java.io.Closeable
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Semantic C++ (C++98..C++26) & multi-standard C (C89..C23) navigation and
 * rename preview client backed by `clangd` over stdio LSP.
 *
 * Synthesizes an isolated temporary `compile_commands.json` when an explicit
 * standard is requested or when the workspace does not supply one, and never
 * writes directly to workspace files.
 */
class CppSemanticClient private constructor(
    private val workspaceRoot: Path,
    private val lsp: StdioLspClient,
    private val tempCompDbDir: Path?,
) : Closeable {
    fun isAlive(): Boolean = lsp.isAlive()

    fun openDocument(relativePath: Path, content: String, version: Int = 1) {
        val family = CLanguageStandards.familyForPath(relativePath)
        lsp.didOpen(workspaceRoot.resolve(relativePath), family.languageId, content, version)
    }

    fun syncDocument(relativePath: Path, content: String) {
        val family = CLanguageStandards.familyForPath(relativePath)
        lsp.syncDocument(workspaceRoot.resolve(relativePath), family.languageId, content)
    }

    fun hover(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspHoverResult? =
        lsp.hover(workspaceRoot.resolve(relativePath), position, timeoutMs)

    fun completion(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String? = null,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspCompletionResult =
        lsp.completion(workspaceRoot.resolve(relativePath), position, triggerCharacter, timeoutMs)

    fun signatureHelp(
        relativePath: Path,
        position: SourcePosition,
        triggerCharacter: String? = null,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspSignatureHelpResult? =
        lsp.signatureHelp(workspaceRoot.resolve(relativePath), position, triggerCharacter, timeoutMs)

    fun codeActions(
        relativePath: Path,
        range: SourceRange,
        diagnostics: List<StdioLspClient.LspDiagnosticInput> = emptyList(),
        only: List<String>? = null,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<StdioLspClient.LspCodeAction> =
        lsp.codeActions(workspaceRoot.resolve(relativePath), range, diagnostics, workspaceRoot, timeoutMs, only)

    fun definition(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> =
        lsp.definition(workspaceRoot.resolve(relativePath), position, workspaceRoot, timeoutMs)

    fun typeDefinition(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> =
        lsp.typeDefinition(workspaceRoot.resolve(relativePath), position, workspaceRoot, timeoutMs)

    fun implementation(
        relativePath: Path,
        position: SourcePosition,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> =
        lsp.implementation(workspaceRoot.resolve(relativePath), position, workspaceRoot, timeoutMs)

    fun callHierarchy(
        relativePath: Path,
        position: SourcePosition,
        direction: String = "both",
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): StdioLspClient.LspCallHierarchyResult =
        lsp.callHierarchy(workspaceRoot.resolve(relativePath), position, direction, workspaceRoot, timeoutMs)

    fun references(
        relativePath: Path,
        position: SourcePosition,
        includeDeclaration: Boolean = true,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<SourceLocation> =
        lsp.references(workspaceRoot.resolve(relativePath), position, workspaceRoot, includeDeclaration, timeoutMs)

    fun documentSymbols(
        relativePath: Path,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<StdioLspClient.LspDocumentSymbol> =
        lsp.documentSymbols(workspaceRoot.resolve(relativePath), workspaceRoot, timeoutMs)

    fun workspaceSymbols(
        query: String,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): List<StdioLspClient.LspWorkspaceSymbol> =
        lsp.workspaceSymbols(query, workspaceRoot, timeoutMs)

    fun previewRename(
        snapshot: ProjectSnapshot,
        relativePath: Path,
        position: SourcePosition,
        newName: String,
        timeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
    ): RefactoringPlan {
        val edit = runCatching {
            lsp.rename(workspaceRoot.resolve(relativePath), position, newName, workspaceRoot, timeoutMs)
        }.getOrElse { ex ->
            return PatchPlan(
                operation = "renameSymbol",
                status = PatchStatus.REFUSED,
                snapshotHash = snapshot.hash,
                confidence = 0.0,
                requiresUserApproval = false,
                summary = ex.message ?: "clangd rename failed",
                affectedFiles = emptySet(),
                workspaceEdit = WorkspaceEdit(),
                diagnosticsAfterPreview = listOf(
                    Diagnostic(ex.message ?: "clangd rename failed", Diagnostic.Severity.ERROR, code = "cpp.renameFailed"),
                ),
                warnings = emptyList(),
                riskLevel = RiskLevel.HIGH,
                evidence = RefactoringEvidence.STRUCTURAL,
                refusalCode = "cpp.renameFailed",
            )
        } ?: return PatchPlan(
            operation = "renameSymbol",
            status = PatchStatus.REFUSED,
            snapshotHash = snapshot.hash,
            confidence = 0.0,
            requiresUserApproval = false,
            summary = "clangd returned no rename edits for $relativePath:${position.line}:${position.character}",
            affectedFiles = emptySet(),
            workspaceEdit = WorkspaceEdit(),
            diagnosticsAfterPreview = listOf(
                Diagnostic("No rename edits available", Diagnostic.Severity.ERROR, code = "cpp.renameUnavailable"),
            ),
            warnings = emptyList(),
            riskLevel = RiskLevel.HIGH,
            evidence = RefactoringEvidence.STRUCTURAL,
            refusalCode = "cpp.renameUnavailable",
        )
        val affected = edit.edits.map { it.path }.toSet()
        return PatchPlan(
            operation = "renameSymbol",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Preview clangd rename to '$newName' across ${affected.size} file(s)",
            affectedFiles = affected,
            workspaceEdit = edit,
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Proposal from clangd; staged clang/clang++ diagnostics gate will run before apply."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.LANGUAGE_SERVER,
        )
    }

    override fun close() {
        runCatching { lsp.close() }
        if (tempCompDbDir != null) {
            runCatching {
                Files.walk(tempCompDbDir)
                    .sorted(Comparator.reverseOrder())
                    .forEach(Files::deleteIfExists)
            }
        }
    }

    companion object {
        private val json = Json { prettyPrint = false }

        fun start(
            toolchain: CppToolchain,
            workspaceRoot: Path,
            trackedRelativePaths: List<Path>,
            explicitStandard: String? = null,
            initTimeoutMs: Long = StdioLspClient.DEFAULT_TIMEOUT_MS,
        ): CppSemanticClient {
            val clangd = requireNotNull(toolchain.clangdExecutable) {
                "clangd executable is not configured in CppToolchain"
            }
            val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
            val useExistingCompDb = explicitStandard.isNullOrBlank() &&
                Files.isRegularFile(normalizedRoot.resolve("compile_commands.json"))
            val tempDir = if (useExistingCompDb) {
                null
            } else {
                writeSyntheticCompileCommands(toolchain, normalizedRoot, trackedRelativePaths, explicitStandard)
            }
            val compDbDir = tempDir ?: normalizedRoot

            val inherited = System.getenv()
            val env = buildMap {
                for (key in listOf("HOME", "PATH")) {
                    val value = inherited[key]
                    if (!value.isNullOrBlank()) put(key, value)
                }
                if (!containsKey("HOME")) {
                    System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { put("HOME", it) }
                }
            }
            val command = listOf(
                clangd.toString(),
                "--compile-commands-dir=$compDbDir",
                "--background-index=true",
                "--pch-storage=memory",
                "--log=error",
            )
            val lsp = StdioLspClient(
                command = command,
                workingDirectory = normalizedRoot,
                environment = env,
            )
            return try {
                lsp.initialize(normalizedRoot, initTimeoutMs)
                CppSemanticClient(normalizedRoot, lsp, tempDir)
            } catch (ex: Exception) {
                runCatching { lsp.close() }
                if (tempDir != null) {
                    runCatching {
                        Files.walk(tempDir).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                    }
                }
                throw ex
            }
        }

        private fun writeSyntheticCompileCommands(
            toolchain: CppToolchain,
            root: Path,
            trackedRelativePaths: List<Path>,
            explicitStandard: String?,
        ): Path {
            val dir = Files.createTempDirectory("refactorkit-cpp-compdb-")
            val includeFlags = buildList {
                add("-I")
                add(root.toString())
                val inc = root.resolve("include")
                if (Files.isDirectory(inc)) {
                    add("-I")
                    add(inc.toString())
                }
                val src = root.resolve("src")
                if (Files.isDirectory(src)) {
                    add("-I")
                    add(src.toString())
                }
            }
            val nonHeaders = trackedRelativePaths.filterNot { CLanguageStandards.isHeader(it) }
            val compDbPaths = nonHeaders.ifEmpty { trackedRelativePaths }
            val array = buildJsonArray {
                for (rel in compDbPaths) {
                    val normalizedRel = rel.normalize()
                    if (normalizedRel.isAbsolute || normalizedRel.startsWith("..")) continue
                    val abs = root.resolve(normalizedRel).normalize()
                    if (!abs.startsWith(root)) continue
                    val (family, std) = CLanguageStandards.resolveStandard(normalizedRel, explicitStandard)
                    val compiler = toolchain.compilerFor(family)
                    add(buildJsonObject {
                        put("directory", root.toString())
                        put("file", abs.toString())
                        put("arguments", buildJsonArray {
                            add(JsonPrimitive(compiler.toString()))
                            add(JsonPrimitive("-std=$std"))
                            for (flag in CLanguageStandards.objcRuntimeFlags(family)) add(JsonPrimitive(flag))
                            for (flag in includeFlags) add(JsonPrimitive(flag))
                            add(JsonPrimitive("-c"))
                            add(JsonPrimitive(abs.toString()))
                        })
                    })
                }
            }
            Files.writeString(dir.resolve("compile_commands.json"), json.encodeToString(array), StandardCharsets.UTF_8)
            return dir
        }
    }
}
