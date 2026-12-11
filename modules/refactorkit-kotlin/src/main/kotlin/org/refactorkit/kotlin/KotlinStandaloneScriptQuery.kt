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
    const val GRADLE_DSL_HOST = "gradle-kotlin-dsl"
    const val FORMAT_CAPABILITY = "editorBufferFormat"
    const val FORMAT_ANALYSIS_MODE = "ktlint-kotlin-syntax"
    const val SYNTAX_ANALYSIS_MODE = "kotlin-psi-syntax-only"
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
        CALL_HIERARCHY("callHierarchy", true), IMPLEMENTATIONS("implementations", true), TYPE_HIERARCHY("typeHierarchy", true),
        FORMAT("format"), PARAMETER_HINTS("parameterHints");

        val isCallAssist: Boolean get() = this == COMPLETION || this == SIGNATURE_HELP
        val isCallSearch: Boolean get() = this == REFERENCES || this == CALL_HIERARCHY
        val isTypeNavigation: Boolean get() = this == IMPLEMENTATIONS || this == TYPE_HIERARCHY
    }

    data class KotlinParameterHint(val name: String, val position: SourcePosition)

    data class OutlineSymbol(val name: String, val kind: String, val range: SourceRange, val containerRange: SourceRange?)
    data class Hover(val text: String, val range: SourceRange)
    data class Completion(val label: String, val detail: String, val insertText: String, val replacementRange: SourceRange, val symbolKind: String)
    data class ParameterLabel(val start: Int, val end: Int)
    data class Signature(val label: String, val parameters: List<ParameterLabel>, val activeParameter: Int?)

    enum class Direction(val wire: String) { INCOMING("incoming"), OUTGOING("outgoing") }
    enum class TypeDirection(val wire: String) { SUPERTYPES("supertypes"), SUBTYPES("subtypes"), BOTH("both") }
    data class SearchOptions(
        val includeDeclaration: Boolean = true,
        val limit: Int = 100,
        val direction: Direction? = null,
        val typeDirection: TypeDirection = TypeDirection.BOTH,
    )
    enum class ReferenceCoverage(val wire: String) {
        DIRECT_CALLS("same-script-kotlin-direct-calls"),
        PROPERTY_ACCESSES("same-script-kotlin-property-accesses"),
        PARAMETER_REFERENCES("same-script-kotlin-parameter-references"),
        TYPE_REFERENCES("same-script-kotlin-type-references"),
    }
    data class References(
        val locations: List<SourceLocation>,
        val callableReferences: Set<SourceRange>,
        val total: Int,
        val coverage: ReferenceCoverage,
    )
    data class ScriptSymbol(val name: String, val location: SourceLocation)
    data class CallGroup(val method: ScriptSymbol, val callSites: List<SourceLocation>)
    data class CallHierarchy(val root: ScriptSymbol, val groups: List<CallGroup>, val total: Int)
    data class TypeItem(val relation: String, val symbol: ScriptSymbol)
    data class TypeNavigation(val root: ScriptSymbol, val items: List<TypeItem>, val total: Int)
    private enum class TypeShape(val wire: String, val declarationKind: String, val concrete: Boolean = false) {
        INTERFACE("interface", "interface"), CONCRETE("concrete", "class", true),
        ABSTRACT("abstract", "class"), OBJECT("object", "object", true),
    }
    private data class TypeEdge(val child: SourceRange, val parent: SourceRange, val use: SourceRange)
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
        val search: SearchOptions = SearchOptions(),
        val includeTypes: Boolean = false,
        val includeNestedTypes: Boolean = false,
        val includeOverloads: Boolean = false,
        val parameterHintLines: IntRange? = null,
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
            val signatures: List<Signature> = emptyList(),
            val references: References? = null,
            val callHierarchy: CallHierarchy? = null,
            val typeNavigation: TypeNavigation? = null,
            val definitionTargetKind: String? = null,
            val formattedText: String? = null,
            val parameterHints: List<KotlinParameterHint> = emptyList(),
            val inferredTypeHints: List<KotlinInferredTypeHint> = emptyList(),
        ) : Result
        data class Refused(val code: String, val message: String) : Result
    }

    sealed interface FormatOutcome {
        data class Verified(val text: String, val provenanceHash: String) : FormatOutcome
        data class Refused(val code: String, val message: String) : FormatOutcome
    }

    fun read(
        snapshot: ProjectSnapshot,
        request: Request,
        cancellation: SemanticCancellationToken,
        format: ((String, KotlinSemanticToolchain) -> FormatOutcome)? = null,
    ): Result {
        if (cancellation.isCancellationRequested()) return cancelled()
        if (!digestPattern.matches(request.expectedSnapshotHash) || !digestPattern.matches(request.contentSha256) ||
            snapshot.hash != request.expectedSnapshotHash
        ) return stale()
        val name = request.path.fileName?.toString().orEmpty()
        val formatting = request.kind == Kind.FORMAT && format != null && request.draft != null
        val gradle = name.endsWith(".gradle.kts")
        val gradleHost = gradle && request.host == GRADLE_DSL_HOST
        val gradleDiagnostics = gradleHost && request.kind == Kind.DIAGNOSTICS
        val supportedGradleQuery = gradleDiagnostics || (gradleHost && formatting)
        if (!supportedGradleQuery && (gradle || request.host.startsWith("gradle"))) return Result.Refused(
            "kotlin.scriptGradleDslUnsupported", "Gradle Kotlin DSL requires its own evaluated host model",
        )
        if ((!supportedGradleQuery && request.host != HOST) || !name.endsWith(".kts") || name.endsWith(".main.kts")) return Result.Refused(
            "kotlin.scriptHostUnsupported", "The standard standalone Kotlin script host is required",
        )
        if (request.kind == Kind.FORMAT && !formatting) return Result.Refused(
            "kotlin.scriptOverlayScopeUnsupported", "Script formatting requires a single versioned editor buffer",
        )
        val source = snapshot.trackedFiles.singleOrNull {
            it.path.normalize() == request.path &&
                (it.languageId in setOf("kotlin", "java-safe-delete-text") ||
                    (gradleHost && it.languageId == GRADLE_DSL_HOST))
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
        if (format != null && formatting) {
            if (cancellation.isCancellationRequested()) return cancelled()
            val outcome = format(content, toolchain)
            if (cancellation.isCancellationRequested()) return cancelled()
            if (!matchesDisk(snapshot, request)) return stale()
            return when (outcome) {
                is FormatOutcome.Refused -> Result.Refused(outcome.code, outcome.message)
                is FormatOutcome.Verified -> {
                    val authority = checkNotNull(draftAuthority)
                    val proof = listOf(FORMAT_ANALYSIS_MODE, request.host, request.path.toString(), snapshot.hash,
                        request.contentSha256, authority.overlayHash, toolchain.provenance.projectionHash, outcome.provenanceHash)
                    Result.Ready(hash(proof.joinToString("\u0000").toByteArray(Charsets.UTF_8)), emptyList(), null,
                        draftAuthority = authority, formattedText = outcome.text)
                }
            }
        }
        val hintWindow = if (request.kind == Kind.PARAMETER_HINTS) {
            val lines = request.parameterHintLines ?: return bindingUnavailable(request.kind)
            val lastLine = logicalText.count { it == '\n' }
            if (lines.first < 0 || lines.last !in lines.first..lastLine) return bindingUnavailable(request.kind)
            val first = TextEdits.offsetOf(logicalText, SourcePosition(lines.first, 0))
            val end = if (lines.last == lastLine) logicalText.length
                else TextEdits.offsetOf(logicalText, SourcePosition(lines.last + 1, 0))
            "$first:$end"
        } else null
        val stdlib = compilerJar(toolchain, "kotlin-stdlib-2.0.21.jar") ?: return toolchainUnavailable()
        val scriptRuntime = compilerJar(toolchain, "kotlin-script-runtime-2.0.21.jar") ?: return toolchainUnavailable()
        val jdkModules = toolchain.jdkHome.resolve("lib/modules")
        val modulesHash = platformHash(jdkModules) ?: return toolchainUnavailable()
        val analysisMode = if (gradleDiagnostics) SYNTAX_ANALYSIS_MODE else ANALYSIS_MODE
        val context = listOf("standalone-kotlin-script-v1", analysisMode, request.path.joinToString("/"),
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
                val workerKind = when {
                    gradleDiagnostics -> "gradleSyntaxDiagnostics"
                    request.kind == Kind.OUTLINE && request.includeNestedTypes -> "outlineNestedTypes"
                    request.kind == Kind.OUTLINE && request.includeTypes -> "outlineTypes"
                    request.kind == Kind.SIGNATURE_HELP && request.includeOverloads -> "signatureHelpOverloads"
                    else -> request.kind.wire
                }
                val arguments = listOf(file, toolchain.jdkHome, stdlib, scriptRuntime).map(Path::toString) + workerKind
                val payload = compiler.standaloneScriptWorker(contextHash, overlay,
                    when {
                        hintWindow != null -> arguments + hintWindow
                        request.kind.isCallAssist || request.kind.isTypeNavigation -> arguments + requireNotNull(selected).toString()
                        else -> arguments
                    }, cancellation)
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
            "REFUSED\tkotlin.scriptTypeEvidenceUnavailable" -> return bindingUnavailable(request.kind)
            "REFUSED\tkotlin.scriptCompletionUnavailable" -> return bindingUnavailable(Kind.COMPLETION)
            "REFUSED\tkotlin.scriptParameterHintsUnavailable" -> return bindingUnavailable(Kind.PARAMETER_HINTS)
            "REFUSED\tkotlin.scriptSignatureHelpUnavailable" -> return bindingUnavailable(Kind.SIGNATURE_HELP)
            "READY\t$contextHash" -> Unit
            else -> return unavailable()
        }
        if (request.kind.isCallAssist) {
            return parseCallAssist(lines.drop(1), contextHash, text, request, requireNotNull(selected))
        }
        if (request.kind == Kind.PARAMETER_HINTS) {
            val window = requireNotNull(request.parameterHintLines)
            if (lines.size > 401) return evidenceLimit()
            var previous = -1
            var previousType = -1
            val inferredTypes = KotlinInferredTypeHintsReader(text, window)
            val hints = mutableListOf<KotlinParameterHint>()
            val types = mutableListOf<KotlinInferredTypeHint>()
            for (row in lines.drop(1)) {
                val fields = row.split('\t')
                if (fields.size == 5 && fields[0] == "T") {
                    val start = fields[1].toIntOrNull() ?: return unavailable()
                    val end = fields[2].toIntOrNull()?.takeIf { it > previousType } ?: return unavailable()
                    types += inferredTypes.read(start, end, fields[3], fields[4]) ?: return unavailable()
                    previousType = end
                    continue
                }
                if (fields.size != 3 || fields[0] != "P") return unavailable()
                val offset = fields[1].toIntOrNull()?.takeIf { it > previous && it < text.length } ?: return unavailable()
                val position = range(text, fields[1], fields[1])?.start?.takeIf { it.line in window } ?: return unavailable()
                val name = fields[2].takeIf(parameterName::matches) ?: return unavailable()
                previous = offset
                hints += KotlinParameterHint(name, position)
            }
            if (hints.size > 200 || types.size > 200) return evidenceLimit()
            return Result.Ready(contextHash, emptyList(), null, parameterHints = hints, inferredTypeHints = types)
        }
        val diagnostics = mutableListOf<ScriptDiagnostic>()
        val destinations = mutableSetOf<SourceLocation>()
        val typeDestinations = mutableSetOf<Pair<SourceLocation, String>>()
        val declarations = mutableSetOf<SourceRange>()
        val propertyDeclarations = mutableSetOf<SourceRange>()
        val parameterDeclarations = mutableSetOf<SourceRange>()
        val uses = mutableMapOf<SourceRange, MutableSet<SourceRange>>()
        val constructorPropertyLabels = mutableMapOf<SourceRange, MutableSet<SourceRange>>()
        val implicitLambdaUses = mutableMapOf<SourceRange, MutableSet<SourceRange>>()
        val callableReferences = mutableMapOf<SourceRange, MutableSet<SourceRange>>()
        val edges = mutableSetOf<CallEdge>()
        val types = mutableMapOf<SourceRange, TypeShape>()
        val inheritance = mutableSetOf<TypeEdge>()
        val symbols = linkedMapOf<Int, OutlineSymbol>()
        val hovers = mutableSetOf<Pair<SourceRange, Hover>>()
        var truncated = false
        var typeEvidenceLimited = false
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
                fields.size == 6 && fields[0] == "K" &&
                    (request.kind == Kind.DEFINITION || request.kind == Kind.REFERENCES || request.kind.isTypeNavigation) &&
                    selected != null -> {
                    val use = range(text, fields[1], fields[2]) ?: return unavailable()
                    val declaration = range(text, fields[3], fields[4]) ?: return unavailable()
                    val kind = fields[5].takeIf { it in setOf("class", "interface", "object") } ?: return unavailable()
                    if (use.start == use.end || declaration.start == declaration.end) return unavailable()
                    if (request.kind != Kind.DEFINITION) {
                        val type = types[declaration] ?: return unavailable()
                        if (type.declarationKind != kind) return unavailable()
                        if (request.kind.isTypeNavigation && selected !in fields[1].toInt() until fields[2].toInt()) return unavailable()
                        uses.getOrPut(declaration, ::mutableSetOf) += use
                    } else if (selected in fields[1].toInt() until fields[2].toInt()) {
                        typeDestinations += SourceLocation(request.path, declaration) to kind
                    }
                }
                fields.size == 4 && fields[0] == "Y" &&
                    (request.kind.isTypeNavigation || request.kind == Kind.REFERENCES) -> {
                    val name = range(text, fields[1], fields[2]) ?: return unavailable()
                    val shape = TypeShape.entries.singleOrNull { it.wire == fields[3] } ?: return unavailable()
                    if (typeEvidenceLimited || name.start == name.end || types.put(name, shape) != null) return unavailable()
                }
                fields.size == 7 && fields[0] == "E" && request.kind.isTypeNavigation -> {
                    val child = range(text, fields[1], fields[2]) ?: return unavailable()
                    val parent = range(text, fields[3], fields[4]) ?: return unavailable()
                    val use = range(text, fields[5], fields[6]) ?: return unavailable()
                    if (use.start == use.end) return unavailable()
                    inheritance += TypeEdge(child, parent, use)
                }
                fields.size == 3 && (fields[0] == "N" && request.kind.isCallSearch ||
                    (fields[0] == "P" || fields[0] == "A") && request.kind == Kind.REFERENCES) -> {
                    val declaration = range(text, fields[1], fields[2]) ?: return unavailable()
                    if (declaration.start == declaration.end) return unavailable()
                    declarations += declaration
                    if (fields[0] == "P") propertyDeclarations += declaration
                    if (fields[0] == "A") parameterDeclarations += declaration
                }
                (fields[0] == "B" && request.kind.isCallSearch ||
                    (fields[0] == "R" || fields[0] == "Q" || fields[0] == "I") && request.kind == Kind.REFERENCES) &&
                    (fields.size == 5 || fields.size == 7 && request.kind == Kind.CALL_HIERARCHY) -> {
                    val use = range(text, fields[1], fields[2]) ?: return unavailable()
                    val declaration = range(text, fields[3], fields[4]) ?: return unavailable()
                    if (use.start == use.end || declaration.start == declaration.end) return unavailable()
                    val bindings = when (fields[0]) {
                        "Q" -> constructorPropertyLabels
                        "I" -> {
                            val start = TextEdits.offsetOf(text, declaration.start)
                            val end = TextEdits.offsetOf(text, declaration.end)
                            if (end != start + 1 || text.getOrNull(start) != '{') return unavailable()
                            implicitLambdaUses
                        }
                        else -> uses
                    }
                    bindings.getOrPut(declaration, ::mutableSetOf) += use
                    if (fields[0] == "R") callableReferences.getOrPut(declaration, ::mutableSetOf) += use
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
                fields[0] == "S" && request.kind == Kind.OUTLINE && !truncated &&
                    (fields.size == 4 || fields.size == 5 && request.includeNestedTypes) -> {
                    val kind = fields[1].takeIf {
                        it == "function" || it == "property" || request.includeTypes && (it == "class" || it == "interface") ||
                            request.includeNestedTypes && it == "object"
                    } ?: return unavailable()
                    val symbolRange = range(text, fields[2], fields[3]) ?: return unavailable()
                    val offset = fields[2].toInt()
                    val name = text.substring(offset, fields[3].toInt()).takeIf(String::isNotEmpty) ?: return unavailable()
                    val container = if (fields.size == 5) {
                        if (kind == "function" || kind == "property") return unavailable()
                        symbols[fields[4].toIntOrNull()]?.takeIf { it.kind in setOf("class", "interface", "object") }
                            ?.range ?: return unavailable()
                    } else null
                    if (symbols.keys.lastOrNull()?.let { it >= offset } == true) return unavailable()
                    symbols[offset] = OutlineSymbol(name, kind, symbolRange, container)
                }
                row == "T" && request.kind == Kind.OUTLINE && !truncated -> truncated = true
                row == "L" && request.kind == Kind.REFERENCES && !typeEvidenceLimited && types.isEmpty() ->
                    typeEvidenceLimited = true
                else -> return unavailable()
            }
        }
        if (request.kind == Kind.OUTLINE) {
            if (diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return Result.Refused(
                "kotlin.scriptOutlineUnavailable", "The standalone script has frontend errors",
            )
            return Result.Ready(contextHash, emptyList(), null, symbols = symbols.values.toList(), truncated = truncated)
        }
        if (request.kind.isTypeNavigation) {
            if (diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return bindingUnavailable(request.kind)
            return buildTypeNavigation(contextHash, text, request, requireNotNull(selected), types, inheritance, uses.keys)
        }
        if (request.kind.isCallSearch) {
            if (diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return bindingUnavailable(request.kind)
            val candidates = declarations + types.keys
            if (!candidates.containsAll(uses.keys) || !propertyDeclarations.containsAll(constructorPropertyLabels.keys) ||
                edges.any { it.caller !in declarations }) return unavailable()
            val cursor = requireNotNull(selected)
            fun SourceRange.containsCursor() = cursor in
                TextEdits.offsetOf(text, start) until TextEdits.offsetOf(text, end)
            val labelsAtCursor = constructorPropertyLabels.filterValues { labels -> labels.any { it.containsCursor() } }
            val implicitAtCursor = implicitLambdaUses.filterValues { references -> references.any { it.containsCursor() } }
            val declarationsAtCursor = candidates.filter { candidate ->
                candidate.containsCursor() || uses[candidate].orEmpty().any { it.containsCursor() }
            }
            val declaration = (declarationsAtCursor + labelsAtCursor.keys + implicitAtCursor.keys).singleOrNull() ?: return if (typeEvidenceLimited) {
                Result.Refused("kotlin.scriptEvidenceLimit", "The script type reference evidence exceeds its limit")
            } else bindingUnavailable(request.kind)
            if (request.kind == Kind.CALL_HIERARCHY) return buildCallHierarchy(contextHash, text, request, declaration, edges)
            val selectedLabels = labelsAtCursor[declaration]
            val selectedImplicitUses = implicitAtCursor[declaration]
            val ranges = (selectedLabels ?: selectedImplicitUses ?: uses[declaration].orEmpty()).toMutableSet()
            if (request.search.includeDeclaration && selectedImplicitUses == null) ranges += declaration
            val listed = ranges.sortedWith(sourceOrder).take(request.search.limit).map { SourceLocation(request.path, it) }
            val coverage = when {
                selectedLabels != null || selectedImplicitUses != null || declaration in parameterDeclarations ->
                    ReferenceCoverage.PARAMETER_REFERENCES
                declaration in types -> ReferenceCoverage.TYPE_REFERENCES
                declaration in propertyDeclarations -> ReferenceCoverage.PROPERTY_ACCESSES
                else -> ReferenceCoverage.DIRECT_CALLS
            }
            val callableUses = if (selectedLabels == null && selectedImplicitUses == null) callableReferences[declaration].orEmpty()
                else emptySet()
            return Result.Ready(contextHash, emptyList(), null, references = References(listed, callableUses, ranges.size, coverage))
        }
        if (request.kind == Kind.HOVER) {
            if (diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return bindingUnavailable(request.kind)
            return Result.Ready(contextHash, emptyList(), null, hover = hovers.singleOrNull()?.second
                ?: return bindingUnavailable(request.kind))
        }
        if (selected == null) return Result.Ready(contextHash, diagnostics.distinct(), null)
        if (diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return definitionUnavailable()
        if (destinations.size + typeDestinations.size != 1) return definitionUnavailable()
        val typed = typeDestinations.singleOrNull()
        return Result.Ready(contextHash, emptyList(), typed?.first ?: destinations.single(), definitionTargetKind = typed?.second)
    }

    private fun buildTypeNavigation(
        contextHash: String,
        text: String,
        request: Request,
        cursor: Int,
        types: Map<SourceRange, TypeShape>,
        edges: Set<TypeEdge>,
        selectedTypeUses: Set<SourceRange>,
    ): Result {
        if (edges.any { it.child !in types || it.parent !in types }) return unavailable()
        fun SourceRange.containsCursor() = cursor in TextEdits.offsetOf(text, start) until TextEdits.offsetOf(text, end)
        val candidates = selectedTypeUses + types.keys.filter { it.containsCursor() } +
            edges.filter { it.use.containsCursor() }.map(TypeEdge::parent)
        val root = candidates.distinct().singleOrNull() ?: return bindingUnavailable(request.kind)
        val parents = edges.groupBy(TypeEdge::child)
        val children = edges.groupBy(TypeEdge::parent)

        fun descendants(next: (SourceRange) -> List<SourceRange>): Set<SourceRange> {
            val visited = mutableSetOf(root)
            val pending = ArrayDeque(listOf(root))
            while (pending.isNotEmpty()) {
                val adjacent = next(pending.removeFirst())
                adjacent.filter(visited::add).forEach(pending::addLast)
            }
            return visited - root
        }

        fun items(relation: String, ranges: Collection<SourceRange>) =
            ranges.sortedWith(sourceOrder).map { TypeItem(relation, scriptSymbol(text, request.path, it)) }

        val related = if (request.kind == Kind.IMPLEMENTATIONS) {
            if (types[root] != TypeShape.INTERFACE) return bindingUnavailable(request.kind)
            items("concreteType", children[root].orEmpty().map(TypeEdge::child).distinct().filter { types[it]?.concrete == true })
        } else buildList {
            if (request.search.typeDirection != TypeDirection.SUBTYPES) {
                addAll(items("supertype", descendants { parents[it].orEmpty().map(TypeEdge::parent) }))
            }
            if (request.search.typeDirection != TypeDirection.SUPERTYPES) {
                addAll(items("subtype", descendants { children[it].orEmpty().map(TypeEdge::child) }))
            }
        }
        return Result.Ready(contextHash, emptyList(), null, typeNavigation = TypeNavigation(
            scriptSymbol(text, request.path, root), related.take(request.search.limit), related.size,
        ))
    }

    private fun scriptSymbol(text: String, path: Path, range: SourceRange): ScriptSymbol {
        val name = text.substring(TextEdits.offsetOf(text, range.start), TextEdits.offsetOf(text, range.end))
        return ScriptSymbol(name.removeSurrounding("`"), SourceLocation(path, range))
    }

    private fun buildCallHierarchy(
        contextHash: String,
        text: String,
        request: Request,
        declaration: SourceRange,
        edges: Set<CallEdge>,
    ): Result {
        val direction = request.search.direction ?: return bindingUnavailable(request.kind)
        val groups = when (direction) {
            Direction.INCOMING -> edges.filter { it.callee == declaration }.groupBy(CallEdge::caller)
            Direction.OUTGOING -> edges.filter { it.caller == declaration }.groupBy(CallEdge::callee)
        }
        val items = groups.keys.sortedWith(sourceOrder).take(request.search.limit).map { target ->
            val sites = groups.getValue(target).map(CallEdge::site).distinct().sortedWith(sourceOrder)
                .map { SourceLocation(request.path, it) }
            CallGroup(scriptSymbol(text, request.path, target), sites)
        }
        return Result.Ready(contextHash, emptyList(), null, callHierarchy = CallHierarchy(scriptSymbol(text, request.path, declaration), items, groups.size))
    }

    private fun parseCallAssist(rows: List<String>, contextHash: String, text: String, request: Request, selected: Int): Result {
        if (request.kind == Kind.COMPLETION) {
            if (rows.size > 8) return unavailable()
            val items = rows.map { row ->
                val fields = row.split('\t')
                if (fields.size != 7 || fields[0] != "C" || fields[2].toIntOrNull() != selected) return unavailable()
                val replacement = range(text, fields[1], fields[2]) ?: return unavailable()
                val prefix = text.substring(fields[1].toInt(), selected)
                val name = fields[3]
                val insertion = fields[5]
                val symbolKind = fields[6].takeIf { it in setOf("function", "constructor", "property", "parameter") }
                    ?: return unavailable()
                val allowedInsertion = insertion == name ||
                    (symbolKind == "parameter" && insertion == "$name = ") ||
                    (symbolKind in setOf("function", "constructor") && insertion == "$name()")
                if (prefix.isEmpty()) {
                    val anchored = if (symbolKind == "parameter") {
                        val preceding = text.substring(0, selected).trimEnd().lastOrNull()
                        insertion == "$name = " && (preceding == '(' || preceding == ',')
                    } else text.getOrNull(selected - 1) == '.'
                    if (!anchored) return unavailable()
                }
                if (!name.startsWith(prefix) || !allowedInsertion) return unavailable()
                val detail = decodeLabel(fields[4]) ?: return unavailable()
                Completion(name, detail, insertion, replacement, symbolKind)
            }
            if (items.distinctBy(Completion::label).size != items.size) return unavailable()
            return Result.Ready(contextHash, emptyList(), null, completions = items)
        }
        val maximum = if (request.includeOverloads) 8 else 1
        if (rows.size !in 1..maximum) return unavailable()
        val signatures = rows.map { parseSignature(it) ?: return unavailable() }
        if (signatures.distinctBy(Signature::label).size != signatures.size ||
            signatures.size > 1 && signatures.any { it.activeParameter == null }) return unavailable()
        return Result.Ready(contextHash, emptyList(), null, signatures = signatures)
    }

    private fun parseSignature(row: String): Signature? {
        val fields = row.split('\t')
        if (fields.size !in 3..131 || fields[0] != "P" || fields.size % 2 != 1) return null
        val active = fields[1].toIntOrNull() ?: return null
        val label = decodeLabel(fields[2]) ?: return null
        val parameters = fields.drop(3).chunked(2).map { (first, second) ->
            val start = first.toIntOrNull()?.takeIf { it in 0 until label.length } ?: return null
            val end = second.toIntOrNull()?.takeIf { it in (start + 1)..label.length } ?: return null
            ParameterLabel(start, end)
        }
        if (parameters.zipWithNext().any { (left, right) -> left.end >= right.start } ||
            (if (parameters.isEmpty()) active != -1 else active !in parameters.indices)
        ) return null
        return Signature(label, parameters, active.takeIf { it >= 0 })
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
        Kind.PARAMETER_HINTS -> Result.Refused("kotlin.scriptParameterHintsUnavailable", "The requested script parameter hints could not be verified")
        Kind.HOVER -> Result.Refused("kotlin.scriptHoverUnavailable", "No unique local binding was proven for this script position")
        Kind.COMPLETION -> Result.Refused("kotlin.scriptCompletionUnavailable", "No qualified local function prefix was found at this position")
        Kind.SIGNATURE_HELP -> Result.Refused("kotlin.scriptSignatureHelpUnavailable", "No unique local positional call was proven at this position")
        Kind.REFERENCES -> Result.Refused("kotlin.scriptReferencesUnavailable", "No unique script function, property or type was proven at this position")
        Kind.CALL_HIERARCHY -> Result.Refused("kotlin.scriptCallHierarchyUnavailable", "No unique script function, property or type was proven at this position")
        Kind.IMPLEMENTATIONS -> Result.Refused("kotlin.scriptImplementationsUnavailable", "No qualified script interface was proven at this position")
        Kind.TYPE_HIERARCHY -> Result.Refused("kotlin.scriptTypeHierarchyUnavailable", "No qualified script type was proven at this position")
        else -> definitionUnavailable()
    }
    private val parameterName = Regex("[A-Za-z_][A-Za-z_0-9]{0,127}")
    private fun definitionUnavailable() = Result.Refused("kotlin.scriptDefinitionUnavailable", "No unique local declaration was proven for this script position")
}
