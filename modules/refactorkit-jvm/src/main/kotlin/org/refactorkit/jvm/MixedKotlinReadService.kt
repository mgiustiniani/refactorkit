package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildSourceSet
import org.refactorkit.core.DependencyScope
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticLocationPrecision
import org.refactorkit.core.Module
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaEffectiveProjectContextProvider
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.java.JdtJavaSemanticSymbolKind
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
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
    CHECKED_JAVA_CONSUMER("checked-java-consumer"),
    KOTLIN_ERRORS_BEFORE_JAVA("kotlin-errors-before-java"),
}

data class KotlinImportCompileScope(
    val javaPaths: Set<Path>,
    val kotlinPaths: Set<Path>,
    val externalClasspath: List<Path>,
    val testMainTypes: Map<String, Boolean>? = null,
)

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
        val draftMainDependencyScope: KotlinDownstreamMainReferenceScope? = null,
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
    ): MixedKotlinReadResult = analyzeSnapshot(
        context, context.snapshot, path, toolchain, cancellation, captureReferenceBinaries,
        savedNavigation = savedNavigation, allowVerifiedJavaTestOutputs = allowVerifiedJavaTestOutputs,
    )

    fun analyzeDefinition(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult {
        val local = analyze(context, cursor.path, toolchain, cancellation)
        val available = local as? MixedKotlinReadResult.Available
        val compiler = available?.compiler as? KotlinCompilerDiagnosticsResult.Available
        if (available != null && compiler != null && definition(context, cursor, available, compiler) != null) return local
        if (cancellation.isCancellationRequested()) return cancelled()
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
    ): MixedKotlinReadResult {
        requireDraftContext(context, draft)
        return analyzeSnapshot(context, draft, path, toolchain, cancellation, captureReferenceBinaries = false,
            captureLocalVariables = captureLocalVariables, captureExternalJavaFields = captureExternalJavaFields,
            captureImportScope = captureImportScope, testEditorDocuments = testEditorDocuments,
            captureInitializerExpressions = captureInitializerExpressions, captureDraftDiagnosticRanges = captureDraftDiagnosticRanges,
            savedNavigation = savedNavigation)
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
        val refusal = draftScopeRefusal(context.snapshot, path, documents)
        if (refusal != null) {
            return KotlinDownstreamPublicTypeRename.draftDiagnostics(context, draft, path, documents, toolchain, cancellation)
                ?: refusal
        }
        return analyzeSnapshot(context, draft, path, toolchain, cancellation, captureReferenceBinaries = false,
            testEditorDocuments = documents, captureDraftDiagnosticRanges = true)
    }

    /** Keep TEST dependency evidence alive only while evaluating one import request. */
    fun <T> withDraftImportAnalyzer(
        context: JavaBoundContext,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        editorDocuments: Set<Path>,
        useAnalyzer: ((ProjectSnapshot) -> MixedKotlinReadResult) -> T,
    ): T = KotlinTestSourceReads.MainImageLease().use { lease ->
        useAnalyzer { draft ->
            requireDraftContext(context, draft)
            analyzeSnapshot(context, draft, path, toolchain, cancellation, captureReferenceBinaries = false,
                captureImportScope = true, testEditorDocuments = editorDocuments, mainImageLease = lease)
        }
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
        if (testRead && upstreamCursor != null) return MixedKotlinReadResult.Refused(
            KotlinUpstreamJavaDefinition.NOT_APPLICABLE, "Upstream definition applies to MAIN",
        )
        if (testRead && snapshot !== context.snapshot && testEditorDocuments == null) {
            return unavailable("This Kotlin query requires a qualified MAIN source set")
        }
        if (testEditorDocuments != null) {
            draftScopeRefusal(context.snapshot, path, testEditorDocuments)?.let { return it }
        }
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
            val diagnosticCompiler = if (captureDraftDiagnosticRanges) base.withDraftDiagnosticRanges() else base
            val configured = if (captureInitializerExpressions) diagnosticCompiler.withInitializerExpressions() else diagnosticCompiler
            savedNavigation?.let(configured::withSavedNavigation) ?: configured
        }
        if (testRead) return KotlinTestSourceReads.analyze(
            context, model, module, sourceSet, javaSet, kotlinOwner.sourceSet.sourceRoots,
            kotlinEnvironment, toolchain, cancellation, snapshot, captureImportScope, compiler, mainImageLease,
            allowVerifiedJavaTestOutputs,
        )

        val includeUpstream = captureImportScope || upstreamCursor != null
        val compileScopes = setOf(DependencyScope.COMPILE, DependencyScope.PROVIDED, DependencyScope.SYSTEM)
        val declaredUpstream = (sourceSet.moduleDependencies + javaSet.moduleDependencies)
            .filter { it.scope in compileScopes && it.targetModuleId != module.id }.map { it.targetModuleId }.toSet()
        if (upstreamCursor != null && declaredUpstream.isEmpty()) {
            return MixedKotlinReadResult.Refused(KotlinUpstreamJavaDefinition.NOT_APPLICABLE, "No declared upstream compile module")
        }
        val upstream = if (includeUpstream) model.modules.asSequence().filter { it.id != module.id && (upstreamCursor == null || it.id in declaredUpstream) }
            .flatMap { dependency -> dependency.sourceSets.asSequence().filter { it.kind == SourceSetKind.MAIN }
                .map { dependency to it } }
            .filter { (_, set) -> set.sourceRoots.any { it in environment.sourceRoots && it in kotlinEnvironment.sourceRoots } }
            .toList() else emptyList()
        val upstreamIds = upstream.map { it.first.id }.toSet()
        if (upstreamCursor != null && (upstream.size != 1 || upstreamIds != declaredUpstream)) {
            return MixedKotlinReadResult.Refused("kotlin.upstreamDefinitionUnavailable",
                "Upstream definition requires one declared Java workspace dependency in the evaluated compile source scope")
        }
        if (upstreamCursor != null && snapshot !== context.snapshot && snapshot.buildModels.any { kotlin ->
                kotlin.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && kotlin.modules.any { peer ->
                    peer.attributes["baseModelProvider"] == provider && peer.attributes["baseModuleId"] in upstreamIds &&
                        peer.sourceSets.any { it.kind == SourceSetKind.MAIN || it.attributes["visibility"] == "main" }
                }
            }
        ) return unavailable("Draft navigation requires a Java-only upstream MAIN dependency")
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
        ) return unavailable("Import analysis requires visible Java-only upstream main source sets with the same source level")
        val javaRoots = javaSet.sourceRoots + upstreamRoots
        val javaSources = snapshot.files.filter { file ->
            file.languageId == "java" && javaRoots.any(file.path::startsWith) &&
                environment.sourceRoots.any(file.path::startsWith)
        }
        val kotlinSources = snapshot.files.filter { file ->
            file.languageId == "kotlin" && file.path.toString().endsWith(".kt") &&
                kotlinOwner.sourceSet.sourceRoots.any(file.path::startsWith)
        }
        val generatedRoots = javaSet.generatedSourceRoots + sourceSet.generatedSourceRoots + upstream.flatMap { it.second.generatedSourceRoots }
        if ((javaSources + kotlinSources).any { file -> generatedRoots.any(file.path::startsWith) }) {
            return unavailable("Bound Kotlin reads require non-generated sources")
        }

        val workspace = snapshot.workspace.root
        val ownOutputs = sourceSet.outputDirectories.map { workspace.resolve(it).normalize() }.toSet()
        val upstreamOutputs = upstream.flatMap { (dependency, set) ->
            set.outputDirectories + listOfNotNull(dependency.attributes["gradle.mainArtifact"]?.takeIf(String::isNotBlank)?.let(Path::of))
        }.map { workspace.resolve(it).normalize() }.toSet()
        val replacedOutputs = ownOutputs + upstreamOutputs
        val compilerSet = sourceSet.copy(
            classpathEntries = kotlinEnvironment.classpathEntries.filterNot { workspace.resolve(it).normalize() in replacedOutputs },
            // The evaluated classpath and admitted source roots carry the compiler inputs.
            // The synthetic single-module snapshot cannot retain edges to omitted modules.
            moduleDependencies = sourceSet.moduleDependencies.filter { it.targetModuleId == module.id },
        )
        if (compilerSet.classpathEntries.size > 128) return unavailable("The Kotlin compiler classpath exceeds the read limit")
        val replacedJavaOutputs = if (savedNavigation != null || upstreamCursor != null) replacedOutputs +
            javaSet.outputDirectories.map { workspace.resolve(it).normalize() } else upstreamOutputs
        val javaClasspath = environment.classpathEntries.filterNot { workspace.resolve(it).normalize() in replacedJavaOutputs }
        if (upstreamCursor != null && (javaClasspath + compilerSet.classpathEntries).any {
                workspace.resolve(it).normalize().startsWith(workspace)
            }
        ) return unavailable("The upstream compile projection contains an unqualified workspace binary input")
        val javaModule = Module(module.id, workspace.resolve(module.root), javaRoots, javaClasspath,
            languageSettings = mapOf("java.sourceLevel" to environment.sourceLevel.toString()))
        val importScope = if (captureImportScope) {
            val standardLibrary = compiler.semanticStandardLibrary()
                ?: return unavailable("Import analysis requires the compiler's attested Kotlin standard library")
            KotlinImportCompileScope(
                javaSources.map { it.path }.toSet(), kotlinSources.map { it.path }.toSet(),
                compilerSet.classpathEntries + listOf(standardLibrary),
            )
        } else null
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
                    context, model, module, output, javaClasspath, toolchain, cancellation,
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
            if (visibleJava || workspaceInputs) {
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
        val visibleUpstreamOutputs = kotlinEnvironment.classpathEntries.map { workspace.resolve(it).normalize() }
            .filter { it in upstreamOutputs }.distinct()
        val upstreamSourcePaths = upstreamPaths.filter { it.languageId == "java" }.map { it.path }.toSet()
        val localJavaPaths = javaSources.map { it.path }.toSet() - upstreamSourcePaths
        fun prove(kotlin: KotlinCompilerDiagnosticsResult, javaJar: Path): KotlinUpstreamDefinition? =
            upstreamCursor?.let {
                val proof = KotlinUpstreamJavaDefinition.prove(context, it, kotlin, javaJar,
                    upstreamSourcePaths, localJavaPaths, visibleUpstreamOutputs)
                if (proof is KotlinUpstreamDefinition.Available) {
                    val (owner, ownerSourceSet) = upstream.single()
                    proof.copy(mainDependencyScope = KotlinDownstreamMainReferenceScope(
                        provider, owner.id, ownerSourceSet.id, module.id, javaSet.id, sourceSet.id,
                    ))
                } else proof
            }
        var result: KotlinCompilerDiagnosticsResult? = null
        var upstreamProof: KotlinUpstreamDefinition? = null
        var binaryCollision = false
        val java = JavaEphemeralCompiler().compile(scoped) { javaJar ->
            if (!cancellation.isCancellationRequested()) {
                binaryCollision = hasJavaClassCollision(javaJar, compilerSet.classpathEntries, workspace)
                if (!binaryCollision) {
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
                        scoped, kotlinSnapshot, compiler, compilerSet.classpathEntries, cancellation,
                        upstream = upstreamCursor != null, prove = ::prove,
                    )
                }
                kotlinBeforeJava(scoped, kotlinSnapshot, compiler, ownOutputs, compilerSet.classpathEntries, cancellation,
                    ::compileKotlin, captureReferenceBinaries, captureDraftDiagnosticRanges,
                )?.let {
                    return if (it is MixedKotlinReadResult.Available) it.copy(
                        importScope = importScope, kotlinBinaries = kotlinBinaries, testReferenceEvidence = testReferenceEvidence,
                    ) else it
                }
            }
            return MixedKotlinReadResult.Refused(java.code, java.message)
        }
        if (binaryCollision) return ambiguousJavaBinary(upstreamCursor != null)
        val captured = result?.takeIf { it.attestation.snapshotHash == kotlinSnapshot.hash }
            ?: return unavailable("The Kotlin compiler returned no scope-bound evidence")
        return MixedKotlinReadResult.Available(
            captured, javaSources.map { it.path }.toSet(), (java as JavaEphemeralCompilationResult.Available).outputHash,
            MixedKotlinJavaEvidence.SAVED_SOURCE_CLASSES, kotlinBinaries, importScope, upstreamProof,
            testReferenceEvidence = testReferenceEvidence,
        )
    }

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
                java = JavaEphemeralCompiler().compile(javaSnapshot) { javaJar ->
                    binaryCollision = hasJavaClassCollision(javaJar, kotlinClasspath, workspace)
                    if (captureReferenceBinaries && !binaryCollision && !cancellation.isCancellationRequested()) {
                        independentReplay = compileKotlin(listOf(javaJar))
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
                ) { javaJar ->
                    if (!cancellation.isCancellationRequested()) {
                        bootstrapCollision = hasJavaClassCollision(javaJar, kotlinClasspath, workspace)
                        if (!bootstrapCollision) replay = compileKotlin(listOf(javaJar))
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
            jar.entries().asSequence().map { it.name }.toList()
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

    internal fun localDraftJavaStaticMethod(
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
        return localJavaStaticMethod(analysis, evidence.javaPaths, identity)
    }

    internal fun localJavaStaticMethod(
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
        if (!Modifier.isPublic(method.modifiers) || !Modifier.isStatic(method.modifiers)) return null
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
