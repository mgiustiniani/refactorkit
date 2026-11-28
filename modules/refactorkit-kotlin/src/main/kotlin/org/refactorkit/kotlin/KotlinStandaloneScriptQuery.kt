package org.refactorkit.kotlin

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.ImmutableEditorOverlayDocument
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticWorkspaceOverlay
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdits
import org.refactorkit.kotlin.bridge.KotlinStandaloneScriptBridgeMain
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.jar.JarFile

/** Read authority for an explicitly requested standard script with no custom scripting host. */
object KotlinStandaloneScriptQuery {
    const val METHOD = "kotlin.script.query"
    const val HOST = "standalone"
    const val ANALYSIS_MODE = "k2-psi-frontend-only"
    private const val MAX_SOURCE_BYTES = 256 * 1024
    private val digestPattern = Regex("[0-9a-f]{64}")
    private val diagnosticCode = Regex("[A-Z][A-Z_0-9]{0,127}")
    private val permittedToolchainJars = setOf(
        "kotlin-compiler-embeddable-2.0.21.jar", "kotlin-stdlib-2.0.21.jar",
        "kotlin-script-runtime-2.0.21.jar", "kotlin-reflect-1.6.10.jar", "kotlin-daemon-embeddable-2.0.21.jar",
        "trove4j-1.0.20200330.jar", "kotlinx-coroutines-core-jvm-1.6.4.jar", "annotations-13.0.jar",
    )

    enum class Kind(val wire: String, val needsPosition: Boolean = false) {
        DIAGNOSTICS("diagnostics"), DEFINITION("definition", true), OUTLINE("outline"), HOVER("hover", true),
        COMPLETION("completion", true), SIGNATURE_HELP("signatureHelp", true), REFERENCES("references", true),
        CALL_HIERARCHY("callHierarchy", true);

        val isCallAssist: Boolean get() = this == COMPLETION || this == SIGNATURE_HELP
        val isCallSearch: Boolean get() = this == REFERENCES || this == CALL_HIERARCHY
    }

    data class OutlineSymbol(val name: String, val kind: String, val range: SourceRange)
    data class Hover(val text: String, val range: SourceRange)
    data class Completion(val label: String, val detail: String, val insertText: String, val replacementRange: SourceRange)
    data class ParameterLabel(val start: Int, val end: Int)
    data class Signature(val label: String, val parameters: List<ParameterLabel>, val activeParameter: Int?)

    enum class Direction(val wire: String) { INCOMING("incoming"), OUTGOING("outgoing") }
    data class CallSearchOptions(val includeDeclaration: Boolean = true, val limit: Int = 100, val direction: Direction? = null)
    data class References(val locations: List<SourceLocation>, val total: Int)
    data class ScriptFunction(val name: String, val location: SourceLocation)
    data class CallGroup(val method: ScriptFunction, val callSites: List<SourceLocation>)
    data class CallHierarchy(val root: ScriptFunction, val groups: List<CallGroup>, val total: Int)
    private data class CallEdge(val caller: SourceRange, val callee: SourceRange, val site: SourceRange)
    private val sourceOrder = compareBy<SourceRange>({ it.start.line }, { it.start.character }, { it.end.line }, { it.end.character })

    data class Request(
        val kind: Kind,
        val host: String,
        val path: Path,
        val expectedSnapshotHash: String,
        val contentSha256: String,
        val toolchain: KotlinToolchainRequest,
        val position: SourcePosition? = null,
        val draft: Draft? = null,
        val callSearch: CallSearchOptions = CallSearchOptions(),
    )

    data class Draft(
        val document: ImmutableEditorOverlayDocument,
        val expectedVersion: Long,
        val expectedSha256: String,
        val expectedOverlayHash: String,
    )

    data class DraftAuthority(val version: Long, val contentSha256: String, val overlayHash: String)

    data class ScriptDiagnostic(
        val code: String,
        val severity: Diagnostic.Severity,
        val message: String,
        val range: SourceRange?,
    )

