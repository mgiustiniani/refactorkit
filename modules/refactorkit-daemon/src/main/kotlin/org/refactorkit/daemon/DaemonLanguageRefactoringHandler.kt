package org.refactorkit.daemon

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.clojure.ClojureManagedRefactoringService
import org.refactorkit.clojure.ClojureToolchain
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdit
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.cpp.CLanguageStandards
import org.refactorkit.cpp.CppManagedRefactoringService
import org.refactorkit.cpp.CppToolchain
import org.refactorkit.csharp.CSharpManagedRefactoringService
import org.refactorkit.csharp.CSharpToolchain
import org.refactorkit.go.GoManagedRefactoringService
import org.refactorkit.go.GoToolchain
import org.refactorkit.groovy.GroovyAstSemanticClient
import org.refactorkit.groovy.GroovyManagedRefactoringService
import org.refactorkit.groovy.GroovyToolchain
import org.refactorkit.python.PythonManagedRefactoringService
import org.refactorkit.python.PythonToolchain
import org.refactorkit.rust.RustManagedRefactoringService
import org.refactorkit.rust.RustToolchain
import org.refactorkit.scala.ScalaManagedRefactoringService
import org.refactorkit.scala.ScalaToolchain
import org.refactorkit.swift.SwiftManagedRefactoringService
import org.refactorkit.swift.SwiftToolchain
import org.refactorkit.typescript.TypeScriptAutoToolchain
import org.refactorkit.typescript.TypeScriptLanguageServiceClient
import org.refactorkit.typescript.TypeScriptManagedRefactoringService
import org.refactorkit.enterprise.EnterpriseManagedRefactoringService
import org.refactorkit.web.WebManagedRefactoringService
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Unified WAL-backed refactoring preview handler for `language.organizeImports.preview`
 * and `language.extract.preview` across all 10 managed languages (`rust`, `python`,
 * `cpp`, `objc`, `go`, `scala`, `swift`, `groovy`, `csharp`, `clojure`).
 *
 * Every preview operates on the saved `ProjectSnapshot` without writing to disk and
 * produces a snapshot-bound `PatchPlan` paired with the language's compiler
 * `DiagnosticsGate` for `refactor.apply` and `patch.rollback`.
 */
internal object DaemonLanguageRefactoringHandler {
    private val json = Json { ignoreUnknownKeys = true }
    private val ASCII_IDENT = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
    private val TS_IDENT = Regex("""^[A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*$""")
    private val CLOJURE_IDENT = Regex("""^[A-Za-z_*+!\-?<>=][A-Za-z0-9_*+!\-?<>=.]*$""")

    fun organizeImportsPreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = validateManagedLanguage(p.requiredString("languageId"))
        val source = findTrackedFile(snapshot, p.requiredString("file"))
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val (providerName, gate) = providerAndGateFor(languageId, snapshot.workspace.root, explicitStandard)

        if (languageId == "yaml" || languageId == "properties") {
            val plan = EnterpriseManagedRefactoringService.previewOrganize(snapshot, source)
            if (plan.status == PatchStatus.REFUSED) {
                refuse(plan.summary, plan.refusalCode ?: "$languageId.organizeImportsNoChanges")
            }
            return DaemonRustPythonHandler.PreviewOutcome(plan, languageId, providerName, gate)
        }

        if (languageId == "html" || languageId == "css") {
            val plan = WebManagedRefactoringService.previewOrganizeImports(snapshot, source)
            if (plan.status == PatchStatus.REFUSED) {
                refuse(plan.summary, plan.refusalCode ?: "$languageId.organizeImportsNoChanges")
            }
            return DaemonRustPythonHandler.PreviewOutcome(plan, languageId, providerName, gate)
        }

        if (languageId == "typescript") {
            val toolchain = TypeScriptAutoToolchain.discover(snapshot.workspace.root)
                ?: refuse(
                    "Node.js (>= 18) and TypeScript compiler package (`typescript/lib/typescript.js`) were not found.",
                    "typescript.toolchainUnavailable",
                )
            val mode = p.stringOrNull("mode") ?: "All"
            val plan = TypeScriptLanguageServiceClient.start(toolchain, snapshot.workspace.root).use { client ->
                DaemonTypeScriptManagedHandler.syncTrackedTypeScriptFiles(client, snapshot, source)
                client.previewOrganizeImports(snapshot, source.path, mode)
            }
            if (plan.status == PatchStatus.REFUSED) {
                refuse(plan.summary, plan.refusalCode ?: "typescript.organizeImportsNoChanges")
            }
            return DaemonRustPythonHandler.PreviewOutcome(plan, "typescript", providerName, gate)
        }

