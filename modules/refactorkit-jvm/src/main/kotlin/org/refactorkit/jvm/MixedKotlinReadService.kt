package org.refactorkit.jvm

import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildModule
import org.refactorkit.core.BuildSourceSet
import org.refactorkit.core.DependencyScope
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticLocationPrecision
import org.refactorkit.core.Module
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.java.JdtJavaAnalysisCancelledException
import org.refactorkit.java.JavaBuildSourceSetContext
import org.refactorkit.java.JavaEffectiveProjectContextProvider
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.java.JdtJavaSemanticSymbol
import org.refactorkit.java.JdtJavaSemanticSymbolKind
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerCursorProbe
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerSavedNavigation
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.jar.JarFile
import java.util.zip.ZipFile

enum class MixedKotlinJavaEvidence(val protocolId: String) {
    NO_JAVA_SOURCES("no-java-sources"),
    ATTESTED_MAIN_OUTPUT("attested-main-output"),
    SAVED_MAIN_SOURCE_CLASSES("saved-main-source-classes"),
    SAVED_SOURCE_CLASSES("saved-source-classes"),
    DRAFT_SOURCE_CLASSES("draft-source-classes"),
    CHECKED_JAVA_CONSUMER("checked-java-consumer"),
    KOTLIN_ERRORS_BEFORE_JAVA("kotlin-errors-before-java"),
}

data class KotlinImportCompileScope(
    val javaPaths: Set<Path>,
    val kotlinPaths: Set<Path>,
    val externalClasspath: List<Path>,
    val testMainTypes: Map<String, Boolean>? = null,
    val capturedJavaTypes: Map<String, Boolean>? = null,
    val workspaceDependencyTypes: Map<String, Boolean> = emptyMap(),
    val workspaceDependencyMembers: Map<String, Set<JdtJavaJvmIdentity>> = emptyMap(),
    val javaStaticMembers: Map<String, Set<JdtJavaJvmIdentity>> = emptyMap(),
    val savedMainExtensionProbe: ((Path, String) -> KotlinCompilerDiagnosticsResult.Available?)? = null,
    val testMainExtensionSetterBindings: Set<JdtJavaJvmIdentity>? = null,
)

data class KotlinExpressionTypeDeclaration(val location: SourceLocation, val name: String, val languageId: String)

internal fun isBoundJavaType(symbol: JdtJavaSemanticSymbol, identity: JdtJavaJvmIdentity): Boolean =
    symbol.jvmIdentity == identity && !symbol.recovered && symbol.bindingKey != null &&
        symbol.evidence == JdtJavaSemanticEvidence.JDT_BINDING &&
        symbol.kind in setOf(JdtJavaSemanticSymbolKind.CLASS, JdtJavaSemanticSymbolKind.INTERFACE,
            JdtJavaSemanticSymbolKind.ENUM, JdtJavaSemanticSymbolKind.RECORD, JdtJavaSemanticSymbolKind.ANNOTATION)

sealed interface MixedKotlinReadResult {
    data class Available(
        val compiler: KotlinCompilerDiagnosticsResult,
        val javaPaths: Set<Path>,
        val javaOutputHash: String?,
        val javaEvidence: MixedKotlinJavaEvidence,
        val kotlinBinaries: KotlinReferenceBinaries? = null,
        val importScope: KotlinImportCompileScope? = null,
        val upstreamDefinition: KotlinUpstreamDefinition? = null,
        val testMainClasses: Set<String>? = null,
        val testReferenceEvidence: KotlinTestReferenceEvidence? = null,
        val testMainDefinition: KotlinDraftAssistPayload.Definition? = null,
        val testMainReferences: MixedKotlinReferenceResult? = null,
        val draftMainDependencyScope: KotlinDownstreamMainReferenceScope? = null,
        val testLocalJavaNavigation: KotlinDraftAssistResult.Ready? = null,
        val expressionTypeDefinition: KotlinExpressionTypeDeclaration? = null,
    ) : MixedKotlinReadResult

    data class Refused(val code: String, val message: String) : MixedKotlinReadResult
}