    sealed interface Result {
        data class Ready(
            val scriptContextHash: String,
            val diagnostics: List<ScriptDiagnostic>,
            val definition: SourceLocation?,
            val draftAuthority: DraftAuthority? = null,
            val symbols: List<OutlineSymbol> = emptyList(),
            val truncated: Boolean = false,
            val hover: Hover? = null,
            val completions: List<Completion> = emptyList(),
            val signature: Signature? = null,
            val references: References? = null,
            val callHierarchy: CallHierarchy? = null,
        ) : Result
        data class Refused(val code: String, val message: String) : Result
    }

    fun read(snapshot: ProjectSnapshot, request: Request, cancellation: SemanticCancellationToken): Result {
        if (cancellation.isCancellationRequested()) return cancelled()
        if (!digestPattern.matches(request.expectedSnapshotHash) || !digestPattern.matches(request.contentSha256) ||
            snapshot.hash != request.expectedSnapshotHash
        ) return stale()
        val name = request.path.fileName?.toString().orEmpty()
        if (name.endsWith(".gradle.kts") || request.host.startsWith("gradle")) return Result.Refused(
            "kotlin.scriptGradleDslUnsupported", "Gradle Kotlin DSL requires its own evaluated host model",
        )
        if (request.host != HOST || !name.endsWith(".kts") || name.endsWith(".main.kts")) return Result.Refused(
            "kotlin.scriptHostUnsupported", "The standard standalone Kotlin script host is required",
        )
        val source = snapshot.trackedFiles.singleOrNull {
            it.path.normalize() == request.path && it.languageId in setOf("kotlin", "java-safe-delete-text")
        } ?: return stale()
        val saved = source.content.toByteArray(Charsets.UTF_8)
        if (saved.size > MAX_SOURCE_BYTES) return evidenceLimit()
        if (hash(saved) != request.contentSha256 || !matchesDisk(snapshot, request)) return stale()
        val draft = request.draft
        val content = draft?.document?.content ?: source.content
        val draftAuthority = draft?.let {
            val document = it.document
            if (document.path != request.path || '\u0000' in content) return Result.Refused(
                "kotlin.scriptOverlayScopeUnsupported", "The standalone script overlay must contain only the selected path",
            )
            if (content.length > MAX_SOURCE_BYTES) return evidenceLimit()
            val bytes = content.toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_SOURCE_BYTES) return evidenceLimit()
            val contentHash = hash(bytes)
            val overlayHash = ImmutableEditorOverlay.computeHash(listOf(document))
            if (document.version != it.expectedVersion || contentHash != it.expectedSha256 || overlayHash != it.expectedOverlayHash) {
                return Result.Refused("kotlin.scriptOverlayStale", "The standalone script buffer authority is stale")
            }
            DraftAuthority(document.version, contentHash, overlayHash)
        }

        // Kotlin PSI uses LF offsets. Saved authority continues to bind the original bytes.
        val logicalText = content.replace("\r\n", "\n")
        if ('\r' in logicalText || logicalText.startsWith('\uFEFF')) return unavailable()
        val selected = if (request.kind.needsPosition) {
            val position = request.position ?: return bindingUnavailable(request.kind)
            runCatching { TextEdits.offsetOf(logicalText, position) }.getOrNull() ?: return bindingUnavailable(request.kind)
        } else null

        val discovery = KotlinToolchainDiscoverer().discover(request.toolchain) as? KotlinToolchainDiscovery.Available
            ?: return toolchainUnavailable()
        val toolchain = discovery.toolchain
        if (!qualifiedCompilerClasspath(toolchain)) return toolchainUnavailable()
        val stdlib = compilerJar(toolchain, "kotlin-stdlib-2.0.21.jar") ?: return toolchainUnavailable()
        val scriptRuntime = compilerJar(toolchain, "kotlin-script-runtime-2.0.21.jar") ?: return toolchainUnavailable()
        val jdkModules = toolchain.jdkHome.resolve("lib/modules")
        val modulesHash = platformHash(jdkModules) ?: return toolchainUnavailable()
        val context = listOf("standalone-kotlin-script-v1", ANALYSIS_MODE, request.path.joinToString("/"),
            request.contentSha256, toolchain.provenance.projectionHash, modulesHash)
        val semanticAuthority = draftAuthority?.let {
            listOf("immutable-editor-overlay", snapshot.hash, it.overlayHash)
        }.orEmpty()
        val contextHash = hash((context + semanticAuthority).joinToString("\u0000").toByteArray(Charsets.UTF_8))
        if (cancellation.isCancellationRequested()) return cancelled()

