package org.refactorkit.kotlin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.ClasspathEvidence
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticCategory
import org.refactorkit.core.DiagnosticEvidence
import org.refactorkit.core.DiagnosticLocationPrecision
import org.refactorkit.core.ExternalSemanticProcessManager
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolLimits
import org.refactorkit.core.SemanticProcessLimits
import org.refactorkit.core.SemanticProcessProvenance
import org.refactorkit.core.SemanticProcessSpec
import org.refactorkit.core.SemanticSignature
import org.refactorkit.core.SemanticSignatureParameter
import org.refactorkit.core.SemanticWorkspaceOverlay
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdits
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.SymbolIndex
import org.refactorkit.kotlin.bridge.KotlinCompilerBridgeMain
import org.refactorkit.kotlin.bridge.KotlinJvmNames
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** Public provenance for one compiler-backed Kotlin diagnostics result. */
data class KotlinCompilerDiagnosticsAttestation(
    val backend: String,
    val kotlinVersion: String,
    val javaVersion: String,
    val toolchainProjectionHash: String,
    val buildProjectionHash: String,
    val snapshotHash: String,
    val process: SemanticProcessProvenance?,
    val ephemeralClasspathHash: String = "",
)

enum class KotlinCompilerPropertyAccess { READ, WRITE, READ_WRITE, UNSUPPORTED, IMPORT, CALLABLE_REFERENCE }

data class KotlinCompilerResolvedUsage(
    val targetId: SymbolId,
    val location: SourceLocation,
    val propertyAccess: KotlinCompilerPropertyAccess? = null,
    val objectMemberAlias: Boolean = false,
    val integerInlineCall: KotlinCompilerIntegerInlineCall? = null,
    val constructorPropertyOperand: SourceRange? = null,
    val constructorPropertyUpdate: KotlinCompilerPropertyUpdate? = null,
)

data class KotlinCompilerPropertyUpdate(
    val range: SourceRange,
    val operator: SourceRange,
    val operand: SourceRange?,
    val receiver: SourceRange?,
)

data class KotlinCompilerIntegerInlineCall(val range: SourceRange, val arguments: List<KotlinCompilerSignatureArgument>)

data class KotlinCompilerReorderArgument(
    val expression: SourceRange, val ordinal: Int, val labelStart: SourcePosition?, val discardable: Boolean,
)
data class KotlinCompilerReorderCall(
    val targetId: SymbolId,
    val arguments: List<KotlinCompilerReorderArgument>,
    val end: SourcePosition,
    val callStart: SourcePosition?,
    val safeCall: Boolean,
)

data class KotlinCompilerDirectCall(val range: SourceRange, val safeCall: Boolean)

data class KotlinCompilerCallableReference(
    val targetId: SymbolId?,
    val location: SourceLocation,
    val binaryFunction: KotlinCompilerExternalCallableUsage? = null,
)

data class KotlinCompilerExternalTypeUsage(
    val jvmBinaryName: String,
    val location: SourceLocation,
)

data class KotlinCompilerExternalCallableUsage(
    val jvmOwner: String,
    val callableName: String,
    val location: SourceLocation,
    val jvmDescriptor: String = "",
    val propertyAccess: KotlinCompilerPropertyAccess? = null,
    val kotlinImportName: String? = null,
    val kotlinImportHasReceiver: Boolean = false,
)

data class KotlinCompilerExternalFieldUsage(
    val jvmOwner: String,
    val fieldName: String,
    val jvmDescriptor: String,
    val location: SourceLocation,
)

enum class KotlinDeclarationVisibility { PUBLIC, INTERNAL, PROTECTED, PRIVATE }

enum class KotlinPlainPropertyKind(val isMutable: Boolean = false, val isTopLevel: Boolean = false) {
    TOP_LEVEL(isTopLevel = true),
    MEMBER,
    CONSTRUCTOR,
    MUTABLE_MEMBER(isMutable = true),
    MUTABLE_CONSTRUCTOR(isMutable = true),
    MUTABLE_TOP_LEVEL(isMutable = true, isTopLevel = true);

    val isMember: Boolean get() = this == MEMBER || this == MUTABLE_MEMBER
}

data class KotlinCompilerParameterSyntax(
    val declaration: SourceRange, val defaultExpression: SourceRange?, val nonThrowingDefault: Boolean,
)

data class KotlinCompilerDeclarationEvidence(
    val id: SymbolId,
    val visibility: KotlinDeclarationVisibility,
    val jvmIdentity: String = "",
    val jvmOwner: String = "",
    val jvmName: String = "",
    val jvmDescriptor: String = "",
    val isCompanion: Boolean = false,
    val isTopLevelFunction: Boolean = false,
    val isMovePlainFunction: Boolean = false,
    val containsCallableReference: Boolean = false,
    val overrideFamilyId: String = "",
    val isHierarchyMember: Boolean = false,
    val isTopLevelDeclaration: Boolean = false,
    val sourceTopLevelDeclarationCount: Int = 0,
    val declarationRange: SourceRange? = null,
    val bodyRange: SourceRange? = null,
    val blockReturnValues: List<SourceRange>? = null,
    val inferredIntegerReturnType: String? = null,
    val isSimpleIntegerExpressionBody: Boolean = false,
    val hasExtensionReceiver: Boolean = false,
    val isSuspendFunction: Boolean = false,
    val isDataClass: Boolean = false,
    val isSealedClass: Boolean = false,
    val isValueClass: Boolean = false,
    val isDelegatedProperty: Boolean = false,
    val isMutableDelegatedProperty: Boolean = false,
    val hasStandardLazyDelegate: Boolean = false,
    val plainPropertyKind: KotlinPlainPropertyKind? = null,
    val hasJvmNameEffect: Boolean = false,
    val isMangledInternalMember: Boolean = false,
    val hasExternalHierarchyBoundary: Boolean = false,
    val jvmStaticBridgeOwner: String? = null,
    val hasSafeDeleteConstantInitializer: Boolean = false,
    val isSafeDeleteMemberProperty: Boolean = false,
    val safeDeleteEnd: SourcePosition? = null,
    val safeDeleteKDoc: IntRange? = null,
    val safeDeleteExtensionHeader: SourcePosition? = null,
    val isTopLevelConstant: Boolean = false,
    val integerExpressionParameterReads: Int? = null,
    val parameterSyntax: KotlinCompilerParameterSyntax? = null,
)

private class CompiledOutputConsumerException(cause: Throwable) : RuntimeException(cause)

data class KotlinCompilerInitializerExpression(
    val location: SourceLocation,
    val insertionPoint: SourcePosition?,
    val isEagerReference: Boolean = false,
)

enum class KotlinCompilerSavedNavigation(val wire: String) {
    IMPLEMENTATIONS("implementations"),
    HIERARCHY("hierarchy"),
    CALL_HIERARCHY("calls"),
    SIGNATURE_HELP("signatureHelp"),
}

data class KotlinCompilerTypeInheritance(val supertypeId: SymbolId, val subtype: SourceLocation)

data class KotlinCompilerCallSite(
    val calleeId: SymbolId,
    val callerStart: SourcePosition,
    val location: SourceLocation,
)

data class KotlinCompilerSignatureArgument(
    val range: SourceRange,
    val ordinal: Int,
    val hintPosition: SourcePosition? = null,
)

data class KotlinCompilerJavaContinuationProbe(val ordinal: Int, val type: String, val identity: String)

data class KotlinCompilerAmbiguousJavaCall(
    val argument: SourceLocation,
    val probes: List<KotlinCompilerJavaContinuationProbe>,
)

const val KOTLIN_ARGUMENT_LABEL_PROBE = "__refactorkitArgumentLabel"

data class KotlinCompilerIncompleteKotlinCandidate(
    val identity: String,
    val parameters: List<String>,
    val occupied: Set<Int>,
    val required: Set<Int>,
    val variadic: Int?,
)

data class KotlinCompilerIncompleteKotlinCall(
    val location: SourceLocation,
    val candidates: List<KotlinCompilerIncompleteKotlinCandidate>,
)

data class KotlinCompilerSignatureSlot(val range: SourceRange, val ordinal: Int)

data class KotlinCompilerSignatureCall(
    val calleeId: SymbolId?,
    val location: SourceLocation,
    val signature: SemanticSignature,
    val arguments: List<KotlinCompilerSignatureArgument>,
    val javaContinuationOrdinals: Set<Int> = emptySet(),
    val variadicParameter: Int? = null,
    val trailingPositionalSlot: KotlinCompilerSignatureSlot? = null,
    val javaIdentity: String? = null,
    val javaContinuationProbes: List<KotlinCompilerJavaContinuationProbe> = emptyList(),
    val kotlinBinaryContinuation: Int? = null,
    val kotlinCallee: SourceLocation? = null,
    val javaCallee: SourceLocation? = null,
    val javaBinaryParameterNames: List<String>? = null,
)

data class KotlinInferredTypeHint(val position: SourcePosition, val type: String)

data class KotlinCompilerValueHover(val location: SourceLocation, val label: String, val kind: Symbol.Kind)

data class KotlinCompilerReceiverCandidate(val name: String, val property: Boolean, val argumentTypes: List<String>)
data class KotlinCompilerLexicalCall(val location: SourceLocation, val label: String)
data class KotlinCompilerTypeAliasDefinition(
    val name: String,
    val filePrivate: Boolean,
    val location: SourceLocation,
    val references: List<SourceLocation>? = null,
)

data class KotlinCompilerTypeAliasBinding(
    val name: String,
    val location: SourceLocation,
    val deletionRange: SourceRange?,
    val references: Set<SourceLocation>,
)

data class KotlinCompilerCursorProbe(
    val location: SourceLocation,
    val receiverPrefix: String? = null,
    val lexicalPrefix: String? = null,
    val objectAliasNavigation: Boolean = false,
    val typeDefinition: Boolean = false,
    val typeAliasDefinition: Boolean = false,
    val typeAliasReferences: Boolean = false,
)

private data class ParsedKotlinSymbols(
    val index: SymbolIndex,
    val usages: List<KotlinCompilerResolvedUsage>,
    val externalTypeUsages: List<KotlinCompilerExternalTypeUsage>,
    val externalCallableUsages: List<KotlinCompilerExternalCallableUsage>,
    val declarations: Map<SymbolId, KotlinCompilerDeclarationEvidence>,
    val externalFields: List<KotlinCompilerExternalFieldUsage>,
    val initializerExpressions: List<KotlinCompilerInitializerExpression>,
    val pureIntExpressions: List<KotlinCompilerInitializerExpression>,
    val parameterReorderCalls: Map<SourceLocation, KotlinCompilerReorderCall>,
    val directExternalCalls: Map<SourceLocation, KotlinCompilerDirectCall>,
    val typeInheritance: List<KotlinCompilerTypeInheritance>,
    val callSites: List<KotlinCompilerCallSite>,
    val callableReferences: List<KotlinCompilerCallableReference>?,
    val signatureCalls: List<KotlinCompilerSignatureCall>,
    val inferredTypeHints: List<KotlinInferredTypeHint>,
    val declarationSignatures: Map<SymbolId, String>,
    val valueHover: KotlinCompilerValueHover?,
    val typeDefinitionTarget: SymbolId?,
    val typeDefinitionBinaryOwner: String?,
    val typeAliasDefinition: KotlinCompilerTypeAliasDefinition?,
    val typeAliasBindings: List<KotlinCompilerTypeAliasBinding>,
    val receiverCandidates: List<KotlinCompilerReceiverCandidate>?,
    val lexicalCandidates: List<String>?,
    val lexicalFunctions: List<KotlinCompilerReceiverCandidate>?,
    val lexicalCall: KotlinCompilerLexicalCall?,
)

sealed interface KotlinCompilerDiagnosticsResult {
    val diagnostics: List<Diagnostic>
    val attestation: KotlinCompilerDiagnosticsAttestation

    data class Available(
        override val diagnostics: List<Diagnostic>,
        override val attestation: KotlinCompilerDiagnosticsAttestation,
        val symbols: SymbolIndex? = null,
        val usages: List<KotlinCompilerResolvedUsage> = emptyList(),
        val externalTypeUsages: List<KotlinCompilerExternalTypeUsage> = emptyList(),
        val externalCallableUsages: List<KotlinCompilerExternalCallableUsage> = emptyList(),
        val declarations: Map<SymbolId, KotlinCompilerDeclarationEvidence> = emptyMap(),
        val symbolFailure: Diagnostic? = null,
        val ordinaryComments: Map<Path, List<IntRange>> = emptyMap(),
        val externalFieldUsages: List<KotlinCompilerExternalFieldUsage> = emptyList(),
        val initializerExpressions: List<KotlinCompilerInitializerExpression> = emptyList(),
        val pureIntExpressions: List<KotlinCompilerInitializerExpression> = emptyList(),
        val parameterReorderCalls: Map<SourceLocation, KotlinCompilerReorderCall> = emptyMap(),
        val directExternalCalls: Map<SourceLocation, KotlinCompilerDirectCall> = emptyMap(),
        val typeInheritance: List<KotlinCompilerTypeInheritance>? = null,
        val callSites: List<KotlinCompilerCallSite>? = null,
        val callableReferences: List<KotlinCompilerCallableReference>? = null,
        val signatureCalls: List<KotlinCompilerSignatureCall> = emptyList(),
        val inferredTypeHints: List<KotlinInferredTypeHint> = emptyList(),
        val declarationSignatures: Map<SymbolId, String> = emptyMap(),
        val valueHover: KotlinCompilerValueHover? = null,
        val typeDefinitionTarget: SymbolId? = null,
        val typeDefinitionBinaryOwner: String? = null,
        val typeAliasDefinition: KotlinCompilerTypeAliasDefinition? = null,
        val typeAliasBindings: List<KotlinCompilerTypeAliasBinding> = emptyList(),
        val receiverCandidates: List<KotlinCompilerReceiverCandidate>? = null,
        val lexicalCandidates: List<String>? = null,
        val lexicalFunctions: List<KotlinCompilerReceiverCandidate>? = null,
        val lexicalCall: KotlinCompilerLexicalCall? = null,
        val ambiguousJavaCalls: List<KotlinCompilerAmbiguousJavaCall> = emptyList(),
        val incompleteKotlinCalls: List<KotlinCompilerIncompleteKotlinCall> = emptyList(),
        val importDirectives: Map<Path, List<IntRange>>? = null,
    ) : KotlinCompilerDiagnosticsResult

    data class Refused(
        val reason: Diagnostic,
        override val attestation: KotlinCompilerDiagnosticsAttestation,
    ) : KotlinCompilerDiagnosticsResult {
        override val diagnostics: List<Diagnostic> = listOf(reason)
    }

    data class Error(
        val failure: Diagnostic,
        override val attestation: KotlinCompilerDiagnosticsAttestation,
    ) : KotlinCompilerDiagnosticsResult {
        override val diagnostics: List<Diagnostic> = listOf(failure)
    }
}

sealed interface KotlinCompilerSymbolsResult {
    val attestation: KotlinCompilerDiagnosticsAttestation

    data class Available(
        val index: SymbolIndex,
        override val attestation: KotlinCompilerDiagnosticsAttestation,
        val usages: List<KotlinCompilerResolvedUsage> = emptyList(),
        val externalTypeUsages: List<KotlinCompilerExternalTypeUsage> = emptyList(),
        val externalCallableUsages: List<KotlinCompilerExternalCallableUsage> = emptyList(),
        val declarations: Map<SymbolId, KotlinCompilerDeclarationEvidence> = emptyMap(),
    ) : KotlinCompilerSymbolsResult

    data class Refused(
        val reason: Diagnostic,
        override val attestation: KotlinCompilerDiagnosticsAttestation,
    ) : KotlinCompilerSymbolsResult

    data class Error(
        val failure: Diagnostic,
        override val attestation: KotlinCompilerDiagnosticsAttestation,
    ) : KotlinCompilerSymbolsResult
}

