package org.refactorkit.cli

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.LanguageCapabilityProtocol
import org.refactorkit.core.ManagedRollbackExecutor
import org.refactorkit.core.ManagedRollbackOutcome
import org.refactorkit.core.OwnedSourceCaptureException
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchFaultInjector
import org.refactorkit.core.PatchPreviewRenderer
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactorKitVersion
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.RollbackLookupVisibility
import org.refactorkit.core.RollbackMode
import org.refactorkit.core.RollbackPreflightDecision
import org.refactorkit.core.RollbackPreflightGuard
import org.refactorkit.core.SnapshotDefinitionResult
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TransactionLog
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaChangeSignaturePlanner
import org.refactorkit.java.JavaExtractMethodPreview
import org.refactorkit.java.JavaFormatterProfile
import org.refactorkit.java.JavaFormatterProfileProtocol
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaDiagnosticsPlatformSelection
import org.refactorkit.java.JavaCreateMavenModulePlanner
import org.refactorkit.java.JavaMoveAcrossMavenModulesPlanner
import org.refactorkit.java.JavaMoveClassLexicalFallbackReviewJsonProjection
import org.refactorkit.java.JavaMoveClassOperationDispatcher
import org.refactorkit.java.JavaMoveClassOperationOutcome
import org.refactorkit.java.JavaMoveClassPromotionAttemptMetadata
import org.refactorkit.java.JavaRenameMavenModulePlanner
import org.refactorkit.java.MavenDependencyIdentity
import org.refactorkit.java.MavenDependencyRewrite
import org.refactorkit.java.JavaOrderedCleanupProtocol
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.java.recipe.RecipeEngine
import org.refactorkit.java.recipe.RecipeLoader
import org.refactorkit.java.recipe.RecipeResult
import org.refactorkit.jvm.ManagedApplyDiagnosticsGateSelector
import org.refactorkit.jvm.JvmLanguageAdapters
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.testkit.GoldenTestLoader
import org.refactorkit.testkit.GoldenTestRunner
import org.refactorkit.testkit.CGoldenToolchainPaths
import org.refactorkit.treesitter.GenericLocalRenamePlanner
import org.refactorkit.treesitter.GenericProjectScanner
import org.refactorkit.treesitter.GenericStructuralSearch
import org.refactorkit.treesitter.TreeSitterAdapter
import org.refactorkit.typescript.TypeScriptAdapterDescriptors
import org.refactorkit.webimporter.ExternalJavaClassImporter
import org.refactorkit.webimporter.ImportRequest
import org.refactorkit.webimporter.LicensePolicy
import org.refactorkit.webimporter.SourceKind
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.readText

fun main(args: Array<String>) {
    val code = CliProcessOutputBudget.execute { _, _ ->
        RefactorKitCli().run(args.toList())
    }
    if (code != 0) kotlin.system.exitProcess(code)
}

/** Bounds and atomically publishes the actual CLI process response. */
private object CliProcessOutputBudget {
    private const val OVERFLOW_EXIT_CODE = 1

    fun execute(command: (PrintStream, PrintStream) -> Int): Int {
        val originalOut = System.out
        val originalErr = System.err
        val capture = Capture(org.refactorkit.core.ProtocolLimits.MAX_CLI_OUTPUT_BYTES)
        val capturedOut = PrintStream(capture.stdout, true, StandardCharsets.UTF_8.name())
        val capturedErr = PrintStream(capture.stderr, true, StandardCharsets.UTF_8.name())
        val commandCode = try {
            System.setOut(capturedOut)
            System.setErr(capturedErr)
            command(capturedOut, capturedErr)
        } catch (failure: Throwable) {
            capturedErr.println("cli.executionFailed: ${failure.javaClass.simpleName}")
            1
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
            capturedOut.flush()
            capturedErr.flush()
            capturedOut.close()
            capturedErr.close()
        }

        if (capture.exceeded) {
            originalErr.println(
                "cli.outputLimitExceeded: combined stdout/stderr exceeded " +
                    "${org.refactorkit.core.ProtocolLimits.MAX_CLI_OUTPUT_BYTES} UTF-8 bytes; output discarded",
            )
            originalErr.flush()
            return OVERFLOW_EXIT_CODE
        }

        originalOut.write(capture.stdoutBytes())
        originalOut.flush()
        originalErr.write(capture.stderrBytes())
        originalErr.flush()
        return commandCode
    }

    private class Capture(private val maxBytes: Int) {
        private val lock = Any()
        private val outBytes = ByteArrayOutputStream()
        private val errBytes = ByteArrayOutputStream()
        private var acceptedBytes = 0
        @Volatile var exceeded: Boolean = false
            private set

        val stdout: OutputStream = bounded(outBytes)
        val stderr: OutputStream = bounded(errBytes)

        fun stdoutBytes(): ByteArray = outBytes.toByteArray()
        fun stderrBytes(): ByteArray = errBytes.toByteArray()

        private fun bounded(destination: ByteArrayOutputStream): OutputStream = object : OutputStream() {
            override fun write(value: Int) {
                synchronized(lock) {
                    if (exceeded) return
                    if (acceptedBytes >= maxBytes) {
                        exceeded = true
                        return
                    }
                    destination.write(value)
                    acceptedBytes++
                }
            }

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
                if (length == 0) return
                synchronized(lock) {
                    if (exceeded) return
                    if (length > maxBytes - acceptedBytes) {
                        exceeded = true
                        return
                    }
                    destination.write(bytes, offset, length)
                    acceptedBytes += length
                }
            }
        }
    }
}

/** Reflection-only refusal probe; production construction always selects the no-fault path. */
private fun refactorKitCliWithPatchFaultInjector(patchFaultInjector: PatchFaultInjector): RefactorKitCli =
    RefactorKitCli(moveClassGuidanceOutput = CliPatchFaultConstruction(patchFaultInjector))