        if (languageId == "groovy") {
            val toolchain = GroovyToolchain.fromPathOrNull()
                ?: refuse("Groovy toolchain (groovyc) is not installed on PATH.", "groovy.toolchainUnavailable")
            if (toolchain.groovyExecutable == null) {
                refuse("groovy runtime executable is not installed on PATH.", "groovy.runtimeUnavailable")
            }
            val plan = GroovyAstSemanticClient.start(toolchain, snapshot.workspace.root).use { client ->
                client.syncDocument(source.path, source.content)
                client.previewOrganizeImports(snapshot, source.path)
            }
            if (plan.status == PatchStatus.REFUSED) {
                refuse(plan.summary, plan.refusalCode ?: "groovy.organizeImportsNoChanges")
            }
            return DaemonRustPythonHandler.PreviewOutcome(plan, "groovy", providerName, gate)
        }

        if (languageId == "python") {
            val toolchain = PythonToolchain.fromPathOrNull()
                ?: refuse("Python interpreter is not installed on PATH.", "python.toolchainUnavailable")
            val updated = organizePythonImports(toolchain, source)
            if (updated != null && updated != source.content) {
                val plan = fullFileReplacementPlan(
                    snapshot = snapshot,
                    source = source,
                    newContent = updated,
                    operation = "organizeImports",
                    summary = "Organize Python imports in ${ProtocolPath.serialize(source.path)}",
                    evidence = RefactoringEvidence.NATIVE_AST,
                    warning = "Verified by Python AST / ruff; staged diagnostics gate will run before apply.",
                )
                return DaemonRustPythonHandler.PreviewOutcome(plan, "python", providerName, gate)
            }
        }

        if (languageId in setOf("cpp", "objc")) {
            val toolchain = CppToolchain.fromPathOrNull()
                ?: refuse("Clang C/C++ toolchain is not installed on PATH.", "cpp.toolchainUnavailable")
            val clangFmt = toolchain.clangFormatExecutable
            if (clangFmt != null) {
                val sorted = sortCppIncludesWithClangFormat(toolchain, clangFmt, source)
                if (sorted != null && sorted != source.content) {
                    val plan = fullFileReplacementPlan(
                        snapshot = snapshot,
                        source = source,
                        newContent = sorted,
                        operation = "organizeImports",
                        summary = "Sort #include / #import directives in ${ProtocolPath.serialize(source.path)}",
                        evidence = RefactoringEvidence.NATIVE_AST,
                        warning = "Sorted with clang-format --sort-includes; staged clang diagnostics gate will run before apply.",
                    )
                    return DaemonRustPythonHandler.PreviewOutcome(plan, languageId, providerName, gate)
                }
            }
        }

        val lines = source.content.split("\n")
        val fullRange = SourceRange(
            SourcePosition(0, 0),
            SourcePosition((lines.size - 1).coerceAtLeast(0), lines.lastOrNull()?.length ?: 0),
        )
        val action = DaemonLanguageNavigationHandler.withPooledSemanticOps(
            pool = pool,
            languageId = languageId,
            snapshot = snapshot,
            targetPath = source.path,
            explicitStandard = explicitStandard,
        ) { ops ->
            val attempts = if (ops.warmedUp) 2 else minOf(ops.retryAttempts, 8)
            var found: org.refactorkit.core.StdioLspClient.LspCodeAction? = null
            for (attempt in 0 until attempts) {
                val candidates = runCatching {
                    ops.codeActions(source.path, fullRange, emptyList(), listOf("source.organizeImports", "source"))
                }.getOrDefault(emptyList())
                found = candidates.firstOrNull { act ->
                    val k = act.kind?.lowercase().orEmpty()
                    val t = act.title.lowercase()
                    k.contains("organizeimports") || t.contains("organize import") || t.contains("clean ns") || t.contains("sort import")
                }
                if (found != null) break
                if (attempt + 1 < attempts) Thread.sleep(ops.retrySleepMs)
            }
            if (found != null) ops.warmedUp = true
            found
        } ?: refuse(
            "Imports in ${ProtocolPath.serialize(source.path)} are already organized or no safe import edits were proposed.",
            "$languageId.organizeImportsNoChanges",
        )