        val result = try {
            SemanticWorkspaceOverlay.create(snapshot.copy(files = listOf(source.copy(content = content, languageId = "kotlin")), auxiliaryFiles = emptyList()), 1,
                MAX_SOURCE_BYTES.toLong()).use { overlay ->
                val file = overlay.toOverlayPath(request.path) ?: return unavailable()
                val compiler = KotlinCompilerDiagnostics(toolchain, KotlinCompilerDiagnostics.REQUEST_TIMEOUT_MILLIS,
                    KotlinStandaloneScriptBridgeMain::class.java)
                val arguments = listOf(file, toolchain.jdkHome, stdlib, scriptRuntime).map(Path::toString) + request.kind.wire
                val payload = compiler.standaloneScriptWorker(contextHash, overlay,
                    if (request.kind.isCallAssist) arguments + requireNotNull(selected).toString() else arguments, cancellation)
                if (cancellation.isCancellationRequested()) return cancelled()
                if (payload == null || overlay.verifySourcesUnchanged().isNotEmpty()) return unavailable()
                parse(payload, contextHash, logicalText, request, selected)
            }
        } catch (_: IOException) {
            return unavailable()
        } catch (_: IllegalArgumentException) {
            return unavailable()
        }
        if (!matchesDisk(snapshot, request)) return stale()
        if (platformHash(jdkModules) != modulesHash) return toolchainUnavailable()
        return if (result is Result.Ready) result.copy(draftAuthority = draftAuthority) else result
    }

    private fun parse(
        payload: String,
        contextHash: String,
        text: String,
        request: Request,
        selected: Int?,
    ): Result {
        val lines = payload.lineSequence().filter(String::isNotEmpty).toList()
        when (lines.firstOrNull()) {
            "REFUSED\tkotlin.scriptDirectiveUnsupported" -> return Result.Refused(
                "kotlin.scriptDirectiveUnsupported", "File-level scripting directives require a qualified script host",
            )
            "REFUSED\tkotlin.scriptEvidenceLimit" -> return evidenceLimit()
            "REFUSED\tkotlin.scriptCompletionUnavailable" -> return bindingUnavailable(Kind.COMPLETION)
            "REFUSED\tkotlin.scriptSignatureHelpUnavailable" -> return bindingUnavailable(Kind.SIGNATURE_HELP)
            "READY\t$contextHash" -> Unit
            else -> return unavailable()
        }
        if (request.kind.isCallAssist) {
            return parseCallAssist(lines.drop(1), contextHash, text, request.kind, requireNotNull(selected))
        }
        val diagnostics = mutableListOf<ScriptDiagnostic>()
        val destinations = mutableSetOf<SourceLocation>()
        val declarations = mutableSetOf<SourceRange>()
        val calls = mutableMapOf<SourceRange, MutableSet<SourceRange>>()
        val edges = mutableSetOf<CallEdge>()
        val symbols = mutableListOf<OutlineSymbol>()
        val hovers = mutableSetOf<Pair<SourceRange, Hover>>()
        var truncated = false
        for (row in lines.drop(1)) {
            val fields = row.split('\t')
            when {
                fields.size == 6 && fields[0] == "D" -> {
                    val code = fields[1].takeIf(diagnosticCode::matches) ?: return unavailable()
                    val severity = Diagnostic.Severity.entries.singleOrNull { it.name == fields[2] } ?: return unavailable()
                    val message = runCatching { Base64.getDecoder().decode(fields[5]).toString(Charsets.UTF_8) }
                        .getOrNull()?.takeIf { it.length <= KotlinCompilerDiagnostics.MAX_MESSAGE_CHARS } ?: return unavailable()
                    val range = if (fields[3] == "-1" && fields[4] == "-1") null
                        else range(text, fields[3], fields[4]) ?: return unavailable()
                    diagnostics += ScriptDiagnostic(code, severity, message, range)
                }
                fields.size == 5 && fields[0] == "B" && request.kind == Kind.DEFINITION && selected != null -> {
                    val use = range(text, fields[1], fields[2]) ?: return unavailable()
                    val declaration = range(text, fields[3], fields[4]) ?: return unavailable()
                    val start = TextEdits.offsetOf(text, use.start)
                    val end = TextEdits.offsetOf(text, use.end)
                    if (start == end || declaration.start == declaration.end) return unavailable()
                    if (selected in start until end) destinations += SourceLocation(request.path, declaration)
                }
                fields.size == 3 && fields[0] == "N" && request.kind.isCallSearch -> {
                    val declaration = range(text, fields[1], fields[2]) ?: return unavailable()
                    if (declaration.start == declaration.end) return unavailable()
                    declarations += declaration
                }
                fields[0] == "B" && request.kind.isCallSearch &&
                    (fields.size == 5 || fields.size == 7 && request.kind == Kind.CALL_HIERARCHY) -> {
                    val use = range(text, fields[1], fields[2]) ?: return unavailable()
                    val declaration = range(text, fields[3], fields[4]) ?: return unavailable()
                    if (use.start == use.end || declaration.start == declaration.end) return unavailable()
                    calls.getOrPut(declaration, ::mutableSetOf) += use
                    if (fields.size == 7) {
                        val caller = range(text, fields[5], fields[6]) ?: return unavailable()
                        edges += CallEdge(caller, declaration, use)
                    }
                }
                fields.size == 6 && fields[0] == "H" && request.kind == Kind.HOVER && selected != null -> {
                    val use = range(text, fields[1], fields[2]) ?: return unavailable()
                    val declaration = range(text, fields[3], fields[4]) ?: return unavailable()
                    val start = fields[1].toInt()
                    val end = fields[2].toInt()
                    if (start == end || declaration.start == declaration.end) return unavailable()
                    if (selected in start until end) {
                        val signature = runCatching { Base64.getDecoder().decode(fields[5]).toString(Charsets.UTF_8) }
                            .getOrNull()?.takeIf { it.isNotBlank() && it.length <= KotlinCompilerDiagnostics.MAX_MESSAGE_CHARS }
                            ?: return unavailable()
                        hovers += declaration to Hover(signature, use)
                    }
                }
                fields.size == 4 && fields[0] == "S" && request.kind == Kind.OUTLINE && !truncated -> {
                    val kind = fields[1].takeIf { it == "function" || it == "property" } ?: return unavailable()
                    val symbolRange = range(text, fields[2], fields[3]) ?: return unavailable()
                    val name = text.substring(fields[2].toInt(), fields[3].toInt()).takeIf(String::isNotEmpty)
                        ?: return unavailable()
                    symbols += OutlineSymbol(name, kind, symbolRange)
                }
                row == "T" && request.kind == Kind.OUTLINE && !truncated -> truncated = true
                else -> return unavailable()
            }
        }
        if (request.kind == Kind.OUTLINE) {
            if (diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return Result.Refused(
                "kotlin.scriptOutlineUnavailable", "The standalone script has frontend errors",
            )
            return Result.Ready(contextHash, emptyList(), null, symbols = symbols, truncated = truncated)
        }
        if (request.kind.isCallSearch) {
            if (diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return bindingUnavailable(request.kind)
            if (!declarations.containsAll(calls.keys) || edges.any { it.caller !in declarations }) return unavailable()
            val cursor = requireNotNull(selected)
            fun SourceRange.containsCursor() = cursor in
                TextEdits.offsetOf(text, start) until TextEdits.offsetOf(text, end)
            val declaration = declarations.singleOrNull { candidate ->
                candidate.containsCursor() || calls[candidate].orEmpty().any { it.containsCursor() }
            } ?: return bindingUnavailable(request.kind)
            if (request.kind == Kind.CALL_HIERARCHY) return buildCallHierarchy(contextHash, text, request, declaration, edges)
            val ranges = calls[declaration].orEmpty().toMutableSet()
            if (request.callSearch.includeDeclaration) ranges += declaration
            val listed = ranges.sortedWith(sourceOrder).take(request.callSearch.limit).map { SourceLocation(request.path, it) }
            return Result.Ready(contextHash, emptyList(), null, references = References(listed, ranges.size))
        }
        if (request.kind == Kind.HOVER) {
            if (diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return bindingUnavailable(request.kind)
            return Result.Ready(contextHash, emptyList(), null, hover = hovers.singleOrNull()?.second
                ?: return bindingUnavailable(request.kind))
        }
        if (selected == null) return Result.Ready(contextHash, diagnostics.distinct(), null)
        if (diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return definitionUnavailable()
        val definition = destinations.singleOrNull() ?: return definitionUnavailable()
        return Result.Ready(contextHash, emptyList(), definition)
    }

    private fun buildCallHierarchy(
        contextHash: String,
        text: String,
        request: Request,
        declaration: SourceRange,
        edges: Set<CallEdge>,
    ): Result {
        val direction = request.callSearch.direction ?: return bindingUnavailable(request.kind)
        val groups = when (direction) {
            Direction.INCOMING -> edges.filter { it.callee == declaration }.groupBy(CallEdge::caller)
            Direction.OUTGOING -> edges.filter { it.caller == declaration }.groupBy(CallEdge::callee)
        }
        fun function(range: SourceRange): ScriptFunction {
            val name = text.substring(TextEdits.offsetOf(text, range.start), TextEdits.offsetOf(text, range.end))
            return ScriptFunction(name.removeSurrounding("`"), SourceLocation(request.path, range))
        }
        val items = groups.keys.sortedWith(sourceOrder).take(request.callSearch.limit).map { target ->
            val sites = groups.getValue(target).map(CallEdge::site).distinct().sortedWith(sourceOrder)
                .map { SourceLocation(request.path, it) }
            CallGroup(function(target), sites)
        }
        return Result.Ready(contextHash, emptyList(), null, callHierarchy = CallHierarchy(function(declaration), items, groups.size))
    }

    private fun parseCallAssist(rows: List<String>, contextHash: String, text: String, kind: Kind, selected: Int): Result {
        if (kind == Kind.COMPLETION) {
            if (rows.size > 8) return unavailable()
            val items = rows.map { row ->
                val fields = row.split('\t')
                if (fields.size != 6 || fields[0] != "C" || fields[2].toIntOrNull() != selected) return unavailable()
                val replacement = range(text, fields[1], fields[2]) ?: return unavailable()
                val prefix = text.substring(fields[1].toInt(), selected)
                val name = fields[3]
                val insertion = fields[5]
                if (prefix.isEmpty() || !name.startsWith(prefix) || insertion != name && insertion != "$name()") return unavailable()
                val detail = decodeLabel(fields[4]) ?: return unavailable()
                Completion(name, detail, insertion, replacement)
            }
            if (items.distinctBy(Completion::label).size != items.size) return unavailable()
            return Result.Ready(contextHash, emptyList(), null, completions = items)
        }
        val fields = rows.singleOrNull()?.split('\t') ?: return unavailable()
        if (fields.size !in 3..131 || fields[0] != "P" || fields.size % 2 != 1) return unavailable()
        val active = fields[1].toIntOrNull() ?: return unavailable()
        val label = decodeLabel(fields[2]) ?: return unavailable()
        val parameters = fields.drop(3).chunked(2).map { (first, second) ->
            val start = first.toIntOrNull()?.takeIf { it in 0 until label.length } ?: return unavailable()
            val end = second.toIntOrNull()?.takeIf { it in (start + 1)..label.length } ?: return unavailable()
            ParameterLabel(start, end)
        }
        if (parameters.zipWithNext().any { (left, right) -> left.end >= right.start } ||
            (if (parameters.isEmpty()) active != -1 else active !in parameters.indices)
        ) return unavailable()
        return Result.Ready(contextHash, emptyList(), null, signature = Signature(label, parameters, active.takeIf { it >= 0 }))
    }

    private fun decodeLabel(value: String): String? = runCatching { Base64.getDecoder().decode(value).toString(Charsets.UTF_8) }
        .getOrNull()?.takeIf { it.isNotBlank() && it.length <= KotlinCompilerDiagnostics.MAX_MESSAGE_CHARS }

    private fun range(text: String, start: String, end: String): SourceRange? {
        val from = start.toIntOrNull()?.takeIf { it in 0..text.length } ?: return null
        val to = end.toIntOrNull()?.takeIf { it in from..text.length } ?: return null
        return TextEdits.rangeForOffset(text, from, to - from)
    }

    private fun matchesDisk(snapshot: ProjectSnapshot, request: Request): Boolean = runCatching {
        val root = snapshot.workspace.root.toRealPath()
        val file = root.resolve(request.path).normalize()
        Files.isRegularFile(file, NOFOLLOW_LINKS) && file.startsWith(root) && file.toRealPath() == file &&
            Files.newInputStream(file, NOFOLLOW_LINKS).use {
                val bytes = it.readNBytes(MAX_SOURCE_BYTES + 1)
                bytes.size <= MAX_SOURCE_BYTES && hash(bytes) == request.contentSha256
            }
    }.getOrDefault(false)

    private fun compilerJar(toolchain: KotlinSemanticToolchain, name: String): Path? =
        toolchain.compilerClasspath.singleOrNull { it.fileName.toString() == name }

    private fun qualifiedCompilerClasspath(toolchain: KotlinSemanticToolchain): Boolean = runCatching {
        toolchain.compilerJar.fileName.toString() == "kotlin-compiler-embeddable-2.0.21.jar" &&
            toolchain.compilerClasspath.map { it.fileName.toString() }.let { names ->
                names.all { it in permittedToolchainJars } && names.distinct().size == names.size
            } && toolchain.compilerClasspath.all { path ->
                JarFile(path.toFile(), false).use { it.manifest?.mainAttributes?.getValue("Class-Path").isNullOrBlank() }
            }
    }.getOrDefault(false)

    private fun platformHash(path: Path): String? = runCatching {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || path.toRealPath() != path) return null
        val size = Files.size(path)
        if (size !in 1..(512L * 1024 * 1024)) return null
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > size) return null
                digest.update(buffer, 0, count)
            }
            if (total != size) return null
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun stale() = Result.Refused("kotlin.scriptAuthorityStale", "The saved Kotlin script authority is stale")
    private fun cancelled() = Result.Refused("intelligence.cancelled", "The Kotlin script query was cancelled")
    private fun unavailable() = Result.Refused("kotlin.scriptAnalysisUnavailable", "Standalone Kotlin script analysis is unavailable")
    private fun evidenceLimit() = Result.Refused("kotlin.scriptEvidenceLimit", "Standalone Kotlin script evidence exceeded its limit")
    private fun toolchainUnavailable() = Result.Refused("kotlin.scriptToolchainUnavailable", "The explicit standalone Kotlin compiler toolchain is unavailable")
    private fun bindingUnavailable(kind: Kind) = when (kind) {
        Kind.HOVER -> Result.Refused("kotlin.scriptHoverUnavailable", "No unique local binding was proven for this script position")
        Kind.COMPLETION -> Result.Refused("kotlin.scriptCompletionUnavailable", "No qualified local function prefix was found at this position")
        Kind.SIGNATURE_HELP -> Result.Refused("kotlin.scriptSignatureHelpUnavailable", "No unique local positional call was proven at this position")
        Kind.REFERENCES -> Result.Refused("kotlin.scriptReferencesUnavailable", "No unique local script function was proven at this position")
        Kind.CALL_HIERARCHY -> Result.Refused("kotlin.scriptCallHierarchyUnavailable", "No unique local script function was proven at this position")
        else -> definitionUnavailable()
    }
    private fun definitionUnavailable() = Result.Refused("kotlin.scriptDefinitionUnavailable", "No unique local declaration was proven for this script position")
}
