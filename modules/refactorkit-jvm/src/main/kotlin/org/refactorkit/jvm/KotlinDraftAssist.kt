package org.refactorkit.jvm

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticLocationPrecision
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticCompletionItem
import org.refactorkit.core.SemanticSignature
import org.refactorkit.core.SemanticSignatureParameter
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JdtJavaAnalysisCancelledException
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
import org.refactorkit.java.JdtJavaSemanticAnalyzer
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.java.JdtJavaSemanticSymbolKind
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.kotlin.KotlinCompilerSavedNavigation
import org.refactorkit.kotlin.KOTLIN_ARGUMENT_LABEL_PROBE
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinFileHeader
import org.refactorkit.kotlin.KotlinInferredTypeHint
import org.refactorkit.kotlin.KotlinCompilerExternalCallableUsage
import org.refactorkit.kotlin.KotlinCompilerCursorProbe
import org.refactorkit.kotlin.KotlinCompilerReceiverCandidate
import org.refactorkit.kotlin.KotlinCompilerPropertyAccess
import org.refactorkit.kotlin.KotlinCompilerJavaContinuationProbe
import org.refactorkit.kotlin.KotlinCompilerSignatureCall
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinPlainPropertyKind
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.io.IOException
import java.nio.file.Path
import java.security.MessageDigest

enum class KotlinDraftAssistKind { COMPLETION, HOVER, SIGNATURE_HELP, ADD_MISSING_IMPORT, DEFINITION, REFERENCES }

enum class KotlinDraftDefinitionOrigin(val protocolId: String) {
    LOCAL_KOTLIN_DRAFT("same-source-set-kotlin-draft"),
    LOCAL_KOTLIN_SAVED("same-source-set-kotlin-saved"),
    UPSTREAM_KOTLIN_DRAFT("upstream-kotlin-draft"),
    UPSTREAM_KOTLIN_SAVED("upstream-kotlin-saved"),
    UPSTREAM_JAVA_SAVED("upstream-java-saved"),
    LOCAL_JAVA_SAVED("local-java-saved"),
    TEST_MAIN_KOTLIN_SAVED("test-main-kotlin-saved"),
    LOCAL_JAVA_DRAFT("local-java-draft"),
}

data class KotlinDraftPropertyIdentity(
    val ownerBinaryName: String,
    val propertyName: String,
    val descriptor: String,
    val symbolId: String,
    val declarationKind: KotlinPlainPropertyKind,
)

enum class KotlinDraftPropertyReferenceAccess(val protocolId: String) {
    READ("read"),
    WRITE("write"),
    READ_WRITE("read-write"),
    CALLABLE_REFERENCE("callable-reference"),
    DECLARATION("declaration"),
}

data class KotlinDraftMutablePropertyReferences(
    val declarationKind: KotlinPlainPropertyKind,
    val accesses: Map<SourceLocation, KotlinDraftPropertyReferenceAccess>,
)

data class KotlinDraftParameterHint(val position: SourcePosition, val name: String)

sealed interface KotlinDraftAssistPayload {
    data class OrganizeImports(val path: Path, val edit: TextEdit?) : KotlinDraftAssistPayload
    data class Format(val path: Path, val text: String) : KotlinDraftAssistPayload
    data class Outline(
        val path: Path,
        val symbols: List<Symbol>,
        val total: Int,
        val references: List<Symbol>? = null,
        val referenceTotal: Int = 0,
        val parameterHints: List<KotlinDraftParameterHint>? = null,
        val inferredTypeHints: List<KotlinInferredTypeHint>? = null,
    ) : KotlinDraftAssistPayload
    data class Diagnostics(val path: Path, val items: List<Diagnostic>, val total: Int) : KotlinDraftAssistPayload
    data class AddMissingImport(val path: Path, val qualifiedName: String, val edit: TextEdit) : KotlinDraftAssistPayload
    data class Completion(val items: List<SemanticCompletionItem>) : KotlinDraftAssistPayload
    data class Hover(val range: SourceRange, val signature: String) : KotlinDraftAssistPayload
    data class SignatureHelp(
        val signatures: List<SemanticSignature>,
        val activeParameter: Int?,
        val parameterOrdinals: List<Int>? = null,
    ) : KotlinDraftAssistPayload {
        constructor(signature: SemanticSignature, activeParameter: Int?) : this(listOf(signature), activeParameter)
    }
    data class References(
        val locations: List<SourceLocation>,
        val contentSha256: Map<Path, String>,
        val total: Int,
        val mutableProperty: KotlinDraftMutablePropertyReferences? = null,
        val companionIdentity: JdtJavaJvmIdentity? = null,
        val jvmStaticBridgeIdentity: JdtJavaJvmIdentity? = null,
        val sameModuleSavedJavaCallersAnalyzed: Boolean = false,
        val sameModuleJavaDraftCallersAnalyzed: Boolean = false,
        val sameModuleMixedDraftCallersAnalyzed: Boolean = false,
        val javaMethodIdentity: JdtJavaJvmIdentity? = null,
        val referenceSourceNames: Map<SourceLocation, String> = emptyMap(),
        val namedIdentity: JdtJavaJvmIdentity? = null,
        val kotlinSourceName: String? = null,
        val downstreamIdentity: JdtJavaJvmIdentity? = null,
        val testMainDeclarationAnalyzed: Boolean = false,
        val typeAliasReferences: Boolean = false,
    ) : KotlinDraftAssistPayload
    data class Definition(
        val location: SourceLocation,
        val identity: JdtJavaJvmIdentity?,
        val savedContentSha256: String? = null,
        val origin: KotlinDraftDefinitionOrigin = KotlinDraftDefinitionOrigin.LOCAL_KOTLIN_DRAFT,
        val propertyIdentity: KotlinDraftPropertyIdentity? = null,
        val isReadWritePropertyAccess: Boolean = false,
        val isCompanionFunction: Boolean = false,
        val jvmStaticBridgeIdentity: JdtJavaJvmIdentity? = null,
        val sourceName: String? = null,
        val typeAliasName: String? = null,
    ) : KotlinDraftAssistPayload {
        init {
            require(listOfNotNull(identity, propertyIdentity, typeAliasName).size == 1) { "A definition requires exactly one target" }
        }
    }
}

sealed interface KotlinDraftAssistResult {
    data class Ready(
        val payload: KotlinDraftAssistPayload,
        val provenanceHash: String,
        val testJavaEvidence: MixedKotlinJavaEvidence?,
        val mainDependencyScope: KotlinDownstreamMainReferenceScope? = null,
        val mainDependencyScopes: List<KotlinDownstreamReferenceGraphScope> = emptyList(),
        val testLocalJavaNavigation: Boolean = false,
    ) : KotlinDraftAssistResult
    data class Refused(val code: String, val message: String) : KotlinDraftAssistResult
}