        val wsEdit = WorkspaceEdit(action.edits.map { FileEdit.Modify(it.path, it.edits) })
        val affected = wsEdit.edits.map { it.path }.toSet()
        val plan = PatchPlan(
            operation = "organizeImports",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "${action.title} in ${ProtocolPath.serialize(source.path)}",
            affectedFiles = affected,
            workspaceEdit = wsEdit,
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Staged compiler diagnostics gate will run before WAL apply."),
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.LANGUAGE_SERVER,
        )
        return DaemonRustPythonHandler.PreviewOutcome(plan, languageId, providerName, gate)
    }

    fun extractPreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = validateManagedLanguage(p.requiredString("languageId"))
        val source = findTrackedFile(snapshot, p.requiredString("file"))
        val startLine = p.requiredNonNegativeInt("startLine")
        val startCharacter = p.requiredNonNegativeInt("startCharacter")
        val endLine = p.requiredNonNegativeInt("endLine")
        val endCharacter = p.requiredNonNegativeInt("endCharacter")
        if (endLine < startLine || (endLine == startLine && endCharacter <= startCharacter)) {
            throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                "Select a non-empty code range before previewing Extract.",
            )
        }
        val kind = when (val rawKind = p.stringOrNull("kind")?.trim()?.lowercase()) {
            null, "variable" -> "variable"
            "function", "method" -> "function"
            else -> throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unsupported extract kind: $rawKind")
        }
        val opName = if (kind == "function") "extractFunction" else "extractVariable"
        val defaultName = if (kind == "function") {
            when (languageId) {
                "clojure" -> "extracted-fn"
                "csharp", "go" -> "ExtractedHelper"
                "typescript", "groovy", "scala", "swift" -> "extractedHelper"
                else -> "extracted_helper"
            }
        } else {
            when (languageId) {
                "css" -> "--extracted-token"
                "html" -> "extracted-style"
                "clojure" -> "extracted-val"
                "typescript", "groovy", "scala", "swift" -> "extractedValue"
                else -> "extracted_value"
            }
        }
        val requestedName = p.stringOrNull("newName")?.let { validateIdentifier(languageId, it) } ?: defaultName
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val (providerName, gate) = providerAndGateFor(languageId, snapshot.workspace.root, explicitStandard)
        val selectionRange = SourceRange(SourcePosition(startLine, startCharacter), SourcePosition(endLine, endCharacter))

        if (languageId == "html" || languageId == "css") {
            val plan = WebManagedRefactoringService.previewExtract(snapshot, source, selectionRange, requestedName)
            if (plan.status == PatchStatus.REFUSED) {
                refuse(plan.summary, plan.refusalCode ?: "$languageId.extractUnavailable")
            }
            return DaemonRustPythonHandler.PreviewOutcome(plan, languageId, providerName, gate)
        }

        if (languageId == "typescript") {
            val toolchain = TypeScriptAutoToolchain.discover(snapshot.workspace.root)
                ?: refuse(
                    "Node.js (>= 18) and TypeScript compiler package (`typescript/lib/typescript.js`) were not found.",
                    "typescript.toolchainUnavailable",
                )
            val plan = TypeScriptLanguageServiceClient.start(toolchain, snapshot.workspace.root).use { client ->
                DaemonTypeScriptManagedHandler.syncTrackedTypeScriptFiles(client, snapshot, source)
                client.previewExtract(snapshot, source.path, selectionRange, kind, requestedName)
            }
            if (plan.status == PatchStatus.REFUSED) {
                refuse(plan.summary, plan.refusalCode ?: "typescript.extractUnavailable")
            }
            return DaemonRustPythonHandler.PreviewOutcome(plan, "typescript", providerName, gate)
        }

        if (languageId == "groovy") {
            val toolchain = GroovyToolchain.fromPathOrNull()
                ?: refuse("Groovy toolchain (groovyc) is not installed on PATH.", "groovy.toolchainUnavailable")
            if (toolchain.groovyExecutable == null) {
                refuse("groovy runtime executable is not installed on PATH.", "groovy.runtimeUnavailable")
            }
            val plan = GroovyAstSemanticClient.start(toolchain, snapshot.workspace.root).use { client ->
                client.syncDocument(source.path, source.content)
                client.previewExtract(snapshot, source.path, selectionRange, kind, requestedName)
            }
            if (plan.status == PatchStatus.REFUSED) {
                refuse(plan.summary, plan.refusalCode ?: "groovy.extractUnavailable")
            }
            return DaemonRustPythonHandler.PreviewOutcome(plan, "groovy", providerName, gate)
        }

        if (languageId == "python") {
            val toolchain = PythonToolchain.fromPathOrNull()
                ?: refuse("Python interpreter is not installed on PATH.", "python.toolchainUnavailable")
            val updated = extractPythonWithAst(toolchain, source, selectionRange, kind, requestedName)
                ?: refuse(
                    "Selected Python range is not a valid standalone expression for Extract ${kind.replaceFirstChar(Char::uppercase)}.",
                    "python.extractUnavailable",
                )
            val plan = fullFileReplacementPlan(
                snapshot = snapshot,
                source = source,
                newContent = updated,
                operation = opName,
                summary = "Extract Python $kind '$requestedName' in ${ProtocolPath.serialize(source.path)}",
                evidence = RefactoringEvidence.NATIVE_AST,
                warning = "Verified by Python stdlib ast.parse; staged diagnostics gate will run before apply.",
                riskLevel = RiskLevel.MEDIUM,
            )
            return DaemonRustPythonHandler.PreviewOutcome(plan, "python", providerName, gate)
        }

        val action = DaemonLanguageNavigationHandler.withPooledSemanticOps(
            pool = pool,
            languageId = languageId,
            snapshot = snapshot,
            targetPath = source.path,
            explicitStandard = explicitStandard,
        ) { ops ->
            val attempts = if (ops.warmedUp) 2 else minOf(ops.retryAttempts, 8)
            var matched: org.refactorkit.core.StdioLspClient.LspCodeAction? = null
            for (attempt in 0 until attempts) {
                val actions = runCatching {
                    ops.codeActions(source.path, selectionRange, emptyList(), listOf("refactor.extract", "refactor"))
                }.getOrDefault(emptyList())
                matched = actions.firstOrNull { act ->
                    val k = act.kind?.lowercase().orEmpty()
                    val t = act.title.lowercase()
                    val isExtract = k.contains("extract") || t.contains("extract") || t.contains("introduce")
                    if (!isExtract) false
                    else if (kind == "function") {
                        k.contains("function") || k.contains("method") || t.contains("function") || t.contains("method") || t.contains("defn")
                    } else {
                        k.contains("variable") || k.contains("constant") || k.contains("local") ||
                            t.contains("variable") || t.contains("constant") || t.contains("local") || t.contains("let") || t.contains("val")
                    }
                }
                if (matched != null) break
                if (attempt + 1 < attempts) Thread.sleep(ops.retrySleepMs)
            }
            if (matched != null) ops.warmedUp = true
            matched
        } ?: refuse(
            "Language server did not propose an Extract ${kind.replaceFirstChar(Char::uppercase)} refactoring for the selected range in ${ProtocolPath.serialize(source.path)}.",
            "$languageId.extractUnavailable",
        )

        val customNamedEdits = if (p.stringOrNull("newName") != null && !source.content.contains(requestedName)) {
            substitutePlaceholderIdentifier(source.content, action.edits, requestedName)
        } else {
            action.edits
        }

        val wsEdit = WorkspaceEdit(customNamedEdits.map { FileEdit.Modify(it.path, it.edits) })
        val plan = PatchPlan(
            operation = opName,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "${action.title} in ${ProtocolPath.serialize(source.path)}",
            affectedFiles = wsEdit.edits.map { it.path }.toSet(),
            workspaceEdit = wsEdit,
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Proposal from language server; staged compiler diagnostics gate will run before apply."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.LANGUAGE_SERVER,
        )
        return DaemonRustPythonHandler.PreviewOutcome(plan, languageId, providerName, gate)
    }

    fun safeDeletePreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = validateManagedLanguage(p.requiredString("languageId"))
        val source = findTrackedFile(snapshot, p.requiredString("file"))
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val (providerName, gate) = providerAndGateFor(languageId, snapshot.workspace.root, explicitStandard)
        return DaemonPolyglotAdvancedRefactorer.safeDeletePreview(
            snapshot = snapshot,
            languageId = languageId,
            source = source,
            position = SourcePosition(line, character),
            explicitStandard = explicitStandard,
            providerName = providerName,
            gate = gate,
            pool = pool,
        )
    }

    fun inlinePreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = validateManagedLanguage(p.requiredString("languageId"))
        val source = findTrackedFile(snapshot, p.requiredString("file"))
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val (providerName, gate) = providerAndGateFor(languageId, snapshot.workspace.root, explicitStandard)
        return DaemonPolyglotAdvancedRefactorer.inlinePreview(
            snapshot = snapshot,
            languageId = languageId,
            source = source,
            position = SourcePosition(line, character),
            explicitStandard = explicitStandard,
            providerName = providerName,
            gate = gate,
            pool = pool,
        )
    }

    fun signatureInspect(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): JsonElement {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = validateManagedLanguage(p.requiredString("languageId"))
        val source = findTrackedFile(snapshot, p.requiredString("file"))
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        return DaemonPolyglotAdvancedRefactorer.inspectSignature(
            snapshot = snapshot,
            languageId = languageId,
            source = source,
            position = SourcePosition(line, character),
            explicitStandard = explicitStandard,
            pool = pool,
        )
    }

    fun changeSignaturePreview(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = validateManagedLanguage(p.requiredString("languageId"))
        val source = findTrackedFile(snapshot, p.requiredString("file"))
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val explicitStandard = if (languageId in setOf("cpp", "objc")) p.optionalValidStandard("standard") else null
        val rawParams = p["parameters"] as? JsonArray
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing `parameters` array for Change Signature.")
        if (rawParams.size > 32) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Too many parameters in Change Signature (max 32).")
        }
        val specs = rawParams.map { elem ->
            val obj = elem as? JsonObject
                ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid parameter entry in Change Signature.")
            val origIdxPrim = obj["originalIndex"] as? JsonPrimitive
            val origIdx = if (origIdxPrim == null || !origIdxPrim.isString && origIdxPrim.content == "null") {
                null
            } else {
                origIdxPrim.intOrNull
                    ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid integer `originalIndex`.")
            }
            val validName = validateIdentifier(languageId, obj.requiredString("name"))
            val typeAnn = obj.stringOrNull("typeAnnotation")?.take(128)
            val defVal = obj.stringOrNull("defaultValue")?.take(256)
            DaemonPolyglotAdvancedRefactorer.SignatureParamSpec(
                originalIndex = origIdx,
                name = validName,
                typeAnnotation = typeAnn,
                defaultValue = defVal,
            )
        }
        val (providerName, gate) = providerAndGateFor(languageId, snapshot.workspace.root, explicitStandard)
        return DaemonPolyglotAdvancedRefactorer.changeSignaturePreview(
            snapshot = snapshot,
            languageId = languageId,
            source = source,
            position = SourcePosition(line, character),
            specs = specs,
            explicitStandard = explicitStandard,
            providerName = providerName,
            gate = gate,
            pool = pool,
        )
    }

    private fun substitutePlaceholderIdentifier(
        originalSource: String,
        fileEdits: List<org.refactorkit.core.StdioLspClient.LspFileTextEdits>,
        newName: String,
    ): List<org.refactorkit.core.StdioLspClient.LspFileTextEdits> {
        val knownPlaceholders = listOf("fun_name", "var_name", "newFunction", "extracted", "placeholder", "x")
        val candidate = knownPlaceholders.firstOrNull { ph ->
            !Regex("""\b${Regex.escape(ph)}\b""").containsMatchIn(originalSource) &&
                fileEdits.any { fe -> fe.edits.any { Regex("""\b${Regex.escape(ph)}\b""").containsMatchIn(it.newText) } }
        } ?: return fileEdits
        val pat = Regex("""\b${Regex.escape(candidate)}\b""")
        return fileEdits.map { fe ->
            org.refactorkit.core.StdioLspClient.LspFileTextEdits(
                path = fe.path,
                edits = fe.edits.map { te -> TextEdit(te.range, te.newText.replace(pat, newName)) },
            )
        }
    }

    private fun organizePythonImports(toolchain: PythonToolchain, source: SourceFile): String? {
        val ruff = toolchain.ruffExecutable
        if (ruff != null) {
            val builder = ProcessBuilder(
                listOf(
                    ruff.toString(),
                    "check",
                    "--select",
                    "I,F401",
                    "--fix-only",
                    "--quiet",
                    "--stdin-filename",
                    ProtocolPath.serialize(source.path),
                    "-",
                ),
            )
            val proc = runCatching { builder.start() }.getOrNull()
            if (proc != null) {
                runCatching {
                    proc.outputStream.use { it.write(source.content.toByteArray(StandardCharsets.UTF_8)) }
                }
                if (proc.waitFor(15_000L, TimeUnit.MILLISECONDS) && proc.exitValue() == 0) {
                    val out = proc.inputStream.readNBytes(2 * 1024 * 1024).toString(StandardCharsets.UTF_8)
                    if (out.isNotEmpty()) return out
                } else {
                    proc.destroyForcibly()
                }
            }
        }
        val script = """
import ast, sys
src = sys.stdin.read()
tree = ast.parse(src)
lines = src.splitlines(keepends=True)
imp_nodes = []
for node in tree.body:
    if isinstance(node, (ast.Import, ast.ImportFrom)):
        imp_nodes.append(node)
    elif isinstance(node, ast.Expr) and isinstance(getattr(node, "value", None), ast.Constant) and isinstance(node.value.value, str):
        continue
    else:
        break
if not imp_nodes:
    sys.stdout.write(src)
    sys.exit(0)
used = set()
first_line = imp_nodes[0].lineno
last_line = imp_nodes[-1].end_lineno or imp_nodes[-1].lineno
for node in ast.walk(tree):
    if isinstance(node, ast.Name) and getattr(node, "lineno", 0) > last_line:
        used.add(node.id)
    elif isinstance(node, ast.Attribute) and getattr(node, "lineno", 0) > last_line:
        cur = node
        while isinstance(cur, ast.Attribute):
            cur = cur.value
        if isinstance(cur, ast.Name):
            used.add(cur.id)
std_imps, from_imps = [], []
for node in imp_nodes:
    if isinstance(node, ast.Import):
        kept = [a for a in node.names if (a.asname or a.name.split(".")[0]) in used]
        for a in kept:
            std_imps.append(f"import {a.name}" + (f" as {a.asname}" if a.asname else ""))
    elif isinstance(node, ast.ImportFrom):
        if any(a.name == "*" for a in node.names) or node.module == "__future__":
            raw = "".join(lines[node.lineno - 1:(node.end_lineno or node.lineno)]).strip()
            from_imps.append(raw)
        else:
            kept = [a for a in node.names if (a.asname or a.name) in used]
            if kept:
                dots = "." * (node.level or 0)
                mod = f"{dots}{node.module or ''}"
                rendered = ", ".join(a.name + (f" as {a.asname}" if a.asname else "") for a in sorted(kept, key=lambda x: x.name))
                from_imps.append(f"from {mod} import {rendered}")
new_imp_lines = sorted(set(std_imps)) + sorted(set(from_imps))
replacement = ("\n".join(new_imp_lines) + "\n") if new_imp_lines else ""
out = "".join(lines[:first_line - 1]) + replacement + "".join(lines[last_line:])
ast.parse(out)
sys.stdout.write(out)
""".trimIndent()
        val builder = ProcessBuilder(listOf(toolchain.executable.toString(), "-c", script))
        val proc = runCatching { builder.start() }.getOrNull() ?: return null
        runCatching { proc.outputStream.use { it.write(source.content.toByteArray(StandardCharsets.UTF_8)) } }
        if (!proc.waitFor(10_000L, TimeUnit.MILLISECONDS) || proc.exitValue() != 0) {
            proc.destroyForcibly()
            return null
        }
        return proc.inputStream.readNBytes(2 * 1024 * 1024).toString(StandardCharsets.UTF_8)
    }

    private fun sortCppIncludesWithClangFormat(
        toolchain: CppToolchain,
        clangFormat: Path,
        source: SourceFile,
    ): String? {
        val builder = ProcessBuilder(
            listOf(
                clangFormat.toString(),
                "--sort-includes",
                "--assume-filename=${ProtocolPath.serialize(source.path)}",
            ),
        )
        val inherited = System.getenv()
        val env = builder.environment()
        env.clear()
        inherited["PATH"]?.let { env["PATH"] = it }
        inherited["HOME"]?.let { env["HOME"] = it }
        val proc = runCatching { builder.start() }.getOrNull() ?: return null
        runCatching { proc.outputStream.use { it.write(source.content.toByteArray(StandardCharsets.UTF_8)) } }
        if (!proc.waitFor(10_000L, TimeUnit.MILLISECONDS) || proc.exitValue() != 0) {
            proc.destroyForcibly()
            return null
        }
        val _unused = toolchain
        return proc.inputStream.readNBytes(2 * 1024 * 1024).toString(StandardCharsets.UTF_8)
    }

    private fun extractPythonWithAst(
        toolchain: PythonToolchain,
        source: SourceFile,
        range: SourceRange,
        kind: String,
        newName: String,
    ): String? {
        val script = """
import ast, builtins, json, sys
payload = json.loads(sys.stdin.read())
src = payload["src"]
sl, sc, el, ec = payload["sl"], payload["sc"], payload["el"], payload["ec"]
kind, name = payload["kind"], payload["name"]
lines = src.split("\n")
if sl < 0 or el >= len(lines):
    sys.exit(2)
if sl == el:
    expr_src = lines[sl][sc:ec]
else:
    parts = [lines[sl][sc:]] + lines[sl + 1:el] + [lines[el][:ec]]
    expr_src = "\n".join(parts)
trimmed = expr_src.strip()
if not trimmed:
    sys.exit(2)
expr_ast = ast.parse(trimmed, mode="eval")
tree = ast.parse(src)
indent = lines[sl][:len(lines[sl]) - len(lines[sl].lstrip(" \t"))]
if kind == "variable":
    updated_lines = list(lines)
    if sl == el:
        updated_lines[sl] = lines[sl][:sc] + name + lines[sl][ec:]
    else:
        updated_lines[sl:el + 1] = [lines[sl][:sc] + name + lines[el][ec:]]
    updated_lines.insert(sl, f"{indent}{name} = {trimmed}")
    out = "\n".join(updated_lines)
else:
    builtin_names = set(dir(builtins))
    module_defs = set()
    enclosing_fn = None
    for node in tree.body:
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            module_defs.add(node.name)
            end_l = (node.end_lineno or node.lineno) - 1
            if (node.lineno - 1) <= sl <= end_l and isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
                enclosing_fn = node
        elif isinstance(node, (ast.Import, ast.ImportFrom)):
            for a in node.names:
                module_defs.add(a.asname or a.name.split(".")[0])
    params = []
    for n in ast.walk(expr_ast):
        if isinstance(n, ast.Name) and isinstance(n.ctx, ast.Load):
            if n.id not in builtin_names and n.id not in module_defs and n.id not in params:
                params.append(n.id)
    p_str = ", ".join(params)
    call_str = f"{name}({p_str})"
    updated_lines = list(lines)
    if sl == el:
        updated_lines[sl] = lines[sl][:sc] + call_str + lines[sl][ec:]
    else:
        updated_lines[sl:el + 1] = [lines[sl][:sc] + call_str + lines[el][ec:]]
    insert_at = (enclosing_fn.lineno - 1) if enclosing_fn is not None else sl
    fn_indent = lines[insert_at][:len(lines[insert_at]) - len(lines[insert_at].lstrip(" \t"))]
    helper_lines = [f"{fn_indent}def {name}({p_str}):", f"{fn_indent}    return {trimmed}", ""]
    updated_lines[insert_at:insert_at] = helper_lines
    out = "\n".join(updated_lines)
ast.parse(out)
print(json.dumps({"ok": True, "out": out}))
""".trimIndent()
        val payload = buildJsonObject {
            put("src", source.content)
            put("sl", range.start.line)
            put("sc", range.start.character)
            put("el", range.end.line)
            put("ec", range.end.character)
            put("kind", kind)
            put("name", newName)
        }.toString()
        val builder = ProcessBuilder(listOf(toolchain.executable.toString(), "-c", script))
        val proc = runCatching { builder.start() }.getOrNull() ?: return null
        runCatching { proc.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) } }
        if (!proc.waitFor(10_000L, TimeUnit.MILLISECONDS) || proc.exitValue() != 0) {
            proc.destroyForcibly()
            return null
        }
        val raw = proc.inputStream.readNBytes(2 * 1024 * 1024).toString(StandardCharsets.UTF_8).trim()
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
        return obj["out"]?.jsonPrimitive?.content
    }

    private fun fullFileReplacementPlan(
        snapshot: ProjectSnapshot,
        source: SourceFile,
        newContent: String,
        operation: String,
        summary: String,
        evidence: RefactoringEvidence,
        warning: String,
        riskLevel: RiskLevel = RiskLevel.LOW,
    ): PatchPlan {
        val lines = source.content.split("\n")
        val endPos = SourcePosition((lines.size - 1).coerceAtLeast(0), lines.lastOrNull()?.length ?: 0)
        val edit = WorkspaceEdit(
            listOf(
                FileEdit.Modify(
                    path = source.path,
                    textEdits = listOf(TextEdit(SourceRange(SourcePosition(0, 0), endPos), newContent)),
                ),
            ),
        )
        return PatchPlan(
            operation = operation,
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = summary,
            affectedFiles = setOf(source.path),
            workspaceEdit = edit,
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf(warning),
            riskLevel = riskLevel,
            evidence = evidence,
        )
    }

    private fun providerAndGateFor(
        languageId: String,
        root: Path,
        explicitStandard: String?,
    ): Pair<String, DiagnosticsGate> = when (languageId) {
        "rust" -> {
            val tc = RustToolchain.fromPathOrNull()
                ?: refuse("Rust toolchain is not installed on PATH.", "rust.toolchainUnavailable")
            val gate = if (tc.cargoExecutable != null && Files.isRegularFile(root.resolve("Cargo.toml"))) {
                RustManagedRefactoringService.diagnosticsGate(tc)
            } else {
                DiagnosticsGate.disabled("rust-cargo-unavailable")
            }
            "refactorkit-rust" to gate
        }
        "python" -> {
            val tc = PythonToolchain.fromPathOrNull()
                ?: refuse("Python interpreter is not installed on PATH.", "python.toolchainUnavailable")
            val gate = tc.pyrightExecutable?.let {
                PythonManagedRefactoringService.diagnosticsGate(it, tc.executable)
            } ?: DiagnosticsGate.disabled("python-pyright-unavailable")
            "refactorkit-python" to gate
        }
        "cpp", "objc" -> {
            val tc = CppToolchain.fromPathOrNull()
                ?: refuse("Clang C/C++ toolchain is not installed on PATH.", "cpp.toolchainUnavailable")
            "refactorkit-cpp" to CppManagedRefactoringService.diagnosticsGate(tc, explicitStandard)
        }
        "go" -> {
            val tc = GoToolchain.fromPathOrNull()
                ?: refuse("Go toolchain is not installed on PATH.", "go.toolchainUnavailable")
            "refactorkit-go" to GoManagedRefactoringService.diagnosticsGate(tc)
        }
        "scala" -> {
            val tc = ScalaToolchain.fromPathOrNull()
                ?: refuse("Scala toolchain is not installed.", "scala.toolchainUnavailable")
            "refactorkit-scala" to ScalaManagedRefactoringService.diagnosticsGate(tc)
        }
        "swift" -> {
            val tc = SwiftToolchain.fromPathOrNull()
                ?: refuse("Swift toolchain is not installed.", "swift.toolchainUnavailable")
            "refactorkit-swift" to SwiftManagedRefactoringService.diagnosticsGate(tc)
        }
        "groovy" -> {
            val tc = GroovyToolchain.fromPathOrNull()
                ?: refuse("Groovy toolchain is not installed.", "groovy.toolchainUnavailable")
            "refactorkit-groovy" to GroovyManagedRefactoringService.diagnosticsGate(tc)
        }
        "csharp" -> {
            val tc = CSharpToolchain.fromPathOrNull()
                ?: refuse(".NET SDK is not installed.", "csharp.toolchainUnavailable")
            "refactorkit-csharp" to CSharpManagedRefactoringService.diagnosticsGate(tc)
        }
        "clojure" -> {
            val tc = ClojureToolchain.fromPathOrNull()
                ?: refuse("Clojure toolchain is not installed.", "clojure.toolchainUnavailable")
            "refactorkit-clojure" to ClojureManagedRefactoringService.diagnosticsGate(tc)
        }
        "typescript" -> {
            val tc = TypeScriptAutoToolchain.discover(root)
                ?: refuse(
                    "Node.js (>= 18) and TypeScript compiler package (`typescript/lib/typescript.js`) were not found.",
                    "typescript.toolchainUnavailable",
                )
            "refactorkit-typescript" to TypeScriptManagedRefactoringService.diagnosticsGate(tc, root)
        }
        "html", "css" -> {
            "refactorkit-web" to WebManagedRefactoringService.diagnosticsGate(root)
        }
        "yaml", "properties" -> {
            "refactorkit-enterprise" to EnterpriseManagedRefactoringService.diagnosticsGate(root)
        }
        else -> throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unsupported languageId: $languageId")
    }

    private fun validateManagedLanguage(raw: String): String = when (val id = raw.trim().lowercase()) {
        "rust", "python", "cpp", "objc", "go", "scala", "swift", "groovy", "csharp", "clojure", "html", "css", "yaml", "properties" -> id
        "vue", "svelte" -> "html"
        "yml" -> "yaml"
        "typescript", "javascript" -> "typescript"
        else -> throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unsupported managed languageId: $raw")
    }

    private fun validateIdentifier(languageId: String, raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 128) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid symbol identifier: $raw")
        }
        if (languageId == "clojure") {
            if (!CLOJURE_IDENT.matches(trimmed)) {
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid Clojure symbol identifier: $raw")
            }
            return trimmed
        }
        if (languageId == "yaml" || languageId == "properties") {
            if (!EnterpriseManagedRefactoringService.isValidConfigKeyInput(trimmed)) {
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid configuration key: $raw")
            }
            return trimmed
        }
        if (languageId == "html" || languageId == "css") {
            if (!WebManagedRefactoringService.isValidWebIdentifierInput(trimmed)) {
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid HTML/CSS selector or custom property identifier: $raw")
            }
            return trimmed
        }
        if (languageId == "typescript") {
            if (!TS_IDENT.matches(trimmed)) {
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid TypeScript/JavaScript identifier: $raw")
            }
            return trimmed
        }
        val body = if (languageId == "csharp") trimmed.removePrefix("@") else trimmed
        if (!ASCII_IDENT.matches(body)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid identifier: $raw")
        }
        return trimmed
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

    private fun JsonObject.optionalValidStandard(key: String): String? {
        val value = stringOrNull(key)?.trim()?.lowercase() ?: return null
        if (!CLanguageStandards.isValidStandard(value)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unsupported C/C++ standard: $value")
        }
        return value
    }
}
