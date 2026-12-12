package org.refactorkit.jvm

import org.refactorkit.core.BuildModel
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildModule
import org.refactorkit.core.BuildSourceSet
import org.refactorkit.core.ClasspathEvidence
import org.refactorkit.core.ClasspathEvidenceKind
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ExternalSemanticProcessManager
import org.refactorkit.core.OwnedTemporaryTree
import org.refactorkit.core.SemanticProcessLimits
import org.refactorkit.core.SemanticProcessSpec
import org.refactorkit.core.SemanticWorkspaceOverlay
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.Symbol
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinPlainPropertyKind
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.core.Module
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceSetKind
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaBuildSourceSetContext
import org.refactorkit.java.JavaEffectiveProjectContextProvider
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.KotlinBinaryConstantSignatures
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerExternalCallableUsage
import org.refactorkit.kotlin.KotlinCompilerExternalTypeUsage
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

data class KotlinTestReferenceEvidence(
    val mainKotlinClasses: Set<String>,
    val calls: List<KotlinCompilerExternalCallableUsage>,
    val types: List<KotlinCompilerExternalTypeUsage>,
    val usesMainFriend: Boolean,
)

/** Compiles saved Kotlin tests against their evaluated dependencies and a bounded image of MAIN. */
internal object KotlinTestSourceReads {
    private const val MAX_ENTRIES = 4_096
    private const val MAX_BYTES = 32 * 1024 * 1024L

    internal data class MainImageKey(
        val snapshotHash: String,
        val provider: String,
        val module: String,
        val sourceSet: String,
        val toolchainHash: String,
        val classpath: List<Path>,
        val outputPaths: List<Path>,
        val outputEvidence: List<ClasspathEvidence>,
        val usesMainFriend: Boolean,
        val propertyImport: KotlinPropertyImportQuery?,
    )

    internal data class MainDefinitionInput(val sources: ProjectSnapshot, val classpath: List<Path>)

    internal data class MainImage(
        val classpath: List<Path>,
        val classes: Set<String>,
        val evidence: MixedKotlinJavaEvidence,
        val fingerprints: List<ClasspathEvidence>,
        val friendPath: Path? = null,
        val propertyImports: Map<String, Set<JdtJavaJvmIdentity>> = emptyMap(),
        val savedMainExtensionClasspath: List<Path>? = null,
        val savedMainExtensionFriendPath: Path? = null,
        val definitionCatalogue: KotlinCompilerDiagnosticsResult.Available? = null,
        val definitionInput: MainDefinitionInput? = null,
        val extensionSetterBindings: Set<JdtJavaJvmIdentity>? = null,
    )

    internal data class ReciprocalJavaImage(
        val inputs: JavaEphemeralCompiler.ClassImageInput,
        val jar: Path,
        val fingerprint: ClasspathEvidence,
    )

    internal data class SavedTestJavaProof(
        val snapshotHash: String,
        val outputHash: String,
        val image: ReciprocalJavaImage,
    )

    /** Owns the private temporary archives until the last proof in one request. */
    internal class MainImageLease : AutoCloseable {
        private var scratch: Path? = null
        var key: MainImageKey? = null
        var image: MainImage? = null
        var reciprocalJava: ReciprocalJavaImage? = null
        var savedTestJava: SavedTestJavaProof? = null

        fun directory(): Path = scratch ?: Files.createTempDirectory("refactorkit-kotlin-test-main-").also { scratch = it }

        override fun close() {
            scratch?.let(OwnedTemporaryTree::delete)
            scratch = null
            key = null
            image = null
            reciprocalJava = null
            savedTestJava = null
        }
    }

    private fun bootstrapUnavailable() = MixedKotlinReadResult.Refused(
        "kotlin.testMainBootstrapUnavailable", "Saved MAIN sources could not be compiled with their isolated MAIN classpaths",
    )

    private sealed interface MainImageCapture {
        data class Ready(val image: MainImage) : MainImageCapture
        data class Refused(val result: MixedKotlinReadResult.Refused) : MainImageCapture
    }