/** A small read-only Kotlin surface whose answers are validated by the compiler. */
object KotlinDraftAssist {
    const val PROVIDER_ID = "kotlin-k2-draft-assist-v1"
    private const val MAX_PROBES = 4
    private const val MAX_LINE_LENGTH = 4096
    private const val MAX_HEADER_LENGTH = 512
    private const val IDENTIFIER = "[A-Za-z_][A-Za-z_0-9]*"
    private const val TYPE = "[A-Za-z_][A-Za-z_0-9.]*\\??"
    private val argument = Regex("""(?:"[^"\\]*"|[+-]?\d{1,19}|true|false|null)""")
    private val callSlot = """($IDENTIFIER)[ \t]*\(([ \t]*(?:${argument.pattern}(?:[ \t]*,[ \t]*${argument.pattern}){0,7})?[ \t]*)\)"""
    private val openCallSlot = """($IDENTIFIER)[ \t]*\(([ \t]*(?:${argument.pattern}[ \t]*,[ \t]*){0,7})$"""
    private val call = Regex("""(?<![\w.@])$callSlot""")
    private val memberCall = Regex("""(?<![\w.@])$IDENTIFIER\.$callSlot""")
    private val openMemberCall = Regex("""(?<![\w.@])$IDENTIFIER\.$openCallSlot""")
    private val namedArgumentStart = Regex("""(?<![\w.])($IDENTIFIER)[ \t]*=(?![=>])[ \t]*""")
    private val draftCallCallee = Regex("""(?<![\w.@])(?:$IDENTIFIER[ \t]*\.[ \t]*)*($IDENTIFIER)[ \t]*$""")
    private val receiverCallCallee = Regex("""\.[ \t]*($IDENTIFIER)[ \t]*$""")
    private val argumentDelimiters = Regex(
        "\"\"\".*?\"\"\"|" + """"(?:[^"\\]|\\.)*+"|'(?:[^'\\]|\\.)*+'|`[^`\r\n]+`|//[^\r\n]*|/\*.*?\*/|[(){}\[\],]""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val importTypeArgumentTokens = Regex("->|[<>]|${argumentDelimiters.pattern}", RegexOption.DOT_MATCHES_ALL)
    private val receiverCompletionSlot = Regex("""\.[ \t]*($IDENTIFIER|)$""")
    private val classLikeReceiverSuffix = Regex("""(?<![\w$])[A-Z][A-Za-z_0-9]*[ \t]*$""")
    private const val ARITHMETIC_OPERATOR = """\+(?![+=])|-(?![-=>])|\*(?!=)|/(?![/*=])|%(?!=)"""
    private val arithmeticAfterReceiver = Regex("""[ \t]*($ARITHMETIC_OPERATOR)[ \t]*""")
    private val arithmeticBeforeReceiver = Regex(
        """(?<![+*/%\-])(?:$ARITHMETIC_OPERATOR)(?:[ \t]*\()*[ \t]*(?:$IDENTIFIER[ \t]*\.[ \t]*)*$IDENTIFIER[ \t]*$""",
    )
    private val signedNumericOperand = Regex("""(?:[+-][ \t]*)?[0-9]""")
    private val arithmeticResultType = Regex(""":[ \t]*(?:kotlin\.)?(Long|Float|Double)[ \t]*=""")
    private val arithmeticLiteralsByType = mapOf("Long" to "0L", "Float" to "0.0F", "Double" to "0.0")
    private val receiverSlot = Regex("""(?<![\w.@])$IDENTIFIER\.($IDENTIFIER|)$""")
    private val identifier = Regex(IDENTIFIER)
    private val lexicalCompletionSlot = Regex("""(?<![\w.@])($IDENTIFIER)$""")
    private val packageDirective = Regex("""package[ 	]+$IDENTIFIER(?:\.$IDENTIFIER)*[ 	]*""")
    private val parameter = Regex("""$IDENTIFIER[ \t]*:[ \t]*$TYPE""")
    private val plainCompanionFunctionHeader = Regex("""(?:public\s+)?fun\s+(?:/\*(?:[^*]|\*(?!/))*\*/\s*)*""")
    private val header = Regex("""($IDENTIFIER)[ \t]*\(([ \t]*(?:${parameter.pattern}(?:[ \t]*,[ \t]*${parameter.pattern}){0,7})?[ \t]*)\)[ \t]*:[ \t]*($TYPE)(?=[ \t\r\n={;]|$)""")

    fun outline(
        overlay: ImmutableEditorOverlay,
        path: Path,
        limit: Int,
        context: JavaBoundContext,
        cancellation: SemanticCancellationToken,
        includeReferences: Boolean,
        includeParameterHints: Boolean,
        parameterHintLines: IntRange?,
        analyze: (ProjectSnapshot) -> MixedKotlinReadResult,
    ): KotlinDraftAssistResult {
        val document = overlay.document(path)
            ?: return refused("kotlin.draftDocumentMissing", "Draft outline requires the selected Kotlin document")
        if (parameterHintLines != null && parameterHintLines.last > document.content.count { it == '\n' }) {
            return refused("kotlin.draftParameterHintLinesUnavailable", "The requested lines are outside the captured Kotlin document")
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val mixed = when (val result = analyze(overlay.providerSnapshot)) {
            is MixedKotlinReadResult.Available -> result
            is MixedKotlinReadResult.Refused -> return refused(result.code, result.message)
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val compiler = mixed.compiler as? KotlinCompilerDiagnosticsResult.Available
        val symbols = compiler?.symbols
        if (compiler == null || symbols == null || compiler.symbolFailure != null || compiler.attestation.process == null ||
            compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
        ) return refused("kotlin.draftOutlineUnavailable", "The compiler did not attest declarations in the captured Kotlin source set")

        val declarations = symbols.symbols.filter { it.location.path == path }.sortedWith(
            compareBy({ it.location.range.start.line }, { it.location.range.start.character }, { it.kind.name }, { it.id.value }),
        )
        val references = if (includeReferences) {
            val declarationsById = symbols.symbols.filter { it.languageId == "kotlin" }.groupBy(Symbol::id)
            val lines = document.content.lines()
            val aliasesByLocation = symbols.symbols.filter { it.kind == Symbol.Kind.TYPE_ALIAS }.associateBy(Symbol::location)
            val aliasReferences = compiler.typeAliasBindings.flatMap { binding ->
                val declaration = aliasesByLocation[binding.location] ?: return@flatMap emptyList()
                binding.references.filter { it.path == path }.map { declaration to it }
            }
            val aliasLocations = aliasReferences.mapTo(hashSetOf()) { (_, location) -> location }
            val resolvedReferences = compiler.usages.asSequence().filterNot { it.location in aliasLocations }.mapNotNull { usage ->
                val declaration = declarationsById[usage.targetId]?.singleOrNull() ?: return@mapNotNull null
                declaration to usage.location
            }
            (resolvedReferences + aliasReferences).filter { (_, location) -> location.path == path }.mapNotNull { (declaration, location) ->
                val range = location.range
                val line = lines.getOrNull(range.start.line) ?: return@mapNotNull null
                if (range.start.line != range.end.line || range.start.character < 0 ||
                    range.end.character <= range.start.character || range.end.character > line.length ||
                    location == declaration.location
                ) return@mapNotNull null
                val spelling = line.substring(range.start.character, range.end.character)
                val name = spelling.removeSurrounding("`")
                if (name.isBlank() || name.any(Char::isISOControl)) return@mapNotNull null
                val kind = if (declaration.kind == Symbol.Kind.CONSTRUCTOR) Symbol.Kind.CLASS else declaration.kind
                declaration.copy(name = name, kind = kind, location = location)
            }.distinct().sortedWith(compareBy({ it.location.range.start.line }, { it.location.range.start.character },
                { it.location.range.end.character }, { it.kind.name }, { it.id.value })).toList()
        } else null
        val parameterHints = if (includeParameterHints) {
            val calls = compiler.signatureCalls.filter { it.location.path == path }
            val javaNames = savedJavaParameterNames(context, overlay, mixed, calls.mapNotNull { it.javaIdentity }.toSet())
            val javaLines by lazy(LazyThreadSafetyMode.NONE) { document.content.split('\n') }
            calls.asSequence().flatMap { call ->
                val names = call.javaIdentity?.let { identity ->
                    javaNames[identity] ?: call.javaBinaryParameterNames ?: return@flatMap emptySequence()
                }
                if (names != null && names.size != call.signature.parameters.size) return@flatMap emptySequence()
                call.arguments.asSequence().mapNotNull { value ->
                    val start = value.hintPosition ?: return@mapNotNull null
                    if (parameterHintLines != null && start.line !in parameterHintLines) return@mapNotNull null
                    val name = if (names == null) {
                        val parameter = call.signature.parameters.getOrNull(value.ordinal) ?: return@mapNotNull null
                        call.signature.label.substring(parameter.labelStart, parameter.labelEnd).substringBefore(":")
                    } else {
                        val name = names.getOrNull(value.ordinal) ?: return@mapNotNull null
                        val end = value.range.end
                        if (start.line == end.line && end.character - start.character == name.length &&
                            javaLines[start.line].regionMatches(start.character, name, 0, name.length)
                        ) {
                            return@mapNotNull null
                        }
                        name
                    }
                    name.takeIf { it.length <= 128 && identifier.matches(it) }?.let { KotlinDraftParameterHint(start, it) }
                }
            }
                .groupBy(KotlinDraftParameterHint::position)
                .values.mapNotNull { candidates -> candidates.distinct().singleOrNull() }
                .sortedWith(compareBy({ it.position.line }, { it.position.character }))
                .take(limit)
        } else null
        val proof = compiler.attestation
        val provenance = hash(listOf(context.view.contextHash, overlay.baseSnapshotHash, overlay.overlayHash, if (includeReferences) "documentSymbolsWithReferences" else "documentSymbols",
            path.toString(), proof.snapshotHash, proof.toolchainProjectionHash, proof.buildProjectionHash, proof.ephemeralClasspathHash) +
            (if (includeParameterHints) listOf("parameterHints") else emptyList()) +
            (parameterHintLines?.let { listOf(it.first.toString(), it.last.toString()) } ?: emptyList()))
        return KotlinDraftAssistResult.Ready(
            KotlinDraftAssistPayload.Outline(path, declarations.take(limit), declarations.size, references?.take(limit),
                references?.size ?: 0, parameterHints, compiler.inferredTypeHints.take(limit).takeIf { parameterHintLines != null }),
            provenance, mixed.javaEvidence.takeIf { mixed.testMainClasses != null },
        )
    }

    private fun savedJavaParameterNames(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        mixed: MixedKotlinReadResult.Available,
        requested: Set<String>,
    ): Map<String, List<String>> {
        if (requested.isEmpty() || mixed.javaPaths.isEmpty() || mixed.javaEvidence !in setOf(
                MixedKotlinJavaEvidence.SAVED_SOURCE_CLASSES, MixedKotlinJavaEvidence.SAVED_MAIN_SOURCE_CLASSES,
                MixedKotlinJavaEvidence.ATTESTED_MAIN_OUTPUT,
            )
        ) return emptyMap()
        val analysis = context.view.analysis?.analysis ?: return emptyMap()
        val savedSources = context.snapshot.files.associate { it.path to it.content }
        val javaPaths = mixed.javaPaths.filterTo(hashSetOf()) { path ->
            overlay.document(path)?.let { it.content == savedSources[path] } != false
        }
        val declarations = analysis.symbols.mapNotNull { symbol ->
            if (symbol.path !in javaPaths || symbol.recovered || symbol.evidence != JdtJavaSemanticEvidence.JDT_BINDING ||
                symbol.kind !in setOf(JdtJavaSemanticSymbolKind.METHOD, JdtJavaSemanticSymbolKind.CONSTRUCTOR)
            ) return@mapNotNull null
            val abi = symbol.jvmIdentity?.takeIf { it.kind == JdtJavaJvmIdentityKind.CALLABLE } ?: return@mapNotNull null
            if (mixed.testMainClasses?.contains(abi.ownerBinaryName) == false) return@mapNotNull null
            val identity = "${abi.ownerBinaryName}#${abi.memberName}${abi.descriptor}"
            val key = symbol.bindingKey ?: return@mapNotNull null
            if (identity in requested) identity to (symbol.path to key) else null
        }.groupBy({ it.first }, { it.second })
        val keys = declarations.values.mapNotNull { it.singleOrNull() }.toSet()
        val parameters = analysis.parameters.filter {
            it.evidence == JdtJavaSemanticEvidence.JDT_BINDING && (it.path to it.methodBindingKey) in keys
        }.groupBy { it.path to it.methodBindingKey }
        return declarations.mapNotNull { (identity, candidates) ->
            val key = candidates.singleOrNull() ?: return@mapNotNull null
            val ordered = parameters[key]?.sortedBy { it.index } ?: return@mapNotNull null
            if (ordered.indices.any { ordered[it].index != it }) return@mapNotNull null
            identity to ordered.map { it.name }
        }.toMap()
    }

    fun diagnostics(
        overlay: ImmutableEditorOverlay,
        path: Path,
        limit: Int,
        contextHash: String,
        cancellation: SemanticCancellationToken,
        analyze: (ProjectSnapshot) -> MixedKotlinReadResult,
    ): KotlinDraftAssistResult {
        if (overlay.document(path) == null) {
            return refused("kotlin.draftDocumentMissing", "Draft diagnostics require the selected Kotlin document")
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val mixed = when (val read = analyze(overlay.providerSnapshot)) {
            is MixedKotlinReadResult.Refused -> return refused(read.code, read.message)
            is MixedKotlinReadResult.Available -> read
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val compiler = when (val result = mixed.compiler) {
            is KotlinCompilerDiagnosticsResult.Refused ->
                return refused(result.reason.code ?: "kotlin.draftDiagnosticsUnavailable", result.reason.message)
            is KotlinCompilerDiagnosticsResult.Error ->
                return refused(result.failure.code ?: "kotlin.draftDiagnosticsUnavailable", result.failure.message)
            is KotlinCompilerDiagnosticsResult.Available -> result
        }
        if (compiler.attestation.process == null) {
            return refused("kotlin.draftDiagnosticsUnavailable", "The Kotlin compiler did not attest diagnostics for the draft")
        }
        if (compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR && it.location?.path != path }) {
            return refused("kotlin.draftDiagnosticsScopeIncomplete", "Compilation reports an error outside the selected Kotlin draft")
        }
        val values = compiler.diagnostics.filter { it.location?.path == path }
        val proof = compiler.attestation
        val fingerprint = hash(listOf(contextHash, overlay.baseSnapshotHash, overlay.overlayHash, "diagnostics", path.toString(),
            proof.snapshotHash, proof.toolchainProjectionHash, proof.buildProjectionHash, proof.ephemeralClasspathHash))
        return KotlinDraftAssistResult.Ready(
            KotlinDraftAssistPayload.Diagnostics(path, values.take(limit), values.size),
            fingerprint, mixed.javaEvidence.takeIf { mixed.testMainClasses != null }, mixed.draftMainDependencyScope,
        )
    }

    fun mainDependencyAssist(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        kind: KotlinDraftAssistKind,
        path: Path,
        point: SourcePosition,
        limit: Int,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        documentAuthorityVerified: Boolean,
        includeDeclaration: Boolean = true,
        includeAliases: Boolean = false,
        includeCallableReferences: Boolean = false,
        includeJavaMethodReferences: Boolean = false,
        includeJavaDrafts: Boolean = false,
    ): KotlinDraftAssistResult? {
        val sameSourceSet = scopeRefusal(overlay, path) == null
        if (kind == KotlinDraftAssistKind.REFERENCES) {
            if (MixedKotlinReadService.isOwnedTestSource(overlay.providerSnapshot, path)) return null
            return KotlinDownstreamPublicTypeRename.draftDownstreamReferences(
                context, overlay, path, point, includeDeclaration, limit, toolchain, cancellation,
                functionsOnly = sameSourceSet || includeJavaDrafts,
                includeAliases = includeAliases,
                includeCallableReferences = includeCallableReferences,
                includeJavaMethodReferences = includeJavaMethodReferences,
                includeJavaDrafts = includeJavaDrafts,
            )
        }
        if (sameSourceSet) return null
        val text = overlay.document(path)?.content ?: return null
        val line = text.splitToSequence('\n').drop(point.line).firstOrNull()?.removeSuffix("\r") ?: return null
        if (point.character > line.length || line.length > MAX_LINE_LENGTH) return null
        if (kind == KotlinDraftAssistKind.ADD_MISSING_IMPORT) {
            return KotlinDownstreamPublicTypeRename.draftImport(
                context, overlay, path, missingImportSite(line, point, text), toolchain, cancellation,
            )
        }
        if (kind == KotlinDraftAssistKind.HOVER || kind == KotlinDraftAssistKind.SIGNATURE_HELP ||
            kind == KotlinDraftAssistKind.DEFINITION
        ) {
            val call = if (kind == KotlinDraftAssistKind.SIGNATURE_HELP) memberCallSlot(text, line, point) else null
            return KotlinDownstreamPublicTypeRename.draftCallAssist(
                context, overlay, kind, path, point, call, toolchain, cancellation, documentAuthorityVerified,
            )
        }
        if (kind != KotlinDraftAssistKind.COMPLETION || point.character != line.length) return null
        val slot = receiverSlot.find(line) ?: return null
        val prefix = slot.groupValues[1]
        val replacement = SourceRange(SourcePosition(point.line, point.character - prefix.length), point)
        return KotlinDownstreamPublicTypeRename.draftCompletion(
            context, overlay, path, replacement, SourcePosition(point.line, slot.range.first), prefix, minOf(limit, MAX_PROBES),
            toolchain, cancellation, documentAuthorityVerified,
        )
    }

    fun workspaceDependencyDraftAssist(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        kind: KotlinDraftAssistKind,
        path: Path,
        point: SourcePosition,
        limit: Int,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean = true,
        includeNamedFunction: Boolean = false,
        includePropertyCallableReferences: Boolean = false,
    ): KotlinDraftAssistResult? {
        val navigation = kind == KotlinDraftAssistKind.DEFINITION || kind == KotlinDraftAssistKind.REFERENCES
        if (navigation && (MixedKotlinReadService.isOwnedTestSource(overlay.providerSnapshot, path) ||
                scopeRefusal(overlay, path) != null)
        ) return null
        val cursorProbe = when (kind) {
            KotlinDraftAssistKind.HOVER ->
                KotlinCompilerCursorProbe(SourceLocation(path, SourceRange(point, point)))
            KotlinDraftAssistKind.COMPLETION -> completionProbe(overlay, path, point)
            KotlinDraftAssistKind.DEFINITION, KotlinDraftAssistKind.REFERENCES ->
                KotlinCompilerCursorProbe(SourceLocation(path, SourceRange(point, point)), objectAliasNavigation = true)
            else -> null
        }
        val missingImport = kind == KotlinDraftAssistKind.ADD_MISSING_IMPORT
        val importSite = if (missingImport) {
            val text = overlay.document(path)?.content ?: return null
            val line = text.lineSequence().elementAtOrNull(point.line)?.removeSuffix("\r") ?: return null
            missingImportSite(line, point, text) ?: return null
        } else null
        val compiler = KotlinCompilerDiagnostics(toolchain).let {
            when {
                navigation -> it.withPropertyNavigation()
                missingImport -> it.withDraftDiagnosticRanges().withImportBindings()
                else -> it.withDocumentSignatures(path, focus = point.takeIf { kind == KotlinDraftAssistKind.SIGNATURE_HELP || kind == KotlinDraftAssistKind.HOVER })
            }
        }.let {
            if (importSite?.javaMemberQuery?.kind == JdtJavaJvmIdentityKind.FIELD) it.withExternalJavaFieldBindings() else it
        }.let { cursorProbe?.let(it::withCursorProbe) ?: it }
        return KotlinDownstreamPublicTypeRename.withWorkspaceDependencyAnalyzer(
            context, overlay.providerSnapshot, path, overlay.documents.map { it.path }.toSet(), toolchain,
            cancellation, compiler, includeJavaOnlySaved = true,
            unavailableCode = when (kind) {
                KotlinDraftAssistKind.DEFINITION -> "kotlin.draftDefinitionUnavailable"
                KotlinDraftAssistKind.REFERENCES -> "kotlin.draftCompilationUnavailable"
                KotlinDraftAssistKind.ADD_MISSING_IMPORT -> "kotlin.missingImportUnavailable"
                else -> "kotlin.workspaceDependencyCallAssistanceUnavailable"
            },
            captureImportScope = missingImport,
            importMember = importSite?.kotlinMemberQuery,
            javaImportMember = importSite?.javaMemberQuery,
            allowUnbuiltMavenOutputs = navigation,
            refuse = { refused(it.code, it.message) },
        ) { analyzer ->
            query(overlay, kind, path, point, limit, context.view.contextHash, cancellation, context, toolchain,
                analyze = analyzer, includeDeclaration = includeDeclaration, includeNamedFunction = includeNamedFunction,
                includePropertyCallableReferences = includePropertyCallableReferences, verifiedWorkspaceDependencyScope = !navigation)
        }
    }

    internal data class MemberCallSlot(
        val name: String,
        val nameRange: SourceRange,
        val argumentCount: Int,
        val activeParameter: Int?,
        val openSuffixRange: IntRange?,
    )

    private fun memberCallSlot(text: String, line: String, point: SourcePosition): MemberCallSlot? {
        val closed = memberCall.findAll(line).singleOrNull {
            val args = requireNotNull(it.groups[2])
            point.character in args.range.first..(args.range.last + 1)
        }
        if (closed != null) {
            val name = requireNotNull(closed.groups[1])
            val args = requireNotNull(closed.groups[2])
            val arguments = argument.findAll(args.value).toList()
            val active = arguments.indexOfFirst { point.character <= args.range.first + it.range.last }
                .takeIf { it >= 0 } ?: arguments.lastIndex.takeIf { it >= 0 }
            return MemberCallSlot(name.value, memberNameRange(point.line, name), arguments.size, active, null)
        }
        val tail = line.substring(point.character).trim(' ', '\t')
        if (tail.isNotEmpty() && tail != ")") return null
        val open = openMemberCall.find(line.substring(0, point.character)) ?: return null
        val offset = TextEdits.offsetOf(text, point)
        val name = requireNotNull(open.groups[1])
        val count = argument.findAll(open.groupValues[2]).count()
        return MemberCallSlot(name.value, memberNameRange(point.line, name), count, count,
            offset until offset + line.length - point.character)
    }

    private fun memberNameRange(line: Int, name: MatchGroup) =
        SourceRange(SourcePosition(line, name.range.first), SourcePosition(line, name.range.last + 1))

    fun kotlinJavaDraftReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
        includeNamedFunction: Boolean = false,
    ): KotlinDraftAssistResult {
        var javaMethod: KotlinDraftAssistResult.Ready? = null
        val result = KotlinSavedJavaJvmStaticDefinitionService.kotlinJavaDraftReferences(
            context, overlay, cursor, toolchain, cancellation, includeNamedFunction,
        ) { snapshot, compiler, analysis, javaOutputHash ->
            javaMethod = localJavaMethodReferences(context, overlay, cursor, snapshot, compiler, analysis, javaOutputHash,
                includeDeclaration, limit)
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        result.namedFunction?.let { return namedDraftReferences(overlay, it, includeDeclaration, limit) }
        val proof = when (val companion = result.companionOrRefusal) {
            is KotlinSavedJavaJvmStaticDefinition.Ready -> companion
            is KotlinSavedJavaJvmStaticDefinition.Refused -> {
                if (companion.code == "java.overlay.jvmStaticScopeUnavailable") {
                    workspaceLocalJavaReferences(context, overlay, cursor, toolchain, cancellation, includeDeclaration, limit)
                        ?.let { return it }
                }
                return refused(companion.code, companion.message)
            }
            null -> return javaMethod ?: draftReferencesUnavailable()
        }
        val snapshot = overlay.providerSnapshot
        val javaPaths = snapshot.files.filter { it.languageId == "java" }.map { it.path }.toSet()
        val locations = proof.references + listOfNotNull(proof.location.takeIf { includeDeclaration })
        val references = referencePayload(snapshot, locations, limit, javaPaths) ?: return draftReferencesUnavailable()
        val hasKotlinDrafts = context.snapshot.files.any { source ->
            source.languageId == "kotlin" && overlay.document(source.path)?.let { it.content != source.content } == true
        }
        return KotlinDraftAssistResult.Ready(references.copy(
            companionIdentity = proof.identity,
            jvmStaticBridgeIdentity = proof.bridgeIdentity,
            sameModuleJavaDraftCallersAnalyzed = !hasKotlinDrafts,
            sameModuleMixedDraftCallersAnalyzed = hasKotlinDrafts,
        ), proof.provenanceHash, null)
    }

    private fun namedDraftReferences(
        overlay: ImmutableEditorOverlay, proof: KotlinSavedJavaJvmStaticDefinitionService.NamedFunctionDefinition,
        includeDeclaration: Boolean, limit: Int,
    ): KotlinDraftAssistResult {
        val snapshot = overlay.providerSnapshot
        val javaPaths = snapshot.files.filter { it.languageId == "java" }.map { it.path }.toSet()
        val locations = proof.references + listOfNotNull(proof.location.takeIf { includeDeclaration })
        val references = referencePayload(snapshot, locations, limit, javaPaths) ?: return draftReferencesUnavailable()
        return KotlinDraftAssistResult.Ready(references.copy(namedIdentity = proof.identity, kotlinSourceName = proof.sourceName),
            proof.provenanceHash, null)
    }

    fun selectsJavaMethodCall(compiler: KotlinCompilerDiagnosticsResult.Available, cursor: SourceLocation): Boolean =
        compiler.externalCallableUsages.any { use ->
            use.propertyAccess == null && use.callableName != "<init>" && use.jvmDescriptor.startsWith("(") &&
                contains(use.location, cursor.path, cursor.range.start)
        }

    internal fun localJavaMethodReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay?,
        cursor: SourceLocation,
        snapshot: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        analysis: JdtJavaSemanticAnalysisResult,
        javaOutputHash: String,
        includeDeclaration: Boolean,
        limit: Int,
        javaCursor: Boolean = false,
    ): KotlinDraftAssistResult.Ready? {
        val bindings = localJavaMethodBindings(cursor, snapshot, compiler, analysis, javaCursor) ?: return null
        val locations = bindings.kotlinUses + bindings.javaUses + listOfNotNull(bindings.declaration.takeIf { includeDeclaration })
        val references = referencePayload(snapshot, locations, limit, bindings.javaPaths) ?: return null
        val provenance = hash(listOf(context.view.contextHash, overlay?.overlayHash ?: context.snapshot.hash,
            compiler.attestation.snapshotHash, compiler.attestation.buildProjectionHash, compiler.attestation.toolchainProjectionHash,
            compiler.attestation.ephemeralClasspathHash, javaOutputHash,
            bindings.identity.toString(), bindings.declaration.toString()) + locations.map { it.toString() })
        return KotlinDraftAssistResult.Ready(
            references.copy(javaMethodIdentity = bindings.identity, referenceSourceNames = bindings.sourceNames), provenance, null,
        )
    }

    internal data class LocalJavaMethodBindings(
        val identity: JdtJavaJvmIdentity,
        val declaration: SourceLocation,
        val kotlinUses: List<SourceLocation>,
        val javaUses: List<SourceLocation>,
        val javaPaths: Set<Path>,
        val sourceNames: Map<SourceLocation, String>,
    )

    internal fun localJavaMethodBindings(
        cursor: SourceLocation,
        snapshot: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        analysis: JdtJavaSemanticAnalysisResult,
        javaCursor: Boolean = false,
    ): LocalJavaMethodBindings? {
        val javaPaths = snapshot.files.filter { it.languageId == "java" }.mapTo(mutableSetOf()) { it.path }
        val sources = snapshot.files.associateBy { it.path }
        fun sourceLine(location: SourceLocation): String? =
            sources[location.path]?.content?.lineSequence()?.drop(location.range.start.line)?.firstOrNull()
        fun selected(location: SourceLocation) = contains(location, cursor.path, cursor.range.start)
        val jdtCalls = analysis.invocations.filter { use ->
            use.path in javaPaths && !use.methodBindingRecovered && use.evidence == JdtJavaSemanticEvidence.JDT_BINDING
        }
        val identities = if (javaCursor) {
            val declarations = analysis.symbols.asSequence().filter { symbol ->
                symbol.path in javaPaths && symbol.kind == JdtJavaSemanticSymbolKind.METHOD && !symbol.recovered &&
                    symbol.evidence == JdtJavaSemanticEvidence.JDT_BINDING && selected(SourceLocation(symbol.path, symbol.sourceRange))
            }.mapNotNull { it.jvmIdentity }
            declarations + jdtCalls.asSequence().filter { selected(SourceLocation(it.path, it.nameRange)) }
                .mapNotNull { it.methodJvmIdentity }
        } else compiler.externalCallableUsages.asSequence().filter { use ->
            use.propertyAccess == null && use.jvmDescriptor.startsWith("(") && use.callableName != "<init>" &&
                selected(use.location) && sourceLine(use.location)?.let { callAt(it, use.location.range, receiverRequired = false) } == true
        }.map { use ->
            JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, use.jvmOwner, use.callableName, use.jvmDescriptor)
        }
        val candidates = identities.distinct().mapNotNull { identity ->
            MixedKotlinReadService.localJavaMethod(analysis, javaPaths, identity)?.let { identity to it }
        }.toList()
        val (identity, declaration) = candidates.singleOrNull() ?: return null
        fun sourceToken(line: String, range: SourceRange): String? =
            if (range.start.line == range.end.line && range.end.character <= line.length) {
                line.substring(range.start.character, range.end.character)
            } else null
        fun exactMember(location: SourceLocation): Boolean =
            sourceLine(location)?.let { sourceToken(it, location.range) } == identity.memberName
        if (!exactMember(declaration)) return null

        val qualifiedOwner = identity.ownerBinaryName.replace('$', '.')
        val qualifiedMember = "$qualifiedOwner.${identity.memberName}"
        val importIdentities = setOf(qualifiedMember, "${identity.ownerBinaryName}\$${identity.memberName}")
        val importPrefix = Regex("""[ 	]*import[ 	]+${Regex.escape(qualifiedOwner)}\.""")
        val importAlias = Regex("""[ \t]+as[ \t]+($IDENTIFIER)[ \t]*(?://.*)?""")
        val aliases = compiler.externalTypeUsages.filter { it.jvmBinaryName in importIdentities }.mapNotNull { use ->
            val line = sourceLine(use.location) ?: return@mapNotNull null
            val range = use.location.range
            if (sourceToken(line, range) != identity.memberName ||
                !importPrefix.matches(line.substring(0, range.start.character))
            ) return@mapNotNull null
            val alias = importAlias.matchEntire(line.substring(range.end.character))?.groupValues?.get(1)
                ?: return@mapNotNull null
            use.location.path to alias
        }.groupBy({ it.first }, { it.second })

        val sourceNames = linkedMapOf<SourceLocation, String>()
        val kotlinUses = compiler.externalCallableUsages.filter { use ->
            use.jvmOwner == identity.ownerBinaryName && use.callableName == identity.memberName &&
                use.jvmDescriptor == identity.descriptor && use.propertyAccess == null
        }.mapNotNull { use ->
            if (sources[use.location.path]?.languageId != "kotlin") return@mapNotNull null
            val range = use.location.range
            val line = sourceLine(use.location) ?: return@mapNotNull null
            val spelling = sourceToken(line, range) ?: return@mapNotNull null
            if (!callAt(line, range, receiverRequired = false)) return@mapNotNull null
            if (spelling != identity.memberName) {
                if (spelling !in aliases[use.location.path].orEmpty() ||
                    line.substring(0, range.start.character).trimEnd().endsWith('.')
                ) return@mapNotNull null
                sourceNames[use.location] = spelling
            }
            use.location
        }
        val javaUses = jdtCalls.filter { it.methodJvmIdentity == identity }
            .mapNotNull { use -> SourceLocation(use.path, use.nameRange).takeIf(::exactMember) }
        val selectedUse = if (javaCursor) selected(declaration) || javaUses.any(::selected) else kotlinUses.any(::selected)
        if (!selectedUse) return null
        return LocalJavaMethodBindings(identity, declaration, kotlinUses, javaUses, javaPaths, sourceNames)
    }

    internal fun testLocalJavaNavigation(
        context: JavaBoundContext,
        view: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        analysis: JdtJavaSemanticAnalysisResult,
        javaOutputHash: String,
        query: MixedKotlinReadService.TestLocalJavaNavigation,
        evidence: MixedKotlinJavaEvidence,
    ): KotlinDraftAssistResult.Ready? {
        val javaCursor = view.files.any { it.path == query.cursor.path && it.languageId == "java" }
        if (query.references) return localJavaMethodReferences(
            context, query.overlay, query.cursor, view, compiler, analysis, javaOutputHash, query.includeDeclaration, query.limit,
            javaCursor = javaCursor,
        )?.copy(testJavaEvidence = evidence, testLocalJavaNavigation = true)

        if (javaCursor) {
            val identity = KotlinSavedJavaJvmStaticDefinitionService.testKotlinDefinitionIdentity(query.cursor, analysis)
                ?: return null
            val target = KotlinDownstreamPublicTypeRename.ownedTopLevelFunction(compiler, identity)?.location ?: return null
            val source = view.files.singleOrNull { it.path == target.path && it.languageId == "kotlin" } ?: return null
            if (KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(view, identity.ownerBinaryName)) {
                throw org.refactorkit.java.JavaContextAuthorityException("java.definitionKotlinBinaryAmbiguous",
                    "More than one binary origin can supply the Kotlin TEST function")
            }
            val captured = query.overlay?.authority(target.path)
            val digest = captured?.contentSha256 ?: hash(listOf(source.content))
            val origin = if (captured == null) KotlinDraftDefinitionOrigin.LOCAL_KOTLIN_SAVED
                else KotlinDraftDefinitionOrigin.LOCAL_KOTLIN_DRAFT
            val attested = compiler.attestation
            val provenance = hash(listOf(context.view.contextHash, query.overlay?.overlayHash ?: context.snapshot.hash,
                attested.snapshotHash, attested.toolchainProjectionHash, attested.buildProjectionHash,
                attested.ephemeralClasspathHash, javaOutputHash, identity.toString(), target.toString(), digest))
            return KotlinDraftAssistResult.Ready(KotlinDraftAssistPayload.Definition(target, identity, digest, origin),
                provenance, evidence, testLocalJavaNavigation = true)
        }

        val method = localJavaMethodBindings(query.cursor, view, compiler, analysis) ?: return null
        val target = view.files.singleOrNull { it.path == method.declaration.path && it.languageId == "java" } ?: return null
        val captured = query.overlay?.authority(target.path)
        val digest = captured?.contentSha256 ?: hash(listOf(target.content))
        val origin = if (captured == null) KotlinDraftDefinitionOrigin.LOCAL_JAVA_SAVED else KotlinDraftDefinitionOrigin.LOCAL_JAVA_DRAFT
        val attested = compiler.attestation
        val provenance = hash(listOf(context.view.contextHash, query.overlay?.overlayHash ?: context.snapshot.hash,
            attested.snapshotHash, attested.toolchainProjectionHash, attested.buildProjectionHash,
            attested.ephemeralClasspathHash, javaOutputHash, method.identity.toString(), method.declaration.toString(), digest))
        return KotlinDraftAssistResult.Ready(KotlinDraftAssistPayload.Definition(method.declaration, method.identity, digest, origin),
            provenance, evidence, testLocalJavaNavigation = true)
    }

    fun localJavaOverlayDefinition(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinDraftAssistResult {
        val scopeRefusal = refused("kotlin.draftSourceSetScopeUnavailable",
            "Every captured document must belong to the selected evaluated Kotlin and Java MAIN")
        val snapshot = KotlinJvmBuildModelIntegration.attach(overlay.providerSnapshot, toolchain)
        val scoped = KotlinSavedPublicJvmRename.scopedMain(snapshot, path)
        if (scoped != null) {
            if (!ownsLocalJavaCapture(scoped, overlay, path)) return scopeRefusal
            return readLocalJavaNavigation(context, path, toolchain, cancellation, scoped) {
                    sourceView, compiler, analysis, javaOutputHash ->
                localJavaDefinitionFromProof(context, overlay, path, point, sourceView, compiler, analysis, javaOutputHash)
            } ?: draftDefinitionUnavailable()
        }
        return readWorkspaceLocalJavaNavigation(context, overlay, path, toolchain, cancellation) {
                sourceView, compiler, analysis, javaOutputHash ->
            localJavaDefinitionFromProof(context, overlay, path, point, sourceView, compiler, analysis, javaOutputHash)
        } ?: scopeRefusal
    }

    private fun ownsLocalJavaCapture(scoped: ProjectSnapshot, overlay: ImmutableEditorOverlay, path: Path): Boolean {
        val scopedPaths = scoped.files.associate { it.path to it.languageId }
        return scopedPaths[path] == "kotlin" && overlay.documents.all { it.path in scopedPaths }
    }

    private fun workspaceLocalJavaReferences(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
    ): KotlinDraftAssistResult? {
        return readWorkspaceLocalJavaNavigation(context, overlay, cursor.path, toolchain, cancellation) {
                sourceView, compiler, analysis, javaOutputHash ->
            localJavaMethodReferences(context, overlay, cursor, sourceView, compiler, analysis, javaOutputHash,
                includeDeclaration, limit)
        }
    }

    private fun readWorkspaceLocalJavaNavigation(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        use: (ProjectSnapshot, KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult, String) -> KotlinDraftAssistResult?,
    ): KotlinDraftAssistResult? {
        return try {
            KotlinDownstreamPublicTypeRename.withProductionLocalJavaNavigation(
                context, overlay.providerSnapshot, path, overlay.documents.map { it.path }.toSet(),
                toolchain, cancellation, consume = use,
            )
        } catch (failure: JavaContextAuthorityException) {
            if (failure.code !in setOf("intelligence.cancelled", "kotlin.mixedJavaBinaryAmbiguous")) throw failure
            refused(failure.code, failure.message.orEmpty())
        } catch (_: JdtJavaAnalysisCancelledException) {
            cancelled()
        }
    }

    private fun readLocalJavaNavigation(
        context: JavaBoundContext,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        scoped: ProjectSnapshot,
        use: (ProjectSnapshot, KotlinCompilerDiagnosticsResult.Available, JdtJavaSemanticAnalysisResult, String) -> KotlinDraftAssistResult?,
    ): KotlinDraftAssistResult? {
        var javaAnalysis: JdtJavaSemanticAnalysisResult? = null
        val evaluation = try {
            KotlinSavedJvmCompiler.evaluate(context, scoped, path, toolchain, cancellation) { kotlin ->
                kotlin.compilerDiagnosticsWithOutput(scoped) { kotlinOutput ->
                    javaAnalysis = JavaLanguageAdapter().withDiagnosticsOverlay(scoped) { staged ->
                        JdtJavaSemanticAnalyzer().analyze(staged, cancellation, listOf(kotlinOutput))
                    }
                }
            }
        } catch (failure: JavaContextAuthorityException) {
            if (failure.code == "intelligence.cancelled" || failure.code == "kotlin.mixedJavaBinaryAmbiguous") {
                return refused(failure.code, failure.message.orEmpty())
            }
            context.authority.requireCurrent()
            return null
        } catch (_: JdtJavaAnalysisCancelledException) {
            return cancelled()
        } catch (_: IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val compiler = evaluation.value as? KotlinCompilerDiagnosticsResult.Available ?: return null
        val attested = compiler.attestation
        val javaOutputHash = evaluation.javaOutputHash ?: return null
        if (compiler.symbolFailure != null || attested.process == null || attested.snapshotHash != scoped.hash ||
            compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
        ) return null
        val java = javaAnalysis ?: return null
        return use(scoped, compiler, java, javaOutputHash)
    }

    private fun localJavaDefinitionFromProof(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        scoped: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        analysis: JdtJavaSemanticAnalysisResult,
        javaOutputHash: String,
    ): KotlinDraftAssistResult {
        val identity = externalJavaCall(overlay, path, point, compiler) ?: return draftDefinitionUnavailable()
        val javaPaths = scoped.files.filter { it.languageId == "java" }.mapTo(mutableSetOf()) { it.path }
        val target = MixedKotlinReadService.localJavaMethod(analysis, javaPaths, identity)
            ?: return draftDefinitionUnavailable()
        val source = scoped.files.singleOrNull { it.path == target.path } ?: return draftDefinitionUnavailable()
        val captured = overlay.authority(target.path)
        val digest = captured?.contentSha256 ?: hash(listOf(source.content))
        val origin = if (captured == null) KotlinDraftDefinitionOrigin.LOCAL_JAVA_SAVED else KotlinDraftDefinitionOrigin.LOCAL_JAVA_DRAFT
        val attested = compiler.attestation
        val provenance = hash(listOf(context.view.contextHash, overlay.overlayHash, attested.snapshotHash,
            attested.toolchainProjectionHash, attested.buildProjectionHash, attested.ephemeralClasspathHash, javaOutputHash,
            identity.toString(), target.toString(), digest))
        return KotlinDraftAssistResult.Ready(KotlinDraftAssistPayload.Definition(target, identity, digest, origin), provenance, null)
    }

    fun query(
        overlay: ImmutableEditorOverlay,
        kind: KotlinDraftAssistKind,
        path: Path,
        point: SourcePosition,
        limit: Int,
        contextHash: String,
        cancellation: SemanticCancellationToken,
        boundContext: JavaBoundContext,
        toolchain: KotlinSemanticToolchain,
        analyze: (ProjectSnapshot) -> MixedKotlinReadResult,
        includeDeclaration: Boolean = true,
        includeNamedFunction: Boolean = false,
        includePropertyCallableReferences: Boolean = false,
        includeJavaDrafts: Boolean = false,
        verifiedWorkspaceDependencyScope: Boolean = false,
        analyzeClean: (ProjectSnapshot) -> MixedKotlinReadResult = analyze,
    ): KotlinDraftAssistResult {
        val document = overlay.document(path) ?: return refused("kotlin.draftDocumentMissing", "The selected Kotlin buffer is required")
        if (!verifiedWorkspaceDependencyScope) scopeRefusal(overlay, path, includeJavaDrafts)?.let { return it }
        val text = document.content
        val line = text.splitToSequence('\n').drop(point.line).firstOrNull()?.removeSuffix("\r")
            ?: return shapeUnavailable()
        if (line.length > MAX_LINE_LENGTH || point.character > line.length) return shapeUnavailable()
        val offset = runCatching { TextEdits.offsetOf(text, point) }.getOrNull() ?: return shapeUnavailable()
        if (offset > 0 && offset < text.length && text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()) {
            return shapeUnavailable()
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val proofs = mutableListOf<String>()
        var testJavaEvidence: MixedKotlinJavaEvidence? = null
        fun recordProof(result: KotlinCompilerDiagnosticsResult.Available) {
            proofs += listOf(result.attestation.snapshotHash, result.attestation.toolchainProjectionHash,
                result.attestation.buildProjectionHash, result.attestation.ephemeralClasspathHash).joinToString("\u0000")
        }

        fun provenCompiler(
            mixed: MixedKotlinReadResult.Available,
            allowAmbiguousJavaCall: Boolean = false,
            allowIncompleteKotlinCall: Boolean = false,
        ): KotlinCompilerDiagnosticsResult.Available? {
            val result = mixed.compiler as? KotlinCompilerDiagnosticsResult.Available ?: return null
            val errors = result.diagnostics.filter { it.severity == Diagnostic.Severity.ERROR }
            val hasAmbiguity = allowAmbiguousJavaCall && result.ambiguousJavaCalls.isNotEmpty() &&
                errors.isNotEmpty() && errors.all { it.code == "KOTLIN_OVERLOAD_RESOLUTION_AMBIGUITY" }
            val hasIncompleteCall = allowIncompleteKotlinCall && result.incompleteKotlinCalls.isNotEmpty() && errors.isNotEmpty()
            if (result.attestation.process == null ||
                (!hasAmbiguity && !hasIncompleteCall && (result.symbolFailure != null || errors.isNotEmpty()))
            ) {
                return null
            }
            if (mixed.testMainClasses != null) testJavaEvidence = mixed.javaEvidence
            recordProof(result)
            return result
        }
        fun compile(snapshot: ProjectSnapshot): KotlinCompilerDiagnosticsResult.Available? {
            if (cancellation.isCancellationRequested()) return null
            val mixed = analyzeClean(snapshot) as? MixedKotlinReadResult.Available ?: return null
            return provenCompiler(mixed)
        }
        fun compileSignaturePlaceholder(snapshot: ProjectSnapshot): KotlinCompilerDiagnosticsResult.Available? {
            if (cancellation.isCancellationRequested()) return null
            val mixed = analyze(snapshot) as? MixedKotlinReadResult.Available ?: return null
            return provenCompiler(mixed, allowAmbiguousJavaCall = true)
        }
        fun compileIncompleteKotlinCall(snapshot: ProjectSnapshot): KotlinCompilerDiagnosticsResult.Available? {
            if (cancellation.isCancellationRequested()) return null
            val mixed = analyze(snapshot) as? MixedKotlinReadResult.Available ?: return null
            return provenCompiler(mixed, allowIncompleteKotlinCall = true)
        }
        val project = overlay.providerSnapshot
        val payload = when (kind) {
            KotlinDraftAssistKind.REFERENCES -> {
                val mixed = analyze(project) as? MixedKotlinReadResult.Available
                val compiler = mixed?.let(::provenCompiler)
                    ?: return if (cancellation.isCancellationRequested()) cancelled() else compilationUnavailable()
                val testScope = MixedKotlinReadService.isOwnedTestSource(project, path)
                if (testScope && testJavaEvidence == null) return draftReferencesUnavailable()
                val cursor = SourceLocation(path, SourceRange(point, point))
                val selectsTypeAlias = compiler.typeAliasDefinition?.references != null
                if (!selectsTypeAlias && !testScope && includeNamedFunction && KotlinSavedJavaJvmStaticDefinitionService.selectsNamedFunction(compiler, cursor)) {
                    val joined = KotlinSavedJavaJvmStaticDefinitionService.kotlinJavaDraftReferences(
                        boundContext, overlay, cursor, toolchain, cancellation, includeNamedFunction = true,
                    ) { _, _, _, _ -> }
                    joined.namedFunction?.let { return namedDraftReferences(overlay, it, includeDeclaration, limit) }
                    (joined.companionOrRefusal as? KotlinSavedJavaJvmStaticDefinition.Refused)?.let {
                        return refused(it.code, it.message)
                    }
                }
                if (!selectsTypeAlias && !testScope && selectsJavaMethodCall(compiler, cursor)) {
                    KotlinSavedJavaJvmStaticDefinitionService.kotlinLocalJavaMethodReferences(
                        boundContext, cursor, toolchain, cancellation, includeDeclaration, limit, kotlinDraft = overlay,
                    )?.let { return it }
                    workspaceLocalJavaReferences(boundContext, overlay, cursor, toolchain, cancellation, includeDeclaration, limit)
                        ?.let { return it }
                }
                val alias = typeAliasReferences(overlay, path, compiler, includeDeclaration, limit)
                if (selectsTypeAlias && alias == null) return draftReferencesUnavailable()
                alias ?: sameSourceSetReferences(overlay, path, point, compiler, includeDeclaration, limit,
                    allowJvmStatic = !testScope, includePropertyCallableReferences = includePropertyCallableReferences) {
                    declaration, identity, bridge ->
                    KotlinSavedJavaJvmStaticDefinitionService.draftJavaCallers(
                        boundContext, overlay, declaration, identity, bridge, toolchain, cancellation,
                    )?.also { proofs += it.provenanceHash }
                } ?: mixed.testMainReferences?.let { proof ->
                    val locations = proof.uses + listOfNotNull(proof.declaration.takeIf { includeDeclaration })
                    referencePayload(project, locations, limit)?.copy(testMainDeclarationAnalyzed = true)
                } ?: return draftReferencesUnavailable()
            }
            KotlinDraftAssistKind.DEFINITION -> {
                val mixed = analyze(project) as? MixedKotlinReadResult.Available
                val compiler = mixed?.let(::provenCompiler)
                val testScope = MixedKotlinReadService.isOwnedTestSource(project, path)
                if (cancellation.isCancellationRequested()) return cancelled()
                val local = if (mixed != null && compiler != null && (!testScope || testJavaEvidence != null)) {
                    typeAliasDefinition(overlay, path, compiler)
                        ?: localDefinition(overlay, path, point, compiler, allowJvmStatic = !testScope)
                        ?: localJavaDefinition(boundContext, overlay, path, point, mixed, compiler)
                        ?: mixed.testMainDefinition?.takeIf { overlay.document(it.location.path) == null }
                } else null
                if (local == null) {
                    if (testScope) return draftDefinitionUnavailable()
                    val upstreamKotlin = KotlinDownstreamPublicTypeRename.draftCallAssist(
                        boundContext, overlay, kind, path, point, null, toolchain, cancellation,
                        documentAuthorityVerified = true,
                    )
                    if (upstreamKotlin is KotlinDraftAssistResult.Ready ||
                        upstreamKotlin is KotlinDraftAssistResult.Refused && upstreamKotlin.code != "kotlin.draftDefinitionUnavailable"
                    ) return upstreamKotlin
                    return upstreamJavaDefinition(boundContext, overlay, path, point, toolchain, cancellation)
                }
                local
            }
            KotlinDraftAssistKind.ADD_MISSING_IMPORT -> {
                try {
                    missingImport(
                        overlay, path, point, line, text, boundContext, cancellation, analyze, ::compile, ::recordProof,
                    )
                        ?: return if (cancellation.isCancellationRequested()) cancelled()
                        else refused("kotlin.missingImportUnavailable", "A single compiler-proven import cannot be proposed for this draft")
                } catch (refusal: MissingImportRefusal) {
                    return refused(refusal.code, refusal.message.orEmpty())
                }
            }
            KotlinDraftAssistKind.COMPLETION -> kotlinArgumentNameCompletion(
                project, path, point, text, offset, line, limit, ::compile, ::compileIncompleteKotlinCall,
            )?.let { KotlinDraftAssistPayload.Completion(it) } ?: run {
                val lineStart = offset - point.character
                val beforeCursor = line.take(point.character)
                val receiver = receiverCallCallee.find(beforeCursor)?.groups?.get(1)
                val name = receiver ?: lexicalPrefix(beforeCursor)
                val nameEnd = completionNameEnd(line, point.character)
                val argumentStart = text.indexOfFirstFrom(lineStart + nameEnd) { !it.isWhitespace() }
                val callEnd = name?.let { callEnd(text, argumentStart) }
                if (name == null || callEnd == null) {
                    KotlinDraftAssistPayload.Completion(receiverCompletion(project, path, point, line, lineStart, text, limit, ::compile)
                        ?: lexicalCompletion(project, path, point, line, lineStart, text, limit, ::compile)
                        ?: return shapeUnavailable())
                } else {
                    val nameStart = lineStart + name.range.first
                    val callableSource = withRecoveredCallParenthesis(text, callEnd)
                    fun catalogue(placeholder: String) =
                        compile(withSource(project, path, text.replaceRange(nameStart, callEnd.offset, placeholder)))
                    val catalogue = if (receiver != null) {
                        receiverCatalogue(project, path, text, nameStart, callEnd.offset, ::compile)
                    } else {
                        // An infix operator outside the call may need a concrete String operand.
                        catalogue("kotlin.TODO()") ?: catalogue("0") ?: catalogue("\"\"")
                    } ?: return compilationUnavailable()
                    val functions = catalogue.symbols?.symbols.orEmpty().filter {
                        it.kind == Symbol.Kind.FUNCTION && it.name.startsWith(name.value) && it.name.matches(identifier) &&
                            (receiver != null || overlay.document(it.location.path) != null)
                    }.groupBy(Symbol::name)
                    val scopedFunctions = if (receiver != null) catalogue.receiverCandidates else catalogue.lexicalFunctions
                    val scopedNames = scopedFunctions.orEmpty().filterNot { it.property }.map { it.name }
                    val candidates = (scopedNames + functions.keys).distinct().filter { it.matches(identifier) }
                    val replacement = SourceRange(SourcePosition(point.line, name.range.first), SourcePosition(point.line, nameEnd))
                    val entries = buildList {
                        for (candidate in candidates.take(minOf(limit, MAX_PROBES))) {
                            if (cancellation.isCancellationRequested()) return cancelled()
                            val changed = callableSource.replaceRange(nameStart, lineStart + nameEnd, candidate)
                            val probed = withSource(project, path, changed)
                            val compiler = compile(probed) ?: continue
                            val range = SourceRange(replacement.start, SourcePosition(point.line, name.range.first + candidate.length))
                            val target = functionAt(compiler, path, range)?.takeIf { bound ->
                                functions[candidate].orEmpty().any { it.id == bound.id }
                            }
                            val detail = if (receiver != null) {
                                val shift = candidate.length - (nameEnd - name.range.first)
                                val location = SourceLocation(path, range)
                                compiler.signatureCalls.singleOrNull {
                                    (it.kotlinCallee ?: it.javaCallee) == location
                                }?.signature?.label
                                    ?: target?.let { completionSignature(compiler, path, changed, it, argumentStart + shift + 1)?.label }
                            } else {
                                target?.let { signature(probed, it)?.label }
                                    ?: compiler.lexicalCall?.takeIf { it.location == SourceLocation(path, range) }?.label
                            } ?: continue
                            add(SemanticCompletionItem(candidate, Symbol.Kind.FUNCTION, detail = detail,
                                insertText = candidate, replacementRange = replacement))
                        }
                    }
                    KotlinDraftAssistPayload.Completion(entries)
                }
            }
            KotlinDraftAssistKind.HOVER -> {
                val compiler = compile(project) ?: return compilationUnavailable()
                val value = compiler.valueHover?.takeIf { contains(it.location, path, point) }
                val calls = compiler.signatureCalls.filter { call ->
                    call.kotlinCallee?.let { contains(it, path, point) } == true
                }
                if (calls.size > 1) return shapeUnavailable()
                val call = calls.singleOrNull()
                if (value != null) {
                    if (call != null) return shapeUnavailable()
                    KotlinDraftAssistPayload.Hover(value.location.range, value.label)
                } else if (call != null) {
                    KotlinDraftAssistPayload.Hover(requireNotNull(call.kotlinCallee).range, call.signature.label)
                } else {
                    val usages = compiler.usages.filter { contains(it.location, path, point) }.distinct()
                    if (usages.size > 1) return shapeUnavailable()
                    val usage = usages.singleOrNull()
                    val target = compiler.symbols?.symbols.orEmpty().singleOrNull {
                        it.kind == Symbol.Kind.FUNCTION &&
                            if (usage == null) contains(it.location, path, point) else it.id == usage.targetId
                    }
                    if (target == null) {
                        jvmHover(compiler, path, point) ?: return shapeUnavailable()
                    } else {
                        val label = compiler.declarationSignatures[target.id]?.takeIf { usage == null }
                            ?: signature(project, target)?.label ?: return shapeUnavailable()
                        KotlinDraftAssistPayload.Hover(usage?.location?.range ?: target.location.range, label)
                    }
                }
            }
            KotlinDraftAssistKind.SIGNATURE_HELP -> {
                val slot = call.findAll(line).singleOrNull { match ->
                    val args = requireNotNull(match.groups[2])
                    point.character in args.range.first..(args.range.last + 1)
                }
                val frame by lazy { draftCallFrame(text, offset) }
                val next = text.indexOfFirstFrom(offset) { !it.isWhitespace() }
                val reachesEndInsideCall = next == text.length && frame != null
                val missingBeforeDelimiter = when (text.getOrNull(next)) {
                    ',' -> frame != null
                    '}', ']' -> frame?.let { callEnd(text, it.openOffset) }
                        ?.let { it.needsParenthesis && it.offset <= offset } == true
                    else -> false
                }
                val compiler by lazy { if (reachesEndInsideCall) null else compile(project) }
                fun closed() = compiler?.let {
                    resolvedSignature(it, path, point) ?: slot?.let { match -> closedSignature(project, path, point, match, it) }
                }
                fun repaired() = openNamedSignature(project, path, point, line, offset, text, ::compile)
                    ?: frame?.let {
                        openSignature(project, path, point, line, offset, text, it, next, ::compile, ::compileSignaturePlaceholder)
                    }
                val signature = if (missingBeforeDelimiter) repaired() ?: closed() else closed() ?: repaired()
                signature ?: return if (cancellation.isCancellationRequested()) cancelled()
                    else if (slot != null && compiler == null) compilationUnavailable() else shapeUnavailable()
            }
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val provenance = hash(listOf(contextHash, overlay.baseSnapshotHash, overlay.overlayHash, kind.name, path.toString(), point.toString()) + proofs)
        return KotlinDraftAssistResult.Ready(payload, provenance, testJavaEvidence)
    }

    private fun scopeRefusal(
        overlay: ImmutableEditorOverlay, selected: Path, includeJavaDrafts: Boolean = false,
    ): KotlinDraftAssistResult.Refused? {
        val documents = overlay.documents.map { it.path }.toSet()
        val kotlinDocuments = if (includeJavaDrafts) documents.filterNot { it.toString().endsWith(".java") }.toSet()
            else documents
        return MixedKotlinReadService.draftScopeRefusal(overlay.providerSnapshot, selected, kotlinDocuments)
            ?.let { refused(it.code, it.message) }
    }

    internal fun hash(values: List<String>): String = MessageDigest.getInstance("SHA-256")
        .digest(values.joinToString("\u0000").toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun missingImport(
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        line: String,
        text: String,
        context: JavaBoundContext,
        cancellation: SemanticCancellationToken,
        analyze: (ProjectSnapshot) -> MixedKotlinReadResult,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
        recordProof: (KotlinCompilerDiagnosticsResult.Available) -> Unit,
    ): KotlinDraftAssistPayload.AddMissingImport? {
        val site = missingImportSite(line, point, text) ?: return null
        val project = overlay.providerSnapshot
        val initial = analyze(project)
        if (initial is MixedKotlinReadResult.Refused) {
            when (initial.code) {
                "kotlin.mixedJavaBinaryAmbiguous" ->
                    throw MissingImportRefusal("kotlin.missingImportAmbiguous", "The selected source set has competing Java class origins")
                "kotlin.draftSourceSetScopeUnavailable", "kotlin.testDraftScopeUnavailable" ->
                    throw MissingImportRefusal(initial.code, initial.message)
            }
        }
        val evidence = initial as? MixedKotlinReadResult.Available ?: return null
        val observed = evidence.compiler as? KotlinCompilerDiagnosticsResult.Available ?: return null
        if (!unresolvedImportType(observed, path, site)) return null
        val scope = evidence.importScope ?: run {
            if (evidence.testMainClasses == null || evidence.javaOutputHash != null || site.receiverQualified) return null
            val placeholders = if (site.call == null) listOf(KotlinImportCatalog.NEUTRAL_TYPE)
                else listOf(KotlinImportCatalog.NEUTRAL_TYPE, "kotlin.TODO")
            placeholders.firstNotNullOfOrNull { placeholder ->
                val draft = withSource(project, path, site.neutralize(text, placeholder))
                val attempt = analyze(draft)
                if (attempt is MixedKotlinReadResult.Refused && attempt.code == "kotlin.mixedJavaBinaryAmbiguous") {
                    throw ambiguousMissingImport()
                }
                val neutral = attempt as? MixedKotlinReadResult.Available ?: return@firstNotNullOfOrNull null
                val compiler = neutral.compiler as? KotlinCompilerDiagnosticsResult.Available ?: return@firstNotNullOfOrNull null
                neutral.importScope?.takeIf {
                    neutral.javaOutputHash != null && compiler.attestation.process != null &&
                        compiler.symbolFailure == null && compiler.diagnostics.none { it.severity == Diagnostic.Severity.ERROR }
                }
            } ?: return null
        }

        val companionDraftPaths = overlay.documents.map { it.path }.toSet() - path
        fun compileText(draft: String) = compile(withSource(project, path, draft))
        val neutral by lazy { compileText(site.neutralize(text)) }
        val typeImport = if (site.receiverQualified) null else {
            val found = KotlinImportCatalog.find(project, path, site.offset, site.name, context, scope,
                companionDraftPaths, cancellation, upstreamTypes = scope.workspaceDependencyTypes) {
                // A following brace can also be the body of a declaration with a return type.
                if (site.call?.open?.let(text::getOrNull) == '{')
                    compileText(site.replaceType(text, KotlinImportCatalog.NEUTRAL_TYPE)) ?: neutral
                else neutral
            }
            when (found) {
                is KotlinImportCandidateResult.Unique -> proveImport(path, text, site, found.candidate, compile = ::compileText)
                KotlinImportCandidateResult.Ambiguous -> throw ambiguousMissingImport()
                KotlinImportCandidateResult.Unavailable -> null
            }
        }
        val memberQuery = site.kotlinMemberQuery

        val possibleLocalMember = project.files.any { file ->
            if (file.path !in scope.kotlinPaths) false
            else if (file.path == path) {
                text.lastIndexOf(site.name) != site.offset || text.indexOf(site.name) != site.offset
            } else site.name in file.content
        }
        val localMembers = if (memberQuery != null && possibleLocalMember) {
            val catalogue = if (memberQuery.kind == KotlinImportKind.EXTENSION_PROPERTY) {
                val placeholder = generateSequence("refactorKitNeutralExtension") { it + "_" }.take(MAX_PROBES)
                    .firstOrNull { name -> project.files.none { name in it.content } } ?: return null
                val neutralized = site.replaceType(text, placeholder)
                val probes = if (memberQuery.writable) sequenceOf(
                    "private var Any?.$placeholder: Any? get() = null; set(value) {}",
                ) else sequenceOf(
                    "private val Any?.$placeholder: Any? get() = null",
                    "private var Any?.$placeholder: Int get() = 0; set(value) {}",
                ) + sequenceOf("String", "Boolean", "Nothing").map {
                    "private val Any?.$placeholder: $it get() = kotlin.TODO()"
                }
                val neutralProbes = site.assignmentOperator?.let { operator ->
                    val receiver = "${placeholder}Receiver"
                    val property = "private val Any?.$placeholder: $receiver get() = $receiver()"
                    val operatorDeclaration = "private class $receiver { operator fun $operator(value: Any?) {} }"
                    sequenceOf("$property${site.eol}$operatorDeclaration") + probes
                } ?: probes
                neutralProbes.firstNotNullOfOrNull { declaration ->
                    compileText("$neutralized${site.eol}$declaration${site.eol}")?.takeIf { it.symbols != null }
                } ?: return null
            } else if (memberQuery.kind == KotlinImportKind.PROPERTY) {
                observed.takeIf { it.symbols != null }
                    ?: if (site.assignmentEnd != null) {
                        compileText(site.neutralizeAssignment(text))
                    } else {
                        val constantDeclaration = Regex("""\bconst\s+val\s+${Regex.escape(site.name)}\b""")
                        val hasConstant = project.files.any {
                            it.path in scope.kotlinPaths && constantDeclaration.containsMatchIn(it.content)
                        }
                        val ordinary = sequenceOf("kotlin.Unit", "kotlin.TODO()")
                        val literal = if (hasConstant) {
                            val annotation = line.trimStart().startsWith('@')
                            val first = if (annotation) listOf("\"\"", "0") else listOf("0", "\"\"")
                            first.asSequence() + sequenceOf("0L", "false", "'a'", "0.0F", "0.0")
                        } else emptySequence()
                        val probes = if (line.trimStart().startsWith('@') || "const " in line) literal + ordinary
                            else ordinary + literal
                        probes.firstNotNullOfOrNull { compileText(site.replaceType(text, it)) }
                    }
            } else neutral ?: compileText(site.neutralize(text, "kotlin.TODO")) ?: return typeImport
            catalogue?.let { KotlinImportCatalog.importableMembers(it, memberQuery, includeInternal = true) }.orEmpty()
        } else emptyMap()
        val javaQuery = site.javaMemberQuery
        val property = memberQuery?.takeIf { it.kind in setOf(KotlinImportKind.PROPERTY, KotlinImportKind.EXTENSION_PROPERTY) }
        val binaryMembers = if (javaQuery == null && property == null) emptyMap() else
            KotlinImportCatalog.binaryStaticMembers(context, scope.externalClasspath, javaQuery, cancellation, property) ?: return null
        val sourceMembers = KotlinImportCatalog.mergeImportableMembers(
            listOf(scope.workspaceDependencyMembers, scope.javaStaticMembers, localMembers),
        )
        if (sourceMembers.keys.any(binaryMembers::containsKey)) throw ambiguousMissingImport()
        val members = sourceMembers + binaryMembers
        if (members.size > MAX_PROBES) throw MissingImportRefusal(
            "kotlin.missingImportSearchLimit", "Too many member imports require compiler verification",
        )
        val binaryExtensionGetters = if (property?.kind == KotlinImportKind.EXTENSION_PROPERTY) {
            binaryMembers.values.flatten().toSet()
        } else emptySet()
        val binaryExtensionSetters by lazy {
            KotlinImportCatalog.binaryStaticMembers(context, scope.externalClasspath, null, cancellation,
                checkNotNull(property).copy(writable = true),
            ).orEmpty().values.flatten().toSet()
        }
        var action = typeImport
        for ((qualifiedName, bindings) in members.toSortedMap()) {
            if (cancellation.isCancellationRequested()) return null
            val candidate = KotlinImportCandidate(qualifiedName)
            val savedMainProbe = scope.savedMainExtensionProbe?.takeIf { qualifiedName in scope.workspaceDependencyMembers }
            val replay = savedMainProbe?.let { probe ->
                { draft: String -> probe(path, draft)?.also(recordProof) }
            }
            val testMainGetters = scope.workspaceDependencyMembers[qualifiedName].orEmpty()
            fun verifiedSetter(binding: JdtJavaJvmIdentity): Boolean =
                (binding !in binaryExtensionGetters || binding in binaryExtensionSetters) &&
                    (binding !in testMainGetters || scope.testMainExtensionSetterBindings?.contains(binding) != false)
            val proven = proveImport(path, text, site, candidate, memberBindings = bindings,
                savedMainCompile = replay, readWriteSetter = ::verifiedSetter, compile = ::compileText)
                ?: continue
            if (action != null && action.qualifiedName != qualifiedName) throw ambiguousMissingImport()
            action = proven
        }
        return action
    }

    private fun ambiguousMissingImport() = MissingImportRefusal(
        "kotlin.missingImportAmbiguous", "The selected name has multiple qualified JVM candidates",
    )

    fun unqualifiedJavaImportMember(overlay: ImmutableEditorOverlay, path: Path, point: SourcePosition): KotlinJavaImportQuery? {
        val text = overlay.document(path)?.content ?: return null
        val line = text.lineSequence().elementAtOrNull(point.line)?.removeSuffix("\r") ?: return null
        return missingImportSite(line, point, text)?.javaMemberQuery
    }

    fun kotlinPropertyImport(overlay: ImmutableEditorOverlay, path: Path, point: SourcePosition): KotlinPropertyImportQuery? {
        val text = overlay.document(path)?.content ?: return null
        val line = text.lineSequence().elementAtOrNull(point.line)?.removeSuffix("\r") ?: return null
        val member = missingImportSite(line, point, text)?.kotlinMemberQuery
            ?.takeIf { it.kind in setOf(KotlinImportKind.PROPERTY, KotlinImportKind.EXTENSION_PROPERTY) } ?: return null
        return KotlinPropertyImportQuery(member.name, member.writable, member.kind == KotlinImportKind.EXTENSION_PROPERTY)
    }

    internal data class ImportCall(
        val open: Int,
        val end: Int,
        val argumentRanges: List<SourceRange>,
    )

    internal data class MissingImportSite(
        val name: String,
        val start: SourcePosition,
        val offset: Int,
        val insertion: SourcePosition,
        val eol: String,
        val call: ImportCall?,
        val receiverQualified: Boolean,
        val assignmentEnd: Int? = null,
        val postfixOperatorRange: SourceRange? = null,
        val assignmentOperator: String? = null,
    ) {
        val kotlinMemberQuery: KotlinImportQuery?
            get() = when {
                call == null && !receiverQualified -> KotlinImportQuery(
                    name, KotlinImportKind.PROPERTY, writable = assignmentEnd != null,
                )
                call == null -> KotlinImportQuery(name, KotlinImportKind.EXTENSION_PROPERTY, writable = assignmentEnd != null)
                receiverQualified -> KotlinImportQuery(name, KotlinImportKind.EXTENSION)
                else -> KotlinImportQuery(name, KotlinImportKind.FUNCTION)
            }

        val javaMemberQuery: KotlinJavaImportQuery?
            get() = if (receiverQualified) null else KotlinJavaImportQuery(
                name, if (call == null) JdtJavaJvmIdentityKind.FIELD else JdtJavaJvmIdentityKind.CALLABLE,
            )

        fun replaceType(text: String, replacement: String): String = text.replaceRange(offset, offset + name.length, replacement)

        fun neutralizeAssignment(text: String): String {
            val end = checkNotNull(assignmentEnd)
            val trivia = text.substring(offset, end).map { if (it == '\n' || it == '\r') it else ' ' }
            return text.replaceRange(offset, end, trivia.joinToString(""))
        }

        fun neutralize(text: String, placeholder: String = KotlinImportCatalog.NEUTRAL_TYPE): String {
            val call = call ?: return replaceType(text, placeholder)
            if (receiverQualified) return text.replaceRange(offset, call.end, "let { $placeholder() }")

            val suffixStart = offset + name.length
            // Keep the line and column of every source occurrence outside this call.
            val suffix = text.substring(suffixStart, call.end).map { character ->
                if (character == '\r' || character == '\n') character else ' '
            }.toCharArray()
            suffix[call.open - suffixStart] = '('
            suffix[suffix.lastIndex] = ')'
            return text.replaceRange(offset, call.end, placeholder + suffix.concatToString())
        }
    }

    private fun importCall(text: String, nameEnd: Int, allowTrailingOnly: Boolean): ImportCall? {
        var open = skipArgumentTrivia(text, nameEnd)
        if (text.getOrNull(open) == '<') {
            val limit = (open + MAX_LINE_LENGTH).coerceAtMost(text.length)
            var depth = 0
            val close = importTypeArgumentTokens.findAll(text.substring(open, limit)).firstOrNull { token ->
                when (token.value) {
                    "<" -> { depth++; false }
                    ">" -> --depth == 0
                    else -> false
                }
            } ?: return null
            open = skipArgumentTrivia(text, open + close.range.last + 1)
        }

        val positional = if (text.getOrNull(open) == '(') {
            callEnd(text, open)?.takeUnless { it.needsParenthesis } ?: return null
        } else null
        if (positional == null && !allowTrailingOnly) return null
        val lambdaStart = positional?.let { skipArgumentTrivia(text, it.offset) } ?: open
        val trailing = if (text.getOrNull(lambdaStart) == '{') {
            callEnd(text, lambdaStart, '{')?.takeUnless { it.needsParenthesis } ?: return null
        } else null
        val end = trailing?.offset ?: positional?.offset ?: return null
        fun argumentRange(start: Int, end: CallEnd) = SourceRange(
            TextEdits.positionForOffset(text, start),
            TextEdits.positionForOffset(text, end.offset),
        )
        val arguments = listOfNotNull(positional?.let { argumentRange(open, it) },
            trailing?.let { argumentRange(lambdaStart, it) })
        return ImportCall(open, end, arguments)
    }

    private fun missingImportSite(line: String, point: SourcePosition, text: String): MissingImportSite? {
        val token = identifier.findAll(line).firstOrNull { point.character in it.range.first..(it.range.last + 1) }
            ?: return null
        fun identifierNeighbor(character: Char?) =
            character != null && (character.isLetterOrDigit() || character in "_$" || character == '`')
        if (identifierNeighbor(line.getOrNull(token.range.first - 1)) ||
            identifierNeighbor(line.getOrNull(token.range.last + 1))
        ) return null
        val firstToken = KotlinFileHeader.contentOffset(text) ?: return null
        val firstLine = text.lastIndexOf('\n', firstToken - 1) + 1
        if (text.substring(firstLine, firstToken).any { it != ' ' && it != '\t' }) return null
        val headerEnd = text.indexOf('\n', firstToken).takeIf { it >= 0 } ?: text.length
        val header = text.substring(firstLine, headerEnd)
        val insertionOffset = if (packageDirective.matches(header.removeSuffix("\r"))) {
            if (headerEnd == text.length) return null
            headerEnd + 1
        } else {
            val head = header.trimStart()
            if (head.startsWith("@file") || head.split(' ', '\t').firstOrNull() == "package") return null
            firstLine
        }
        val insertion = TextEdits.positionForOffset(text, insertionOffset)
        if (point.line < insertion.line) return null
        val eol = if (header.endsWith('\r')) "\r\n" else "\n"
        val start = SourcePosition(point.line, token.range.first)
        val offset = TextEdits.offsetOf(text, start)
        val call = importCall(text, offset + token.value.length,
            allowTrailingOnly = !line.take(token.range.first).trimEnd().endsWith(':'))
        val receiverQualified = hasMemberReceiver(text, offset)
        val operator = skipArgumentTrivia(text, offset + token.value.length)
        val assignmentEnd = (operator + 1).takeIf {
            call == null && text.getOrNull(operator) == '=' && text.getOrNull(it) != '='
        }
        val postfix = if (receiverQualified && call == null &&
            (text.startsWith("++", operator) || text.startsWith("--", operator))
        ) SourceRange(TextEdits.positionForOffset(text, operator), TextEdits.positionForOffset(text, operator + 2))
        else null
        val assignmentOperator = if (receiverQualified && call == null) {
            when (text.substring(operator.coerceAtMost(text.length), (operator + 2).coerceAtMost(text.length))) {
                "+=" -> "plusAssign"
                "-=" -> "minusAssign"
                "*=" -> "timesAssign"
                "/=" -> "divAssign"
                "%=" -> "remAssign"
                else -> null
            }
        } else null
        return MissingImportSite(token.value, start, offset, insertion, eol, call, receiverQualified, assignmentEnd, postfix,
            assignmentOperator)
    }

    private fun hasMemberReceiver(text: String, offset: Int): Boolean {
        val prefix = text.substring((offset - MAX_LINE_LENGTH).coerceAtLeast(0), offset)
        var end = prefix.indexOfLast { !it.isWhitespace() } + 1
        if (prefix.getOrNull(end - 1) == '.') return true
        val comments = argumentDelimiters.findAll(prefix).filter { isArgumentComment(it.value) }
            .associateBy { it.range.last + 1 }
        while (true) {
            val comment = comments[end] ?: return prefix.getOrNull(end - 1) == '.'
            end = comment.range.first
            while (end > 0 && prefix[end - 1].isWhitespace()) end--
        }
    }

    internal fun unresolvedImportType(
        observed: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        site: MissingImportSite,
    ): Boolean {
        if (observed.attestation.process == null) return false
        val errors = observed.diagnostics.filter { it.severity == Diagnostic.Severity.ERROR }
        val unresolved = errors.singleOrNull { error ->
            val location = error.location
            val unresolvedName = error.code == "KOTLIN_UNRESOLVED_REFERENCE" ||
                site.receiverQualified && error.code == "KOTLIN_UNRESOLVED_REFERENCE_WRONG_RECEIVER"
            unresolvedName && location?.path == path && location.range.start == site.start
        } ?: return false
        return errors.all { error ->
            if (error === unresolved) true
            else {
                val location = error.location
                location?.path == path && error.locationPrecision == DiagnosticLocationPrecision.EXACT_RANGE &&
                    ((location.range == site.postfixOperatorRange && error.code == unresolved.code &&
                        error.message == unresolved.message) || site.call?.argumentRanges.orEmpty().any { range ->
                        location.range.start >= range.start && location.range.end <= range.end
                    })
            }
        }
    }

    internal fun proveImport(
        path: Path,
        text: String,
        site: MissingImportSite,
        candidate: KotlinImportCandidate,
        memberBindings: Set<JdtJavaJvmIdentity> = emptySet(),
        savedMainCompile: ((String) -> KotlinCompilerDiagnosticsResult.Available?)? = null,
        readWriteSetter: ((JdtJavaJvmIdentity) -> Boolean)? = null,
        compile: (String) -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinDraftAssistPayload.AddMissingImport? {
        val owner = candidate.qualifiedName
        val insertion = site.insertion
        val edit = TextEdit(SourceRange(insertion, insertion), "${site.eol}import $owner${site.eol}")
        val corrected = TextEdits.apply(text, listOf(edit))
        val importsProperty = site.kotlinMemberQuery?.kind in setOf(KotlinImportKind.PROPERTY, KotlinImportKind.EXTENSION_PROPERTY) &&
            memberBindings.isNotEmpty()
        val importsOwnerMember = memberBindings.any { "${it.ownerBinaryName.replace('$', '.')}.${it.memberName}" == owner }
        val alias = if (site.receiverQualified || importsOwnerMember || importsProperty) {
            if (memberBindings.isEmpty()) return null
            generateSequence("refactorKitImportProbe") { it + "_" }.take(MAX_PROBES)
                .firstOrNull { it !in text } ?: return null
        } else null
        val controlText = if (alias == null) site.replaceType(text, owner) else {
            val aliasEdit = edit.copy(newText = "${site.eol}import $owner as $alias${site.eol}")
            TextEdits.apply(site.replaceType(text, alias), listOf(aliasEdit))
        }
        val repaired = compile(corrected) ?: return null
        val control = compile(controlText) ?: return null
        val repairedLocation = site.start.copy(line = site.start.line + 2)
        val controlLocation = if (alias != null) repairedLocation
            else site.start.copy(character = site.start.character + owner.length - site.name.length)
        fun binding(result: KotlinCompilerDiagnosticsResult.Available, point: SourcePosition, length: Int): JdtJavaJvmIdentity? {
            val location = SourceLocation(path, SourceRange(point, point.copy(character = point.character + length)))
            val calls = result.externalCallableUsages.filter { it.location == location }
                .map { JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, it.jvmOwner, it.callableName, it.jvmDescriptor) }
            val localUses = result.usages.filter { it.location == location }
            if (importsProperty) {
                val fields = result.externalFieldUsages.filter { it.location == location }.map {
                    JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.FIELD, it.jvmOwner, it.fieldName, it.jvmDescriptor)
                }
                val constDeclarations = localUses.mapNotNull { usage ->
                    result.declarations[usage.targetId]?.let(KotlinImportCatalog::constantField)
                }
                val write = site.assignmentEnd != null
                val extension = site.kotlinMemberQuery?.kind == KotlinImportKind.EXTENSION_PROPERTY
                fun eligibleAccess(access: KotlinCompilerPropertyAccess?) = when {
                    write -> access == KotlinCompilerPropertyAccess.WRITE
                    access == KotlinCompilerPropertyAccess.READ -> true
                    else -> extension && access == KotlinCompilerPropertyAccess.READ_WRITE
                }
                val binaryGetters = result.externalCallableUsages.mapNotNull {
                    if (it.location != location || !eligibleAccess(it.propertyAccess)) return@mapNotNull null
                    val binding = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, it.jvmOwner, it.callableName, it.jvmDescriptor)
                    binding.takeIf { identity ->
                        it.propertyAccess != KotlinCompilerPropertyAccess.READ_WRITE || readWriteSetter?.invoke(identity) != false
                    }
                }
                val sourceGetters = localUses.mapNotNull { usage ->
                    if (!eligibleAccess(usage.propertyAccess) && (write || usage.propertyAccess != null)) return@mapNotNull null
                    val declaration = result.declarations[usage.targetId] ?: return@mapNotNull null
                    KotlinImportCatalog.propertyGetter(site.name, declaration)
                }
                return (fields + constDeclarations + binaryGetters + sourceGetters).distinct().singleOrNull()?.takeIf { it in memberBindings }
            }
            if (memberBindings.isNotEmpty()) {
                val localFunctions = localUses.mapNotNull { usage ->
                    result.declarations[usage.targetId]?.let {
                        JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, it.jvmOwner, it.jvmName, it.jvmDescriptor)
                    }
                }
                return (calls + localFunctions).distinct().singleOrNull()?.takeIf { it in memberBindings }
            }
            val constructors = localUses.mapNotNull { usage ->
                result.declarations[usage.targetId]?.takeIf { it.jvmName == "<init>" }?.let {
                    JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, it.jvmOwner, it.jvmName, it.jvmDescriptor)
                }
            }
            val constructorCalls = calls.filter { it.memberName == "<init>" }
            if (constructorCalls.isNotEmpty() || constructors.isNotEmpty()) {
                return (constructorCalls + constructors).distinct().singleOrNull()?.takeIf {
                    it.ownerBinaryName == owner && it.descriptor.isNotEmpty() &&
                        (candidate.verifiedConstructors?.contains(it.descriptor) != false)
                }
            }
            val boundType = if (candidate.kotlinSymbol != null) localUses.any { it.targetId == candidate.kotlinSymbol }
                else result.externalTypeUsages.any { it.location == location && it.jvmBinaryName == owner }
            return if (boundType) JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};") else null
        }
        val binding = binding(repaired, repairedLocation, site.name.length) ?: return null
        if (binding != binding(control, controlLocation, alias?.length ?: site.name.length)) return null

        fun SourceLocation.isInsertedImport() = this.path == path && range.start.line == insertion.line + 1
        fun types(result: KotlinCompilerDiagnosticsResult.Available, importsInserted: Boolean) =
            result.externalTypeUsages.filterNot { importsInserted && it.location.isInsertedImport() }
                .map { it.location.path to it.jvmBinaryName }
        fun usages(result: KotlinCompilerDiagnosticsResult.Available, importsInserted: Boolean) =
            result.usages.filterNot { importsInserted && it.location.isInsertedImport() }
                .map { Triple(it.location.path, it.targetId, it.propertyAccess) }
        fun callables(result: KotlinCompilerDiagnosticsResult.Available) = result.externalCallableUsages.map {
            listOf(it.location.path, it.jvmOwner, it.callableName, it.jvmDescriptor, it.propertyAccess)
        }
        fun fields(result: KotlinCompilerDiagnosticsResult.Available) = result.externalFieldUsages.map {
            listOf(it.location.path, it.jvmOwner, it.fieldName, it.jvmDescriptor)
        }
        fun sameBindings(left: KotlinCompilerDiagnosticsResult.Available, right: KotlinCompilerDiagnosticsResult.Available) =
            fields(left) == fields(right) && types(left, true) == types(right, alias != null) &&
                usages(left, true) == usages(right, alias != null) && callables(left) == callables(right)
        if (!sameBindings(repaired, control)) return null
        if (savedMainCompile != null) {
            // The same getter can return an object whose overload set has changed since MAIN was built.
            val propertyLocation = SourceLocation(path, SourceRange(repairedLocation,
                repairedLocation.copy(character = repairedLocation.character + site.name.length)))
            fun operatorBindings(result: KotlinCompilerDiagnosticsResult.Available): Set<JdtJavaJvmIdentity> {
                val external = result.externalCallableUsages.filter {
                    it.location == propertyLocation && it.propertyAccess == null
                }.map { JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, it.jvmOwner, it.callableName, it.jvmDescriptor) }
                val local = result.usages.filter { it.location == propertyLocation && it.propertyAccess == null }.mapNotNull { use ->
                    val declaration = result.declarations[use.targetId] ?: return@mapNotNull null
                    if (!declaration.jvmDescriptor.startsWith("(") || "#property:" in declaration.jvmIdentity) {
                        return@mapNotNull null
                    }
                    JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner,
                        declaration.jvmName, declaration.jvmDescriptor)
                }
                return (external + local).toSet()
            }
            val savedImport = savedMainCompile(corrected) ?: return null
            val savedAlias = savedMainCompile(controlText) ?: return null
            if (binding != binding(savedImport, repairedLocation, site.name.length) ||
                binding != binding(savedAlias, controlLocation, alias?.length ?: site.name.length) ||
                operatorBindings(repaired) != operatorBindings(savedImport) ||
                !sameBindings(savedImport, savedAlias)
            ) return null
        }
        return KotlinDraftAssistPayload.AddMissingImport(path, owner, edit)
    }

    private class MissingImportRefusal(val code: String, message: String) : RuntimeException(message)

    private fun resolvedSignature(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        point: SourcePosition,
    ): KotlinDraftAssistPayload.SignatureHelp? {
        val candidates = compiler.signatureCalls.filter { call ->
            call.location.path == path && point >= call.location.range.start && point <= call.location.range.end
        }
        val selected = candidates.singleOrNull { call ->
            candidates.all { other -> call.location.range.start >= other.location.range.start &&
                call.location.range.end <= other.location.range.end }
        } ?: return null
        val active = selected.arguments.firstOrNull { point <= it.range.end } ?: selected.arguments.lastOrNull()
        return KotlinDraftAssistPayload.SignatureHelp(
            selected.signature,
            selected.trailingPositionalSlot?.takeIf { point >= it.range.start && point <= it.range.end }?.ordinal
                ?: active?.ordinal ?: selected.signature.parameters.indices.firstOrNull(),
        )
    }

    private fun closedSignature(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        slot: MatchResult,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): KotlinDraftAssistPayload.SignatureHelp? {
        val name = requireNotNull(slot.groups[1])
        val args = requireNotNull(slot.groups[2])
        val range = SourceRange(SourcePosition(point.line, name.range.first), SourcePosition(point.line, name.range.last + 1))
        val target = functionAt(compiler, path, range) ?: return null
        val signature = signature(project, target) ?: return null
        val arguments = argument.findAll(args.value).toList()
        if (arguments.size != signature.parameters.size) return null
        val active = arguments.indexOfFirst { point.character <= args.range.first + it.range.last }
            .takeIf { it >= 0 } ?: arguments.lastIndex.takeIf { it >= 0 }
        return KotlinDraftAssistPayload.SignatureHelp(signature, active)
    }

    private val argumentNamePrefix = Regex("""[a-zA-Z_][a-zA-Z_0-9]*$""")
    private val argumentEquals = Regex("""^[ \t]*=(?![=>])[ \t]*""")

    private data class ArgumentNameProbe(
        val value: String,
        val remainingArguments: List<String> = emptyList(),
    )

    private data class BinaryParameterBinding(
        val callable: KotlinCompilerExternalCallableUsage,
        val ordinal: Int,
        val detail: String,
    )

    private fun kotlinArgumentNameCompletion(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        text: String,
        offset: Int,
        line: String,
        limit: Int,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
        compileIncomplete: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): List<SemanticCompletionItem>? {
        val prefix = argumentNamePrefix.find(line.take(point.character))?.value.orEmpty()
        val start = offset - prefix.length
        val frame = draftCallFrame(text, start) ?: return null
        val nameEnd = offset - point.character + completionNameEnd(line, point.character)
        if (prefix.isEmpty() && nameEnd != offset) return null
        val equals = argumentEquals.find(text.substring(nameEnd))
        val valueStart = nameEnd + (equals?.value?.length ?: 0)
        val next = skipArgumentTrivia(text, valueStart)
        val missingValue = next == text.length || text[next] in ",)};"
        if (equals == null && !missingValue) return null

        val end = callEnd(text, frame.openOffset) ?: return null
        val closeOffset = if (end.needsParenthesis) maxOf(end.offset, valueStart) else end.offset
        val source = if (end.needsParenthesis) text.replaceRange(closeOffset, closeOffset, ")") else text
        val argumentContentEnd = maxOf(end.contentEnd, valueStart)
        val replacement = SourceRange(SourcePosition(point.line, point.character - prefix.length),
            SourcePosition(point.line, point.character + nameEnd - offset))

        fun completeArguments(insertion: String, remaining: List<String>): String {
            val updated = source.replaceRange(start, valueStart, insertion)
            if (remaining.isEmpty()) return updated

            // Append to the last argument token, before any comment on the closing delimiter.
            val endOfArguments = argumentContentEnd + insertion.length - (valueStart - start)
            val separator = if (updated.getOrNull(endOfArguments - 1) == ',') " " else ", "
            return updated.replaceRange(endOfArguments, endOfArguments, remaining.joinToString(", ", prefix = separator))
        }

        fun binaryArguments(): List<SemanticCompletionItem>? {
            val callee = SourceLocation(path, TextEdits.rangeForOffset(source, frame.nameStart, frame.callee.length))
            fun probe(insertion: String, missing: List<String> = emptyList()): BinaryParameterBinding? {
                val completed = completeArguments(insertion, missing.map { "$it = kotlin.TODO()" })
                val compiler = compile(withSource(project, path, completed)) ?: return null
                val call = compiler.signatureCalls.singleOrNull {
                    it.calleeId == null && it.kotlinCallee == callee
                } ?: return null
                val argument = call.arguments.singleOrNull { it.range.start == replacement.start } ?: return null
                if (call.variadicParameter == argument.ordinal) return null
                val identity = compiler.externalCallableUsages.singleOrNull {
                    it.location == callee && it.propertyAccess == null
                } ?: return null
                val parameter = call.signature.parameters[argument.ordinal]
                val detail = call.signature.label.substring(parameter.labelStart, parameter.labelEnd)
                return BinaryParameterBinding(identity, argument.ordinal, detail)
            }

            val value = if (missingValue) "kotlin.TODO()" else ""
            fun insertion(name: String) = if (equals == null) "$name = " else name
            fun named(name: String) = insertion(name) + source.substring(nameEnd, valueStart) + value
            fun parameterDetail(binding: BinaryParameterBinding) = binding.detail.substringBefore(": ")
            val positional = probe(value)
            val name = positional?.let(::parameterDetail)
            val labels = linkedMapOf<String, LinkedHashSet<String>>()
            if (positional != null && name != null && name.matches(identifier) && name.startsWith(prefix) &&
                probe(named(name)) == positional
            ) {
                labels.getOrPut(name) { linkedSetOf() }.add(positional.detail)
            } else {
                // An unknown label leaves the other arguments available to FIR even when their
                // order or missing values prevent a positional call from binding.
                val incomplete = source.replaceRange(start, valueStart, named(KOTLIN_ARGUMENT_LABEL_PROBE))
                val evidence = compileIncomplete(withSource(project, path, incomplete))
                val location = SourceLocation(path, TextEdits.rangeForOffset(incomplete, start, KOTLIN_ARGUMENT_LABEL_PROBE.length))
                val call = evidence?.incompleteKotlinCalls?.singleOrNull { it.location == location } ?: return null
                var attempts = 0
                for (candidate in call.candidates) {
                    for ((ordinal, parameter) in candidate.parameters.withIndex()) {
                        if (attempts >= MAX_PROBES || labels.size >= limit) break
                        if (!parameter.startsWith(prefix) || ordinal in candidate.occupied || ordinal == candidate.variadic) continue
                        attempts++
                        val missing = (candidate.required - candidate.occupied - ordinal).sorted().map(candidate.parameters::get)
                        val binding = probe(named(parameter), missing) ?: continue
                        val identity = binding.callable
                        if ("${identity.jvmOwner}#${identity.callableName}${identity.jvmDescriptor}" != candidate.identity ||
                            binding.ordinal != ordinal || parameterDetail(binding) != parameter
                        ) continue
                        labels.getOrPut(parameter) { linkedSetOf() }.add(binding.detail)
                    }
                }
            }
            if (labels.isEmpty()) return null
            val items = labels.map { (label, details) ->
                SemanticCompletionItem(label, Symbol.Kind.PARAMETER, detail = details.joinToString(" | "),
                    insertText = insertion(label), replacementRange = replacement)
            }
            val values = if (equals == null && prefix.isNotEmpty() && items.size < limit) {
                lexicalCompletion(project, path, point, line, offset - point.character, text, limit - items.size, compile).orEmpty()
            } else emptyList()
            return items + values
        }

        val constructorType = chainedConstructorType(text, frame, closeOffset)
        val typedTargets = constructorType?.let { type ->
            val castPrefix = "(kotlin.TODO() as "
            val probeText = text.replaceRange(frame.calleeStart, closeOffset, "$castPrefix$type)")
            val catalogue = compile(withSource(project, path, probeText)) ?: return@let null
            val typeName = type.removeTrailingTypeArguments().trimEnd()
            val nameStart = frame.calleeStart + castPrefix.length + typeName.length - frame.callee.length
            val location = SourceLocation(path, TextEdits.rangeForOffset(probeText, nameStart, frame.callee.length))
            val constructors = constructorsAtProbeType(catalogue, location)
            catalogue to (localSignatureCandidates(catalogue, frame.callee) + constructors).distinctBy(Symbol::id)
        }
        val targets = typedTargets ?: run {
            // The original call is probed again with its complete chain, so Kotlin infers its actual type there.
            val catalogueEnd = if (constructorType == null) closeOffset else memberChainEnd(text, closeOffset)
            signatureCatalogue(project, path, text, frame, catalogueEnd, compile)?.let { (snapshot, catalogue) ->
                val constructors = constructorsAtAlias(snapshot, catalogue, path, frame.callee)
                catalogue to (localSignatureCandidates(catalogue, frame.callee) + constructors).distinctBy(Symbol::id)
            }
        }
        val (compilerCatalogue, candidates) = targets ?: return binaryArguments()
        val parameters = candidates.flatMap { target ->
            val names = namedParameters(compilerCatalogue, target) ?: return@flatMap emptyList()
            val values = callProbeArguments(compilerCatalogue, target) ?: return@flatMap emptyList()
            val arguments = names.zip(values).toMap()
            names.mapIndexedNotNull { ordinal, name ->
                if (!name.startsWith(prefix)) return@mapIndexedNotNull null
                val value = if (missingValue) values[ordinal] else ""
                val supplied = ArgumentNameProbe(value)
                val remaining = missingNamedParameters(names, frame, name).orEmpty().map {
                    "$it = ${arguments.getValue(it)}"
                }
                val continued = supplied.copy(remainingArguments = remaining)
                Triple(name, target.id, listOf(supplied, continued).distinct())
            }
        }.groupBy { it.first }
        if (parameters.isEmpty()) return binaryArguments() ?: if (equals != null) emptyList() else null

        // With no later argument text, try filling the remaining parameters before probing the unfinished call.
        val preferContinuation = missingValue && next >= argumentContentEnd
        var trials = 0
        val proposals = buildList {
            for ((name, declarations) in parameters) {
                if (size >= limit || trials >= MAX_PROBES) break
                val insertion = if (equals == null) "$name = " else name
                val nameRange = SourceRange(replacement.start,
                    SourcePosition(point.line, replacement.start.character + name.length))
                val details = linkedSetOf<String>()
                val plans = declarations.flatMap { (_, id, probes) -> probes.map { it to id } }
                    .groupBy({ it.first }, { it.second })
                var resolvedPreferredPlan = false
                for ((probe, targets) in plans.entries.sortedBy {
                    it.key.remainingArguments.isNotEmpty() != preferContinuation
                }) {
                    if (trials >= MAX_PROBES) break
                    val preferred = probe.remainingArguments.isNotEmpty() == preferContinuation
                    if (resolvedPreferredPlan && !preferred) break
                    trials++
                    val inserted = insertion + source.substring(nameEnd, valueStart) + probe.value
                    val repaired = completeArguments(inserted, probe.remainingArguments)
                    val compiler = compile(withSource(project, path, repaired)) ?: continue
                    val value = compiler.signatureCalls.filter { it.location.path == path }.flatMap { it.arguments }
                        .singleOrNull { it.range.start == replacement.start } ?: continue
                    val proof = proveNamedSignature(compiler, path, name, nameRange, value.range.end, targets.toSet())
                        ?: continue
                    val signature = proof.signatures.single()
                    val label = signature.parameters[requireNotNull(proof.activeParameter)]
                    details += signature.label.substring(label.labelStart, label.labelEnd)
                    resolvedPreferredPlan = preferred
                }
                if (details.isNotEmpty()) {
                    add(SemanticCompletionItem(name, Symbol.Kind.PARAMETER, detail = details.joinToString(" | "),
                        insertText = insertion, replacementRange = replacement))
                }
            }
        }
        if (proposals.isEmpty()) return binaryArguments() ?: proposals.takeIf { equals != null }
        if (equals != null || prefix.isEmpty() || proposals.size >= limit) return proposals
        val values = lexicalCompletion(project, path, point, line, offset - point.character, text,
            limit - proposals.size, compile).orEmpty()
        return proposals + values
    }

    private fun openNamedSignature(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        line: String,
        offset: Int,
        text: String,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinDraftAssistPayload.SignatureHelp? {
        val name = namedArgumentStart.findAll(line.substring(0, point.character))
            .lastOrNull()?.takeIf { it.range.last + 1 == point.character }?.groups?.get(1) ?: return null
        val labelStart = SourcePosition(point.line, name.range.first)
        val labelRange = SourceRange(labelStart, SourcePosition(point.line, name.range.last + 1))
        val next = text.indexOfFirstFrom(offset) { !it.isWhitespace() }
        val delimiter = text.getOrNull(next)
        val lineTail = line.substring(point.character).trimStart()
        if (lineTail.isNotEmpty() && lineTail.first() !in setOf(')', ',')) return null
        val frame by lazy(LazyThreadSafetyMode.NONE) { draftCallFrame(text, offset - point.character + name.range.first) }
        val followingEnd = if (delimiter == ',') {
            callEnd(text, frame?.openOffset ?: return null)?.takeIf { it.offset > next } ?: return null
        } else null
        val source = withRecoveredCallParenthesis(text, followingEnd)
        val value = "kotlin.TODO()"
        val read = { argument: String, suffix: String, expected: Set<SymbolId>? ->
            val probe = withSource(project, path, source.replaceRange(offset, offset, argument + suffix))
            val compiler = compile(probe)
            if (compiler == null) null else proveNamedSignature(
                compiler, path, name.value, labelRange,
                SourcePosition(point.line, point.character + argument.length),
                expected,
            )
        }
        val close = if (delimiter == ')' || delimiter == ',') "" else ")"
        read(value, close, null)?.let { return it }
        val call = frame ?: return null
        val end = followingEnd?.offset ?: if (delimiter == ')') next + 1 else offset
        // Keep the actual values in the final probes. This pass recovers the declaration catalogue.
        val (_, catalogue) = signatureCatalogue(project, path, text, call, end, compile) ?: return null
        val candidates = localSignatureCandidates(catalogue, call.callee)
        val target = candidates.singleOrNull()
        if (target != null && delimiter != ',') {
            val parameters = namedParameters(catalogue, target) ?: return null
            val missing = missingNamedParameters(parameters, call, name.value) ?: return null
            if (missing.isEmpty()) return null
            val rest = missing.joinToString(separator = ", ", prefix = ", ") { "$it = kotlin.TODO()" }
            return read(value, rest + close, setOf(target.id))
        }
        val plans = candidates.mapNotNull { candidate ->
            val names = namedParameters(catalogue, candidate) ?: return@mapNotNull null
            val values = callProbeArguments(catalogue, candidate) ?: return@mapNotNull null
            val missing = missingNamedParameters(names, call, name.value) ?: return@mapNotNull null
            val arguments = names.zip(values).toMap()
            val rest = if (delimiter == ',') "" else missing.joinToString(separator = "") { ", $it = ${arguments.getValue(it)}" }
            (arguments.getValue(name.value) to (rest + close)) to candidate.id
        }.groupBy({ it.first }, { it.second })
        val verified = plans.entries.take(MAX_PROBES).mapNotNull { (plan, expected) ->
            val (argument, suffix) = plan
            read(argument, suffix, expected.toSet())
        }.distinct().sortedBy { it.signatures.single().label }
        if (verified.size <= 1) return verified.singleOrNull()
        val ordinals = verified.map { requireNotNull(it.activeParameter) }
        return KotlinDraftAssistPayload.SignatureHelp(
            verified.map { it.signatures.single() },
            ordinals.first(),
            ordinals.takeIf { it.distinct().size > 1 },
        )
    }

    private fun proveNamedSignature(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        name: String,
        label: SourceRange,
        valueEnd: SourcePosition,
        expected: Set<SymbolId>?,
    ): KotlinDraftAssistPayload.SignatureHelp? {
        val call = compiler.signatureCalls.singleOrNull { it.location.path == path &&
            it.arguments.any { argument -> argument.range.start == label.start && argument.range.end == valueEnd }
        } ?: return null
        val argument = call.arguments.single { it.range.start == label.start }
        if (expected == null && call.kotlinBinaryContinuation == argument.ordinal) {
            val parameter = call.signature.parameters[argument.ordinal]
            val declared = call.signature.label.substring(parameter.labelStart, parameter.labelEnd)
            if (declared.startsWith("$name: ")) {
                return KotlinDraftAssistPayload.SignatureHelp(call.signature, argument.ordinal)
            }
        }
        val symbols = compiler.symbols?.symbols ?: return null
        val target = symbols.singleOrNull { it.id == call.calleeId && it.kind in signatureCallableKinds } ?: return null
        if (expected != null) {
            if (target.id !in expected) return null
        } else if (localSignatureCandidates(compiler, target.name).size != 1) return null
        val parameter = compiler.usages.singleOrNull { it.location == SourceLocation(path, label) } ?: return null
        val declaration = symbols.singleOrNull { it.id == parameter.targetId && it.kind == Symbol.Kind.PARAMETER } ?: return null
        val identity = compiler.declarations[target.id] ?: return null
        val parameterIdentity = compiler.declarations[declaration.id] ?: return null
        if (declaration.name != name || parameterIdentity.jvmIdentity != "${parameterFamily(identity)}${argument.ordinal}") {
            return null
        }
        return KotlinDraftAssistPayload.SignatureHelp(call.signature, argument.ordinal)
    }

    private fun parameterFamily(function: org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence) =
        "${function.jvmOwner}#parameter:${function.jvmName}${function.jvmDescriptor}@"

    private fun namedParameters(compiler: KotlinCompilerDiagnosticsResult.Available, target: Symbol): List<String>? =
        signatureParameterSymbols(compiler, target)?.map { it.name }

    private fun signatureParameterSymbols(compiler: KotlinCompilerDiagnosticsResult.Available, target: Symbol): List<Symbol>? {
        val function = compiler.declarations[target.id] ?: return null
        val family = parameterFamily(function)
        val parameters = compiler.symbols?.symbols.orEmpty().filter { it.kind == Symbol.Kind.PARAMETER }.mapNotNull { symbol ->
            val identity = compiler.declarations[symbol.id]?.jvmIdentity ?: return@mapNotNull null
            if (!identity.startsWith(family)) return@mapNotNull null
            val ordinal = identity.removePrefix(family).toIntOrNull() ?: return null
            ordinal to symbol
        }.sortedBy { it.first }
        if (parameters.size !in 1..32 || parameters.withIndex().any { (ordinal, parameter) ->
                parameter.first != ordinal || !parameter.second.name.matches(identifier)
            }) return null
        return parameters.map { it.second }
    }

    private fun missingNamedParameters(parameters: List<String>, frame: DraftCallFrame, name: String): List<String>? {
        if (name !in parameters || frame.preceding.size >= parameters.size) return null
        val supplied = frame.preceding.mapIndexed { ordinal, label -> label ?: parameters[ordinal] } + name
        if (supplied.distinct().size != supplied.size || supplied.any { it !in parameters }) return null
        return parameters.filterNot { it in supplied }
    }

    private val memberSelector = Regex("""\s*(?:!!\.|\?\.|\.)(?!\.)\s*$IDENTIFIER""")

    private fun chainedConstructorType(text: String, frame: DraftCallFrame, end: Int): String? {
        if (frame.keepReceiver || memberSelector.matchAt(text, end) == null) return null
        val type = text.substring(frame.calleeStart, frame.openOffset).trim()
        return type.takeIf { draftCallCallee.matches(it.removeTrailingTypeArguments().trimEnd()) }
    }

    private fun memberChainEnd(text: String, start: Int): Int {
        var end = start
        while (end - start < MAX_LINE_LENGTH) {
            val selector = memberSelector.matchAt(text, end) ?: return end
            end = selector.range.last + 1
            val afterSelector = text.indexOfFirstFrom(end) { !it.isWhitespace() }
            if (text.getOrNull(afterSelector) == '(') {
                end = callEnd(text, afterSelector)?.takeUnless { it.needsParenthesis }?.offset ?: return end
            }
        }
        return end
    }

    private fun constructorsAtProbeType(
        catalogue: KotlinCompilerDiagnosticsResult.Available,
        location: SourceLocation,
    ): List<Symbol> {
        val target = catalogue.usages.singleOrNull { it.location == location } ?: return emptyList()
        val owner = catalogue.declarations[target.targetId]?.jvmOwner ?: return emptyList()
        return constructorsOf(catalogue, setOf(owner))
    }

    private fun constructorsAtAlias(
        snapshot: ProjectSnapshot,
        catalogue: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        name: String,
    ): List<Symbol> {
        // The token must match an expanded class recorded by K2 at the declaration or import.
        val escaped = Regex.escape(name)
        val declaration = Regex("""\btypealias\s+($escaped)(?=\s*[<=])""")
        val import = Regex("""(?m)^\h*import\h+[^\r\n;]+?\h+as\h+($escaped)(?![\w])""")
        val locations = snapshot.files.asSequence().filter { it.path.toString().endsWith(".kt") }.flatMap { source ->
            val declarations = declaration.findAll(source.content)
            val imports = if (source.path == path) import.findAll(source.content) else emptySequence()
            (declarations + imports).map {
                val selection = requireNotNull(it.groups[1])
                SourceLocation(source.path, TextEdits.rangeForOffset(source.content, selection.range.first, selection.value.length))
            }
        }.toSet()
        val owners = catalogue.usages.asSequence().filter { it.location in locations }
            .mapNotNull { catalogue.declarations[it.targetId]?.jvmOwner }.toSet()
        return constructorsOf(catalogue, owners)
    }

    private fun constructorsOf(catalogue: KotlinCompilerDiagnosticsResult.Available, owners: Set<String>): List<Symbol> =
        catalogue.symbols?.symbols.orEmpty().filter {
            it.kind == Symbol.Kind.CONSTRUCTOR && catalogue.declarations[it.id]?.jvmOwner in owners
        }

    private fun signatureCatalogue(
        project: ProjectSnapshot,
        path: Path,
        text: String,
        frame: DraftCallFrame,
        end: Int,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): Pair<ProjectSnapshot, KotlinCompilerDiagnosticsResult.Available>? =
        listOf("kotlin.TODO()", "kotlin.Unit").firstNotNullOfOrNull { placeholder ->
            val replacement = if (frame.keepReceiver) "let { $placeholder }" else placeholder
            val repaired = withSource(project, path, text.replaceRange(frame.calleeStart, end, replacement))
            compile(repaired)?.let { repaired to it }
        }

    private val signatureCallableKinds = setOf(Symbol.Kind.FUNCTION, Symbol.Kind.CONSTRUCTOR)

    private fun localSignatureCandidates(compiler: KotlinCompilerDiagnosticsResult.Available, name: String) =
        compiler.symbols?.symbols.orEmpty().filter { it.kind in signatureCallableKinds && it.name == name }

    private val concreteParameterDescriptors = mapOf(
        "Boolean" to "Z", "Byte" to "B", "Char" to "C", "Short" to "S", "Int" to "I",
        "Long" to "J", "Float" to "F", "Double" to "D", "String" to "Ljava/lang/String;",
    )

    private fun typedArgument(type: String) = "(kotlin.TODO() as kotlin.$type)"

    private fun overloadParameters(
        project: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        candidates: List<Symbol>,
    ): List<Pair<Symbol, Map<String, String>>>? {
        if (candidates.size !in 2..MAX_PROBES) return null
        return candidates.map { candidate ->
            val declaration = compiler.declarations[candidate.id] ?: return null
            val parameters = if (candidate.kind == Symbol.Kind.CONSTRUCTOR) {
                constructorParameterTypes(project, compiler, candidate) ?: return null
            } else {
                if (declaration.hasExtensionReceiver || declaration.isSuspendFunction ||
                    (!declaration.isTopLevelFunction && !isOwnedClassMember(compiler, candidate))
                ) return null
                val signature = signature(project, candidate) ?: return null
                signature.parameters.associate { span ->
                    val (name, type) = signature.label.substring(span.labelStart, span.labelEnd).split(':', limit = 2)
                    name.trim() to type.trim().removePrefix("kotlin.")
                }.takeIf { it.size == signature.parameters.size } ?: return null
            }
            val descriptor = parameters.values.map { concreteParameterDescriptors[it] ?: return null }.joinToString("")
            if (!declaration.jvmDescriptor.startsWith("($descriptor)")) return null
            candidate to parameters
        }
    }

    private val constructorParameterType = Regex("""^\s*:\s*($TYPE)\s*(?=[,)=])""")

    private fun constructorParameterTypes(
        project: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        constructor: Symbol,
    ): Map<String, String>? {
        val parameters = signatureParameterSymbols(compiler, constructor) ?: return null
        val text = project.files.singleOrNull { it.path == constructor.location.path }?.content ?: return null
        return parameters.associate { parameter ->
            if (parameter.location.path != constructor.location.path) return null
            val start = runCatching { TextEdits.offsetOf(text, parameter.location.range.end) }.getOrNull() ?: return null
            val source = text.substring(start, (start + MAX_HEADER_LENGTH).coerceAtMost(text.length))
            val type = constructorParameterType.find(source)?.groupValues?.get(1)?.removePrefix("kotlin.") ?: return null
            parameter.name to type
        }.takeIf { it.size == parameters.size }
    }

    private data class DraftCallFrame(
        val calleeStart: Int,
        val nameStart: Int,
        val openOffset: Int,
        val callee: String,
        val preceding: List<String?>,
        val keepReceiver: Boolean,
        val qualified: Boolean,
    )

    private class ArgumentFrame(val delimiter: Char, val offset: Int, val commas: MutableList<Int> = mutableListOf())

    private fun draftCallFrame(text: String, argumentStart: Int): DraftCallFrame? {
        val start = (argumentStart - MAX_LINE_LENGTH).coerceAtLeast(0)
        val fragment = text.substring(start, argumentStart)
        val stack = ArrayDeque<ArgumentFrame>()
        for (token in argumentDelimiters.findAll(fragment)) {
            when (val delimiter = token.value.singleOrNull()) {
                '(', '[', '{' -> stack.addLast(ArgumentFrame(delimiter, token.range.first))
                ')', ']', '}' -> {
                    val frame = stack.removeLastOrNull() ?: continue
                    if ("([{".indexOf(frame.delimiter) != ")]}".indexOf(delimiter)) return null
                }
                ',' -> stack.lastOrNull()?.takeIf { it.delimiter == '(' }?.commas?.add(token.range.first)
                else -> Unit
            }
        }
        val frame = stack.lastOrNull()?.takeIf { it.delimiter == '(' } ?: return null
        val slotStart = (frame.commas.lastOrNull() ?: frame.offset) + 1
        if (frame.commas.size > 31 || skipArgumentTrivia(fragment, slotStart) != fragment.length) return null
        val beforeArguments = fragment.substring(0, frame.offset)
        val calleeText = beforeArguments.removeTrailingTypeArguments()
        val ordinaryCallee = draftCallCallee.find(calleeText)
        val callee = ordinaryCallee ?: receiverCallCallee.find(calleeText) ?: return null
        val preceding = (listOf(frame.offset) + frame.commas).zipWithNext { left, right ->
            val argument = fragment.substring(left + 1, right)
            val startOfArgument = skipArgumentTrivia(argument, 0)
            if (startOfArgument == argument.length) return null
            namedArgumentStart.matchAt(argument, startOfArgument)?.groups?.get(1)?.value
        }
        val keepReceiver = ordinaryCallee == null || beforeArguments.substring(0, callee.range.first).trimEnd().endsWith('.')
        val name = requireNotNull(callee.groups[1])
        val replaceFrom = if (keepReceiver) name.range.first else callee.range.first
        return DraftCallFrame(start + replaceFrom, start + name.range.first, start + frame.offset, name.value, preceding, keepReceiver,
            keepReceiver || callee.value.contains('.'))
    }

    private fun String.removeTrailingTypeArguments(): String {
        val end = indexOfLast { !it.isWhitespace() }
        if (end < 0 || this[end] != '>') return this
        var depth = 0
        for (index in end downTo 0) {
            when (this[index]) {
                '>' -> if (getOrNull(index - 1) != '-') depth++
                '<' -> {
                    depth--
                    if (depth == 0) return substring(0, index)
                }
                ';', '=', '{', '}' -> return this
            }
        }
        return this
    }

    private fun String.indexOfFirstFrom(start: Int, predicate: (Char) -> Boolean): Int {
        for (index in start until length) if (predicate(this[index])) return index
        return length
    }

    private data class SignatureProbe(
        val snapshot: ProjectSnapshot,
        val compiler: KotlinCompilerDiagnosticsResult.Available,
        val call: KotlinCompilerSignatureCall?,
    )

    private fun openSignature(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        line: String,
        offset: Int,
        text: String,
        frame: DraftCallFrame,
        next: Int,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
        compilePlaceholder: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinDraftAssistPayload.SignatureHelp? {
        val tail = line.substring(point.character).trimStart()
        if (tail.isNotEmpty() && tail.first() !in setOf(')', ',')) return null
        if (frame.preceding.any { it != null }) return null
        val followingEnd = if (text.getOrNull(next) == ',') {
            callEnd(text, frame.openOffset)?.takeIf { it.offset > next } ?: return null
        } else null
        val hasFollowingArguments = followingEnd != null
        val hasClosingParenthesis = hasFollowingArguments || text.getOrNull(next) == ')'
        val end = followingEnd?.offset ?: if (hasClosingParenthesis) next + 1 else offset
        val source = withRecoveredCallParenthesis(text, followingEnd)
        val close = if (hasClosingParenthesis) "" else ")"
        val placeholder = listOf("kotlin.TODO()")

        fun probe(values: List<String>): SignatureProbe? {
            val insertion = values.joinToString(", ") + close
            val repaired = withSource(project, path, source.replaceRange(offset, offset, insertion))
            val compiler = (if (values == placeholder) compilePlaceholder(repaired) else compile(repaired)) ?: return null
            val inserted = SourceRange(point, SourcePosition(point.line, point.character + values.first().length))
            val call = compiler.signatureCalls.singleOrNull { candidate ->
                candidate.location.path == path && candidate.arguments.any { it.range == inserted }
            }
            return SignatureProbe(repaired, compiler, call)
        }

        fun activeOrdinal(call: KotlinCompilerSignatureCall, values: List<String>): Int {
            val endOfValue = SourcePosition(point.line, point.character + values.first().length)
            return call.arguments.single { it.range.start == point && it.range.end == endOfValue }.ordinal
        }

        fun isQualifiedJavaCall(compiler: KotlinCompilerDiagnosticsResult.Available, call: KotlinCompilerSignatureCall): Boolean {
            if (call.javaIdentity == null) return false
            return if (call.signature.label.startsWith("constructor ")) localSignatureCandidates(compiler, frame.callee).isEmpty()
                else frame.qualified
        }

        fun provenJavaContinuation(compiler: KotlinCompilerDiagnosticsResult.Available, call: KotlinCompilerSignatureCall): Boolean =
            isQualifiedJavaCall(compiler, call) && activeOrdinal(call, placeholder) in call.javaContinuationOrdinals

        fun singleContinuation(
            compiler: KotlinCompilerDiagnosticsResult.Available,
            call: KotlinCompilerSignatureCall,
        ): Boolean {
            if (provenJavaContinuation(compiler, call) ||
                activeOrdinal(call, placeholder) == call.kotlinBinaryContinuation) return true
            val candidate = localSignatureCandidates(compiler, frame.callee).singleOrNull()?.takeIf { it.id == call.calleeId }
                ?: return false
            val ordinal = call.arguments.lastOrNull()?.ordinal ?: return false
            if (call.variadicParameter == ordinal) return true
            return namedParameters(compiler, candidate)?.size == frame.preceding.size + 1
        }

        fun result(call: KotlinCompilerSignatureCall, values: List<String>) =
            KotlinDraftAssistPayload.SignatureHelp(call.signature, activeOrdinal(call, values))

        val probes = mutableMapOf<List<String>, SignatureProbe?>()
        fun cachedProbe(arguments: List<String>): SignatureProbe? {
            if (!probes.containsKey(arguments)) probes[arguments] = probe(arguments)
            return probes[arguments]
        }

        fun verifiedRepair(
            snapshot: ProjectSnapshot,
            compiler: KotlinCompilerDiagnosticsResult.Available,
        ): KotlinDraftAssistPayload.SignatureHelp? {
            val repairs = positionalRepairs(snapshot, compiler, frame) ?: return null
            val arguments = repairs.map { it.second }.distinct().singleOrNull()?.takeIf { it.isNotEmpty() } ?: return null
            val call = cachedProbe(arguments)?.call ?: return null
            return if (repairs.any { it.first == call.calleeId }) result(call, arguments) else null
        }

        fun verifiedJavaAlternatives(
            candidates: List<KotlinCompilerJavaContinuationProbe>,
            ordinal: Int,
        ): List<Pair<String, SemanticSignature>> {
            val plans = candidates.filter { it.ordinal == ordinal }.groupBy { it.type }
            if (plans.size > MAX_PROBES) return emptyList()
            return plans.mapNotNull { (type, expected) ->
                val values = listOf(typedArgument(type))
                val attempted = cachedProbe(values)?.call ?: return@mapNotNull null
                val identity = attempted.javaIdentity ?: return@mapNotNull null
                if (activeOrdinal(attempted, values) != ordinal || expected.none { it.identity == identity }) {
                    return@mapNotNull null
                }
                identity to attempted.signature
            }
        }

        fun javaContinuation(call: KotlinCompilerSignatureCall): KotlinDraftAssistPayload.SignatureHelp? {
            val ordinal = activeOrdinal(call, placeholder)
            if (ordinal in call.javaContinuationOrdinals) return result(call, placeholder)
            val alternatives = verifiedJavaAlternatives(call.javaContinuationProbes, ordinal)
                .map { it.second }.distinct().sortedBy { it.label }
            return alternatives.takeIf { it.isNotEmpty() }?.let { KotlinDraftAssistPayload.SignatureHelp(it, ordinal) }
        }

        val missingClosingParenthesis = !hasClosingParenthesis && (frame.preceding.isNotEmpty() || frame.qualified)
        if (hasFollowingArguments || missingClosingParenthesis) {
            cachedProbe(placeholder)?.let { single ->
                val call = single.call
                if (call != null) {
                    if (activeOrdinal(call, placeholder) == call.kotlinBinaryContinuation ||
                        (missingClosingParenthesis && singleContinuation(single.compiler, call))) return result(call, placeholder)
                    // A successful probe already contains the Kotlin declarations in the owning scope.
                    if (isQualifiedJavaCall(single.compiler, call) && localSignatureCandidates(single.compiler, frame.callee).isEmpty()) {
                        javaContinuation(call)?.let { return it }
                    }
                }
                if (missingClosingParenthesis) verifiedRepair(single.snapshot, single.compiler)?.let { return it }
            }
        }

        val catalogue = signatureCatalogue(project, path, text, frame, end, compile)
        catalogue?.let { (catalogueSnapshot, catalogue) ->
            if (!hasFollowingArguments) verifiedRepair(catalogueSnapshot, catalogue)?.let { return it }
            val nextOrdinal = frame.preceding.size
            val plans = localSignatureCandidates(catalogue, frame.callee).mapNotNull { target ->
                val arguments = callProbeArguments(catalogue, target) ?: return@mapNotNull null
                val inserted = if (hasFollowingArguments) arguments.getOrNull(nextOrdinal)?.let(::listOf)
                    else arguments.drop(nextOrdinal).takeIf { it.isNotEmpty() }
                inserted?.let { it to target.id }
            }.groupBy({ it.first }, { it.second })
            if (hasFollowingArguments || plans.size > 1) {
                val alternatives = plans.entries.take(MAX_PROBES).mapNotNull { (arguments, expected) ->
                    val call = cachedProbe(arguments)?.call ?: return@mapNotNull null
                    if (call.calleeId !in expected || activeOrdinal(call, arguments) != nextOrdinal) return@mapNotNull null
                    call.signature
                }.distinct().sortedBy { it.label }
                val minimum = if (hasFollowingArguments) 1 else 2
                if (alternatives.size >= minimum) return KotlinDraftAssistPayload.SignatureHelp(alternatives, nextOrdinal)
            }
        }
        val single = cachedProbe(placeholder) ?: return null
        val call = single.call
        if (call == null) {
            val inserted = SourceLocation(path, SourceRange(point, SourcePosition(point.line, point.character + placeholder.single().length)))
            val candidates = single.compiler.ambiguousJavaCalls.singleOrNull { it.argument == inserted }?.probes ?: return null
            val constructor = candidates.first().identity.substringAfter('#').startsWith("<init>(")
            if (constructor) {
                val declarations = catalogue?.second ?: return null
                if (localSignatureCandidates(declarations, frame.callee).isNotEmpty()) return null
            } else if (!frame.qualified) return null
            val ordinal = frame.preceding.size
            if (candidates.any { it.ordinal != ordinal } || candidates.map { it.type }.distinct().size != candidates.size) return null
            val verified = verifiedJavaAlternatives(candidates, ordinal)
            if (verified.map { it.first }.toSet() != candidates.map { it.identity }.toSet()) return null
            return KotlinDraftAssistPayload.SignatureHelp(verified.map { it.second }.sortedBy { it.label }, ordinal)
        }
        if (!hasFollowingArguments && singleContinuation(single.compiler, call)) return result(call, placeholder)
        if (!isQualifiedJavaCall(single.compiler, call)) return null
        return javaContinuation(call)
    }

    private fun positionalRepairs(
        snapshot: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        frame: DraftCallFrame,
    ): List<Pair<SymbolId, List<String>>>? {
        val candidates = localSignatureCandidates(compiler, frame.callee)
        val declaration = candidates.singleOrNull()
        if (declaration != null) {
            val parameterCount = namedParameters(compiler, declaration)?.size ?: return null
            val missing = parameterCount - frame.preceding.size
            if (missing <= 0) return null
            return listOf(declaration.id to List(missing) { "kotlin.TODO()" })
        }
        val family = overloadParameters(snapshot, compiler, candidates) ?: return null
        if (family.map { it.second.size }.distinct().size != 1) return null
        return family.map { (candidate, types) ->
            candidate.id to types.values.drop(frame.preceding.size).map(::typedArgument)
        }
    }

    private data class CallEnd(val offset: Int, val needsParenthesis: Boolean, val contentEnd: Int)

    private fun skipArgumentTrivia(text: String, start: Int): Int {
        var offset = start
        while (true) {
            offset = text.indexOfFirstFrom(offset) { !it.isWhitespace() }
            val comment = argumentDelimiters.matchAt(text, offset)
            if (comment == null || !isArgumentComment(comment.value)) return offset
            offset = comment.range.last + 1
        }
    }

    private fun isArgumentComment(token: String): Boolean = token.startsWith("//") || token.startsWith("/*")

    private fun withRecoveredCallParenthesis(text: String, end: CallEnd?): String =
        if (end?.needsParenthesis == true) text.replaceRange(end.offset, end.offset, ")") else text

    private fun callEnd(text: String, open: Int, opening: Char = '('): CallEnd? {
        if (text.getOrNull(open) != opening) return null
        val limit = (open + MAX_LINE_LENGTH).coerceAtMost(text.length)
        val suffix = text.substring(open, limit)
        val delimiters = ArrayDeque<Char>()
        var unscanned = 0
        var contentEnd = 0
        fun includeText(end: Int) {
            val last = suffix.substring(unscanned, end).indexOfLast { !it.isWhitespace() }
            if (last >= 0) contentEnd = unscanned + last + 1
        }

        for (token in argumentDelimiters.findAll(suffix)) {
            includeText(token.range.first)
            unscanned = token.range.last + 1
            when (val delimiter = token.value.singleOrNull()) {
                '(', '[', '{' -> delimiters.addLast(delimiter)
                ')', ']', '}' -> {
                    val opener = delimiters.lastOrNull() ?: return null
                    if ("([{".indexOf(opener) != ")]}".indexOf(delimiter)) {
                        return if (delimiters.size == 1) CallEnd(open + contentEnd, true, open + contentEnd) else null
                    }
                    delimiters.removeLast()
                    if (delimiters.isEmpty()) return CallEnd(open + unscanned, false, open + contentEnd)
                }
            }
            if (!isArgumentComment(token.value)) contentEnd = unscanned
        }
        if (limit != text.length || delimiters.size != 1) return null
        includeText(suffix.length)
        return CallEnd(open + contentEnd, true, open + contentEnd)
    }

    fun completionProbe(overlay: ImmutableEditorOverlay, path: Path, point: SourcePosition): KotlinCompilerCursorProbe? {
        val line = overlay.document(path)?.content?.lineSequence()?.elementAtOrNull(point.line) ?: return null
        val before = line.getOrNull(point.character - 1) ?: return null
        if (!before.isLetterOrDigit() && before !in "._ \t") return null
        if (point.character > line.length) return null
        val beforeCursor = line.take(point.character)
        val receiver = receiverCompletionSlot.find(beforeCursor)?.groups?.get(1)
        val prefix = receiver ?: lexicalPrefix(beforeCursor) ?: return null
        val start = SourcePosition(point.line, prefix.range.first)
        val anchor = SourceLocation(path, SourceRange(start, start))
        return if (receiver == null) KotlinCompilerCursorProbe(anchor, lexicalPrefix = prefix.value)
        else KotlinCompilerCursorProbe(anchor, receiverPrefix = prefix.value)
    }

    private fun completionNameEnd(line: String, cursor: Int): Int =
        cursor + line.drop(cursor).takeWhile { it == '_' || it.isLetterOrDigit() }.length

    private fun lexicalPrefix(beforeCursor: String): MatchGroup? =
        lexicalCompletionSlot.find(beforeCursor)?.groups?.get(1)?.takeUnless {
            beforeCursor.substring(0, it.range.first).trimEnd().endsWith('.')
        }

    private fun lexicalCompletion(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        line: String,
        lineStart: Int,
        text: String,
        limit: Int,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): List<SemanticCompletionItem>? {
        val prefix = lexicalPrefix(line.take(point.character)) ?: return null
        val end = completionNameEnd(line, point.character)
        if (line.drop(end).trimStart().startsWith('(')) return null
        val start = prefix.range.first
        val replacement = SourceRange(SourcePosition(point.line, start), SourcePosition(point.line, end))
        fun probe(insertion: String) =
            compile(withSource(project, path, text.replaceRange(lineStart + start, lineStart + end, insertion)))
        val catalogue = probe("kotlin.TODO()") ?: probe("0") ?: probe("\"\"") ?: return null
        val values = catalogue.lexicalCandidates ?: return null
        val candidates = values.map { KotlinCompilerReceiverCandidate(it, property = true, emptyList()) } +
            catalogue.lexicalFunctions.orEmpty()
        return candidates.asSequence().take(MAX_PROBES).mapNotNull { candidate ->
            val name = candidate.name
            if (!name.matches(identifier)) return@mapNotNull null
            val token = SourceLocation(path, SourceRange(replacement.start, SourcePosition(point.line, start + name.length)))
            if (candidate.property) {
                val binding = probe(name)?.valueHover?.takeIf { it.location == token } ?: return@mapNotNull null
                SemanticCompletionItem(name, binding.kind, detail = binding.label, insertText = name, replacementRange = replacement)
            } else {
                val args = candidate.argumentTypes.map { if (it.isEmpty()) "kotlin.TODO()" else typedArgument(it) }
                val invocation = args.joinToString(", ", "$name(", ")")
                val binding = probe(invocation)?.lexicalCall?.takeIf { it.location == token } ?: return@mapNotNull null
                SemanticCompletionItem(name, Symbol.Kind.FUNCTION, detail = binding.label,
                    insertText = if (args.isEmpty()) "$name()" else name, replacementRange = replacement)
            }
        }.distinct().take(limit).toList()
    }

    private fun receiverCatalogue(
        project: ProjectSnapshot,
        path: Path,
        text: String,
        start: Int,
        end: Int,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinCompilerDiagnosticsResult.Available? {
        fun probe(source: String, member: String) = compile(withSource(project, path, source.replaceRange(start, end, member)))

        val dot = text.lastIndexOf('.', start - 1)
        val qualifier = if (dot >= 0 && text.getOrNull(dot - 1) != '?' &&
            text.substring(dot + 1, start).all { it == ' ' || it == '\t' }
        ) text.replaceRange(dot, dot + 1, " ") else null

        val receiverLine = if (dot < 0) "" else text.subSequence(text.lastIndexOf('\n', dot - 1) + 1, dot)

        // These source shapes only affect probe order. K2 still has to resolve
        // the receiver and compile the final completion in the original context.
        val stringLiteral = "\"\""
        val operator = arithmeticAfterReceiver.matchAt(text, end)
        val rightOperand = arithmeticBeforeReceiver.containsMatchIn(receiverLine)
        val integerLiteral = "0"
        val declaredNumericType = arithmeticResultType.find(receiverLine)?.groupValues?.get(1)
        val typedLiteral = arithmeticLiteralsByType[declaredNumericType]
        val numericLiteral = typedLiteral ?: integerLiteral
        val firstOperand = operator?.let {
            val preferString = it.groupValues[1] == "+" && typedLiteral == null &&
                signedNumericOperand.matchAt(text, it.range.last + 1) == null
            if (preferString) stringLiteral else numericLiteral
        } ?: numericLiteral.takeIf { rightOperand }
        val ordinaryOperands = listOf("kotlin.TODO()", "it", stringLiteral)
        val operands = if (firstOperand == null) ordinaryOperands else
            listOf(firstOperand) + ordinaryOperands.filterNot { it == firstOperand }
        fun staticProbe(operand: String) =
            qualifier?.let { probe(it, "::class.let { $operand }") }?.takeIf { it.receiverCandidates != null }

        val preferEarlyStaticProbe = qualifier != null && classLikeReceiverSuffix.containsMatchIn(receiverLine)
        var stringFallback: KotlinCompilerDiagnosticsResult.Available? = null
        for ((index, operand) in operands.withIndex()) {
            val result = probe(text, "let { $operand }")
            if (result != null) {
                if (operand != firstOperand || result.receiverCandidates != null) return result
                // Only the original string probe can serve as an ordinary fallback
                // when the early probe compiled without receiver evidence.
                if (operand == stringLiteral) stringFallback = result
            }
            // Even an uppercase identifier can be a value. Give the ordinary
            // receiver its first probe before prioritizing the class literal.
            if (index == 0 && preferEarlyStaticProbe) staticProbe(operand)?.let { return it }
        }
        stringFallback?.let { return it }
        // Keep the remaining class-literal probes for aliases and unusual names.
        for (operand in if (preferEarlyStaticProbe) operands.drop(1) else operands) {
            staticProbe(operand)?.let { return it }
        }
        // When surrounding syntax does not supply the expected type, try the
        // remaining numeric literals only in the recognized arithmetic shapes.
        val numericOperands = listOf(numericLiteral, integerLiteral)
        val fallbacks = if (operator != null || rightOperand) numericOperands + arithmeticLiteralsByType.values else numericOperands
        for (operand in fallbacks.distinct()) {
            if (operand == firstOperand) continue
            probe(text, "let { $operand }")?.takeIf { it.receiverCandidates != null }?.let { return it }
            staticProbe(operand)?.let { return it }
        }
        return null
    }

    private fun receiverCompletion(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        line: String,
        lineStart: Int,
        text: String,
        limit: Int,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): List<SemanticCompletionItem>? {
        val prefix = receiverCompletionSlot.find(line.take(point.character))?.groups?.get(1) ?: return null
        val start = prefix.range.first
        val endColumn = completionNameEnd(line, point.character)
        val endOffset = lineStart + endColumn
        val replacement = SourceRange(SourcePosition(point.line, start), SourcePosition(point.line, endColumn))
        val catalogue = receiverCatalogue(project, path, text, lineStart + start, endOffset, compile)
        val receiver = catalogue?.receiverCandidates
        if (!receiver.isNullOrEmpty()) {
            val verified = receiver.asSequence().take(MAX_PROBES).mapNotNull { candidate ->
                if (!candidate.name.matches(identifier)) return@mapNotNull null
                val args = candidate.argumentTypes.map { if (it.isEmpty()) "kotlin.TODO()" else typedArgument(it) }
                val expression = if (candidate.property) candidate.name else args.joinToString(", ", "${candidate.name}(", ")")
                val changed = text.replaceRange(lineStart + start, endOffset, expression)
                val compiler = compile(withSource(project, path, changed)) ?: return@mapNotNull null
                val token = SourceRange(replacement.start, SourcePosition(point.line, start + candidate.name.length))
                if (candidate.property) {
                    val evidence = compiler.valueHover?.takeIf { it.location == SourceLocation(path, token) } ?: return@mapNotNull null
                    SemanticCompletionItem(candidate.name, Symbol.Kind.PROPERTY, detail = evidence.label,
                        insertText = candidate.name, replacementRange = replacement)
                } else {
                    val location = SourceLocation(path, token)
                    val call = compiler.signatureCalls.singleOrNull { (it.kotlinCallee ?: it.javaCallee) == location }
                        ?: return@mapNotNull null
                    val insertion = if (args.isEmpty() && call.signature.parameters.isEmpty()) "${candidate.name}()" else candidate.name
                    SemanticCompletionItem(candidate.name, Symbol.Kind.FUNCTION, detail = call.signature.label,
                        insertText = insertion, replacementRange = replacement)
                }
            }.distinct().take(limit).toList()
            if (verified.isNotEmpty()) return verified
        }
        if (point.character != line.length) return null
        val ordinaryReceiver = receiverSlot.find(line)
        val legacyCatalogue = if (ordinaryReceiver == null) {
            catalogue
        } else {
            val repaired = text.replaceRange(lineStart + ordinaryReceiver.range.first, endOffset, "kotlin.TODO()")
            compile(withSource(project, path, repaired))
        } ?: return null
        val candidates = legacyCatalogue.symbols?.symbols.orEmpty().asSequence()
            .filter { it.kind == Symbol.Kind.FUNCTION && it.name.startsWith(prefix.value) && it.name.matches(identifier) }
            .groupBy(Symbol::name)
        val groups = candidates.toSortedMap().asSequence()
        val withoutArguments = groups.filter { (_, declarations) ->
            declarations.any { legacyCatalogue.declarations[it.id]?.jvmDescriptor?.startsWith("()") == true }
        }.map { (name, _) -> name to emptyList<String>() }
        val withArguments = groups.flatMap { (name, declarations) ->
            declarations.mapNotNull { callProbeArguments(legacyCatalogue, it) }.distinct()
                .sortedWith(compareBy<List<String>> { it.size }.thenBy { it.joinToString() })
                .map { arguments -> name to arguments }
        }
        return (withoutArguments + withArguments).take(MAX_PROBES).mapNotNull { (name, arguments) ->
            val invocation = arguments.joinToString(", ", "$name(", ")")
            val changed = text.replaceRange(lineStart + start, endOffset, invocation)
            val compiler = compile(withSource(project, path, changed)) ?: return@mapNotNull null
            val range = SourceRange(replacement.start, SourcePosition(point.line, start + name.length))
            val bound = functionAt(compiler, path, range)?.takeIf { bound -> candidates.getValue(name).any { declaration -> declaration.id == bound.id } }
                ?: return@mapNotNull null
            val signature = completionSignature(compiler, path, changed, bound, lineStart + start + name.length + 1)
                ?: return@mapNotNull null
            val insertion = if (signature.parameters.isEmpty()) "$name()" else name
            SemanticCompletionItem(name, Symbol.Kind.FUNCTION, detail = signature.label, insertText = insertion, replacementRange = replacement)
        }.distinct().take(limit).toList()
    }

    private val concreteParameterTypes = concreteParameterDescriptors.entries.associate { (type, descriptor) -> descriptor to type }
    private val concreteParameterDescriptor = Regex("Ljava/lang/String;|[ZBCSIJFD]")

    private fun callProbeArguments(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        function: Symbol,
    ): List<String>? {
        val declaration = compiler.declarations[function.id] ?: return null
        val descriptor = declaration.jvmDescriptor.substringBefore(')').removePrefix("(")
        if (descriptor.isEmpty()) return null
        val parameters = namedParameters(compiler, function) ?: return null
        val descriptors = concreteParameterDescriptor.findAll(descriptor).map { it.value }.toList()
        if (descriptors.size == parameters.size && descriptors.joinToString("") == descriptor) {
            return descriptors.map { typedArgument(concreteParameterTypes.getValue(it)) }
        }
        return parameters.map { "kotlin.TODO()" }
    }

    private fun completionSignature(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        text: String,
        target: Symbol,
        argumentStart: Int,
    ): SemanticSignature? = compiler.signatureCalls.singleOrNull {
        it.calleeId == target.id && it.location.path == path && TextEdits.offsetOf(text, it.location.range.start) == argumentStart
    }?.signature

    private fun jvmHover(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        point: SourcePosition,
    ): KotlinDraftAssistPayload.Hover? {
        val calls = compiler.externalCallableUsages.filter { contains(it.location, path, point) }.distinct()
        if (calls.isNotEmpty()) {
            val call = calls.singleOrNull()?.takeIf { it.jvmDescriptor.isNotBlank() } ?: return null
            return KotlinDraftAssistPayload.Hover(call.location.range, "${call.jvmOwner}#${call.callableName}${call.jvmDescriptor}")
        }
        val type = compiler.externalTypeUsages.filter { contains(it.location, path, point) }.distinct().singleOrNull()
            ?: return null
        return KotlinDraftAssistPayload.Hover(type.location.range, type.jvmBinaryName)
    }

    internal fun withSource(snapshot: ProjectSnapshot, path: Path, content: String): ProjectSnapshot =
        snapshot.copy(files = snapshot.files.map { if (it.path == path) it.copy(content = content) else it })

    private fun contains(location: SourceLocation, path: Path, point: SourcePosition) =
        location.path == path && point >= location.range.start && point < location.range.end

    private fun functionAt(result: KotlinCompilerDiagnosticsResult.Available, path: Path, range: SourceRange): Symbol? {
        val target = result.usages.filter { it.location == SourceLocation(path, range) }.map { it.targetId }.distinct().singleOrNull()
            ?: return null
        return result.symbols?.symbols?.singleOrNull { it.id == target && it.kind == Symbol.Kind.FUNCTION }
    }

    private fun sameSourceSetReferences(
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        includeDeclaration: Boolean,
        limit: Int,
        allowJvmStatic: Boolean,
        includePropertyCallableReferences: Boolean,
        savedJavaCallers: (SourceLocation, JdtJavaJvmIdentity, JdtJavaJvmIdentity) ->
            KotlinSavedJavaJvmStaticDefinitionService.DraftJavaCallers?,
    ): KotlinDraftAssistPayload.References? {
        val snapshot = overlay.providerSnapshot
        val selectedUsages = compiler.usages.filter { contains(it.location, path, point) }
        val selectedIds = selectedUsages.map { it.targetId }.toSet()
        val symbols = compiler.symbols?.symbols ?: return null
        val selected = symbols.filter { it.id in selectedIds || contains(it.location, path, point) }
        val constructorProperty = if (selectedUsages.isEmpty()) constructorPropertyDeclaration(compiler, selected) else null
        val target = constructorProperty ?: selected.map { symbol ->
            if (symbol.kind != Symbol.Kind.CONSTRUCTOR) symbol
            else {
                val owner = compiler.declarations[symbol.id]?.jvmOwner ?: return null
                localClassOwner(compiler, symbol.location.path, owner) ?: return null
            }
        }.distinctBy { it.id }.singleOrNull() ?: return null
        val declaration = compiler.declarations[target.id] ?: return null
        val mutableKind = navigablePropertyKind(declaration)?.takeIf { it.isMutable }
        val objectMember = compiler.usages.any { it.targetId == target.id && it.objectMemberAlias } &&
            isOwnedObjectMember(compiler, target, declaration)
        val companionIdentity = if (target.kind == Symbol.Kind.FUNCTION &&
            !declaration.isTopLevelFunction && isOwnedCompanionFunction(snapshot, compiler, target, declaration, allowJvmStatic)
        ) callableIdentity(declaration) else null
        val ids = when (target.kind) {
            Symbol.Kind.FUNCTION -> {
                if (companionIdentity != null) {
                    if (!contains(target.location, path, point) && selectedUsages.none {
                            it.targetId == target.id && draftCallAt(overlay, it.location, receiverRequired = !it.objectMemberAlias)
                        }
                    ) return null
                } else if (!declaration.isTopLevelFunction &&
                    (!declaration.jvmDescriptor.startsWith("(") ||
                        !(objectMember || isOwnedClassMember(compiler, target, allowInternalFunction = true)))
                ) return null
                setOf(target.id)
            }
            Symbol.Kind.PROPERTY -> {
                if (navigablePropertyKind(declaration) == null) return null
                if (mutableKind != null && selectedUsages.any {
                    it.targetId == target.id && it.propertyAccess != KotlinCompilerPropertyAccess.IMPORT &&
                        it.propertyAccess.toDraftAccess() == null
                }) return null
                if (!declaration.isTopLevelDeclaration) {
                    if (!(objectMember || isOwnedClassMember(compiler, target))) return null
                    if (!declaration.isDelegatedProperty && !contains(target.location, path, point) &&
                        selectedUsages.none { it.targetId == target.id &&
                            (it.objectMemberAlias || it.propertyAccess == KotlinCompilerPropertyAccess.CALLABLE_REFERENCE ||
                                draftPropertyReceiverAt(overlay, it.location))
                        }
                    ) return null
                }
                setOf(target.id)
            }
            Symbol.Kind.CLASS -> {
                if (!declaration.isTopLevelDeclaration) return null
                if (declaration.isValueClass) {
                    setOf(target.id)
                } else {
                    val constructor = symbols.singleOrNull {
                        it.kind == Symbol.Kind.CONSTRUCTOR && it.location.path == target.location.path &&
                            compiler.declarations[it.id]?.jvmOwner == declaration.jvmOwner
                    } ?: return null
                    val evidence = compiler.declarations[constructor.id] ?: return null
                    if (evidence.jvmName != "<init>" || evidence.jvmDescriptor != "(I)V" ||
                        !explicitPrimaryConstructor(snapshot, target.location, constructor.location)
                    ) return null
                    setOf(target.id, constructor.id)
                }
            }
            else -> return null
        }

        val uses = compiler.usages.filter {
            it.targetId in ids && it.propertyAccess != KotlinCompilerPropertyAccess.IMPORT &&
                (includePropertyCallableReferences || it.propertyAccess != KotlinCompilerPropertyAccess.CALLABLE_REFERENCE)
        }.let { targetUses ->
            if (companionIdentity == null) targetUses else {
                val sources = snapshot.files.associateBy { it.path }
                val lines = mutableMapOf<Path, List<String>>()
                targetUses.filter { use ->
                    val pathLines = lines.getOrPut(use.location.path) { sources[use.location.path]?.content?.lines().orEmpty() }
                    val range = use.location.range
                    val line = pathLines.getOrNull(range.start.line) ?: return@filter false
                    callAt(line, range, receiverRequired = !use.objectMemberAlias)
                }
            }
        }
        val declarationLocation = target.location.takeIf { includeDeclaration }
        val mutableProperty = mutableKind?.let { kind ->
            val accesses = buildMap<SourceLocation, KotlinDraftPropertyReferenceAccess> {
                uses.forEach { use ->
                    use.propertyAccess.toDraftAccess()?.let { put(use.location, it) }
                }
                declarationLocation?.let { put(it, KotlinDraftPropertyReferenceAccess.DECLARATION) }
            }
            KotlinDraftMutablePropertyReferences(kind, accesses)
        }
        val locations = mutableProperty?.accesses?.keys?.toList() ?: uses.map { it.location } + listOfNotNull(declarationLocation)
        val paths = locations.mapTo(mutableSetOf(path, target.location.path)) { it.path }
        if (MixedKotlinReadService.draftScopeRefusal(snapshot, path, paths) != null) return null
        val bridgeIdentity = companionIdentity?.let { jvmStaticBridgeIdentity(declaration) }
        val java = if (companionIdentity != null && bridgeIdentity != null)
            savedJavaCallers(target.location, companionIdentity, bridgeIdentity) else null
        val javaPaths = java?.locations.orEmpty().map { it.path }.toSet()
        return referencePayload(snapshot, locations + java?.locations.orEmpty(), limit, javaPaths)?.copy(
            mutableProperty = mutableProperty, companionIdentity = companionIdentity,
            jvmStaticBridgeIdentity = bridgeIdentity, sameModuleSavedJavaCallersAnalyzed = java != null,
        )
    }

    private fun KotlinCompilerPropertyAccess?.toDraftAccess(): KotlinDraftPropertyReferenceAccess? = when (this) {
        KotlinCompilerPropertyAccess.READ -> KotlinDraftPropertyReferenceAccess.READ
        KotlinCompilerPropertyAccess.WRITE -> KotlinDraftPropertyReferenceAccess.WRITE
        KotlinCompilerPropertyAccess.READ_WRITE -> KotlinDraftPropertyReferenceAccess.READ_WRITE
        KotlinCompilerPropertyAccess.CALLABLE_REFERENCE -> KotlinDraftPropertyReferenceAccess.CALLABLE_REFERENCE
        KotlinCompilerPropertyAccess.UNSUPPORTED, KotlinCompilerPropertyAccess.IMPORT, null -> null
    }

    private fun constructorPropertyDeclaration(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        candidates: List<Symbol>,
    ): Symbol? {
        if (candidates.size != 2) return null
        val property = candidates.singleOrNull { it.kind == Symbol.Kind.PROPERTY } ?: return null
        val parameter = candidates.singleOrNull { it.kind == Symbol.Kind.PARAMETER } ?: return null
        val propertyEvidence = compiler.declarations[property.id] ?: return null
        val parameterEvidence = compiler.declarations[parameter.id] ?: return null
        return property.takeIf {
            propertyEvidence.plainPropertyKind in setOf(KotlinPlainPropertyKind.CONSTRUCTOR, KotlinPlainPropertyKind.MUTABLE_CONSTRUCTOR) &&
                parameter.location == property.location && parameter.name == property.name &&
                parameterEvidence.jvmName == "<init>" && parameterEvidence.jvmOwner == propertyEvidence.jvmOwner
        }
    }

    internal fun referencePayload(
        snapshot: ProjectSnapshot,
        locations: List<SourceLocation>,
        limit: Int,
        savedJavaPaths: Set<Path> = emptySet(),
    ): KotlinDraftAssistPayload.References? {
        val all = locations.distinct().sortedWith(
            compareBy({ it.path.toString() }, { it.range.start }, { it.range.end }),
        )
        val returned = all.take(limit)
        val sources = snapshot.files.associateBy { it.path }
        val hashes = returned.map { it.path }.distinct().associateWith { locationPath ->
            val source = sources[locationPath]?.takeIf {
                it.languageId == "kotlin" || it.languageId == "java" && locationPath in savedJavaPaths
            } ?: return null
            hash(listOf(source.content))
        }
        return KotlinDraftAssistPayload.References(returned, hashes, all.size)
    }

    private fun typeAliasReferences(
        overlay: ImmutableEditorOverlay,
        path: Path,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        includeDeclaration: Boolean,
        limit: Int,
    ): KotlinDraftAssistPayload.References? {
        val alias = compiler.typeAliasDefinition ?: return null
        val uses = alias.references ?: return null
        val paths = (listOf(path, alias.location.path) + uses.map { it.path }).toSet()
        if (MixedKotlinReadService.draftScopeRefusal(overlay.providerSnapshot, path, paths) != null) return null
        val locations = uses + listOfNotNull(alias.location.takeIf { includeDeclaration })
        return referencePayload(overlay.providerSnapshot, locations, limit)?.copy(typeAliasReferences = true)
    }

    private fun typeAliasDefinition(
        overlay: ImmutableEditorOverlay,
        path: Path,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): KotlinDraftAssistPayload.Definition? {
        val alias = compiler.typeAliasDefinition ?: return null
        val target = alias.location.path
        val snapshot = overlay.providerSnapshot
        if (MixedKotlinReadService.draftScopeRefusal(snapshot, path, setOf(path, target)) != null) return null
        val source = snapshot.files.singleOrNull { it.path == target && it.languageId == "kotlin" } ?: return null
        val draft = overlay.document(target) != null
        return KotlinDraftAssistPayload.Definition(
            alias.location, null, savedContentSha256 = hash(listOf(source.content)).takeUnless { draft },
            origin = if (draft) KotlinDraftDefinitionOrigin.LOCAL_KOTLIN_DRAFT else KotlinDraftDefinitionOrigin.LOCAL_KOTLIN_SAVED,
            typeAliasName = alias.name,
        )
    }

    private fun localDefinition(
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        allowJvmStatic: Boolean,
    ): KotlinDraftAssistPayload.Definition? {
        val usages = compiler.usages.filter { contains(it.location, path, point) }.distinct()
        val ids = usages.map { it.targetId }.toSet()
        val targets = compiler.symbols?.symbols.orEmpty().filter { it.id in ids }
        if (targets.size != ids.size) return null
        val target = selectLocalDefinitionTarget(compiler, targets) ?: return null
        val usage = usages.singleOrNull { it.targetId == target.id } ?: return null
        val declaration = compiler.declarations[target.id]?.takeIf { it.jvmOwner.isNotBlank() } ?: return null
        val owner = declaration.jvmOwner
        val objectAlias = usage.objectMemberAlias && isOwnedObjectMember(compiler, target, declaration)
        val isCompanionFunction = target.kind == Symbol.Kind.FUNCTION && !declaration.isTopLevelFunction &&
            isOwnedCompanionFunction(overlay.providerSnapshot, compiler, target, declaration, allowJvmStatic)
        val (location, identity) = when (target.kind) {
            Symbol.Kind.CLASS -> {
                if (!declaration.isTopLevelDeclaration || (!declaration.isValueClass && draftCallAt(overlay, usage.location)) ||
                    compiler.externalCallableUsages.any {
                        it.callableName == "<init>" && it.jvmOwner == owner && contains(it.location, path, point)
                    }
                ) return null
                target.location to JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
            }
            Symbol.Kind.CONSTRUCTOR -> {
                if (declaration.jvmName != "<init>" || !declaration.jvmDescriptor.endsWith(")V") ||
                    !draftCallAt(overlay, usage.location)
                ) return null
                val type = localClassOwner(compiler, target.location.path, owner) ?: return null
                if (!explicitPrimaryConstructor(overlay.providerSnapshot, type.location, target.location)) return null
                type.location to JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, owner, "<init>", declaration.jvmDescriptor)
            }
            Symbol.Kind.FUNCTION -> {
                if (declaration.jvmName.isBlank() || !declaration.jvmDescriptor.startsWith("(")) return null
                if (!declaration.isTopLevelFunction &&
                    (!(objectAlias || isCompanionFunction || isOwnedClassMember(compiler, target, allowInternalFunction = true)) ||
                        !draftCallAt(overlay, usage.location, receiverRequired = !objectAlias))
                ) return null
                target.location to callableIdentity(declaration)
            }
            Symbol.Kind.PROPERTY -> {
                val kind = navigablePropertyKind(declaration) ?: return null
                if (kind.isMutable &&
                    (usage.propertyAccess == null || usage.propertyAccess == KotlinCompilerPropertyAccess.UNSUPPORTED)
                ) return null
                if (!declaration.isTopLevelDeclaration && !objectAlias &&
                    (!isOwnedClassMember(compiler, target) ||
                        (!declaration.isDelegatedProperty && usage.propertyAccess != KotlinCompilerPropertyAccess.CALLABLE_REFERENCE &&
                            !draftPropertyReceiverAt(overlay, usage.location)))
                ) return null
                target.location to null
            }
            else -> return null
        }
        val targetPath = location.path
        val savedDigest = if (overlay.document(targetPath) == null) {
            val snapshot = overlay.providerSnapshot
            if (MixedKotlinReadService.draftScopeRefusal(snapshot, path, setOf(path, targetPath)) != null) return null
            val source = snapshot.files.singleOrNull { it.path == targetPath && it.languageId == "kotlin" } ?: return null
            hash(listOf(source.content))
        } else null
        val origin = if (savedDigest == null) KotlinDraftDefinitionOrigin.LOCAL_KOTLIN_DRAFT
            else KotlinDraftDefinitionOrigin.LOCAL_KOTLIN_SAVED
        val property = if (identity == null) KotlinDraftPropertyIdentity(
            owner, target.name, declaration.jvmDescriptor, target.id.value, requireNotNull(navigablePropertyKind(declaration)),
        ) else null
        return KotlinDraftAssistPayload.Definition(location, identity, savedDigest, origin, property,
            isReadWritePropertyAccess = usage.propertyAccess == KotlinCompilerPropertyAccess.READ_WRITE,
            isCompanionFunction = isCompanionFunction,
            jvmStaticBridgeIdentity = if (isCompanionFunction) jvmStaticBridgeIdentity(declaration) else null,
            sourceName = target.name.takeIf {
                target.kind == Symbol.Kind.FUNCTION && (declaration.isTopLevelFunction && declaration.hasJvmNameEffect ||
                    declaration.isMangledInternalMember)
            })
    }

    private fun navigablePropertyKind(declaration: KotlinCompilerDeclarationEvidence): KotlinPlainPropertyKind? =
        declaration.plainPropertyKind ?: when {
            !declaration.isDelegatedProperty -> null
            declaration.isTopLevelDeclaration && declaration.isMutableDelegatedProperty -> KotlinPlainPropertyKind.MUTABLE_TOP_LEVEL
            declaration.isTopLevelDeclaration -> KotlinPlainPropertyKind.TOP_LEVEL
            declaration.isMutableDelegatedProperty -> KotlinPlainPropertyKind.MUTABLE_MEMBER
            else -> KotlinPlainPropertyKind.MEMBER
        }

    private fun upstreamJavaDefinition(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): KotlinDraftAssistResult {
        val cursor = SourceLocation(path, SourceRange(point, point))
        val mixed = MixedKotlinReadService.analyzeDraftUpstreamJavaDefinition(
            context, overlay.providerSnapshot, cursor, overlay.documents.map { it.path }.toSet(), toolchain, cancellation,
        )
        if (cancellation.isCancellationRequested()) return cancelled()
        if (mixed is MixedKotlinReadResult.Refused) return upstreamJavaRefusal(mixed.code, mixed.message)
        mixed as MixedKotlinReadResult.Available
        val proof = when (val resolved = mixed.upstreamDefinition) {
            is KotlinUpstreamDefinition.Available -> resolved
            is KotlinUpstreamDefinition.Refused -> return upstreamJavaRefusal(resolved.code, resolved.message)
            else -> return draftDefinitionUnavailable()
        }
        val scope = proof.mainDependencyScope ?: return draftDefinitionUnavailable()
        val source = context.snapshot.files.singleOrNull { it.path == proof.location.path && it.languageId == "java" }
            ?: return draftDefinitionUnavailable()
        return KotlinDraftAssistResult.Ready(
            KotlinDraftAssistPayload.Definition(proof.location, proof.identity, hash(listOf(source.content)),
                KotlinDraftDefinitionOrigin.UPSTREAM_JAVA_SAVED),
            hash(listOf(overlay.overlayHash, "definition", MixedKotlinReadService.provenance(context, mixed, proof.location))),
            null,
            scope,
        )
    }

    private fun upstreamJavaRefusal(code: String, message: String): KotlinDraftAssistResult.Refused =
        if (code == "kotlin.upstreamDefinitionAmbiguous" || code == "kotlin.upstreamDefinitionStale") refused(code, message)
        else draftDefinitionUnavailable()

    private fun localJavaDefinition(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        mixed: MixedKotlinReadResult.Available,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): KotlinDraftAssistPayload.Definition? {
        val identity = externalJavaCall(overlay, path, point, compiler) ?: return null
        val target = MixedKotlinReadService.localDraftJavaMethod(context, mixed, identity) ?: return null
        val source = context.snapshot.files.singleOrNull { it.path == target.path && it.languageId == "java" } ?: return null
        return KotlinDraftAssistPayload.Definition(target, identity, hash(listOf(source.content)),
            KotlinDraftDefinitionOrigin.LOCAL_JAVA_SAVED)
    }

    private fun externalJavaCall(
        overlay: ImmutableEditorOverlay,
        path: Path,
        point: SourcePosition,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): JdtJavaJvmIdentity? {
        if (compiler.usages.any { contains(it.location, path, point) }) return null
        val usage = compiler.externalCallableUsages.filter { contains(it.location, path, point) }.distinct().singleOrNull()
            ?: return null
        if (!usage.jvmDescriptor.startsWith("(") || usage.callableName == "<init>" ||
            !draftCallAt(overlay, usage.location, receiverRequired = true)
        ) return null
        return JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, usage.jvmOwner, usage.callableName, usage.jvmDescriptor)
    }

    private fun selectLocalDefinitionTarget(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        targets: List<Symbol>,
    ): Symbol? {
        targets.singleOrNull()?.let { return it }
        val constructor = targets.singleOrNull { it.kind == Symbol.Kind.CONSTRUCTOR } ?: return null
        val owner = compiler.declarations[constructor.id]?.jvmOwner ?: return null
        val type = localClassOwner(compiler, constructor.location.path, owner) ?: return null
        return constructor.takeIf { targets.size == 2 && type in targets }
    }

    private fun isOwnedClassMember(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        target: Symbol,
        allowInternalFunction: Boolean = false,
    ): Boolean {
        val declaration = compiler.declarations[target.id] ?: return false
        if (declaration.isCompanion || declaration.hasExtensionReceiver ||
            declaration.jvmName != target.name && !(allowInternalFunction && declaration.isMangledInternalMember)
        ) return false
        val owner = localClassOwner(compiler, target.location.path, declaration.jvmOwner) ?: return false
        val ownerRange = compiler.declarations[owner.id]?.declarationRange ?: return false
        return target.location.range.start >= ownerRange.start && target.location.range.end <= ownerRange.end
    }

    private fun isOwnedObjectMember(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        target: Symbol,
        declaration: KotlinCompilerDeclarationEvidence,
    ): Boolean {
        if (declaration.hasExtensionReceiver || declaration.jvmName != target.name) return false
        val owner = compiler.symbols?.symbols.orEmpty().singleOrNull {
            it.kind == Symbol.Kind.OBJECT && it.location.path == target.location.path &&
                compiler.declarations[it.id]?.jvmOwner == declaration.jvmOwner
        } ?: return false
        val ownerRange = compiler.declarations[owner.id]?.declarationRange ?: return false
        return target.location.range.start >= ownerRange.start && target.location.range.end <= ownerRange.end
    }

    private fun callableIdentity(declaration: KotlinCompilerDeclarationEvidence): JdtJavaJvmIdentity =
        JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner, declaration.jvmName, declaration.jvmDescriptor)

    private fun jvmStaticBridgeIdentity(declaration: KotlinCompilerDeclarationEvidence): JdtJavaJvmIdentity? =
        declaration.jvmStaticBridgeOwner?.takeIf { declaration.jvmDescriptor == "(I)I" }
            ?.let { callableIdentity(declaration).copy(ownerBinaryName = it) }

    internal fun isOwnedCompanionFunction(
        snapshot: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        function: Symbol,
        declaration: KotlinCompilerDeclarationEvidence,
        allowJvmStatic: Boolean,
        allowJavaDraftBridgeOverloads: Boolean = false,
    ): Boolean {
        val ownerName = declaration.jvmOwner
        val suffix = "\$Companion"
        val supportedDescriptor = declaration.jvmDescriptor in setOf("(I)I", "(Ljava/lang/String;)I") ||
            (allowJvmStatic && allowJavaDraftBridgeOverloads && declaration.jvmStaticBridgeOwner != null && declaration.jvmDescriptor == "(J)I")
        if (!ownerName.endsWith(suffix) || declaration.jvmName != function.name || declaration.hasJvmNameEffect ||
            declaration.hasExtensionReceiver || declaration.isSuspendFunction ||
            declaration.visibility != KotlinDeclarationVisibility.PUBLIC || !supportedDescriptor
        ) return false

        val targetPath = function.location.path
        val outer = localClassOwner(compiler, targetPath, ownerName.removeSuffix(suffix)) ?: return false
        val outerDeclaration = compiler.declarations.getValue(outer.id)
        if (outerDeclaration.isDataClass || outerDeclaration.isSealedClass || outerDeclaration.isValueClass) return false
        val companion = compiler.symbols?.symbols.orEmpty().singleOrNull {
            it.kind == Symbol.Kind.OBJECT && it.location.path == targetPath &&
                compiler.declarations[it.id]?.let { evidence -> evidence.isCompanion && evidence.jvmOwner == ownerName } == true
        } ?: return false
        val outerRange = outerDeclaration.declarationRange ?: return false
        val companionRange = compiler.declarations.getValue(companion.id).declarationRange ?: return false
        val functionRange = declaration.declarationRange ?: return false
        if (outerRange.start >= companionRange.start || companionRange.end >= outerRange.end ||
            companionRange.start >= functionRange.start || functionRange.end >= companionRange.end
        ) return false

        val bridgeOwner = declaration.jvmStaticBridgeOwner?.takeIf {
            declaration.jvmDescriptor == "(I)I" || allowJavaDraftBridgeOverloads
        }
        if (bridgeOwner != null) return allowJvmStatic && bridgeOwner == outerDeclaration.jvmOwner
        val content = snapshot.files.singleOrNull { it.path == targetPath }?.content ?: return false
        val start = TextEdits.offsetOf(content, functionRange.start)
        val name = TextEdits.offsetOf(content, function.location.range.start)
        return start < name && plainCompanionFunctionHeader.matches(content.substring(start, name))
    }

    private fun localClassOwner(compiler: KotlinCompilerDiagnosticsResult.Available, path: Path, owner: String): Symbol? =
        compiler.symbols?.symbols.orEmpty().singleOrNull {
            val evidence = compiler.declarations[it.id]
            it.kind == Symbol.Kind.CLASS && it.location.path == path &&
                evidence?.isTopLevelDeclaration == true && evidence.jvmOwner == owner
        }

    private fun explicitPrimaryConstructor(snapshot: ProjectSnapshot, type: SourceLocation, constructor: SourceLocation): Boolean {
        val nameEnd = type.range.end
        val opening = constructor.range.start
        if (opening.line != nameEnd.line || opening.character < nameEnd.character) return false
        val source = snapshot.files.singleOrNull { it.path == type.path }?.content ?: return false
        val line = source.lineSequence().drop(nameEnd.line).firstOrNull() ?: return false
        return line.getOrNull(opening.character) == '(' &&
            line.substring(nameEnd.character, opening.character).all(Char::isWhitespace)
    }

    private fun draftPropertyReceiverAt(overlay: ImmutableEditorOverlay, usage: SourceLocation): Boolean {
        val source = overlay.document(usage.path)?.content ?: return false
        val start = usage.range.start
        val line = source.lineSequence().drop(start.line).firstOrNull() ?: return false
        return line.take(start.character).trimEnd().endsWith('.')
    }

    private fun draftCallAt(overlay: ImmutableEditorOverlay, usage: SourceLocation, receiverRequired: Boolean = false): Boolean {
        val source = overlay.document(usage.path)?.content ?: return false
        val line = source.lineSequence().drop(usage.range.start.line).firstOrNull() ?: return false
        return callAt(line, usage.range, receiverRequired)
    }

    private fun callAt(line: String, range: SourceRange, receiverRequired: Boolean): Boolean {
        if (range.start.line != range.end.line || range.end.character > line.length) return false
        return (!receiverRequired || line.substring(0, range.start.character).trimEnd().endsWith('.')) &&
            line.substring(range.end.character).trimStart().startsWith('(')
    }

    internal fun signature(snapshot: ProjectSnapshot, symbol: Symbol): SemanticSignature? {
        val text = snapshot.files.singleOrNull { it.path == symbol.location.path }?.content ?: return null
        val offset = TextEdits.offsetOf(text, symbol.location.range.start)
        val declaration = text.substring(offset, (offset + MAX_HEADER_LENGTH).coerceAtMost(text.length))
        val match = header.find(declaration)?.takeIf { it.range.first == 0 && it.groupValues[1] == symbol.name } ?: return null
        val parameters = parameter.findAll(match.groupValues[2]).map { it.value.trim() }.toList()
        val label = StringBuilder("fun ").append(symbol.name).append('(')
        val spans = parameters.mapIndexed { index, value ->
            if (index != 0) label.append(", ")
            val start = label.length
            label.append(value)
            SemanticSignatureParameter(start, label.length)
        }
        label.append("): ").append(match.groupValues[3])
        return SemanticSignature(label.toString(), parameters = spans)
    }

    private fun compilationUnavailable() = refused("kotlin.draftCompilationUnavailable", "The draft could not be proven by K2")
    internal fun draftDefinitionUnavailable() =
        refused("kotlin.draftDefinitionUnavailable", "The call has no compiler-proven declaration in the qualified Kotlin source set")
    private fun draftReferencesUnavailable() =
        refused("kotlin.draftReferencesUnavailable", "The position does not select a supported compiler-proven Kotlin declaration in the owning source set")
    private fun shapeUnavailable() = refused("kotlin.draftShapeUnsupported", "The selected position has no supported Kotlin function or call")
    private fun cancelled() = refused("intelligence.cancelled", "Interactive semantic query was cancelled")
    private fun refused(code: String, message: String) = KotlinDraftAssistResult.Refused(code, message)
}