class RefactorKitCli(
    private val scanner: JavaProjectScanner = JavaProjectScanner(),
    private val javaAdapter: JavaLanguageAdapter = JavaLanguageAdapter(),
    private val semanticSessionFactory: () -> DaemonSession = ::DaemonSession,
    moveClassGuidanceOutput: JavaMoveClassGuidanceOutputPort = JavaMoveClassGuidanceJsonRenderer(),
) {
    private val kotlinAdapter = KotlinLanguageAdapter()
    private val languageAdapters = JvmLanguageAdapters.registry(javaAdapter, kotlinAdapter)
    private val patchFaultInjector: PatchFaultInjector =
        (moveClassGuidanceOutput as? CliPatchFaultConstruction)?.value() ?: PatchFaultInjector.NONE
    private val moveClassGuidanceOutput: JavaMoveClassGuidanceOutputPort =
        if (moveClassGuidanceOutput is CliPatchFaultConstruction) {
            JavaMoveClassGuidanceJsonRenderer()
        } else {
            moveClassGuidanceOutput
        }

    private fun cliOut(): PrintStream = System.out
    private fun cliErr(): PrintStream = System.err

    private val semanticJson = Json { prettyPrint = true }
    private val booleanOptions = setOf(
        "apply", "preview", "force", "approve", "acknowledge-warning", "stdin", "whole-word", "case-insensitive", "resolve-dependencies", "verbose",
        "all-identical-occurrences",
        "allow-workspace-local-toolchain", "allow-external-consumers", "allow-dynamic-references", "json",
        "include-hierarchy", "accept-external-consumer-risk", "include-declaration",
    )

    fun run(args: List<String>): Int {
        if (args.isEmpty() || args.first() in listOf("--help", "-h", "help")) {
            printHelp(); return 0
        }
        if (args.first() in listOf("--version", "-v", "version")) {
            printVersion(); return 0
        }
        return when (args.first()) {
            "capabilities"    -> cmdCapabilities()
            "commands"        -> cmdCommands(args.drop(1))
            "scan"            -> cmdScan(args.drop(1))
            "dependency-cycles" -> cmdDependencyCycles(args.drop(1))
            "index"           -> cmdIndex(args.drop(1))
            "intelligence"    -> cmdIntelligence(args.drop(1))
            "symbols"         -> cmdSymbols(args.drop(1))
            "diagnostics"     -> cmdDiagnostics(args.drop(1))
            "references"      -> cmdReferences(args.drop(1))
            "definition"      -> cmdDefinition(args.drop(1))
            "rename"          -> cmdRename(args.drop(1))
            "rename-member"   -> cmdRenameMember(args.drop(1))
            "extract-method"  -> cmdExtractMethod(args.drop(1))
            "change-signature"-> cmdChangeSignature(args.drop(1))
            "move-class"      -> cmdMoveClass(args.drop(1))
            "organize-imports"-> cmdOrganizeImports(args.drop(1))
            "format-file"     -> cmdFormatFile(args.drop(1))
            "cleanup-file"    -> cmdCleanupFile(args.drop(1))
            "safe-delete"     -> cmdSafeDelete(args.drop(1))
            "patch"           -> cmdPatch(args.drop(1))
            "java"            -> cmdJava(args.drop(1))
            "typescript"      -> cmdTypeScript(args.drop(1))
            "kotlin"          -> cmdKotlin(args.drop(1))
            "c"               -> cmdC(args.drop(1))
            "recipe"          -> cmdRecipe(args.drop(1))
            "outline"         -> cmdOutline(args.drop(1))
            "search"          -> cmdSearch(args.drop(1))
            "local-rename"    -> cmdLocalRename(args.drop(1))
            "test-golden"     -> cmdTestGolden(args.drop(1))
            else -> { cliErr().println("Unknown command: ${args.first()}"); printHelp(); 2 }
        }
    }

    // ── scan ─────────────────────────────────────────────────────────────────

    private fun cmdScan(args: List<String>): Int {
        val parsed = parseOptions(args)
        val root = parsed.positionals.firstOrNull() ?: "."
        val path = Paths.get(root)
        if (!path.exists()) { cliErr().println("Path does not exist: $path"); return 1 }
        val snap = scanner(parsed.flags).scan(path)
        cliOut().println("Project : ${snap.workspace.root}")
        cliOut().println("Files   : ${snap.files.size}")
        cliOut().println("Modules : ${snap.modules.size}")
        cliOut().println("Snapshot: ${snap.hash}")
        return 0
    }

    private fun cmdDependencyCycles(args: List<String>): Int {
        val parsed = parseOptions(args)
        val provider = parsed.options["provider"]
        if (provider == null || parsed.flags.isNotEmpty() || parsed.positionals.size > 1 ||
            parsed.options.keys.any { it != "provider" && it != "expected-snapshot-hash" }
        ) {
            cliErr().println("Usage: refactorkit dependency-cycles [<path>] --provider <id> [--expected-snapshot-hash <hash>]")
            return 2
        }
        val root = parsed.positionals.firstOrNull() ?: "."
        return try {
            semanticSessionFactory().use { session ->
                val opened = session.dispatch("project.open", buildJsonObject {
                    put("root", root)
                    put("resolveDependencies", false)
                }).jsonObject
                val result = session.dispatch("project.dependencyCycles", buildJsonObject {
                    put("providerId", provider)
                    put("expectedSnapshotHash", parsed.options["expected-snapshot-hash"]
                        ?: opened.getValue("snapshotHash").jsonPrimitive.content)
                }).jsonObject
                cliOut().println(semanticJson.encodeToString(result))
                if (result.getValue("status").jsonPrimitive.content == "ready") 0 else 1
            }
        } catch (failure: JsonRpcException) {
            cliErr().println(failure.message)
            if (failure.code == JsonRpcErrorCodes.INVALID_PARAMS) 2 else 1
        }
    }

    // ── centralized workspace index and intelligence query ───────────────────

    private fun cmdIndex(args: List<String>): Int {
        val parsed = parseOptions(args)
        val root = parsed.positionals.firstOrNull() ?: "."
        val path = Paths.get(root)
        if (!path.exists()) { cliErr().println("Path does not exist: $path"); return 1 }
        semanticSessionFactory().use { session ->
            session.dispatch("project.open", buildJsonObject { put("root", root) })
            val status = session.dispatch("index.status", null)
            if ("json" in parsed.flags) {
                cliOut().println(semanticJson.encodeToString(status))
            } else {
                val value = status.jsonObject
                cliOut().println("Workspace index")
                cliOut().println("Snapshot : ${value.getValue("snapshotHash").jsonPrimitive.content}")
                cliOut().println("Generation: ${value.getValue("generation").jsonPrimitive.content}")
                cliOut().println("Sources  : ${value.getValue("sourceCount").jsonPrimitive.content}")
                cliOut().println("Symbols  : ${value.getValue("symbolCount").jsonPrimitive.content}")
                cliOut().println("Languages: ${value.getValue("languages")}")
            }
        }
        return 0
    }

    private fun cmdIntelligence(args: List<String>): Int {
        val operation = args.firstOrNull()
            ?: run { cliErr().println("intelligence requires search"); return 2 }
        if (operation != "search") {
            cliErr().println("Unsupported intelligence operation: $operation")
            return 2
        }
        val parsed = parseOptions(args.drop(1))
        val root = parsed.positionals.firstOrNull() ?: "."
        val path = Paths.get(root)
        if (!path.exists()) { cliErr().println("Path does not exist: $path"); return 1 }
        val kind = when (parsed.options["kind"] ?: "workspace-symbols") {
            "workspace-symbols", "workspaceSymbols" -> "workspaceSymbols"
            "document-symbols", "documentSymbols" -> "documentSymbols"
            "completion" -> "completion"
            "hover" -> "hover"
            "signature-help", "signatureHelp" -> "signatureHelp"
            else -> run { cliErr().println("Unknown intelligence query kind"); return 2 }
        }
        semanticSessionFactory().use { session ->
            val opened = session.dispatch("project.open", buildJsonObject { put("root", root) }).jsonObject
            val response = session.dispatch("intelligence.query", buildJsonObject {
                put("requestId", parsed.options["request-id"] ?: "cli-${UUID.randomUUID()}")
                put("expectedSnapshotHash", opened.getValue("snapshotHash").jsonPrimitive.content)
                put("expectedIndexGeneration", opened.getValue("indexGeneration").jsonPrimitive.content.toLong())
                put("kind", kind)
                put("query", parsed.options["query"].orEmpty())
                parsed.options["language"]?.let { put("languageId", it) }
                parsed.options["file"]?.let { put("path", it) }
                parsed.options["limit"]?.toIntOrNull()?.let { put("limit", it) }
            })
            if ("json" in parsed.flags) {
                cliOut().println(semanticJson.encodeToString(response))
                return if (response.jsonObject["status"]?.jsonPrimitive?.content == "ready") 0 else 1
            }
            val value = response.jsonObject
            if (value["status"]?.jsonPrimitive?.content != "ready") {
                val error = value["error"]?.jsonObject
                cliErr().println("${error?.get("code")?.jsonPrimitive?.content}: ${error?.get("message")?.jsonPrimitive?.content}")
                return 1
            }
            val items = value.getValue("items") as kotlinx.serialization.json.JsonArray
            if (items.isEmpty()) cliOut().println("No symbols found.") else items.forEach { item ->
                val symbol = item.jsonObject
                val location = symbol.getValue("location").jsonObject
                val start = location.getValue("range").jsonObject.getValue("start").jsonObject
                cliOut().println(
                    "${symbol.getValue("symbolKind").jsonPrimitive.content}\t" +
                        "${symbol.getValue("name").jsonPrimitive.content}\t" +
                        "${location.getValue("path").jsonPrimitive.content}:" +
                        "${start.getValue("line").jsonPrimitive.content.toInt() + 1}:" +
                        "${start.getValue("character").jsonPrimitive.content.toInt() + 1}",
                )
            }
        }
        return 0
    }

    // ── symbols ───────────────────────────────────────────────────────────────

    private fun cmdSymbols(args: List<String>): Int {
        val snap = scanFrom(positional(args, 0) ?: ".") ?: return 1
        val index = checkNotNull(languageAdapters.snapshotIndex("java", snap))
        if (index.symbols.isEmpty()) { cliOut().println("No symbols found."); return 0 }
        index.symbols.forEach { sym ->
            cliOut().println("${sym.kind}\t${sym.id.value}\t${sym.location.path}:${sym.location.range.start.line + 1}")
        }
        return 0
    }

    // ── diagnostics ───────────────────────────────────────────────────────────

    private fun cmdDiagnostics(args: List<String>): Int {
        val parsed = parseOptions(args)
        val snap = scanFrom(parsed.positionals.firstOrNull() ?: ".", parsed.flags) ?: return 1
        val platformSelection = JavaDiagnosticsPlatformSelection.withConfiguredReleaseFallback(
            parsed.options["jdk-home"]?.let(Paths::get),
        )
        val allDiagnostics = javaAdapter.authoritativeDiagnosticsWithPlatformSelection(
            snap,
            platformSelection,
            verbose = "verbose" in parsed.flags,
        )
        val diags = try {
            parsed.options["module"]?.let { javaAdapter.filterDiagnosticsForModule(snap, allDiagnostics, it) }
                ?: allDiagnostics
        } catch (failure: IllegalArgumentException) {
            cliErr().println(failure.message)
            return 2
        }
        if (diags.isEmpty()) { cliOut().println("No diagnostics."); return 0 }
        diags.forEach { cliOut().println("${it.severity}${it.code?.let { code -> " [$code]" }.orEmpty()}: ${it.message}") }
        return if (diags.any { it.severity.name == "ERROR" }) 1 else 0
    }

    // ── references ────────────────────────────────────────────────────────────

    private fun cmdReferences(args: List<String>): Int {
        val parsed = parseOptions(args)
        val symbol = parsed.options["symbol"] ?: run { cliErr().println("--symbol required"); return 2 }
        val snap = scanFrom(parsed.positionals.firstOrNull() ?: ".") ?: return 1
        val queries = checkNotNull(languageAdapters.scopedSymbolQueries("java", "references"))
        val refs = queries.findReferences(snap, org.refactorkit.core.SymbolId(symbol))
        if (refs.isEmpty()) { cliOut().println("No references found for $symbol."); return 0 }
        refs.forEach { ref -> cliOut().println("${ref.location.path}:${ref.location.range.start.line + 1}") }
        return 0
    }

    // ── definition ────────────────────────────────────────────────────────────

    private fun cmdDefinition(args: List<String>): Int {
        val parsed = parseOptions(args)
        val symbol = parsed.options["symbol"] ?: run { cliErr().println("--symbol required"); return 2 }
        val snap = scanFrom(parsed.positionals.firstOrNull() ?: ".") ?: return 1
        val provider = checkNotNull(languageAdapters.definitionLookup("java"))
        return when (val lookup = provider.lookupDefinition(snap, org.refactorkit.core.SymbolId(symbol))) {
            is SnapshotDefinitionResult.Found -> {
                val location = lookup.symbol.location
                cliOut().println("${location.path}:${location.range.start.line + 1}")
                0
            }
            SnapshotDefinitionResult.NotFound -> {
                cliOut().println("Symbol not found: $symbol")
                1
            }
            is SnapshotDefinitionResult.AnalysisUnavailable -> {
                val diagnostic = lookup.firstDiagnostic
                val location = checkNotNull(diagnostic.location)
                cliErr().println(
                    "${diagnostic.code}: signed definition unavailable " +
                        "(${lookup.diagnosticCount} semantic warning(s)); " +
                        "${location.path}:${location.range.start.line + 1}: ${diagnostic.message}",
                )
                2
            }
        }
    }

    // ── rename ────────────────────────────────────────────────────────────────

    private fun cmdRename(args: List<String>): Int {
        val parsed = parseOptions(args)
        val symbol = parsed.options["symbol"] ?: run { cliErr().println("rename requires --symbol"); return 2 }
        val newName = parsed.options["to"] ?: run { cliErr().println("rename requires --to"); return 2 }
        val root = parsed.positionals.firstOrNull() ?: "."
        val snap = scanFrom(root) ?: return 1
        val plan = previewClassRename(snap, symbol, newName)
        val renderer = PatchPreviewRenderer(snap.workspace.root)
        cliOut().println(renderer.render(plan))
        if (plan.status == PatchStatus.REFUSED) return 1
        if ("apply" in parsed.flags) return applyPlanAndLog(plan, snap, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    private fun previewClassRename(snapshot: ProjectSnapshot, symbol: String, newName: String) =
        JvmLanguageAdapters.applyJavaRenamePreservingLexicalFallback(
            languageAdapters,
            RefactoringRequest(
                operation = "renameClass",
                symbolId = SymbolId(symbol),
                arguments = mapOf("languageId" to "java", "newName" to newName),
                snapshot = snapshot,
            ),
        )

    private fun previewMemberRename(snapshot: ProjectSnapshot, symbol: String, newName: String) =
        JvmLanguageAdapters.applyJavaRenamePreservingLexicalFallback(
            languageAdapters,
            RefactoringRequest(
                operation = "renameMember",
                symbolId = SymbolId(symbol),
                arguments = mapOf("languageId" to "java", "newName" to newName),
                snapshot = snapshot,
            ),
        )

    private fun previewSafeDelete(snapshot: ProjectSnapshot, symbol: String, force: Boolean) =
        languageAdapters.applyRefactoring(
            RefactoringRequest(
                operation = "safeDelete",
                symbolId = SymbolId(symbol),
                arguments = mapOf("languageId" to "java", "force" to force.toString()),
                snapshot = snapshot,
            ),
        )

    private fun previewFormatFile(snapshot: ProjectSnapshot, file: Path) =
        languageAdapters.applyRefactoring(
            RefactoringRequest(
                operation = "formatFile",
                arguments = mapOf("languageId" to "java", "file" to file.toString()),
                snapshot = snapshot,
            ),
        )

    private fun previewOrganizeImports(snapshot: ProjectSnapshot, files: List<Path>) =
        languageAdapters.applyRefactoring(
            languageId = "java",
            request = RefactoringRequest(
                operation = "organizeImports",
                arguments = mapOf("files" to buildJsonArray {
                    files.forEach { add(JsonPrimitive(it.toString())) }
                }.toString()),
                snapshot = snapshot,
            ),
        )

    // ── rename-member ─────────────────────────────────────────────────────────

    private fun cmdRenameMember(args: List<String>): Int {
        val parsed = parseOptions(args)
        val symbol = parsed.options["symbol"] ?: run { cliErr().println("rename-member requires --symbol <FQN#member>"); return 2 }
        val newName = parsed.options["to"] ?: run { cliErr().println("rename-member requires --to <newName>"); return 2 }
        val root = parsed.positionals.firstOrNull() ?: "."
        val snap = scanFrom(root) ?: return 1
        val plan = previewMemberRename(snap, symbol, newName)
        cliOut().println(PatchPreviewRenderer(snap.workspace.root).render(plan))
        if (plan.status == PatchStatus.REFUSED) return 1
        if ("apply" in parsed.flags) return applyPlanAndLog(plan, snap, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    // ── extract-method ───────────────────────────────────────────────────────

    private fun cmdExtractMethod(args: List<String>): Int {
        val parsed = parseOptions(args)
        val file = parsed.options["file"] ?: parsed.positionals.firstOrNull()
            ?: run { cliErr().println("extract-method requires --file <path>"); return 2 }
        val startLine = parsed.options["start-line"]?.toIntOrNull()
            ?: run { cliErr().println("extract-method requires --start-line <1-based line>"); return 2 }
        val endLine = parsed.options["end-line"]?.toIntOrNull()
            ?: run { cliErr().println("extract-method requires --end-line <1-based line>"); return 2 }
        val methodName = parsed.options["method-name"]
            ?: parsed.options["name"]
            ?: run { cliErr().println("extract-method requires --method-name <name>"); return 2 }
        val root = parsed.options["root"] ?: "."
        val snap = scanFrom(root) ?: return 1
        val rootPath = snap.workspace.root
        val filePath = Paths.get(file)
        val relativeFile = if (filePath.isAbsolute) {
            try { rootPath.relativize(filePath.toAbsolutePath().normalize()) } catch (_: Exception) { filePath }
        } else filePath
        val plan = JavaExtractMethodPreview.preview(languageAdapters, snap, relativeFile, startLine, endLine, methodName)
        cliOut().println(PatchPreviewRenderer(rootPath).render(plan))
        if (plan.status == PatchStatus.REFUSED) return 1
        if ("apply" in parsed.flags) return applyPlanAndLog(plan, snap, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    // ── change-signature ─────────────────────────────────────────────────────

    private fun cmdChangeSignature(args: List<String>): Int {
        val parsed = parseOptions(args)
        val operation = parsed.options["operation"] ?: "rename-parameter"
        val symbol = parsed.options["symbol"]
            ?: run { cliErr().println("change-signature requires --symbol <FQN#method>"); return 2 }
        val root = parsed.positionals.firstOrNull() ?: parsed.options["root"] ?: "."
        val snap = scanFrom(root) ?: return 1
        val registryOperation: String
        val arguments = linkedMapOf("languageId" to "java")
        when (operation) {
            "rename-parameter", "renameParameter", "changeSignature.renameParameter" -> {
                val oldName = parsed.options["old-name"]
                    ?: parsed.options["old-param"]
                    ?: run { cliErr().println("change-signature rename-parameter requires --old-name <param>"); return 2 }
                val newName = parsed.options["new-name"]
                    ?: parsed.options["new-param"]
                    ?: parsed.options["to"]
                    ?: run { cliErr().println("change-signature rename-parameter requires --new-name <param>"); return 2 }
                registryOperation = "changeSignature.renameParameter"
                arguments["oldName"] = oldName
                arguments["newName"] = newName
                arguments["acceptExternalConsumerRisk"] = ("accept-external-consumer-risk" in parsed.flags).toString()
            }
            "change-parameter-type", "changeParameterType", "changeSignature.changeParameterType" -> {
                val name = parsed.options["name"]
                    ?: parsed.options["parameter-name"]
                    ?: run { cliErr().println("change-signature change-parameter-type requires --name <param>"); return 2 }
                val type = parsed.options["type"]
                    ?: parsed.options["new-type"]
                    ?: run { cliErr().println("change-signature change-parameter-type requires --type <javaType>"); return 2 }
                registryOperation = "changeSignature.changeParameterType"
                arguments["name"] = name
                arguments["type"] = type
                arguments["includeHierarchy"] = ("include-hierarchy" in parsed.flags).toString()
                arguments["acceptExternalConsumerRisk"] = ("accept-external-consumer-risk" in parsed.flags).toString()
            }
            "add-parameter", "addParameter", "changeSignature.addParameter" -> {
                val type = parsed.options["type"]
                    ?: parsed.options["parameter-type"]
                    ?: run { cliErr().println("change-signature add-parameter requires --type <javaType>"); return 2 }
                val name = parsed.options["name"]
                    ?: parsed.options["param-name"]
                    ?: parsed.options["parameter-name"]
                    ?: run { cliErr().println("change-signature add-parameter requires --name <param>"); return 2 }
                val defaultExpression = parsed.options["default"]
                    ?: parsed.options["default-expression"]
                    ?: run { cliErr().println("change-signature add-parameter requires --default <expression>"); return 2 }
                registryOperation = "changeSignature.addParameter"
                arguments["type"] = type
                arguments["name"] = name
                arguments["default"] = defaultExpression
                arguments["includeHierarchy"] = ("include-hierarchy" in parsed.flags).toString()
                arguments["acceptExternalConsumerRisk"] = ("accept-external-consumer-risk" in parsed.flags).toString()
                arguments["migrateFunctionalReferences"] = ("migrate-functional-references" in parsed.flags).toString()
            }
            "reorder-parameters", "reorderParameters", "changeSignature.reorderParameters" -> {
                val order = parsed.options["order"]
                    ?: parsed.options["new-order"]
                    ?: run { cliErr().println("change-signature reorder-parameters requires --order <param1,param2,...>"); return 2 }
                registryOperation = "changeSignature.reorderParameters"
                arguments["order"] = order
                arguments["includeHierarchy"] = ("include-hierarchy" in parsed.flags).toString()
                arguments["acceptExternalConsumerRisk"] = ("accept-external-consumer-risk" in parsed.flags).toString()
            }
            "remove-parameter", "removeParameter", "changeSignature.removeParameter" -> {
                val name = parsed.options["name"]
                    ?: parsed.options["param-name"]
                    ?: parsed.options["parameter-name"]
                    ?: run { cliErr().println("change-signature remove-parameter requires --name <param>"); return 2 }
                registryOperation = "changeSignature.removeParameter"
                arguments["name"] = name
                arguments["includeHierarchy"] = ("include-hierarchy" in parsed.flags).toString()
                arguments["acceptExternalConsumerRisk"] = ("accept-external-consumer-risk" in parsed.flags).toString()
            }
            else -> {
                cliErr().println("change-signature supports --operation rename-parameter, change-parameter-type, add-parameter, reorder-parameters, or remove-parameter")
                return 2
            }
        }
        val plan = languageAdapters.applyRefactoring(
            RefactoringRequest(
                operation = registryOperation,
                symbolId = SymbolId(symbol),
                arguments = arguments,
                snapshot = snap,
            ),
        )
        cliOut().println(PatchPreviewRenderer(snap.workspace.root).render(plan))
        if (plan.status == PatchStatus.REFUSED) return 1
        if ("apply" in parsed.flags) return applyPlanAndLog(plan, snap, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    // ── move-class ────────────────────────────────────────────────────────────

    private fun cmdMoveClass(args: List<String>): Int {
        val parsed = parseOptions(args)
        val symbol = parsed.options["symbol"] ?: run { cliErr().println("move-class requires --symbol"); return 2 }
        val toPkg = parsed.options["to-package"] ?: run { cliErr().println("move-class requires --to-package"); return 2 }
        val root = parsed.positionals.firstOrNull() ?: "."
        val snap = scanFrom(root) ?: return 1
        val promotionAttempt = try {
            moveClassPromotionAttempt(parsed)
        } catch (failure: IllegalArgumentException) {
            cliErr().println(failure.message)
            return 2
        }
        return when (val outcome = JavaMoveClassOperationDispatcher(javaAdapter).preview(
            snap,
            symbol,
            toPkg,
            promotionAttempt,
        )) {
            is JavaMoveClassOperationOutcome.Guidance -> {
                cliOut().println(moveClassGuidanceOutput.render(outcome.guidance))
                if ("apply" in parsed.flags) {
                    cliErr().println(
                        "Apply refused [guidance.nonManaged]: REVIEW_ONLY_GUIDANCE has no managed-write path.",
                    )
                    1
                } else {
                    0
                }
            }
            is JavaMoveClassOperationOutcome.LexicalReview -> {
                cliOut().println(JavaMoveClassLexicalFallbackReviewJsonProjection.render(outcome.envelope))
                if ("apply" in parsed.flags) {
                    cliErr().println(
                        "Apply refused [evidence.insufficient]: lexical fallback review is non-managed.",
                    )
                    1
                } else {
                    0
                }
            }
            is JavaMoveClassOperationOutcome.Plan -> {
                val plan = outcome.preview.plan
                cliOut().println(PatchPreviewRenderer(snap.workspace.root).render(plan))
                if (plan.status == PatchStatus.REFUSED) return 1
                if ("apply" in parsed.flags) return applyPlanAndLog(plan, snap, root)
                cliOut().println("Use --apply to apply this change.")
                0
            }
        }
    }

    // ── organize-imports ──────────────────────────────────────────────────────

    private fun cmdOrganizeImports(args: List<String>): Int {
        val parsed = parseOptions(args)
        val filePaths = parsed.positionals.map(Paths::get)
        if (filePaths.isEmpty()) { cliErr().println("organize-imports requires one or more file paths"); return 2 }
        val root = parsed.options["root"] ?: "."
        val snap = scanFrom(root) ?: return 1
        val plan = previewOrganizeImports(snap, filePaths)
        cliOut().println(PatchPreviewRenderer(snap.workspace.root).render(plan))
        if (plan.status == PatchStatus.REFUSED) return 1
        if ("apply" in parsed.flags) return applyPlanAndLog(plan, snap, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    // ── format-file ───────────────────────────────────────────────────────────

    private fun cmdFormatFile(args: List<String>): Int {
        val parsed = parseOptions(args)
        val requested = parsed.positionals.firstOrNull()
            ?: parsed.options["file"]
            ?: run { cliErr().println("format-file requires a Java file path"); return 2 }
        val root = parsed.options["root"] ?: "."
        val snap = scanFrom(root) ?: return 1
        val requestedPath = Paths.get(requested)
        val absolute = if (requestedPath.isAbsolute) requestedPath.normalize()
            else Paths.get("").toAbsolutePath().resolve(requestedPath).normalize()
        val relative = if (absolute.startsWith(snap.workspace.root)) {
            snap.workspace.root.relativize(absolute)
        } else requestedPath.normalize()
        val plan = previewFormatFile(snap, relative)
        cliOut().println(PatchPreviewRenderer(snap.workspace.root).render(plan))
        if (plan.status == PatchStatus.REFUSED) return 1
        if ("apply" in parsed.flags) return applyPlanAndLog(plan, snap, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    // ── cleanup-file ──────────────────────────────────────────────────────────

    private fun cmdCleanupFile(args: List<String>): Int {
        val parsed = parseOptions(args)
        val file = parsed.positionals.singleOrNull()
        val apply = "apply" in parsed.flags
        val root = parsed.options["root"] ?: "."
        val expectedSnapshot = parsed.options["expected-snapshot-hash"]
        val profilePath = parsed.options["formatter-profile"]
        val profileName = parsed.options["formatter-profile-name"]
        val approval = parsed.options["formatter-profile-sha256"]
        val options = setOf("root", "expected-snapshot-hash", "formatter-profile", "formatter-profile-name", "formatter-profile-sha256")
        if (file == null || parsed.options.keys.any { it !in options } ||
            parsed.flags.any { it != "apply" && it != "preview" } || (apply && "preview" in parsed.flags)
        ) {
            cliErr().println("cleanup-file requires one saved Java file and one preview or apply mode. See refactorkit --help.")
            return 2
        }
        if ((profilePath == null) != (profileName == null) || (approval != null && (!apply || profilePath == null))) {
            cliErr().println("Use --formatter-profile with --formatter-profile-name. Supply its approval digest only with --apply.")
            return 2
        }

        return try {
            val snapshot = scanFrom(root) ?: return 1
            if (expectedSnapshot != null) JavaOrderedCleanupProtocol.requireSnapshot(snapshot, expectedSnapshot)
            val profile = profilePath?.let {
                JavaFormatterProfile.captureWorkspaceProfile(snapshot.workspace.root, it, requireNotNull(profileName))
            }
            val plan = languageAdapters.applyRefactoring(
                languageId = "java",
                request = RefactoringRequest(
                    operation = JavaOrderedCleanupProtocol.OPERATION,
                    arguments = mapOf("file" to file) + profile?.arguments().orEmpty(),
                    snapshot = snapshot,
                ),
            )
            val review = JavaOrderedCleanupProtocol.review(plan, snapshot, profile)
            cliOut().println("Operation: ${plan.operation}")
            cliOut().println("Status: ${plan.status}")
            cliOut().println("Evidence: ${plan.evidence}")
            cliOut().println("Snapshot: ${plan.snapshotHash}")
            profile?.let { cliOut().println("Formatter profile SHA-256: ${it.sha256}") }
            cliOut().print(review.getValue("renderedDiff").jsonPrimitive.content)
            plan.warnings.forEach(cliOut()::println)
            CliDiagnosticLineRenderer.renderSelected(plan.diagnosticsAfterPreview).forEach(cliOut()::println)
            if (!apply) {
                cliOut().println("Use --apply to apply this change.")
                0
            } else {
                JavaFormatterProfileProtocol.approvalError(profile?.sha256, approval)?.let { throw it }
                applyPlanAndLog(plan, snapshot, root)
            }
        } catch (failure: JsonRpcException) {
            val code = (failure.data as? JsonObject)?.get("refusalCode")?.jsonPrimitive?.content
            cliErr().println("Cleanup refused${code?.let { " [$it]" }.orEmpty()}: ${failure.message}")
            1
        } catch (failure: OwnedSourceCaptureException) {
            cliErr().println("Cleanup input refused [${failure.code}]: ${failure.message}")
            2
        } catch (failure: IllegalArgumentException) {
            cliErr().println("Cleanup input refused: ${failure.message}")
            2
        }
    }

    // ── safe-delete ───────────────────────────────────────────────────────────

    private fun cmdSafeDelete(args: List<String>): Int {
        val parsed = parseOptions(args)
        val symbol = parsed.options["symbol"] ?: run { cliErr().println("safe-delete requires --symbol"); return 2 }
        val force = "force" in parsed.flags
        val root = parsed.positionals.firstOrNull() ?: "."
        val snap = scanFrom(root) ?: return 1
        val plan = previewSafeDelete(snap, symbol, force)
        cliOut().println(PatchPreviewRenderer(snap.workspace.root).render(plan))
        if (plan.status == PatchStatus.REFUSED) return 1
        if ("apply" in parsed.flags) return applyPlanAndLog(plan, snap, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    // ── patch ─────────────────────────────────────────────────────────────────

    private fun cmdPatch(args: List<String>): Int {
        if (args.isEmpty()) { cliErr().println("patch requires a subcommand: recover or rollback"); return 2 }
        return when (args.first()) {
            "recover" -> cmdRecover(args.drop(1))
            "rollback" -> cmdRollback(args.drop(1))
            else -> { cliErr().println("Unknown patch subcommand: ${args.first()}"); 2 }
        }
    }

    private fun cmdRecover(args: List<String>): Int {
        val parsed = parseOptions(args)
        val root = parsed.options["root"] ?: parsed.positionals.firstOrNull() ?: "."
        val workspaceRoot = Paths.get(root).toAbsolutePath().normalize()
        val diagnostics = patchEngineFor(workspaceRoot).recover()
        if (diagnostics.isNotEmpty()) {
            cliErr().println("Recovery failed:")
            diagnostics.forEach { cliErr().println("  ${it.severity}: ${it.message}") }
            return 1
        }
        cliOut().println("Recovered workspace $workspaceRoot.")
        return 0
    }

    private fun cmdRollback(args: List<String>): Int {
        val parsed = parseOptions(args)
        if ("jdk-home" in parsed.flags) { cliErr().println("--jdk-home requires a Java SDK path"); return 2 }
        val sdkHome = parsed.options["jdk-home"]?.let { Paths.get(it).toAbsolutePath().normalize() }
        val txId = parsed.positionals.firstOrNull()
            ?: parsed.options["transaction"]
            ?: run { cliErr().println("patch rollback requires a transaction ID"); return 2 }
        val root = parsed.options["root"] ?: "."
        val workspaceRoot = Paths.get(root).toAbsolutePath().normalize()
        val mode = if ("force" in parsed.flags) RollbackMode.FORCE else RollbackMode.NORMAL
        val log = TransactionLog(workspaceRoot.resolve(".refactorkit/transactions"))
        val outcome = ManagedRollbackExecutor(log, patchEngineFor(workspaceRoot), rollbackCall = { engine, transaction, rollbackMode ->
            if (sdkHome == null) engine.rollback(transaction, rollbackMode)
            else engine.rollback(transaction, rollbackMode) { record ->
                JavaBoundContext.rollbackAuthorityFromSdkHome(record, sdkHome) { scanner.scan(workspaceRoot) }
            }
        }).execute(
            txId,
            RollbackLookupVisibility.APPLIED_ONLY,
            mode,
            RollbackPreflightGuard<Nothing> { RollbackPreflightDecision.Allow },
        )
        return when (outcome) {
            is ManagedRollbackOutcome.InvalidTransactionId -> {
                cliErr().println("Invalid transaction ID: $txId")
                2
            }
            is ManagedRollbackOutcome.TransactionNotFound -> {
                cliErr().println("Transaction not found: $txId")
                1
            }
            is ManagedRollbackOutcome.JournalLookupFailed -> {
                cliErr().println("Transaction log error [${outcome.failure.code}]: ${outcome.failure.message}")
                1
            }
            is ManagedRollbackOutcome.PreflightRejected ->
                error("Allow rollback preflight guard unexpectedly rejected")
            is ManagedRollbackOutcome.RollbackCallJournalFailed -> throw outcome.failure
            is ManagedRollbackOutcome.RolledBack -> {
                cliOut().println("${if (mode == RollbackMode.FORCE) "Force rolled back" else "Rolled back"} transaction $txId.")
                0
            }
            is ManagedRollbackOutcome.Refused -> {
                cliErr().println("Rollback refused:")
                outcome.diagnostics.forEach { diagnostic ->
                    val line = if (sdkHome != null) CliDiagnosticLineRenderer.render(diagnostic)
                    else "  ${diagnostic.severity}: ${diagnostic.message}"
                    cliErr().println(line)
                }
                1
            }
        }
    }

    // ── shared helpers ────────────────────────────────────────────────────────

    private fun applyPlanAndLog(plan: org.refactorkit.core.PatchPlan, snap: ProjectSnapshot, root: String): Int {
        val workspaceRoot = snap.workspace.root
        val engine = patchEngineFor(workspaceRoot)
        val diagnosticsGate = ManagedApplyDiagnosticsGateSelector.select(
            plan = plan,
            languageId = "java",
            javaAdapter = javaAdapter,
            kotlinAdapter = kotlinAdapter,
            externalGateResolver = ::normalExternalGateResolver,
        )
        return when (val result = engine.apply(
            plan,
            snap,
            ApplyAuthorization.explicit("cli"),
            diagnosticsGate,
        )) {
            is ApplyResult.Applied -> {
                cliOut().println("Applied. Transaction: ${result.transaction.id.value}")
                cliOut().println("To rollback: refactorkit patch rollback ${result.transaction.id.value}")
                0
            }
            is ApplyResult.Refused -> {
                cliErr().println("Apply refused:")
                CliDiagnosticLineRenderer.renderSelected(result.diagnostics).forEach(cliErr()::println)
                1
            }
        }
    }

    private fun patchEngineFor(workspaceRoot: Path): PatchEngine =
        PatchEngine(workspaceRoot, faultInjector = patchFaultInjector)

    private fun normalExternalGateResolver(languageId: String): DiagnosticsGate =
        error("Direct CLI managed apply has no active external diagnostics adapter for language '$languageId'")

    private fun scanFrom(root: String, flags: Set<String> = emptySet()): ProjectSnapshot? {
        val path = Paths.get(root)
        if (!path.exists()) { cliErr().println("Path does not exist: $path"); return null }
        return scanner(flags).scan(path)
    }

    private fun scanner(flags: Set<String>): JavaProjectScanner =
        if ("resolve-dependencies" in flags) JavaProjectScanner(allowNetworkDependencyResolution = true) else scanner

    private fun moveClassPromotionAttempt(parsed: ParsedArgs): JavaMoveClassPromotionAttemptMetadata =
        JavaMoveClassPromotionAttemptMetadata.fromRaw(
            approval = "true".takeIf { "approve" in parsed.flags },
            warningAcknowledgement = "true".takeIf { "acknowledge-warning" in parsed.flags },
            confidence = parsed.options["confidence"],
            force = "true".takeIf { "force" in parsed.flags },
        )

    private fun positional(args: List<String>, index: Int): String? =
        args.getOrNull(index)?.takeIf { !it.startsWith("-") }

    private fun parseOptions(args: List<String>): ParsedArgs {
        val options = linkedMapOf<String, String>()
        val flags = linkedSetOf<String>()
        val positionals = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            if (arg.startsWith("--")) {
                val key = arg.removePrefix("--")
                val next = args.getOrNull(i + 1)
                if (key in booleanOptions || next == null || next.startsWith("--")) { flags += key; i++ }
                else { options[key] = next; i += 2 }
            } else {
                positionals += arg; i++
            }
        }
        return ParsedArgs(options, flags, positionals)
    }

    private data class ParsedArgs(
        val options: Map<String, String>,
        val flags: Set<String>,
        val positionals: List<String>,
    )

    private fun cmdTypeScript(args: List<String>): Int {
        if (args.isEmpty()) {
            cliErr().println("typescript requires a subcommand: search, definition, references, diagnostics, diagnostics-v2, rename, refactor, or refactorings")
            return 2
        }
        val operation = args.first()
        if (operation !in setOf("search", "definition", "references", "diagnostics", "diagnostics-v2", "rename", "refactor", "refactorings")) {
            cliErr().println("Unknown typescript subcommand: $operation")
            return 2
        }
        val parsed = parseOptions(args.drop(1))
        val root = Paths.get(parsed.positionals.firstOrNull() ?: ".").toAbsolutePath().normalize()
        val languageId = parsed.options["language"] ?: "typescript"
        val node = parsed.options["node"] ?: run { cliErr().println("--node required"); return 2 }
        val serverPackage = parsed.options["language-server-package"]
            ?: run { cliErr().println("--language-server-package required"); return 2 }
        val compilerPackage = parsed.options["typescript-package"]
            ?: run { cliErr().println("--typescript-package required"); return 2 }
        if (operation in setOf("definition", "references") && parsed.options["symbol"] == null) {
            cliErr().println("--symbol required")
            return 2
        }
        if (operation == "rename" && parsed.options["to"] == null) {
            cliErr().println("--to required")
            return 2
        }
        val session = semanticSessionFactory()
        return try {
            val opened = session.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
            val started = session.dispatch("typescript.semantic.start", buildJsonObject {
                put("languageId", languageId)
                put("nodeExecutable", node)
                put("languageServerPackageRoot", serverPackage)
                put("typeScriptPackageRoot", compilerPackage)
                put("allowWorkspaceLocalToolchain", "allow-workspace-local-toolchain" in parsed.flags)
            }).jsonObject
            val result = when (operation) {
                "search" -> session.dispatch("symbol.search", buildJsonObject {
                    put("languageId", languageId)
                    put("query", parsed.options["query"].orEmpty())
                })
                "definition", "references" -> {
                    val symbol = parsed.options.getValue("symbol")
                    session.dispatch("symbol.$operation", buildJsonObject {
                        put("languageId", languageId)
                        put("symbol", symbol)
                    })
                }
                "diagnostics" -> session.dispatch("diagnostics", buildJsonObject { put("languageId", languageId) })
                "refactorings" -> session.dispatch("typescript.refactorings", buildJsonObject { put("languageId", languageId) })
                "refactor" -> {
                    val refactoring = parsed.options["operation"] ?: error("--operation required")
                    val arguments = parsed.options["arguments-json"]?.let { semanticJson.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap())
                    val preview = session.dispatch("refactor.preview", buildJsonObject {
                        put("operation", refactoring); put("languageId", languageId)
                        put("semanticLease", started.getValue("semanticLease"))
                        put("expectedSnapshotHash", opened.getValue("snapshotHash"))
                        parsed.options["symbol"]?.let { put("symbol", it) }
                        put("arguments", arguments)
                    })
                    if ("apply" in parsed.flags) session.dispatch("refactor.apply", buildJsonObject {
                        put("planId", preview.jsonObject.getValue("planId"))
                    }) else preview
                }
                "diagnostics-v2" -> session.dispatch("diagnostics.v2", buildJsonObject {
                    put("requestId", parsed.options["request-id"] ?: "cli-${UUID.randomUUID()}")
                    put("languageId", languageId)
                    put("expectedSnapshotHash", opened.getValue("snapshotHash").jsonPrimitive.content)
                    put("semanticLease", started.getValue("semanticLease").jsonPrimitive.content)
                    put("sourceAuthority", buildJsonObject { put("kind", "saved-disk") })
                })
                else -> {
                    val newName = parsed.options.getValue("to")
                    val preview = session.dispatch("refactor.preview", buildJsonObject {
                        put("operation", "renameSymbol")
                        put("languageId", languageId)
                        parsed.options["symbol"]?.let { put("symbol", it) }
                        put("arguments", buildJsonObject {
                            put("newName", newName)
                            parsed.options["file"]?.let { put("file", it) }
                            parsed.options["line"]?.toIntOrNull()?.let { put("line", it - 1) }
                            parsed.options["character"]?.toIntOrNull()?.let { put("character", it) }
                            put("allowExternalConsumers", "allow-external-consumers" in parsed.flags)
                            put("allowDynamicReferences", "allow-dynamic-references" in parsed.flags)
                        })
                    })
                    if ("apply" in parsed.flags) {
                        session.dispatch("refactor.apply", buildJsonObject {
                            put("planId", preview.jsonObject["planId"]!!.jsonPrimitive.content)
                        })
                    } else preview
                }
            }
            cliOut().println(semanticJson.encodeToString(result))
            0
        } catch (failure: Exception) {
            val refusalCode = ((failure as? JsonRpcException)?.data as? JsonObject)?.get("refusalCode")?.jsonPrimitive?.content
            cliErr().println("TypeScript semantic command failed${refusalCode?.let { " [$it]" }.orEmpty()}: ${failure.message}")
            1
        } finally {
            session.close()
        }
    }

    private fun cSdkConfiguration(parsed: ParsedArgs): JsonElement? {
        if ("read-only-sdks" !in parsed.options && "read-only-sdks" !in parsed.flags) return null
        fun invalid(): Nothing = throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS,
            "c.sdkConfigurationInvalid: --read-only-sdks requires a JSON array",
            buildJsonObject { put("refusalCode", "c.sdkConfigurationInvalid"); put("field", "readOnlySdks") })
        val value = parsed.options["read-only-sdks"] ?: invalid()
        return try { semanticJson.parseToJsonElement(value) }
        catch (_: kotlinx.serialization.SerializationException) { invalid() }
    }

    /** Read-only C routes share the daemon's compiler-bound application services. */
    private fun cmdCQuery(args: List<String>): Int {
        val operation = if (args.first() == "symbols") "search" else args.first()
        val parsed = parseOptions(args.drop(1))
        if ("apply" in parsed.flags) {
            cliErr().println("C queries are read-only")
            return 2
        }
        if (operation != "search" && parsed.options["symbol"] == null) {
            cliErr().println("C $operation requires --symbol from c symbols")
            return 2
        }
        val clang = parsed.options["clang"] ?: run { cliErr().println("--clang required"); return 2 }
        val clangd = parsed.options["clangd"] ?: run { cliErr().println("--clangd required"); return 2 }
        val format = parsed.options["clang-format"] ?: run { cliErr().println("--clang-format required"); return 2 }
        val limit = parsed.options["limit"]?.let { value -> value.toIntOrNull() ?: run {
            cliErr().println("--limit must be an integer")
            return 2
        } }
        val root = Paths.get(parsed.positionals.firstOrNull() ?: ".").toAbsolutePath().normalize()
        val session = semanticSessionFactory()
        return try {
            val opened = session.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
            val result = session.dispatch("symbol.$operation", buildJsonObject {
                put("languageId", "c")
                put("expectedSnapshotHash", parsed.options["expected-snapshot-hash"]
                    ?: opened.getValue("snapshotHash").jsonPrimitive.content)
                put("clang", clang); put("clangd", clangd); put("clangFormat", format)
                cSdkConfiguration(parsed)?.let { put("readOnlySdks", it) }
                if (operation == "search") put("query", parsed.options["query"].orEmpty())
                parsed.options["symbol"]?.let { put("symbol", it) }
                limit?.let { put("limit", it) }
                if (operation == "references") put("includeDeclaration", "include-declaration" in parsed.flags)
            })
            cliOut().println(semanticJson.encodeToString(result))
            0
        } catch (failure: JsonRpcException) {
            val refusal = (failure.data as? JsonObject)?.get("refusalCode")?.jsonPrimitive?.content
            cliErr().println("C query refused${refusal?.let { " [$it]" }.orEmpty()}: ${failure.message}")
            1
        } catch (failure: Exception) {
            cliErr().println("C query failed: ${failure.message}")
            1
        } finally { session.close() }
    }

    /**
     * C CLI surface, coherent with the C operation catalogue.
     *
     * Operations are delegated to the daemon's `c.preview` route so the CLI stays a
     * thin transport: it does not reimplement C planner rules. The explicit clang
     * toolchain (`--clang`, `--clangd`, `--clang-format`) is required, and apply uses
     * the retained pending plan and its diagnostics gate.
     */
    private fun cmdC(args: List<String>): Int {
        val operation = args.firstOrNull()
        if (operation in setOf("symbols", "search", "definition", "references")) return cmdCQuery(args)
        val catalogue = mapOf(
            "rename" to "renameSymbol",
            "rename-prefix" to "renamePrefix",
            "move" to "moveSource",
            "format" to "formatFile",
            "organize-includes" to "organizeIncludes",
            "safe-delete" to "safeDelete",
            "change-signature" to "changeSignature",
            "extract" to "extractExpression",
            "inline" to "inlineFunction",
            "inline-local" to "inlineLocalVariable",
            "relocate" to "relocateComponent",
        )
        if (operation == null || operation !in catalogue) {
            cliErr().println("c requires a subcommand: symbols, search, definition, references, ${catalogue.keys.joinToString(", ")}")
            return 2
        }
        val parsed = parseOptions(args.drop(1))
        if ("preview" in parsed.flags && "apply" in parsed.flags) {
            cliErr().println("C command cannot combine --preview and --apply")
            return 2
        }
        if (operation == "format") {
            val missingRangeValue = parsed.flags.firstOrNull { it in setOf("ranges", "start-line", "end-line") }
            if (missingRangeValue != null) {
                cliErr().println("C format option --$missingRangeValue requires a value")
                return 2
            }
        }
        if ("forward-headers" in parsed.options && operation != "relocate") {
            cliErr().println("--forward-headers requires C relocate")
            return 2
        }
        val prefixMappings = when {
            operation == "rename-prefix" -> {
                if ("to" in parsed.options) {
                    cliErr().println("C rename-prefix uses --mapping, not --to")
                    return 2
                }
                val mappings = parsed.options["mapping"]?.let(::parsePrefixRenameMappings)
                if (mappings == null) {
                    cliErr().println("C rename-prefix requires --mapping OLD=NEW[,OLD=NEW...]")
                    return 2
                }
                mappings
            }
            operation == "relocate" && "mapping" in parsed.options -> {
                parsed.options["mapping"]?.let(::parsePrefixRenameMappings) ?: run {
                    cliErr().println("C relocate --mapping requires OLD=NEW[,OLD=NEW...]")
                    return 2
                }
            }
            "mapping" in parsed.options -> {
                cliErr().println("--mapping is only supported by C rename-prefix and relocate")
                return 2
            }
            else -> emptyMap()
        }
        val cOperation = if (operation == "change-signature") {
            when (parsed.options["operation"] ?: "rename-parameter") {
                "rename-parameter" -> {
                    if (listOf("order", "name", "position", "argument-expression", "type", "default").any(parsed.options::containsKey)) {
                        cliErr().println("C change-signature cannot mix rename, reorder and insertion inputs; select their explicit --operation")
                        return 2
                    }
                    "changeSignature"
                }
                "reorder-parameters" -> {
                    if (listOf("old-param", "new-param", "name", "position", "argument-expression", "type", "default").any(parsed.options::containsKey)) {
                        cliErr().println("C change-signature cannot mix rename, reorder and insertion inputs")
                        return 2
                    }
                    "reorderParameters"
                }
                "add-parameter" -> {
                    if (listOf("old-param", "new-param", "order", "type", "default").any(parsed.options::containsKey)) {
                        cliErr().println("C change-signature cannot mix insertion with rename/reorder or unsupported type/default options")
                        return 2
                    }
                    "addParameter"
                }
                else -> {
                    cliErr().println("C change-signature --operation must be rename-parameter, reorder-parameters or add-parameter")
                    return 2
                }
            }
        } else if (operation == "extract") {
            when (parsed.options["operation"] ?: "extract-expression") {
                "extract-expression" -> {
                    if (listOf("helper-name", "start-byte", "end-byte").any(parsed.options::containsKey)) {
                        cliErr().println("C extract cannot mix expression and statement helper inputs; select --operation extract-statements")
                        return 2
                    }
                    "extractExpression"
                }
                "extract-statements" -> {
                    if (listOf("temp-name", "start-line", "start-char", "end-line", "end-char").any(parsed.options::containsKey)) {
                        cliErr().println("C extract cannot mix expression and statement helper inputs")
                        return 2
                    }
                    "extractStatements"
                }
                else -> {
                    cliErr().println("C extract --operation must be extract-expression or extract-statements")
                    return 2
                }
            }
        } else catalogue.getValue(operation)
        val clang = parsed.options["clang"] ?: run { cliErr().println("--clang required"); return 2 }
        val clangd = parsed.options["clangd"] ?: run { cliErr().println("--clangd required"); return 2 }
        val clangFormat = parsed.options["clang-format"] ?: run { cliErr().println("--clang-format required"); return 2 }
        val arguments = buildJsonObject {
            parsed.options["symbol"]?.let { put("symbol", it) }
            parsed.options["to"]?.let { put("newName", it) }
            parsed.options["file"]?.let { put("file", it) }
            parsed.options["line"]?.let { put("line", it) }
            parsed.options["character"]?.let { put("character", it) }
            parsed.options["target"]?.let { put("target", it) }
            parsed.options["component-dir"]?.let { put("componentDir", it) }
            parsed.options["new-dir"]?.let { put("newDir", it) }
            parsed.options["temp-name"]?.let { put("tempName", it) }
            parsed.options["helper-name"]?.let { put("helperName", it) }
            parsed.options["start-byte"]?.let { put("startByte", it) }
            parsed.options["end-byte"]?.let { put("endByte", it) }
            parsed.options["old-param"]?.let { put("oldParam", it) }
            parsed.options["new-param"]?.let { put("newParam", it) }
            parsed.options["order"]?.let { put("originalIndices", it) }
            parsed.options["name"]?.let { put("parameterName", it) }
            parsed.options["position"]?.let { put("parameterOrdinal", it) }
            parsed.options["argument-expression"]?.let { put("callerExpression", it) }
            parsed.options["start-line"]?.let { put("startLine", it) }
            parsed.options["start-char"]?.let { put("startChar", it) }
            parsed.options["end-line"]?.let { put("endLine", it) }
            parsed.options["end-char"]?.let { put("endChar", it) }
            if (operation == "format") parsed.options["ranges"]?.let { put("ranges", it) }
            prefixMappings.forEach { (oldName, newName) -> put("rename.$oldName", newName) }
            parsed.options["forward-headers"]?.let { put("forwardHeaders", it) }
        }
        val root = Paths.get(parsed.positionals.firstOrNull() ?: ".").toAbsolutePath().normalize()
        val session = semanticSessionFactory()
        return try {
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
            val preview = session.dispatch("c.preview", buildJsonObject {
                put("operation", cOperation)
                put("arguments", arguments)
                put("clang", clang)
                put("clangd", clangd)
                put("clangFormat", clangFormat)
                cSdkConfiguration(parsed)?.let { put("readOnlySdks", it) }
            })
            val result = if ("apply" in parsed.flags) {
                session.dispatch("refactor.apply", buildJsonObject {
                    put("planId", preview.jsonObject.getValue("planId").jsonPrimitive.content)
                })
            } else preview
            cliOut().println(semanticJson.encodeToString(result))
            if (result.jsonObject.getValue("status").jsonPrimitive.content in setOf("PREVIEW", "applied")) 0 else 1
        } catch (failure: JsonRpcException) {
            // Invalid params and structured refusals are distinct from internal errors.
            val refusalCode = (failure.data as? JsonObject)?.get("refusalCode")?.jsonPrimitive?.content
            cliErr().println("C command refused${refusalCode?.let { " [$it]" }.orEmpty()}${failure.message?.let { ": $it" }.orEmpty()}")
            1
        } catch (failure: Exception) {
            cliErr().println("C command failed: ${failure.message}")
            1
        } finally {
            session.close()
        }
    }

    private fun parsePrefixRenameMappings(raw: String): Map<String, String>? {
        if (raw.isBlank()) return null
        val mappings = linkedMapOf<String, String>()
        for (entry in raw.split(',')) {
            val separator = entry.indexOf('=')
            if (separator <= 0 || separator != entry.lastIndexOf('=')) return null
            val oldName = entry.substring(0, separator)
            val newName = entry.substring(separator + 1)
            if (oldName.isBlank() || newName.isBlank() || oldName != oldName.trim() || newName != newName.trim()) return null
            if (oldName in mappings) return null
            mappings[oldName] = newName
        }
        return mappings.takeIf { it.isNotEmpty() }
    }

    private fun cmdKotlin(args: List<String>): Int {
        val operation = args.firstOrNull()
        if (operation !in setOf("diagnostics", "symbols", "definition", "references", "rename", "move-declaration", "organize-imports", "change-signature", "extract-method", "inline-method")) {
            cliErr().println("kotlin requires subcommand: diagnostics, symbols, definition, references, rename, move-declaration, organize-imports, change-signature, extract-method, or inline-method")
            return 2
        }
        val parsed = parseOptions(args.drop(1))
        val positionNavigation = operation in setOf("definition", "references") && parsed.options["symbol"] == null
        if (operation == "rename" && (parsed.options["symbol"] == null || parsed.options["to"] == null)) {
            cliErr().println("Kotlin rename requires --symbol and --to")
            return 2
        }
        if (operation == "move-declaration" &&
            (parsed.options["symbol"] == null || parsed.options["to-package"] == null)) {
            cliErr().println("Kotlin move-declaration requires --symbol and --to-package")
            return 2
        }
        if (operation == "organize-imports" && parsed.options["file"] == null) {
            cliErr().println("Kotlin organize-imports requires --file")
            return 2
        }
        if (operation == "extract-method" &&
            listOf("file", "start-line", "end-line", "method-name").any { parsed.options[it] == null }) {
            cliErr().println("Kotlin extract-method requires --file, --start-line, --end-line, and --method-name")
            return 2
        }
        if (operation == "inline-method" && parsed.options["symbol"] == null) {
            cliErr().println("Kotlin inline-method requires --symbol")
            return 2
        }
        val inferredRenameParameter = listOf("old-name", "new-name").any { parsed.options[it] != null }
        val inferredAddParameter = listOf("type", "name", "default").any { parsed.options[it] != null }
        if (operation == "change-signature" && parsed.options["operation"] == null &&
            inferredRenameParameter && inferredAddParameter) {
            cliErr().println("Kotlin change-signature requires --operation when rename and add arguments are mixed")
            return 2
        }
        val kotlinSignatureMode = parsed.options["operation"] ?: when {
            inferredAddParameter -> "add-parameter"
            else -> "rename-parameter"
        }
        if (operation == "change-signature" && kotlinSignatureMode !in setOf("rename-parameter", "add-parameter")) {
            cliErr().println("Kotlin change-signature --operation must be rename-parameter or add-parameter")
            return 2
        }
        if (operation == "change-signature" && kotlinSignatureMode == "rename-parameter" &&
            listOf("symbol", "old-name", "new-name").any { parsed.options[it] == null }) {
            cliErr().println("Kotlin parameter rename requires --symbol, --old-name, and --new-name")
            return 2
        }
        if (operation == "change-signature" && kotlinSignatureMode == "add-parameter" &&
            listOf("symbol", "type", "name", "default").any { parsed.options[it] == null }) {
            cliErr().println("Kotlin shared add-parameter requires --symbol, --type, --name, and --default")
            return 2
        }
        if (positionNavigation && listOf("file", "line", "character").any { parsed.options[it] == null }) {
            cliErr().println("position navigation requires --file, --line, and --character")
            return 2
        }
        val line = parsed.options["line"]?.toIntOrNull()
        val character = parsed.options["character"]?.toIntOrNull()
        if (positionNavigation && (line == null || line < 0 || character == null || character < 0)) {
            cliErr().println("--line and --character must be non-negative zero-based integers")
            return 2
        }
        if (operation == "references" && parsed.options["symbol"] != null) {
            cliErr().println("Kotlin references currently require --file, --line, and --character, not --symbol")
            return 2
        }
        val root = Paths.get(parsed.positionals.firstOrNull() ?: ".").toAbsolutePath().normalize()
        val jdkHome = parsed.options["jdk-home"] ?: run { cliErr().println("--jdk-home required"); return 2 }
        val compilerJar = parsed.options["compiler-jar"] ?: run { cliErr().println("--compiler-jar required"); return 2 }
        val compilerClasspath = parsed.options["compiler-classpath"].orEmpty()
            .split(java.io.File.pathSeparator).filter(String::isNotBlank)
        val session = semanticSessionFactory()
        return try {
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
            val started = session.dispatch("kotlin.semantic.start", buildJsonObject {
                put("jdkHome", jdkHome)
                put("compilerJar", compilerJar)
                put("compilerClasspath", buildJsonArray { compilerClasspath.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                put("allowWorkspaceLocalToolchain", "allow-workspace-local-toolchain" in parsed.flags)
            }).jsonObject
            val result = if (operation in setOf(
                    "rename", "move-declaration", "organize-imports", "change-signature", "extract-method", "inline-method",
                )) {
                val index = session.dispatch("index.status", null).jsonObject
                val generation = index.getValue("generation").jsonPrimitive.content.toLong()
                val preview = session.dispatch("refactor.preview", buildJsonObject {
                    put("operation", when (operation) {
                        "rename" -> "renameSymbol"
                        "move-declaration" -> "moveDeclaration"
                        "change-signature" -> if (kotlinSignatureMode == "add-parameter") {
                            "changeSignature.addParameter"
                        } else "changeSignature.renameParameter"
                        "extract-method" -> "extractMethod"
                        "inline-method" -> "inlineMethod"
                        else -> "organizeImports"
                    }); put("languageId", "kotlin")
                    parsed.options["symbol"]?.let { put("symbol", it) }
                    put("expectedSnapshotHash", started.getValue("snapshotHash").jsonPrimitive.content)
                    put("semanticLease", started.getValue("semanticLease").jsonPrimitive.content)
                    put("expectedIndexGeneration", generation)
                    put("arguments", buildJsonObject {
                        when (operation) {
                            "rename" -> put("newName", parsed.options.getValue("to"))
                            "move-declaration" -> put("targetPackage", parsed.options.getValue("to-package"))
                            "extract-method" -> {
                                put("file", parsed.options.getValue("file"))
                                put("startLine", parsed.options.getValue("start-line"))
                                put("endLine", parsed.options.getValue("end-line"))
                                put("methodName", parsed.options.getValue("method-name"))
                            }
                            "change-signature" -> if (kotlinSignatureMode == "add-parameter") {
                                put("type", parsed.options.getValue("type")); put("name", parsed.options.getValue("name"))
                                put("default", parsed.options.getValue("default")); put("includeKotlinCallers", true)
                            } else {
                                put("oldName", parsed.options.getValue("old-name"))
                                put("newName", parsed.options.getValue("new-name"))
                            }
                            "inline-method" -> Unit
                            else -> put("file", parsed.options.getValue("file"))
                        }
                        put("acceptExternalConsumerRisk", "accept-external-consumer-risk" in parsed.flags)
                    })
                })
                if ("apply" in parsed.flags) session.dispatch("refactor.apply", buildJsonObject {
                    put("planId", preview.jsonObject.getValue("planId").jsonPrimitive.content)
                    put("semanticLease", started.getValue("semanticLease").jsonPrimitive.content)
                    put("expectedIndexGeneration", generation)
                }) else preview
            } else session.dispatch(when {
                positionNavigation -> "intelligence.query"
                operation == "diagnostics" -> "kotlin.diagnostics"
                operation == "symbols" -> "kotlin.symbols"
                else -> "kotlin.definition"
            }, buildJsonObject {
                put("requestId", parsed.options["request-id"] ?: "cli-${UUID.randomUUID()}")
                put("expectedSnapshotHash", started.getValue("snapshotHash").jsonPrimitive.content)
                put("semanticLease", started.getValue("semanticLease").jsonPrimitive.content)
                parsed.options["query"]?.let { put("query", it) }
                parsed.options["file"]?.let { put("file", it) }
                parsed.options["symbol"]?.let { put("symbol", it) }
                if (positionNavigation) {
                    put("kind", operation); put("languageId", "kotlin")
                    put("path", parsed.options.getValue("file"))
                    put("position", buildJsonObject {
                        put("line", requireNotNull(line)); put("character", requireNotNull(character))
                    })
                    put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                    if (operation == "references") put("includeDeclaration", "exclude-declaration" !in parsed.flags)
                }
            })
            cliOut().println(semanticJson.encodeToString(result))
            if (result.jsonObject.getValue("status").jsonPrimitive.content in setOf("ready", "PREVIEW", "applied")) 0 else 1
        } catch (failure: Exception) {
            cliErr().println("Kotlin semantic command failed: ${failure.message}")
            1
        } finally {
            session.close()
        }
    }

    private fun cmdJava(args: List<String>): Int {
        if (args.isEmpty()) {
            cliErr().println("java requires a subcommand: scan, symbols, diagnostics, references, definition, import-class, move-source-root, move-across-maven-modules, create-module, or rename-module")
            return 2
        }
        return when (args.first()) {
            "scan"        -> cmdScan(args.drop(1))
            "index"       -> cmdScan(args.drop(1))
            "symbols"     -> cmdSymbols(args.drop(1))
            "diagnostics" -> cmdDiagnostics(args.drop(1))
            "references"  -> cmdReferences(args.drop(1))
            "definition"  -> cmdDefinition(args.drop(1))
            "import-class" -> cmdJavaImportClass(args.drop(1))
            "move-source-root" -> cmdJavaMoveSourceRoot(args.drop(1))
            "move-across-maven-modules" -> cmdJavaMoveAcrossMavenModules(args.drop(1))
            "create-module" -> cmdJavaCreateModule(args.drop(1))
            "rename-module" -> cmdJavaRenameModule(args.drop(1))
            else -> { cliErr().println("Unknown java subcommand: ${args.first()}"); 2 }
        }
    }

    private fun cmdJavaMoveSourceRoot(args: List<String>): Int {
        val parsed = parseOptions(args)
        val from = parsed.options["from"] ?: run { cliErr().println("move-source-root requires --from"); return 2 }
        val to = parsed.options["to"] ?: run { cliErr().println("move-source-root requires --to"); return 2 }
        val root = parsed.options["root"] ?: parsed.positionals.firstOrNull() ?: "."
        val snapshot = scanFrom(root, parsed.flags) ?: return 1
        val plan = languageAdapters.applyRefactoring(
            languageId = "java",
            request = RefactoringRequest(
                operation = "moveSourceRoot",
                arguments = mapOf("from" to from, "to" to to),
                snapshot = snapshot,
            ),
        )
        cliOut().println(PatchPreviewRenderer(snapshot.workspace.root).render(plan))
        if (plan.status == PatchStatus.REFUSED) {
            plan.refusalCode?.let { cliErr().println("Refusal code: $it") }
            return 1
        }
        if ("apply" in parsed.flags) return applyPlanAndLog(plan, snapshot, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    private fun cmdJavaMoveAcrossMavenModules(args: List<String>): Int {
        val parsed = parseOptions(args)
        fun required(option: String): String = parsed.options[option]
            ?: throw IllegalArgumentException("move-across-maven-modules requires --$option")
        return try {
            val root = parsed.options["root"] ?: parsed.positionals.firstOrNull() ?: "."
            val snapshot = scanFrom(root, parsed.flags) ?: return 1
            val planner = JavaMoveAcrossMavenModulesPlanner(javaAdapter)
            val rewrite = parsed.options["dependency-pom"]?.let { pom ->
                MavenDependencyRewrite(
                    Paths.get(pom),
                    MavenDependencyIdentity(
                        required("source-group-id"), required("source-artifact-id"), required("source-version"),
                        parsed.options["source-type"] ?: "jar", parsed.options["source-classifier"],
                    ),
                    MavenDependencyIdentity(
                        required("destination-group-id"), required("destination-artifact-id"),
                        required("destination-version"), parsed.options["destination-type"] ?: "jar",
                        parsed.options["destination-classifier"],
                    ),
                    allIdenticalOccurrences = "all-identical-occurrences" in parsed.flags,
                )
            }
            val plan = planner.preview(
                snapshot, Paths.get(required("from")), Paths.get(required("to")), listOfNotNull(rewrite),
            )
            cliOut().println(PatchPreviewRenderer(snapshot.workspace.root).render(plan))
            if (plan.status == PatchStatus.REFUSED) {
                plan.refusalCode?.let { cliErr().println("Refusal code: $it") }
                return 1
            }
            if ("apply" in parsed.flags) return applyPlanAndLog(plan, snapshot, root)
            cliOut().println("Use --apply to apply this change.")
            0
        } catch (failure: IllegalArgumentException) {
            cliErr().println(failure.message)
            2
        }
    }

    private fun cmdJavaCreateModule(args: List<String>): Int {
        val parsed = parseOptions(args)
        val moduleName = parsed.options["module-name"] ?: run { cliErr().println("create-module requires --module-name"); return 2 }
        val parentPom = parsed.options["parent-pom"] ?: run { cliErr().println("create-module requires --parent-pom"); return 2 }
        val root = parsed.options["root"] ?: parsed.positionals.firstOrNull() ?: "."
        val snapshot = scanFrom(root, parsed.flags) ?: return 1
        val plan = JavaCreateMavenModulePlanner().preview(snapshot, moduleName, Paths.get(parentPom))
        cliOut().println(PatchPreviewRenderer(snapshot.workspace.root).render(plan))
        if (plan.status == PatchStatus.REFUSED) {
            plan.refusalCode?.let { cliErr().println("Refusal code: $it") }
            return 1
        }
        if ("apply" in parsed.flags) return applyPlanAndLog(plan, snapshot, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    private fun cmdJavaRenameModule(args: List<String>): Int {
        val outputSelection = CliRenameModulePreviewProtocol.select(args)
        if (outputSelection is CliRenameModuleOutputSelection.Rejected) {
            cliErr().println(outputSelection.message)
            return 2
        }
        val parsed = parseOptions(args)
        val oldModuleDir = parsed.options["old-module-dir"] ?: run { cliErr().println("rename-module requires --old-module-dir"); return 2 }
        val newModuleDir = parsed.options["new-module-dir"] ?: run { cliErr().println("rename-module requires --new-module-dir"); return 2 }
        val newArtifactId = parsed.options["new-artifact-id"]
        val root = parsed.options["root"] ?: parsed.positionals.firstOrNull() ?: "."
        val snapshot = scanFrom(root, parsed.flags) ?: return 1
        val plan = JavaRenameMavenModulePlanner().preview(snapshot, oldModuleDir, newModuleDir, newArtifactId)
        if (outputSelection is CliRenameModuleOutputSelection.JsonPreview) {
            if (plan.status == PatchStatus.REFUSED) {
                cliErr().println("rename-module JSON output is qualified only for a successful preview")
                return 1
            }
            return try {
                cliOut().println(CliRenameModulePreviewProtocol.render(plan, outputSelection.requestId))
                0
            } catch (failure: IllegalArgumentException) {
                cliErr().println("rename-module JSON preview unavailable: ${failure.message}")
                1
            }
        }
        cliOut().println(PatchPreviewRenderer(snapshot.workspace.root).render(plan))
        if (plan.status == PatchStatus.REFUSED) {
            plan.refusalCode?.let { cliErr().println("Refusal code: $it") }
            return 1
        }
        if ("apply" in parsed.flags) return applyPlanAndLog(plan, snapshot, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    private fun cmdJavaImportClass(args: List<String>): Int {
        val parsed = parseOptions(args)
        val targetPkg = parsed.options["target-package"] ?: run { cliErr().println("--target-package required"); return 2 }
        val sourceUrl = parsed.options["source-url"]
        val licensePolicy = when (parsed.options["license-policy"]) {
            "block-unknown" -> LicensePolicy.BLOCK_UNKNOWN
            "allow" -> LicensePolicy.ALLOW
            else -> LicensePolicy.WARN
        }
        val code: String = when {
            "stdin" in parsed.flags -> generateSequence(::readLine).joinToString("\n")
            parsed.options.containsKey("file") -> Paths.get(parsed.options["file"]!!).readText()
            else -> { cliErr().println("Provide --stdin or --file <path>"); return 2 }
        }
        val root = parsed.positionals.firstOrNull() ?: "."
        val snap = scanFrom(root)
        val plan = ExternalJavaClassImporter().preview(ImportRequest(
            code = code, targetPackage = targetPkg, sourceUrl = sourceUrl,
            sourceKind = if ("stdin" in parsed.flags) SourceKind.CLIPBOARD else SourceKind.FILE,
            licensePolicy = licensePolicy, snapshot = snap,
        ))
        cliOut().println(PatchPreviewRenderer(Paths.get(root).toAbsolutePath().normalize()).render(plan))
        if (plan.status.name == "REFUSED") return 1
        if ("apply" in parsed.flags && snap != null) return applyPlanAndLog(plan, snap, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    private fun cmdRecipe(args: List<String>): Int {
        if (args.isEmpty()) { cliErr().println("recipe requires a subcommand: run"); return 2 }
        return when (args.first()) {
            "run" -> cmdRecipeRun(args.drop(1))
            else -> { cliErr().println("Unknown recipe subcommand: ${args.first()}"); 2 }
        }
    }

    private fun cmdRecipeRun(args: List<String>): Int {
        val parsed = parseOptions(args)
        if ("jdk-home" in parsed.flags) { cliErr().println("--jdk-home requires a Java SDK path"); return 2 }
        val sdkHome = parsed.options["jdk-home"]?.let { Paths.get(it).toAbsolutePath().normalize() }
        val recipePath = parsed.positionals.firstOrNull() ?: run { cliErr().println("recipe run requires <recipe.yml>"); return 2 }
        val root = parsed.options["root"] ?: "."
        val dryRun = "apply" !in parsed.flags
        val params = parsed.options.filterKeys { it.startsWith("param.") }.mapKeys { it.key.removePrefix("param.") }
        val recipe = try { RecipeLoader.load(Paths.get(recipePath)) } catch (e: Exception) {
            cliErr().println("Failed to load recipe: ${e.message}"); return 1
        }
        if (sdkHome == null && recipe.language in setOf("typescript", "javascript")) {
            val arguments = buildJsonObject {
                put("recipeYaml", Files.readString(Paths.get(recipePath)))
                params.forEach { (name, value) -> put("param.$name", value) }
            }
            val toolOptions = listOf("node", "language-server-package", "typescript-package").flatMap { name ->
                parsed.options[name]?.let { listOf("--$name", it) }.orEmpty()
            }
            return cmdTypeScript(listOf("refactor", root, "--language", recipe.language, "--operation", "recipe", "--arguments-json", arguments.toString()) +
                toolOptions + parsed.flags.filter { it in setOf("apply", "allow-workspace-local-toolchain") }.map { "--$it" })
        }
        cliOut().println("Recipe: ${recipe.name} (${recipe.id})\nMode  : ${if (dryRun) "preview" else "apply"}\n")
        val result = if (sdkHome == null) RecipeEngine().run(recipe, params, Paths.get(root), dryRun)
        else RecipeEngine(scanner = scanner).runWithJavaSdk(recipe, params, Paths.get(root), sdkHome, dryRun)
        result.stepPlans.forEach { step ->
            cliOut().println("Step [${step.stepType}]: ${step.message.ifBlank { step.plan?.summary ?: "ok" }}")
            step.plan?.warnings?.forEach { cliOut().println("  Warning: $it") }
        }
        return when (result) {
            is RecipeResult.Preview -> {
                cliOut().println("\n${PatchPreviewRenderer(Paths.get(root)).render(result.recipePlan)}")
                cliOut().println("${result.summary}\nUse --apply to apply.")
                0
            }
            is RecipeResult.Applied -> {
                cliOut().println("\n${result.summary}")
                if (sdkHome != null) result.transactionIds.forEach { cliOut().println("Transaction ID: $it") }
                0
            }
            is RecipeResult.Failed  -> { cliErr().println("Recipe failed: ${result.reason}"); 1 }
            is RecipeResult.NonManaged -> {
                cliOut().println(JavaMoveClassLexicalFallbackReviewJsonProjection.render(result.envelope))
                cliErr().println("Recipe stopped [evidence.insufficient]: lexical fallback review is non-managed.")
                1
            }
        }
    }

    private fun cmdCapabilities(): Int {
        cliOut().println(LanguageCapabilityProtocol.render(
            languageAdapters.descriptors() +
                TypeScriptAdapterDescriptors.descriptors(),
        ))
        return 0
    }

    private fun cmdCommands(args: List<String>): Int {
        val version = try {
            CliCommandCatalogueProjection.select(args)
        } catch (failure: IllegalArgumentException) {
            cliErr().println(failure.message)
            return 2
        }
        cliOut().println(CliCommandCatalogueProjection.render(version))
        return 0
    }

    // ── outline ───────────────────────────────────────────────────────────────

    private fun cmdOutline(args: List<String>): Int {
        val parsed = parseOptions(args)
        val filePath = parsed.positionals.firstOrNull()
            ?: run { cliErr().println("outline requires <file>"); return 2 }
        val path = Paths.get(filePath)
        if (!path.toFile().exists()) { cliErr().println("File not found: $filePath"); return 1 }
        val language = parsed.options["language"] ?: path.fileName.toString().substringAfterLast('.', "")
        val content = path.readText()
        val items = TreeSitterAdapter().outline(content, language)
        if (items.isEmpty()) { cliOut().println("No outline items found."); return 0 }
        items.forEach { item ->
            cliOut().println("${item.kind.name.padEnd(12)} ${item.name.padEnd(40)} line ${item.line + 1}")
        }
        return 0
    }

    // ── search ────────────────────────────────────────────────────────────────

    private fun cmdSearch(args: List<String>): Int {
        val parsed = parseOptions(args)
        val pattern = parsed.options["pattern"] ?: run { cliErr().println("search requires --pattern"); return 2 }
        val filePath = parsed.positionals.firstOrNull()
            ?: run { cliErr().println("search requires <file>"); return 2 }
        val path = Paths.get(filePath)
        if (!path.toFile().exists()) { cliErr().println("File not found: $filePath"); return 1 }
        val language = parsed.options["language"] ?: path.fileName.toString().substringAfterLast('.', "")
        val wholeWord = "whole-word" in parsed.flags
        val caseSensitive = "case-insensitive" !in parsed.flags
        val content = path.readText()
        val matches = GenericStructuralSearch.search(content, pattern, language, wholeWord, caseSensitive)
        if (matches.isEmpty()) { cliOut().println("No matches found."); return 0 }
        matches.forEach { m ->
            cliOut().println("${filePath}:${m.line + 1}:${m.character + 1}  ${m.text}")
        }
        return 0
    }

    // ── local-rename ──────────────────────────────────────────────────────────

    private fun cmdLocalRename(args: List<String>): Int {
        val parsed = parseOptions(args)
        val filePath = parsed.positionals.firstOrNull()
            ?: run { cliErr().println("local-rename requires <file>"); return 2 }
        val from = parsed.options["from"] ?: run { cliErr().println("local-rename requires --from"); return 2 }
        val to = parsed.options["to"] ?: run { cliErr().println("local-rename requires --to"); return 2 }
        val root = parsed.options["root"] ?: "."
        val path = Paths.get(filePath)
        if (!path.toFile().exists()) { cliErr().println("File not found: $filePath"); return 1 }

        // Build a minimal snapshot containing just the target file
        val rootPath = Paths.get(root).toAbsolutePath().normalize()
        val relPath = try { rootPath.relativize(path.toAbsolutePath().normalize()) } catch (_: Exception) { path }
        val language = path.fileName.toString().substringAfterLast('.', "")
        val snap = GenericProjectScanner().scan(rootPath).let { fullSnap ->
            if (fullSnap.files.any { it.path == relPath }) fullSnap
            else {
                val sf = org.refactorkit.core.SourceFile(relPath, path.readText(), language)
                fullSnap.copy(files = fullSnap.files + sf)
            }
        }
        val plan = GenericLocalRenamePlanner().preview(snap, relPath, from, to)
        cliOut().println(PatchPreviewRenderer(rootPath).render(plan))
        if (plan.status == PatchStatus.REFUSED) return 1
        if ("apply" in parsed.flags) return applyPlanAndLog(plan, snap, root)
        cliOut().println("Use --apply to apply this change.")
        return 0
    }

    // ── test-golden ───────────────────────────────────────────────────────────

    private fun cmdTestGolden(args: List<String>): Int {
        val parsed = parseOptions(args)
        val goldenDir = Paths.get(parsed.options["golden-dir"] ?: "testdata/golden")
        val filterName = parsed.positionals.firstOrNull()

        val cases = if (filterName != null) {
            val case = runCatching { GoldenTestLoader.loadNamed(filterName, goldenDir) }.getOrElse {
                cliErr().println("Golden case not found: $filterName in $goldenDir"); return 1
            }
            listOf(case)
        } else {
            GoldenTestLoader.discover(goldenDir)
        }

        if (cases.isEmpty()) { cliOut().println("No golden test cases found in $goldenDir"); return 0 }

        val cSelectors = listOf("clang", "clangd", "clang-format").map { parsed.options[it] }
        if (cSelectors.any { it != null } && cSelectors.any { it == null }) {
            cliErr().println("c.golden.toolchainUnavailable: supply --clang, --clangd and --clang-format together")
            return 2
        }
        val cToolchain = if (cSelectors.all { it != null }) CGoldenToolchainPaths(
            Paths.get(requireNotNull(cSelectors[0])), Paths.get(requireNotNull(cSelectors[1])), Paths.get(requireNotNull(cSelectors[2])),
        ) else null
        val runner = GoldenTestRunner(cToolchain = cToolchain)
        var passed = 0; var failed = 0
        cases.forEach { tc ->
            cliOut().print("  ${tc.name.padEnd(50)} ")
            val result = runner.run(tc)
            if (result.passed) {
                cliOut().println("PASS")
                result.cQualification?.let { qualification ->
                    cliOut().println("    C native compiler ${qualification.compilerVersion}; rollback verified=${qualification.rollbackVerified}")
                }
                passed++
            } else {
                cliOut().println("FAIL")
                result.errors.forEach { cliErr().println("    ✗ $it") }
                failed++
            }
        }
        cliOut().println("\n${cases.size} case(s): $passed passed, $failed failed")
        return if (failed > 0) 1 else 0
    }

    private fun printVersion() = cliOut().println("${RefactorKitVersion.NAME} ${RefactorKitVersion.VERSION} (API ${RefactorKitVersion.API_VERSION})")

    private fun printHelp() = cliOut().println("""
        RefactorKit ${RefactorKitVersion.VERSION}  deterministic refactoring engine

        Output is limited to ${String.format(java.util.Locale.ROOT, "%,d", org.refactorkit.core.ProtocolLimits.MAX_CLI_OUTPUT_BYTES)} UTF-8 bytes across stdout and stderr per invocation.
        If exceeded, all command output is discarded and cli.outputLimitExceeded is written to stderr.

        Usage:
          refactorkit --help
          refactorkit --version
          refactorkit capabilities
          refactorkit commands --json [--schema-version 1]
          refactorkit scan              <path>
          refactorkit dependency-cycles [<path>] --provider <id> [--expected-snapshot-hash <hash>]
          refactorkit index             [<path>] [--json]
          refactorkit intelligence search [<path>] [--kind workspace-symbols|document-symbols|completion|hover|signature-help] [--query <text>] [--language <id>] [--file <relative-path>] [--limit <n>] [--json]
          refactorkit symbols           <path>
          refactorkit diagnostics       <path>
          refactorkit references        --symbol <fqcn>  [<path>]
          refactorkit definition        --symbol <fqcn>  [<path>]
          refactorkit rename            --symbol <fqcn> --to <name>               [--apply] [<path>]
          refactorkit rename-member     --symbol <FQN#member> --to <newName>      [--apply] [<path>]
          refactorkit extract-method    --file <path> --start-line <n> --end-line <n> --method-name <name> [--apply] [--root <path>]
          refactorkit change-signature  --symbol <FQN#method> --old-name <param> --new-name <param> [--apply] [<path>]
          refactorkit change-signature  --operation add-parameter --symbol <FQN#method> --type <javaType> --name <param> --default <expr> [--apply] [<path>]
          refactorkit change-signature  --operation change-parameter-type --symbol <FQN#method> --name <param> --type <javaType> [--apply] [<path>]
          refactorkit change-signature  --operation add-parameter --symbol <FQN#method> --type <javaType> --name <param> --default <expression> [--include-hierarchy --accept-external-consumer-risk] [--apply] [<path>]
          refactorkit change-signature  --operation reorder-parameters --symbol <FQN#method> --order <param1,param2,...> [--apply] [<path>]
          refactorkit change-signature  --operation remove-parameter --symbol <FQN#method> --name <param> [--apply] [<path>]
          refactorkit move-class        --symbol <fqcn> --to-package <pkg>        [--apply] [<path>]
          refactorkit organize-imports  <file...>                               [--apply] [--root <path>]
          refactorkit format-file       <file>                                  [--apply] [--root <path>]
          refactorkit cleanup-file      <file> [--preview|--apply] [--root <path>] [--expected-snapshot-hash <sha256>]
                                             [--formatter-profile <relative.xml> --formatter-profile-name <name>]
                                             [--formatter-profile-sha256 <sha256>]
          refactorkit safe-delete       --symbol <fqcn>                        [--apply] [--force] [<path>]
          refactorkit patch recover     [--root <path>]
          refactorkit patch rollback    <transaction-id> [--force]              [--root <path>] [--jdk-home <path>]
          refactorkit java symbols      <path>                                  (alias for symbols)
          refactorkit java diagnostics  <path>                                  (alias for diagnostics)
          refactorkit java import-class --target-package <pkg> (--stdin|--file <path>) [--apply] [<root>]
          refactorkit java move-source-root --from <root> --to <root> [--root <path>] [--apply]
          refactorkit java create-module --module-name <name> --parent-pom <pom> [--root <path>] [--apply]
          refactorkit java move-across-maven-modules --from <root> --to <root> [--dependency-pom <pom> --source-group-id <id> --source-artifact-id <id> --source-version <v> --destination-group-id <id> --destination-artifact-id <id> --destination-version <v>] [--root <path>] [--apply]
          refactorkit java rename-module --old-module-dir <dir> --new-module-dir <dir> [--new-artifact-id <id>] [--root <path>] [--apply]
          refactorkit typescript <search|definition|references|diagnostics|diagnostics-v2|rename|refactorings> <root> --node <path> --language-server-package <dir> --typescript-package <dir> [--language typescript|javascript] [--request-id <id>] [--apply]
          refactorkit typescript refactor <root> --operation <id> [--arguments-json <object>] --node <path> --language-server-package <dir> --typescript-package <dir> [--language typescript|javascript] [--apply]
          refactorkit kotlin diagnostics <root> --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>] [--request-id <id>]
          refactorkit kotlin symbols <root> --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>] [--query <text>] [--file <workspace-relative.kt>]
          refactorkit kotlin definition <root> --symbol <opaque-id> --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>]
          refactorkit kotlin definition <root> --file <relative.kt> --line <zero-based> --character <zero-based> --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>]
          refactorkit kotlin references <root> --file <relative.kt> --line <zero-based> --character <zero-based> [--exclude-declaration] --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>]
          refactorkit kotlin rename <root> --symbol <jvm-symbol-id> --to <new-name> [--accept-external-consumer-risk] [--apply] --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>]
          refactorkit kotlin move-declaration <root> --symbol <jvm-symbol-id> --to-package <package> --accept-external-consumer-risk [--apply] --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>]
          refactorkit kotlin organize-imports <root> --file <relative.kt> [--apply] --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>]
          refactorkit kotlin change-signature <root> --symbol <kotlin-jvm-callable-id> --old-name <parameter> --new-name <parameter> --accept-external-consumer-risk [--apply] --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>]
          refactorkit kotlin change-signature <root> --operation add-parameter --symbol <java-jvm-method-id> --type <javaType> --name <parameter> --default <expr> --accept-external-consumer-risk [--apply] --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>]
          refactorkit kotlin extract-method <root> --file <path.kt> --start-line <one-based> --end-line <one-based> --method-name <name> [--apply] --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>]
          refactorkit kotlin inline-method <root> --symbol <kotlin-jvm-callable-id> [--apply] --jdk-home <dir> --compiler-jar <jar> [--compiler-classpath <paths>]
          refactorkit c symbols <root> [--query <text>] [--limit <n>] [--expected-snapshot-hash <sha256>] --clang <exe> --clangd <exe> --clang-format <exe>
          refactorkit c definition <root> --symbol <c-decl:id> [--expected-snapshot-hash <sha256>] --clang <exe> --clangd <exe> --clang-format <exe>
          refactorkit c references <root> --symbol <c-decl:id> [--include-declaration] [--limit <n>] [--expected-snapshot-hash <sha256>] --clang <exe> --clangd <exe> --clang-format <exe>
          refactorkit c rename <root> --symbol <name> --to <name> --file <path> --line <n> --character <n> [--read-only-sdks <json-array>] [--apply] --clang <exe> --clangd <exe> --clang-format <exe>
          refactorkit c format <root> --file <path.c> [--ranges <start:end[,start:end...]> | --start-line <n> --end-line <n>] [--apply] --clang <exe> --clangd <exe> --clang-format <exe>
          refactorkit c rename-prefix <root> --mapping <old=new[,old=new...]> [--apply] --clang <exe> --clangd <exe> --clang-format <exe>
          refactorkit c change-signature <root> --operation reorder-parameters --file <path.c> --symbol <function> --order <original-indices> [--apply] --clang <exe> --clangd <exe> --clang-format <exe>
          refactorkit c change-signature <root> --operation add-parameter --file <path.c> --symbol <function> --name <parameter> --position <ordinal> --argument-expression <expr> [--apply] --clang <exe> --clangd <exe> --clang-format <exe>
          refactorkit c extract <root> --file <path.c> --start-line <zero-based-line> --start-char <UTF-16-column> --end-line <zero-based-line> --end-char <UTF-16-column> [--temp-name <name>] [--operation extract-expression] [--apply] --clang <exe> --clangd <exe> --clang-format <exe>
          refactorkit c extract <root> --operation extract-statements --file <path.c> --symbol <function> --helper-name <name> --start-byte <offset> --end-byte <exclusive-offset> [--apply] --clang <exe> --clangd <exe> --clang-format <exe>
          refactorkit recipe run        <recipe.yml> [--param.<name> <value>]   [--apply] [--root <path>] [--jdk-home <path>]
          refactorkit outline           <file>                                  [--language <lang>]
          refactorkit search            <file> --pattern <pattern>              [--language <lang>] [--whole-word] [--case-insensitive]
          refactorkit local-rename      <file> --from <name> --to <name>       [--apply] [--root <path>]
          refactorkit test-golden       [<case-name>]                          [--golden-dir <path>]
            C goldens require --clang <exe> --clangd <exe> --clang-format <exe> and an explicit fixture compilation database
    """.trimIndent())
}
