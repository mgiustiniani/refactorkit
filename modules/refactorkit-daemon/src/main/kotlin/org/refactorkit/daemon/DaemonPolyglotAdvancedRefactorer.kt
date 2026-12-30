package org.refactorkit.daemon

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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.StdioLspClient
import org.refactorkit.core.TextEdit
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.python.PythonToolchain
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Multi-language semantic refactoring planners for `Safe Delete`, `Inline`,
 * `Signature Inspect`, and `Change Signature` across all 15 managed RefactorKit
 * language families, backed by workspace-wide LSP/AST symbol & reference queries
 * and compiler/AST [DiagnosticsGate] verification.
 */
internal object DaemonPolyglotAdvancedRefactorer {
    private val json = Json { ignoreUnknownKeys = true }

    data class SignatureParamSpec(
        val originalIndex: Int?,
        val name: String,
        val typeAnnotation: String?,
        val defaultValue: String?,
    )

    data class InspectedParam(
        val index: Int,
        val name: String,
        val typeAnnotation: String?,
        val defaultValue: String?,
    )

    data class InspectedCallable(
        val callableName: String,
        val file: Path,
        val namePosition: SourcePosition,
        val paramListRange: SourceRange,
        val bodyRange: SourceRange?,
        val parameters: List<InspectedParam>,
    )

    // ── 1. Safe Delete ────────────────────────────────────────────────────────

    fun safeDeletePreview(
        snapshot: ProjectSnapshot,
        languageId: String,
        source: SourceFile,
        position: SourcePosition,
        explicitStandard: String?,
        providerName: String,
        gate: DiagnosticsGate,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): DaemonRustPythonHandler.PreviewOutcome {
        if (languageId == "python") {
            val pyToolchain = PythonToolchain.fromPathOrNull()
            if (pyToolchain != null && pyToolchain.pyrightLangServerExecutable == null) {
                return safeDeletePythonAstFallback(snapshot, pyToolchain, source, position, providerName, gate)
            }
        }

        val (targetDecl, externalRefs) = DaemonLanguageNavigationHandler.withPooledSemanticOps(
            pool = pool,
            languageId = languageId,
            snapshot = snapshot,
            targetPath = source.path,
            explicitStandard = explicitStandard,
        ) { ops ->
            val symbols = flattenDocSymbols(ops.documentSymbols(source.path))
            val matchedSym = symbols
                .filter { rangeContains(it.range, position) || rangeContains(it.selectionRange, position) }
                .minByOrNull { rangeSpanScore(it.range) }
                ?: refuse(
                    "No deletable declaration was found at ${ProtocolPath.serialize(source.path)}:${position.line + 1}:${position.character + 1}.",
                    "$languageId.safeDeleteTargetNotFound",
                )

            val queryPos = matchedSym.selectionRange.start
            val refs = ops.references(source.path, queryPos, includeDeclaration = false)
            val outsideRefs = refs.filter { loc ->
                loc.path.normalize() != source.path.normalize() || !rangeContains(matchedSym.range, loc.range.start)
            }
            matchedSym to outsideRefs
        }

        if (externalRefs.isNotEmpty()) {
            val sample = externalRefs.take(4).joinToString(", ") {
                "${ProtocolPath.serialize(it.path)}:${it.range.start.line + 1}:${it.range.start.character + 1}"
            }
            val more = if (externalRefs.size > 4) " (+${externalRefs.size - 4} more)" else ""
            refuse(
                "Cannot safely delete '${targetDecl.name}': ${externalRefs.size} active reference(s) found ($sample$more).",
                "$languageId.safeDeleteHasUsages",
            )
        }

        val deletionRange = expandToCleanLineDeletionRange(source.content, targetDecl.range)
        val wsEdit = WorkspaceEdit(
            listOf(
                FileEdit.Modify(
                    path = source.path,
                    textEdits = listOf(TextEdit(deletionRange, "")),
                ),
            ),
        )
        val plan = PatchPlan(
            operation = "safeDelete",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Safe delete unused ${targetDecl.kind} '${targetDecl.name}' from ${ProtocolPath.serialize(source.path)}",
            affectedFiles = setOf(source.path),
            workspaceEdit = wsEdit,
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Verified 0 external workspace references; staged diagnostics gate will run before apply."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.LANGUAGE_SERVER,
        )
        return DaemonRustPythonHandler.PreviewOutcome(plan, languageId, providerName, gate)
    }

    // ── 2. Inline ─────────────────────────────────────────────────────────────

    fun inlinePreview(
        snapshot: ProjectSnapshot,
        languageId: String,
        source: SourceFile,
        position: SourcePosition,
        explicitStandard: String?,
        providerName: String,
        gate: DiagnosticsGate,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): DaemonRustPythonHandler.PreviewOutcome {
        if (languageId == "python") {
            val toolchain = PythonToolchain.fromPathOrNull()
                ?: refuse("Python interpreter is not installed on PATH.", "python.toolchainUnavailable")
            val pyPlan = inlinePythonWithAst(snapshot, toolchain, source, position)
            if (pyPlan != null) {
                return DaemonRustPythonHandler.PreviewOutcome(pyPlan, "python", providerName, gate)
            }
        }

        if (languageId == "css") {
            return inlineCssCustomProperty(snapshot, source, position, providerName, gate)
        }

        if (languageId == "properties" || languageId == "yaml") {
            return inlineConfigPlaceholder(snapshot, languageId, source, position, providerName, gate, pool)
        }

        val cursorRange = SourceRange(position, position)
        val lspOutcome = DaemonLanguageNavigationHandler.withPooledSemanticOps(
            pool = pool,
            languageId = languageId,
            snapshot = snapshot,
            targetPath = source.path,
            explicitStandard = explicitStandard,
        ) { ops ->
            val inlineAction = runCatching {
                ops.codeActions(source.path, cursorRange, emptyList(), listOf("refactor.inline", "refactor"))
            }.getOrDefault(emptyList()).firstOrNull { act ->
                val k = act.kind?.lowercase().orEmpty()
                val t = act.title.lowercase()
                (k.contains("inline") || t.contains("inline")) && act.edits.isNotEmpty()
            }
            if (inlineAction != null) {
                val wsEdit = WorkspaceEdit(inlineAction.edits.map { FileEdit.Modify(it.path, it.edits) })
                return@withPooledSemanticOps PatchPlan(
                    operation = "inline",
                    status = PatchStatus.PREVIEW,
                    snapshotHash = snapshot.hash,
                    confidence = 1.0,
                    requiresUserApproval = true,
                    summary = "${inlineAction.title} in ${ProtocolPath.serialize(source.path)}",
                    affectedFiles = wsEdit.edits.map { it.path }.toSet(),
                    workspaceEdit = wsEdit,
                    diagnosticsAfterPreview = emptyList(),
                    warnings = listOf("Proposal from language server; staged compiler diagnostics gate will run before apply."),
                    riskLevel = RiskLevel.MEDIUM,
                    evidence = RefactoringEvidence.LANGUAGE_SERVER,
                )
            }

            // Semantic definition + references fallback for immutable constant/variable declarations
            val defs = ops.definition(source.path, position)
            val declLoc = defs.firstOrNull() ?: SourceLocation(source.path, SourceRange(position, position))
            val declFile = snapshot.trackedFiles.firstOrNull { it.path.normalize() == declLoc.path.normalize() }
                ?: return@withPooledSemanticOps null
            val extracted = extractImmutableInitializerAtLine(languageId, declFile.content, declLoc.range.start.line)
                ?: return@withPooledSemanticOps null
            val (symbolName, initializerExpr, stmtDeleteRange) = extracted
            val refs = ops.references(declFile.path, declLoc.range.start, includeDeclaration = false)
                .filter { loc ->
                    !(loc.path.normalize() == declFile.path.normalize() && rangeContains(stmtDeleteRange, loc.range.start))
                }
            if (refs.isEmpty()) {
                refuse(
                    "Cannot inline '$symbolName': no usage references were found.",
                    "$languageId.inlineNoUsages",
                )
            }
            val safeReplacement = parenthesizeIfCompound(languageId, initializerExpr)
            val editsByPath = LinkedHashMap<Path, MutableList<TextEdit>>()
            for (ref in refs) {
                val normPath = ref.path.normalize()
                val refFile = snapshot.trackedFiles.firstOrNull { it.path.normalize() == normPath } ?: continue
                if (isMutatedAtLocation(refFile.content, ref.range)) {
                    refuse(
                        "Cannot inline '$symbolName': symbol is mutated at ${ProtocolPath.serialize(normPath)}:${ref.range.start.line + 1}.",
                        "$languageId.inlineMutatedBinding",
                    )
                }
                val exactTokenRange = refineIdentifierRange(refFile.content, ref.range, symbolName)
                editsByPath.getOrPut(refFile.path) { ArrayList() }.add(TextEdit(exactTokenRange, safeReplacement))
            }
            editsByPath.getOrPut(declFile.path) { ArrayList() }.add(TextEdit(stmtDeleteRange, ""))

            val fileEdits = editsByPath.map { (path, edits) ->
                FileEdit.Modify(
                    path = path,
                    textEdits = edits.sortedWith(
                        compareBy<TextEdit> { it.range.start.line }.thenBy { it.range.start.character },
                    ),
                )
            }
            PatchPlan(
                operation = "inline",
                status = PatchStatus.PREVIEW,
                snapshotHash = snapshot.hash,
                confidence = 0.95,
                requiresUserApproval = true,
                summary = "Inline '$symbolName' across ${refs.size} reference(s)",
                affectedFiles = fileEdits.map { it.path }.toSet(),
                workspaceEdit = WorkspaceEdit(fileEdits),
                diagnosticsAfterPreview = emptyList(),
                warnings = listOf("Verified immutable binding; staged compiler diagnostics gate will run before apply."),
                riskLevel = RiskLevel.MEDIUM,
                evidence = RefactoringEvidence.LANGUAGE_SERVER,
            )
        } ?: refuse(
            "Inline is not applicable at ${ProtocolPath.serialize(source.path)}:${position.line + 1}:${position.character + 1}. Place the cursor on an immutable variable/constant or supported function.",
            "$languageId.inlineUnavailable",
        )

        return DaemonRustPythonHandler.PreviewOutcome(lspOutcome, languageId, providerName, gate)
    }