    fun analyze(
        context: JavaBoundContext,
        model: BuildModel,
        module: BuildModule,
        sourceSet: BuildSourceSet,
        javaTest: BuildSourceSet,
        kotlinRoots: List<Path>,
        environment: JavaBuildSourceSetContext,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        testSnapshot: ProjectSnapshot,
        captureImportScope: Boolean,
        compiler: KotlinCompilerDiagnostics,
        mainImageLease: MainImageLease? = null,
        allowVerifiedJavaTestOutputs: Boolean = false,
        javaImportMember: KotlinJavaImportQuery? = null,
        mainPropertyImport: KotlinPropertyImportQuery? = null,
        definitionCursor: SourceLocation? = null,
        productionDependencies: KotlinDownstreamPublicTypeRename.ProductionDependencyArchives? = null,
        localJavaNavigation: MixedKotlinReadService.TestLocalJavaNavigation? = null,
        compilerRead: MixedKotlinReadService.MixedTestCompilerRead? = null,
        selected: Path? = null,
        classfileConsumer: ((Path, KotlinCompilerDiagnosticsResult.Available) -> Unit)? = null,
    ): MixedKotlinReadResult {
        val saved = context.snapshot
        val workspace = saved.workspace.root
        fun unavailable(message: String) = MixedKotlinReadResult.Refused("kotlin.testReadScopeUnavailable", message)
        fun cold() = MixedKotlinReadResult.Refused(
            "kotlin.testMainOutputsUnavailable", "Saved Kotlin TEST reads require compiled MAIN outputs on the evaluated TEST classpath",
        )
        fun cancelled() = MixedKotlinReadResult.Refused("intelligence.cancelled", "Interactive semantic query was cancelled")
        val main = module.sourceSets.filter {
            it.kind == SourceSetKind.MAIN || model.providerId == "maven-effective-v1" &&
                it.kind == SourceSetKind.CUSTOM && it.attributes["visibility"] == "main"
        }
        val mainRoots = main.flatMap { it.sourceRoots }
        val generated = main.flatMap { it.generatedSourceRoots } + sourceSet.generatedSourceRoots + javaTest.generatedSourceRoots
        val tests = testSnapshot.files.filter { it.languageId == "kotlin" && kotlinRoots.any(it.path::startsWith) }
        val javaMain = saved.files.filter { it.languageId == "java" && mainRoots.any(it.path::startsWith) }
        val javaTests = saved.files.filter { it.languageId == "java" && javaTest.sourceRoots.any(it.path::startsWith) }
        if (localJavaNavigation?.expressionType == true && javaTests.isEmpty()) {
            return MixedKotlinReadResult.Refused("kotlin.testDraftScopeUnavailable",
                "The calling Kotlin TEST has no Java sources in its owning TEST")
        }
        if (localJavaNavigation != null && javaTests.isEmpty()) {
            return MixedKotlinReadResult.Refused("kotlin.testLocalJavaMethodNotApplicable", "The owning TEST has no Java sources")
        }
        val mixedCompilerRead = javaTests.isNotEmpty() && (compilerRead != null || classfileConsumer != null)
        if (tests.isEmpty() ||
            (tests + javaMain + javaTests).any { file -> generated.any(file.path::startsWith) } ||
            (localJavaNavigation == null && !mixedCompilerRead && javaTests.isNotEmpty() &&
                (!allowVerifiedJavaTestOutputs || productionDependencies != null)) ||
            javaMain.any { it.path.fileName.toString() == "module-info.java" }
        ) return unavailable("Saved Kotlin TEST reads require non-generated sources and a qualified Kotlin TEST classpath")
        val javaPaths = javaTests.mapTo(mutableSetOf()) { it.path }
        val documents = localJavaNavigation?.overlay?.documents?.map { it.path } ?: compilerRead?.documents.orEmpty()
        if (documents.any { path -> path !in javaPaths && tests.none { it.path == path } }) {
            return MixedKotlinReadResult.Refused("kotlin.testDraftScopeUnavailable",
                "Every captured document must belong to the owning Kotlin and Java TEST")
        }
        val ownMain = main.flatMap { it.outputDirectories }.map { workspace.resolve(it).normalize() }.toSet()
        val ownTest = (sourceSet.outputDirectories + javaTest.outputDirectories).map { workspace.resolve(it).normalize() }.toSet()
        val declared = environment.classpathEntries
        if (productionDependencies?.visibleToTest(model, module, sourceSet, environment, workspace) == false) {
            return unavailable("The production dependencies are not visible to the owning Kotlin TEST source set")
        }
        if (ownMain.isEmpty()) return cold()
        val declaredOutputs = declared.map { workspace.resolve(it).normalize() }.filter { it in ownMain }.distinct()
        // Effective Maven classpaths omit output directories that have not been created.
        val outputs = declaredOutputs.ifEmpty {
            if (model.providerId != "maven-effective-v1") return cold()
            ownMain.sorted()
        }
        val existing = outputs.filter { Files.exists(it, NOFOLLOW_LINKS) }
        val classpathOwnedMain = environment.compileClasspath.filter { it.moduleId == module.id }
            .map { workspace.resolve(it.path).normalize() }.filter { it in ownMain }.toSet()
        val usesMainFriend = hasMainFriendPath(model.providerId, module, sourceSet, workspace, classpathOwnedMain)
        val replaced = ownMain + ownTest + productionDependencies?.replacedOutputs.orEmpty()
        val external = declared.filter { workspace.resolve(it).normalize() !in replaced }
        if (external.any { workspace.resolve(it).normalize().startsWith(workspace) }) {
            return unavailable("Saved Kotlin TEST reads require modeled external JARs and owned MAIN outputs")
        }
        val dependencyArchives = productionDependencies?.archives.orEmpty()
        if (dependencyArchives.any { MixedKotlinReadService.hasJavaClassCollision(it, external, workspace) }) {
            return MixedKotlinReadResult.Refused("kotlin.testMainBinaryAmbiguous",
                "The TEST classpath contains a competing production dependency binary origin")
        }
        val proofClasspath = external + dependencyArchives
        val evidence = saved.classpathEvidence.filter { it.kind == ClasspathEvidenceKind.ENTRY }
            .groupBy { workspace.resolve(it.path).normalize() }
        val captured = existing.map { evidence[it]?.distinct()?.singleOrNull() ?: return unavailable("MAIN output evidence is missing") }
        val testSet = sourceSet.copy(classpathEntries = external, moduleDependencies = emptyList())
        val projected = KotlinJvmBuildModelIntegration.attach(
            testSnapshot.copy(files = tests, buildModels = listOf(model.copy(modules = listOf(module.copy(sourceSets = listOf(testSet)))))),
            toolchain,
        )
        val key = MainImageKey(
            saved.hash, model.providerId, module.id, sourceSet.id, toolchain.provenance.projectionHash,
            external, outputs, captured, usesMainFriend, mainPropertyImport,
        )
        val lease = mainImageLease ?: MainImageLease()
        fun current(evidence: List<ClasspathEvidence>) =
            evidence.all { ClasspathEvidence.capture(workspace, it.path, it.kind) == it }
        fun outputsCurrent() = existing == outputs.filter { Files.exists(it, NOFOLLOW_LINKS) } && current(captured)
        try {
            if (cancellation.isCancellationRequested()) return cancelled()
            if (lease.key?.let { it != key } == true || !outputsCurrent()) {
                return unavailable("MAIN outputs changed during Kotlin TEST analysis")
            }
            val image = lease.image ?: run {
                val scratch = lease.directory()
                val jar = scratch.resolve("main-classes.jar")
                val classes = archive(existing, jar, cancellation)
                if (!outputsCurrent()) return unavailable("MAIN outputs changed while collecting their compiler evidence")
                val mainSourceSets = main.map { it.id }.toSet()
                val propertyQuery = mainPropertyImport?.takeIf { query ->
                    saved.files.any { file ->
                        file.languageId == "kotlin" && query.name in file.content &&
                            saved.owningBuildSourceRoots(file.path).any { owner ->
                                owner.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && !owner.generated &&
                                    owner.module.attributes["baseModelProvider"] == model.providerId &&
                                    owner.module.attributes["baseModuleId"] == module.id && owner.sourceSet.id in mainSourceSets
                            }
                    }
                }
                fun bootstrap(captureDefinitionInput: Boolean = false): MainImageCapture {
                    if (model.providerId == "gradle-effective-v1" && !gradleMainClassesVisible(module, workspace, classpathOwnedMain)) {
                        return MainImageCapture.Refused(cold())
                    }
                    return bootstrapMain(context, model, module, main, ownMain, ownTest, external, scratch,
                        toolchain, cancellation, propertyQuery, usesMainFriend,
                        captureDefinitionInput = captureDefinitionInput, productionDependencies = productionDependencies)
                }
                val capturedImage = if (classes.isEmpty()) {
                    bootstrap(captureDefinitionInput = definitionCursor != null && usesMainFriend)
                } else {
                    if (declaredOutputs.isEmpty()) return cold()
                    if (MixedKotlinReadService.hasJavaClassCollision(jar, proofClasspath, workspace)) {
                        return MixedKotlinReadResult.Refused("kotlin.testMainBinaryAmbiguous",
                            "The TEST classpath contains a competing MAIN binary origin")
                    }
                    val live = mainImage(workspace, listOf(jar), classes, MixedKotlinJavaEvidence.ATTESTED_MAIN_OUTPUT,
                        friendPath = jar.takeIf { usesMainFriend })
                    val sourceImage = propertyQuery?.let { (bootstrap() as? MainImageCapture.Ready)?.image }
                    val savedProperties = sourceImage?.let { propertiesMatchingOutput(it, jar) }.orEmpty()
                    // Extension types can change in Kotlin while their JVM descriptors stay the same.
                    val extensionSource = sourceImage?.takeIf { propertyQuery?.extension == true && savedProperties.isNotEmpty() }
                    val setterBindings = propertyQuery?.takeIf { it.extension && extensionSource != null }?.let {
                        KotlinImportCatalog.compiledExtensionProperties(jar,
                            KotlinImportQuery(it.name, KotlinImportKind.EXTENSION_PROPERTY, writable = true), cancellation,
                        ).orEmpty().values.flatten().toSet()
                    }
                    live.copy(image = live.image.copy(
                        propertyImports = savedProperties,
                        extensionSetterBindings = setterBindings,
                        fingerprints = live.image.fingerprints + extensionSource?.fingerprints.orEmpty(),
                        savedMainExtensionClasspath = extensionSource?.classpath,
                        savedMainExtensionFriendPath = extensionSource?.friendPath,
                    ))
                }
                if (cancellation.isCancellationRequested()) return cancelled()
                if (!outputsCurrent()) return unavailable("MAIN outputs changed during source bootstrap")
                when (capturedImage) {
                    is MainImageCapture.Refused -> return capturedImage.result
                    is MainImageCapture.Ready -> capturedImage.image.also {
                        lease.key = key
                        lease.image = it
                    }
                }
            }
            if (!current(image.fingerprints)) return unavailable("The temporary MAIN class image changed")
            val scopedCompiler = if (dependencyArchives.isEmpty()) compiler else compiler.withEphemeralClasspath(dependencyArchives)
            val testCompiler = image.friendPath?.let {
                val friendCompiler = scopedCompiler.withEphemeralFriendPath(it)
                if (definitionCursor == null) friendCompiler else friendCompiler.withBinaryCallableReferences()
            } ?: scopedCompiler
            if (localJavaNavigation != null || mixedCompilerRead) {
                val javaEnvironment = context.view.environments[
                    JavaEffectiveProjectContextProvider.key(model.providerId, module.id, javaTest.id)
                ] ?: return unavailable("The owning Java TEST compiler environment is unavailable")
                val javaExternal = javaEnvironment.classpathEntries.filterNot { workspace.resolve(it).normalize() in replaced }
                val javaMainVisible = javaEnvironment.compileClasspath.filter { it.moduleId == module.id }
                    .map { workspace.resolve(it.path).normalize() }.filter { it in ownMain }.toSet()
                if (javaEnvironment.sourceLevel != environment.sourceLevel ||
                    javaMainVisible != classpathOwnedMain ||
                    productionDependencies?.visibleToTest(model, module, javaTest, javaEnvironment, workspace) == false ||
                    javaExternal.any { workspace.resolve(it).normalize().startsWith(workspace) } ||
                    javaTest.jpmsModulePath?.entries.orEmpty().isNotEmpty() ||
                    !ownsJavaTestSources(saved, model.providerId, module.id, javaTest.id, sourceSet.id, javaTests)
                ) return unavailable("Java TEST sources require a qualified compiler scope and visible MAIN outputs")
                val javaFiles = testSnapshot.files.filter { it.path in javaPaths }
                val javaSets = listOf(testSet, javaTest.copy(classpathEntries = javaExternal, moduleDependencies = emptyList(),
                    resolvedArtifacts = javaTest.resolvedArtifacts.filter { it.path in javaExternal }))
                    .distinctBy { it.id }
                val view = projected.copy(files = tests + javaFiles, buildModels = projected.buildModels.map { candidate ->
                    if (candidate.providerId == model.providerId) {
                        candidate.copy(modules = listOf(module.copy(sourceSets = javaSets)))
                    } else candidate
                })
                val classpath = image.classpath + dependencyArchives
                val classes = image.classes + productionDependencies?.classes.orEmpty()
                val captureImports: ((Path) -> KotlinImportCompileScope?)? = if (captureImportScope) {
                    imports@{ jar ->
                        val scope = importScope(compiler, projected, proofClasspath, image, cancellation, javaImportMember) {
                            outputsCurrent() && current(image.fingerprints)
                        } ?: return@imports null
                        val types = KotlinImportCatalog.topLevelClassVisibility(listOf(jar), cancellation) ?: return@imports null
                        val members = KotlinImportCatalog.javaStaticMembers(listOf(jar), javaImportMember, cancellation)
                            ?: return@imports null
                        scope.copy(
                            javaPaths = javaPaths,
                            capturedJavaTypes = types,
                            javaStaticMembers = KotlinImportCatalog.mergeImportableMembers(listOf(scope.javaStaticMembers, members)),
                        )
                    }
                } else null
                val proof = if (localJavaNavigation != null) {
                    KotlinDownstreamPublicTypeRename.proveTestLocalJavaNavigation(
                        context, view, model.providerId, javaTest.id, testCompiler, classpath,
                        classes, cancellation, localJavaNavigation, image.evidence,
                    )
                } else {
                    KotlinDownstreamPublicTypeRename.proveTestCompilerRead(
                        context, view, checkNotNull(selected), model.providerId, javaTest.id, testCompiler, toolchain,
                        classpath, classes, cancellation, image.evidence, compilerRead?.allowSourceDiagnosticErrors == true,
                        compilerRead?.requireErrorEvidence == true, compilerRead?.javaImage,
                        lease.takeIf { compilerRead?.javaImage != null }, captureImports, classfileConsumer,
                    )
                }
                if (cancellation.isCancellationRequested()) return cancelled()
                if (!outputsCurrent() || !current(image.fingerprints)) return unavailable("MAIN class evidence changed during analysis")
                return proof ?: if (localJavaNavigation?.expressionType == true) {
                    MixedKotlinReadResult.Refused("kotlin.expressionTypeDefinitionUnavailable",
                        "The Java and Kotlin TEST sources could not be verified together")
                } else if (mixedCompilerRead) {
                    when {
                        classfileConsumer != null -> MixedKotlinReadResult.Refused("kotlin.testTargetMixedCompilationUnavailable",
                            "The saved Java and Kotlin TEST compiler inputs could not be verified")
                        compilerRead?.allowSourceDiagnosticErrors == true -> MixedKotlinReadResult.Refused("kotlin.testMixedDiagnosticsUnavailable",
                            "The owning Java and Kotlin TEST diagnostics could not be verified")
                        else -> MixedKotlinReadResult.Refused("kotlin.draftCompilationUnavailable",
                            "The owning Java and Kotlin TEST compiler inputs could not be verified")
                    }
                } else MixedKotlinReadResult.Refused("kotlin.testLocalJavaMethodNotApplicable",
                    "The cursor does not resolve to a Java method in the owning TEST")
            }
            var kotlinTestImage: KotlinTestImage.Ready? = null
            fun proveJavaTest() = verifyJavaTestImage(
                context, model, module, sourceSet, javaTest, javaTests, external, ownMain, ownTest,
                image, lease.directory(), toolchain, cancellation, kotlinTestImage,
            )
            val javaTestImage = if (javaTests.isEmpty()) null else {
                var proof = proveJavaTest()
                if (proof == TestJavaImage.NeedsKotlin) {
                    when (val kotlin = verifyKotlinTestImage(
                        context, model, module, sourceSet, javaTest, javaTests, projected, testCompiler, image, external,
                        lease.directory(), cancellation,
                    )) {
                        is KotlinTestImage.Refused -> return kotlin.result
                        is KotlinTestImage.Ready -> kotlinTestImage = kotlin
                    }
                    proof = proveJavaTest()
                }
                when (proof) {
                    is TestJavaImage.Refused -> return proof.result
                    is TestJavaImage.Ready -> proof
                    TestJavaImage.NeedsKotlin -> return javaTestUnavailable("Java TEST could not be replayed").result
                }
            }
            val kotlinProof = kotlinTestImage
            if (kotlinProof != null) {
                val ownOutputs = ownTest.filter { Files.exists(it, NOFOLLOW_LINKS) }.sorted()
                val currentClasses = try {
                    archive(ownOutputs, lease.directory().resolve("attested-test-output.jar"), cancellation)
                } catch (_: Exception) {
                    return if (cancellation.isCancellationRequested()) cancelled()
                    else kotlinTestStale("The combined TEST class inventory could not be reproduced").result
                }
                if (currentClasses != kotlinProof.classes + requireNotNull(javaTestImage).classes) {
                    return kotlinTestStale("The combined TEST class inventory differs from the replay").result
                }
            }
            val compiled = when {
                kotlinProof?.bootstrappedWithJavaSources == true -> {
                    val verifiedJava = requireNotNull(javaTestImage)
                    val replay = lease.directory().resolve("kotlin-test-from-verified-java.jar")
                    val result = testCompiler.analyzeWithAdditionalClasspathAndCompiledOutput(
                        projected, image.classpath + listOf(verifiedJava.jar), kotlinProof.moduleName,
                    ) { output -> archive(listOf(output), replay, cancellation) }
                    if (cancellation.isCancellationRequested()) return cancelled()
                    if (result !is KotlinCompilerDiagnosticsResult.Available || result.symbolFailure != null ||
                        result.attestation.snapshotHash != projected.hash || result.attestation.process == null ||
                        result.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
                    ) return kotlinTestStale("K2 could not attest Kotlin TEST declarations against the verified Java TEST binaries").result
                    if (!Files.isRegularFile(replay, NOFOLLOW_LINKS) || Files.mismatch(kotlinProof.jar, replay) != -1L) {
                        return kotlinTestStale("Kotlin TEST bytecode changed when K2 used the verified Java TEST binaries").result
                    }
                    result
                }
                kotlinProof != null -> kotlinProof.compiler
                classfileConsumer != null -> testCompiler.analyzeWithCompiledDeclarations(
                    projected, image.classpath, classfileConsumer,
                )
                else -> compileTest(testCompiler, projected, image.classpath + listOfNotNull(javaTestImage?.jar), captureImportScope)
            }
            if (cancellation.isCancellationRequested()) return cancelled()
            if (image.evidence == MixedKotlinJavaEvidence.SAVED_MAIN_SOURCE_CLASSES &&
                (compiled.attestation.snapshotHash != projected.hash || compiled.attestation.process == null)
            ) return bootstrapUnavailable()
            if (compiled.attestation.snapshotHash != projected.hash) return unavailable("The compiler returned no current TEST scope evidence")
            val imports = if (captureImportScope) {
                importScope(compiler, projected, external, image, cancellation, javaImportMember) {
                    outputsCurrent() && current(image.fingerprints)
                }
            } else null
            if (cancellation.isCancellationRequested()) return cancelled()
            if (!outputsCurrent() || !current(image.fingerprints)) return unavailable("MAIN class evidence changed during analysis")
            val mainNavigation = if (definitionCursor != null && image.friendPath != null &&
                compiled is KotlinCompilerDiagnosticsResult.Available && compiled.symbolFailure == null &&
                compiled.diagnostics.none { it.severity == Diagnostic.Severity.ERROR }
            ) {
                fun contains(location: SourceLocation) = location.path == definitionCursor.path &&
                    definitionCursor.range.start >= location.range.start && definitionCursor.range.start < location.range.end
                val reference = compiled.callableReferences.orEmpty().filter { contains(it.location) }
                    .mapNotNull { it.binaryFunction }.distinct().singleOrNull()
                val call = (compiled.externalCallableUsages.filter { contains(it.location) } + listOfNotNull(reference))
                    .distinct().singleOrNull()
                val type = compiled.externalTypeUsages.filter { contains(it.location) }.distinct().singleOrNull()?.jvmBinaryName
                    ?: reference?.jvmOwner?.takeIf { reference.callableName == "<init>" }
                val owner = call?.jvmOwner ?: type
                if (owner == null || owner !in image.classes) null else {
                    val moduleName = if (image.evidence == MixedKotlinJavaEvidence.SAVED_MAIN_SOURCE_CLASSES) "main"
                    else if (model.providerId == "gradle-effective-v1") {
                        main.singleOrNull { it.kind == SourceSetKind.MAIN }?.attributes?.get("kotlin.moduleName")
                    } else module.coordinates?.artifactId
                    if (moduleName == null) null else {
                        val proof = if (image.definitionCatalogue != null) image else {
                            val scratch = Files.createTempDirectory(lease.directory(), "main-definition-")
                            val input = image.definitionInput
                            val sourceImage = if (input != null) {
                                compileMainCatalogue(image, input, moduleName, scratch, workspace, proofClasspath, toolchain, cancellation)
                            } else bootstrapMain(context, model, module, main, ownMain, ownTest, external,
                                scratch, toolchain, cancellation, null, usesMainFriend, moduleName,
                                productionDependencies = productionDependencies)
                            (sourceImage as? MainImageCapture.Ready)?.image
                        }
                        if (proof == null || !sameClass(image.friendPath, proof.friendPath, owner)) null
                        else proof.definitionCatalogue?.let { catalogue ->
                            mainDefinition(saved, catalogue, owner, call, type)?.let { definition ->
                                val references = MixedKotlinReferences.fromOwnedTest(
                                    definition.location, catalogue, KotlinTestReferenceEvidence(
                                        image.classes, compiled.externalCallableUsages +
                                            compiled.callableReferences.orEmpty().mapNotNull { it.binaryFunction },
                                        compiled.externalTypeUsages, usesMainFriend,
                                    ),
                                )
                                definition to references
                            }
                        }
                    }
                }
            } else null
            if (cancellation.isCancellationRequested()) return cancelled()
            if (!outputsCurrent() || !current(image.fingerprints)) return unavailable("MAIN class evidence changed during analysis")
            val kotlinEvidence = kotlinTestImage?.fingerprints.orEmpty()
            if (!current(kotlinEvidence)) return kotlinTestStale().result
            if (javaTestImage != null && !current(javaTestImage.fingerprints)) return javaTestStale().result
            return MixedKotlinReadResult.Available(
                compiled, javaMain.map { it.path }.toSet(), null, image.evidence, testMainClasses = image.classes,
                importScope = imports, testMainDefinition = mainNavigation?.first, testMainReferences = mainNavigation?.second,
            )
        } catch (_: Exception) {
            return if (cancellation.isCancellationRequested()) cancelled() else unavailable("MAIN class evidence could not be captured safely")
        } finally {
            if (mainImageLease == null) lease.close()
        }
    }