/** One-shot external compiler-backed diagnostics and bounded JVM declaration symbols. */
class KotlinCompilerDiagnostics private constructor(
    private val toolchain: KotlinSemanticToolchain,
    private val execution: ExecutionConfiguration,
) {
    constructor(toolchain: KotlinSemanticToolchain) : this(
        toolchain,
        ExecutionConfiguration(REQUEST_TIMEOUT_MILLIS, KotlinCompilerBridgeMain::class.java),
    )

    constructor(toolchain: KotlinSemanticToolchain, captureLocalVariables: Boolean) : this(
        toolchain,
        ExecutionConfiguration(REQUEST_TIMEOUT_MILLIS, KotlinCompilerBridgeMain::class.java, captureLocalVariables),
    )

    constructor(
        toolchain: KotlinSemanticToolchain,
        captureLocalVariables: Boolean,
        captureExternalJavaFields: Boolean,
    ) : this(
        toolchain,
        ExecutionConfiguration(REQUEST_TIMEOUT_MILLIS, KotlinCompilerBridgeMain::class.java,
            captureLocalVariables, captureExternalJavaFields),
    )

    internal constructor(
        toolchain: KotlinSemanticToolchain,
        requestTimeoutMillis: Long,
        bridgeClass: Class<*>,
    ) : this(toolchain, ExecutionConfiguration(requestTimeoutMillis, bridgeClass))
    fun withSourceOutline(): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(sourceOutline = true, captureTypeAliasBindings = true))

    fun withJavaDependencyNavigation(): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(captureExternalJavaFields = true, javaDependencyNavigation = true))

    fun withCancellation(cancellation: SemanticCancellationToken): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(cancellation = cancellation))

    fun withSavedNavigation(mode: KotlinCompilerSavedNavigation): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(savedNavigation = mode))

    fun withDocumentSignatures(
        path: Path,
        hintsOnly: Boolean = false,
        hintLines: IntRange? = null,
        focus: SourcePosition? = null,
    ): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(
            savedNavigation = KotlinCompilerSavedNavigation.SIGNATURE_HELP,
            signaturePath = path.normalize(),
            signatureFocus = focus,
            parameterHintsOnly = hintsOnly,
            parameterHintLines = hintLines,
        ))

    fun withCursorProbe(probe: KotlinCompilerCursorProbe): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(cursorProbe = probe))

    fun withInitializerExpressions(): KotlinCompilerDiagnostics = KotlinCompilerDiagnostics(
        toolchain, execution.copy(captureLocalVariables = true, captureInitializerExpressions = true),
    )

    fun withBinaryCallableReferences(): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(captureBinaryCallableReferences = true))

    fun withOrdinaryCommentRanges(): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(captureOrdinaryCommentRanges = true))

    fun withTypeAliasBindings(): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(captureTypeAliasBindings = true))

    fun withFunctionTypeAliases(): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(allowFunctionTypeAliases = true))

    fun withPropertyNavigation(): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(propertyNavigation = true))

    fun withDraftDiagnosticRanges(): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(captureDraftDiagnosticRanges = true))

    fun withExternalJavaFieldBindings(): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(captureExternalJavaFields = true))

    fun withImportBindings(): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(captureImportBindings = true))

    /** Keep qualified disposable JVM inputs bound for every analysis by this instance. */
    fun withEphemeralClasspath(classpath: List<Path>): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(ephemeralClasspath = classpath.toList()))

    /** The caller must attest that this disposable classpath entry is an effective friend output. */
    fun withEphemeralFriendPath(path: Path): KotlinCompilerDiagnostics =
        KotlinCompilerDiagnostics(toolchain, execution.copy(ephemeralFriendPath = path))

    fun analyze(snapshot: ProjectSnapshot): KotlinCompilerDiagnosticsResult = analyzeInternal(snapshot, emptyList(), null)

    /**
     * Supplies compiler-produced classes only while their immutable disposable overlay is alive.
     * The consumer must not retain the path or mutate the output directory.
     */
    fun analyzeWithCompiledOutput(
        snapshot: ProjectSnapshot,
        consumer: (Path) -> Unit,
    ): KotlinCompilerDiagnosticsResult = analyzeInternal(snapshot, emptyList(), consumer)

    /** Supplies the declarations and their disposable class output from the same compiler pass. */
    fun analyzeWithCompiledSymbolOutput(
        snapshot: ProjectSnapshot,
        additionalClasspath: List<Path> = emptyList(),
        consumer: (Path, KotlinCompilerDiagnosticsResult.Available) -> Unit,
    ): KotlinCompilerDiagnosticsResult = analyzeInternal(snapshot, additionalClasspath, null, compiledSymbolsConsumer = consumer)

    /** Supplies compiled declarations without requesting a reference catalogue for the source set. */
    fun analyzeWithCompiledDeclarations(
        snapshot: ProjectSnapshot,
        additionalClasspath: List<Path>,
        consumer: (Path, KotlinCompilerDiagnosticsResult.Available) -> Unit,
    ): KotlinCompilerDiagnosticsResult =
        KotlinCompilerDiagnostics(toolchain, execution.copy(captureDeclarationsOnly = true))
            .analyzeWithCompiledSymbolOutput(snapshot, additionalClasspath, consumer)

    /** Include K2 diagnostic identifiers when checking an independent compilation stage. */
    fun analyzeWithNamedDiagnosticsAndCompiledOutput(
        snapshot: ProjectSnapshot,
        consumer: (Path) -> Unit,
    ): KotlinCompilerDiagnosticsResult = analyzeInternal(snapshot, emptyList(), consumer, namedDiagnostics = true)

    /**
     * Check whether named Kotlin diagnostics persist when K2 can resolve the selected saved Java source files.
     * The Java sources are read from the protected overlay and are never compiled into the workspace.
     */
    fun analyzeWithJavaSources(snapshot: ProjectSnapshot, javaSources: List<Path>): KotlinCompilerDiagnosticsResult =
        analyzeWithJavaSourcesAndCompiledOutput(snapshot, javaSources, null)

    /** Supplies bootstrap Kotlin classes while the overlay containing the Java sources is alive. */
    fun analyzeWithJavaSourcesAndCompiledOutput(
        snapshot: ProjectSnapshot,
        javaSources: List<Path>,
        consumer: ((Path) -> Unit)?,
    ): KotlinCompilerDiagnosticsResult {
        require(javaSources.isNotEmpty() && javaSources.size <= 256)
        return analyzeInternal(snapshot, emptyList(), consumer, namedDiagnostics = true, javaSources = javaSources)
    }

    /** Bootstrap Java bindings from saved sources with the evaluated Kotlin compiler inputs. */
    fun analyzeWithJavaSourcesAndCompiledOutput(
        snapshot: ProjectSnapshot,
        javaSources: List<Path>,
        additionalClasspath: List<Path>,
        moduleName: String,
        consumer: (Path) -> Unit,
    ): KotlinCompilerDiagnosticsResult {
        require(javaSources.isNotEmpty() && javaSources.size <= 256)
        require(moduleName.isNotBlank() && moduleName.length <= 128 && '\u0000' !in moduleName)
        return analyzeInternal(snapshot, additionalClasspath, consumer, moduleName, namedDiagnostics = true, javaSources = javaSources)
    }

    fun analyzeWithNamedDiagnostics(
        snapshot: ProjectSnapshot,
        additionalClasspath: List<Path>,
    ): KotlinCompilerDiagnosticsResult = analyzeInternal(snapshot, additionalClasspath, null, namedDiagnostics = true)

    /** Adds hash-bound ephemeral JVM classes without changing the declared project classpath. */
    fun analyzeWithAdditionalClasspath(
        snapshot: ProjectSnapshot,
        additionalClasspath: List<Path>,
    ): KotlinCompilerDiagnosticsResult = analyzeInternal(snapshot, additionalClasspath, null)

    /**
     * Retains compiler output only for the duration of one consumer while also binding
     * separately compiled JVM dependencies. This is the shared-JVM evidence seam;
     * neither path may escape the callback.
     */
    fun analyzeWithAdditionalClasspathAndCompiledOutput(
        snapshot: ProjectSnapshot,
        additionalClasspath: List<Path>,
        consumer: (Path) -> Unit,
    ): KotlinCompilerDiagnosticsResult = analyzeInternal(snapshot, additionalClasspath, consumer)

    /** Replays an evaluated module name for a read-only binary identity comparison. */
    fun analyzeWithAdditionalClasspathAndCompiledOutput(
        snapshot: ProjectSnapshot,
        additionalClasspath: List<Path>,
        moduleName: String,
        consumer: (Path) -> Unit,
    ): KotlinCompilerDiagnosticsResult {
        require(moduleName.isNotBlank() && moduleName.length <= 128 && '\u0000' !in moduleName)
        return analyzeInternal(snapshot, additionalClasspath, consumer, moduleName)
    }

    private fun analyzeInternal(
        snapshot: ProjectSnapshot,
        additionalClasspath: List<Path>,
        compiledOutputConsumer: ((Path) -> Unit)?,
        moduleName: String? = null,
        namedDiagnostics: Boolean = false,
        javaSources: List<Path> = emptyList(),
        compiledSymbolsConsumer: ((Path, KotlinCompilerDiagnosticsResult.Available) -> Unit)? = null,
    ): KotlinCompilerDiagnosticsResult {
        var ephemeralClasspathHash = ""
        val model = snapshot.buildModels.singleOrNull { it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID }
        val buildHash = model?.attributes?.get("projectionHash").orEmpty()
        fun attestation(process: SemanticProcessProvenance? = null) = KotlinCompilerDiagnosticsAttestation(
            backend = BACKEND,
            kotlinVersion = toolchain.provenance.kotlinVersion,
            javaVersion = toolchain.provenance.javaVersion,
            toolchainProjectionHash = toolchain.provenance.projectionHash,
            buildProjectionHash = buildHash,
            snapshotHash = snapshot.hash,
            process = process,
            ephemeralClasspathHash = ephemeralClasspathHash,
        )
        if (execution.cancellation?.isCancellationRequested() == true) return refused(
            "kotlin.compilerDiagnosticsCancelled", "Kotlin compiler analysis was cancelled", attestation(),
        )
        val ephemeralClasspath = runCatching { validateEphemeralClasspath(execution.ephemeralClasspath + additionalClasspath) }.getOrElse {
            return refused("kotlin.ephemeralClasspathInvalid", "Ephemeral JVM classpath evidence is invalid", attestation())
        }
        val friendPath = execution.ephemeralFriendPath?.let { path ->
            runCatching { validateEphemeralClasspath(listOf(path)).single() }.getOrNull()
                ?.takeIf { it in ephemeralClasspath && !it.toString().contains(System.getProperty("path.separator")) }
                ?: return refused("kotlin.ephemeralClasspathInvalid", "Ephemeral Kotlin friend output is invalid", attestation())
        }
        ephemeralClasspathHash = hashEphemeralClasspath(ephemeralClasspath, friendPath)
        validateToolchain()?.let { return KotlinCompilerDiagnosticsResult.Refused(it, attestation()) }
        if (snapshot.hasStandaloneKotlinScriptInputs() ||
            model?.diagnostics?.any { it.code == KOTLIN_SCRIPT_SEMANTICS_UNSUPPORTED } == true
        ) return refused(
            KOTLIN_SCRIPT_SEMANTICS_UNSUPPORTED, "Kotlin script semantics remain refused", attestation(),
        )
        if (model == null || model.status != BuildModelStatus.AVAILABLE) {
            // A Maven -Xplugin (or declared compiler-plugin) build model is EXECUTION_REFUSED with a
            // specific kotlin.compilerPluginsUnsupported diagnostic; surface that stable typed code
            // rather than the coarse kotlin.buildModelUnavailable so the move refuses before any patch.
            val pluginDiagnostic = model?.diagnostics?.firstOrNull { it.code == "kotlin.compilerPluginsUnsupported" }
            if (pluginDiagnostic != null) return refused(
                "kotlin.compilerPluginsUnsupported",
                pluginDiagnostic.message,
                attestation(),
            )
            return refused(
                "kotlin.buildModelUnavailable",
                "Compiler diagnostics require an AVAILABLE kotlin-jvm-projection-v1 build model",
                attestation(),
            )
        }
        if (model.attributes["toolchainProjectionHash"] != toolchain.provenance.projectionHash ||
            model.attributes["backend"] != toolchain.provenance.backend) return refused(
            "kotlin.buildModelToolchainMismatch",
            "Kotlin build projection does not attest the configured compiler toolchain",
            attestation(),
        )
        validateClasspathEvidence(snapshot)?.let { return KotlinCompilerDiagnosticsResult.Refused(it, attestation()) }

        val sourceModules = model.modules.filter { it.sourceSets.isNotEmpty() }
        if (sourceModules.size != 1) return refused(
            "kotlin.compilerModuleLimit",
            "Compiler diagnostics currently require exactly one Kotlin source module",
            attestation(),
        )
        val sourceSets = sourceModules.single().sourceSets
        if (sourceSets.isEmpty() || sourceSets.any { it.attributes["kotlin.platform"] != "jvm" }) return refused(
            "kotlin.platformUnsupported", "Compiler diagnostics require proven Kotlin/JVM source sets", attestation(),
        )
        val targets = sourceSets.map { it.attributes["kotlin.jvmTarget"] }.distinct()
        val target = targets.singleOrNull()
        if (target == null || target !in SUPPORTED_JVM_TARGETS) return refused(
            "kotlin.jvmTargetUnavailable", "Compiler diagnostics require one supported declared JVM target", attestation(),
        )
        val declaredTargetJdks = sourceSets.map { it.attributes["kotlin.targetJdk"] }
        val targetJdks = declaredTargetJdks.map { it?.let(::jdkMajor) }.distinct()
        val targetJdk = targetJdks.singleOrNull()
        if (targetJdk == null || targetJdk > KotlinToolchainDiscoveryPolicy.QUALIFIED_JDK_MAJOR) return refused(
            "kotlin.targetJdkUnavailable", "Compiler diagnostics require one compatible declared target JDK", attestation(),
        )

        val roots = sourceSets.flatMap { it.sourceRoots }.map(Path::normalize).distinct()
        val sources = snapshot.files.filter { source ->
            source.languageId == "kotlin" && source.path.fileName.toString().endsWith(".kt") &&
                roots.any { root -> source.path.normalize().startsWith(root) }
        }.sortedBy { it.path.toString() }
        if (sources.isEmpty() || sources.size > MAX_SOURCE_FILES) return refused(
            "kotlin.compilerSourceLimit",
            "Compiler diagnostics require 1..$MAX_SOURCE_FILES owned Kotlin source files",
            attestation(),
        )
        val projectClasspath = resolveClasspath(snapshot, sourceSets.flatMap { it.classpathEntries }.distinct())
            .getOrElse { return KotlinCompilerDiagnosticsResult.Refused(it.asDiagnostic(), attestation()) }
        val stdlib = semanticStandardLibrary() ?: return refused(
            "kotlin.compilerStdlibUnavailable",
            "Kotlin compiler semantics require an explicitly attested matching stdlib runtime",
            attestation(),
        )
        if (compilerAnnotations() == null) return refused(
            "kotlin.compilerRuntimeUnavailable",
            "Kotlin compiler semantics require the qualified annotations runtime",
            attestation(),
        )
        val classpath = (projectClasspath + ephemeralClasspath + listOf(stdlib)).distinct()
        if (classpath.size > MAX_CLASSPATH_ENTRIES + 1) return refused(
            "kotlin.compilerClasspathLimit",
            "Kotlin project classpath exceeds $MAX_CLASSPATH_ENTRIES entries",
            attestation(),
        )

        val overlay = runCatching { SemanticWorkspaceOverlay.create(snapshot) }.getOrElse { failure ->
            return error("kotlin.compilerOverlayFailed", failure.message ?: "Kotlin compiler overlay failed", attestation())
        }
        return try {
            val outputDirectory = overlay.root.resolve(".refactorkit-kotlin-output")
            Files.createDirectory(outputDirectory)
            val overlaySources = sources.map { source ->
                requireNotNull(overlay.toOverlayPath(source.path)) { "Kotlin source cannot be mapped into compiler overlay" }
            }
            val compilerArguments = buildList {
                add("-language-version"); add("2.0")
                add("-api-version"); add("2.0")
                add("-jvm-target"); add(target)
                moduleName?.let { add("-module-name"); add(it) }
                friendPath?.let { add("-Xfriend-paths=$it") }
                add("-jdk-home"); add(toolchain.jdkHome.toString())
                add("-no-stdlib"); add("-no-reflect")
                if (namedDiagnostics || execution.captureDraftDiagnosticRanges ||
                    execution.savedNavigation == KotlinCompilerSavedNavigation.SIGNATURE_HELP
                ) add("-Xrender-internal-diagnostic-names")
                javaSources.forEach { path ->
                    val file = requireNotNull(overlay.toOverlayPath(path))
                    require(file.fileName.toString().endsWith(".java") && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                    add(file.toString())
                }
                if (classpath.isNotEmpty()) {
                    add("-classpath"); add(classpath.joinToString(System.getProperty("path.separator")))
                }
                add("-d"); add(outputDirectory.toString())
                addAll(overlaySources.map(Path::toString))
            }
            val execution = execute(snapshot.hash, overlay, compilerArguments, execution.cancellation, projectClasspath.size)
            if (this.execution.parameterHintsOnly && projectClasspath.isNotEmpty()) {
                validateClasspathEvidence(snapshot)?.let { return KotlinCompilerDiagnosticsResult.Refused(it, attestation(execution.provenance)) }
            }
            val mutations = overlay.verifySourcesUnchanged()
            if (mutations.isNotEmpty()) return KotlinCompilerDiagnosticsResult.Error(mutations.first(), attestation(execution.provenance))
            val parsed = parse(execution.output, snapshot, overlay, attestation(execution.provenance))
            if ((compiledOutputConsumer != null || compiledSymbolsConsumer != null) &&
                parsed is KotlinCompilerDiagnosticsResult.Available &&
                parsed.diagnostics.none { it.severity == Diagnostic.Severity.ERROR }) {
                try {
                    compiledOutputConsumer?.invoke(outputDirectory)
                    compiledSymbolsConsumer?.invoke(outputDirectory, parsed)
                } catch (failure: Exception) {
                    throw CompiledOutputConsumerException(failure)
                }
                val outputMutation = overlay.verifySourcesUnchanged()
                if (outputMutation.isNotEmpty()) return KotlinCompilerDiagnosticsResult.Error(
                    outputMutation.first(), attestation(execution.provenance),
                )
            }
            parsed
        } catch (failure: KotlinCompilerExecutionException) {
            error(failure.code, failure.message ?: "Kotlin compiler diagnostics failed", attestation(failure.provenance))
        } catch (_: CompiledOutputConsumerException) {
            error("kotlin.compiledOutputConsumerFailed", "Kotlin compiled-output evidence consumer failed", attestation())
        } catch (_: Exception) {
            error("kotlin.compilerDiagnosticsFailed", "Kotlin compiler diagnostics failed", attestation())
        } finally {
            overlay.close()
        }
    }

    fun analyzeSymbols(snapshot: ProjectSnapshot): KotlinCompilerSymbolsResult = when (val result = analyze(snapshot)) {
        is KotlinCompilerDiagnosticsResult.Available -> {
            val attestation = result.attestation.copy(backend = SYMBOL_BACKEND)
            val symbols = result.symbols
            when {
                symbols != null -> KotlinCompilerSymbolsResult.Available(
                    symbols, attestation, result.usages, result.externalTypeUsages,
                    result.externalCallableUsages, result.declarations,
                )
                result.symbolFailure?.code == "kotlin.compilerSymbolsInvalid" ->
                    KotlinCompilerSymbolsResult.Error(result.symbolFailure, attestation)
                else -> KotlinCompilerSymbolsResult.Refused(
                    result.symbolFailure ?: diagnostic(
                        "kotlin.symbolsUnavailable", "Kotlin compiler symbols are unavailable for this snapshot",
                    ),
                    attestation,
                )
            }
        }
        is KotlinCompilerDiagnosticsResult.Refused -> KotlinCompilerSymbolsResult.Refused(
            result.reason, result.attestation.copy(backend = SYMBOL_BACKEND),
        )
        is KotlinCompilerDiagnosticsResult.Error -> KotlinCompilerSymbolsResult.Error(
            result.failure, result.attestation.copy(backend = SYMBOL_BACKEND),
        )
    }

    internal fun parseWorkerOutputForTest(output: String, snapshot: ProjectSnapshot): KotlinCompilerDiagnosticsResult {
        val model = snapshot.buildModels.singleOrNull { it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID }
        val overlay = SemanticWorkspaceOverlay.create(snapshot)
        return try {
            parse(output, snapshot, overlay, KotlinCompilerDiagnosticsAttestation(
                backend = BACKEND,
                kotlinVersion = toolchain.provenance.kotlinVersion,
                javaVersion = toolchain.provenance.javaVersion,
                toolchainProjectionHash = toolchain.provenance.projectionHash,
                buildProjectionHash = model?.attributes?.get("projectionHash").orEmpty(),
                snapshotHash = snapshot.hash,
                process = null,
            ))
        } finally {
            overlay.close()
        }
    }

    internal fun standaloneScriptWorker(
        contextHash: String,
        overlay: SemanticWorkspaceOverlay,
        arguments: List<String>,
        cancellation: SemanticCancellationToken,
    ): String? {
        if (validateToolchain() != null) return null
        val result = runCatching { execute(contextHash, overlay, arguments, cancellation).output }.getOrNull()
        return result?.takeIf { !cancellation.isCancellationRequested() && validateToolchain() == null }
    }

    private fun execute(
        snapshotHash: String,
        overlay: SemanticWorkspaceOverlay,
        compilerArguments: List<String>,
        cancellation: SemanticCancellationToken? = null,
        dependencyCount: Int = 0,
    ): CompilerExecution {
        val bridgeLocation = Path.of(execution.bridgeClass.protectionDomain.codeSource.location.toURI())
            .toAbsolutePath().normalize()
        require(Files.exists(bridgeLocation, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(bridgeLocation)) {
            "Kotlin compiler bridge location is unavailable"
        }
        val processClasspath = (listOf(bridgeLocation) + toolchain.compilerClasspath).distinct()
        val launcherClasspath = overlay.root.resolve(".refactorkit-kotlin-compiler-classpath.jar")
        val temporaryDirectory = overlay.root.resolve(".refactorkit-kotlin-tmp")
        val homeDirectory = overlay.root.resolve(".refactorkit-kotlin-home")
        Files.createDirectories(temporaryDirectory)
        Files.createDirectories(homeDirectory)
        writeLauncherClasspathJar(launcherClasspath, processClasspath)
        val evidenceOptions = buildList {
            execution.savedNavigation?.let { add("-Drefactorkit.kotlin.savedNavigation=${it.wire}") }
            execution.signaturePath?.let { source ->
                val path = requireNotNull(overlay.toOverlayPath(source)) { "Signature source is absent from the compiler overlay" }
                add("-Drefactorkit.kotlin.signaturePath=${path.toRealPath()}")
                if (execution.signatureFocus != null || execution.parameterHintLines != null) {
                    val text = Files.readString(path)
                    val mapper = CompilerOffsetMapper(text)
                    execution.signatureFocus?.let { point ->
                        val offset = runCatching { TextEdits.offsetOf(text, point) }.getOrNull()
                        offset?.let(mapper::compilerOffset)?.let { cursor ->
                            add("-Drefactorkit.kotlin.signatureFocus=$cursor")
                        }
                    }
                    execution.parameterHintLines?.let { lines ->
                        val start = TextEdits.offsetOf(text, SourcePosition(lines.first, 0))
                        val end = if (lines.last == text.count { it == '\n' }) text.length
                            else TextEdits.offsetOf(text, SourcePosition(lines.last + 1, 0))
                        add("-Drefactorkit.kotlin.parameterHintStart=${checkNotNull(mapper.compilerOffset(start))}")
                        add("-Drefactorkit.kotlin.parameterHintEnd=${checkNotNull(mapper.compilerOffset(end))}")
                    }
                }
            }
            if (execution.parameterHintsOnly) {
                add("-Drefactorkit.kotlin.parameterHintsOnly=true")
                if (dependencyCount > 0) add("-Drefactorkit.kotlin.parameterHintDependencyCount=$dependencyCount")
            }
            execution.cursorProbe?.let { probe ->
                val selection = probe.location
                overlay.toOverlayPath(selection.path)?.let { file ->
                    val text = Files.readString(file)
                    val offset = runCatching { TextEdits.offsetOf(text, selection.range.start) }.getOrNull()
                    offset?.let(CompilerOffsetMapper(text)::compilerOffset)?.let { compilerOffset ->
                        add("-Drefactorkit.kotlin.valueHoverPath=$file")
                        add("-Drefactorkit.kotlin.valueHoverOffset=$compilerOffset")
                        probe.receiverPrefix?.let { add("-Drefactorkit.kotlin.receiverCompletionPrefix=$it") }
                        probe.lexicalPrefix?.let { add("-Drefactorkit.kotlin.lexicalCompletionPrefix=$it") }
                        if (probe.objectAliasNavigation) add("-Drefactorkit.kotlin.objectAliasNavigation=true")
                        if (probe.typeDefinition) add("-Drefactorkit.kotlin.captureTypeDefinition=true")
                        if (probe.typeAliasDefinition) add("-Drefactorkit.kotlin.captureTypeAliasDefinition=true")
                        if (probe.typeAliasReferences) add("-Drefactorkit.kotlin.captureTypeAliasReferences=true")
                    }
                }
            }
            if (execution.allowFunctionTypeAliases) add("-Drefactorkit.kotlin.allowFunctionTypeAliases=true")
            if (execution.captureDeclarationsOnly) add("-Drefactorkit.kotlin.captureDeclarationsOnly=true")
            if (execution.captureImportBindings) add("-Drefactorkit.kotlin.captureImportBindings=true")
            if (execution.captureBinaryCallableReferences) add("-Drefactorkit.kotlin.captureBinaryCallableReferences=true")
            if (execution.captureOrdinaryCommentRanges) add("-Drefactorkit.kotlin.ordinaryCommentRanges=true")
            if (execution.captureTypeAliasBindings) add("-Drefactorkit.kotlin.captureTypeAliasBindings=true")
            if (execution.propertyNavigation) add("-Drefactorkit.kotlin.propertyNavigation=true")
            if (execution.captureInitializerExpressions) add("-Drefactorkit.kotlin.captureInitializerExpressions=true")
            if (execution.captureLocalVariables) add("-Drefactorkit.kotlin.captureLocalVariables=true")
            if (execution.captureExternalJavaFields) add("-Drefactorkit.kotlin.captureExternalJavaFields=true")
            if (execution.javaDependencyNavigation) add("-Drefactorkit.kotlin.javaDependencyNavigation=true")
            if (execution.sourceOutline) add("-Drefactorkit.kotlin.sourceOutline=true")
        }
        val arguments = evidenceOptions + listOf(
            "-Xmx${COMPILER_HEAP_MIB}m",
            "-Dfile.encoding=UTF-8",
            "-Duser.language=en",
            "-Duser.country=US",
            "-Djava.io.tmpdir=$temporaryDirectory",
            "-Duser.home=$homeDirectory",
            "-cp",
            launcherClasspath.toString(),
            execution.bridgeClass.name,
            snapshotHash,
            overlay.root.toString(),
            "--",
        ) + compilerArguments
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(execution.requestTimeoutMillis)
        repeat(2) { attempt ->
            val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
            try {
                return executeAttempt(arguments, overlay.root, remainingMillis, cancellation)
            } catch (failure: KotlinCompilerExecutionException) {
                if (attempt != 0 || failure.code != "kotlin.compilerDiagnosticsFailed" ||
                    System.nanoTime() >= deadline) throw failure
            }
        }
        error("unreachable Kotlin compiler attempt state")
    }

    private fun executeAttempt(
        arguments: List<String>,
        workingDirectory: Path,
        timeoutMillis: Long,
        cancellation: SemanticCancellationToken?,
    ): CompilerExecution {
        if (cancellation?.isCancellationRequested() == true) throw KotlinCompilerExecutionException(
            "kotlin.compilerDiagnosticsCancelled", "Kotlin compiler analysis was cancelled", null,
        )
        val manager = ExternalSemanticProcessManager(maxProcesses = 1)
        val process = manager.launch(SemanticProcessSpec(
            id = "kotlin-compiler-${SEQUENCE.getAndIncrement()}",
            executable = toolchain.javaExecutable,
            arguments = arguments,
            workingDirectory = workingDirectory,
            // The process manager clears the environment. The JVM needs a UTF-8 native path encoding.
            environment = if (System.getProperty("os.name").equals("Linux", ignoreCase = true)) {
                mapOf("LANG" to "C.UTF-8", "LC_ALL" to "C.UTF-8")
            } else emptyMap(),
            limits = SemanticProcessLimits(
                maxStdoutBytes = MAX_OUTPUT_BYTES,
                maxStderrBytes = MAX_STDERR_BYTES,
                gracefulShutdownMillis = 1_000,
            ),
        ))
        val reader = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "refactorkit-kotlin-compiler-output").apply { isDaemon = true }
        }
        try {
            val future = reader.submit<String> { process.output.bufferedReader(Charsets.UTF_8).readText() }
            val exited = process.awaitExit(timeoutMillis, cancellation)
            if (cancellation?.isCancellationRequested() == true) throw KotlinCompilerExecutionException(
                "kotlin.compilerDiagnosticsCancelled", "Kotlin compiler analysis was cancelled", process.provenance,
            )
            if (!exited) throw KotlinCompilerExecutionException(
                "kotlin.compilerDiagnosticsTimeout", "Kotlin compiler diagnostics timed out", process.provenance,
            )
            val text = try {
                future.get(minOf(2_000, timeoutMillis), TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                throw KotlinCompilerExecutionException(
                    "kotlin.compilerDiagnosticsOutputInvalid",
                    "Kotlin compiler worker output was unavailable or exceeded its limit",
                    process.provenance,
                )
            }
            if (process.exitCode != 0) throw KotlinCompilerExecutionException(
                "kotlin.compilerDiagnosticsFailed",
                if (process.stderrTruncated()) "Kotlin compiler worker failed with truncated stderr"
                else "Kotlin compiler worker failed",
                process.provenance,
            )
            return CompilerExecution(text, process.provenance)
        } finally {
            reader.shutdownNow()
            process.close()
            manager.close()
        }
    }

    private fun writeLauncherClasspathJar(path: Path, entries: List<Path>) {
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.CLASS_PATH] = entries.joinToString(" ") {
                it.toUri().toASCIIString()
            }
        }
        JarOutputStream(Files.newOutputStream(path), manifest).use { }
    }

    private fun parse(
        output: String,
        snapshot: ProjectSnapshot,
        overlay: SemanticWorkspaceOverlay,
        attestation: KotlinCompilerDiagnosticsAttestation,
    ): KotlinCompilerDiagnosticsResult {
        val payload = runCatching { JSON.parseToJsonElement(output).jsonObject }.getOrNull()
            ?: return error("kotlin.compilerDiagnosticsInvalid", "Kotlin compiler worker returned invalid JSON", attestation)
        if (payload.int("schema") != 1 || payload.boolean("complete") != true) return error(
            payload.string("failure")?.takeIf { it.startsWith("kotlin.") } ?: "kotlin.compilerDiagnosticsIncomplete",
            "Kotlin compiler worker did not complete",
            attestation,
        )
        if (payload.string("snapshotHash") != snapshot.hash) return error(
            "kotlin.compilerDiagnosticsSnapshotMismatch", "Kotlin compiler worker attested another snapshot", attestation,
        )
        val exitCode = payload.string("exitCode") ?: return error(
            "kotlin.compilerDiagnosticsInvalid", "Kotlin compiler worker omitted its exit code", attestation,
        )
        if (exitCode !in setOf("OK", "COMPILATION_ERROR")) return error(
            "kotlin.compilerInternalError", "Kotlin compiler terminated with $exitCode", attestation,
        )
        val encoded = payload.string("xmlBase64") ?: return error(
            "kotlin.compilerDiagnosticsInvalid", "Kotlin compiler worker omitted diagnostics", attestation,
        )
        val xml = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
            ?.takeIf { it.size <= MAX_XML_BYTES }
            ?: return error("kotlin.compilerDiagnosticsInvalid", "Kotlin compiler diagnostics payload is invalid", attestation)
        val diagnostics = parseXml(xml, snapshot, overlay).getOrElse {
            return error("kotlin.compilerDiagnosticsInvalid", "Kotlin compiler XML is invalid", attestation)
        }
        if (exitCode == "COMPILATION_ERROR" && diagnostics.none { it.severity == Diagnostic.Severity.ERROR }) return error(
            "kotlin.compilerDiagnosticsIncomplete", "Kotlin compiler reported failure without an error diagnostic", attestation,
        )
        val symbols = parseSymbols(payload, snapshot, overlay)
        val ambiguousJavaCalls = if (exitCode == "COMPILATION_ERROR" &&
            execution.savedNavigation == KotlinCompilerSavedNavigation.SIGNATURE_HELP && payload["ambiguousJavaCalls"] != null
        ) runCatching {
            parseAmbiguousJavaCalls(payload, snapshot.files.associateBy { it.path.normalize() }, overlay.root.toRealPath())
        }.getOrDefault(emptyList()) else emptyList()
        return KotlinCompilerDiagnosticsResult.Available(
            diagnostics,
            attestation,
            symbols = symbols.getOrNull()?.index,
            usages = symbols.getOrNull()?.usages.orEmpty(),
            externalTypeUsages = symbols.getOrNull()?.externalTypeUsages.orEmpty(),
            externalCallableUsages = symbols.getOrNull()?.externalCallableUsages.orEmpty(),
            externalFieldUsages = symbols.getOrNull()?.externalFields.orEmpty(),
            initializerExpressions = symbols.getOrNull()?.initializerExpressions.orEmpty(),
            pureIntExpressions = symbols.getOrNull()?.pureIntExpressions.orEmpty(),
            parameterReorderCalls = symbols.getOrNull()?.parameterReorderCalls.orEmpty(),
            directExternalCalls = symbols.getOrNull()?.directExternalCalls.orEmpty(),
            typeInheritance = symbols.getOrNull()?.typeInheritance?.takeIf {
                execution.savedNavigation == KotlinCompilerSavedNavigation.IMPLEMENTATIONS ||
                    execution.savedNavigation == KotlinCompilerSavedNavigation.HIERARCHY
            },
            callSites = symbols.getOrNull()?.callSites?.takeIf { execution.savedNavigation == KotlinCompilerSavedNavigation.CALL_HIERARCHY },
            declarations = symbols.getOrNull()?.declarations.orEmpty(),
            symbolFailure = symbols.exceptionOrNull()?.asSymbolDiagnostic(),
            ordinaryComments = if (execution.captureOrdinaryCommentRanges && symbols.isSuccess) {
                runCatching { parseSourceRanges(payload, "ordinaryComments", snapshot, overlay) }.getOrDefault(emptyMap())
            } else emptyMap(),
            importDirectives = if (symbols.isSuccess && payload["importDirectives"] != null) {
                runCatching { parseSourceRanges(payload, "importDirectives", snapshot, overlay) }.getOrNull()
            } else null,
            callableReferences = symbols.getOrNull()?.callableReferences,
            signatureCalls = symbols.getOrNull()?.signatureCalls.orEmpty(),
            inferredTypeHints = symbols.getOrNull()?.inferredTypeHints.orEmpty(),
            declarationSignatures = symbols.getOrNull()?.declarationSignatures.orEmpty(),
            valueHover = symbols.getOrNull()?.valueHover,
            typeDefinitionTarget = symbols.getOrNull()?.typeDefinitionTarget,
            typeDefinitionBinaryOwner = symbols.getOrNull()?.typeDefinitionBinaryOwner,
            typeAliasDefinition = symbols.getOrNull()?.typeAliasDefinition,
            typeAliasBindings = symbols.getOrNull()?.typeAliasBindings.orEmpty(),
            receiverCandidates = symbols.getOrNull()?.receiverCandidates,
            lexicalCandidates = symbols.getOrNull()?.lexicalCandidates,
            lexicalFunctions = symbols.getOrNull()?.lexicalFunctions,
            lexicalCall = symbols.getOrNull()?.lexicalCall,
            ambiguousJavaCalls = ambiguousJavaCalls,
            incompleteKotlinCalls = if (exitCode == "COMPILATION_ERROR" &&
                execution.savedNavigation == KotlinCompilerSavedNavigation.SIGNATURE_HELP && payload["incompleteKotlinCalls"] != null
            ) runCatching {
                parseIncompleteKotlinCalls(payload, snapshot.files.associateBy { it.path.normalize() }, overlay.root.toRealPath())
            }.getOrDefault(emptyList()) else emptyList(),
        )
    }

    private fun parseSourceRanges(
        payload: JsonObject,
        key: String,
        snapshot: ProjectSnapshot,
        overlay: SemanticWorkspaceOverlay,
    ): Map<Path, List<IntRange>> {
        val files = payload[key] as? JsonObject ?: error("Invalid Kotlin source ranges")
        val sources = snapshot.files.filter { it.languageId == "kotlin" }.associateBy { it.path.normalize() }
        val overlayRoot = overlay.root.toRealPath()
        var count = 0
        return buildMap {
            for ((path, entries) in files) {
                val canonical = Path.of(path).toRealPath()
                check(canonical.startsWith(overlayRoot))
                val relative = overlayRoot.relativize(canonical)
                val source = sources.getValue(relative)
                val mapper = CompilerOffsetMapper(source.content)
                var previousEnd = 0
                val ranges = (entries as JsonArray).map { entry ->
                    check(++count <= 4096)
                    val pair = entry as JsonArray
                    check(pair.size == 2 && pair.all { it is JsonPrimitive && !it.isString })
                    val start = checkNotNull(mapper.sourceOffset(pair[0].jsonPrimitive.content.toInt()))
                    val end = checkNotNull(mapper.sourceOffset(pair[1].jsonPrimitive.content.toInt()))
                    check(start >= previousEnd && start < end)
                    previousEnd = end
                    start until end
                }
                check(put(relative, ranges) == null)
            }
        }
    }

    private fun parseSymbols(
        payload: JsonObject,
        snapshot: ProjectSnapshot,
        overlay: SemanticWorkspaceOverlay,
    ): Result<ParsedKotlinSymbols> = runCatching {
        if (payload.boolean("symbolsComplete") != true) {
            val code = payload.string("symbolFailure")?.takeIf { it in SYMBOL_REFUSAL_CODES }
                ?: "kotlin.compilerSymbolsInvalid"
            throw SymbolPayloadException(code)
        }
        val encoded = payload["symbols"] as? JsonArray
            ?: throw SymbolPayloadException("kotlin.compilerSymbolsInvalid")
        check(encoded.size <= MAX_SYMBOLS) { "Kotlin compiler symbol limit exceeded" }
        val overlayRoot = overlay.root.toRealPath()
        val sourcePaths = snapshot.files.associateBy { it.path.normalize() }
        val ids = linkedSetOf<SymbolId>()
        val offsetMappers = mutableMapOf<Path, CompilerOffsetMapper>()
        val identityIds = linkedMapOf<String, SymbolId>()
        val declarations = linkedMapOf<SymbolId, KotlinCompilerDeclarationEvidence>()
        val symbols = encoded.map { item ->
            val value = item as? JsonObject ?: error("Kotlin compiler symbol is not an object")
            check(value.keys - "jvmStaticBridgeOwner" - "standardLazyDelegate" - "safeDeleteConstantInitializer" - "safeDeleteMemberProperty" - "integerExpressionParameterReads" - "parameterSyntax" - "topLevelConstant" - "safeDeleteEndOffset" - "safeDeleteKDocOffsets" - "safeDeleteExtensionHeaderOffset" - "mangledInternalMember" - "blockReturnValues" - "inferredIntegerReturnType" == SYMBOL_FIELDS) {
                "Kotlin compiler symbol fields are invalid"
            }
            val identity = value.string("identity")?.takeIf { it.length in 1..MAX_SYMBOL_IDENTITY_CHARS }
                ?: error("Kotlin compiler symbol identity is invalid")
            val kind = value.string("kind")?.let { runCatching { Symbol.Kind.valueOf(it) }.getOrNull() }
                ?.takeIf { it in SYMBOL_KINDS || (execution.captureLocalVariables && it == Symbol.Kind.VARIABLE) }
                ?: error("Kotlin compiler symbol kind is invalid")
            val selectionText = value.string("selectionText")?.takeIf { it.length in 1..MAX_SYMBOL_NAME_CHARS }
                ?: error("Kotlin compiler symbol selection text is invalid")
            val name = value.string("name")?.takeIf {
                it.length in 1..MAX_SYMBOL_NAME_CHARS && (JVM_NAME.matches(it) ||
                    execution.sourceOutline && kind == Symbol.Kind.PROPERTY && KotlinJvmNames.isEscapedSourceName(it, selectionText))
            } ?: error("Kotlin compiler symbol name is invalid")
            val owner = value.string("owner")?.takeIf {
                it.length in 1..MAX_SYMBOL_IDENTITY_CHARS && SYMBOL_IDENTITY.matches(it)
            } ?: error("Kotlin compiler symbol owner is invalid")
            val jvmName = value.string("jvmName")?.takeIf { it.length <= MAX_SYMBOL_NAME_CHARS }
                ?: error("Kotlin compiler symbol JVM name is invalid")
            val descriptor = value.string("descriptor")?.takeIf { it.length <= MAX_JVM_DESCRIPTOR_CHARS }
                ?: error("Kotlin compiler symbol descriptor is invalid")
            val hasExtensionReceiver = value.boolean("extensionReceiver")
                ?: error("Kotlin compiler extension-receiver evidence is missing")
            val id = when (kind) {
                Symbol.Kind.FUNCTION -> {
                    check(JVM_MEMBER_NAME.matches(jvmName) && JVM_METHOD_DESCRIPTOR.matches(descriptor) &&
                        identity == "$owner#$jvmName$descriptor") {
                        "Kotlin compiler callable identity is invalid"
                    }
                    SymbolId("kotlin-jvm-callable-v1:${sha256("kotlin-jvm-callable-v1\u0000$owner\u0000$jvmName\u0000$descriptor")}")
                }
                Symbol.Kind.CONSTRUCTOR -> {
                    check(jvmName == "<init>" && JVM_METHOD_DESCRIPTOR.matches(descriptor) &&
                        descriptor.endsWith("V") && identity == "$owner#<init>$descriptor") {
                        "Kotlin compiler constructor identity is invalid"
                    }
                    SymbolId("kotlin-jvm-constructor-v1:${sha256("kotlin-jvm-constructor-v1\u0000$owner\u0000$descriptor")}")
                }
                Symbol.Kind.PROPERTY -> {
                    val validDescriptor = if (hasExtensionReceiver) {
                        JVM_METHOD_DESCRIPTOR.matches(descriptor) && !descriptor.startsWith("()") && !descriptor.endsWith(")V")
                    } else JVM_FIELD_DESCRIPTOR.matches(descriptor)
                    check(jvmName == name && validDescriptor && identity == "$owner#property:$name:$descriptor") {
                        "Kotlin compiler property identity is invalid"
                    }
                    SymbolId("kotlin-jvm-property-v1:${sha256("kotlin-jvm-property-v1\u0000$owner\u0000$name\u0000$descriptor")}")
                }
                Symbol.Kind.PARAMETER, Symbol.Kind.TYPE_PARAMETER -> {
                    val methodDescriptor = descriptor.substringBeforeLast('@', "")
                    val ordinal = descriptor.substringAfterLast('@', "").toIntOrNull()
                    val family = if (kind == Symbol.Kind.PARAMETER) "parameter" else "type-parameter"
                    check(JVM_METHOD_DESCRIPTOR.matches(methodDescriptor) && ordinal != null && ordinal >= 0 &&
                        (JVM_MEMBER_NAME.matches(jvmName) || jvmName == "<init>") &&
                        identity == "$owner#$family:$jvmName$descriptor") {
                        "Kotlin compiler $family identity is invalid"
                    }
                    SymbolId("kotlin-jvm-$family-v1:${sha256("kotlin-jvm-$family-v1\u0000$owner\u0000$jvmName\u0000$descriptor")}")
                }
                Symbol.Kind.VARIABLE -> {
                    check(owner == "kotlinLocal" && jvmName.isEmpty() && descriptor.isEmpty() &&
                        LOCAL_VARIABLE_IDENTITY.matches(identity)) { "Kotlin compiler local identity is invalid" }
                    SymbolId("kotlin-local-variable-v1:${sha256("kotlin-local-variable-v1\u0000$identity")}")
                }
                else -> {
                    check(jvmName.isEmpty() && descriptor.isEmpty() && identity == owner &&
                        SYMBOL_IDENTITY.matches(identity) &&
                        identity.substringAfterLast('.').substringAfterLast('$') == name) {
                        "Kotlin compiler type identity is invalid"
                    }
                    SymbolId("kotlin-jvm-type-v1:${sha256("kotlin-jvm-type-v1\u0000$identity")}")
                }
            }
            val visibility = value.string("visibility")?.let {
                runCatching { KotlinDeclarationVisibility.valueOf(it) }.getOrNull()
            } ?: error("Kotlin compiler symbol visibility is invalid")
            val jvmStaticBridgeOwner = value["jvmStaticBridgeOwner"]?.let { evidence ->
                val bridgeOwner = (evidence as? JsonPrimitive)?.takeIf { it.isString }?.content
                check(bridgeOwner != null && kind == Symbol.Kind.FUNCTION &&
                    descriptor in setOf("(I)I", "(J)I", "(Ljava/lang/String;)I") && visibility == KotlinDeclarationVisibility.PUBLIC && jvmName == name &&
                    SYMBOL_IDENTITY.matches(bridgeOwner) && owner == bridgeOwner + "\$Companion") {
                    "Kotlin compiler static companion bridge evidence is invalid"
                }
                bridgeOwner
            }
            val isCompanion = value.boolean("companion")
                ?: error("Kotlin compiler companion evidence is missing")
            check(!isCompanion || (kind == Symbol.Kind.OBJECT && '$' in identity)) {
                "Kotlin compiler companion evidence is invalid"
            }
            val isTopLevelFunction = value.boolean("topLevelFunction")
                ?: error("Kotlin compiler top-level-function evidence is missing")
            check(!isTopLevelFunction || (kind == Symbol.Kind.FUNCTION && '$' !in owner)) {
                "Kotlin compiler top-level-function evidence is invalid"
            }
            val isMovePlainFunction = value.boolean("movePlainFunction")
                ?: error("Kotlin compiler move-plain-function evidence is missing")
            val containsCallableReference = value.boolean("containsCallableReference")
                ?: error("Kotlin compiler callable-reference evidence is missing")
            val overrideFamilyId = value.string("overrideFamilyId")
                ?.takeIf { it.isEmpty() || KOTLIN_OVERRIDE_FAMILY.matches(it) }
                ?: error("Kotlin compiler override-family evidence is invalid")
            val isHierarchyMember = value.boolean("hierarchyMember")
                ?: error("Kotlin compiler hierarchy evidence is missing")
            check(kind != Symbol.Kind.FUNCTION &&
                !(kind == Symbol.Kind.PARAMETER && jvmName != "<init>") || overrideFamilyId.isNotEmpty()) {
                "Kotlin compiler callable override-family evidence is missing"
            }
            check(!isHierarchyMember || kind in setOf(Symbol.Kind.FUNCTION, Symbol.Kind.PARAMETER)) {
                "Kotlin compiler hierarchy evidence is invalid"
            }
            val isTopLevelDeclaration = value.boolean("topLevelDeclaration")
                ?: error("Kotlin compiler top-level-declaration evidence is missing")
            val sourceTopLevelDeclarationCount = value.int("sourceTopLevelDeclarationCount")
                ?.takeIf { it in 0..MAX_SYMBOLS }
                ?: error("Kotlin compiler source declaration count is invalid")
            check((!isTopLevelDeclaration || sourceTopLevelDeclarationCount > 0) &&
                (!isTopLevelFunction || isTopLevelDeclaration) &&
                (!isMovePlainFunction || isTopLevelFunction)) {
                "Kotlin compiler declaration-shape evidence is invalid"
            }
            check(selectionText == name ||
                (execution.sourceOutline && KotlinJvmNames.isEscapedSourceName(name, selectionText)) ||
                (kind == Symbol.Kind.OBJECT && name == "Companion" && selectionText == "object") ||
                (kind == Symbol.Kind.CONSTRUCTOR && selectionText in setOf("constructor", "("))) {
                "Kotlin compiler symbol selection does not match its identity"
            }
            val rawPath = value.string("path") ?: error("Kotlin compiler symbol path is missing")
            val reported = Path.of(rawPath).toAbsolutePath().normalize()
            check(!Files.isSymbolicLink(reported) && Files.isRegularFile(reported, LinkOption.NOFOLLOW_LINKS)) {
                "Kotlin compiler symbol path is unsafe"
            }
            val canonical = reported.toRealPath()
            check(canonical.startsWith(overlayRoot) && canonical != overlayRoot) {
                "Kotlin compiler symbol path escapes overlay"
            }
            val relative = overlayRoot.relativize(canonical).normalize()
            val source = sourcePaths[relative] ?: error("Kotlin compiler symbol source is outside snapshot")
            val compilerStart = value.int("startOffset") ?: error("Kotlin compiler symbol start is invalid")
            val compilerEnd = value.int("endOffset") ?: error("Kotlin compiler symbol end is invalid")
            val compilerDeclarationStart = value.int("declarationStartOffset")
                ?: error("Kotlin compiler declaration start is invalid")
            val compilerDeclarationEnd = value.int("declarationEndOffset")
                ?: error("Kotlin compiler declaration end is invalid")
            val compilerBodyStart = value.int("bodyStartOffset")
                ?: error("Kotlin compiler body start is invalid")
            val compilerBodyEnd = value.int("bodyEndOffset")
                ?: error("Kotlin compiler body end is invalid")
            val simpleIntegerExpressionBody = value.boolean("simpleIntegerExpressionBody")
                ?: error("Kotlin compiler simple-expression evidence is missing")
            val integerExpressionParameterReads = if ("integerExpressionParameterReads" in value) {
                check(kind == Symbol.Kind.FUNCTION && isTopLevelFunction && visibility == KotlinDeclarationVisibility.PRIVATE &&
                    descriptor.matches(Regex("\\(I{1,16}\\)I")) && compilerBodyEnd - compilerBodyStart in 1..256) {
                    "Kotlin compiler integer expression parameter evidence is invalid"
                }
                requireNotNull(value.int("integerExpressionParameterReads")).also {
                    check(it in 0..128) { "Kotlin compiler integer expression parameter count is invalid" }
                }
            } else null
            val isSuspendFunction = value.boolean("suspendFunction")
                ?: error("Kotlin compiler suspend evidence is missing")
            val isDataClass = value.boolean("dataClass")
                ?: error("Kotlin compiler data-class evidence is missing")
            val isSealedClass = value.boolean("sealedClass")
                ?: error("Kotlin compiler sealed-class evidence is missing")
            val isValueClass = value.boolean("valueClass")
                ?: error("Kotlin compiler value-class evidence is missing")
            val isDelegatedProperty = value.boolean("delegatedProperty")
                ?: error("Kotlin compiler delegated-property evidence is missing")
            val isMutableDelegatedProperty = value.boolean("mutableDelegatedProperty")
                ?: error("Kotlin compiler delegated-property mutability evidence is missing")
            val standardLazyDelegate = "standardLazyDelegate" in value
            check(!standardLazyDelegate ||
                (value.boolean("standardLazyDelegate") == true && isDelegatedProperty && !isMutableDelegatedProperty &&
                    visibility == KotlinDeclarationVisibility.PRIVATE)
            ) { "Kotlin compiler standard lazy delegate evidence is invalid" }
            val plainPropertyKind = value.string("plainPropertyKind").let { shape ->
                if (shape == "NONE") null
                else KotlinPlainPropertyKind.entries.singleOrNull { it.name == shape }
                    ?: error("Kotlin compiler plain property evidence is invalid")
            }
            val topLevelConstant = "topLevelConstant" in value
            check(!topLevelConstant || (value.boolean("topLevelConstant") == true && kind == Symbol.Kind.PROPERTY &&
                isTopLevelDeclaration && !isDelegatedProperty && !hasExtensionReceiver && plainPropertyKind == null)) {
                "Kotlin top-level constant evidence is invalid"
            }
            val safeDeleteMemberProperty = "safeDeleteMemberProperty" in value
            check(!safeDeleteMemberProperty || (value.boolean("safeDeleteMemberProperty") == true &&
                kind == Symbol.Kind.PROPERTY && visibility == KotlinDeclarationVisibility.PRIVATE &&
                !isTopLevelDeclaration && !isCompanion && !isDelegatedProperty && !hasExtensionReceiver))
            val safeDeleteConstantInitializer = "safeDeleteConstantInitializer" in value
            check(!safeDeleteConstantInitializer || (value.boolean("safeDeleteConstantInitializer") == true &&
                kind == Symbol.Kind.PROPERTY &&
                (plainPropertyKind?.isTopLevel == true || plainPropertyKind?.isMember == true || safeDeleteMemberProperty) &&
                visibility == KotlinDeclarationVisibility.PRIVATE)) {
                "Kotlin compiler constant initializer evidence is invalid"
            }
            val hasJvmNameEffect = value.boolean("jvmNameEffect")
                ?: error("Kotlin compiler JVM-name evidence is missing")
            val isMangledInternalMember = "mangledInternalMember" in value
            check(!isMangledInternalMember || (value.boolean("mangledInternalMember") == true &&
                kind == Symbol.Kind.FUNCTION && visibility == KotlinDeclarationVisibility.INTERNAL &&
                !isTopLevelFunction && hasJvmNameEffect && jvmName.startsWith(name + '$') && jvmName.length > name.length + 1)) {
                "Kotlin compiler internal member JVM name evidence is invalid"
            }
            val hasExternalHierarchyBoundary = value.boolean("externalHierarchyBoundary")
                ?: error("Kotlin compiler external-hierarchy evidence is missing")
            check((!hasExtensionReceiver || kind in setOf(Symbol.Kind.FUNCTION, Symbol.Kind.PROPERTY)) &&
                (!isSuspendFunction || kind == Symbol.Kind.FUNCTION) &&
                (kind != Symbol.Kind.PROPERTY || !hasExtensionReceiver || isTopLevelDeclaration) &&
                (!(isDataClass || isValueClass) || kind == Symbol.Kind.CLASS) &&
                (!isSealedClass || kind in setOf(Symbol.Kind.CLASS, Symbol.Kind.INTERFACE)) &&
                (!isDelegatedProperty || (kind == Symbol.Kind.PROPERTY && !hasExtensionReceiver)) &&
                (!isMutableDelegatedProperty || isDelegatedProperty) &&
                (plainPropertyKind == null || (kind == Symbol.Kind.PROPERTY && !isDelegatedProperty && !hasExtensionReceiver &&
                    plainPropertyKind.isTopLevel == isTopLevelDeclaration)) &&
                (!hasJvmNameEffect || (kind == Symbol.Kind.FUNCTION && jvmName != name)) &&
                (!hasExternalHierarchyBoundary || (kind == Symbol.Kind.FUNCTION && isHierarchyMember))) {
                "Kotlin compiler advanced-shape evidence is invalid"
            }
            val offsetMapper = offsetMappers.getOrPut(relative) { CompilerOffsetMapper(source.content) }
            val start = offsetMapper.sourceOffset(compilerStart) ?: error("Kotlin compiler symbol start is invalid")
            val end = offsetMapper.sourceOffset(compilerEnd) ?: error("Kotlin compiler symbol end is invalid")
            val declarationStart = offsetMapper.sourceOffset(compilerDeclarationStart)
                ?: error("Kotlin compiler declaration start is invalid")
            val declarationEnd = offsetMapper.sourceOffset(compilerDeclarationEnd)
                ?: error("Kotlin compiler declaration end is invalid")
            val bodyOffsets = if (compilerBodyStart == -1 && compilerBodyEnd == -1) null else {
                val bodyStart = offsetMapper.sourceOffset(compilerBodyStart)
                    ?: error("Kotlin compiler body start is invalid")
                val bodyEnd = offsetMapper.sourceOffset(compilerBodyEnd)
                    ?: error("Kotlin compiler body end is invalid")
                bodyStart to bodyEnd
            }
            check(start >= 0 && end > start && end <= source.content.length &&
                source.content.substring(start, end) == selectionText &&
                declarationStart in 0..start && declarationEnd in end..source.content.length &&
                declarationEnd > declarationStart && bodyOffsets?.let { (bodyStart, bodyEnd) ->
                    bodyStart >= declarationStart && bodyEnd <= declarationEnd && bodyEnd > bodyStart
                } != false &&
                (!simpleIntegerExpressionBody || (kind == Symbol.Kind.FUNCTION && isTopLevelFunction &&
                    bodyOffsets != null && !source.content.substring(bodyOffsets.first, bodyOffsets.second).contains('\n')))) {
                "Kotlin compiler symbol range is invalid"
            }
            val declarationRange = SourceRange(
                position(source.content, declarationStart), position(source.content, declarationEnd),
            )
            val safeDeleteEnd = if ("safeDeleteEndOffset" in value) {
                check(isTopLevelDeclaration && kind in setOf(Symbol.Kind.FUNCTION, Symbol.Kind.PROPERTY) ||
                    visibility == KotlinDeclarationVisibility.PRIVATE && (kind == Symbol.Kind.FUNCTION ||
                        kind == Symbol.Kind.PROPERTY && (plainPropertyKind?.isMember == true || safeDeleteMemberProperty)))
                val compilerOffset = checkNotNull(value.int("safeDeleteEndOffset"))
                val offset = checkNotNull(offsetMapper.sourceOffset(compilerOffset))
                check(offset in end..declarationEnd)
                position(source.content, offset)
            } else null
            val safeDeleteExtensionHeader = if ("safeDeleteExtensionHeaderOffset" in value) {
                check(kind == Symbol.Kind.FUNCTION && isTopLevelFunction && hasExtensionReceiver &&
                    !isSuspendFunction && jvmName == name && visibility == KotlinDeclarationVisibility.PRIVATE)
                val compilerOffset = checkNotNull(value.int("safeDeleteExtensionHeaderOffset"))
                val offset = checkNotNull(offsetMapper.sourceOffset(compilerOffset))
                check(offset in declarationStart until start && source.content.startsWith("private", offset))
                position(source.content, offset)
            } else null
            val safeDeleteKDoc = value["safeDeleteKDocOffsets"]?.let { field ->
                check(kind == Symbol.Kind.FUNCTION && safeDeleteEnd != null && visibility == KotlinDeclarationVisibility.PRIVATE)
                val offsets = field as JsonArray
                check(offsets.size == 2 && offsets.all { it is JsonPrimitive && !it.isString })
                val docStart = checkNotNull(offsetMapper.sourceOffset(offsets[0].jsonPrimitive.content.toInt()))
                val docEnd = checkNotNull(offsetMapper.sourceOffset(offsets[1].jsonPrimitive.content.toInt()))
                check(docStart >= declarationStart && docStart < docEnd && docEnd <= start &&
                    source.content.startsWith("/**", docStart) && source.content.startsWith("*/", docEnd - 2))
                docStart until docEnd
            }
            val bodyRange = bodyOffsets?.let { (bodyStart, bodyEnd) ->
                SourceRange(position(source.content, bodyStart), position(source.content, bodyEnd))
            }
            val publicNumericReturnTarget = visibility == KotlinDeclarationVisibility.PUBLIC &&
                if (isTopLevelFunction) {
                    !hasExtensionReceiver || !isSuspendFunction &&
                        (descriptor.startsWith("(Ljava/lang/String;") || descriptor.startsWith("(I"))
                } else {
                    !isSuspendFunction && !isCompanion && !isHierarchyMember &&
                        !hasExternalHierarchyBoundary && !hasExtensionReceiver
                }
            val inferredIntegerReturnType = value["inferredIntegerReturnType"]?.let { payload ->
                val type = (payload as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                val resultDescriptor = when (type) {
                    "Int" -> "I"
                    "Long" -> "J"
                    "Int?" -> "Ljava/lang/Integer;"
                    "Long?" -> "Ljava/lang/Long;"
                    else -> null
                }
                check(resultDescriptor != null && kind == Symbol.Kind.FUNCTION && bodyOffsets != null &&
                    (visibility == KotlinDeclarationVisibility.PRIVATE || publicNumericReturnTarget) &&
                    (isSuspendFunction || descriptor.endsWith(")$resultDescriptor"))) {
                    "Kotlin compiler inferred return type is invalid"
                }
                checkNotNull(type)
            }
            val blockReturnValues = value["blockReturnValues"]?.let { payload ->
                val ranges = payload as? JsonArray ?: error("Kotlin compiler return ranges are invalid")
                val (bodyStart, bodyEnd) = checkNotNull(bodyOffsets)
                val publicTopLevel = publicNumericReturnTarget &&
                    (isSuspendFunction || descriptor.substringAfter(')') in setOf("I", "J", "Ljava/lang/Integer;", "Ljava/lang/Long;"))
                check(kind == Symbol.Kind.FUNCTION &&
                    (visibility == KotlinDeclarationVisibility.PRIVATE || publicTopLevel) &&
                    ranges.size <= 512 && source.content[bodyStart] == '{' && source.content[bodyEnd - 1] == '}')
                var previousStart = bodyStart
                ranges.map { entry ->
                    val offsets = entry as? JsonArray ?: error("Kotlin compiler return range is invalid")
                    check(offsets.size == 2 && offsets.all { it is JsonPrimitive && !it.isString })
                    val start = checkNotNull(offsetMapper.sourceOffset(offsets[0].jsonPrimitive.content.toInt()))
                    val end = checkNotNull(offsetMapper.sourceOffset(offsets[1].jsonPrimitive.content.toInt()))
                    check(start > previousStart && end > start && end < bodyEnd)
                    previousStart = start
                    SourceRange(position(source.content, start), position(source.content, end))
                }
            }
            val parameterSyntax = value["parameterSyntax"]?.let { field ->
                val offsets = field as? JsonArray ?: error("Kotlin compiler parameter syntax is invalid")
                check(kind == Symbol.Kind.PARAMETER &&
                    visibility in setOf(KotlinDeclarationVisibility.PRIVATE, KotlinDeclarationVisibility.PUBLIC) &&
                    offsets.size in setOf(2, 5)) {
                    "Kotlin compiler parameter syntax is invalid"
                }
                val positions = offsets.take(4).map {
                    val raw = (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull
                    requireNotNull(raw).let { offset -> requireNotNull(offsetMapper.sourceOffset(offset)) }
                }
                val (syntaxStart, syntaxEnd) = positions
                check(syntaxStart in 0..start && syntaxEnd in end..source.content.length)
                val defaultRange = if (positions.size == 4) {
                    val defaultStart = positions[2]
                    val defaultEnd = positions[3]
                    check(defaultStart in end until defaultEnd && defaultEnd <= syntaxEnd)
                    SourceRange(position(source.content, defaultStart), position(source.content, defaultEnd))
                } else null
                val nonThrowing = if (offsets.size == 5) {
                    val flag = (offsets[4] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull
                    check(flag == 0 || flag == 1) { "Kotlin compiler default evidence is invalid" }
                    flag == 1
                } else false
                KotlinCompilerParameterSyntax(
                    SourceRange(position(source.content, syntaxStart), position(source.content, syntaxEnd)), defaultRange, nonThrowing,
                )
            }
            check(ids.add(id) && identityIds.put(identity, id) == null &&
                declarations.put(id, KotlinCompilerDeclarationEvidence(
                    id = id,
                    visibility = visibility,
                    jvmIdentity = identity,
                    jvmOwner = owner,
                    jvmName = jvmName,
                    jvmDescriptor = descriptor,
                    isCompanion = isCompanion,
                    isTopLevelFunction = isTopLevelFunction,
                    isMovePlainFunction = isMovePlainFunction,
                    containsCallableReference = containsCallableReference,
                    overrideFamilyId = overrideFamilyId,
                    isHierarchyMember = isHierarchyMember,
                    isTopLevelDeclaration = isTopLevelDeclaration,
                    sourceTopLevelDeclarationCount = sourceTopLevelDeclarationCount,
                    declarationRange = declarationRange,
                    bodyRange = bodyRange,
                    blockReturnValues = blockReturnValues,
                    inferredIntegerReturnType = inferredIntegerReturnType,
                    isSimpleIntegerExpressionBody = simpleIntegerExpressionBody,
                    hasExtensionReceiver = hasExtensionReceiver,
                    isSuspendFunction = isSuspendFunction,
                    isDataClass = isDataClass,
                    isSealedClass = isSealedClass,
                    isValueClass = isValueClass,
                    isDelegatedProperty = isDelegatedProperty,
                    isMutableDelegatedProperty = isMutableDelegatedProperty,
                    plainPropertyKind = plainPropertyKind,
                    hasStandardLazyDelegate = standardLazyDelegate,
                    hasSafeDeleteConstantInitializer = safeDeleteConstantInitializer,
                    isSafeDeleteMemberProperty = safeDeleteMemberProperty,
                    safeDeleteEnd = safeDeleteEnd,
                    safeDeleteKDoc = safeDeleteKDoc,
                    safeDeleteExtensionHeader = safeDeleteExtensionHeader,
                    isTopLevelConstant = topLevelConstant,
                    integerExpressionParameterReads = integerExpressionParameterReads,
                    parameterSyntax = parameterSyntax,
                    hasJvmNameEffect = hasJvmNameEffect,
                    isMangledInternalMember = isMangledInternalMember,
                    hasExternalHierarchyBoundary = hasExternalHierarchyBoundary,
                    jvmStaticBridgeOwner = jvmStaticBridgeOwner,
                )) == null) {
                "Kotlin compiler symbol identity is duplicated"
            }
            Symbol(
                id = id,
                name = name,
                kind = kind,
                location = SourceLocation(relative, SourceRange(position(source.content, start), position(source.content, end))),
                languageId = "kotlin",
            )
        }.sortedBy { it.id.value }
        val aliasBindings = parseTypeAliasBindings(payload, sourcePaths, overlayRoot)
        val aliases = if (execution.sourceOutline) aliasBindings.map { binding ->
            val path = binding.location.path.toString().replace('\\', '/')
            val id = SymbolId("kotlin-source-type-alias-v1:" + sha256("kotlin-source-type-alias-v1\u0000$path\u0000${binding.name}"))
            check(ids.add(id)) { "Kotlin source alias identity is duplicated" }
            Symbol(id = id, name = binding.name, kind = Symbol.Kind.TYPE_ALIAS, location = binding.location, languageId = "kotlin")
        } else emptyList()
        check(symbols.size + aliases.size <= MAX_SYMBOLS) { "Kotlin compiler symbol limit exceeded" }
        val index = SymbolIndex((symbols + aliases).sortedBy { it.id.value })
        val usages = parseUsages(payload, sourcePaths, overlayRoot, identityIds, offsetMappers)
        val signatureCalls = if (execution.savedNavigation == KotlinCompilerSavedNavigation.SIGNATURE_HELP) {
            val callableSymbols = symbols.filter { it.kind == Symbol.Kind.FUNCTION || it.kind == Symbol.Kind.CONSTRUCTOR }
                .associateBy { it.id }
            val callables = identityIds.mapNotNull { (identity, id) -> callableSymbols[id]?.let { identity to it } }.toMap()
            parseSignatureCalls(payload, sourcePaths, overlayRoot, callables, usages.externalCallables, offsetMappers)
        } else emptyList()
        val declarationSignatures = if (execution.savedNavigation == KotlinCompilerSavedNavigation.SIGNATURE_HELP) {
            val functions = symbols.filter { it.kind == Symbol.Kind.FUNCTION }.mapTo(hashSetOf()) { it.id }
            parseDeclarationSignatures(payload, identityIds, functions)
        } else emptyMap()
        val typeSelection = payload["typeDefinitionTarget"]?.let { raw ->
            (raw as? JsonPrimitive)?.takeIf { it.isString && execution.cursorProbe?.typeDefinition == true }?.content
                ?: throw SymbolPayloadException("kotlin.compilerTypeDefinitionInvalid")
        }
        val typeDefinitionBinaryOwner = typeSelection?.takeIf { it.startsWith("binary:") }?.substringAfter(':')?.also { owner ->
            if (owner.length !in 1..1024 || owner.split('.').any { part ->
                    part.isEmpty() || part.any { it.isWhitespace() || it.isISOControl() || it in "/;[:" }
                }) throw SymbolPayloadException("kotlin.compilerTypeDefinitionInvalid")
        }
        val typeDefinitionTarget = typeSelection?.takeIf { typeDefinitionBinaryOwner == null }?.let { identity ->
            val target = identityIds[identity]
            if (target == null || symbols.none {
                    it.id == target && it.kind in setOf(Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.ENUM, Symbol.Kind.OBJECT)
                }) throw SymbolPayloadException("kotlin.compilerTypeDefinitionInvalid")
            target
        }
        ParsedKotlinSymbols(index, usages.internal, usages.externalTypes, usages.externalCallables, declarations.toMap(),
            usages.externalFields, usages.initializerExpressions, usages.pureIntExpressions, usages.parameterReorderCalls, usages.directExternalCalls, usages.typeInheritance, usages.callSites, usages.callableReferences,
            signatureCalls, parseInferredTypeHints(payload, sourcePaths, offsetMappers),
            declarationSignatures, parseValueHover(payload, sourcePaths), typeDefinitionTarget, typeDefinitionBinaryOwner,
            parseTypeAliasDefinition(payload, sourcePaths, overlayRoot),
            aliasBindings,
            parseCompletionCandidates(payload["receiverCandidates"], execution.cursorProbe?.receiverPrefix),
            parseLexicalCandidates(payload),
            parseCompletionCandidates(payload["lexicalFunctions"], execution.cursorProbe?.lexicalPrefix),
            parseLexicalCall(payload, sourcePaths))
    }

    private fun parseTypeAliasDefinition(
        payload: JsonObject,
        sources: Map<Path, org.refactorkit.core.SourceFile>,
        overlayRoot: Path,
    ): KotlinCompilerTypeAliasDefinition? {
        val raw = payload["typeAliasDefinition"] ?: return null
        fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerTypeAliasDefinitionInvalid")
        val item = (raw as? JsonObject)?.takeIf {
            it.keys == setOf("path", "name", "start", "end", "useName", "useStart", "useEnd", "filePrivate")
        } ?: invalid()
        val probe = execution.cursorProbe?.takeIf { it.typeAliasDefinition || it.typeAliasReferences }?.location ?: invalid()
        fun relativePath(row: JsonObject): Path {
            val reported = runCatching { Path.of(row.string("path") ?: invalid()).toRealPath() }.getOrNull()
                ?.takeIf { it.startsWith(overlayRoot) && it != overlayRoot } ?: invalid()
            return overlayRoot.relativize(reported)
        }
        val path = relativePath(item)
        fun tokenRange(row: JsonObject, path: Path, name: String, start: String, end: String): SourceRange {
            val text = sources[path]?.takeIf { it.languageId == "kotlin" }?.content ?: invalid()
            val mapper = CompilerOffsetMapper(text)
            val a = row.int(start)?.let(mapper::sourceOffset) ?: invalid()
            val b = row.int(end)?.let(mapper::sourceOffset) ?: invalid()
            if (a !in 0 until b || b > text.length || text.substring(a, b) != name) invalid()
            return SourceRange(position(text, a), position(text, b))
        }
        val name = item.string("name")?.takeIf(JVM_NAME::matches) ?: invalid()
        val useName = item.string("useName")?.takeIf(JVM_NAME::matches) ?: invalid()
        val use = tokenRange(item, probe.path, useName, "useStart", "useEnd")
        if (probe.range.start < use.start || probe.range.start >= use.end) invalid()
        val references = payload["typeAliasReferences"]?.let { raw ->
            if (execution.cursorProbe?.typeAliasReferences != true) invalid()
            val rows = (raw as? JsonArray)?.takeIf { it.size <= 10_000 } ?: invalid()
            rows.map { value ->
                val row = (value as? JsonObject)?.takeIf { it.keys == setOf("path", "name", "start", "end") } ?: invalid()
                val referencePath = relativePath(row)
                val token = row.string("name")?.takeIf(JVM_NAME::matches) ?: invalid()
                SourceLocation(referencePath, tokenRange(row, referencePath, token, "start", "end"))
            }.distinct()
        }
        val filePrivate = (item["filePrivate"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.booleanOrNull ?: invalid()
        return KotlinCompilerTypeAliasDefinition(
            name, filePrivate, SourceLocation(path, tokenRange(item, path, name, "start", "end")), references,
        )
    }

    private fun parseTypeAliasBindings(
        payload: JsonObject,
        sources: Map<Path, org.refactorkit.core.SourceFile>,
        overlayRoot: Path,
    ): List<KotlinCompilerTypeAliasBinding> {
        fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerTypeAliasBindingsInvalid")
        val raw = payload["typeAliasBindings"]
        if (!execution.captureTypeAliasBindings) {
            if (raw != null) invalid()
            return emptyList()
        }
        val rows = (raw as? JsonArray)?.takeIf { it.size <= 10_000 } ?: invalid()
        val mappers = mutableMapOf<Path, CompilerOffsetMapper>()
        fun offsets(row: JsonObject, path: Path, a: String, b: String): Pair<Int, Int> {
            val text = sources[path]?.content ?: invalid()
            val mapper = mappers.getOrPut(path) { CompilerOffsetMapper(text) }
            val start = row.int(a)?.let(mapper::sourceOffset) ?: invalid()
            val end = row.int(b)?.let(mapper::sourceOffset) ?: invalid()
            if (start !in 0 until end || end > text.length) invalid()
            return start to end
        }
        fun location(row: JsonObject): SourceLocation {
            val reported = runCatching { Path.of(row.string("path") ?: invalid()).toRealPath() }.getOrNull()
                ?.takeIf { it.startsWith(overlayRoot) && it != overlayRoot } ?: invalid()
            val path = overlayRoot.relativize(reported)
            val text = sources[path]?.takeIf { it.languageId == "kotlin" }?.content ?: invalid()
            val (start, end) = offsets(row, path, "start", "end")
            val name = row.string("name")?.takeIf(JVM_NAME::matches) ?: invalid()
            if (text.substring(start, end) != name) invalid()
            return SourceLocation(path, SourceRange(position(text, start), position(text, end)))
        }
        var references = 0
        val declarations = mutableSetOf<SourceLocation>()
        return rows.map { rawRow ->
            val row = (rawRow as? JsonObject)?.takeIf {
                it.keys == setOf("path", "name", "start", "end", "deleteStart", "deleteEnd", "references")
            } ?: invalid()
            val declaration = location(row)
            if (!declarations.add(declaration)) invalid()
            val deletion = if (row.int("deleteStart") == -1 && row.int("deleteEnd") == -1) null else {
                val text = sources.getValue(declaration.path).content
                val (start, end) = offsets(row, declaration.path, "deleteStart", "deleteEnd")
                SourceRange(position(text, start), position(text, end)).also {
                    if (it.start > declaration.range.start || it.end < declaration.range.end) invalid()
                }
            }
            val uses = row["references"] as? JsonArray ?: invalid()
            references += uses.size
            if (references > 10_000) invalid()
            KotlinCompilerTypeAliasBinding(checkNotNull(row.string("name")), declaration, deletion, uses.mapTo(linkedSetOf()) { use ->
                location((use as? JsonObject)?.takeIf { it.keys == setOf("path", "name", "start", "end") } ?: invalid())
            })
        }
    }

    private fun parseLexicalCandidates(payload: JsonObject): List<String>? {
        val value = payload["lexicalCandidates"] ?: return null
        fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerLexicalCandidatesInvalid")
        val prefix = execution.cursorProbe?.lexicalPrefix ?: invalid()
        val rows = (value as? JsonArray)?.takeIf { it.size <= 32 } ?: invalid()
        return rows.map { item ->
            (item as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf {
                it.startsWith(prefix) && it.length in 1..256 && it.none(Char::isISOControl)
            } ?: invalid()
        }.distinct()
    }

    private fun parseCompletionCandidates(
        value: JsonElement?,
        requestedPrefix: String?,
    ): List<KotlinCompilerReceiverCandidate>? {
        if (value == null) return null
        fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerCompletionCandidatesInvalid")
        val prefix = requestedPrefix ?: invalid()
        val rows = (value as? JsonArray)?.takeIf { it.size <= 32 } ?: invalid()
        val probeTypes = setOf("", "Boolean", "Byte", "Char", "Double", "Float", "Int", "Long", "Short", "String")
        return rows.map { item ->
            val entry = item as? JsonObject ?: invalid()
            val name = entry.string("name")?.takeIf { it.startsWith(prefix) && it.length in 1..256 } ?: invalid()
            val property = entry.boolean("property") ?: invalid()
            val args = (entry["argumentTypes"] as? JsonArray)?.takeIf { it.size <= 8 }?.map {
                (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf(probeTypes::contains) ?: invalid()
            } ?: invalid()
            if (property && args.isNotEmpty()) invalid()
            KotlinCompilerReceiverCandidate(name, property, args)
        }.distinct()
    }

    private fun parseLexicalCall(
        payload: JsonObject,
        sources: Map<Path, org.refactorkit.core.SourceFile>,
    ): KotlinCompilerLexicalCall? {
        val raw = payload["lexicalCall"] ?: return null
        fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerLexicalCallInvalid")
        val item = (raw as? JsonObject)?.takeIf { it.keys == setOf("start", "end", "name", "label") } ?: invalid()
        val probe = execution.cursorProbe ?: invalid()
        val prefix = probe.lexicalPrefix ?: invalid()
        val text = sources[probe.location.path]?.content ?: invalid()
        val mapper = CompilerOffsetMapper(text)
        val start = item.int("start")?.let(mapper::sourceOffset) ?: invalid()
        val end = item.int("end")?.let(mapper::sourceOffset) ?: invalid()
        val name = item.string("name")?.takeIf { it.startsWith(prefix) && it.none(Char::isISOControl) } ?: invalid()
        if (start >= end || text.substring(start, end) != name) invalid()
        val range = SourceRange(position(text, start), position(text, end))
        if (probe.location.range.start != range.start) invalid()
        val label = item.string("label")?.takeIf {
            (it.startsWith("fun ") || it.startsWith("suspend fun ")) && it.length <= 1024 && it.none(Char::isISOControl)
        } ?: invalid()
        return KotlinCompilerLexicalCall(SourceLocation(probe.location.path, range), label)
    }

    private fun parseValueHover(
        payload: JsonObject,
        sources: Map<Path, org.refactorkit.core.SourceFile>,
    ): KotlinCompilerValueHover? {
        val raw = payload["valueHover"] ?: return null
        fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerValueHoverInvalid")
        val item = raw as? JsonObject ?: invalid()
        if (item.keys != setOf("start", "end", "name", "prefix", "type", "kind")) invalid()
        val selection = execution.cursorProbe?.location ?: invalid()
        val text = sources[selection.path]?.content ?: invalid()
        val mapper = CompilerOffsetMapper(text)
        val start = item.int("start")?.let(mapper::sourceOffset) ?: invalid()
        val end = item.int("end")?.let(mapper::sourceOffset) ?: invalid()
        val name = item.string("name") ?: invalid()
        if (start >= end || text.substring(start, end) != name || name.any(Char::isISOControl)) invalid()
        val modifier = item.string("prefix")?.takeIf { it in setOf("", "val", "var") } ?: invalid()
        val type = item.string("type")?.takeIf { it.isNotBlank() && it.length <= 1024 && it.none(Char::isISOControl) }
            ?: invalid()
        val range = SourceRange(position(text, start), position(text, end))
        if (selection.range.start < range.start || selection.range.start >= range.end) invalid()
        val prefix = if (modifier.isEmpty()) "" else "$modifier "
        val kind = when (item.string("kind")) {
            "PARAMETER" -> Symbol.Kind.PARAMETER
            "VARIABLE" -> Symbol.Kind.VARIABLE
            "PROPERTY" -> Symbol.Kind.PROPERTY
            else -> invalid()
        }
        return KotlinCompilerValueHover(SourceLocation(selection.path, range), "$prefix$name: $type", kind)
    }

    private fun parseDeclarationSignatures(
        payload: JsonObject,
        identities: Map<String, SymbolId>,
        functions: Set<SymbolId>,
    ): Map<SymbolId, String> {
        val value = payload["declarationSignatures"] ?: return emptyMap()
        fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerDeclarationSignatureInvalid")
        val rows = (value as? JsonObject)?.takeIf { it.size <= 512 } ?: invalid()
        return rows.keys.associate { identity ->
            val id = identities[identity]?.takeIf(functions::contains) ?: invalid()
            val label = rows.string(identity)?.takeIf {
                (it.startsWith("fun ") || it.startsWith("suspend fun ")) && it.length <= 1024 && it.none(Char::isISOControl)
            } ?: invalid()
            id to label
        }
    }

    private fun parseIncompleteKotlinCalls(
        payload: JsonObject,
        sourcePaths: Map<Path, org.refactorkit.core.SourceFile>,
        overlayRoot: Path,
    ): List<KotlinCompilerIncompleteKotlinCall> {
        fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerSignatureCallInvalid")
        val rows = (payload["incompleteKotlinCalls"] as? JsonArray)?.takeIf { it.size in 1..8 } ?: invalid()
        val offsetMappers = mutableMapOf<Path, CompilerOffsetMapper>()
        val identifier = Regex("[a-zA-Z_][a-zA-Z_0-9]*")
        return rows.map { row ->
            val call = row as? JsonObject ?: invalid()
            if (call.keys != setOf("path", "start", "candidates")) invalid()
            val path = call.string("path")?.let { Path.of(it) } ?: invalid()
            if (!path.isAbsolute || Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) invalid()
            val canonical = path.toRealPath().takeIf { it.startsWith(overlayRoot) } ?: invalid()
            val relative = overlayRoot.relativize(canonical)
            val text = sourcePaths[relative]?.content ?: invalid()
            val mapper = offsetMappers.getOrPut(relative) { CompilerOffsetMapper(text) }
            val start = call.int("start")?.let(mapper::sourceOffset) ?: invalid()
            val end = start + KOTLIN_ARGUMENT_LABEL_PROBE.length
            if (text.substring(start, end) != KOTLIN_ARGUMENT_LABEL_PROBE) invalid()
            val candidates = (call["candidates"] as? JsonArray)?.takeIf { it.size in 1..4 } ?: invalid()
            val bindings = candidates.map { encoded ->
                val item = encoded as? JsonObject ?: invalid()
                if (item.keys != setOf("identity", "parameters", "occupied", "required", "variadic")) invalid()
                val identity = item.string("identity")?.takeIf {
                    it.length <= 1024 && it.none(Char::isISOControl) && it.indexOf('#') > 0 &&
                        it.substringAfter('#').indexOf('(') > 0 && it.substringAfter('(').contains(')')
                } ?: invalid()
                val parameters = (item["parameters"] as? JsonArray)?.takeIf { it.size in 1..32 }?.map {
                    (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.takeIf(identifier::matches) ?: invalid()
                } ?: invalid()
                if (parameters.distinct().size != parameters.size) invalid()
                fun ordinals(key: String): Set<Int> {
                    val values = item[key] as? JsonArray ?: invalid()
                    val result = values.map {
                        (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull
                            ?.takeIf { ordinal -> ordinal in parameters.indices } ?: invalid()
                    }.toSet()
                    if (result.size != values.size) invalid()
                    return result
                }
                val variadic = item.int("variadic")?.takeIf { it == -1 || it in parameters.indices } ?: invalid()
                KotlinCompilerIncompleteKotlinCandidate(identity, parameters, ordinals("occupied"), ordinals("required"),
                    variadic.takeIf { it >= 0 })
            }
            if (bindings.map { it.identity }.distinct().size != bindings.size) invalid()
            KotlinCompilerIncompleteKotlinCall(
                SourceLocation(relative, SourceRange(position(text, start), position(text, end))), bindings,
            )
        }.distinct()
    }

    private fun parseAmbiguousJavaCalls(
        payload: JsonObject,
        sourcePaths: Map<Path, org.refactorkit.core.SourceFile>,
        overlayRoot: Path,
    ): List<KotlinCompilerAmbiguousJavaCall> {
        val offsetMappers = mutableMapOf<Path, CompilerOffsetMapper>()
        fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerSignatureCallInvalid")
        val encoded = payload["ambiguousJavaCalls"] ?: return emptyList()
        val rows = (encoded as? JsonArray)?.takeIf { it.size in 1..512 } ?: invalid()
        return rows.map { row ->
            val value = row as? JsonObject ?: invalid()
            if (value.keys != setOf("path", "argumentStart", "argumentEnd", "probes")) invalid()
            val path = value.string("path")?.let { runCatching { Path.of(it) }.getOrNull() } ?: invalid()
            if (!path.isAbsolute || Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) invalid()
            val canonical = runCatching { path.toRealPath() }.getOrNull()?.takeIf { it.startsWith(overlayRoot) } ?: invalid()
            val relative = overlayRoot.relativize(canonical)
            val text = sourcePaths[relative]?.content ?: invalid()
            val mapper = offsetMappers.getOrPut(relative) { CompilerOffsetMapper(text) }
            val start = value.int("argumentStart")?.let(mapper::sourceOffset) ?: invalid()
            val end = value.int("argumentEnd")?.let(mapper::sourceOffset) ?: invalid()
            if (start > end || text.substring(start, end) != "kotlin.TODO()") invalid()

            val candidates = (value["probes"] as? JsonArray)?.takeIf { it.size in 2..4 } ?: invalid()
            val probes = candidates.map { candidate ->
                val item = candidate as? JsonObject ?: invalid()
                if (item.keys != setOf("ordinal", "type", "identity")) invalid()
                val ordinal = item.int("ordinal")?.takeIf { it in 0 until 32 } ?: invalid()
                val type = item.string("type")?.takeIf {
                    it in setOf("Boolean", "Byte", "Char", "Short", "Int", "Long", "Float", "Double", "String", "CharSequence")
                } ?: invalid()
                val identity = item.string("identity")?.takeIf {
                    it.length <= 1024 && it.none(Char::isISOControl) && it.indexOf('#') > 0 &&
                        it.substringAfter('#').indexOf('(') > 0 && it.substringAfter('(').contains(')')
                } ?: invalid()
                KotlinCompilerJavaContinuationProbe(ordinal, type, identity)
            }
            if (probes.map { it.identity }.distinct().size != probes.size ||
                probes.map { it.ordinal }.distinct().size != 1 ||
                probes.map { it.identity.substringAfter('#').substringBefore('(') }.distinct().size != 1
            ) invalid()
            KotlinCompilerAmbiguousJavaCall(SourceLocation(relative, SourceRange(position(text, start), position(text, end))), probes)
        }.distinct()
    }

    private fun parseInferredTypeHints(
        payload: JsonObject,
        sourcePaths: Map<Path, org.refactorkit.core.SourceFile>,
        offsetMappers: MutableMap<Path, CompilerOffsetMapper>,
    ): List<KotlinInferredTypeHint> {
        val raw = payload["inferredTypeHints"] ?: return emptyList()
        fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerInferredTypeHintInvalid")
        val lines = execution.parameterHintLines ?: invalid()
        if (!execution.parameterHintsOnly) invalid()
        val path = execution.signaturePath ?: invalid()
        val text = sourcePaths[path]?.content ?: invalid()
        val mapper = offsetMappers.getOrPut(path) { CompilerOffsetMapper(text) }
        val rows = (raw as? JsonArray)?.takeIf { it.size <= 200 } ?: invalid()
        val reader = KotlinInferredTypeHintsReader(text, lines)
        var previous = -1
        return rows.map { row ->
            val item = row as? JsonObject ?: invalid()
            if (item.keys != setOf("start", "end", "name", "type")) invalid()
            val start = item.int("start")?.let(mapper::sourceOffset) ?: invalid()
            val end = item.int("end")?.let(mapper::sourceOffset)?.takeIf { it > start && it > previous } ?: invalid()
            val name = item.string("name") ?: invalid()
            val type = item.string("type") ?: invalid()
            val hint = reader.read(start, end, name, type) ?: invalid()
            previous = end
            hint
        }
    }

    private fun parseSignatureCalls(
        payload: JsonObject,
        sourcePaths: Map<Path, org.refactorkit.core.SourceFile>,
        overlayRoot: Path,
        callables: Map<String, Symbol>,
        externalCallables: List<KotlinCompilerExternalCallableUsage>,
        offsetMappers: MutableMap<Path, CompilerOffsetMapper>,
    ): List<KotlinCompilerSignatureCall> {
        fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerSignatureCallInvalid")
        fun offsets(item: kotlinx.serialization.json.JsonElement, size: Int): List<Int> =
            (item as? JsonArray)?.takeIf { it.size == size }?.map {
                (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.intOrNull ?: invalid()
            } ?: invalid()
        val rows = (payload["signatureCalls"] as? JsonArray)?.takeIf { it.size <= 512 } ?: invalid()
        return rows.map { item ->
            val value = item as? JsonObject ?: invalid()
            val identity = value.string("identity") ?: invalid()
            val path = value.string("path")?.let { runCatching { Path.of(it) }.getOrNull() } ?: invalid()
            if (!path.isAbsolute || Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) invalid()
            val canonical = runCatching { path.toRealPath() }.getOrNull()?.takeIf { it.startsWith(overlayRoot) } ?: invalid()
            val relative = overlayRoot.relativize(canonical)
            if (execution.signaturePath?.let { it != relative } == true) invalid()
            val text = sourcePaths[relative]?.content ?: invalid()
            val mapper = offsetMappers.getOrPut(relative) { CompilerOffsetMapper(text) }
            val start = value.int("start")?.let(mapper::sourceOffset) ?: invalid()
            val end = value.int("end")?.let(mapper::sourceOffset) ?: invalid()
            if (start > end) invalid()
            fun optionalOffset(field: String): Int? {
                val offset = value.int(field) ?: invalid()
                return if (offset == -1) null else mapper.sourceOffset(offset) ?: invalid()
            }
            val parenthesizedEnd = optionalOffset("parenthesizedEnd")
            val lambdaStart = optionalOffset("lambdaStart")
            if (parenthesizedEnd != null &&
                (parenthesizedEnd !in start..end || text.getOrNull(start - 1) != '(' || text.getOrNull(parenthesizedEnd) != ')')
            ) invalid()
            if (lambdaStart == null && parenthesizedEnd != end || lambdaStart != null &&
                (lambdaStart !in start until end || text.getOrNull(lambdaStart) != '{' || text.getOrNull(end - 1) != '}')
            ) invalid()
            fun range(begin: Int, finish: Int) = SourceRange(position(text, begin), position(text, finish))
            val label = value.string("label")?.takeIf {
                (it.startsWith("fun ") || it.startsWith("constructor ")) && it.length <= 1024 && it.none(Char::isISOControl)
            } ?: invalid()
            val constructor = label.startsWith("constructor ")
            val javaCallee = value["javaCallee"]
            val kotlinBinaryCallee = value["kotlinBinaryCallee"]
            val kotlinSourceCallee = value["kotlinSourceCallee"]
            if (listOfNotNull(javaCallee, kotlinBinaryCallee, kotlinSourceCallee).size > 1) invalid()
            fun calleeLocation(item: kotlinx.serialization.json.JsonElement): SourceLocation {
                val (first, last) = offsets(item, 2)
                val begin = mapper.sourceOffset(first) ?: invalid()
                val finish = mapper.sourceOffset(last) ?: invalid()
                if (begin >= finish || finish > start) invalid()
                return SourceLocation(relative, range(begin, finish))
            }
            val binaryLocation = (javaCallee ?: kotlinBinaryCallee)?.let(::calleeLocation)
            val calleeId = if (binaryLocation == null) {
                val target = callables[identity] ?: invalid()
                if (constructor != (target.kind == Symbol.Kind.CONSTRUCTOR)) invalid()
                target.id
            } else {
                if (externalCallables.count { usage ->
                    usage.location == binaryLocation && usage.propertyAccess == null &&
                        constructor == (usage.callableName == "<init>") &&
                        identity == "${usage.jvmOwner}#${usage.callableName}${usage.jvmDescriptor}"
                } != 1) invalid()
                null
            }
            val kotlinCallee = if (kotlinBinaryCallee != null) binaryLocation else kotlinSourceCallee?.let(::calleeLocation)
            var previousLabelEnd = 0
            val parameters = (value["parameters"] as? JsonArray)?.takeIf { it.size <= 32 }?.map { row ->
                val (begin, finish) = offsets(row, 2)
                if (begin < previousLabelEnd || begin >= finish || finish > label.length ||
                    label[begin].isLowSurrogate() || label[finish - 1].isHighSurrogate()) invalid()
                previousLabelEnd = finish
                SemanticSignatureParameter(begin, finish)
            } ?: invalid()
            val variadic = value.int("variadicParameter") ?: invalid()
            if (variadic != -1 && parameters.getOrNull(variadic)?.let {
                    label.startsWith("vararg ", it.labelStart)
                } != true) invalid()
            var previousArgumentEnd = start
            val ordinals = hashSetOf<Int>()
            val argumentRows = (value["arguments"] as? JsonArray)?.takeIf { it.size <= 64 } ?: invalid()
            if (lambdaStart != null && argumentRows.isEmpty()) invalid()
            val hintOffsets = mutableMapOf<Int, Int>()
            value["parameterHints"]?.let { hints ->
                if (calleeId == null && !execution.parameterHintsOnly) invalid()
                val items = (hints as? JsonArray)?.takeIf { it.size <= argumentRows.size } ?: invalid()
                for (item in items) {
                    val (argument, offset) = offsets(item, 2)
                    if (argument !in argumentRows.indices ||
                        hintOffsets.put(argument, mapper.sourceOffset(offset) ?: invalid()) != null) invalid()
                }
            }
            val arguments = argumentRows.mapIndexed { index, row ->
                val (first, last, ordinal) = offsets(row, 3)
                val begin = mapper.sourceOffset(first) ?: invalid()
                val finish = mapper.sourceOffset(last) ?: invalid()
                if (begin < previousArgumentEnd || begin >= finish || finish > end ||
                    ordinal !in parameters.indices || (ordinal != variadic && !ordinals.add(ordinal))) invalid()
                if (lambdaStart != null && index == argumentRows.lastIndex) {
                    if (finish != end || lambdaStart < begin || ordinal == variadic ||
                        (parenthesizedEnd == null && (begin != start || argumentRows.size != 1)) ||
                        (parenthesizedEnd != null && begin <= parenthesizedEnd)) invalid()
                } else if (parenthesizedEnd == null || finish > parenthesizedEnd) invalid()
                previousArgumentEnd = finish
                val hint = hintOffsets[index]?.let { offset ->
                    if (offset !in begin until finish || ordinal == variadic ||
                        parenthesizedEnd == null || finish > parenthesizedEnd) invalid()
                    position(text, offset)
                }
                KotlinCompilerSignatureArgument(range(begin, finish), ordinal, hint)
            }
            val trailingPositionalSlot = value["trailingPositionalSlot"]?.let { item ->
                val (offset, ordinal) = offsets(item, 2)
                val slot = mapper.sourceOffset(offset) ?: invalid()
                val close = parenthesizedEnd ?: invalid()
                val parameter = parameters.getOrNull(ordinal) ?: invalid()
                val preceding = arguments.lastOrNull { it.range.end <= position(text, close) } ?: invalid()
                if (slot !in start..close || text.getOrNull(slot - 1) != ',' || preceding.range.end >= position(text, slot)) invalid()
                if (ordinal == variadic) {
                    if (preceding.ordinal !in (variadic - 1)..variadic) invalid()
                } else if (lambdaStart != null || preceding.ordinal == variadic || ordinal != preceding.ordinal + 1 ||
                    !label.substring(parameter.labelStart, parameter.labelEnd).endsWith(" = …")) invalid()
                KotlinCompilerSignatureSlot(range(slot, close), ordinal)
            }
            val javaContinuationOrdinals = value["javaContinuationOrdinals"]?.let {
                val rows = (it as? JsonArray)?.takeIf { items -> items.isNotEmpty() && items.size <= parameters.size }
                    ?: invalid()
                if (javaCallee == null || lambdaStart != null ||
                    arguments.lastOrNull()?.ordinal != parameters.lastIndex ||
                    (variadic == -1 && arguments.size != parameters.size) ||
                    (variadic != -1 && (variadic != parameters.lastIndex || arguments.size < parameters.size))
                ) invalid()
                rows.map { row ->
                    val ordinal = (row as? JsonPrimitive)?.takeUnless { item -> item.isString }?.intOrNull ?: invalid()
                    if (ordinal !in parameters.indices || arguments.none { argument -> argument.ordinal == ordinal }) invalid()
                    ordinal
                }.toSet().also { ordinals -> if (ordinals.size != rows.size) invalid() }
            }.orEmpty()
            val javaContinuationProbes = value["javaContinuationProbes"]?.let {
                val rows = (it as? JsonArray)?.takeIf { items -> items.isNotEmpty() && items.size <= 64 } ?: invalid()
                if (javaCallee == null || lambdaStart != null) invalid()
                val memberName = identity.substringAfter('#').substringBefore('(')
                rows.map { row ->
                    val item = row as? JsonObject ?: invalid()
                    val ordinal = item.int("ordinal")?.takeIf { it in parameters.indices &&
                        arguments.any { argument -> argument.ordinal == it } && it !in javaContinuationOrdinals } ?: invalid()
                    val type = item.string("type")?.takeIf {
                        it in setOf("Boolean", "Byte", "Char", "Short", "Int", "Long", "Float", "Double", "String", "CharSequence")
                    } ?: invalid()
                    val candidate = item.string("identity")?.takeIf {
                        it.length <= 1024 && it.none(Char::isISOControl) && it.indexOf('#') > 0 &&
                            it.substringAfter('#').substringBefore('(') == memberName && it.contains('(') && it.contains(')')
                    } ?: invalid()
                    KotlinCompilerJavaContinuationProbe(ordinal, type, candidate)
                }.also { probes -> if (probes.distinct().size != rows.size) invalid() }
            }.orEmpty()
            val kotlinBinaryContinuation = value["kotlinBinaryContinuation"]?.let {
                val ordinal = (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull ?: invalid()
                if (kotlinBinaryCallee == null || ordinal !in parameters.indices ||
                    arguments.count { argument -> argument.ordinal == ordinal } != 1
                ) invalid()
                ordinal
            }
            val javaBinaryParameterNames = value["javaBinaryParameterNames"]?.let { row ->
                if (!execution.parameterHintsOnly || javaCallee == null) invalid()
                val items = (row as? JsonArray)?.takeIf { it.isNotEmpty() && it.size == parameters.size } ?: invalid()
                items.map { item ->
                    (item as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                        ?.takeIf { it.matches(JAVA_BINARY_PARAMETER_NAME) } ?: invalid()
                }
            }
            val callEnd = if (lambdaStart != null) end - 1 else end
            KotlinCompilerSignatureCall(calleeId, SourceLocation(relative, range(start, callEnd)),
                SemanticSignature(label, parameters = parameters), arguments, javaContinuationOrdinals,
                variadic.takeIf { it >= 0 }, trailingPositionalSlot, identity.takeIf { javaCallee != null }, javaContinuationProbes,
                kotlinBinaryContinuation, kotlinCallee, binaryLocation.takeIf { javaCallee != null }, javaBinaryParameterNames)
        }.distinct()
    }

    private data class ParsedUsageEvidence(
        val internal: List<KotlinCompilerResolvedUsage>,
        val externalTypes: List<KotlinCompilerExternalTypeUsage>,
        val externalCallables: List<KotlinCompilerExternalCallableUsage>,
        val externalFields: List<KotlinCompilerExternalFieldUsage>,
        val initializerExpressions: List<KotlinCompilerInitializerExpression>,
        val pureIntExpressions: List<KotlinCompilerInitializerExpression>,
        val parameterReorderCalls: Map<SourceLocation, KotlinCompilerReorderCall>,
        val directExternalCalls: Map<SourceLocation, KotlinCompilerDirectCall>,
        val typeInheritance: List<KotlinCompilerTypeInheritance>,
        val callSites: List<KotlinCompilerCallSite>,
        val callableReferences: List<KotlinCompilerCallableReference>?,
    )

    private fun parseUsages(
        payload: JsonObject,
        sourcePaths: Map<Path, org.refactorkit.core.SourceFile>,
        overlayRoot: Path,
        identityIds: Map<String, SymbolId>,
        offsetMappers: MutableMap<Path, CompilerOffsetMapper>,
    ): ParsedUsageEvidence {
        if (execution.captureDeclarationsOnly) {
            if (payload.boolean("usagesComplete") != false || "usages" in payload) {
                throw SymbolPayloadException("kotlin.compilerUsageEnvelopeInvalid")
            }
            return ParsedUsageEvidence(
                internal = emptyList(),
                externalTypes = emptyList(),
                externalCallables = emptyList(),
                externalFields = emptyList(),
                initializerExpressions = emptyList(),
                pureIntExpressions = emptyList(),
                parameterReorderCalls = emptyMap(),
                directExternalCalls = emptyMap(),
                typeInheritance = emptyList(),
                callSites = emptyList(),
                callableReferences = null,
            )
        }
        if (payload.boolean("usagesComplete") != true) {
            throw SymbolPayloadException("kotlin.compilerUsageEnvelopeInvalid")
        }
        val encoded = payload["usages"] as? JsonArray
            ?: throw SymbolPayloadException("kotlin.compilerUsageEnvelopeInvalid")
        if (encoded.size > MAX_USAGES) throw SymbolPayloadException("kotlin.compilerUsageEnvelopeInvalid")
        val unique = linkedSetOf<String>()
        val internal = mutableListOf<KotlinCompilerResolvedUsage>()
        val externalTypes = mutableListOf<KotlinCompilerExternalTypeUsage>()
        val externalCallables = mutableListOf<KotlinCompilerExternalCallableUsage>()
        val externalFields = mutableListOf<KotlinCompilerExternalFieldUsage>()
        val initializerExpressions = mutableListOf<KotlinCompilerInitializerExpression>()
        val pureIntExpressions = mutableListOf<KotlinCompilerInitializerExpression>()
        val parameterReorderCalls = mutableMapOf<SourceLocation, KotlinCompilerReorderCall>()
        val directExternalCalls = mutableMapOf<SourceLocation, KotlinCompilerDirectCall>()
        val typeInheritance = mutableListOf<KotlinCompilerTypeInheritance>()
        val calls = mutableListOf<KotlinCompilerCallSite>()
        val callableEntries = (payload["callableReferences"] as? JsonArray)?.takeIf { it.size <= 512 }
        val references = callableEntries?.let { mutableListOf<KotlinCompilerCallableReference>() }
        val entries = encoded.asSequence().map { it to false } +
            callableEntries.orEmpty().asSequence().map { it to true }
        entries.forEach { (item, callableReference) ->
            val value = item as? JsonObject
                ?: throw SymbolPayloadException("kotlin.compilerUsageFieldsInvalid")
            val objectMemberAlias = "objectMemberAlias" in value
            val expectedFields = if (objectMemberAlias) USAGE_FIELDS + "objectMemberAlias" else USAGE_FIELDS
            val optionalFields = setOf("integerInlineCall", "parameterReorderCall", "constructorPropertyOperand",
                "constructorPropertyUpdate", "kotlinImportName", "kotlinImportHasReceiver", "directExternalCall")
            if (value.keys - optionalFields != expectedFields || objectMemberAlias &&
                (execution.cursorProbe?.objectAliasNavigation != true || callableReference ||
                    value["objectMemberAlias"] != JsonPrimitive(true))
            ) throw SymbolPayloadException("kotlin.compilerUsageFieldsInvalid")
            val targetIdentity = value.string("targetIdentity")?.takeIf {
                it.length in 1..(MAX_SYMBOL_IDENTITY_CHARS + EXTERNAL_JVM_CALLABLE_PREFIX.length +
                    MAX_SYMBOL_NAME_CHARS + MAX_JVM_DESCRIPTOR_CHARS)
            } ?: throw SymbolPayloadException("kotlin.compilerUsageTargetEncodingInvalid")
            val targetId = identityIds[targetIdentity]
            val propertyAccess = value.string("propertyAccess").let { encodedAccess ->
                if (encodedAccess == "NONE") null
                else KotlinCompilerPropertyAccess.entries.singleOrNull { it.name == encodedAccess }
                    ?: throw SymbolPayloadException("kotlin.compilerPropertyAccessInvalid")
            }
            val externalTypeIdentity = targetIdentity.removePrefix(EXTERNAL_JVM_TYPE_PREFIX).takeIf {
                targetId == null && targetIdentity.startsWith(EXTERNAL_JVM_TYPE_PREFIX) &&
                    it.length in 1..MAX_SYMBOL_IDENTITY_CHARS && SYMBOL_IDENTITY.matches(it)
            }
            val externalCallableIdentity = targetIdentity.removePrefix(EXTERNAL_JVM_CALLABLE_PREFIX).takeIf {
                targetId == null && targetIdentity.startsWith(EXTERNAL_JVM_CALLABLE_PREFIX)
            }?.let { identity ->
                val owner = identity.substringBeforeLast('#', "")
                val callable = identity.substringAfterLast('#', "")
                val descriptorStart = callable.indexOf('(')
                val name = callable.take(descriptorStart.coerceAtLeast(0))
                val descriptor = if (descriptorStart < 0) "" else callable.substring(descriptorStart)
                Triple(owner, name, descriptor).takeIf {
                    SYMBOL_IDENTITY.matches(owner) && (JVM_MEMBER_NAME.matches(name) || name == "<init>") &&
                        JVM_METHOD_DESCRIPTOR.matches(descriptor)
                }
            }
            val kotlinImportName = value.string("kotlinImportName")
            val kotlinImportHasReceiver = value["kotlinImportHasReceiver"]
            if ("kotlinImportName" in value || kotlinImportHasReceiver != null) {
                if ((callableReference && !execution.captureBinaryCallableReferences) || externalCallableIdentity == null ||
                    externalCallableIdentity.second == "<init>" || kotlinImportName == null ||
                    kotlinImportName.length > MAX_SYMBOL_IDENTITY_CHARS || !BINARY_KOTLIN_IMPORT_NAME.matches(kotlinImportName) ||
                    kotlinImportName.substringBeforeLast('.') != externalCallableIdentity.first.substringBeforeLast('.') ||
                    kotlinImportHasReceiver !in setOf(JsonPrimitive(true), JsonPrimitive(false))
                ) throw SymbolPayloadException("kotlin.compilerUsageFieldsInvalid")
            }
            if (propertyAccess in setOf(KotlinCompilerPropertyAccess.IMPORT, KotlinCompilerPropertyAccess.CALLABLE_REFERENCE) &&
                (!execution.propertyNavigation || targetId == null)
            ) {
                throw SymbolPayloadException("kotlin.compilerPropertyAccessInvalid")
            }
            if (propertyAccess != null && (callableReference ||
                    (targetId == null && externalCallableIdentity == null) ||
                    (targetId != null && "#property:" !in targetIdentity))
            ) throw SymbolPayloadException("kotlin.compilerPropertyAccessInvalid")
            val externalFieldIdentity = targetIdentity.removePrefix(EXTERNAL_JVM_FIELD_PREFIX).takeIf {
                execution.captureExternalJavaFields && targetId == null && targetIdentity.startsWith(EXTERNAL_JVM_FIELD_PREFIX)
            }?.let { identity ->
                val owner = identity.substringBefore('#', "")
                val member = identity.substringAfter('#', "")
                val name = member.substringBefore(':', "")
                val descriptor = member.substringAfter(':', "")
                Triple(owner, name, descriptor).takeIf {
                    SYMBOL_IDENTITY.matches(owner) && JVM_NAME.matches(name) && JVM_FIELD_DESCRIPTOR.matches(descriptor)
                }
            }
            val eagerReference = targetIdentity.startsWith(INITIALIZER_REFERENCE_PREFIX)
            val pureIntExpression = targetIdentity.startsWith(PURE_INT_EXPRESSION_PREFIX)
            val initializerPrefix = when {
                pureIntExpression -> PURE_INT_EXPRESSION_PREFIX
                eagerReference -> INITIALIZER_REFERENCE_PREFIX
                else -> INITIALIZER_EXPRESSION_PREFIX
            }
            val initializerDeclaration = if (execution.captureInitializerExpressions &&
                targetIdentity.startsWith(initializerPrefix)
            ) targetIdentity.removePrefix(initializerPrefix).toIntOrNull()?.takeIf { it >= if (eagerReference) 0 else -1 } else null
            val inheritanceParent = targetIdentity
                .takeIf { execution.savedNavigation != null && it.startsWith(TYPE_INHERITANCE_PREFIX) }
                ?.removePrefix(TYPE_INHERITANCE_PREFIX)?.let(identityIds::get)
            val call = targetIdentity.takeIf {
                execution.savedNavigation == KotlinCompilerSavedNavigation.CALL_HIERARCHY && it.startsWith(DIRECT_CALL_PREFIX)
            }?.removePrefix(DIRECT_CALL_PREFIX)?.let { identity ->
                val callerStart = identity.substringBefore(':').toIntOrNull()
                val callee = identityIds[identity.substringAfter(':', "")]
                if (callerStart != null && callee != null) callerStart to callee else null
            }
            if (targetId == null && externalTypeIdentity == null && externalCallableIdentity == null &&
                externalFieldIdentity == null && initializerDeclaration == null && inheritanceParent == null && call == null &&
                !(callableReference && targetIdentity == "unproven")
            ) {
                throw SymbolPayloadException("kotlin.compilerUsageTargetInvalid")
            }
            val selectionText = value.string("selectionText")?.takeIf {
                it.length in 1..MAX_SYMBOL_NAME_CHARS && it.none { character ->
                    character == '\u0000' || character == '\r' || character == '\n'
                }
            } ?: throw SymbolPayloadException("kotlin.compilerUsageSelectionInvalid")
            val rawPath = value.string("path")
                ?: throw SymbolPayloadException("kotlin.compilerUsagePathInvalid")
            val reported = runCatching { Path.of(rawPath).toAbsolutePath().normalize() }.getOrElse {
                throw SymbolPayloadException("kotlin.compilerUsagePathInvalid")
            }
            if (Files.isSymbolicLink(reported) || !Files.isRegularFile(reported, LinkOption.NOFOLLOW_LINKS)) {
                throw SymbolPayloadException("kotlin.compilerUsagePathInvalid")
            }
            val canonical = runCatching { reported.toRealPath() }.getOrElse {
                throw SymbolPayloadException("kotlin.compilerUsagePathInvalid")
            }
            if (!canonical.startsWith(overlayRoot) || canonical == overlayRoot) {
                throw SymbolPayloadException("kotlin.compilerUsagePathInvalid")
            }
            val relative = overlayRoot.relativize(canonical).normalize()
            val source = sourcePaths[relative]
                ?: throw SymbolPayloadException("kotlin.compilerUsagePathInvalid")
            val compilerStart = value.int("startOffset")
                ?: throw SymbolPayloadException("kotlin.compilerUsageOffsetInvalid")
            val compilerEnd = value.int("endOffset")
                ?: throw SymbolPayloadException("kotlin.compilerUsageOffsetInvalid")
            val offsetMapper = offsetMappers.getOrPut(relative) { CompilerOffsetMapper(source.content) }
            val start = offsetMapper.sourceOffset(compilerStart)
                ?: throw SymbolPayloadException("kotlin.compilerUsageOffsetInvalid")
            val end = offsetMapper.sourceOffset(compilerEnd)
                ?: throw SymbolPayloadException("kotlin.compilerUsageOffsetInvalid")
            if (start < 0 || end <= start || end > source.content.length ||
                source.content.substring(start, end) != selectionText) {
                throw SymbolPayloadException("kotlin.compilerUsageRangeInvalid")
            }
            val targetKey = targetId?.value ?: externalTypeIdentity ?: externalCallableIdentity?.let {
                "${it.first}#${it.second}${it.third}"
            } ?: targetIdentity
            if (!unique.add("$callableReference\u0000$relative\u0000$start\u0000$end\u0000$targetKey")) {
                throw SymbolPayloadException("kotlin.compilerUsageDuplicate")
            }
            val location = SourceLocation(relative, SourceRange(position(source.content, start), position(source.content, end)))
            val propertyOperand = value["constructorPropertyOperand"]?.let { payload ->
                fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerPropertyOperandInvalid")
                val range = (payload as? JsonArray)?.takeIf { it.size == 2 } ?: invalid()
                if (!execution.captureInitializerExpressions || targetId == null || "#property:" !in targetIdentity ||
                    callableReference || objectMemberAlias ||
                    propertyAccess !in setOf(null, KotlinCompilerPropertyAccess.READ, KotlinCompilerPropertyAccess.WRITE)
                ) invalid()
                fun offset(index: Int): Int {
                    val encoded = (range[index] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull ?: invalid()
                    return offsetMapper.sourceOffset(encoded) ?: invalid()
                }
                val from = offset(0)
                val to = offset(1)
                if (from !in 0 until to || to > source.content.length) invalid()
                if (propertyAccess == KotlinCompilerPropertyAccess.WRITE) {
                    if (from < end) invalid()
                } else if (from > start || to < end) invalid()
                SourceRange(position(source.content, from), position(source.content, to))
            }
            val propertyUpdate = value["constructorPropertyUpdate"]?.let { payload ->
                fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerCompoundAssignmentInvalid")
                val range = (payload as? JsonArray)?.takeIf { it.size == 6 } ?: invalid()
                if (!execution.captureInitializerExpressions || targetId == null || "#property:" !in targetIdentity ||
                    callableReference || objectMemberAlias || propertyAccess != KotlinCompilerPropertyAccess.READ_WRITE ||
                    propertyOperand != null) invalid()
                fun offset(index: Int): Int {
                    val encoded = (range[index] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull ?: invalid()
                    return if (index in setOf(3, 5) && encoded == -1) -1 else offsetMapper.sourceOffset(encoded) ?: invalid()
                }
                val (lhsStart, operatorStart, operatorEnd, rhsStart, expressionEnd) = (0..4).map(::offset)
                val receiverEnd = offset(5)
                if (lhsStart !in 0..start || operatorStart !in 0 until operatorEnd ||
                    operatorEnd > source.content.length || expressionEnd !in end..source.content.length ||
                    (receiverEnd != -1 && receiverEnd !in lhsStart + 1..start) ||
                    (receiverEnd == -1 && lhsStart != start)) invalid()
                val operator = source.content.substring(operatorStart, operatorEnd)
                if (rhsStart == -1) {
                    if (operator !in setOf("++", "--") ||
                        !((operatorEnd <= lhsStart && expressionEnd == end) ||
                            (operatorStart >= end && expressionEnd == operatorEnd))) invalid()
                } else if (operator !in setOf("+=", "-=", "*=", "/=", "%=") || operatorStart < end ||
                    rhsStart !in operatorEnd until expressionEnd) invalid()
                fun sourceRange(from: Int, to: Int) = SourceRange(position(source.content, from), position(source.content, to))
                KotlinCompilerPropertyUpdate(
                    sourceRange(minOf(lhsStart, operatorStart), expressionEnd), sourceRange(operatorStart, operatorEnd),
                    if (rhsStart == -1) null else sourceRange(rhsStart, expressionEnd),
                    if (receiverEnd == -1) null else sourceRange(lhsStart, receiverEnd),
                )
            }
            val integerInlineCall = value["integerInlineCall"]?.let { payload ->
                fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerIntegerInlineCallInvalid")
                val data = payload as? JsonArray ?: invalid()
                if (targetId == null || callableReference || objectMemberAlias || propertyAccess != null || data.size !in 2..17) invalid()
                fun integer(item: JsonElement?): Int =
                    (item as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid()
                val callEnd = offsetMapper.sourceOffset(integer(data.first())) ?: invalid()
                if (callEnd !in end + 1..source.content.length || callEnd - start > 4096 ||
                    source.content[callEnd - 1] != ')') invalid()
                var previousEnd = end
                val ordinals = mutableSetOf<Int>()
                val arguments = data.drop(1).map { item ->
                    val row = item as? JsonArray ?: invalid()
                    if (row.size != 3) invalid()
                    val argumentStart = offsetMapper.sourceOffset(integer(row[0])) ?: invalid()
                    val argumentEnd = offsetMapper.sourceOffset(integer(row[1])) ?: invalid()
                    val ordinal = integer(row[2])
                    if (argumentStart < previousEnd || argumentEnd !in argumentStart + 1 until callEnd ||
                        ordinal !in 0 until data.size - 1 || !ordinals.add(ordinal)) invalid()
                    previousEnd = argumentEnd
                    KotlinCompilerSignatureArgument(
                        SourceRange(position(source.content, argumentStart), position(source.content, argumentEnd)), ordinal,
                    )
                }
                KotlinCompilerIntegerInlineCall(SourceRange(location.range.start, position(source.content, callEnd)), arguments)
            }
            value["parameterReorderCall"]?.let { payload ->
                fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerReorderCallInvalid")
                val data = payload as? JsonArray ?: invalid()
                if (!execution.captureInitializerExpressions || targetId == null || callableReference ||
                    objectMemberAlias || propertyAccess != null || data.size !in 1..17) invalid()
                fun integer(item: JsonElement?): Int =
                    (item as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid()
                val bounds = data.first() as? JsonArray
                if (bounds != null && bounds.size !in 2..3) invalid()
                val safeCall = bounds?.size == 3
                if (safeCall && integer(bounds?.get(2)) != 1) invalid()
                val callEnd = offsetMapper.sourceOffset(integer(bounds?.first() ?: data.first())) ?: invalid()
                val callStart = bounds?.let {
                    val offset = offsetMapper.sourceOffset(integer(it[1])) ?: invalid()
                    if (offset !in 0..start || callEnd - offset > 4096) invalid()
                    position(source.content, offset)
                }
                if (callEnd !in end + 1..source.content.length || callEnd - start > 4096 ||
                    source.content[callEnd - 1] != ')') invalid()
                var previousEnd = end
                val ordinals = mutableSetOf<Int>()
                val arguments = data.drop(1).map { item ->
                    val row = item as? JsonArray ?: invalid()
                    if (row.size != 5) invalid()
                    val expressionStart = offsetMapper.sourceOffset(integer(row[0])) ?: invalid()
                    val expressionEnd = offsetMapper.sourceOffset(integer(row[1])) ?: invalid()
                    val ordinal = integer(row[2])
                    val labelOffset = integer(row[3])
                    val discardable = integer(row[4])
                    if (discardable !in 0..1) invalid()
                    val label = if (labelOffset == -1) null else offsetMapper.sourceOffset(labelOffset) ?: invalid()
                    if (expressionStart < previousEnd || expressionEnd !in expressionStart + 1 until callEnd ||
                        ordinal !in 0..<16 || !ordinals.add(ordinal) ||
                        (label != null && label !in previousEnd until expressionStart)) invalid()
                    previousEnd = expressionEnd
                    KotlinCompilerReorderArgument(
                        SourceRange(position(source.content, expressionStart), position(source.content, expressionEnd)),
                        ordinal,
                        label?.let { position(source.content, it) },
                        discardable == 1,
                    )
                }
                val proof = KotlinCompilerReorderCall(targetId, arguments, position(source.content, callEnd), callStart, safeCall)
                if (parameterReorderCalls.put(location, proof) != null) invalid()
            }
            if ("directExternalCall" in value) {
                fun invalid(): Nothing = throw SymbolPayloadException("kotlin.compilerExternalCallRangeInvalid")
                fun integer(item: JsonElement) = (item as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid()
                fun offset(component: JsonElement) = offsetMapper.sourceOffset(integer(component)) ?: invalid()
                val encoded = value["directExternalCall"] as? JsonArray ?: invalid()
                if (encoded.size != 3) invalid()
                val callStart = offset(encoded[0])
                val callEnd = offset(encoded[1])
                val safeCall = integer(encoded[2])
                val qualified = callStart < start
                if (!execution.captureInitializerExpressions || externalCallableIdentity == null || callableReference ||
                    externalCallableIdentity.second == "<init>" || propertyAccess != null || safeCall !in 0..1 ||
                    callStart !in 0..start || !qualified && safeCall != 0 ||
                    kotlinImportHasReceiver != null && (kotlinImportHasReceiver == JsonPrimitive(true)) != qualified ||
                    callEnd !in end + 1..source.content.length || callEnd - callStart > 4096 ||
                    source.content[callEnd - 1] != ')') invalid()
                val range = SourceRange(position(source.content, callStart), position(source.content, callEnd))
                if (directExternalCalls.put(location, KotlinCompilerDirectCall(range, safeCall == 1)) != null) invalid()
            }
            when {
                callableReference -> {
                    val binaryFunction = externalCallableIdentity?.takeIf {
                        execution.captureBinaryCallableReferences &&
                            (kotlinImportName?.substringAfterLast('.') == it.second ||
                                (execution.ephemeralFriendPath != null && kotlinImportName == null))
                    }?.let { (owner, name, descriptor) ->
                        KotlinCompilerExternalCallableUsage(owner, name, location, descriptor,
                            kotlinImportName = kotlinImportName, kotlinImportHasReceiver = kotlinImportHasReceiver == JsonPrimitive(true))
                    }
                    if (targetId == null && targetIdentity != "unproven" && binaryFunction == null) {
                        throw SymbolPayloadException("kotlin.compilerUsageTargetInvalid")
                    }
                    checkNotNull(references).add(KotlinCompilerCallableReference(targetId, location, binaryFunction))
                }
                targetId != null -> internal += KotlinCompilerResolvedUsage(targetId, location, propertyAccess, objectMemberAlias, integerInlineCall, propertyOperand, propertyUpdate)
                externalTypeIdentity != null -> externalTypes += KotlinCompilerExternalTypeUsage(externalTypeIdentity, location)
                externalFieldIdentity != null -> {
                    val (owner, name, descriptor) = externalFieldIdentity
                    if (selectionText != name && !execution.captureImportBindings) {
                        throw SymbolPayloadException("kotlin.compilerUsageSelectionInvalid")
                    }
                    externalFields += KotlinCompilerExternalFieldUsage(owner, name, descriptor, location)
                }
                call != null -> {
                    val caller = offsetMapper.sourceOffset(call.first)?.takeIf { it in 0 until start }
                        ?: throw SymbolPayloadException("kotlin.compilerUsageRangeInvalid")
                    calls += KotlinCompilerCallSite(call.second, position(source.content, caller), location)
                }
                inheritanceParent != null -> typeInheritance += KotlinCompilerTypeInheritance(inheritanceParent, location)
                initializerDeclaration != null -> {
                    val insertion = if (initializerDeclaration == -1) null else {
                        val declaration = offsetMapper.sourceOffset(initializerDeclaration)
                            ?.takeIf { it in 0 until start }
                            ?: throw SymbolPayloadException("kotlin.compilerUsageRangeInvalid")
                        position(source.content, declaration)
                    }
                    val evidence = KotlinCompilerInitializerExpression(location, insertion, eagerReference)
                    if (pureIntExpression) pureIntExpressions += evidence else initializerExpressions += evidence
                }
                else -> externalCallables += KotlinCompilerExternalCallableUsage(
                    externalCallableIdentity!!.first,
                    externalCallableIdentity.second,
                    location,
                    externalCallableIdentity.third,
                    propertyAccess,
                    kotlinImportName,
                    kotlinImportHasReceiver == JsonPrimitive(true),
                )
            }
        }
        return ParsedUsageEvidence(
            internal.sortedWith(compareBy({ it.location.path.toString() }, { it.location.range.start.line },
                { it.location.range.start.character }, { it.targetId.value })),
            externalTypes.sortedWith(compareBy({ it.location.path.toString() }, { it.location.range.start.line },
                { it.location.range.start.character }, { it.jvmBinaryName })),
            externalCallables.sortedWith(compareBy({ it.location.path.toString() }, { it.location.range.start.line },
                { it.location.range.start.character }, { it.jvmOwner }, { it.callableName }, { it.jvmDescriptor })),
            externalFields.sortedWith(compareBy({ it.location.path.toString() }, { it.location.range.start.line },
                { it.location.range.start.character }, { it.jvmOwner }, { it.fieldName }, { it.jvmDescriptor })),
            initializerExpressions.toList(),
            pureIntExpressions.sortedWith(compareBy({ it.location.path.toString() }, { it.location.range.start }, { it.location.range.end })),
            parameterReorderCalls.toMap(),
            directExternalCalls.toMap(),
            typeInheritance.toList(),
            calls.toList(), references?.toList(),
        )
    }

    private fun Throwable.asSymbolDiagnostic(): Diagnostic = when (this) {
        is SymbolPayloadException -> diagnostic(
            code,
            when (code) {
                "kotlin.symbolCompilationFailed" -> "Kotlin symbols require a snapshot that compiles successfully"
                "kotlin.symbolIdentityCollision" -> "Kotlin declarations produced a duplicate JVM identity"
                "kotlin.symbolLimitExceeded" -> "Kotlin symbol result exceeded the bounded limit"
                "kotlin.symbolNameLimitExceeded" -> "Kotlin symbol name or identity exceeded the bounded limit"
                "kotlin.symbolBinaryEvidenceMissing" -> "Kotlin declaration lacks matching JVM binary evidence"
                "kotlin.symbolJvmNameUnsupported" -> "Kotlin declaration uses an unsupported JVM name shape"
                "kotlin.symbolLocationUnavailable" -> "Kotlin declaration lacks an exact compiler PSI location"
                "kotlin.symbolDeclarationKindUnsupported" ->
                    "Kotlin symbol indexing accepts bounded JVM declarations only"
                "kotlin.symbolCallableEvidenceMissing",
                "kotlin.symbolCallableSignatureMissing" ->
                    "Kotlin function lacks an exact FIR-to-JVM signature"
                "kotlin.symbolCallableOwnerMismatch" ->
                    "Kotlin callable FIR owner disagrees with compiler PSI ownership"
                "kotlin.symbolCallableBinaryMismatch" ->
                    "Kotlin callable FIR signature lacks the exact generated JVM method"
                "kotlin.symbolCallableEvidenceAmbiguous" ->
                    "Kotlin overloaded or bridged function name has ambiguous JVM evidence"
                "kotlin.symbolCallableEvidenceLimitExceeded" ->
                    "Kotlin callable-owner method evidence exceeds the bounded limit"
                "kotlin.symbolDescriptorLimitExceeded" ->
                    "Kotlin callable JVM descriptor exceeds the bounded limit"
                "kotlin.symbolDelegatedPropertyUnsupported" ->
                    "Kotlin delegated properties are detected but remain outside the bounded symbol catalogue"
                "kotlin.usageTargetCollision" -> "Kotlin usage target identity is duplicated"
                "kotlin.usageJvmTargetInvalid" -> "Kotlin usage JVM target is invalid"
                "kotlin.usageFirResolutionFailed" -> "Kotlin FIR usage resolution failed"
                "kotlin.usageTargetLocationUnavailable" -> "Kotlin usage target lacks an exact source location"
                "kotlin.usageTargetMissing" -> "Kotlin usage target is absent from the proven declaration catalogue"
                "kotlin.usageLocationUnavailable" -> "Kotlin usage lacks an exact source range"
                "kotlin.usageNamedArgumentLocationUnavailable" ->
                    "Kotlin named argument lacks an exact compiler-mapped parameter label"
                "kotlin.usageNamedArgumentMappingUnavailable" ->
                    "Kotlin named argument lacks an exact FIR argument-to-parameter mapping"
                "kotlin.usageAliasLocationUnavailable" -> "Kotlin resolved import alias lacks an exact source location"
                "kotlin.usageAliasCollision" -> "Kotlin resolved import alias has conflicting compiler targets"
                "kotlin.usagePathInvalid" -> "Kotlin usage path is invalid"
                "kotlin.usageLimitExceeded" -> "Kotlin usage result exceeded the bounded limit"
                "kotlin.usageCallableDescriptorUnavailable" ->
                    "Kotlin external callable usage lacks an exact JVM descriptor"
                "kotlin.usageExternalFieldUnsupported" ->
                    "Kotlin external Java field usage lacks exact modeled JVM field identity"
                "kotlin.usageExternalEnumEntryUnsupported" ->
                    "Kotlin enum-entry usage lacks exact modeled JVM field identity"
                "kotlin.usagePropertyAliasUnsupported" ->
                    "Kotlin property alias usage lacks exact modeled property identity"
                "kotlin.usageTypeAliasUnsupported" ->
                    "Kotlin typealias usage lacks exact modeled alias and expanded-type identity"
                "kotlin.usageTypeDepthLimitExceeded" ->
                    "Kotlin compiler type-argument depth exceeds the bounded usage model"
                "kotlin.usageExtractionFailed" -> "Kotlin compiler usage extraction failed"
                "kotlin.compilerUsageTargetInvalid" -> "Kotlin compiler usage target payload is invalid"
                "kotlin.compilerUsagePathInvalid" -> "Kotlin compiler usage path payload is invalid"
                "kotlin.compilerUsageRangeInvalid" -> "Kotlin compiler usage range payload is invalid"
                "kotlin.compilerUsageDuplicate" -> "Kotlin compiler usage payload contains duplicates"
                "kotlin.compilerUsageEnvelopeInvalid" -> "Kotlin compiler usage payload envelope is invalid"
                "kotlin.compilerUsageFieldsInvalid" -> "Kotlin compiler usage payload fields are invalid"
                "kotlin.compilerUsageTargetEncodingInvalid" -> "Kotlin compiler usage target encoding is invalid"
                "kotlin.compilerUsageSelectionInvalid" -> "Kotlin compiler usage selection is invalid"
                "kotlin.compilerUsageOffsetInvalid" -> "Kotlin compiler usage offset is invalid"
                else -> "Kotlin compiler symbol extraction failed"
            },
        )
        else -> diagnostic("kotlin.compilerSymbolsInvalid", "Kotlin compiler symbol payload is invalid")
    }

    private class CompilerOffsetMapper(private val content: String) {
        private val offsets: IntArray? = if ("\r\n" in content) buildOffsets(content) else null

        fun sourceOffset(compilerOffset: Int): Int? {
            if (compilerOffset < 0) return null
            val mapped = offsets ?: return compilerOffset.takeIf { it <= content.length }
            return mapped.getOrNull(compilerOffset)
        }

        fun compilerOffset(sourceOffset: Int): Int? {
            val mapped = offsets ?: return sourceOffset.takeIf { it in 0..content.length }
            return mapped.binarySearch(sourceOffset).takeIf { it >= 0 }
        }

        private fun buildOffsets(content: String): IntArray {
            var crlfCount = 0
            var index = 0
            while (index + 1 < content.length) {
                if (content[index] == '\r' && content[index + 1] == '\n') {
                    crlfCount++
                    index += 2
                } else index++
            }
            val result = IntArray(content.length - crlfCount + 1)
            var sourceOffset = 0
            var compilerOffset = 0
            while (sourceOffset < content.length) {
                sourceOffset += if (content[sourceOffset] == '\r' && sourceOffset + 1 < content.length &&
                    content[sourceOffset + 1] == '\n') 2 else 1
                compilerOffset++
                result[compilerOffset] = sourceOffset
            }
            return result
        }
    }

    private fun position(content: String, offset: Int): SourcePosition {
        val previousNewline = content.lastIndexOf('\n', offset - 1)
        val line = content.take(offset).count { it == '\n' }
        return SourcePosition(line, offset - previousNewline - 1)
    }

    private fun parseXml(
        xml: ByteArray,
        snapshot: ProjectSnapshot,
        overlay: SemanticWorkspaceOverlay,
    ): Result<List<Diagnostic>> = runCatching {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isXIncludeAware = false
            setExpandEntityReferences(false)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }
        val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml))
        check(document.documentElement.tagName == "MESSAGES") { "Unexpected Kotlin compiler XML root" }
        val sourcePaths = snapshot.files.associateBy { it.path.normalize() }
        val diagnostics = mutableListOf<Diagnostic>()
        val children = document.documentElement.childNodes
        for (index in 0 until children.length) {
            val element = children.item(index) as? Element ?: continue
            val severity = when (element.tagName.uppercase()) {
                "ERROR", "EXCEPTION" -> Diagnostic.Severity.ERROR
                "WARNING", "STRONG_WARNING" -> Diagnostic.Severity.WARNING
                "INFO" -> Diagnostic.Severity.INFO
                "LOGGING", "OUTPUT" -> continue
                else -> error("Unknown Kotlin compiler diagnostic severity")
            }
            check(diagnostics.size < MAX_DIAGNOSTICS) { "Kotlin compiler diagnostic limit exceeded" }
            val message = element.textContent.orEmpty().trim().take(MAX_MESSAGE_CHARS)
            check(message.isNotBlank()) { "Kotlin compiler diagnostic message is empty" }
            val rawPath = element.getAttribute("path").takeIf { it.isNotBlank() && it != "null" }
            val workspacePath = rawPath?.let { value ->
                val overlayPath = Path.of(value).toAbsolutePath().normalize()
                val absolute = overlay.toWorkspacePath(overlayPath) ?: error("Kotlin compiler diagnostic path escapes overlay")
                val root = snapshot.workspace.root.toAbsolutePath().normalize()
                root.relativize(absolute).normalize().also { check(it in sourcePaths) }
            }
            val line = element.getAttribute("line").toIntOrNull()?.takeIf { it > 0 }
            val column = element.getAttribute("column").toIntOrNull()?.takeIf { it > 0 }
            var locationPrecision = DiagnosticLocationPrecision.NONE
            val location = if (workspacePath != null && line != null) {
                val position = SourcePosition(line - 1, (column ?: 1) - 1)
                val end = if (execution.captureDraftDiagnosticRanges && column != null) {
                    val content = sourcePaths.getValue(workspacePath).content
                    check(validDiagnosticPosition(content, position)) { "Kotlin compiler diagnostic starts outside the source" }
                    val endLine = element.getAttribute("lineEnd").toIntOrNull()?.takeIf { it > 0 }
                    val endColumn = element.getAttribute("columnEnd").toIntOrNull()?.takeIf { it > 0 }
                    if (endLine != null && endColumn != null) SourcePosition(endLine - 1, endColumn - 1)
                        .takeIf { it > position && validDiagnosticPosition(content, it) } else null
                } else null
                locationPrecision = if (end == null) DiagnosticLocationPrecision.LINE_ONLY else DiagnosticLocationPrecision.EXACT_RANGE
                SourceLocation(workspacePath, SourceRange(position, end ?: position))
            } else {
                check(workspacePath == null && line == null && column == null) { "Kotlin compiler diagnostic has a partial location" }
                null
            }
            val codeMatch = DIAGNOSTIC_CODE.find(message)
            diagnostics += Diagnostic(
                message = message,
                severity = severity,
                location = location,
                code = codeMatch?.groupValues?.get(1)?.let { "KOTLIN_$it" },
                evidence = DiagnosticEvidence.COMPILER,
                category = if (element.tagName.equals("EXCEPTION", ignoreCase = true)) {
                    DiagnosticCategory.SAFETY
                } else DiagnosticCategory.TYPE_RESOLUTION,
                locationPrecision = locationPrecision,
            )
        }
        diagnostics.sortedWith(compareBy({ it.location?.path?.toString().orEmpty() }, { it.location?.range?.start?.line ?: -1 }, { it.code.orEmpty() }))
    }

    private fun validDiagnosticPosition(content: String, position: SourcePosition): Boolean {
        val offset = runCatching { TextEdits.offsetOf(content, position) }.getOrNull() ?: return false
        return offset <= 0 || offset >= content.length ||
            !(content[offset - 1].isHighSurrogate() && content[offset].isLowSurrogate())
    }

    /** The attested runtime JAR added to the semantic JVM classpath. */
    fun semanticStandardLibrary(): Path? {
        val expected = "kotlin-stdlib-${toolchain.provenance.kotlinVersion}.jar"
        return toolchain.compilerClasspath.singleOrNull { path ->
            path.fileName.toString() == expected && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(path)
        }
    }

    private fun compilerAnnotations(): Path? = toolchain.compilerClasspath.singleOrNull { path ->
        path.fileName.toString() == QUALIFIED_ANNOTATIONS_JAR && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(path)
    }

    private fun validateToolchain(): Diagnostic? {
        for (evidence in toolchain.provenance.evidence) {
            val path = evidence.path.toAbsolutePath().normalize()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) return diagnostic(
                "kotlin.toolchainEvidenceChanged", "Kotlin toolchain evidence is missing or unsafe",
            )
            val size = runCatching { Files.size(path) }.getOrNull()
            val hash = runCatching { sha256(path) }.getOrNull()
            if (size != evidence.size || hash != evidence.sha256) return diagnostic(
                "kotlin.toolchainEvidenceChanged", "Kotlin toolchain evidence changed after discovery",
            )
        }
        return null
    }

    private fun validateClasspathEvidence(snapshot: ProjectSnapshot): Diagnostic? = try {
        snapshot.classpathEvidence.forEach { evidence ->
            val path = if (evidence.path.isAbsolute) evidence.path.toAbsolutePath().normalize()
                else snapshot.workspace.root.resolve(evidence.path).toAbsolutePath().normalize()
            if (Files.isSymbolicLink(path) || ClasspathEvidence.fingerprint(path, evidence.kind) != evidence.fingerprint) {
                return diagnostic("kotlin.classpathEvidenceChanged", "Kotlin classpath/build evidence changed after project scan")
            }
        }
        null
    } catch (_: Exception) {
        diagnostic("kotlin.classpathEvidenceUnavailable", "Kotlin classpath/build evidence cannot be revalidated")
    }

    private fun resolveClasspath(snapshot: ProjectSnapshot, entries: List<Path>): Result<List<Path>> = runCatching {
        check(entries.size <= MAX_CLASSPATH_ENTRIES) { "kotlin.compilerClasspathLimit|Kotlin project classpath exceeds $MAX_CLASSPATH_ENTRIES entries" }
        val evidencePaths = snapshot.classpathEvidence.map { it.path.normalize() }.toSet()
        entries.sortedBy(Path::toString).map { configured ->
            val normalized = configured.normalize()
            check(normalized in evidencePaths) { "kotlin.classpathEvidenceMissing|Kotlin project classpath entry has no snapshot evidence" }
            val absolute = if (normalized.isAbsolute) normalized.toAbsolutePath().normalize()
                else snapshot.workspace.root.resolve(normalized).toAbsolutePath().normalize()
            val workspace = snapshot.workspace.root.toAbsolutePath().normalize()
            check(!absolute.startsWith(workspace)) {
                "kotlin.workspaceClasspathUnsupported|Workspace build outputs are not exposed to the read-only compiler worker"
            }
            check(!Files.isSymbolicLink(absolute) && Files.isRegularFile(absolute) &&
                absolute.fileName.toString().endsWith(".jar", ignoreCase = true)) {
                "kotlin.classpathUnavailable|Kotlin project classpath entry must be a safe external JAR"
            }
            absolute.toRealPath()
        }.distinct()
    }

    private fun Throwable.asDiagnostic(): Diagnostic {
        val raw = message.orEmpty()
        val code = raw.substringBefore('|').takeIf { it.startsWith("kotlin.") } ?: "kotlin.compilerClasspathInvalid"
        val text = raw.substringAfter('|', "Kotlin project classpath is invalid")
        return diagnostic(code, text)
    }

    private fun refused(
        code: String,
        message: String,
        attestation: KotlinCompilerDiagnosticsAttestation,
    ) = KotlinCompilerDiagnosticsResult.Refused(diagnostic(code, message), attestation)

    private fun error(
        code: String,
        message: String,
        attestation: KotlinCompilerDiagnosticsAttestation,
    ) = KotlinCompilerDiagnosticsResult.Error(diagnostic(code, message), attestation)

    private fun diagnostic(code: String, message: String) = Diagnostic(
        message = message.take(MAX_MESSAGE_CHARS),
        severity = Diagnostic.Severity.ERROR,
        code = code,
        evidence = DiagnosticEvidence.COMPILER,
        category = DiagnosticCategory.SAFETY,
    )

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun sha256(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun validateEphemeralClasspath(entries: List<Path>): List<Path> {
        require(entries.size <= MAX_EPHEMERAL_CLASSPATH_ENTRIES)
        return entries.map { entry ->
            val normalized = entry.toAbsolutePath().normalize()
            require(!Files.isSymbolicLink(normalized) && (
                Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS) ||
                    (Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS) && normalized.fileName.toString().endsWith(".jar"))
                ))
            normalized.toRealPath()
        }.distinct()
    }

    private fun hashEphemeralClasspath(entries: List<Path>, friendPath: Path?): String {
        if (entries.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256")
        var files = 0
        var bytes = 0L
        entries.sortedBy(Path::toString).forEachIndexed { index, root ->
            if (root == friendPath) digest.update("friend:$index\u0000".toByteArray(Charsets.UTF_8))
            if (Files.isRegularFile(root, LinkOption.NOFOLLOW_LINKS)) {
                files++
                bytes += Files.size(root)
                require(files <= MAX_EPHEMERAL_CLASS_FILES && bytes <= MAX_EPHEMERAL_CLASS_BYTES)
                digest.update(index.toString().toByteArray(Charsets.UTF_8))
                digest.update(root.fileName.toString().toByteArray(Charsets.UTF_8))
                Files.newInputStream(root).use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
                return@forEachIndexed
            }
            Files.walk(root).use { stream ->
                stream.filter { it != root }.sorted().forEach { path ->
                    require(!Files.isSymbolicLink(path))
                    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return@forEach
                    require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && path.fileName.toString().endsWith(".class"))
                    files++
                    bytes += Files.size(path)
                    require(files <= MAX_EPHEMERAL_CLASS_FILES && bytes <= MAX_EPHEMERAL_CLASS_BYTES)
                    digest.update(index.toString().toByteArray(Charsets.UTF_8))
                    digest.update(root.relativize(path).toString().replace('\\', '/').toByteArray(Charsets.UTF_8))
                    Files.newInputStream(path).use { input ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                        }
                    }
                }
            }
        }
        require(files > 0)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun jdkMajor(value: String): Int? = value.substringBefore('.').toIntOrNull()
    private val JAVA_BINARY_PARAMETER_NAME = Regex("[A-Za-z_][A-Za-z_0-9]{0,127}")

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)
        ?.takeIf(JsonPrimitive::isString)?.content
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)
        ?.takeUnless(JsonPrimitive::isString)?.intOrNull
    private fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)
        ?.takeUnless(JsonPrimitive::isString)?.booleanOrNull

    private data class CompilerExecution(val output: String, val provenance: SemanticProcessProvenance)
    private data class ExecutionConfiguration(
        val requestTimeoutMillis: Long,
        val bridgeClass: Class<*>,
        val captureLocalVariables: Boolean = false,
        val captureExternalJavaFields: Boolean = false,
        val javaDependencyNavigation: Boolean = false,
        val sourceOutline: Boolean = false,
        val ephemeralClasspath: List<Path> = emptyList(),
        val ephemeralFriendPath: Path? = null,
        val captureInitializerExpressions: Boolean = false,
        val savedNavigation: KotlinCompilerSavedNavigation? = null,
        val signaturePath: Path? = null,
        val signatureFocus: SourcePosition? = null,
        val parameterHintsOnly: Boolean = false,
        val parameterHintLines: IntRange? = null,
        val cursorProbe: KotlinCompilerCursorProbe? = null,
        val captureDraftDiagnosticRanges: Boolean = false,
        val captureImportBindings: Boolean = false,
        val propertyNavigation: Boolean = false,
        val captureOrdinaryCommentRanges: Boolean = false,
        val captureTypeAliasBindings: Boolean = false,
        val captureBinaryCallableReferences: Boolean = false,
        val captureDeclarationsOnly: Boolean = false,
        val allowFunctionTypeAliases: Boolean = false,
        val cancellation: SemanticCancellationToken? = null,
    ) {
        init {
            require(requestTimeoutMillis in 1..REQUEST_TIMEOUT_MILLIS)
        }
    }
    private class KotlinCompilerExecutionException(
        val code: String,
        message: String,
        val provenance: SemanticProcessProvenance?,
    ) : RuntimeException(message)
    private class SymbolPayloadException(val code: String) : RuntimeException(code)

    companion object {
        const val BACKEND = "kotlin-compiler-diagnostics-k2-v1"
        const val SYMBOL_BACKEND = "kotlin-compiler-jvm-declarations-k2-v1"
        const val REQUEST_TIMEOUT_MILLIS = 30_000L
        const val MAX_OUTPUT_BYTES = 8L * 1024L * 1024L
        const val MAX_STDERR_BYTES = 64 * 1024
        const val COMPILER_HEAP_MIB = 512
        const val MAX_SOURCE_FILES = 96
        const val MAX_CLASSPATH_ENTRIES = 128
        const val MAX_DIAGNOSTICS = 500
        const val MAX_SYMBOLS = 500
        private const val QUALIFIED_ANNOTATIONS_JAR = "annotations-13.0.jar"
        const val MAX_MESSAGE_CHARS = 4_096
        private const val MAX_SYMBOL_NAME_CHARS = 512
        private const val MAX_SYMBOL_IDENTITY_CHARS = 2_048
        private const val MAX_JVM_DESCRIPTOR_CHARS = 1_024
        private const val MAX_USAGES = 2_000
        // Two mixed upstream modules can supply four archives, followed by Java output for the current module.
        private const val MAX_EPHEMERAL_CLASSPATH_ENTRIES = 5
        private const val MAX_EPHEMERAL_CLASS_FILES = 10_000
        private const val MAX_EPHEMERAL_CLASS_BYTES = 128L * 1024L * 1024L
        private const val EXTERNAL_JVM_TYPE_PREFIX = "external-jvm-type-v1:"
        private const val INITIALIZER_REFERENCE_PREFIX = "local-initializer-reference-v1:"
        private const val DIRECT_CALL_PREFIX = "kotlin-direct-call-v1:"
        private const val TYPE_INHERITANCE_PREFIX = "kotlin-type-inheritance-v1:"
        private const val INITIALIZER_EXPRESSION_PREFIX = "local-initializer-expression-v1:"
        private const val PURE_INT_EXPRESSION_PREFIX = "pure-int-expression-v1:"
        private const val EXTERNAL_JVM_FIELD_PREFIX = "external-jvm-field-v1:"
        private const val EXTERNAL_JVM_CALLABLE_PREFIX = "external-jvm-callable-v1:"
        private const val MAX_XML_BYTES = 6 * 1024 * 1024
        private val JSON = Json { isLenient = false; ignoreUnknownKeys = false }
        private val SEQUENCE = AtomicLong(1)
        private val DIAGNOSTIC_CODE = Regex("^\\[([A-Z][A-Z0-9_]{0,63})]")
        private val JVM_NAME = Regex(KotlinJvmNames.IDENTIFIER)
        private val JVM_MEMBER_NAME = Regex(KotlinJvmNames.MEMBER_NAME)
        private val LOCAL_VARIABLE_IDENTITY = Regex("local:[0-9]{1,4}:[0-9]{1,4}")
        private val BINARY_KOTLIN_IMPORT_NAME = Regex(KotlinJvmNames.IMPORT_NAME)
        private val SYMBOL_IDENTITY = Regex(KotlinJvmNames.BINARY_NAME)
        private val JVM_METHOD_DESCRIPTOR = Regex(
            "\\((?:\\[*(?:[BCDFIJSZ]|L${KotlinJvmNames.INTERNAL_NAME};))*\\)(?:V|\\[*(?:[BCDFIJSZ]|L${KotlinJvmNames.INTERNAL_NAME};))",
        )
        private val JVM_FIELD_DESCRIPTOR = Regex("\\[*(?:[BCDFIJSZ]|L${KotlinJvmNames.INTERNAL_NAME};)")
        private val KOTLIN_OVERRIDE_FAMILY = Regex("kotlin-override-family-v1:[0-9a-f]{64}")
        private val SYMBOL_FIELDS = setOf(
            "identity", "name", "kind", "path", "owner", "jvmName", "descriptor", "selectionText", "visibility", "companion", "topLevelFunction", "movePlainFunction", "containsCallableReference", "overrideFamilyId", "hierarchyMember", "topLevelDeclaration", "sourceTopLevelDeclarationCount", "declarationStartOffset", "declarationEndOffset", "bodyStartOffset", "bodyEndOffset", "simpleIntegerExpressionBody", "extensionReceiver", "suspendFunction", "dataClass", "sealedClass", "valueClass", "delegatedProperty", "mutableDelegatedProperty", "plainPropertyKind", "jvmNameEffect", "externalHierarchyBoundary", "startOffset", "endOffset",
        )
        private val USAGE_FIELDS = setOf(
            "path", "targetIdentity", "selectionText", "startOffset", "endOffset", "propertyAccess",
        )
        private val SYMBOL_KINDS = setOf(
            Symbol.Kind.CLASS,
            Symbol.Kind.OBJECT,
            Symbol.Kind.INTERFACE,
            Symbol.Kind.ENUM,
            Symbol.Kind.ANNOTATION,
            Symbol.Kind.FUNCTION,
            Symbol.Kind.CONSTRUCTOR,
            Symbol.Kind.PROPERTY,
            Symbol.Kind.PARAMETER,
            Symbol.Kind.TYPE_PARAMETER,
        )
        private val SYMBOL_REFUSAL_CODES = setOf(
            "kotlin.symbolCompilationFailed",
            "kotlin.symbolIdentityCollision",
            "kotlin.symbolLimitExceeded",
            "kotlin.symbolNameLimitExceeded",
            "kotlin.symbolBinaryEvidenceMissing",
            "kotlin.symbolJvmNameUnsupported",
            "kotlin.symbolLocationUnavailable",
            "kotlin.symbolDeclarationKindUnsupported",
            "kotlin.symbolCallableEvidenceMissing",
            "kotlin.symbolCallableSignatureMissing",
            "kotlin.symbolCallableOwnerMismatch",
            "kotlin.symbolCallableBinaryMismatch",
            "kotlin.symbolCallableFirResolutionFailed",
            "kotlin.symbolCallableEvidenceAmbiguous",
            "kotlin.symbolCallableEvidenceLimitExceeded",
            "kotlin.symbolDescriptorLimitExceeded",
            "kotlin.symbolDelegatedPropertyUnsupported",
            "kotlin.symbolExtractionFailed",
            "kotlin.usageTargetCollision",
            "kotlin.usageJvmTargetInvalid",
            "kotlin.usageFirResolutionFailed",
            "kotlin.usageTargetLocationUnavailable",
            "kotlin.usageTargetMissing",
            "kotlin.usageLocationUnavailable",
            "kotlin.usageNamedArgumentLocationUnavailable",
            "kotlin.usageNamedArgumentMappingUnavailable",
            "kotlin.usageAliasLocationUnavailable",
            "kotlin.usageAliasCollision",
            "kotlin.usagePathInvalid",
            "kotlin.usageLimitExceeded",
            "kotlin.usageExtractionFailed",
            "kotlin.usageCallableDescriptorUnavailable",
            "kotlin.usageExternalFieldUnsupported",
            "kotlin.usageExternalEnumEntryUnsupported",
            "kotlin.usagePropertyAliasUnsupported",
            "kotlin.usageTypeAliasUnsupported",
            "kotlin.implementationSupertypeUnavailable",
            "kotlin.usageTypeDepthLimitExceeded",
            "kotlin.compilerUsageTargetInvalid",
            "kotlin.compilerUsagePathInvalid",
            "kotlin.compilerUsageRangeInvalid",
            "kotlin.compilerUsageDuplicate",
            "kotlin.compilerUsageEnvelopeInvalid",
            "kotlin.compilerUsageFieldsInvalid",
            "kotlin.compilerUsageTargetEncodingInvalid",
            "kotlin.compilerUsageSelectionInvalid",
            "kotlin.compilerUsageOffsetInvalid",
        )
        private val SUPPORTED_JVM_TARGETS = setOf("1.8", "8", "9", "10", "11", "12", "13", "14", "15", "16", "17", "18", "19", "20", "21")
    }
}