    // ── 3. Signature Inspection & Change Signature ────────────────────────────

    fun inspectSignature(
        snapshot: ProjectSnapshot,
        languageId: String,
        source: SourceFile,
        position: SourcePosition,
        explicitStandard: String?,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): JsonElement {
        val callable = resolveCallableAtCursor(snapshot, languageId, source, position, explicitStandard, pool)
        return buildJsonObject {
            put("languageId", languageId)
            put("callableName", callable.callableName)
            put("declarationFile", ProtocolPath.serialize(callable.file))
            put("declarationLine", callable.namePosition.line)
            put("declarationCharacter", callable.namePosition.character)
            put(
                "parameters",
                buildJsonArray {
                    for (p in callable.parameters) {
                        add(
                            buildJsonObject {
                                put("index", p.index)
                                put("name", p.name)
                                put("typeAnnotation", p.typeAnnotation?.let(::JsonPrimitive) ?: JsonNull)
                                put("defaultValue", p.defaultValue?.let(::JsonPrimitive) ?: JsonNull)
                            },
                        )
                    }
                },
            )
        }
    }

    fun changeSignaturePreview(
        snapshot: ProjectSnapshot,
        languageId: String,
        source: SourceFile,
        position: SourcePosition,
        specs: List<SignatureParamSpec>,
        explicitStandard: String?,
        providerName: String,
        gate: DiagnosticsGate,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): DaemonRustPythonHandler.PreviewOutcome {
        if (languageId in setOf("html", "css", "yaml", "properties")) {
            refuse(
                "Change Signature applies to callable functions and methods, not $languageId descriptors.",
                "$languageId.changeSignatureUnsupported",
            )
        }
        val distinctNames = specs.map { it.name }.toSet()
        if (distinctNames.size != specs.size) {
            throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                "Change Signature parameter names must be unique.",
            )
        }

        if (languageId == "python") {
            val toolchain = PythonToolchain.fromPathOrNull()
                ?: refuse("Python interpreter is not installed on PATH.", "python.toolchainUnavailable")
            val pyPlan = changeSignaturePythonWithAst(snapshot, toolchain, source, position, specs)
            if (pyPlan != null) {
                return DaemonRustPythonHandler.PreviewOutcome(pyPlan, "python", providerName, gate)
            }
        }

        val callable = resolveCallableAtCursor(snapshot, languageId, source, position, explicitStandard, pool)
        for (spec in specs) {
            if (spec.originalIndex != null && (spec.originalIndex < 0 || spec.originalIndex >= callable.parameters.size)) {
                throw JsonRpcException(
                    JsonRpcErrorCodes.INVALID_PARAMS,
                    "Parameter originalIndex ${spec.originalIndex} is out of bounds for '${callable.callableName}'.",
                )
            }
        }

        val declSource = snapshot.trackedFiles.firstOrNull { it.path.normalize() == callable.file.normalize() }
            ?: source

        val callRefs = DaemonLanguageNavigationHandler.withPooledSemanticOps(
            pool = pool,
            languageId = languageId,
            snapshot = snapshot,
            targetPath = declSource.path,
            explicitStandard = explicitStandard,
        ) { ops ->
            ops.references(declSource.path, callable.namePosition, includeDeclaration = false)
        }.filter { loc ->
            !(loc.path.normalize() == declSource.path.normalize() &&
                loc.range.start.line == callable.namePosition.line &&
                loc.range.start.character == callable.namePosition.character)
        }

        if (callRefs.isNotEmpty()) {
            val missingDefault = specs.firstOrNull { it.originalIndex == null && it.defaultValue.isNullOrBlank() }
            if (missingDefault != null) {
                refuse(
                    "New parameter '${missingDefault.name}' requires a default call-site value because '${callable.callableName}' has ${callRefs.size} call site(s).",
                    "$languageId.changeSignatureMissingDefaultValue",
                )
            }
        }

        val newHeaderParams = renderDeclarationParameters(languageId, specs, callable.parameters)
        val editsByFile = LinkedHashMap<Path, MutableList<TextEdit>>()
        editsByFile.getOrPut(declSource.path) { ArrayList() }
            .add(TextEdit(callable.paramListRange, newHeaderParams))

        // Rename any renamed parameter inside the callable body
        if (callable.bodyRange != null) {
            for (spec in specs) {
                val origIdx = spec.originalIndex ?: continue
                val origParam = callable.parameters[origIdx]
                if (origParam.name != spec.name) {
                    val bodyRenames = findBodyIdentifierOccurrences(
                        content = declSource.content,
                        bodyRange = callable.bodyRange,
                        oldName = origParam.name,
                        newName = spec.name,
                    )
                    editsByFile.getOrPut(declSource.path) { ArrayList() }.addAll(bodyRenames)
                }
            }
        }

        var updatedCallCount = 0
        val seenCallRanges = HashSet<String>()
        for (ref in callRefs) {
            val refFile = snapshot.trackedFiles.firstOrNull { it.path.normalize() == ref.path.normalize() } ?: continue
            val parsedCall = parseCallArgumentsAfterRef(languageId, refFile.content, ref.range, callable.callableName)
                ?: continue
            val dedupKey = "${ProtocolPath.serialize(refFile.path)}:${parsedCall.argsRange.start.line}:${parsedCall.argsRange.start.character}"
            if (!seenCallRanges.add(dedupKey)) continue
            if (parsedCall.hasSpread) {
                refuse(
                    "Cannot change signature of '${callable.callableName}': call site at ${ProtocolPath.serialize(refFile.path)}:${parsedCall.argsRange.start.line + 1} uses spread/variadic unpacking.",
                    "$languageId.changeSignatureAmbiguousSpread",
                )
            }
            if (parsedCall.args.size != callable.parameters.size) {
                val requiredOldCount = callable.parameters.count { it.defaultValue == null }
                if (parsedCall.args.size < requiredOldCount || parsedCall.args.size > callable.parameters.size) {
                    continue
                }
            }
            val rewrittenArgs = specs.map { spec ->
                if (spec.originalIndex != null) {
                    if (spec.originalIndex < parsedCall.args.size) {
                        rewriteNamedArgumentIfPresent(
                            languageId = languageId,
                            rawArg = parsedCall.args[spec.originalIndex],
                            oldName = callable.parameters[spec.originalIndex].name,
                            newName = spec.name,
                        )
                    } else {
                        callable.parameters[spec.originalIndex].defaultValue
                            ?: spec.defaultValue
                            ?: refuse(
                                "Call site at ${ProtocolPath.serialize(refFile.path)}:${parsedCall.argsRange.start.line + 1} omits optional parameter '${callable.parameters[spec.originalIndex].name}' with no fallback value.",
                                "$languageId.changeSignatureMissingOptionalArg",
                            )
                    }
                } else {
                    spec.defaultValue!!.trim()
                }
            }
            val renderedCallArgs = if (languageId == "clojure") {
                if (rewrittenArgs.isEmpty()) "" else " " + rewrittenArgs.joinToString(" ")
            } else {
                rewrittenArgs.joinToString(", ")
            }
            editsByFile.getOrPut(refFile.path) { ArrayList() }
                .add(TextEdit(parsedCall.argsRange, renderedCallArgs))
            updatedCallCount += 1
        }