/** Bind Kotlin reads to Java classes compiled from the same saved source set. */
object MixedKotlinReadService {
    internal fun isOwnedTestSource(snapshot: ProjectSnapshot, path: Path): Boolean {
        val owner = snapshot.owningBuildSourceRoots(path).singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.modelStatus == BuildModelStatus.AVAILABLE && !it.generated
        } ?: return false
        val provider = owner.module.attributes["baseModelProvider"] ?: return false
        val module = snapshot.buildModels.singleOrNull { it.providerId == provider && it.status == BuildModelStatus.AVAILABLE }
            ?.modules?.singleOrNull { it.id == owner.module.attributes["baseModuleId"] } ?: return false
        val set = module.sourceSets.singleOrNull { it.id == owner.sourceSet.id } ?: return false
        return isTestSourceSet(provider, set)
    }

    private fun isTestSourceSet(provider: String, set: BuildSourceSet): Boolean =
        set.kind == SourceSetKind.TEST || provider == "maven-effective-v1" &&
            set.kind == SourceSetKind.CUSTOM && set.attributes["visibility"] == "test"

    fun analyze(
        context: JavaBoundContext,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureReferenceBinaries: Boolean = false,
        savedNavigation: KotlinCompilerSavedNavigation? = null,
        allowVerifiedJavaTestOutputs: Boolean = false,
        propertyNavigation: Boolean = false,
        javaDependencyNavigation: Boolean = false,
        cursorProbe: KotlinCompilerCursorProbe? = null,
        testMainReferenceCursor: SourceLocation? = null,
    ): MixedKotlinReadResult = analyzeSnapshot(
        context, context.snapshot, path, toolchain, cancellation, captureReferenceBinaries,
        savedNavigation = savedNavigation, allowVerifiedJavaTestOutputs = allowVerifiedJavaTestOutputs,
        propertyNavigation = propertyNavigation, javaDependencyNavigation = javaDependencyNavigation, cursorProbe = cursorProbe,
        definitionCursor = testMainReferenceCursor?.takeIf { isOwnedTestSource(context.snapshot, path) },
    )

    internal fun analyzeSavedTestWithClassfiles(
        context: JavaBoundContext,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        consumer: (Path, KotlinCompilerDiagnosticsResult.Available) -> Unit,
    ): MixedKotlinReadResult {
        if (!isOwnedTestSource(context.snapshot, path)) {
            return unavailable("A Kotlin test target requires an owned saved TEST source")
        }
        return analyzeSnapshot(
            context, context.snapshot, path, toolchain, cancellation,
            captureReferenceBinaries = false, testClassfileConsumer = consumer,
        )
    }

    internal data class MixedTestCompilerRead(
        val documents: Set<Path>,
        val allowSourceDiagnosticErrors: Boolean = false,
        val requireErrorEvidence: Boolean = true,
        val javaImage: JavaEphemeralCompiler.ClassImageLease? = null,
    )

    internal data class TestLocalJavaNavigation(
        val cursor: SourceLocation,
        val overlay: ImmutableEditorOverlay?,
        val references: Boolean,
        val includeDeclaration: Boolean,
        val limit: Int,
        val expressionType: Boolean = false,
    )

    fun testLocalJavaNavigation(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        overlay: ImmutableEditorOverlay? = null,
        references: Boolean = false,
        includeDeclaration: Boolean = false,
        limit: Int = 1,
        kotlinPath: Path = cursor.path,
    ): MixedKotlinReadResult? {
        val saved = KotlinJvmBuildModelIntegration.attach(context.snapshot, toolchain)
        if (!isOwnedTestSource(saved, kotlinPath)) return null
        val snapshot = overlay?.providerSnapshot ?: context.snapshot
        if (overlay != null) requireDraftContext(context, snapshot)
        val query = TestLocalJavaNavigation(cursor, overlay, references, includeDeclaration, limit)
        val projected = if (snapshot === context.snapshot) saved else KotlinJvmBuildModelIntegration.attach(snapshot, toolchain)
        return when (val proof = analyzeSnapshot(context, projected, kotlinPath, toolchain, cancellation,
            captureReferenceBinaries = false, testLocalJavaNavigation = query)) {
            is MixedKotlinReadResult.Available -> proof.takeIf { it.testLocalJavaNavigation != null }
            is MixedKotlinReadResult.Refused -> if (proof.code == "kotlin.testLocalJavaMethodNotApplicable") null
                else proof
        }
    }

    fun analyzeDefinition(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult {
        val local = analyzeSnapshot(context, context.snapshot, cursor.path, toolchain, cancellation,
            captureReferenceBinaries = false, propertyNavigation = true,
            cursorProbe = KotlinCompilerCursorProbe(cursor, objectAliasNavigation = true, typeAliasDefinition = true), definitionCursor = cursor)
        val available = local as? MixedKotlinReadResult.Available
        val compiler = available?.compiler as? KotlinCompilerDiagnosticsResult.Available
        val localDestination = if (available != null && compiler != null) definition(context, cursor, available, compiler)
            else null
        if (available?.testMainDefinition != null ||
            localDestination != null && !localDestination.path.toString().endsWith(".java")
        ) return local
        if (cancellation.isCancellationRequested()) return cancelled()
        val localJava = KotlinDownstreamPublicTypeRename.withProductionLocalJavaNavigation(
            context, context.snapshot, cursor.path, emptySet(), toolchain, cancellation,
        ) { view, proved, java, javaHash ->
            val method = KotlinDraftAssist.localJavaMethodBindings(cursor, view, proved, java)
                ?: return@withProductionLocalJavaNavigation null
            MixedKotlinReadResult.Available(
                proved, method.javaPaths, javaHash, MixedKotlinJavaEvidence.SAVED_SOURCE_CLASSES,
                upstreamDefinition = KotlinUpstreamDefinition.Available(
                    method.declaration, method.identity, KotlinUpstreamDefinitionOrigin.LOCAL_JAVA_SOURCE,
                ),
            )
        }
        if (localJava != null) return localJava
        if (localDestination != null) return local
        return KotlinDownstreamPublicTypeRename.definition(context, cursor, toolchain, cancellation)
            ?: analyzeUpstreamDefinition(context, cursor, toolchain, cancellation) ?: local
    }

    private fun analyzeUpstreamDefinition(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult? = analyzeSnapshot(
        context, context.snapshot, cursor.path, toolchain, cancellation,
        captureReferenceBinaries = false, upstreamCursor = cursor,
    ).takeUnless { it is MixedKotlinReadResult.Refused && it.code == KotlinUpstreamJavaDefinition.NOT_APPLICABLE }

    fun savedLocalJavaMethodReferences(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
    ): KotlinDraftAssistResult.Ready? = KotlinDownstreamPublicTypeRename.withProductionLocalJavaNavigation(
        context, context.snapshot, cursor.path, emptySet(), toolchain, cancellation,
    ) { view, compiler, java, javaHash ->
        KotlinDraftAssist.localJavaMethodReferences(
            context, null, cursor, view, compiler, java, javaHash, includeDeclaration, limit,
        )
    }

    fun kotlinUpstreamJavaMethodReferences(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        limit: Int,
        overlay: ImmutableEditorOverlay? = null,
    ): KotlinDraftAssistResult.Ready? {
        if (isOwnedTestSource(context.snapshot, cursor.path) || cancellation.isCancellationRequested()) return null
        val evidence = if (overlay == null) analyzeUpstreamDefinition(context, cursor, toolchain, cancellation)
        else analyzeDraftUpstreamJavaDefinition(context, overlay.providerSnapshot, cursor,
            overlay.documents.mapTo(mutableSetOf()) { it.path }, toolchain, cancellation)
        val target = (evidence as? MixedKotlinReadResult.Available)?.upstreamDefinition as? KotlinUpstreamDefinition.Available
            ?: return null
        return KotlinDownstreamPublicTypeRename.javaMethodReferences(context, cursor, target, toolchain,
            cancellation, includeDeclaration, limit, overlay)
    }

    internal fun analyzeDraftUpstreamJavaDefinition(
        context: JavaBoundContext,
        draft: ProjectSnapshot,
        cursor: SourceLocation,
        documents: Set<Path>,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult {
        requireDraftContext(context, draft)
        return analyzeSnapshot(context, draft, cursor.path, toolchain, cancellation, captureReferenceBinaries = false,
            upstreamCursor = cursor, testEditorDocuments = documents)
    }

    internal fun draftScopeRefusal(
        saved: ProjectSnapshot,
        selected: Path,
        documents: Set<Path>,
    ): MixedKotlinReadResult.Refused? {
        fun owner(path: Path) = saved.owningBuildSourceRoots(path).singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID &&
                it.modelStatus == BuildModelStatus.AVAILABLE && !it.generated
        }
        val target = owner(selected)
        if (target != null && selected in documents && documents.all { document ->
                document.toString().endsWith(".kt") && owner(document)?.let {
                    it.module.id == target.module.id && it.sourceSet.id == target.sourceSet.id
                } == true
            }
        ) return null
        val code = if (isOwnedTestSource(saved, selected)) "kotlin.testDraftScopeUnavailable"
        else "kotlin.draftSourceSetScopeUnavailable"
        return MixedKotlinReadResult.Refused(code, "Every draft document must belong to the selected Kotlin module and source set")
    }

    fun analyzeDraft(
        context: JavaBoundContext,
        draft: ProjectSnapshot,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureLocalVariables: Boolean = false,
        captureExternalJavaFields: Boolean = false,
        captureImportScope: Boolean = false,
        testEditorDocuments: Set<Path>? = null,
        captureInitializerExpressions: Boolean = false,
        captureDraftDiagnosticRanges: Boolean = false,
        savedNavigation: KotlinCompilerSavedNavigation? = null,
        propertyNavigation: Boolean = false,
        javaDependencyNavigation: Boolean = false,
        cursorProbe: KotlinCompilerCursorProbe? = null,
        captureOrdinaryCommentRanges: Boolean = false,
        captureTypeAliasBindings: Boolean = false,
        definitionCursor: SourceLocation? = null,
        allowFunctionTypeAliases: Boolean = false,
    ): MixedKotlinReadResult {
        requireDraftContext(context, draft)
        return analyzeSnapshot(context, draft, path, toolchain, cancellation, captureReferenceBinaries = false,
            captureLocalVariables = captureLocalVariables, captureExternalJavaFields = captureExternalJavaFields,
            captureImportScope = captureImportScope, testEditorDocuments = testEditorDocuments,
            captureInitializerExpressions = captureInitializerExpressions, captureDraftDiagnosticRanges = captureDraftDiagnosticRanges,
            savedNavigation = savedNavigation, propertyNavigation = propertyNavigation, javaDependencyNavigation = javaDependencyNavigation,
            cursorProbe = cursorProbe, captureOrdinaryCommentRanges = captureOrdinaryCommentRanges,
            captureTypeAliasBindings = captureTypeAliasBindings,
            definitionCursor = definitionCursor, allowFunctionTypeAliases = allowFunctionTypeAliases)
    }

    internal fun analyzeSavedTestRefactoringCandidate(
        context: JavaBoundContext,
        candidate: ProjectSnapshot,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureInitializerExpressions: Boolean,
        mainImageLease: KotlinTestSourceReads.MainImageLease?,
    ): MixedKotlinReadResult {
        requireDraftContext(context, candidate)
        return analyzeSnapshot(
            context, candidate, path, toolchain, cancellation, captureReferenceBinaries = false,
            testEditorDocuments = setOf(path), captureInitializerExpressions = captureInitializerExpressions,
            mainImageLease = mainImageLease,
        )
    }

    fun analyzeSavedDiagnostics(
        context: JavaBoundContext,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult = KotlinDownstreamPublicTypeRename.workspaceDependencyDiagnostics(
        context, context.snapshot, path, emptySet(), toolchain, cancellation,
    ) ?: analyzeSnapshot(
        context, context.snapshot, path, toolchain, cancellation, captureReferenceBinaries = false,
        includeSavedJavaDependencies = true, testCompilerRead = MixedTestCompilerRead(emptySet(), allowSourceDiagnosticErrors = true),
    )

    internal fun analyzeDocumentEdit(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        documents: Set<Path>,
        javaDocuments: Set<Path>,
        captureExternalJavaFields: Boolean = false,
        captureDraftDiagnosticRanges: Boolean = false,
        mainImageLease: KotlinTestSourceReads.MainImageLease? = null,
        productionDependencies: KotlinDownstreamPublicTypeRename.ProductionDependencyArchives? = null,
    ): MixedKotlinReadResult {
        requireDraftContext(context, snapshot)
        return analyzeSnapshot(
            context, snapshot, path, toolchain, cancellation, captureReferenceBinaries = false,
            captureExternalJavaFields = captureExternalJavaFields, testEditorDocuments = documents - javaDocuments,
            javaDraftDocuments = javaDocuments, captureDraftDiagnosticRanges = captureDraftDiagnosticRanges,
            testCompilerRead = MixedTestCompilerRead(documents),
            mainImageLease = mainImageLease, productionDependencies = productionDependencies,
        )
    }

    /** Keep saved MAIN dependencies alive for the lifetime of a read-only TEST edit proposal. */
    internal fun <T : Any> withTestDocumentEditAnalyzer(
        context: JavaBoundContext,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        documents: Set<Path>,
        javaDocuments: Set<Path>,
        useAnalyzer: ((ProjectSnapshot, SemanticCancellationToken) -> MixedKotlinReadResult) -> T,
    ): T {
        fun read(dependencies: KotlinDownstreamPublicTypeRename.ProductionDependencyArchives?): T =
            KotlinTestSourceReads.MainImageLease().use { lease ->
                useAnalyzer { candidate, token ->
                    analyzeDocumentEdit(
                        context, candidate, path, toolchain, token, documents, javaDocuments,
                        captureExternalJavaFields = true, mainImageLease = lease, productionDependencies = dependencies,
                    )
                }
            }
        return withTestProductionDependencies(context, path, toolchain, cancellation, ::read) ?: read(null)
    }

    fun analyzeTestKotlinNavigation(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        kind: KotlinDraftAssistKind,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeDeclaration: Boolean,
        includePropertyCallableReferences: Boolean,
        limit: Int,
    ): KotlinDraftAssistResult? {
        if (!isOwnedTestSource(context.snapshot, cursor.path)) return null
        val documents = overlay.documents.mapTo(linkedSetOf()) { it.path }
        val javaDocuments = context.snapshot.files.filter { it.languageId == "java" && it.path in documents }
            .mapTo(mutableSetOf()) { it.path }
        return KotlinDraftAssist.query(
            overlay, kind, cursor.path, cursor.range.start, limit, context.view.contextHash, cancellation,
            boundContext = context, toolchain = toolchain,
            analyze = { snapshot ->
                requireDraftContext(context, snapshot)
                analyzeSnapshot(context, snapshot, cursor.path, toolchain, cancellation,
                    captureReferenceBinaries = false, propertyNavigation = true, definitionCursor = cursor,
                    cursorProbe = KotlinCompilerCursorProbe(cursor, objectAliasNavigation = true),
                    testEditorDocuments = documents - javaDocuments, javaDraftDocuments = javaDocuments,
                    testCompilerRead = MixedTestCompilerRead(documents),
                )
            },
            includeDeclaration = includeDeclaration,
            includePropertyCallableReferences = includePropertyCallableReferences,
            includeJavaDrafts = true,
        )
    }

    fun analyzeStructuralNavigation(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        documents: Set<Path>,
        mode: KotlinCompilerSavedNavigation,
        cursorProbe: KotlinCompilerCursorProbe?,
    ): MixedKotlinReadResult {
        requireDraftContext(context, snapshot)
        if (snapshot === context.snapshot && !isOwnedTestSource(snapshot, path)) {
            return analyze(context, path, toolchain, cancellation, captureReferenceBinaries = false,
                savedNavigation = mode, cursorProbe = cursorProbe)
        }
        val javaDocuments = context.snapshot.files.filter { it.languageId == "java" && it.path in documents }
            .mapTo(mutableSetOf()) { it.path }
        return analyzeSnapshot(context, snapshot, path, toolchain, cancellation, captureReferenceBinaries = false,
            testEditorDocuments = documents - javaDocuments, javaDraftDocuments = javaDocuments,
            testCompilerRead = MixedTestCompilerRead(documents), savedNavigation = mode, cursorProbe = cursorProbe,
        )
    }

    fun analyzeDocumentOutline(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        documents: Set<Path>,
        cursorProbe: KotlinCompilerCursorProbe? = null,
        includeParameterHints: Boolean = false,
        parameterHintLines: IntRange? = null,
        compiledSymbols: ((Path, KotlinCompilerDiagnosticsResult.Available) -> Unit)? = null,
    ): MixedKotlinReadResult {
        requireDraftContext(context, snapshot)
        val javaDocuments = context.snapshot.files.filter { it.languageId == "java" && it.path in documents }
            .mapTo(mutableSetOf()) { it.path }
        return analyzeSnapshot(context, snapshot, path, toolchain, cancellation, captureReferenceBinaries = false,
            testEditorDocuments = documents - javaDocuments, sourceOutline = true, cursorProbe = cursorProbe,
            javaDraftDocuments = javaDocuments,
            testCompilerRead = MixedTestCompilerRead(documents),
            includeParameterHints = includeParameterHints, parameterHintLines = parameterHintLines,
            compiledSymbols = compiledSymbols,
        )
    }


    fun analyzeJavaOverlayExpressionType(
        context: JavaBoundContext,
        overlay: ImmutableEditorOverlay,
        probe: KotlinCompilerCursorProbe,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult {
        val path = probe.location.path
        val snapshot = KotlinJvmBuildModelIntegration.attach(overlay.providerSnapshot, toolchain)
        val scopeRefusal = MixedKotlinReadResult.Refused(
            "kotlin.draftSourceSetScopeUnavailable", "The captured sources must belong to the selected evaluated Kotlin and Java MAIN",
        )
        return try {
            if (isOwnedTestSource(snapshot, path)) {
                val query = TestLocalJavaNavigation(probe.location, overlay, references = false, includeDeclaration = false,
                    limit = 1, expressionType = true)
                analyzeSnapshot(context, snapshot, path, toolchain, cancellation, captureReferenceBinaries = false,
                    sourceOutline = true, cursorProbe = probe, testLocalJavaNavigation = query)
            } else {
                KotlinDownstreamPublicTypeRename.withProductionLocalJavaNavigation(
                    context, snapshot, path, overlay.documents.map { it.path }.toSet(), toolchain, cancellation, probe,
                ) { view, compiler, analysis, javaHash ->
                    javaOverlayExpressionType(view, compiler, analysis, javaHash, MixedKotlinJavaEvidence.DRAFT_SOURCE_CLASSES)
                } ?: scopeRefusal
            }
        } catch (failure: JavaContextAuthorityException) {
            if (failure.code !in setOf("intelligence.cancelled", "kotlin.mixedJavaBinaryAmbiguous")) throw failure
            MixedKotlinReadResult.Refused(failure.code, failure.message.orEmpty())
        } catch (_: JdtJavaAnalysisCancelledException) {
            cancelled()
        }
    }

    internal fun javaOverlayExpressionType(
        view: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        analysis: JdtJavaSemanticAnalysisResult,
        javaHash: String,
        evidence: MixedKotlinJavaEvidence,
        testMainClasses: Set<String>? = null,
    ): MixedKotlinReadResult.Available {
        val javaPaths = view.files.filter { it.languageId == "java" }.mapTo(mutableSetOf()) { it.path }
        val java = compiler.typeDefinitionBinaryOwner?.let { owner ->
            val identity = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
            analysis.symbols.singleOrNull { it.path in javaPaths && isBoundJavaType(it, identity) }
        }
        return MixedKotlinReadResult.Available(compiler, javaPaths, javaHash, evidence, testMainClasses = testMainClasses,
            expressionTypeDefinition = java?.let {
                KotlinExpressionTypeDeclaration(SourceLocation(it.path, it.sourceRange), it.simpleName, "java")
            })
    }

    fun analyzeDraftDiagnostics(
        context: JavaBoundContext,
        draft: ProjectSnapshot,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        documents: Set<Path>,
    ): MixedKotlinReadResult {
        requireDraftContext(context, draft)
        val javaDocuments = context.snapshot.files.asSequence()
            .filter { it.languageId == "java" && it.path in documents }.map { it.path }.toSet()
        val refusal = draftScopeRefusal(context.snapshot, path, documents - javaDocuments)
        if (refusal != null) {
            if (javaDocuments.isEmpty()) {
                KotlinDownstreamPublicTypeRename.draftDiagnostics(context, draft, path, documents, toolchain, cancellation)
                    ?.let { return it }
            }
            return KotlinDownstreamPublicTypeRename.workspaceDependencyDiagnostics(
                context, draft, path, documents, toolchain, cancellation,
            ) ?: refusal
        }
        return KotlinDownstreamPublicTypeRename.workspaceDependencyDiagnostics(
            context, draft, path, documents, toolchain, cancellation,
        ) ?: analyzeSnapshot(context, draft, path, toolchain, cancellation, captureReferenceBinaries = false,
            testEditorDocuments = documents - javaDocuments, captureDraftDiagnosticRanges = true,
            javaDraftDocuments = javaDocuments, includeSavedJavaDependencies = true, testCompilerRead = MixedTestCompilerRead(documents, allowSourceDiagnosticErrors = true))
    }

    /** Share the verified MAIN image across compiler probes within one TEST request. */
    fun <T : Any> withDraftProbeAnalyzer(
        context: JavaBoundContext,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        editorDocuments: Set<Path>,
        captureImportScope: Boolean,
        javaImportMember: KotlinJavaImportQuery?,
        testMainPropertyImport: KotlinPropertyImportQuery?,
        savedNavigation: KotlinCompilerSavedNavigation?,
        cursorProbe: KotlinCompilerCursorProbe?,
        signatureFocus: SourcePosition?,
        includeTestJavaSources: Boolean,
        useAnalyzer: (analyze: (ProjectSnapshot) -> MixedKotlinReadResult,
            analyzeClean: (ProjectSnapshot) -> MixedKotlinReadResult) -> T,
    ): T {
        val javaDocuments = context.snapshot.files.asSequence()
            .filter { it.languageId == "java" && it.path in editorDocuments }.map { it.path }.toSet()
        val mixedImport = captureImportScope && javaDocuments.isNotEmpty()
        val saved = context.snapshot
        val mixedTest = includeTestJavaSources && isOwnedTestSource(saved, path)
        val javaImage = if (mixedImport || mixedTest) JavaEphemeralCompiler.ClassImageLease() else null
        val testCompilerRead = if (mixedTest) MixedTestCompilerRead(editorDocuments, javaImage = javaImage) else null
        fun read(dependencies: KotlinDownstreamPublicTypeRename.ProductionDependencyArchives?): T =
            KotlinTestSourceReads.MainImageLease().use { lease ->
                javaImage.use {
                    fun analyze(draft: ProjectSnapshot, requireErrorEvidence: Boolean): MixedKotlinReadResult {
                        requireDraftContext(context, draft)
                        return analyzeSnapshot(context, draft, path, toolchain, cancellation, captureReferenceBinaries = false,
                            captureImportScope = captureImportScope, testEditorDocuments = editorDocuments - javaDocuments,
                            captureDraftDiagnosticRanges = mixedImport,
                            savedNavigation = savedNavigation, mainImageLease = lease, cursorProbe = cursorProbe,
                            signatureFocus = signatureFocus,
                            javaDraftDocuments = javaDocuments, javaImageLease = javaImage, javaImportMember = javaImportMember,
                            testMainPropertyImport = testMainPropertyImport,
                            testCompilerRead = testCompilerRead?.copy(requireErrorEvidence = requireErrorEvidence),
                            productionDependencies = dependencies)
                    }
                    useAnalyzer({ analyze(it, true) }, { analyze(it, false) })
                }
            }
        return if (testCompilerRead == null) read(null)
        else withTestProductionDependencies(context, path, toolchain, cancellation, ::read) ?: read(null)
    }

    private fun <T : Any> withTestProductionDependencies(
        context: JavaBoundContext,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        read: (KotlinDownstreamPublicTypeRename.ProductionDependencyArchives) -> T,
    ): T? {
        val saved = context.snapshot
        val owner = saved.owningBuildSourceRoots(path).singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.modelStatus == BuildModelStatus.AVAILABLE && !it.generated
        } ?: return null
        val model = saved.buildModels.singleOrNull { it.providerId == owner.module.attributes["baseModelProvider"] }
            ?: return null
        val module = model.modules.singleOrNull { it.id == owner.module.attributes["baseModuleId"] } ?: return null
        return KotlinDownstreamPublicTypeRename.withProductionDependencies(
            context, model, module, toolchain, cancellation, consume = read,
        )
    }

    private fun requireDraftContext(context: JavaBoundContext, draft: ProjectSnapshot) {
        val saved = context.snapshot
        require(draft.workspace == saved.workspace && draft.buildModels == saved.buildModels &&
            draft.classpathEvidence == saved.classpathEvidence) { "Draft must preserve the bound project context" }
    }

    private fun analyzeSnapshot(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureReferenceBinaries: Boolean,
        captureLocalVariables: Boolean = false,
        captureExternalJavaFields: Boolean = false,
        captureImportScope: Boolean = false,
        testEditorDocuments: Set<Path>? = null,
        savedNavigation: KotlinCompilerSavedNavigation? = null,
        upstreamCursor: SourceLocation? = null,
        captureInitializerExpressions: Boolean = false,
        captureDraftDiagnosticRanges: Boolean = false,
        mainImageLease: KotlinTestSourceReads.MainImageLease? = null,
        allowVerifiedJavaTestOutputs: Boolean = false,
        propertyNavigation: Boolean = false,
        javaDependencyNavigation: Boolean = false,
        cursorProbe: KotlinCompilerCursorProbe? = null,
        javaDraftDocuments: Set<Path> = emptySet(),
        javaImageLease: JavaEphemeralCompiler.ClassImageLease? = null,
        includeSavedJavaDependencies: Boolean = false,
        javaImportMember: KotlinJavaImportQuery? = null,
        testMainPropertyImport: KotlinPropertyImportQuery? = null,
        captureOrdinaryCommentRanges: Boolean = false,
        captureTypeAliasBindings: Boolean = false,
        definitionCursor: SourceLocation? = null,
        productionDependencies: KotlinDownstreamPublicTypeRename.ProductionDependencyArchives? = null,
        testLocalJavaNavigation: TestLocalJavaNavigation? = null,
        testCompilerRead: MixedTestCompilerRead? = null,
        testClassfileConsumer: ((Path, KotlinCompilerDiagnosticsResult.Available) -> Unit)? = null,
        sourceOutline: Boolean = false,
        compiledSymbols: ((Path, KotlinCompilerDiagnosticsResult.Available) -> Unit)? = null,
        allowFunctionTypeAliases: Boolean = false,
        includeParameterHints: Boolean = false,
        parameterHintLines: IntRange? = null,
        signatureFocus: SourcePosition? = null,
    ): MixedKotlinReadResult {
        if (cancellation.isCancellationRequested()) return cancelled()
        val kotlinOwner = snapshot.owningBuildSourceRoots(path).singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID &&
                it.modelStatus == BuildModelStatus.AVAILABLE && !it.generated
        } ?: return unavailable("The selected Kotlin source has no unique qualified JVM source-set owner")
        if (!path.toString().endsWith(".kt") || snapshot.files.none { it.path == path && it.languageId == "kotlin" }) {
            return unavailable("Mixed JVM reads require a saved Kotlin source")
        }
        val provider = kotlinOwner.module.attributes["baseModelProvider"]
            ?.takeIf { it in setOf("gradle-effective-v1", "maven-effective-v1") }
            ?: return unavailable("Mixed JVM reads require an evaluated Gradle or effective Maven context")
        val model = snapshot.buildModels.singleOrNull { it.providerId == provider && it.status == BuildModelStatus.AVAILABLE }
            ?: return unavailable("The base JVM build model is unavailable")
        val module = model.modules.singleOrNull { it.id == kotlinOwner.module.attributes["baseModuleId"] }
            ?: return unavailable("The selected Kotlin source has no base JVM module")
        val sourceSet = module.sourceSets.singleOrNull { it.id == kotlinOwner.sourceSet.id }
            ?: return unavailable("The selected Kotlin source has no base JVM source set")
        val testRead = isTestSourceSet(provider, sourceSet)
        if (testRead && javaDraftDocuments.isNotEmpty() && testCompilerRead == null) return MixedKotlinReadResult.Refused(
            "kotlin.testDraftScopeUnavailable", "Captured Java buffers require the owning production source set",
        )
        if (testRead && upstreamCursor != null) return MixedKotlinReadResult.Refused(
            KotlinUpstreamJavaDefinition.NOT_APPLICABLE, "Upstream definition applies to MAIN",
        )
        if (testRead && snapshot !== context.snapshot && testEditorDocuments == null && testLocalJavaNavigation == null) {
            return unavailable("This Kotlin query requires a qualified MAIN source set")
        }
        val localDraftScopeRefusal = testEditorDocuments?.let { draftScopeRefusal(context.snapshot, path, it) }
        val admitDependencyDrafts = localDraftScopeRefusal != null && !testRead && sourceOutline &&
            cursorProbe?.typeDefinition == true && productionDependencies == null
        if (localDraftScopeRefusal != null && !admitDependencyDrafts) return localDraftScopeRefusal
        val expectedKind = if (testRead) SourceSetKind.TEST else SourceSetKind.MAIN
        val javaSet = when {
            sourceSet.kind == expectedKind -> sourceSet
            provider == "maven-effective-v1" && sourceSet.kind == SourceSetKind.CUSTOM &&
                sourceSet.attributes["visibility"] == (if (testRead) "test" else "main") -> module.sourceSets.singleOrNull {
                    it.kind == expectedKind && it.outputDirectories.isNotEmpty() &&
                        it.outputDirectories.toSet() == sourceSet.outputDirectories.toSet()
                }
            else -> null
        } ?: return unavailable("Mixed JVM reads require qualified Kotlin and Java source sets with the same owned compiler outputs")
        val environment = context.view.environments[JavaEffectiveProjectContextProvider.key(provider, module.id, javaSet.id)]
            ?: return unavailable("The selected Kotlin source has no bound Java compiler environment")
        val kotlinEnvironment = context.view.environments[JavaEffectiveProjectContextProvider.key(provider, module.id, sourceSet.id)]
            ?: return unavailable("The selected Kotlin source has no bound Kotlin compiler classpath")
        if (environment.sourceLevel !in 8..21 || environment.sourceLevel != kotlinEnvironment.sourceLevel ||
            context.view.sdk.none { it.platformHome == toolchain.jdkHome }) {
            return unavailable("The Java compiler environment is incompatible with the Kotlin toolchain")
        }

        val compiler = KotlinCompilerDiagnostics(toolchain, captureLocalVariables, captureExternalJavaFields).let { base ->
            val sourceCompiler = when {
                sourceOutline -> base.withSourceOutline()
                javaDependencyNavigation -> base.withJavaDependencyNavigation()
                else -> base
            }
            val diagnosticCompiler = if (captureDraftDiagnosticRanges) sourceCompiler.withDraftDiagnosticRanges() else sourceCompiler
            val configured = if (captureInitializerExpressions) diagnosticCompiler.withInitializerExpressions() else diagnosticCompiler
            val navigation = when {
                includeParameterHints -> configured.withDocumentSignatures(path, hintsOnly = true, hintLines = parameterHintLines)
                savedNavigation == KotlinCompilerSavedNavigation.SIGNATURE_HELP ->
                    configured.withDocumentSignatures(path, focus = signatureFocus)
                savedNavigation != null -> configured.withSavedNavigation(savedNavigation)
                else -> configured
            }
            val properties = if (propertyNavigation) navigation.withPropertyNavigation() else navigation
            val imports = if (captureImportScope) properties.withImportBindings().withDraftDiagnosticRanges() else properties
            val fields = if (javaImportMember?.kind == JdtJavaJvmIdentityKind.FIELD) {
                imports.withExternalJavaFieldBindings()
            } else imports
            val syntax = if (captureOrdinaryCommentRanges) fields.withOrdinaryCommentRanges() else fields
            val aliasBindings = if (captureTypeAliasBindings) syntax.withTypeAliasBindings() else syntax
            val callable = if (allowFunctionTypeAliases) aliasBindings.withFunctionTypeAliases() else aliasBindings
            cursorProbe?.let(callable::withCursorProbe) ?: callable
        }.withCancellation(cancellation).let {
            if (productionDependencies == null) it else it.withEphemeralClasspath(productionDependencies.archives)
        }
        if (testRead) {
            val compilerRead = testCompilerRead ?: if (testLocalJavaNavigation == null && propertyNavigation && definitionCursor != null) {
                MixedTestCompilerRead(testEditorDocuments.orEmpty())
            } else null
            fun analyzeTest(dependencies: KotlinDownstreamPublicTypeRename.ProductionDependencyArchives? = null) =
                KotlinTestSourceReads.analyze(
                    context, model, module, sourceSet, javaSet, kotlinOwner.sourceSet.sourceRoots,
                    kotlinEnvironment, toolchain, cancellation, snapshot, captureImportScope, compiler, mainImageLease,
                    allowVerifiedJavaTestOutputs, javaImportMember, testMainPropertyImport, definitionCursor, dependencies,
                    testLocalJavaNavigation, compilerRead, path, testClassfileConsumer,
                )
            if (productionDependencies != null) return analyzeTest(productionDependencies)
            if ((definitionCursor != null || testLocalJavaNavigation != null || testCompilerRead != null) &&
                mainImageLease == null
            ) {
                KotlinDownstreamPublicTypeRename.withProductionDependencies(
                    context, model, module, toolchain, cancellation, captureExpressionTypes = cursorProbe?.typeDefinition == true,
                ) { dependencies ->
                    val analysis = analyzeTest(dependencies)
                    if (cursorProbe?.typeDefinition != true) return@withProductionDependencies analysis
                    val visibleOutputs = (environment.classpathEntries + kotlinEnvironment.classpathEntries)
                        .map { snapshot.workspace.root.resolve(it).normalize() }.toSet()
                    KotlinDownstreamPublicTypeRename.expressionTypeDefinition(
                        dependencies, visibleOutputs, emptySet(), analysis, javaOnly = true,
                    )
                }?.let { return it }
            }
            return analyzeTest()
        }

        val compileScopes = setOf(DependencyScope.COMPILE, DependencyScope.PROVIDED, DependencyScope.SYSTEM)
        val declaredUpstream = (sourceSet.moduleDependencies + javaSet.moduleDependencies)
            .filter { it.scope in compileScopes && it.targetModuleId != module.id }.map { it.targetModuleId }.toSet()
        val savedDependencyImagesAllowed = snapshot === context.snapshot || sourceOutline && cursorProbe?.typeDefinition == true
        val dependencyDocuments = if (admitDependencyDrafts) testEditorDocuments.orEmpty().filterTo(linkedSetOf()) { document ->
            draftScopeRefusal(context.snapshot, path, setOf(path, document)) != null
        } else emptySet()
        if ((captureReferenceBinaries || sourceOutline) && savedDependencyImagesAllowed && productionDependencies == null &&
            declaredUpstream.isNotEmpty()
        ) {
            KotlinDownstreamPublicTypeRename.withProductionDependencies(
                context, model, module, toolchain, cancellation,
                captureExpressionTypes = cursorProbe?.typeDefinition == true,
                expressionDraft = snapshot.takeIf { dependencyDocuments.isNotEmpty() },
                capturedDependencyDocuments = dependencyDocuments,
            ) { dependencies ->
                val analysis = analyzeSnapshot(context, snapshot, path, toolchain, cancellation, captureReferenceBinaries,
                    captureLocalVariables, captureExternalJavaFields, captureImportScope, testEditorDocuments?.minus(dependencyDocuments),
                    savedNavigation, upstreamCursor, captureInitializerExpressions, captureDraftDiagnosticRanges,
                    mainImageLease, allowVerifiedJavaTestOutputs, propertyNavigation, javaDependencyNavigation,
                    cursorProbe, javaDraftDocuments, javaImageLease, includeSavedJavaDependencies, javaImportMember,
                    testMainPropertyImport, captureOrdinaryCommentRanges, captureTypeAliasBindings, definitionCursor,
                    productionDependencies = dependencies, sourceOutline = sourceOutline, compiledSymbols = compiledSymbols)
                if (cursorProbe?.typeDefinition != true) return@withProductionDependencies analysis
                val visibleOutputs = (environment.classpathEntries + kotlinEnvironment.classpathEntries)
                    .map { snapshot.workspace.root.resolve(it).normalize() }.toSet()
                KotlinDownstreamPublicTypeRename.expressionTypeDefinition(
                    dependencies, visibleOutputs, dependencyDocuments, analysis,
                )
            }?.let { return it }
            if (sourceOutline && localDraftScopeRefusal == null)
                return unavailable("The outline requires verified workspace dependency classes")
        }
        if (localDraftScopeRefusal != null) return localDraftScopeRefusal
        if (upstreamCursor != null && declaredUpstream.isEmpty()) {
            return MixedKotlinReadResult.Refused(KotlinUpstreamJavaDefinition.NOT_APPLICABLE, "No declared upstream compile module")
        }
        val dependencyDiagnostics = includeSavedJavaDependencies && declaredUpstream.isNotEmpty()
        val evaluatedUpstream = upstreamCursor != null || dependencyDiagnostics
        val workspace = snapshot.workspace.root
        val mavenVisible = if (evaluatedUpstream && provider == "maven-effective-v1") {
            KotlinUpstreamJavaDefinition.mavenCompileModules(model, module, javaSet) + declaredUpstream
        } else emptySet()
        fun visibleInCompileScope(dependency: BuildModule, set: BuildSourceSet, env: JavaBuildSourceSetContext): Boolean {
            val outputs = set.outputDirectories +
                listOfNotNull(dependency.attributes["gradle.mainArtifact"]?.takeIf(String::isNotBlank)?.let(Path::of))
            val ownedOutputs = outputs.map { workspace.resolve(it).normalize() }.toSet()
            val observed = env.compileClasspath.filter { workspace.resolve(it.path).normalize() in ownedOutputs }
            if (provider == "maven-effective-v1" && dependency.id !in mavenVisible) return false
            if (observed.isNotEmpty()) return observed.any {
                it.moduleId == dependency.id && it.dependencyScope in compileScopes && it.artifact == null
            }
            return provider == "maven-effective-v1" && env.sourceRoots.containsAll(set.sourceRoots)
        }
        val upstream = if (captureImportScope || evaluatedUpstream) model.modules.asSequence()
            .filter { it.id != module.id }
            .flatMap { dependency -> dependency.sourceSets.asSequence().filter { it.kind == SourceSetKind.MAIN }
                .map { dependency to it } }
            .filter { (dependency, set) ->
                set.sourceRoots.any { it in environment.sourceRoots && it in kotlinEnvironment.sourceRoots } &&
                    (!evaluatedUpstream || visibleInCompileScope(dependency, set, environment) &&
                        visibleInCompileScope(dependency, set, kotlinEnvironment))
            }
            .toList() else emptyList()
        val upstreamIds = upstream.map { it.first.id }.toSet()
        if (evaluatedUpstream &&
            (upstream.isEmpty() || !upstreamIds.containsAll(declaredUpstream) || upstream.size != upstreamIds.size)
        ) {
            if (dependencyDiagnostics) return dependencyDiagnosticsUnavailable()
            return MixedKotlinReadResult.Refused("kotlin.upstreamDefinitionUnavailable",
                "Upstream definition requires qualified Java workspace dependencies in the evaluated compile source scope")
        }
        if ((dependencyDiagnostics || upstreamCursor != null && snapshot !== context.snapshot) && snapshot.buildModels.any { kotlin ->
                kotlin.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && kotlin.modules.any { peer ->
                    peer.attributes["baseModelProvider"] == provider && peer.attributes["baseModuleId"] in upstreamIds &&
                        peer.sourceSets.any { it.kind == SourceSetKind.MAIN || it.attributes["visibility"] == "main" }
                }
            }
        ) {
            if (dependencyDiagnostics) return dependencyDiagnosticsUnavailable()
            return unavailable("Draft navigation requires Java-only upstream MAIN dependencies")
        }
        if (captureImportScope && sourceSet.moduleDependencies.any {
                it.scope in setOf(DependencyScope.COMPILE, DependencyScope.PROVIDED, DependencyScope.SYSTEM) &&
                    it.targetModuleId != module.id && it.targetModuleId !in upstreamIds
            }
        ) return unavailable("Import analysis could not project every modeled compile dependency to workspace sources")
        val upstreamRoots = upstream.flatMap { it.second.sourceRoots }
            .filter { it in environment.sourceRoots && it in kotlinEnvironment.sourceRoots }
        val upstreamPaths = snapshot.files.filter { file -> upstreamRoots.any(file.path::startsWith) }
        if (upstreamPaths.any { it.languageId == "kotlin" || it.path.fileName.toString() == "module-info.java" } ||
            upstream.any { (dependency, set) ->
                context.view.environments[JavaEffectiveProjectContextProvider.key(provider, dependency.id, set.id)]?.sourceLevel != environment.sourceLevel
            }
        ) {
            if (dependencyDiagnostics) return dependencyDiagnosticsUnavailable()
            return unavailable("Import analysis requires visible Java-only upstream main source sets with the same source level")
        }
        val javaRoots = javaSet.sourceRoots + upstreamRoots
        val javaSources = snapshot.files.filter { file ->
            file.languageId == "java" && javaRoots.any(file.path::startsWith) &&
                environment.sourceRoots.any(file.path::startsWith)
        }
        val kotlinSources = snapshot.files.filter { file ->
            file.languageId == "kotlin" && file.path.toString().endsWith(".kt") &&
                kotlinOwner.sourceSet.sourceRoots.any(file.path::startsWith)
        }
        if (javaDraftDocuments.any { path ->
                javaSet.sourceRoots.none(path::startsWith) || javaSources.none { it.path == path }
            }
        ) {
            return MixedKotlinReadResult.Refused("kotlin.draftSourceSetScopeUnavailable",
                "Captured Java files must belong to the evaluated production source set of the selected Kotlin draft")
        }
        val generatedRoots = javaSet.generatedSourceRoots + sourceSet.generatedSourceRoots + upstream.flatMap { it.second.generatedSourceRoots }
        if ((javaSources + kotlinSources).any { file -> generatedRoots.any(file.path::startsWith) }) {
            return unavailable("Bound Kotlin reads require non-generated sources")
        }

        val ownOutputs = sourceSet.outputDirectories.map { workspace.resolve(it).normalize() }.toSet()
        val upstreamOutputs = upstream.flatMap { (dependency, set) ->
            set.outputDirectories + listOfNotNull(dependency.attributes["gradle.mainArtifact"]?.takeIf(String::isNotBlank)?.let(Path::of))
        }.map { workspace.resolve(it).normalize() }.toSet()
        val ownJavaOutputs = javaSet.outputDirectories.map { workspace.resolve(it).normalize() }.toSet()
        val dependencyOutputs = productionDependencies?.replacedOutputs.orEmpty()
        val dependencyArchives = productionDependencies?.archives.orEmpty()
        val expressionTypeNavigation = cursorProbe?.typeDefinition == true
        val replacedOutputs = ownOutputs + upstreamOutputs + dependencyOutputs +
            if (captureImportScope || productionDependencies != null || expressionTypeNavigation) ownJavaOutputs else emptySet()
        val compilerSet = sourceSet.copy(
            classpathEntries = kotlinEnvironment.classpathEntries.filterNot { workspace.resolve(it).normalize() in replacedOutputs },
            // The evaluated classpath and admitted source roots carry the compiler inputs.
            // The synthetic single-module snapshot cannot retain edges to omitted modules.
            moduleDependencies = sourceSet.moduleDependencies.filter { it.targetModuleId == module.id },
        )
        if (compilerSet.classpathEntries.size > 128) return unavailable("The Kotlin compiler classpath exceeds the read limit")
        val replacedJavaOutputs = if (savedNavigation != null || evaluatedUpstream || javaDraftDocuments.isNotEmpty() ||
            captureImportScope || productionDependencies != null || expressionTypeNavigation
        ) {
            replacedOutputs + ownJavaOutputs
        } else upstreamOutputs
        val javaClasspath = environment.classpathEntries.filterNot { workspace.resolve(it).normalize() in replacedJavaOutputs }
        if (evaluatedUpstream && (javaClasspath + compilerSet.classpathEntries).any {
                workspace.resolve(it).normalize().startsWith(workspace)
            }
        ) {
            if (dependencyDiagnostics) return dependencyDiagnosticsUnavailable()
            return unavailable("The upstream compile projection contains an unqualified workspace binary input")
        }
        if (productionDependencies != null &&
            (javaClasspath + compilerSet.classpathEntries).any { workspace.resolve(it).normalize().startsWith(workspace) }
        ) return unavailable("The production compile classpath contains an unqualified workspace input")
        if (dependencyArchives.any { hasJavaClassCollision(it, javaClasspath + compilerSet.classpathEntries, workspace) }) {
            return ambiguousJavaBinary()
        }
        val javaModule = Module(module.id, workspace.resolve(module.root), javaRoots, javaClasspath + dependencyArchives,
            languageSettings = mapOf("java.sourceLevel" to environment.sourceLevel.toString()))
        val importScope = if (captureImportScope) {
            val standardLibrary = compiler.semanticStandardLibrary()
                ?: return unavailable("Import analysis requires the compiler's attested Kotlin standard library")
            KotlinImportCompileScope(
                javaSources.map { it.path }.toSet(), kotlinSources.map { it.path }.toSet(),
                compilerSet.classpathEntries + listOf(standardLibrary),
            )
        } else null
        val captureJavaImportTypes = captureImportScope && javaDraftDocuments.isNotEmpty()
        var capturedJavaTypes: Map<String, Boolean>? = null
        var javaStaticMembers: Map<String, Set<JdtJavaJvmIdentity>>? = null
        fun collectJavaImportTypes(jar: Path) {
            if (captureJavaImportTypes) capturedJavaTypes = KotlinImportCatalog.topLevelClassVisibility(listOf(jar), cancellation)
            javaStaticMembers = KotlinImportCatalog.javaStaticMembers(listOf(jar), javaImportMember, cancellation)
        }
        fun provedImportScope() = importScope?.let { scope ->
            if (captureJavaImportTypes && capturedJavaTypes == null ||
                javaImportMember != null && javaStaticMembers == null
            ) null else scope.copy(capturedJavaTypes = capturedJavaTypes, javaStaticMembers = javaStaticMembers.orEmpty())
        }
        val scoped = snapshot.copy(
            files = javaSources + kotlinSources, modules = listOf(javaModule),
            buildModels = listOf(model.copy(modules = listOf(module.copy(sourceSets = listOf(compilerSet))))),
        )
        val kotlinSnapshot = KotlinJvmBuildModelIntegration.attach(scoped, toolchain)
        val evaluatedModuleName = if (provider == "gradle-effective-v1") {
            sourceSet.attributes["kotlin.moduleName"]
        } else module.attributes["java.maven.artifactId"]
        val referenceModuleName = evaluatedModuleName?.takeIf {
            captureReferenceBinaries && it.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}"))
        }
        var kotlinBinaries: KotlinReferenceBinaries? = null
        var testReferenceEvidence: KotlinTestReferenceEvidence? = null
        fun compileKotlin(javaClasspath: List<Path>): KotlinCompilerDiagnosticsResult {
            if (compiledSymbols != null) {
                return compiler.analyzeWithCompiledSymbolOutput(kotlinSnapshot, javaClasspath, compiledSymbols)
            }
            if (referenceModuleName == null) {
                if (captureImportScope) return compiler.analyzeWithNamedDiagnostics(kotlinSnapshot, javaClasspath)
                return if (javaClasspath.isEmpty()) compiler.analyze(kotlinSnapshot)
                    else compiler.analyzeWithAdditionalClasspath(kotlinSnapshot, javaClasspath)
            }
            var compiledBinaries: KotlinReferenceBinaries? = null
            var compiledTests: KotlinTestReferenceEvidence? = null
            val result = compiler.analyzeWithAdditionalClasspathAndCompiledOutput(
                kotlinSnapshot, javaClasspath, referenceModuleName,
            ) { output ->
                val kotlinOutput = sourceSet.attributes["kotlin.outputDirectory"]
                val ownedOutputs = sourceSet.outputDirectories
                    .filter { provider == "maven-effective-v1" || org.refactorkit.core.ProtocolPath.serialize(it) == kotlinOutput }
                    .map { workspace.resolve(it).normalize() }.toSet()
                val mainArtifact = module.attributes["gradle.mainArtifact"]?.takeIf(String::isNotBlank)
                    ?.let { workspace.resolve(it).normalize() }?.takeIf { it.startsWith(workspace) }
                compiledBinaries = KotlinReferenceBinaries(
                    provider, module.id, ownedOutputs, mainArtifact, MixedKotlinReferences.fingerprints(output),
                )
                compiledTests = KotlinTestSourceReads.references(
                    context, model, module, output, javaClasspath, toolchain, cancellation, productionDependencies,
                )
            }
            if (result is KotlinCompilerDiagnosticsResult.Available && result.symbolFailure == null &&
                result.diagnostics.none { it.severity == Diagnostic.Severity.ERROR }
            ) {
                kotlinBinaries = compiledBinaries
                testReferenceEvidence = compiledTests
            }
            return result
        }
        if (javaSources.isEmpty()) {
            val visibleRoots = environment.sourceRoots + kotlinEnvironment.sourceRoots
            val visibleJava = snapshot.files.any { file ->
                file.languageId == "java" && visibleRoots.any(file.path::startsWith)
            }
            val workspaceInputs = compilerSet.classpathEntries.any { workspace.resolve(it).normalize().startsWith(workspace) }
            if (visibleJava && productionDependencies == null || workspaceInputs) {
                return unavailable("The selected source set has Java or workspace inputs without owned Java compilation evidence")
            }
            val result = compileKotlin(emptyList())
            if (cancellation.isCancellationRequested()) return cancelled()
            if (result.attestation.snapshotHash != kotlinSnapshot.hash) {
                return unavailable("The Kotlin compiler returned no scope-bound evidence")
            }
            return MixedKotlinReadResult.Available(
                result, emptySet(), null, MixedKotlinJavaEvidence.NO_JAVA_SOURCES, kotlinBinaries, importScope,
                testReferenceEvidence = testReferenceEvidence,
            )
        }
        val binaryClasspath = compilerSet.classpathEntries + dependencyArchives
        val visibleUpstreamOutputs = kotlinEnvironment.classpathEntries.map { workspace.resolve(it).normalize() }
            .filter { it in upstreamOutputs }.distinct()
        val upstreamSourcePaths = upstreamPaths.filter { it.languageId == "java" }.map { it.path }.toSet()
        val localJavaPaths = javaSources.map { it.path }.toSet() - upstreamSourcePaths
        fun prove(kotlin: KotlinCompilerDiagnosticsResult, javaJar: Path): KotlinUpstreamDefinition? =
            upstreamCursor?.let {
                val proof = KotlinUpstreamJavaDefinition.prove(context, it, kotlin, javaJar,
                    upstreamSourcePaths, localJavaPaths, visibleUpstreamOutputs)
                if (proof is KotlinUpstreamDefinition.Available) {
                    val (owner, ownerSourceSet) = upstream.singleOrNull { (_, set) ->
                        set.sourceRoots.any(proof.location.path::startsWith)
                    } ?: return@let KotlinUpstreamDefinition.Refused(
                        "kotlin.upstreamDefinitionUnavailable", "The Java destination has no unique evaluated source owner",
                    )
                    proof.copy(mainDependencyScope = KotlinDownstreamMainReferenceScope(
                        provider, owner.id, ownerSourceSet.id, module.id, javaSet.id, sourceSet.id,
                    ))
                } else proof
            }
        var result: KotlinCompilerDiagnosticsResult? = null
        var upstreamProof: KotlinUpstreamDefinition? = null
        var binaryCollision = false
        val java = JavaEphemeralCompiler(cancellation = cancellation).compile(scoped, javaImageLease) { javaJar ->
            if (!cancellation.isCancellationRequested()) {
                binaryCollision = hasJavaClassCollision(javaJar, binaryClasspath, workspace)
                if (!binaryCollision) {
                    collectJavaImportTypes(javaJar)
                    val kotlin = compileKotlin(listOf(javaJar))
                    result = kotlin
                    upstreamProof = prove(kotlin, javaJar)
                }
            }
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        if (java is JavaEphemeralCompilationResult.Refused) {
            if (java.code == "jvm.javaCompilationFailed") {
                if (savedNavigation != null || upstreamCursor != null) {
                    return savedNavigationWithJavaSourceBootstrap(
                        scoped, kotlinSnapshot, compiler, binaryClasspath, cancellation,
                        upstream = upstreamCursor != null, prove = ::prove,
                    )
                }
                kotlinBeforeJava(scoped, kotlinSnapshot, compiler, ownOutputs, binaryClasspath, cancellation,
                    ::compileKotlin, captureReferenceBinaries || compiledSymbols != null, captureDraftDiagnosticRanges, ::collectJavaImportTypes,
                )?.let {
                    if (it !is MixedKotlinReadResult.Available) return it
                    if (it.javaOutputHash != null || javaDraftDocuments.isEmpty() && javaImportMember == null) {
                        return it.copy(
                            importScope = provedImportScope(), kotlinBinaries = kotlinBinaries, testReferenceEvidence = testReferenceEvidence,
                        )
                    }
                }
                if (captureDraftDiagnosticRanges && javaDraftDocuments.isNotEmpty() || javaImportMember != null) {
                    diagnosticsWhenKotlinPreventsJavaCompilation(context, scoped, kotlinSnapshot, path, compiler,
                        binaryClasspath, cancellation, ::compileKotlin, ::collectJavaImportTypes)
                        ?.let { result ->
                            return if (result is MixedKotlinReadResult.Available && captureImportScope)
                                result.copy(importScope = provedImportScope()) else result
                        }
                }
            }
            return MixedKotlinReadResult.Refused(java.code, java.message)
        }
        if (binaryCollision) return ambiguousJavaBinary(upstreamCursor != null)
        val captured = result?.takeIf { it.attestation.snapshotHash == kotlinSnapshot.hash }
            ?: return unavailable("The Kotlin compiler returned no scope-bound evidence")
        return MixedKotlinReadResult.Available(
            captured, javaSources.map { it.path }.toSet(), (java as JavaEphemeralCompilationResult.Available).outputHash,
            MixedKotlinJavaEvidence.SAVED_SOURCE_CLASSES, kotlinBinaries, provedImportScope(), upstreamProof,
            testReferenceEvidence = testReferenceEvidence,
        )
    }

    private fun dependencyDiagnosticsUnavailable() = MixedKotlinReadResult.Refused(
        "kotlin.javaDependencyDiagnosticsUnavailable",
        "Kotlin diagnostics require Java-only production dependencies with a verified compile source scope",
    )

    private fun savedNavigationWithJavaSourceBootstrap(
        snapshot: ProjectSnapshot,
        kotlinSnapshot: ProjectSnapshot,
        compiler: KotlinCompilerDiagnostics,
        kotlinClasspath: List<Path>,
        cancellation: SemanticCancellationToken,
        upstream: Boolean,
        prove: (KotlinCompilerDiagnosticsResult, Path) -> KotlinUpstreamDefinition?,
    ): MixedKotlinReadResult {
        val workspace = snapshot.workspace.root
        val javaSources = snapshot.files.filter { it.languageId == "java" }
        val javaClasspath = snapshot.modules.single().classpathEntries
        val compilerClasspath = javaClasspath + kotlinClasspath + listOfNotNull(compiler.semanticStandardLibrary())
        if (javaSources.size !in 1..256 || javaSources.any { it.path.fileName.toString() == "module-info.java" } ||
            compilerClasspath.any { workspace.resolve(it).normalize().startsWith(workspace) }
        ) return unavailable("Type navigation requires isolated Java and Kotlin sources from one evaluated main source set")
        var result: KotlinCompilerDiagnosticsResult? = null
        var binaryCollision = false
        var upstreamProof: KotlinUpstreamDefinition? = null
        val bootstrap = KotlinSavedJvmCompiler.bootstrapJava(
            compiler, kotlinSnapshot, snapshot, canCompile = { !cancellation.isCancellationRequested() },
            cancellation = cancellation,
        ) { javaJar ->
            if (!cancellation.isCancellationRequested()) {
                binaryCollision = hasJavaClassCollision(javaJar, compilerClasspath, workspace)
                if (!binaryCollision) {
                    val kotlin = compiler.analyzeWithAdditionalClasspath(kotlinSnapshot, listOf(javaJar))
                    result = kotlin
                    upstreamProof = prove(kotlin, javaJar)
                }
            }
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val kotlin = bootstrap.kotlin as? KotlinCompilerDiagnosticsResult.Available
            ?: return unavailable("The source-only Kotlin bootstrap compiler is unavailable")
        if (kotlin.attestation.snapshotHash != kotlinSnapshot.hash || kotlin.attestation.process == null) {
            return unavailable("The Kotlin bootstrap returned no scope-bound evidence")
        }
        if (kotlin.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) {
            return MixedKotlinReadResult.Available(kotlin, emptySet(), null, MixedKotlinJavaEvidence.KOTLIN_ERRORS_BEFORE_JAVA)
        }
        when (val java = bootstrap.java) {
            is JavaEphemeralCompilationResult.Refused -> return MixedKotlinReadResult.Refused(java.code, java.message)
            null -> return unavailable("The Kotlin bootstrap did not produce classes for the saved Java compiler")
            is JavaEphemeralCompilationResult.Available -> {
                if (binaryCollision) return ambiguousJavaBinary(upstream)
                val captured = result?.takeIf { it.attestation.snapshotHash == kotlinSnapshot.hash }
                    ?: return unavailable("The Kotlin compiler returned no scope-bound evidence")
                return MixedKotlinReadResult.Available(
                    captured, javaSources.map { it.path }.toSet(), java.outputHash, MixedKotlinJavaEvidence.SAVED_SOURCE_CLASSES,
                    upstreamDefinition = upstreamProof,
                )
            }
        }
    }

    internal fun diagnosticsWhenKotlinPreventsJavaCompilation(
        context: JavaBoundContext,
        scoped: ProjectSnapshot,
        draftKotlin: ProjectSnapshot,
        selected: Path,
        compiler: KotlinCompilerDiagnostics,
        kotlinClasspath: List<Path>,
        cancellation: SemanticCancellationToken,
        compileKotlin: (List<Path>) -> KotlinCompilerDiagnosticsResult,
        collectJavaImportTypes: (Path) -> Unit,
    ): MixedKotlinReadResult? {
        val workspace = scoped.workspace.root
        val module = scoped.modules.single()
        val javaPaths = scoped.files.filter { it.languageId == "java" }.map { it.path }
        if (javaPaths.size !in 1..256 || javaPaths.any { it.fileName.toString() == "module-info.java" } ||
            (module.classpathEntries + kotlinClasspath).any { workspace.resolve(it).normalize().startsWith(workspace) }
        ) return null

        fun selectedErrors(result: KotlinCompilerDiagnosticsResult): List<Diagnostic>? {
            val available = result as? KotlinCompilerDiagnosticsResult.Available ?: return null
            if (available.attestation.process == null || available.attestation.snapshotHash != draftKotlin.hash) return null
            return available.diagnostics.filter { it.severity == Diagnostic.Severity.ERROR }.takeIf { errors ->
                errors.isNotEmpty() && errors.all {
                    it.location?.path == selected && it.locationPrecision == DiagnosticLocationPrecision.EXACT_RANGE
                }
            }
        }
        // The draft must provide the same selected-file errors both with Java source symbols
        // and with Java classes compiled from that draft. A clean result still requires the ordinary bootstrap.
        val sourceView = compiler.analyzeWithJavaSourcesAndCompiledOutput(draftKotlin, javaPaths) {}
        if (cancellation.isCancellationRequested()) return cancelled()
        val errors = selectedErrors(sourceView) ?: return null

        val saved = context.snapshot.files.associateBy { it.path }
        val savedKotlin = draftKotlin.copy(files = draftKotlin.files.map { saved[it.path] ?: return null })
        var java: JavaEphemeralCompilationResult? = null
        var replay: KotlinCompilerDiagnosticsResult? = null
        var collision = false
        compiler.analyzeWithJavaSourcesAndCompiledOutput(savedKotlin, javaPaths) { savedKotlinOutput ->
            if (!cancellation.isCancellationRequested()) {
                val compileClasspath = module.classpathEntries +
                    listOfNotNull(compiler.semanticStandardLibrary(), savedKotlinOutput)
                val javaDraft = scoped.copy(modules = listOf(module.copy(classpathEntries = compileClasspath)))
                java = JavaEphemeralCompiler(cancellation = cancellation).compile(javaDraft) { javaJar ->
                    collision = hasJavaClassCollision(javaJar, kotlinClasspath, workspace)
                    if (!collision && !cancellation.isCancellationRequested()) {
                        collectJavaImportTypes(javaJar)
                        replay = compileKotlin(listOf(javaJar))
                    }
                }
            }
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        if (collision) return ambiguousJavaBinary()
        val checked = java as? JavaEphemeralCompilationResult.Available ?: return null
        val confirmed = replay ?: return null
        if (selectedErrors(confirmed) != errors) return null
        context.authority.requireCurrent()
        return MixedKotlinReadResult.Available(
            confirmed, javaPaths.toSet(), checked.outputHash, MixedKotlinJavaEvidence.CHECKED_JAVA_CONSUMER,
        )
    }

    private fun kotlinBeforeJava(
        snapshot: ProjectSnapshot,
        kotlinSnapshot: ProjectSnapshot,
        compiler: KotlinCompilerDiagnostics,
        ownOutputs: Set<Path>,
        kotlinClasspath: List<Path>,
        cancellation: SemanticCancellationToken,
        compileKotlin: (List<Path>) -> KotlinCompilerDiagnosticsResult,
        captureReferenceBinaries: Boolean,
        captureDraftDiagnosticRanges: Boolean,
        collectJavaImportTypes: (Path) -> Unit,
    ): MixedKotlinReadResult? {
        val workspace = snapshot.workspace.root
        val module = snapshot.modules.single()
        val cleanClasspath = module.classpathEntries.filterNot { workspace.resolve(it).normalize() in ownOutputs }
        if ((cleanClasspath + kotlinClasspath).any { workspace.resolve(it).normalize().startsWith(workspace) }) {
            return null
        }
        var java: JavaEphemeralCompilationResult? = null
        var binaryCollision = false
        var independentReplay: KotlinCompilerDiagnosticsResult? = null
        val kotlin = compiler.analyzeWithNamedDiagnosticsAndCompiledOutput(kotlinSnapshot) { compiledKotlin ->
            if (!cancellation.isCancellationRequested()) {
                val javaSnapshot = snapshot.copy(
                    modules = listOf(module.copy(classpathEntries = cleanClasspath + listOf(compiledKotlin))),
                )
                java = JavaEphemeralCompiler(cancellation = cancellation).compile(javaSnapshot) { javaJar ->
                    binaryCollision = hasJavaClassCollision(javaJar, kotlinClasspath, workspace)
                    if (!binaryCollision && !cancellation.isCancellationRequested()) {
                        collectJavaImportTypes(javaJar)
                        if (captureReferenceBinaries) independentReplay = compileKotlin(listOf(javaJar))
                    }
                }
            }
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        if (kotlin !is KotlinCompilerDiagnosticsResult.Available ||
            kotlin.attestation.snapshotHash != kotlinSnapshot.hash || kotlin.attestation.process == null
        ) return null
        val errors = kotlin.diagnostics.filter { it.severity == Diagnostic.Severity.ERROR }
        if (errors.isNotEmpty()) {
            val unresolved = setOf("KOTLIN_UNRESOLVED_REFERENCE", "KOTLIN_UNRESOLVED_IMPORT")
            val typeMismatch = "KOTLIN_TYPE_MISMATCH"
            val initializerMismatch = "KOTLIN_INITIALIZER_TYPE_MISMATCH"
            val proven = if (errors.any { it.code in unresolved || captureDraftDiagnosticRanges && it.code == typeMismatch }) {
                val javaPaths = snapshot.files.filter { it.languageId == "java" }.map { it.path }
                if (javaPaths.isEmpty() || javaPaths.size > 256) return null
                val javaSnapshot = snapshot.copy(modules = listOf(module.copy(
                    classpathEntries = cleanClasspath + listOfNotNull(compiler.semanticStandardLibrary()),
                )))
                var replay: KotlinCompilerDiagnosticsResult? = null
                var bootstrapCollision = false
                val bootstrap = KotlinSavedJvmCompiler.bootstrapJava(compiler, kotlinSnapshot, javaSnapshot,
                    canCompile = { !cancellation.isCancellationRequested() && javaPaths.none { it.fileName.toString() == "module-info.java" } },
                    cancellation = cancellation,
                ) { javaJar ->
                    if (!cancellation.isCancellationRequested()) {
                        bootstrapCollision = hasJavaClassCollision(javaJar, kotlinClasspath, workspace)
                        if (!bootstrapCollision) {
                            collectJavaImportTypes(javaJar)
                            replay = compileKotlin(listOf(javaJar))
                        }
                    }
                }
                if (cancellation.isCancellationRequested()) return cancelled()
                val withJava = bootstrap.kotlin as? KotlinCompilerDiagnosticsResult.Available ?: return null
                if (withJava.attestation.snapshotHash != kotlinSnapshot.hash || withJava.attestation.process == null) return null
                if (withJava.diagnostics.none { it.severity == Diagnostic.Severity.ERROR }) {
                    val checked = bootstrap.java as? JavaEphemeralCompilationResult.Available ?: return null
                    if (bootstrapCollision) return ambiguousJavaBinary()
                    val confirmed = replay as? KotlinCompilerDiagnosticsResult.Available ?: return null
                    if (confirmed.attestation.snapshotHash != kotlinSnapshot.hash || confirmed.attestation.process == null ||
                        confirmed.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
                    ) return null
                    return MixedKotlinReadResult.Available(
                        confirmed, javaPaths.toSet(), checked.outputHash, MixedKotlinJavaEvidence.SAVED_SOURCE_CLASSES,
                    )
                }
                withJava
            } else kotlin
            val persistentErrors = proven.diagnostics.filter { it.severity == Diagnostic.Severity.ERROR }
            val kotlinPaths = kotlinSnapshot.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet()
            val supportedCodes = unresolved + initializerMismatch
            val initializerLocations = persistentErrors.filter { it.code == initializerMismatch }.mapNotNull { it.location }.toSet()
            // Java source visibility can resolve provisional errors. Every returned error needs original evidence.
            // Allow the paired K2 type mismatch only at a confirmed initializer range in an editor draft.
            if (persistentErrors.isEmpty() || persistentErrors.any {
                    val pairedTypeMismatch = captureDraftDiagnosticRanges && it.code == typeMismatch &&
                        it.locationPrecision == DiagnosticLocationPrecision.EXACT_RANGE && it.location?.let(initializerLocations::contains) == true
                    it !in errors || it.location?.path !in kotlinPaths || it.code !in supportedCodes && !pairedTypeMismatch
                }
            ) return null
            return MixedKotlinReadResult.Available(proven, emptySet(), null, MixedKotlinJavaEvidence.KOTLIN_ERRORS_BEFORE_JAVA)
        }
        val checkedJava = java as? JavaEphemeralCompilationResult.Available ?: return null
        if (binaryCollision) return ambiguousJavaBinary()
        val replay = independentReplay as? KotlinCompilerDiagnosticsResult.Available
        val proven = replay?.takeIf { result -> result.attestation.snapshotHash == kotlinSnapshot.hash &&
            result.attestation.process != null && result.diagnostics.none { it.severity == Diagnostic.Severity.ERROR } } ?: kotlin
        return MixedKotlinReadResult.Available(proven, emptySet(), checkedJava.outputHash, MixedKotlinJavaEvidence.CHECKED_JAVA_CONSUMER)
    }

    internal fun hasJavaClassCollision(javaJar: Path, classpath: List<Path>, workspace: Path): Boolean {
        val classes = JarFile(javaJar.toFile(), false).use { jar ->
            jar.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".class") }.map { it.name }.toList()
        }
        return classpath.distinct().any { entry ->
            val path = workspace.resolve(entry).normalize()
            if (path.startsWith(workspace) || !Files.isRegularFile(path, NOFOLLOW_LINKS) ||
                !path.fileName.toString().endsWith(".jar", ignoreCase = true)
            ) return@any false
            JarFile(path.toFile(), false, ZipFile.OPEN_READ, Runtime.Version.parse("21")).use { jar ->
                classes.any { jar.getJarEntry(it) != null }
            }
        }
    }

    fun definition(
        context: JavaBoundContext,
        cursor: SourceLocation,
        evidence: MixedKotlinReadResult.Available,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): SourceLocation? = definition(context, cursor, evidence.javaPaths, compiler, evidence.testMainClasses)

    fun expressionJavaType(
        context: JavaBoundContext,
        evidence: MixedKotlinReadResult.Available,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): JdtJavaSemanticSymbol? {
        val owner = compiler.typeDefinitionBinaryOwner ?: return null
        val mainClasses = evidence.testMainClasses
        if (mainClasses == null) {
            if (evidence.javaEvidence != MixedKotlinJavaEvidence.SAVED_SOURCE_CLASSES || evidence.javaOutputHash == null) return null
        } else if (owner !in mainClasses || evidence.javaEvidence !in setOf(
                MixedKotlinJavaEvidence.SAVED_MAIN_SOURCE_CLASSES, MixedKotlinJavaEvidence.ATTESTED_MAIN_OUTPUT,
            )
        ) return null
        val identity = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
        return context.view.analysis?.analysis?.symbols.orEmpty().singleOrNull {
            it.path in evidence.javaPaths && isBoundJavaType(it, identity)
        }
    }

    internal fun localDraftJavaMethod(
        context: JavaBoundContext,
        evidence: MixedKotlinReadResult.Available,
        identity: JdtJavaJvmIdentity,
    ): SourceLocation? {
        val mainClasses = evidence.testMainClasses
        if (mainClasses == null) {
            if (evidence.javaEvidence != MixedKotlinJavaEvidence.SAVED_SOURCE_CLASSES || evidence.javaOutputHash == null) return null
        } else if (identity.ownerBinaryName !in mainClasses || evidence.javaEvidence !in setOf(
                MixedKotlinJavaEvidence.SAVED_MAIN_SOURCE_CLASSES, MixedKotlinJavaEvidence.ATTESTED_MAIN_OUTPUT,
            )
        ) return null
        val analysis = context.view.analysis?.analysis ?: return null
        return localJavaMethod(analysis, evidence.javaPaths, identity)
    }

    internal fun localJavaMethod(
        analysis: JdtJavaSemanticAnalysisResult,
        javaPaths: Set<Path>,
        identity: JdtJavaJvmIdentity,
    ): SourceLocation? {
        val declaration = analysis.symbols.singleOrNull {
            it.path in javaPaths && it.kind == JdtJavaSemanticSymbolKind.METHOD &&
                !it.recovered && it.evidence == JdtJavaSemanticEvidence.JDT_BINDING && it.jvmIdentity == identity
        } ?: return null
        val key = declaration.bindingKey ?: return null
        val method = analysis.methods.singleOrNull {
            it.path == declaration.path && it.bindingKey == key &&
                !it.constructor && it.evidence == JdtJavaSemanticEvidence.JDT_BINDING
        } ?: return null
        if (!Modifier.isPublic(method.modifiers)) return null
        return SourceLocation(declaration.path, declaration.sourceRange)
    }

    internal fun definition(
        context: JavaBoundContext,
        cursor: SourceLocation,
        javaPaths: Set<Path>,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        mainClasses: Set<String>? = null,
    ): SourceLocation? {
        if (compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR } || compiler.symbolFailure != null) return null
        compiler.typeAliasDefinition?.let { return it.location }
        fun contains(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val javaIdentities = buildSet {
            compiler.externalTypeUsages.filter { contains(it.location) }.forEach { usage ->
                add(JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, usage.jvmBinaryName, "",
                    "L${usage.jvmBinaryName.replace('.', '/')};"))
            }
            compiler.externalCallableUsages.filter { it.jvmDescriptor.isNotEmpty() && contains(it.location) }.forEach { usage ->
                add(JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, usage.jvmOwner, usage.callableName, usage.jvmDescriptor))
            }
        }
        val javaDeclarations = context.view.analysis?.analysis?.symbols.orEmpty().filter {
            it.path in javaPaths && !it.recovered && it.evidence == JdtJavaSemanticEvidence.JDT_BINDING &&
                it.jvmIdentity in javaIdentities && (mainClasses == null || it.jvmIdentity?.ownerBinaryName in mainClasses)
        }.map { SourceLocation(it.path, it.sourceRange) }
        val kotlinIds = compiler.usages.filter { contains(it.location) }.map { it.targetId }.toSet()
        val kotlinDeclarations = compiler.symbols?.symbols.orEmpty()
            .filter { it.id in kotlinIds || contains(it.location) }.map { it.location }
        return (javaDeclarations + kotlinDeclarations).distinct().singleOrNull()
    }

    fun provenance(
        context: JavaBoundContext,
        evidence: MixedKotlinReadResult.Available,
        location: SourceLocation,
        overlayHash: String? = null,
    ): String {
        val facts = listOf(
            context.view.contextHash, context.snapshot.hash, evidence.javaOutputHash, evidence.compiler.attestation.snapshotHash,
            evidence.compiler.attestation.toolchainProjectionHash, evidence.compiler.attestation.buildProjectionHash,
            location.path, location.range,
        ) + listOfNotNull(overlayHash)
        return MessageDigest.getInstance("SHA-256").digest(facts.joinToString("\u0000").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun ambiguousJavaBinary(upstream: Boolean = false): MixedKotlinReadResult.Refused {
        if (upstream) {
            val failure = KotlinUpstreamJavaDefinition.ambiguous()
            return MixedKotlinReadResult.Refused(failure.code, failure.message)
        }
        return MixedKotlinReadResult.Refused(
            "kotlin.mixedJavaBinaryAmbiguous", "A Java class compiled in the saved source set also exists on the Kotlin classpath",
        )
    }

    private fun unavailable(message: String) = MixedKotlinReadResult.Refused("kotlin.mixedContextUnavailable", message)
    private fun cancelled() = MixedKotlinReadResult.Refused("intelligence.cancelled", "Interactive semantic query was cancelled")
}