    private fun sameClass(attested: Path, rebuilt: Path?, owner: String): Boolean {
        if (rebuilt == null) return false
        val name = owner.replace('.', '/') + ".class"
        return ZipFile(attested.toFile()).use { original ->
            ZipFile(rebuilt.toFile()).use { replay ->
                val expected = original.getEntry(name) ?: return false
                val actual = replay.getEntry(name) ?: return false
                expected.size in 1..MAX_BYTES && expected.size == actual.size &&
                    original.getInputStream(expected).use { left -> replay.getInputStream(actual).use { right ->
                        val size = expected.size.toInt() + 1
                        left.readNBytes(size).contentEquals(right.readNBytes(size))
                    } }
            }
        }
    }

    private fun mainDefinition(
        snapshot: ProjectSnapshot,
        catalogue: KotlinCompilerDiagnosticsResult.Available?,
        owner: String,
        call: KotlinCompilerExternalCallableUsage?,
        type: String?,
    ): KotlinDraftAssistPayload.Definition? {
        catalogue ?: return null
        val symbols = catalogue.symbols?.symbols ?: return null
        fun declaration(symbol: Symbol) = catalogue.declarations[symbol.id]
        val constructor = call?.callableName == "<init>"
        val selected = if (constructor || call == null) {
            if (constructor && (type != owner || call?.jvmDescriptor?.endsWith(")V") != true)) return null
            symbols.singleOrNull { symbol ->
                symbol.kind in setOf(Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.OBJECT) &&
                    declaration(symbol)?.jvmIdentity == owner
            }
        } else symbols.singleOrNull { symbol ->
            val binding = declaration(symbol) ?: return@singleOrNull false
            if (binding.jvmOwner != owner) return@singleOrNull false
            when (symbol.kind) {
                Symbol.Kind.FUNCTION -> binding.jvmName == call.callableName && binding.jvmDescriptor == call.jvmDescriptor
                Symbol.Kind.PROPERTY -> binding.plainPropertyKind == KotlinPlainPropertyKind.TOP_LEVEL &&
                    topLevelGetterName(symbol.name) == call.callableName &&
                    "()${binding.jvmDescriptor}" == call.jvmDescriptor
                else -> false
            }
        } ?: return null
        selected ?: return null
        val binding = declaration(selected) ?: return null
        // Constructors inherit accessibility from the compiler-proven class target.
        if (binding.visibility != KotlinDeclarationVisibility.INTERNAL || binding.isValueClass) return null
        val file = snapshot.files.singleOrNull { it.path == selected.location.path && it.languageId == "kotlin" } ?: return null
        val origin = KotlinDraftDefinitionOrigin.TEST_MAIN_KOTLIN_SAVED
        val property = selected.kind == Symbol.Kind.PROPERTY
        val identity = when {
            property -> null
            call != null -> JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, owner, call.callableName, call.jvmDescriptor)
            else -> JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
        }
        return KotlinDraftAssistPayload.Definition(selected.location, identity, KotlinDraftAssist.hash(listOf(file.content)), origin,
            propertyIdentity = if (property) KotlinDraftPropertyIdentity(owner, selected.name, binding.jvmDescriptor,
                selected.id.value, KotlinPlainPropertyKind.TOP_LEVEL) else null,
            sourceName = selected.name.takeIf { selected.kind == Symbol.Kind.FUNCTION && it != identity?.memberName })
    }

    internal fun topLevelGetterName(name: String): String =
        if (name.startsWith("is") && name.length > 2 && name[2] !in 'a'..'z') name
        else "get" + name.replaceFirstChar { if (it in 'a'..'z') it.uppercaseChar() else it }

    private sealed interface TestJavaImage {
        data class Ready(val jar: Path, val classes: Set<String>, val fingerprints: List<ClasspathEvidence>) : TestJavaImage
        data class Refused(val result: MixedKotlinReadResult.Refused) : TestJavaImage
        data object NeedsKotlin : TestJavaImage
    }

    private fun javaTestUnavailable(message: String) = TestJavaImage.Refused(
        MixedKotlinReadResult.Refused("kotlin.testJavaOutputsUnavailable", message),
    )

    private fun javaTestStale() = TestJavaImage.Refused(MixedKotlinReadResult.Refused(
        "kotlin.testJavaBinaryStale", "The owned Java TEST binaries differ from the saved-source javac replay",
    ))

    private fun javaTestAmbiguous() = TestJavaImage.Refused(MixedKotlinReadResult.Refused(
        "kotlin.testJavaBinaryAmbiguous", "The Java TEST class has competing binary origins",
    ))

    private fun ownsJavaTestSources(
        snapshot: ProjectSnapshot,
        providerId: String,
        moduleId: String,
        javaSetId: String,
        kotlinSetId: String,
        sources: List<SourceFile>,
    ): Boolean = sources.all { source ->
        val owners = snapshot.owningBuildSourceRoots(source.path).filter { it.providerId == providerId }
        source.path.fileName.toString() != "module-info.java" &&
            owners.any { it.module.id == moduleId && it.sourceSet.id == javaSetId && !it.generated } &&
            owners.all { it.module.id == moduleId && !it.generated && it.sourceSet.id in setOf(javaSetId, kotlinSetId) }
    }

    private fun verifyJavaTestImage(
        context: JavaBoundContext,
        model: BuildModel,
        module: BuildModule,
        kotlinTest: BuildSourceSet,
        javaTest: BuildSourceSet,
        javaSources: List<SourceFile>,
        external: List<Path>,
        ownMain: Set<Path>,
        ownTest: Set<Path>,
        main: MainImage,
        scratch: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        kotlinImage: KotlinTestImage.Ready?,
    ): TestJavaImage {
        val snapshot = context.snapshot
        val workspace = snapshot.workspace.root
        val failure = javaTestUnavailable("The owned Java TEST compiler scope and binary outputs must be attested")
        fun absolute(path: Path) = workspace.resolve(path).normalize()
        fun evidenceFor(path: Path, kind: ClasspathEvidenceKind = ClasspathEvidenceKind.ENTRY) =
            snapshot.classpathEvidence.singleOrNull { it.kind == kind && absolute(it.path) == path }
        fun current(evidence: List<ClasspathEvidence>) =
            evidence.all { ClasspathEvidence.capture(workspace, it.path, it.kind) == it }
        val javaEnvironment = context.view.environments[JavaEffectiveProjectContextProvider.key(model.providerId, module.id, javaTest.id)]
            ?: return failure
        val javaExternal = javaEnvironment.classpathEntries.map(::absolute).filterNot { it in ownMain || it in ownTest }
        val kotlinExternal = external.map(::absolute)
        if (javaExternal != kotlinExternal || javaEnvironment.sourceLevel !in 8..21 ||
            javaTest.jpmsModulePath?.entries.orEmpty().isNotEmpty() ||
            !ownsJavaTestSources(snapshot, model.providerId, module.id, javaTest.id, kotlinTest.id, javaSources)
        ) return failure
        val kotlinOutput = kotlinTest.attributes["kotlin.outputDirectory"]?.let { absolute(ProtocolPath.parseRelative(it)) }
        val outputs = javaTest.outputDirectories.map(::absolute).distinct().filterNot { it == kotlinOutput }
        val peers = model.modules.flatMap { peer -> peer.sourceSets.filter { set ->
            peer.id != module.id || set.id !in setOf(kotlinTest.id, javaTest.id)
        }.flatMap { it.outputDirectories } }.map(::absolute)
        if (outputs.isEmpty() || outputs.any { output -> !output.startsWith(workspace) ||
                peers.any { output.startsWith(it) || it.startsWith(output) }
            }
        ) return failure
        return try {
            val outputEvidence = outputs.map { evidenceFor(it) ?: return failure }
            if (outputEvidence.none { it.fingerprint != "missing" }) return failure
            val classpathEvidence = kotlinExternal.map { path ->
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || path != path.toRealPath() ||
                    !path.fileName.toString().endsWith(".jar", ignoreCase = true)) return failure
                val implicit = JarFile(path.toFile(), false).use { jar ->
                    jar.manifest?.mainAttributes?.getValue(Attributes.Name.CLASS_PATH)
                }
                if (!implicit.isNullOrBlank()) return failure
                val recorded = evidenceFor(path) ?: evidenceFor(path, ClasspathEvidenceKind.LOCAL_REPOSITORY_ARTIFACT)
                recorded?.takeUnless { it.fingerprint == "missing" } ?: return javaTestUnavailable(
                    "A Java TEST classpath JAR is absent from the bound build evidence",
                )
            }
            val name = if (System.getProperty("os.name").startsWith("Windows")) "javac.exe" else "javac"
            val javac = toolchain.jdkHome.resolve("bin").resolve(name).toRealPath()
            if (!javac.startsWith(toolchain.jdkHome.toRealPath())) return failure
            // Maven binds the SDK platform but does not export a separate javac file row.
            val compilerEvidence = evidenceFor(javac) ?: ClasspathEvidence.capture(workspace, javac, ClasspathEvidenceKind.ENTRY)
            val retained = outputEvidence + classpathEvidence + compilerEvidence
            if (!current(retained)) return javaTestStale()
            val existing = outputs.filter { Files.exists(it, NOFOLLOW_LINKS) }
            if (existing.any { !Files.isDirectory(it, NOFOLLOW_LINKS) || it != it.toRealPath() }) return failure
            val replay = SemanticWorkspaceOverlay.create(snapshot.copy(files = javaSources), maxFiles = 256, maxBytes = MAX_BYTES)
            replay.use { overlay ->
                val classpath = kotlinExternal + main.classpath + listOfNotNull(kotlinImage?.jar)
                if (classpath.any { File.pathSeparatorChar in it.toString() }) return failure
                val emptySources = Files.createTempDirectory(scratch, "empty-sources-")
                for (debug in listOf(listOf("-g"), emptyList())) {
                    val classes = Files.createTempDirectory(scratch, "java-test-")
                    val paths = javaSources.map { requireNotNull(overlay.toOverlayPath(it.path)) }
                    val compiled = compileJavaTest(javac, overlay.root, classes, emptySources, javaEnvironment.sourceLevel,
                        classpath, paths, debug, cancellation)
                    if (overlay.verifySourcesUnchanged().isNotEmpty()) return failure
                    if (!compiled) return if (kotlinImage == null && !cancellation.isCancellationRequested()) TestJavaImage.NeedsKotlin else failure
                    val jar = Files.createTempDirectory(scratch, "java-test-jar-").resolve("classes.jar")
                    val names = archive(listOf(classes), jar, cancellation)
                    if (names.isEmpty()) return failure
                    if (names.any(main.classes::contains) || kotlinImage?.classes?.any(names::contains) == true ||
                        MixedKotlinReadService.hasJavaClassCollision(jar, kotlinExternal, workspace)) {
                        return javaTestAmbiguous()
                    }
                    var equal = true
                    for (binary in names) {
                        val entry = binary.replace('.', '/') + ".class"
                        val fresh = classes.resolve(entry)
                        val candidates = existing.map { it.resolve(entry) }.filter { Files.exists(it, NOFOLLOW_LINKS) }
                        if (candidates.size > 1) return javaTestAmbiguous()
                        val built = candidates.singleOrNull()
                            ?: return javaTestUnavailable("An owned Java TEST class is missing from the captured compiler outputs")
                        if (!Files.isRegularFile(built, NOFOLLOW_LINKS) || built.toRealPath() != built) return failure
                        if (Files.size(fresh) != Files.size(built) || Files.mismatch(fresh, built) != -1L) equal = false
                    }
                    if (equal) {
                        if (!current(retained)) return javaTestStale()
                        return TestJavaImage.Ready(jar, names, retained + ClasspathEvidence.capture(workspace, jar, ClasspathEvidenceKind.ENTRY))
                    }
                }
            }
            javaTestStale()
        } catch (_: Exception) {
            failure
        }
    }

    private sealed interface KotlinTestImage {
        data class Ready(
            val jar: Path,
            val classes: Set<String>,
            val fingerprints: List<ClasspathEvidence>,
            val compiler: KotlinCompilerDiagnosticsResult.Available,
            val moduleName: String,
            val bootstrappedWithJavaSources: Boolean,
        ) : KotlinTestImage
        data class Refused(val result: MixedKotlinReadResult.Refused) : KotlinTestImage
    }

    private fun kotlinTestStale(message: String = "The owned Kotlin TEST binaries differ from the saved-source K2 replay") =
        KotlinTestImage.Refused(MixedKotlinReadResult.Refused("kotlin.testKotlinBinaryStale", message))

    private fun verifyKotlinTestImage(
        context: JavaBoundContext,
        model: BuildModel,
        module: BuildModule,
        test: BuildSourceSet,
        javaTest: BuildSourceSet,
        javaSources: List<SourceFile>,
        projected: ProjectSnapshot,
        compiler: KotlinCompilerDiagnostics,
        main: MainImage,
        external: List<Path>,
        scratch: Path,
        cancellation: SemanticCancellationToken,
    ): KotlinTestImage {
        val failure = KotlinTestImage.Refused(MixedKotlinReadResult.Refused(
            "kotlin.testKotlinOutputsUnavailable", "Java TEST dependencies need an independently reproducible Kotlin TEST image",
        ))
        val snapshot = context.snapshot
        val workspace = snapshot.workspace.root
        val (relativeOutput, moduleName) = when (model.providerId) {
            "gradle-effective-v1" -> {
                if (test.attributes["kotlin.compilerEvidenceAvailability"] != "complete") return failure
                val output = test.attributes["kotlin.outputDirectory"] ?: return failure
                ProtocolPath.parseRelative(output) to (test.attributes["kotlin.moduleName"] ?: return failure)
            }
            "maven-effective-v1" -> {
                val output = test.outputDirectories.singleOrNull() ?: return failure
                // kotlin-maven-plugin 2.0.21 test-compile inherits the effective moduleName default.
                output to (module.coordinates?.artifactId ?: return failure)
            }
            else -> return failure
        }
        if (moduleName.length !in 1..128 || '\u0000' in moduleName || relativeOutput !in test.outputDirectories) return failure
        val output = workspace.resolve(relativeOutput).normalize()
        val differentOwners = model.modules.flatMap { candidate ->
            candidate.sourceSets.filter { set -> candidate.id != module.id || set.id !in setOf(test.id, javaTest.id) }
                .flatMap { it.outputDirectories }
        }.map { workspace.resolve(it).normalize() }
        if (!output.startsWith(workspace) || differentOwners.any { output.startsWith(it) || it.startsWith(output) }) return failure
        val retained = snapshot.classpathEvidence.singleOrNull {
            it.kind == ClasspathEvidenceKind.ENTRY && workspace.resolve(it.path).normalize() == output
        } ?: return failure
        return try {
            if (retained.fingerprint == "missing" || !Files.isDirectory(output, NOFOLLOW_LINKS) || output.toRealPath() != output) {
                return failure
            }
            fun current() = ClasspathEvidence.capture(workspace, retained.path, retained.kind) == retained
            if (!current()) return kotlinTestStale()
            val jar = Files.createTempDirectory(scratch, "owned-kotlin-test-").resolve("classes.jar")
            var classes: Set<String> = emptySet()
            val retainClasses: (Path) -> Unit = { output ->
                classes = archive(listOf(output), jar, cancellation)
            }
            val isolated = compiler.analyzeWithAdditionalClasspathAndCompiledOutput(
                projected, main.classpath, moduleName, retainClasses,
            )
            val bootstrap = isolated is KotlinCompilerDiagnosticsResult.Available &&
                isolated.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
            val input = if (bootstrap) projected.copy(files = projected.files + javaSources) else projected
            val compiled = if (bootstrap && !cancellation.isCancellationRequested()) {
                compiler.analyzeWithJavaSourcesAndCompiledOutput(
                    input, javaSources.map(SourceFile::path), main.classpath, moduleName, retainClasses,
                )
            } else isolated
            if (cancellation.isCancellationRequested() || classes.isEmpty() ||
                compiled !is KotlinCompilerDiagnosticsResult.Available || (!bootstrap && compiled.symbolFailure != null) ||
                compiled.attestation.snapshotHash != input.hash || compiled.attestation.process == null ||
                compiled.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return failure
            if (classes.any(main.classes::contains) || MixedKotlinReadService.hasJavaClassCollision(jar, external, workspace)) {
                return KotlinTestImage.Refused(MixedKotlinReadResult.Refused(
                    "kotlin.testKotlinBinaryAmbiguous", "The Kotlin TEST class has competing binary origins",
                ))
            }
            val identical = ZipFile(jar.toFile()).use { archive ->
                archive.entries().asSequence().all { entry ->
                    val built = output.resolve(ProtocolPath.parseRelative(entry.name))
                    Files.isRegularFile(built, NOFOLLOW_LINKS) && built.toRealPath() == built &&
                        Files.size(built) == entry.size &&
                        Files.newInputStream(built, NOFOLLOW_LINKS).use { actual ->
                            archive.getInputStream(entry).use { fresh ->
                                actual.readNBytes(entry.size.toInt() + 1).contentEquals(fresh.readNBytes(entry.size.toInt() + 1))
                            }
                        }
                }
            }
            if (!identical || !current()) return kotlinTestStale()
            KotlinTestImage.Ready(jar, classes,
                listOf(retained, ClasspathEvidence.capture(workspace, jar, ClasspathEvidenceKind.ENTRY)), compiled, moduleName, bootstrap)
        } catch (_: Exception) {
            failure
        }
    }

    private fun compileJavaTest(
        javac: Path,
        root: Path,
        output: Path,
        sourcePath: Path,
        release: Int,
        classpath: List<Path>,
        sources: List<Path>,
        debug: List<String>,
        cancellation: SemanticCancellationToken,
    ): Boolean {
        if (cancellation.isCancellationRequested()) return false
        val arguments = listOf("-J-Xmx256m", "-J-XX:-UsePerfData", "-J-Djava.io.tmpdir=$root",
            "-proc:none", "-implicit:none", "-encoding", "UTF-8", "--release", release.toString(),
            "-sourcepath", sourcePath.toString(), "-classpath", classpath.joinToString(File.pathSeparator),
            "-d", output.toString()) + debug + sources.map(Path::toString)
        ExternalSemanticProcessManager(1).use { manager ->
            manager.launch(SemanticProcessSpec(
                id = "kotlin-java-test-attestation", executable = javac, workingDirectory = root, arguments = arguments,
                limits = SemanticProcessLimits(maxStdoutBytes = 64 * 1024L, maxStderrBytes = 64 * 1024),
            )).use { process ->
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while (!process.awaitExit(100)) {
                    if (cancellation.isCancellationRequested() || System.nanoTime() >= deadline) return false
                }
                return process.exitCode == 0 && !process.stderrTruncated()
            }
        }
    }

    private fun gradleMainClassesVisible(module: BuildModule, workspace: Path, visibleMain: Set<Path>): Boolean {
        val main = module.sourceSets.singleOrNull { it.kind == SourceSetKind.MAIN } ?: return false
        return listOf("java.classOutputDirectory", "kotlin.outputDirectory").all { key ->
            val output = main.attributes[key]?.let(Path::of) ?: return false
            workspace.resolve(output).normalize() in visibleMain
        }
    }

    /** Recognize only the module's own Kotlin MAIN image as an effective friend of TEST. */
    internal fun hasMainFriendPath(
        provider: String,
        module: BuildModule,
        test: BuildSourceSet,
        workspace: Path,
        visibleMain: Set<Path>,
    ): Boolean {
        if (provider == "maven-effective-v1") {
            return module.attributes["kotlin.testUsesMainFriendPath"] == "true" && test.outputDirectories.isNotEmpty()
        }
        if (provider != "gradle-effective-v1") return false
        val main = module.sourceSets.singleOrNull { it.kind == SourceSetKind.MAIN } ?: return false
        val kotlinOutput = main.attributes["kotlin.outputDirectory"]?.let(Path::of)?.normalize() ?: return false
        if (workspace.resolve(kotlinOutput).normalize() !in visibleMain) return false
        val count = test.attributes["kotlin.friendPath.count"]?.toIntOrNull()?.takeIf { it in 1..16 } ?: return false
        val friends = (0 until count).map { index ->
            test.attributes["kotlin.friendPath.$index"]?.let(Path::of)?.normalize() ?: return false
        }
        val own = main.outputDirectories.map(Path::normalize).toSet() +
            listOfNotNull(module.attributes["gradle.mainArtifact"]?.takeIf(String::isNotBlank)?.let(Path::of)?.normalize())
        return kotlinOutput in friends && friends.all(own::contains)
    }

    private fun mainImage(
        workspace: Path, classpath: List<Path>, classes: Set<String>, evidence: MixedKotlinJavaEvidence,
        friendPath: Path? = null,
    ): MainImageCapture.Ready = MainImageCapture.Ready(MainImage(
        classpath, classes, evidence,
        classpath.map { ClasspathEvidence.capture(workspace, it, ClasspathEvidenceKind.ENTRY) },
        friendPath = friendPath,
    ))

    /** Uses the exact disposable MAIN images of the references query, never the project's output tree. */
    fun references(
        context: JavaBoundContext,
        model: BuildModel,
        module: BuildModule,
        kotlinOutput: Path,
        javaClasspath: List<Path>,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        productionDependencies: KotlinDownstreamPublicTypeRename.ProductionDependencyArchives? = null,
    ): KotlinTestReferenceEvidence? {
        val snapshot = context.snapshot
        val workspace = snapshot.workspace.root
        val kotlinModel = snapshot.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        } ?: return null
        val projectedModule = kotlinModel.modules.singleOrNull { it.attributes["baseModelProvider"] == model.providerId &&
            it.attributes["baseModuleId"] == module.id } ?: return null
        val projected = projectedModule.sourceSets.singleOrNull { owned ->
            module.sourceSets.any { it.id == owned.id && (it.kind == SourceSetKind.TEST ||
                model.providerId == "maven-effective-v1" && it.kind == SourceSetKind.CUSTOM && it.attributes["visibility"] == "test") }
        } ?: return null
        val test = module.sourceSets.single { it.id == projected.id }
        val javaTest = if (test.kind == SourceSetKind.TEST) test else module.sourceSets.singleOrNull {
            it.kind == SourceSetKind.TEST && it.outputDirectories.isNotEmpty() &&
                it.outputDirectories.toSet() == test.outputDirectories.toSet()
        } ?: return null
        val environment = context.view.environments[JavaEffectiveProjectContextProvider.key(model.providerId, module.id, test.id)]
            ?: return null
        val ownedOutputs = module.sourceSets.flatMap { it.outputDirectories }.map { workspace.resolve(it).normalize() }.toSet()
        if (productionDependencies?.visibleToTest(model, module, test, environment, workspace) == false) return null
        val replaced = ownedOutputs + productionDependencies?.replacedOutputs.orEmpty()
        val external = environment.classpathEntries.filterNot { workspace.resolve(it).normalize() in replaced }
        if (external.any { workspace.resolve(it).normalize().startsWith(workspace) }) return null
        val dependencies = productionDependencies?.archives.orEmpty()
        if (dependencies.any { MixedKotlinReadService.hasJavaClassCollision(it, external, workspace) }) return null
        val tests = snapshot.files.filter { it.languageId == "kotlin" && it.path.toString().endsWith(".kt") &&
            projected.sourceRoots.any(it.path::startsWith) }
        if (tests.isEmpty() || tests.any { file -> projected.generatedSourceRoots.any(file.path::startsWith) } ||
            snapshot.files.any { it.languageId == "java" && javaTest.sourceRoots.any(it.path::startsWith) }
        ) return null
        val testSet = test.copy(classpathEntries = external, moduleDependencies = emptyList())
        val scoped = KotlinJvmBuildModelIntegration.attach(snapshot.copy(
            files = tests,
            buildModels = listOf(model.copy(modules = listOf(module.copy(sourceSets = listOf(testSet))))),
        ), toolchain)
        return runCatching {
            val scratch = Files.createTempDirectory("refactorkit-kotlin-test-references-")
            try {
                val kotlinJar = scratch.resolve("kotlin-main.jar")
                val mainClasses = archive(listOf(kotlinOutput.toRealPath()), kotlinJar, cancellation)
                val mainClasspath = javaClasspath + listOf(kotlinJar)
                if (mainClasses.isEmpty() || cancellation.isCancellationRequested() ||
                    mainClasspath.any { MixedKotlinReadService.hasJavaClassCollision(it, external + dependencies, workspace) }
                ) return null
                val visibleMain = environment.compileClasspath.filter { it.moduleId == module.id }
                    .map { workspace.resolve(it.path).normalize() }.toSet()
                if (model.providerId == "gradle-effective-v1" && !gradleMainClassesVisible(module, workspace, visibleMain)) {
                    return null
                }
                val usesMainFriend = hasMainFriendPath(model.providerId, module, test, workspace, visibleMain)
                val compiler = KotlinCompilerDiagnostics(toolchain).withCancellation(cancellation)
                val testCompiler = if (usesMainFriend) {
                    compiler.withEphemeralFriendPath(kotlinJar).withBinaryCallableReferences()
                } else compiler
                val compiled = testCompiler.analyzeWithAdditionalClasspath(scoped, mainClasspath + dependencies)
                    as? KotlinCompilerDiagnosticsResult.Available ?: return null
                if (cancellation.isCancellationRequested() || compiled.attestation.snapshotHash != scoped.hash ||
                    compiled.attestation.process == null || compiled.symbolFailure != null ||
                    compiled.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
                ) return null
                KotlinTestReferenceEvidence(
                    mainClasses, compiled.externalCallableUsages +
                        compiled.callableReferences.orEmpty().mapNotNull { it.binaryFunction },
                    compiled.externalTypeUsages, usesMainFriend,
                )
            } finally {
                OwnedTemporaryTree.delete(scratch)
            }
        }.getOrNull()
    }

    private fun bootstrapMain(
        context: JavaBoundContext,
        model: BuildModel,
        module: BuildModule,
        main: List<BuildSourceSet>,
        ownMain: Set<Path>,
        ownTest: Set<Path>,
        testClasspath: List<Path>,
        scratch: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        propertyQuery: KotlinPropertyImportQuery?,
        usesMainFriend: Boolean,
        definitionModuleName: String? = null,
        captureDefinitionInput: Boolean = false,
        productionDependencies: KotlinDownstreamPublicTypeRename.ProductionDependencyArchives? = null,
    ): MainImageCapture {
        val failure = MainImageCapture.Refused(bootstrapUnavailable())
        val saved = KotlinJvmBuildModelIntegration.attach(context.snapshot, toolchain)
        val workspace = saved.workspace.root
        val javaMain = main.singleOrNull { it.kind == SourceSetKind.MAIN } ?: return failure
        val kotlinMain = main.singleOrNull { set ->
            set.kind == SourceSetKind.CUSTOM && set.outputDirectories.toSet() == javaMain.outputDirectories.toSet()
        } ?: javaMain.takeIf { main.size == 1 } ?: return failure
        fun environment(set: BuildSourceSet) =
            context.view.environments[JavaEffectiveProjectContextProvider.key(model.providerId, module.id, set.id)]
        val javaEnvironment = environment(javaMain) ?: return failure
        val kotlinEnvironment = environment(kotlinMain) ?: return failure
        if (javaEnvironment.sourceLevel !in 8..21 || javaEnvironment.sourceLevel != kotlinEnvironment.sourceLevel) return failure
        val kotlinScope = saved.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        }?.modules?.singleOrNull { it.attributes["baseModelProvider"] == model.providerId &&
            it.attributes["baseModuleId"] == module.id
        }?.sourceSets?.singleOrNull { it.id == kotlinMain.id } ?: return failure
        val kotlinSources = saved.files.filter { it.languageId == "kotlin" && it.path.toString().endsWith(".kt") &&
            kotlinScope.sourceRoots.any(it.path::startsWith) }
        val javaSources = saved.files.filter { it.languageId == "java" && javaMain.sourceRoots.any(it.path::startsWith) }
        val generated = javaMain.generatedSourceRoots + kotlinMain.generatedSourceRoots
        if (javaSources.size > 256 || kotlinSources.isEmpty() ||
            (javaSources + kotlinSources).any { file -> generated.any(file.path::startsWith) } ||
            (javaMain.moduleDependencies + kotlinMain.moduleDependencies).any {
                it.targetModuleId != module.id && it.targetModuleId !in productionDependencies?.moduleIds.orEmpty()
            }
        ) return failure
        val replaced = ownMain + productionDependencies?.replacedOutputs.orEmpty()
        fun classpath(env: JavaBuildSourceSetContext) = env.classpathEntries
            .filterNot { workspace.resolve(it).normalize() in replaced }
        val javaClasspath = classpath(javaEnvironment)
        val kotlinClasspath = classpath(kotlinEnvironment)
        val proofClasspath = testClasspath + productionDependencies?.archives.orEmpty()
        if ((javaClasspath + kotlinClasspath).any {
                val path = workspace.resolve(it).normalize()
                path in ownTest || path.startsWith(workspace)
            }
        ) return failure
        val dependencies = productionDependencies?.archives.orEmpty()
        val compiler = KotlinCompilerDiagnostics(toolchain).withCancellation(cancellation).withEphemeralClasspath(dependencies)
        val kotlinSet = kotlinMain.copy(classpathEntries = kotlinClasspath, moduleDependencies = emptyList())
        val kotlin = KotlinJvmBuildModelIntegration.attach(saved.copy(
            files = javaSources + kotlinSources,
            buildModels = listOf(model.copy(modules = listOf(module.copy(sourceSets = listOf(kotlinSet))))),
        ), toolchain)
        if (javaSources.isEmpty()) {
            return bootstrapKotlinOnlyMain(
                kotlin, scratch, workspace, proofClasspath, compiler, cancellation, usesMainFriend,
                definitionModuleName, captureDefinitionInput, propertyQuery,
            )
        }
        val stdlib = compiler.semanticStandardLibrary() ?: return failure
        val java = saved.copy(files = javaSources, modules = listOf(Module(
            module.id, workspace.resolve(module.root), javaMain.sourceRoots, javaClasspath + dependencies + listOf(stdlib),
            languageSettings = mapOf("java.sourceLevel" to javaEnvironment.sourceLevel.toString()),
        )))
        var captured: MainImageCapture = failure
        val bootstrap = KotlinSavedJvmCompiler.bootstrapJavaWithKotlinOutput(compiler, kotlin, java,
            canCompile = { !cancellation.isCancellationRequested() }, cancellation = cancellation,
        ) { javaJar, kotlinOutput ->
            val kotlinJar = scratch.resolve("kotlin-main.jar")
            val kotlinClasses = archive(listOf(kotlinOutput.toRealPath()), kotlinJar, cancellation)
            val javaClasses = ZipFile(javaJar.toFile()).use { jar ->
                jar.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".class") }
                    .map { it.name.removeSuffix(".class").replace('/', '.') }.toSet()
            }
            if (javaClasses.isEmpty() || kotlinClasses.isEmpty()) return@bootstrapJavaWithKotlinOutput
            if (javaClasses.any(kotlinClasses::contains) ||
                MixedKotlinReadService.hasJavaClassCollision(javaJar, proofClasspath, workspace) ||
                MixedKotlinReadService.hasJavaClassCollision(kotlinJar, proofClasspath, workspace)
            ) {
                captured = MainImageCapture.Refused(MixedKotlinReadResult.Refused("kotlin.testMainBinaryAmbiguous",
                    "The TEST classpath contains a competing MAIN binary origin"))
                return@bootstrapJavaWithKotlinOutput
            }
            // ECJ owns and deletes its evidence JAR when the bootstrap callback returns.
            val retainedJava = scratch.resolve("java-main.jar")
            Files.copy(javaJar, retainedJava)
            if (Files.mismatch(javaJar, retainedJava) != -1L) return@bootstrapJavaWithKotlinOutput
            captured = mainImage(workspace, listOf(retainedJava, kotlinJar), javaClasses + kotlinClasses,
                MixedKotlinJavaEvidence.SAVED_MAIN_SOURCE_CLASSES, friendPath = kotlinJar.takeIf { usesMainFriend })
        }
        val mainKotlin = bootstrap.kotlin as? KotlinCompilerDiagnosticsResult.Available ?: return failure
        if (mainKotlin.attestation.snapshotHash != kotlin.hash || mainKotlin.attestation.process == null ||
            mainKotlin.diagnostics.any { it.severity == Diagnostic.Severity.ERROR } ||
            bootstrap.java !is JavaEphemeralCompilationResult.Available
        ) return failure
        val ready = captured as? MainImageCapture.Ready ?: return captured
        val definitionInput = if (definitionModuleName != null || captureDefinitionInput) {
            MainDefinitionInput(kotlin.copy(files = kotlinSources), dependencies + listOf(scratch.resolve("java-main.jar")))
        } else null
        if (definitionModuleName != null && definitionInput != null) {
            return compileMainCatalogue(ready.image, definitionInput, definitionModuleName, scratch, workspace, proofClasspath, toolchain, cancellation)
        }
        val properties = mainPropertyImports(
            propertyQuery, kotlin.copy(files = kotlinSources), scratch.resolve("kotlin-main.jar"),
            listOf(scratch.resolve("java-main.jar")), compiler, cancellation,
        )
        return ready.copy(image = ready.image.copy(propertyImports = properties, definitionInput = definitionInput))
    }

    private fun bootstrapKotlinOnlyMain(
        sources: ProjectSnapshot,
        scratch: Path,
        workspace: Path,
        testClasspath: List<Path>,
        compiler: KotlinCompilerDiagnostics,
        cancellation: SemanticCancellationToken,
        usesMainFriend: Boolean,
        definitionModuleName: String?,
        captureDefinitionCatalogue: Boolean,
        propertyQuery: KotlinPropertyImportQuery?,
    ): MainImageCapture {
        val failure = MainImageCapture.Refused(bootstrapUnavailable())
        val captureCatalogue = definitionModuleName != null || captureDefinitionCatalogue
        val producer = if (captureCatalogue) compiler.withPropertyNavigation() else compiler
        val jar = scratch.resolve("kotlin-main.jar")
        var classes = emptySet<String>()
        val catalogue = producer.analyzeWithAdditionalClasspathAndCompiledOutput(
            sources, emptyList(), definitionModuleName ?: "main",
        ) { output -> classes = archive(listOf(output), jar, cancellation) } as? KotlinCompilerDiagnosticsResult.Available
            ?: return failure
        if (cancellation.isCancellationRequested() || classes.isEmpty() || catalogue.attestation.snapshotHash != sources.hash ||
            catalogue.attestation.process == null || catalogue.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
        ) return failure
        if (MixedKotlinReadService.hasJavaClassCollision(jar, testClasspath, workspace)) {
            return MainImageCapture.Refused(MixedKotlinReadResult.Refused("kotlin.testMainBinaryAmbiguous",
                "The TEST classpath contains a competing MAIN binary origin"))
        }
        val image = mainImage(workspace, listOf(jar), classes, MixedKotlinJavaEvidence.SAVED_MAIN_SOURCE_CLASSES,
            friendPath = jar.takeIf { usesMainFriend })
        val properties = mainPropertyImports(propertyQuery, sources, jar, emptyList(), compiler, cancellation)
        return image.copy(image = image.image.copy(propertyImports = properties,
            definitionCatalogue = catalogue.takeIf { captureCatalogue && it.symbolFailure == null }))
    }

    private fun mainPropertyImports(
        propertyQuery: KotlinPropertyImportQuery?,
        sources: ProjectSnapshot,
        kotlinArchive: Path,
        javaClasspath: List<Path>,
        compiler: KotlinCompilerDiagnostics,
        cancellation: SemanticCancellationToken,
    ): Map<String, Set<JdtJavaJvmIdentity>> {
        return if (propertyQuery?.extension == true && !cancellation.isCancellationRequested()) {
            KotlinImportCatalog.compiledExtensionProperties(kotlinArchive,
                KotlinImportQuery(propertyQuery.name, KotlinImportKind.EXTENSION_PROPERTY, propertyQuery.writable),
                cancellation,
            ).orEmpty()
        } else if (propertyQuery != null && !cancellation.isCancellationRequested()) {
            val catalogue = compiler.withImportBindings().withExternalJavaFieldBindings()
                .analyzeWithAdditionalClasspath(sources, javaClasspath)
                as? KotlinCompilerDiagnosticsResult.Available
            if (catalogue?.attestation?.process != null && catalogue.attestation.snapshotHash == sources.hash &&
                catalogue.symbolFailure == null && catalogue.diagnostics.none { it.severity == Diagnostic.Severity.ERROR }
            ) {
                KotlinImportCatalog.importableMembers(
                    catalogue, KotlinImportQuery(propertyQuery.name, KotlinImportKind.PROPERTY, propertyQuery.writable),
                )
            } else emptyMap()
        } else emptyMap()
    }

    private fun compileMainCatalogue(
        image: MainImage,
        input: MainDefinitionInput,
        moduleName: String,
        scratch: Path,
        workspace: Path,
        testClasspath: List<Path>,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MainImageCapture {
        val failure = MainImageCapture.Refused(bootstrapUnavailable())
        val jar = scratch.resolve("named-kotlin-main.jar")
        var classes = emptySet<String>()
        // The MAIN catalogue has its own source scope. A TEST cursor probe is invalid in this compilation.
        val compiler = KotlinCompilerDiagnostics(toolchain).withCancellation(cancellation).withPropertyNavigation()
        val catalogue = compiler.analyzeWithAdditionalClasspathAndCompiledOutput(
            input.sources, input.classpath, moduleName,
        ) { output -> classes = archive(listOf(output), jar, cancellation) } as? KotlinCompilerDiagnosticsResult.Available
            ?: return failure
        if (classes.isEmpty() || catalogue.attestation.snapshotHash != input.sources.hash ||
            catalogue.attestation.process == null || catalogue.symbolFailure != null ||
            catalogue.diagnostics.any { it.severity == Diagnostic.Severity.ERROR } ||
            MixedKotlinReadService.hasJavaClassCollision(jar, testClasspath, workspace)
        ) return failure
        return MainImageCapture.Ready(image.copy(friendPath = jar, definitionCatalogue = catalogue))
    }

    private fun propertiesMatchingOutput(
        sourceImage: MainImage,
        outputArchive: Path,
    ): Map<String, Set<JdtJavaJvmIdentity>> {
        if (sourceImage.propertyImports.values.none { rows -> rows.any { it.kind == JdtJavaJvmIdentityKind.FIELD } }) {
            return sourceImage.propertyImports
        }
        // The bootstrap retains the Kotlin archive after the Java archive. TEST uses the captured build output.
        return JarFile(sourceImage.classpath.last().toFile(), false).use { compiledSource ->
            JarFile(outputArchive.toFile(), false).use { capturedOutput ->
                fun field(jar: JarFile, binding: JdtJavaJvmIdentity) = jar.getJarEntry(
                    binding.ownerBinaryName.replace('.', '/') + ".class",
                )?.let { entry ->
                    val bytes = jar.getInputStream(entry).use { it.readNBytes((MAX_BYTES + 1).toInt()) }
                    if (bytes.size > MAX_BYTES) null else KotlinBinaryConstantSignatures.read(
                        bytes, binding.ownerBinaryName, binding.memberName,
                    )?.field
                }
                sourceImage.propertyImports.mapValues { (_, bindings) ->
                    bindings.filterTo(linkedSetOf()) { binding ->
                        binding.kind != JdtJavaJvmIdentityKind.FIELD ||
                            field(compiledSource, binding)?.let { it == field(capturedOutput, binding) } == true
                    }
                }.filterValues { it.isNotEmpty() }
            }
        }
    }

    private fun compileTest(
        compiler: KotlinCompilerDiagnostics,
        project: ProjectSnapshot,
        mainClasspath: List<Path>,
        namedDiagnostics: Boolean,
    ): KotlinCompilerDiagnosticsResult = if (namedDiagnostics) {
        compiler.analyzeWithNamedDiagnostics(project, mainClasspath)
    } else compiler.analyzeWithAdditionalClasspath(project, mainClasspath)

    private fun importScope(
        compiler: KotlinCompilerDiagnostics,
        project: ProjectSnapshot,
        external: List<Path>,
        mainImage: MainImage,
        cancellation: SemanticCancellationToken,
        javaImportMember: KotlinJavaImportQuery?,
        currentMainImages: () -> Boolean,
    ): KotlinImportCompileScope? {
        val standardLibrary = compiler.semanticStandardLibrary() ?: return null
        val mainTypes = KotlinImportCatalog.topLevelClassVisibility(mainImage.classpath, cancellation) ?: return null
        val javaFunctions = KotlinImportCatalog.javaStaticMembers(mainImage.classpath, javaImportMember, cancellation) ?: return null
        val savedMainExtensionProbe = mainImage.savedMainExtensionClasspath?.let { classpath ->
            val probeCompiler = mainImage.savedMainExtensionFriendPath?.let(compiler::withEphemeralFriendPath) ?: compiler
            fun(path: Path, text: String): KotlinCompilerDiagnosticsResult.Available? {
                if (cancellation.isCancellationRequested() || !currentMainImages()) return null
                val draft = KotlinDraftAssist.withSource(project, path, text)
                val result = compileTest(probeCompiler, draft, classpath, namedDiagnostics = true)
                    as? KotlinCompilerDiagnosticsResult.Available ?: return null
                return result.takeIf {
                    !cancellation.isCancellationRequested() && currentMainImages() &&
                        it.attestation.snapshotHash == draft.hash && it.attestation.process != null &&
                        it.symbolFailure == null && it.diagnostics.none { diagnostic ->
                            diagnostic.severity == Diagnostic.Severity.ERROR
                        }
                }
            }
        }
        return KotlinImportCompileScope(emptySet(), project.files.map { it.path }.toSet(),
            external + listOf(standardLibrary), testMainTypes = mainTypes,
            workspaceDependencyMembers = mainImage.propertyImports, javaStaticMembers = javaFunctions,
            savedMainExtensionProbe = savedMainExtensionProbe,
            testMainExtensionSetterBindings = mainImage.extensionSetterBindings)
    }

    internal fun archive(
        outputs: List<Path>, target: Path, cancellation: SemanticCancellationToken, compiledJava: Path? = null,
    ): Set<String> {
        val entries = mutableSetOf<String>()
        var bytes = 0L
        var visited = 0
        JarOutputStream(Files.newOutputStream(target)).use { jar ->
            fun append(entry: String, size: Long, open: () -> java.io.InputStream) {
                require(entries.add(entry) && size in 1..(MAX_BYTES - bytes))
                val contents = open().use { it.readNBytes(size.toInt() + 1) }
                require(contents.size.toLong() == size)
                bytes += size
                jar.putNextEntry(JarEntry(entry).apply { time = 0 })
                jar.write(contents)
                jar.closeEntry()
            }
            for (root in outputs) {
                require(Files.isDirectory(root, NOFOLLOW_LINKS) && root.toRealPath() == root)
                val paths = Files.walk(root).use { it.limit(MAX_ENTRIES + 1L).toList().sorted() }
                for (path in paths) {
                    require(!cancellation.isCancellationRequested() && ++visited <= MAX_ENTRIES && !Files.isSymbolicLink(path))
                    if (Files.isDirectory(path, NOFOLLOW_LINKS)) continue
                    val entry = ProtocolPath.serialize(root.relativize(path))
                    if (!entry.endsWith(".class") && !(entry.startsWith("META-INF/") && entry.endsWith(".kotlin_module"))) continue
                    require(Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toRealPath() == path)
                    append(entry, Files.size(path)) { Files.newInputStream(path, NOFOLLOW_LINKS) }
                }
            }
            if (compiledJava != null) {
                require(Files.isRegularFile(compiledJava, NOFOLLOW_LINKS) && compiledJava.toRealPath() == compiledJava)
                JarFile(compiledJava.toFile(), false).use { source ->
                    val classes = source.entries().asSequence().take(MAX_ENTRIES + 1).sortedBy { it.name }
                    for (entry in classes) {
                        require(!cancellation.isCancellationRequested() && ++visited <= MAX_ENTRIES && !entry.isDirectory)
                        require(entry.name.endsWith(".class") && ProtocolPath.serialize(ProtocolPath.parseRelative(entry.name)) == entry.name)
                        append(entry.name, entry.size) { source.getInputStream(entry) }
                    }
                }
            }
        }
        return entries.filter { it.endsWith(".class") }.map { it.removeSuffix(".class").replace('/', '.') }.toSet()
    }
}