        val fileEdits = editsByFile.map { (path, edits) ->
            FileEdit.Modify(
                path = path,
                textEdits = deduplicateAndSortEdits(edits),
            )
        }
        val plan = PatchPlan(
            operation = "changeSignature",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 0.95,
            requiresUserApproval = true,
            summary = "Change signature of '${callable.callableName}' (${specs.size} parameter(s), $updatedCallCount call site(s) updated)",
            affectedFiles = fileEdits.map { it.path }.toSet(),
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Staged compiler diagnostics gate will validate declaration and call sites before apply."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.LANGUAGE_SERVER,
        )
        return DaemonRustPythonHandler.PreviewOutcome(plan, languageId, providerName, gate)
    }

    // ── Python AST Helpers (zero external LSP required) ───────────────────────

    private fun safeDeletePythonAstFallback(
        snapshot: ProjectSnapshot,
        toolchain: PythonToolchain,
        source: SourceFile,
        position: SourcePosition,
        providerName: String,
        gate: DiagnosticsGate,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val script = """
import ast, json, sys
payload = json.loads(sys.stdin.read())
target_file = payload["file"]
line = payload["line"] + 1
files = payload["files"]
src = files[target_file]
tree = ast.parse(src)
target = None
for node in ast.walk(tree):
    if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
        end_l = node.end_lineno or node.lineno
        if node.lineno <= line <= end_l:
            if target is None or (end_l - node.lineno) < ((target.end_lineno or target.lineno) - target.lineno):
                target = node
if target is None:
    print(json.dumps({"ok": False, "code": "not_found", "msg": "Place cursor on a Python function or class declaration."}))
    sys.exit(0)
name = target.name
start_l = min([d.lineno for d in getattr(target, "decorator_list", [])] + [target.lineno])
end_l = target.end_lineno or target.lineno
usages = []
for fpath, fcontent in files.items():
    try:
        ftree = ast.parse(fcontent)
    except Exception:
        continue
    for n in ast.walk(ftree):
        if isinstance(n, ast.Name) and n.id == name:
            nl = getattr(n, "lineno", 0)
            nc = getattr(n, "col_offset", 0)
            if fpath == target_file and start_l <= nl <= end_l:
                continue
            usages.append(f"{fpath}:{nl}:{nc + 1}")
        elif isinstance(n, ast.Attribute) and n.attr == name:
            nl = getattr(n, "lineno", 0)
            nc = getattr(n, "col_offset", 0)
            if fpath == target_file and start_l <= nl <= end_l:
                continue
            usages.append(f"{fpath}:{nl}:{nc + 1}")
if usages:
    print(json.dumps({"ok": False, "code": "has_usages", "name": name, "usages": usages}))
else:
    print(json.dumps({"ok": True, "name": name, "startLine": start_l - 1, "endLine": end_l - 1}))
""".trimIndent()
        val pyFiles = snapshot.trackedFiles
            .filter { it.languageId == "python" || it.path.toString().endsWith(".py") }
            .associate { ProtocolPath.serialize(it.path) to it.content }
        val payload = buildJsonObject {
            put("file", ProtocolPath.serialize(source.path))
            put("line", position.line)
            put("files", buildJsonObject { pyFiles.forEach { (k, v) -> put(k, v) } })
        }.toString()
        val obj = runPythonJson(toolchain, script, payload)
            ?: refuse("Could not analyze Python AST for Safe Delete.", "python.safeDeleteFailed")
        if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
            val code = obj["code"]?.jsonPrimitive?.content ?: "refused"
            if (code == "has_usages") {
                val name = obj["name"]?.jsonPrimitive?.content ?: "symbol"
                val list = obj["usages"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                refuse(
                    "Cannot safely delete '$name': ${list.size} active reference(s) found (${list.take(4).joinToString(", ")}).",
                    "python.safeDeleteHasUsages",
                )
            }
            refuse(obj["msg"]?.jsonPrimitive?.content ?: "Safe Delete target not found.", "python.safeDeleteTargetNotFound")
        }
        val name = obj["name"]!!.jsonPrimitive.content
        val sl = obj["startLine"]!!.jsonPrimitive.intOrNull ?: 0
        val el = obj["endLine"]!!.jsonPrimitive.intOrNull ?: sl
        val lines = source.content.split("\n")
        val rawRange = SourceRange(
            SourcePosition(sl, 0),
            SourcePosition(el, lines.getOrNull(el)?.length ?: 0),
        )
        val delRange = expandToCleanLineDeletionRange(source.content, rawRange)
        val plan = PatchPlan(
            operation = "safeDelete",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Safe delete unused Python declaration '$name' from ${ProtocolPath.serialize(source.path)}",
            affectedFiles = setOf(source.path),
            workspaceEdit = WorkspaceEdit(listOf(FileEdit.Modify(source.path, listOf(TextEdit(delRange, ""))))),
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Verified 0 workspace Python AST references."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
        return DaemonRustPythonHandler.PreviewOutcome(plan, "python", providerName, gate)
    }

    private fun inlinePythonWithAst(
        snapshot: ProjectSnapshot,
        toolchain: PythonToolchain,
        source: SourceFile,
        position: SourcePosition,
    ): PatchPlan? {
        val script = """
import ast, json, sys
payload = json.loads(sys.stdin.read())
src = payload["src"]
line = payload["line"] + 1
col = payload["col"]
tree = ast.parse(src)
lines = src.split("\n")

def get_text(node):
    sl, sc = node.lineno - 1, node.col_offset
    el, ec = (node.end_lineno or node.lineno) - 1, (node.end_col_offset or len(lines[sl]))
    if sl == el:
        return lines[sl][sc:ec]
    return "\n".join([lines[sl][sc:]] + lines[sl + 1:el] + [lines[el][:ec]])

# Find identifier at cursor or declaration on line
cursor_name = None
for n in ast.walk(tree):
    if isinstance(n, ast.Name) and n.lineno == line and n.col_offset <= col <= (n.end_col_offset or (n.col_offset + len(n.id))):
        cursor_name = n.id
        break
    elif isinstance(n, ast.FunctionDef) and n.lineno == line:
        cursor_name = n.name
        break
if cursor_name is None:
    for n in ast.walk(tree):
        if isinstance(n, ast.Assign) and n.lineno == line and len(n.targets) == 1 and isinstance(n.targets[0], ast.Name):
            cursor_name = n.targets[0].id
            break
if cursor_name is None:
    print(json.dumps({"ok": False}))
    sys.exit(0)

# Case 1: Single-return function def helper(p1, p2): return expr
for scope in [tree] + [n for n in ast.walk(tree) if isinstance(n, (ast.FunctionDef, ast.ClassDef))]:
    body = getattr(scope, "body", [])
    for stmt in body:
        if isinstance(stmt, ast.FunctionDef) and stmt.name == cursor_name and len(stmt.body) == 1 and isinstance(stmt.body[0], ast.Return) and stmt.body[0].value is not None:
            if stmt.args.vararg or stmt.args.kwarg or stmt.decorator_list:
                continue
            params = [a.arg for a in stmt.args.args]
            ret_node = stmt.body[0].value
            calls = []
            for n in ast.walk(tree):
                if isinstance(n, ast.Call) and isinstance(n.func, ast.Name) and n.func.id == cursor_name:
                    if n.keywords or any(isinstance(a, ast.Starred) for a in n.args) or len(n.args) != len(params):
                        print(json.dumps({"ok": False}))
                        sys.exit(0)
                    calls.append(n)
            if not calls:
                print(json.dumps({"ok": False, "reason": "no_usages", "name": cursor_name}))
                sys.exit(0)
            edits = []
            ret_src = get_text(ret_node)
            for c in calls:
                arg_map = {params[i]: f"({get_text(c.args[i])})" if not isinstance(c.args[i], (ast.Name, ast.Constant)) else get_text(c.args[i]) for i in range(len(params))}
                # Token-safe replacement via AST ranges inside ret_node
                sub_edits = []
                base_l, base_c = ret_node.lineno, ret_node.col_offset
                for sub in ast.walk(ret_node):
                    if isinstance(sub, ast.Name) and sub.id in arg_map and sub.lineno == base_l:
                        sub_edits.append((sub.col_offset - base_c, (sub.end_col_offset or (sub.col_offset + len(sub.id))) - base_c, arg_map[sub.id]))
                rendered = ret_src
                if "\n" not in ret_src:
                    for s, e, rep in sorted(sub_edits, reverse=True):
                        rendered = rendered[:s] + rep + rendered[e:]
                edits.append({
                    "sl": c.lineno - 1, "sc": c.col_offset,
                    "el": (c.end_lineno or c.lineno) - 1, "ec": c.end_col_offset,
                    "text": f"({rendered})" if isinstance(ret_node, ast.BinOp) else rendered
                })
            print(json.dumps({
                "ok": True,
                "name": cursor_name,
                "declSl": stmt.lineno - 1,
                "declEl": (stmt.end_lineno or stmt.lineno) - 1,
                "edits": edits
            }))
            sys.exit(0)

# Case 2: Single immutable assignment x = expr
assigns = []
aug_assigns = []
loads = []
for n in ast.walk(tree):
    if isinstance(n, ast.Assign):
        for t in n.targets:
            if isinstance(t, ast.Name) and t.id == cursor_name:
                assigns.append(n)
    elif isinstance(n, ast.AugAssign) and isinstance(n.target, ast.Name) and n.target.id == cursor_name:
        aug_assigns.append(n)
    elif isinstance(n, ast.Name) and n.id == cursor_name and isinstance(n.ctx, ast.Load):
        loads.append(n)

if len(assigns) != 1 or aug_assigns or len(assigns[0].targets) != 1:
    print(json.dumps({"ok": False}))
    sys.exit(0)
if not loads:
    print(json.dumps({"ok": False, "reason": "no_usages", "name": cursor_name}))
    sys.exit(0)
assign_stmt = assigns[0]
val_text = get_text(assign_stmt.value)
rep_text = f"({val_text})" if isinstance(assign_stmt.value, (ast.BinOp, ast.BoolOp, ast.IfExp, ast.Compare)) else val_text
edits = [{
    "sl": ld.lineno - 1, "sc": ld.col_offset,
    "el": (ld.end_lineno or ld.lineno) - 1, "ec": ld.end_col_offset or (ld.col_offset + len(cursor_name)),
    "text": rep_text
} for ld in loads]
print(json.dumps({
    "ok": True,
    "name": cursor_name,
    "declSl": assign_stmt.lineno - 1,
    "declEl": (assign_stmt.end_lineno or assign_stmt.lineno) - 1,
    "edits": edits
}))
""".trimIndent()
        val payload = buildJsonObject {
            put("src", source.content)
            put("line", position.line)
            put("col", position.character)
        }.toString()
        val obj = runPythonJson(toolchain, script, payload) ?: return null
        if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
            if (obj["reason"]?.jsonPrimitive?.content == "no_usages") {
                val nm = obj["name"]?.jsonPrimitive?.content ?: "symbol"
                refuse("Cannot inline '$nm': symbol has no usage references.", "python.inlineNoUsages")
            }
            return null
        }
        val name = obj["name"]!!.jsonPrimitive.content
        val declSl = obj["declSl"]!!.jsonPrimitive.intOrNull ?: 0
        val declEl = obj["declEl"]!!.jsonPrimitive.intOrNull ?: declSl
        val lines = source.content.split("\n")
        val delRange = expandToCleanLineDeletionRange(
            source.content,
            SourceRange(SourcePosition(declSl, 0), SourcePosition(declEl, lines.getOrNull(declEl)?.length ?: 0)),
        )
        val edits = ArrayList<TextEdit>()
        edits.add(TextEdit(delRange, ""))
        val rawEdits = obj["edits"]?.jsonArray.orEmpty()
        for (e in rawEdits) {
            val eo = e.jsonObject
            edits.add(
                TextEdit(
                    SourceRange(
                        SourcePosition(eo["sl"]!!.jsonPrimitive.intOrNull!!, eo["sc"]!!.jsonPrimitive.intOrNull!!),
                        SourcePosition(eo["el"]!!.jsonPrimitive.intOrNull!!, eo["ec"]!!.jsonPrimitive.intOrNull!!),
                    ),
                    eo["text"]!!.jsonPrimitive.content,
                ),
            )
        }
        return PatchPlan(
            operation = "inline",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Inline Python '$name' across ${rawEdits.size} reference(s) in ${ProtocolPath.serialize(source.path)}",
            affectedFiles = setOf(source.path),
            workspaceEdit = WorkspaceEdit(listOf(FileEdit.Modify(source.path, deduplicateAndSortEdits(edits)))),
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Verified by Python stdlib ast.parse; staged diagnostics gate will run before apply."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    private fun changeSignaturePythonWithAst(
        snapshot: ProjectSnapshot,
        toolchain: PythonToolchain,
        source: SourceFile,
        position: SourcePosition,
        specs: List<SignatureParamSpec>,
    ): PatchPlan? {
        val script = """
import ast, json, sys
payload = json.loads(sys.stdin.read())
target_file = payload["file"]
line = payload["line"] + 1
specs = payload["specs"]
files = payload["files"]
src = files[target_file]
tree = ast.parse(src)
lines = src.split("\n")

target_fn = None
for n in ast.walk(tree):
    if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef)):
        end_l = n.end_lineno or n.lineno
        if n.lineno <= line <= end_l:
            if target_fn is None or (end_l - n.lineno) < ((target_fn.end_lineno or target_fn.lineno) - target_fn.lineno):
                target_fn = n
if target_fn is None or target_fn.args.vararg or target_fn.args.kwarg:
    print(json.dumps({"ok": False}))
    sys.exit(0)

old_args = target_fn.args.args
old_defaults = [None] * (len(old_args) - len(target_fn.args.defaults)) + target_fn.args.defaults

def slice_src(src_lines, node):
    sl, sc = node.lineno - 1, node.col_offset
    el, ec = (node.end_lineno or node.lineno) - 1, node.end_col_offset
    if sl == el:
        return src_lines[sl][sc:ec]
    return "\n".join([src_lines[sl][sc:]] + src_lines[sl + 1:el] + [src_lines[el][:ec]])

old_param_info = []
for idx, a in enumerate(old_args):
    ann = slice_src(lines, a.annotation) if a.annotation is not None else None
    dfl = slice_src(lines, old_defaults[idx]) if old_defaults[idx] is not None else None
    old_param_info.append({"name": a.arg, "type": ann, "default": dfl})

# Build new parameter list text
has_seen_default = False
rendered_params = []
for sp in specs:
    nm = sp["name"]
    tp = sp.get("typeAnnotation")
    df = sp.get("defaultValue")
    oi = sp.get("originalIndex")
    if oi is not None and (tp is None or tp == ""):
        tp = old_param_info[oi]["type"]
    part = nm + (f": {tp}" if tp else "")
    # Only emit `= default` in Python header if previous param had a default AND this had one in original
    if oi is not None and old_param_info[oi]["default"] is not None:
        part += f" = {old_param_info[oi]['default']}"
        has_seen_default = True
    elif has_seen_default and df:
        part += f" = {df}"
    rendered_params.append(part)

# Locate paren span in target_fn header
hdr_start_line = target_fn.lineno - 1
body_start_line = target_fn.body[0].lineno - 1
hdr_text = "\n".join(lines[hdr_start_line:body_start_line + 1])
def_pos = hdr_text.find("def " + target_fn.name)
open_p = hdr_text.find("(", def_pos)
depth = 0
close_p = -1
for i in range(open_p, len(hdr_text)):
    if hdr_text[i] == "(": depth += 1
    elif hdr_text[i] == ")":
        depth -= 1
        if depth == 0:
            close_p = i
            break
if open_p < 0 or close_p < 0:
    print(json.dumps({"ok": False}))
    sys.exit(0)

def offset_to_pos(base_line, text_chunk, off):
    sub = text_chunk[:off].split("\n")
    return base_line + len(sub) - 1, len(sub[-1])

p_sl, p_sc = offset_to_pos(hdr_start_line, hdr_text, open_p + 1)
p_el, p_ec = offset_to_pos(hdr_start_line, hdr_text, close_p)

file_edits = {target_file: [{"sl": p_sl, "sc": p_sc, "el": p_el, "ec": p_ec, "text": ", ".join(rendered_params)}]}

# Body renames for renamed params
rename_map = {}
for sp in specs:
    oi = sp.get("originalIndex")
    if oi is not None and old_param_info[oi]["name"] != sp["name"]:
        rename_map[old_param_info[oi]["name"]] = sp["name"]

for stmt in target_fn.body:
    for n in ast.walk(stmt):
        if isinstance(n, ast.Name) and n.id in rename_map:
            file_edits[target_file].append({
                "sl": n.lineno - 1, "sc": n.col_offset,
                "el": (n.end_lineno or n.lineno) - 1, "ec": n.end_col_offset or (n.col_offset + len(n.id)),
                "text": rename_map[n.id]
            })

call_count = 0
for fpath, fcontent in files.items():
    flines = fcontent.split("\n")
    try:
        ftree = ast.parse(fcontent)
    except Exception:
        continue
    for n in ast.walk(ftree):
        if isinstance(n, ast.Call) and isinstance(n.func, ast.Name) and n.func.id == target_fn.name:
            if any(isinstance(a, ast.Starred) for a in n.args) or any(k.arg is None for k in n.keywords):
                print(json.dumps({"ok": False, "error": f"Call site in {fpath}:{n.lineno} uses *args/**kwargs unpacking."}))
                sys.exit(0)
            kw_by_name = {k.arg: slice_src(flines, k.value) for k in n.keywords if k.arg}
            new_call_args = []
            for sp in specs:
                oi = sp.get("originalIndex")
                if oi is not None:
                    oname = old_param_info[oi]["name"]
                    if oi < len(n.args):
                        new_call_args.append(slice_src(flines, n.args[oi]))
                    elif oname in kw_by_name:
                        new_call_args.append(f"{sp['name']}={kw_by_name[oname]}")
                    elif old_param_info[oi]["default"] is not None:
                        new_call_args.append(old_param_info[oi]["default"])
                    else:
                        print(json.dumps({"ok": False, "error": f"Call site in {fpath}:{n.lineno} is missing argument '{oname}'."}))
                        sys.exit(0)
                else:
                    dv = sp.get("defaultValue")
                    if not dv:
                        print(json.dumps({"ok": False, "error": f"New parameter '{sp['name']}' requires a default value for call sites."}))
                        sys.exit(0)
                    new_call_args.append(dv)
            call_src = slice_src(flines, n)
            fn_src = slice_src(flines, n.func)
            open_idx = call_src.find("(", len(fn_src))
            close_idx = call_src.rfind(")")
            if open_idx < 0 or close_idx < 0:
                continue
            c_sl, c_sc = offset_to_pos(n.lineno - 1, flines[n.lineno - 1][:n.col_offset] + call_src, n.col_offset + open_idx + 1)
            c_el, c_ec = offset_to_pos(n.lineno - 1, flines[n.lineno - 1][:n.col_offset] + call_src, n.col_offset + close_idx)
            file_edits.setdefault(fpath, []).append({
                "sl": c_sl, "sc": c_sc, "el": c_el, "ec": c_ec,
                "text": ", ".join(new_call_args)
            })
            call_count += 1

print(json.dumps({"ok": True, "fnName": target_fn.name, "calls": call_count, "fileEdits": file_edits}))
""".trimIndent()
        val pyFiles = snapshot.trackedFiles
            .filter { it.languageId == "python" || it.path.toString().endsWith(".py") }
            .associate { ProtocolPath.serialize(it.path) to it.content }
        val payload = buildJsonObject {
            put("file", ProtocolPath.serialize(source.path))
            put("line", position.line)
            put(
                "specs",
                buildJsonArray {
                    for (s in specs) {
                        add(
                            buildJsonObject {
                                put("originalIndex", s.originalIndex?.let(::JsonPrimitive) ?: JsonNull)
                                put("name", s.name)
                                put("typeAnnotation", s.typeAnnotation?.let(::JsonPrimitive) ?: JsonNull)
                                put("defaultValue", s.defaultValue?.let(::JsonPrimitive) ?: JsonNull)
                            },
                        )
                    }
                },
            )
            put("files", buildJsonObject { pyFiles.forEach { (k, v) -> put(k, v) } })
        }.toString()
        val obj = runPythonJson(toolchain, script, payload) ?: return null
        if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
            obj["error"]?.jsonPrimitive?.content?.let { errMsg ->
                refuse(errMsg, "python.changeSignatureRefused")
            }
            return null
        }
        val fnName = obj["fnName"]!!.jsonPrimitive.content
        val callCount = obj["calls"]!!.jsonPrimitive.intOrNull ?: 0
        val editsObj = obj["fileEdits"]!!.jsonObject
        val fileEdits = editsObj.entries.mapNotNull { (relStr, arrElem) ->
            val tracked = snapshot.trackedFiles.firstOrNull { ProtocolPath.serialize(it.path) == relStr } ?: return@mapNotNull null
            val tEdits = arrElem.jsonArray.map { item ->
                val io = item.jsonObject
                TextEdit(
                    SourceRange(
                        SourcePosition(io["sl"]!!.jsonPrimitive.intOrNull!!, io["sc"]!!.jsonPrimitive.intOrNull!!),
                        SourcePosition(io["el"]!!.jsonPrimitive.intOrNull!!, io["ec"]!!.jsonPrimitive.intOrNull!!),
                    ),
                    io["text"]!!.jsonPrimitive.content,
                )
            }
            FileEdit.Modify(tracked.path, deduplicateAndSortEdits(tEdits))
        }
        return PatchPlan(
            operation = "changeSignature",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Change signature of Python '$fnName' (${specs.size} parameter(s), $callCount call site(s) updated)",
            affectedFiles = fileEdits.map { it.path }.toSet(),
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Verified by Python stdlib ast.parse; staged diagnostics gate will run before apply."),
            riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    // ── CSS & Config Inlining Helpers ─────────────────────────────────────────

    private fun inlineCssCustomProperty(
        snapshot: ProjectSnapshot,
        source: SourceFile,
        position: SourcePosition,
        providerName: String,
        gate: DiagnosticsGate,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val lines = source.content.split("\n")
        val lineText = lines.getOrNull(position.line)
            ?: refuse("Cursor position is outside ${ProtocolPath.serialize(source.path)}.", "css.inlineOutOfRange")
        val tokenMatch = Regex("""--[A-Za-z0-9_-]+""").findAll(lineText)
            .firstOrNull { position.character in it.range.first..(it.range.last + 1) }
            ?: Regex("""--[A-Za-z0-9_-]+""").find(lineText)
            ?: refuse("Place the cursor on a CSS `--custom-property` declaration or `var(--*)` usage.", "css.inlineTargetNotFound")
        val propName = tokenMatch.value

        val declRegex = Regex("""(?m)^[ \t]*${Regex.escape(propName)}\s*:\s*([^;\n]+);\s*$""")
        var declFile: SourceFile? = null
        var declMatch: MatchResult? = null
        for (sf in listOf(source) + snapshot.trackedFiles.filter { it.path != source.path && (it.languageId == "css" || it.path.toString().endsWith(".css")) }) {
            val m = declRegex.find(sf.content)
            if (m != null) {
                declFile = sf
                declMatch = m
                break
            }
        }
        val foundFile = declFile ?: refuse("Could not find `--custom-property` declaration for '$propName'.", "css.inlineDeclNotFound")
        val foundMatch = declMatch!!
        val valueText = foundMatch.groupValues[1].trim()

        val varRegex = Regex("""var\(\s*${Regex.escape(propName)}(?:\s*,[^)]+)?\s*\)""")
        val editsByFile = LinkedHashMap<Path, MutableList<TextEdit>>()
        var usageCount = 0
        for (sf in snapshot.trackedFiles.filter { it.languageId in setOf("css", "html") || it.path.toString().endsWith(".css") || it.path.toString().endsWith(".html") }) {
            for (um in varRegex.findAll(sf.content)) {
                val r = offsetSpanToRange(sf.content, um.range.first, um.range.last + 1)
                editsByFile.getOrPut(sf.path) { ArrayList() }.add(TextEdit(r, valueText))
                usageCount += 1
            }
        }
        if (usageCount == 0) {
            refuse("Cannot inline '$propName': no `var($propName)` references found in workspace.", "css.inlineNoUsages")
        }
        val declRawRange = offsetSpanToRange(foundFile.content, foundMatch.range.first, foundMatch.range.last + 1)
        val declDeleteRange = expandToCleanLineDeletionRange(foundFile.content, declRawRange)
        editsByFile.getOrPut(foundFile.path) { ArrayList() }.add(TextEdit(declDeleteRange, ""))

        val fileEdits = editsByFile.map { (p, e) -> FileEdit.Modify(p, deduplicateAndSortEdits(e)) }
        val plan = PatchPlan(
            operation = "inline",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Inline CSS custom property '$propName' ('$valueText') across $usageCount usage(s)",
            affectedFiles = fileEdits.map { it.path }.toSet(),
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Verified by web-ast-check diagnostics gate."),
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
        return DaemonRustPythonHandler.PreviewOutcome(plan, "css", providerName, gate)
    }

    private fun inlineConfigPlaceholder(
        snapshot: ProjectSnapshot,
        languageId: String,
        source: SourceFile,
        position: SourcePosition,
        providerName: String,
        gate: DiagnosticsGate,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): DaemonRustPythonHandler.PreviewOutcome {
        val client = DaemonEnterpriseHandler.buildClientForSnapshot(snapshot, source)
        val model = client.inspectModel()
        val defs = DaemonLanguageNavigationHandler.withPooledSemanticOps(
            pool = pool,
            languageId = languageId,
            snapshot = snapshot,
            targetPath = source.path,
            explicitStandard = null,
        ) { ops ->
            ops.references(source.path, position, includeDeclaration = true)
        }
        val matchedProp = model.configProperties.firstOrNull { cp ->
            cp.profileValues.any { pv ->
                defs.any { d -> d.path.normalize() == pv.file.normalize() && d.range.start.line == pv.range.start.line }
            }
        } ?: refuse("Place the cursor on a configuration property with a default profile value to inline `${'$'}{...}` placeholders.", "$languageId.inlineTargetNotFound")

        val defaultVal = matchedProp.profileValues.firstOrNull { it.profile == "default" }?.value
            ?: matchedProp.profileValues.firstOrNull()?.value
            ?: refuse("Configuration property '${matchedProp.canonicalKey}' has no scalar value to inline.", "$languageId.inlineNoValue")

        val placeholderRegex = Regex("""\$\{\s*${Regex.escape(matchedProp.canonicalKey)}(?::[^}]*)?\s*\}""")
        val editsByFile = LinkedHashMap<Path, MutableList<TextEdit>>()
        var count = 0
        for (sf in snapshot.trackedFiles) {
            val fname = sf.path.fileName?.toString()?.lowercase().orEmpty()
            if (!fname.endsWith(".properties") && !fname.endsWith(".yml") && !fname.endsWith(".yaml")) continue
            for (m in placeholderRegex.findAll(sf.content)) {
                val r = offsetSpanToRange(sf.content, m.range.first, m.range.last + 1)
                editsByFile.getOrPut(sf.path) { ArrayList() }.add(TextEdit(r, defaultVal))
                count += 1
            }
        }
        if (count == 0) {
            refuse(
                "No `${'$'}{${matchedProp.canonicalKey}}` interpolations were found in workspace configuration files.",
                "$languageId.inlineNoUsages",
            )
        }
        val fileEdits = editsByFile.map { (p, e) -> FileEdit.Modify(p, deduplicateAndSortEdits(e)) }
        val plan = PatchPlan(
            operation = "inline",
            status = PatchStatus.PREVIEW,
            snapshotHash = snapshot.hash,
            confidence = 1.0,
            requiresUserApproval = true,
            summary = "Inline configuration placeholder '${'$'}{${matchedProp.canonicalKey}}' -> '$defaultVal' across $count occurrence(s)",
            affectedFiles = fileEdits.map { it.path }.toSet(),
            workspaceEdit = WorkspaceEdit(fileEdits),
            diagnosticsAfterPreview = emptyList(),
            warnings = listOf("Verified by enterprise-config-check diagnostics gate."),
            riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.NATIVE_AST,
        )
        return DaemonRustPythonHandler.PreviewOutcome(plan, languageId, providerName, gate)
    }

    // ── Generic Multi-Language Signature & Span Parsers ───────────────────────

    private fun resolveCallableAtCursor(
        snapshot: ProjectSnapshot,
        languageId: String,
        source: SourceFile,
        position: SourcePosition,
        explicitStandard: String?,
        pool: DaemonLanguageNavigationHandler.LspSessionPool,
    ): InspectedCallable {
        // First try direct header detection around cursor in `source` (works even without external LSP binary!)
        val localDirect = parseCallableDeclarationNearLine(languageId, source, position.line)
        if (localDirect != null) return localDirect

        // Otherwise resolve via semantic definition + documentSymbols
        return DaemonLanguageNavigationHandler.withPooledSemanticOps(
            pool = pool,
            languageId = languageId,
            snapshot = snapshot,
            targetPath = source.path,
            explicitStandard = explicitStandard,
        ) { ops ->
            val defs = ops.definition(source.path, position)
            val declLoc = defs.firstOrNull()
            val declFile = if (declLoc != null) {
                snapshot.trackedFiles.firstOrNull { it.path.normalize() == declLoc.path.normalize() } ?: source
            } else {
                source
            }
            val searchLine = declLoc?.range?.start?.line ?: position.line
            parseCallableDeclarationNearLine(languageId, declFile, searchLine)
                ?: run {
                    val syms = flattenDocSymbols(ops.documentSymbols(declFile.path))
                    val enclosing = syms
                        .filter { it.kind.lowercase() in setOf("function", "method", "constructor") }
                        .filter { rangeContains(it.range, SourcePosition(searchLine, 0)) || it.selectionRange.start.line == searchLine }
                        .minByOrNull { rangeSpanScore(it.range) }
                    if (enclosing != null) {
                        parseCallableDeclarationNearLine(languageId, declFile, enclosing.selectionRange.start.line, enclosing.range)
                    } else {
                        null
                    }
                }
        } ?: refuse(
            "Place the cursor on a function or method declaration (or call site) to inspect or change its signature.",
            "$languageId.signatureTargetNotFound",
        )
    }

    internal fun parseCallableDeclarationNearLine(
        languageId: String,
        file: SourceFile,
        targetLine: Int,
        knownSymRange: SourceRange? = null,
    ): InspectedCallable? {
        val content = file.content
        val lineStarts = computeLineStarts(content)
        if (targetLine < 0 || targetLine >= lineStarts.size) return null

        if (languageId == "clojure") {
            val startOff = lineStarts[targetLine]
            val defnRegex = Regex("""\(\s*defn-?\s+([A-Za-z_*+!\-?<>=][A-Za-z0-9_*+!\-?<>=.]*)\s*(?:"[^"]*"\s*)?\[([^\]]*)\]""")
            val match = defnRegex.find(content, (startOff - 120).coerceAtLeast(0))
                ?.takeIf { offsetToPosition(lineStarts, it.range.first).line <= targetLine + 1 }
                ?: return null
            val fnName = match.groups[1]!!.value
            val namePos = offsetToPosition(lineStarts, match.groups[1]!!.range.first)
            val bracketGroup = match.groups[2]!!
            val paramRange = SourceRange(
                offsetToPosition(lineStarts, bracketGroup.range.first),
                offsetToPosition(lineStarts, bracketGroup.range.last + 1),
            )
            val rawTokens = bracketGroup.value.trim().split(Regex("""\s+""")).filter { it.isNotBlank() && it != "&" }
            val params = rawTokens.mapIndexed { i, tok -> InspectedParam(i, tok, null, null) }
            val closeForm = findBalancedClosing(content, match.range.first, '(', ')') ?: content.length
            val bodyRange = SourceRange(paramRange.end, offsetToPosition(lineStarts, closeForm))
            return InspectedCallable(fnName, file.path, namePos, paramRange, bodyRange, params)
        }

        // Search from up to 3 lines above targetLine (in case cursor is inside multi-line header or body top)
        val windowStartLine = (knownSymRange?.start?.line ?: targetLine).coerceIn(0, lineStarts.size - 1)
        val searchStart = lineStarts[windowStartLine]
        val searchEnd = lineStarts.getOrElse((windowStartLine + 6).coerceAtMost(lineStarts.size - 1)) { content.length }
            .coerceAtLeast((searchStart + 512).coerceAtMost(content.length))
        val window = content.substring(searchStart, searchEnd)

        val headerPattern = when (languageId) {
            "rust" -> Regex("""\bfn\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?:<[^>]*>)?\s*\(""")
            "python" -> Regex("""\bdef\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(""")
            "go" -> Regex("""\bfunc\s+(?:\([^)]*\)\s*)?([A-Za-z_][A-Za-z0-9_]*)\s*(?:\[[^\]]*\])?\s*\(""")
            "swift" -> Regex("""\bfunc\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?:<[^>]*>)?\s*\(""")
            "scala" -> Regex("""\bdef\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?:\[[^\]]*\])?\s*\(""")
            "typescript" -> Regex("""(?:function\s+([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*(?:<[^>]*>)?\s*\(|(?:const|let|var)\s+([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*=\s*(?:async\s*)?\(|^\s*(?:public\s+|private\s+|protected\s+|static\s+|async\s+)*([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*(?:<[^>]*>)?\s*\()""", setOf(RegexOption.MULTILINE))
            else -> Regex("""\b([A-Za-z_][A-Za-z0-9_]*)\s*\(""")
        }

        val controlKeywords = setOf("if", "for", "while", "switch", "catch", "return", "sizeof", "typeof", "match")
        val match = headerPattern.findAll(window).firstOrNull { m ->
            val candidateName = (1 until m.groupValues.size).asSequence()
                .map { m.groupValues[it] }
                .firstOrNull { it.isNotBlank() }
                .orEmpty()
            candidateName.isNotBlank() && candidateName !in controlKeywords
        } ?: return null

        val nameGroupIdx = (1 until match.groups.size).first { match.groups[it] != null }
        val fnName = match.groups[nameGroupIdx]!!.value
        val absNameOffset = searchStart + match.groups[nameGroupIdx]!!.range.first
        val absOpenParen = searchStart + match.range.last // points to '('
        val absCloseParen = findBalancedClosing(content, absOpenParen, '(', ')') ?: return null

        val rawParamSection = content.substring(absOpenParen + 1, absCloseParen)
        val rawSegments = splitTopLevelCommas(rawParamSection)
        var effectiveStartOffset = absOpenParen + 1
        val filteredSegments = if (languageId == "rust" || languageId == "python") {
            val first = rawSegments.firstOrNull()?.trim().orEmpty()
            if ((languageId == "rust" && (first == "self" || first == "&self" || first == "&mut self")) ||
                (languageId == "python" && (first == "self" || first == "cls"))
            ) {
                val firstComma = findFirstTopLevelComma(rawParamSection)
                effectiveStartOffset = if (firstComma >= 0) {
                    var after = absOpenParen + 1 + firstComma + 1
                    while (after < absCloseParen && content[after].isWhitespace()) after++
                    after
                } else {
                    absCloseParen
                }
                rawSegments.drop(1)
            } else {
                rawSegments
            }
        } else {
            rawSegments
        }

        val parsedParams = filteredSegments
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapIndexed { idx, seg -> parseSingleParameter(languageId, idx, seg) }

        val bodyRange = knownSymRange?.let { SourceRange(offsetToPosition(lineStarts, absCloseParen + 1), it.end) }
            ?: findBraceBodyRange(content, lineStarts, absCloseParen + 1)

        return InspectedCallable(
            callableName = fnName,
            file = file.path,
            namePosition = offsetToPosition(lineStarts, absNameOffset),
            paramListRange = SourceRange(
                offsetToPosition(lineStarts, effectiveStartOffset),
                offsetToPosition(lineStarts, absCloseParen),
            ),
            bodyRange = bodyRange,
            parameters = parsedParams,
        )
    }

    private fun parseSingleParameter(languageId: String, index: Int, raw: String): InspectedParam {
        val eqIdx = findTopLevelChar(raw, '=')
        val lhs = (if (eqIdx >= 0) raw.substring(0, eqIdx) else raw).trim()
        val defaultVal = if (eqIdx >= 0) raw.substring(eqIdx + 1).trim().takeIf { it.isNotEmpty() } else null

        return when (languageId) {
            "rust", "python", "typescript", "scala", "swift" -> {
                val colonIdx = findTopLevelChar(lhs, ':')
                if (colonIdx >= 0) {
                    val rawName = lhs.substring(0, colonIdx).trim()
                        .removePrefix("mut ").removePrefix("val ").removePrefix("var ")
                        .split(Regex("""\s+""")).last()
                        .removeSuffix("?")
                    val typeAnn = lhs.substring(colonIdx + 1).trim()
                    InspectedParam(index, rawName, typeAnn, defaultVal)
                } else {
                    val cleanName = lhs.removePrefix("mut ").split(Regex("""\s+""")).last()
                    InspectedParam(index, cleanName, null, defaultVal)
                }
            }
            "go" -> {
                val parts = lhs.split(Regex("""\s+"""), limit = 2)
                if (parts.size == 2) InspectedParam(index, parts[0], parts[1], null)
                else InspectedParam(index, parts[0], null, null)
            }
            else -> {
                // C / C++ / ObjC / C# / Groovy: `<Type> <name>`
                val identMatch = Regex("""([A-Za-z_@][A-Za-z0-9_]*)\s*(?:\[\s*\])?$""").find(lhs)
                if (identMatch != null) {
                    val pName = identMatch.groupValues[1]
                    val pType = lhs.substring(0, identMatch.range.first).trim().takeIf { it.isNotEmpty() }
                    InspectedParam(index, pName, pType, defaultVal)
                } else {
                    InspectedParam(index, lhs, null, defaultVal)
                }
            }
        }
    }

    private fun renderDeclarationParameters(
        languageId: String,
        specs: List<SignatureParamSpec>,
        originals: List<InspectedParam>,
    ): String {
        if (languageId == "clojure") {
            return specs.joinToString(" ") { it.name }
        }
        return specs.joinToString(", ") { spec ->
            val orig = spec.originalIndex?.let { originals[it] }
            val effectiveType = spec.typeAnnotation?.takeIf { it.isNotBlank() } ?: orig?.typeAnnotation
            val keepHeaderDefault = orig?.defaultValue
            when (languageId) {
                "rust" -> "${spec.name}: ${effectiveType ?: "i32"}"
                "go" -> if (effectiveType != null) "${spec.name} $effectiveType" else spec.name
                "scala" -> "${spec.name}: ${effectiveType ?: "Any"}" + (keepHeaderDefault?.let { " = $it" } ?: "")
                "swift" -> "${spec.name}: ${effectiveType ?: "Any"}" + (keepHeaderDefault?.let { " = $it" } ?: "")
                "typescript", "python" -> {
                    val typed = if (effectiveType != null) "${spec.name}: $effectiveType" else spec.name
                    if (keepHeaderDefault != null) "$typed = $keepHeaderDefault" else typed
                }
                "cpp", "objc", "csharp" -> {
                    val typed = "${effectiveType ?: "int"} ${spec.name}"
                    if (keepHeaderDefault != null) "$typed = $keepHeaderDefault" else typed
                }
                "groovy" -> {
                    val typed = if (effectiveType != null) "$effectiveType ${spec.name}" else spec.name
                    if (keepHeaderDefault != null) "$typed = $keepHeaderDefault" else typed
                }
                else -> if (effectiveType != null) "${spec.name}: $effectiveType" else spec.name
            }
        }
    }

    private data class ParsedCallSite(
        val argsRange: SourceRange,
        val args: List<String>,
        val hasSpread: Boolean,
    )

    private fun parseCallArgumentsAfterRef(
        languageId: String,
        content: String,
        refRange: SourceRange,
        callableName: String,
    ): ParsedCallSite? {
        val lineStarts = computeLineStarts(content)
        val refStartOff = positionToOffset(lineStarts, content.length, refRange.start)

        if (languageId == "clojure") {
            var openParen = refStartOff
            while (openParen > 0 && content[openParen].isWhitespace()) openParen--
            if (openParen > 0 && content[openParen] != '(' && content[openParen - 1] == '(') openParen -= 1
            if (openParen < 0 || content[openParen] != '(') return null
            val headAfterParen = content.substring(openParen + 1).trimStart()
            if (headAfterParen.startsWith("defn")) return null
            val closeParen = findBalancedClosing(content, openParen, '(', ')') ?: return null
            val nameEndOff = (openParen + 1 + content.substring(openParen + 1, closeParen).indexOf(callableName) + callableName.length)
                .coerceAtMost(closeParen)
            val rawArgs = splitClojureForms(content.substring(nameEndOff, closeParen))
            return ParsedCallSite(
                argsRange = SourceRange(offsetToPosition(lineStarts, nameEndOff), offsetToPosition(lineStarts, closeParen)),
                args = rawArgs,
                hasSpread = rawArgs.any { it == "apply" },
            )
        }

        // Advance past identifier (and optional generic `<...>` turbofish / type args) to `(`
        var cursor = refStartOff
        while (cursor < content.length && (content[cursor].isLetterOrDigit() || content[cursor] == '_' || content[cursor] == '$')) {
            cursor++
        }
        while (cursor < content.length && content[cursor].isWhitespace()) cursor++
        if (cursor + 2 < content.length && content.startsWith("::<", cursor)) {
            val closeAngle = findBalancedClosing(content, cursor + 2, '<', '>') ?: return null
            cursor = closeAngle + 1
        } else if (cursor < content.length && content[cursor] == '<') {
            val closeAngle = findBalancedClosing(content, cursor, '<', '>')
            if (closeAngle != null && closeAngle + 1 < content.length && content[closeAngle + 1] == '(') {
                cursor = closeAngle + 1
            }
        }
        while (cursor < content.length && content[cursor].isWhitespace()) cursor++
        if (cursor >= content.length || content[cursor] != '(') return null

        // Make sure this isn't the declaration header itself (`fn foo(`, `func foo(`, `function foo(`, `def foo(`)
        val lineStart = lineStarts[refRange.start.line]
        val prefixOnLine = content.substring(lineStart, refStartOff).trim()
        if (prefixOnLine.endsWith("fn") || prefixOnLine.endsWith("func") ||
            prefixOnLine.endsWith("function") || prefixOnLine.endsWith("def")
        ) {
            return null
        }

        val closeParen = findBalancedClosing(content, cursor, '(', ')') ?: return null
        val inner = content.substring(cursor + 1, closeParen)
        val args = splitTopLevelCommas(inner).map { it.trim() }.filter { it.isNotEmpty() }
        val hasSpread = args.any { it.startsWith("...") || it.startsWith("*") && !it.startsWith("*(") && languageId == "python" }
        return ParsedCallSite(
            argsRange = SourceRange(
                offsetToPosition(lineStarts, cursor + 1),
                offsetToPosition(lineStarts, closeParen),
            ),
            args = args,
            hasSpread = hasSpread,
        )
    }

    private fun rewriteNamedArgumentIfPresent(
        languageId: String,
        rawArg: String,
        oldName: String,
        newName: String,
    ): String {
        if (oldName == newName) return rawArg
        return when (languageId) {
            "swift", "csharp", "groovy", "scala" -> {
                val sep = if (languageId == "scala") '=' else ':'
                val idx = findTopLevelChar(rawArg, sep)
                if (idx > 0 && rawArg.substring(0, idx).trim() == oldName) {
                    "$newName$sep ${rawArg.substring(idx + 1).trim()}"
                } else {
                    rawArg
                }
            }
            else -> rawArg
        }
    }

    // ── Low-Level Lexical / Range Utilities ───────────────────────────────────

    private data class ExtractedInitializer(
        val name: String,
        val initializer: String,
        val deleteRange: SourceRange,
    )

    private fun extractImmutableInitializerAtLine(
        languageId: String,
        content: String,
        lineIndex: Int,
    ): ExtractedInitializer? {
        val lines = content.split("\n")
        val rawLine = lines.getOrNull(lineIndex) ?: return null
        val pattern = when (languageId) {
            "rust" -> Regex("""^\s*(?:pub\s+)?(?:let|const)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::[^=]+)?=\s*(.+?);\s*$""")
            "typescript" -> Regex("""^\s*(?:export\s+)?(?:const|let)\s+([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*(?::[^=]+)?=\s*(.+?);?\s*$""")
            "go" -> Regex("""^\s*(?:(?:var|const)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?:[A-Za-z0-9_.*\[\]]+\s*)?=\s*(.+)|([A-Za-z_][A-Za-z0-9_]*)\s*:=\s*(.+))\s*$""")
            "scala" -> Regex("""^\s*(?:private\s+)?val\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::[^=]+)?=\s*(.+?)\s*$""")
            "swift" -> Regex("""^\s*(?:private\s+)?let\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::[^=]+)?=\s*(.+?);?\s*$""")
            "groovy" -> Regex("""^\s*(?:final\s+|def\s+)+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.+?);?\s*$""")
            "csharp", "cpp", "objc" -> Regex("""^\s*(?:const\s+|final\s+|readonly\s+|auto\s+|var\s+|[A-Za-z_][A-Za-z0-9_:<>*&]*\s+)+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.+?);\s*$""")
            "clojure" -> Regex("""^\s*\(\s*def\s+([A-Za-z_*+!\-?<>=][A-Za-z0-9_*+!\-?<>=.]*)\s+(.+)\)\s*$""")
            else -> return null
        }
        if (languageId == "rust" && rawLine.contains("let mut ")) return null
        val m = pattern.find(rawLine) ?: return null
        val name = m.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return null
        val expr = m.groupValues.drop(1).dropWhile { it.isBlank() }.drop(1).firstOrNull { it.isNotBlank() }?.trim()
            ?: return null
        val delRange = expandToCleanLineDeletionRange(
            content,
            SourceRange(SourcePosition(lineIndex, 0), SourcePosition(lineIndex, rawLine.length)),
        )
        return ExtractedInitializer(name, expr, delRange)
    }

    private fun parenthesizeIfCompound(languageId: String, expr: String): String {
        val trimmed = expr.trim()
        if (languageId == "clojure") return trimmed
        val simple = Regex("""^[A-Za-z0-9_${'$'}."'`]+$""").matches(trimmed) ||
            (trimmed.startsWith("(") && findBalancedClosing(trimmed, 0, '(', ')') == trimmed.length - 1)
        return if (simple) trimmed else "($trimmed)"
    }

    private fun isMutatedAtLocation(content: String, range: SourceRange): Boolean {
        val line = content.split("\n").getOrNull(range.end.line) ?: return false
        val after = line.substring(range.end.character.coerceIn(0, line.length)).trimStart()
        if (after.startsWith("++") || after.startsWith("--")) return true
        if (after.startsWith("=") && !after.startsWith("==") && !after.startsWith("=>")) return true
        return listOf("+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=").any { after.startsWith(it) }
    }

    private fun refineIdentifierRange(content: String, range: SourceRange, symbolName: String): SourceRange {
        if (range.start.line == range.end.line && (range.end.character - range.start.character) == symbolName.length) {
            return range
        }
        val line = content.split("\n").getOrNull(range.start.line) ?: return range
        val idx = line.indexOf(symbolName, (range.start.character - 2).coerceAtLeast(0))
        return if (idx >= 0) {
            SourceRange(
                SourcePosition(range.start.line, idx),
                SourcePosition(range.start.line, idx + symbolName.length),
            )
        } else {
            range
        }
    }

    private fun findBodyIdentifierOccurrences(
        content: String,
        bodyRange: SourceRange,
        oldName: String,
        newName: String,
    ): List<TextEdit> {
        val lineStarts = computeLineStarts(content)
        val startOff = positionToOffset(lineStarts, content.length, bodyRange.start)
        val endOff = positionToOffset(lineStarts, content.length, bodyRange.end)
        if (endOff <= startOff) return emptyList()
        val bodySlice = content.substring(startOff, endOff)
        val regex = Regex("""\b${Regex.escape(oldName)}\b""")
        val out = ArrayList<TextEdit>()
        for (m in regex.findAll(bodySlice)) {
            val absStart = startOff + m.range.first
            val absEnd = startOff + m.range.last + 1
            out.add(
                TextEdit(
                    SourceRange(offsetToPosition(lineStarts, absStart), offsetToPosition(lineStarts, absEnd)),
                    newName,
                ),
            )
        }
        return out
    }

    private fun findBraceBodyRange(content: String, lineStarts: IntArray, searchFrom: Int): SourceRange? {
        var i = searchFrom
        while (i < content.length && i < searchFrom + 200) {
            if (content[i] == '{') {
                val close = findBalancedClosing(content, i, '{', '}') ?: return null
                return SourceRange(offsetToPosition(lineStarts, i), offsetToPosition(lineStarts, close + 1))
            }
            if (content[i] == ';') return null
            i++
        }
        return null
    }

    private fun flattenDocSymbols(
        roots: List<StdioLspClient.LspDocumentSymbol>,
    ): List<StdioLspClient.LspDocumentSymbol> {
        val out = ArrayList<StdioLspClient.LspDocumentSymbol>()
        fun visit(node: StdioLspClient.LspDocumentSymbol) {
            out.add(node)
            node.children.forEach(::visit)
        }
        roots.forEach(::visit)
        return out
    }

    private fun rangeContains(range: SourceRange, pos: SourcePosition): Boolean {
        if (pos.line < range.start.line || pos.line > range.end.line) return false
        if (pos.line == range.start.line && pos.character < range.start.character) return false
        if (pos.line == range.end.line && pos.character > range.end.character) return false
        return true
    }

    private fun rangeSpanScore(range: SourceRange): Long =
        (range.end.line - range.start.line).toLong() * 10_000L +
            (range.end.character - range.start.character).coerceAtLeast(0)

    internal fun expandToCleanLineDeletionRange(content: String, range: SourceRange): SourceRange {
        val lines = content.split("\n")
        val startLine = range.start.line.coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        val endLine = range.end.line.coerceIn(startLine, (lines.size - 1).coerceAtLeast(0))
        val prefix = lines[startLine].substring(0, range.start.character.coerceIn(0, lines[startLine].length))
        val suffix = lines[endLine].substring(range.end.character.coerceIn(0, lines[endLine].length))
        if (prefix.isBlank() && suffix.isBlank()) {
            return if (endLine + 1 < lines.size) {
                SourceRange(SourcePosition(startLine, 0), SourcePosition(endLine + 1, 0))
            } else if (startLine > 0) {
                SourceRange(
                    SourcePosition(startLine - 1, lines[startLine - 1].length),
                    SourcePosition(endLine, lines[endLine].length),
                )
            } else {
                SourceRange(SourcePosition(0, 0), SourcePosition(endLine, lines[endLine].length))
            }
        }
        return range
    }

    private fun findBalancedClosing(text: String, openIdx: Int, openCh: Char, closeCh: Char): Int? {
        if (openIdx < 0 || openIdx >= text.length || text[openIdx] != openCh) return null
        var depth = 0
        var inSingle = false
        var inDouble = false
        var i = openIdx
        while (i < text.length) {
            val ch = text[i]
            if (inSingle) {
                if (ch == '\\') i += 1 else if (ch == '\'') inSingle = false
            } else if (inDouble) {
                if (ch == '\\') i += 1 else if (ch == '"') inDouble = false
            } else {
                when (ch) {
                    '\'' -> inSingle = true
                    '"' -> inDouble = true
                    openCh -> depth += 1
                    closeCh -> {
                        depth -= 1
                        if (depth == 0) return i
                    }
                }
            }
            i += 1
        }
        return null
    }

    private fun findFirstTopLevelComma(raw: String): Int = findTopLevelChar(raw, ',')

    private fun findTopLevelChar(raw: String, target: Char): Int {
        var depth = 0
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (inSingle) {
                if (ch == '\\') i += 1 else if (ch == '\'') inSingle = false
            } else if (inDouble) {
                if (ch == '\\') i += 1 else if (ch == '"') inDouble = false
            } else {
                when (ch) {
                    '\'' -> inSingle = true
                    '"' -> inDouble = true
                    '(', '[', '{', '<' -> depth += 1
                    ')', ']', '}', '>' -> if (depth > 0) depth -= 1
                    target -> if (depth == 0) return i
                }
            }
            i += 1
        }
        return -1
    }

    private fun splitTopLevelCommas(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val out = ArrayList<String>()
        var depth = 0
        var inSingle = false
        var inDouble = false
        var segStart = 0
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (inSingle) {
                if (ch == '\\') i += 1 else if (ch == '\'') inSingle = false
            } else if (inDouble) {
                if (ch == '\\') i += 1 else if (ch == '"') inDouble = false
            } else {
                when (ch) {
                    '\'' -> inSingle = true
                    '"' -> inDouble = true
                    '(', '[', '{', '<' -> depth += 1
                    ')', ']', '}', '>' -> if (depth > 0) depth -= 1
                    ',' -> if (depth == 0) {
                        out.add(raw.substring(segStart, i))
                        segStart = i + 1
                    }
                }
            }
            i += 1
        }
        out.add(raw.substring(segStart))
        return out
    }

    private fun splitClojureForms(raw: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < raw.length) {
            while (i < raw.length && (raw[i].isWhitespace() || raw[i] == ',')) i++
            if (i >= raw.length) break
            val start = i
            when (raw[i]) {
                '(' -> i = (findBalancedClosing(raw, i, '(', ')') ?: (raw.length - 1)) + 1
                '[' -> i = (findBalancedClosing(raw, i, '[', ']') ?: (raw.length - 1)) + 1
                '{' -> i = (findBalancedClosing(raw, i, '{', '}') ?: (raw.length - 1)) + 1
                '"' -> {
                    i += 1
                    while (i < raw.length && raw[i] != '"') {
                        if (raw[i] == '\\') i += 1
                        i += 1
                    }
                    if (i < raw.length) i += 1
                }
                else -> while (i < raw.length && !raw[i].isWhitespace() && raw[i] != ',') i++
            }
            out.add(raw.substring(start, i))
        }
        return out
    }

    private fun computeLineStarts(content: String): IntArray {
        val starts = ArrayList<Int>()
        starts.add(0)
        for (i in content.indices) {
            if (content[i] == '\n') starts.add(i + 1)
        }
        return starts.toIntArray()
    }

    private fun offsetToPosition(lineStarts: IntArray, offset: Int): SourcePosition {
        val clamped = offset.coerceAtLeast(0)
        var lo = 0
        var hi = lineStarts.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lineStarts[mid] <= clamped) lo = mid + 1 else hi = mid - 1
        }
        val line = hi.coerceAtLeast(0)
        return SourcePosition(line, clamped - lineStarts[line])
    }

    private fun positionToOffset(lineStarts: IntArray, totalLen: Int, pos: SourcePosition): Int {
        if (lineStarts.isEmpty()) return 0
        val l = pos.line.coerceIn(0, lineStarts.size - 1)
        return (lineStarts[l] + pos.character.coerceAtLeast(0)).coerceIn(0, totalLen)
    }

    private fun offsetSpanToRange(content: String, startOffset: Int, endOffset: Int): SourceRange {
        val lineStarts = computeLineStarts(content)
        return SourceRange(
            offsetToPosition(lineStarts, startOffset),
            offsetToPosition(lineStarts, endOffset),
        )
    }

    private fun deduplicateAndSortEdits(edits: List<TextEdit>): List<TextEdit> {
        val sorted = edits.sortedWith(
            compareBy<TextEdit> { it.range.start.line }
                .thenBy { it.range.start.character }
                .thenBy { it.range.end.line }
                .thenBy { it.range.end.character },
        )
        val out = ArrayList<TextEdit>(sorted.size)
        for (edit in sorted) {
            val prev = out.lastOrNull()
            if (prev == null ||
                comparePos(edit.range.start, prev.range.end) >= 0
            ) {
                out.add(edit)
            }
        }
        return out
    }

    private fun comparePos(a: SourcePosition, b: SourcePosition): Int =
        if (a.line != b.line) a.line.compareTo(b.line) else a.character.compareTo(b.character)

    private fun runPythonJson(toolchain: PythonToolchain, script: String, stdinPayload: String): JsonObject? {
        val proc = runCatching {
            ProcessBuilder(listOf(toolchain.executable.toString(), "-c", script)).start()
        }.getOrNull() ?: return null
        runCatching {
            proc.outputStream.use { it.write(stdinPayload.toByteArray(StandardCharsets.UTF_8)) }
        }
        if (!proc.waitFor(10_000L, TimeUnit.MILLISECONDS) || proc.exitValue() != 0) {
            proc.destroyForcibly()
            return null
        }
        val raw = proc.inputStream.readNBytes(2 * 1024 * 1024).toString(StandardCharsets.UTF_8).trim()
        return runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
    }

    private fun refuse(message: String, refusalCode: String): Nothing =
        throw JsonRpcException(
            JsonRpcErrorCodes.PLAN_REFUSED,
            message,
            buildJsonObject { put("refusalCode", refusalCode) },
        )
}
