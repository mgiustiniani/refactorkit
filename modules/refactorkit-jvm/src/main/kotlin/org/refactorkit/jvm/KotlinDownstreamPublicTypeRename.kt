package org.refactorkit.jvm

import org.refactorkit.core.BuildModel
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildModule
import org.refactorkit.core.BuildSourceSet
import org.refactorkit.core.DependencyScope
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.Symbol
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaBuildSourceSetContext
import org.refactorkit.java.JavaEffectiveProjectContextProvider
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticAnalyzer
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

data class KotlinDownstreamMainReferenceScope(
    val buildModelProviderId: String,
    val ownerModuleId: String,
    val ownerSourceSetId: String,
    val consumerModuleId: String,
    val javaSourceSetId: String,
    val kotlinSourceSetId: String,
)

/** Proves a public Kotlin type across one evaluated, direct MAIN module dependency. */
internal object KotlinDownstreamPublicTypeRename {
    private const val CONSTRUCTOR = "(I)V"
    private val compileScopes = setOf(DependencyScope.COMPILE, DependencyScope.PROVIDED)

    data class Evidence(
        val bindings: KotlinJavaPublicTypeRenamePlanner.SavedBindings,
        val scope: KotlinDownstreamMainReferenceScope,
    )

    fun prove(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        declarationPath: Path,
        identity: JdtJavaJvmIdentity,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Evidence? {
        if (identity.kind != JdtJavaJvmIdentityKind.TYPE || cancellation.isCancellationRequested()) return null
        val pair = scopedPair(context, snapshot, declarationPath, fromConsumer = false) ?: return null
        if (pair.application.files.none { it.languageId == "java" } || pair.competingClass(identity.ownerBinaryName)) return null

        val compiler = KotlinCompilerDiagnostics(toolchain)
        var consumer: ConsumerBindings? = null
        val owner = compiler.compileLibrary(pair.library, cancellation) { jar, classes ->
            if (identity.ownerBinaryName in classes) {
                consumer = proveConsumer(compiler, pair.application, jar, identity, cancellation)
            }
        } ?: return null
        val declaration = ownedClass(owner, identity.ownerBinaryName) ?: return null
        if (declaration.path != declarationPath) return null
        val uses = consumer ?: return null
        return Evidence(
            KotlinJavaPublicTypeRenamePlanner.SavedBindings(
                declaration, uses.kotlinTypes, uses.javaTypes, CONSTRUCTOR, uses.kotlinConstructors, uses.javaConstructors,
            ),
            pair.scope,
        )
    }

    fun definition(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult? {
        val pair = scopedPair(context, context.snapshot, cursor.path, fromConsumer = true) ?: return null
        val compiler = KotlinCompilerDiagnostics(toolchain)
        var captured: KotlinCompilerDiagnosticsResult.Available? = null
        var identity: JdtJavaJvmIdentity? = null
        var refusal: MixedKotlinReadResult.Refused? = null
        val owner = compiler.compileLibrary(pair.library, cancellation) { jar, classes ->
            val candidate = compiler.analyzeWithAdditionalClasspath(pair.application, listOf(jar)).clean()
                ?: return@compileLibrary
            val binding = definitionBinding(candidate, cursor, classes) ?: return@compileLibrary
            refusal = when {
                pair.competingClass(binding.ownerBinaryName) -> ambiguousDefinition()
                else -> verifyVisibleConstructor(pair.visibleOutputs, jar, binding.ownerBinaryName)
            }
            captured = candidate
            identity = binding
        } ?: return null
        refusal?.let { return it }
        val binding = identity ?: return null
        val declaration = ownedClass(owner, binding.ownerBinaryName) ?: return null
        return MixedKotlinReadResult.Available(
            captured ?: return null, emptySet(), null, MixedKotlinJavaEvidence.NO_JAVA_SOURCES,
            upstreamDefinition = KotlinUpstreamDefinition.Available(
                declaration, binding, KotlinUpstreamDefinitionOrigin.KOTLIN_SOURCE,
            ),
        )
    }

    fun draftDiagnostics(
        context: JavaBoundContext,
        draft: ProjectSnapshot,
        path: Path,
        documents: Set<Path>,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult? {
        val pair = scopedPair(context, draft, path, fromConsumer = true, allowUnrelatedModules = true) ?: return null
        val libraryPaths = pair.library.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet()
        val applicationPaths = pair.application.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet()
        if (path !in documents || path !in applicationPaths || documents.none { it in libraryPaths } ||
            documents.any { !it.toString().endsWith(".kt") || it !in libraryPaths && it !in applicationPaths }
        ) return null

        val compiler = KotlinCompilerDiagnostics(toolchain).withDraftDiagnosticRanges()
        var analysis: KotlinCompilerDiagnosticsResult? = null
        val library = compiler.compileLibrary(pair.library, cancellation) { jar, classes ->
            if (classes.none(pair::competingClass)) {
                analysis = compiler.analyzeWithAdditionalClasspath(pair.application, listOf(jar))
            }
        }
        if (cancellation.isCancellationRequested()) return MixedKotlinReadResult.Refused(
            "intelligence.cancelled", "Interactive semantic query was cancelled",
        )
        val result = analysis?.takeIf { library != null } ?: return MixedKotlinReadResult.Refused(
            "kotlin.draftMainDependencyUnavailable", "The Kotlin MAIN dependency draft could not be compiled with a unique classpath origin",
        )
        return MixedKotlinReadResult.Available(
            result, emptySet(), null, MixedKotlinJavaEvidence.NO_JAVA_SOURCES,
            draftMainDependencyScope = pair.scope,
        )
    }

    private fun definitionBinding(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        cursor: SourceLocation,
        classes: Set<String>,
    ): JdtJavaJvmIdentity? {
        fun contains(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val constructors = compiler.externalCallableUsages.filter {
            it.callableName == "<init>" && contains(it.location)
        }.distinct()
        if (constructors.isNotEmpty()) {
            val call = constructors.singleOrNull()?.takeIf { it.jvmOwner in classes && it.jvmDescriptor == CONSTRUCTOR }
                ?: return null
            return JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, call.jvmOwner, call.callableName, call.jvmDescriptor)
        }

        val owner = compiler.externalTypeUsages.filter { contains(it.location) }.map { it.jvmBinaryName }
            .distinct().singleOrNull()?.takeIf { it in classes } ?: return null
        return JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
    }

    private fun KotlinCompilerDiagnostics.compileLibrary(
        library: ProjectSnapshot,
        cancellation: SemanticCancellationToken,
        consume: (Path, Set<String>) -> Unit,
    ): KotlinCompilerDiagnosticsResult.Available? = analyzeWithCompiledOutput(library) { output ->
        if (!cancellation.isCancellationRequested()) {
            val jar = output.parent.resolve(".refactorkit-downstream-library.jar")
            val classes = KotlinTestSourceReads.archive(listOf(output), jar, cancellation)
            consume(jar, classes)
        }
    }.clean()

    private fun ownedClass(compiler: KotlinCompilerDiagnosticsResult.Available, owner: String): SourceLocation? {
        val symbols = compiler.symbols?.symbols ?: return null
        val type = symbols.singleOrNull {
            it.kind == Symbol.Kind.CLASS && compiler.declarations[it.id]?.jvmIdentity == owner
        } ?: return null
        val declaration = compiler.declarations[type.id] ?: return null
        if (!declaration.isTopLevelDeclaration || declaration.visibility != KotlinDeclarationVisibility.PUBLIC ||
            declaration.isDataClass || declaration.isValueClass || declaration.isSealedClass
        ) return null
        val constructor = symbols.filter { it.kind == Symbol.Kind.CONSTRUCTOR }.mapNotNull { compiler.declarations[it.id] }
            .singleOrNull { it.jvmOwner == owner } ?: return null
        if (constructor.visibility != KotlinDeclarationVisibility.PUBLIC || constructor.jvmName != "<init>" ||
            constructor.jvmDescriptor != CONSTRUCTOR
        ) return null
        return type.location
    }

    private fun verifyVisibleConstructor(
        outputs: List<Path>,
        jar: Path,
        owner: String,
    ): MixedKotlinReadResult.Refused? {
        val identity = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, owner, "<init>", CONSTRUCTOR)
        val entry = owner.replace('.', '/') + ".class"
        fun stale() = MixedKotlinReadResult.Refused(
            "kotlin.upstreamKotlinDefinitionStale", "The visible upstream binary disagrees with the saved Kotlin constructor signatures",
        )
        return try {
            val fresh = KotlinUpstreamJavaDefinition.signatures(jar, entry, identity) ?: return stale()
            val observed = outputs.mapNotNull { output ->
                val signatures = KotlinUpstreamJavaDefinition.signatures(output, entry, identity)
                if (signatures == null && Files.isRegularFile(output, NOFOLLOW_LINKS)) return stale()
                signatures
            }
            when {
                observed.size > 1 -> ambiguousDefinition()
                observed.singleOrNull()?.let { it != fresh } == true -> stale()
                else -> null
            }
        } catch (_: Exception) {
            stale()
        }
    }

    private fun ambiguousDefinition() = MixedKotlinReadResult.Refused(
        "kotlin.upstreamKotlinDefinitionAmbiguous", "The upstream Kotlin type has competing compile classpath origins",
    )

    private data class ScopedPair(
        val library: ProjectSnapshot,
        val application: ProjectSnapshot,
        val visibleOutputs: List<Path>,
        val scope: KotlinDownstreamMainReferenceScope,
    ) {
        fun competingClass(owner: String): Boolean =
            KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(library, owner) ||
                KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(application, owner)
    }

    private fun scopedPair(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        fromConsumer: Boolean,
        allowUnrelatedModules: Boolean = false,
    ): ScopedPair? {
        val kotlinModel = snapshot.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        } ?: return null
        val ownership = snapshot.owningBuildSourceRoots(path).singleOrNull {
            it.providerId == kotlinModel.providerId && !it.generated
        } ?: return null
        val provider = ownership.module.attributes["baseModelProvider"] ?: return null
        val model = snapshot.buildModels.singleOrNull {
            it.providerId == provider && it.status == BuildModelStatus.AVAILABLE &&
                it.providerId in setOf("maven-effective-v1", "gradle-effective-v1")
        } ?: return null
        val selected = mainScope(model, ownership.module, ownership.sourceSet) ?: return null
        val peer = kotlinModel.modules.filter {
            it != ownership.module && it.attributes["baseModelProvider"] == provider
        }.flatMap { projected ->
            projected.sourceSets.mapNotNull { mainScope(model, projected, it) }
        }.singleOrNull { !allowUnrelatedModules || it.module.id in selected.compileDependencies() } ?: return null
        val (library, application) = if (fromConsumer) peer to selected else selected to peer
        if (library.compileDependencies().isNotEmpty() || application.compileDependencies() != setOf(library.module.id)) return null

        val root = snapshot.workspace.root
        val libraryOutputs = library.outputs().map { root.resolve(it).normalize() }.toSet()
        val appJava = environment(context, provider, application.module, application.java) ?: return null
        val appKotlin = environment(context, provider, application.module, application.baseKotlin) ?: return null
        if (listOf(appJava, appKotlin).any { environment ->
                val ownedOutputs = environment.compileClasspath.filter { root.resolve(it.path).normalize() in libraryOutputs }
                if (ownedOutputs.isNotEmpty()) {
                    ownedOutputs.none { it.moduleId == library.module.id && it.dependencyScope in compileScopes }
                } else {
                    // Effective Maven exposes the reactor source roots before its first build.
                    provider != "maven-effective-v1" || !environment.sourceRoots.containsAll(library.kotlin.sourceRoots)
                }
            }) return null
        val librarySnapshot = project(context, snapshot, model, kotlinModel, library, emptySet()) ?: return null
        val appSnapshot = project(context, snapshot, model, kotlinModel, application, libraryOutputs) ?: return null
        if (librarySnapshot.files.any { it.languageId == "java" } ||
            appSnapshot.files.none { it.languageId == "kotlin" }
        ) return null
        val visibleOutputs = (appJava.compileClasspath + appKotlin.compileClasspath)
            .filter { it.moduleId == library.module.id && it.dependencyScope in compileScopes }
            .map { root.resolve(it.path).normalize() }.filter { it in libraryOutputs }.distinct()
        return ScopedPair(librarySnapshot, appSnapshot, visibleOutputs, KotlinDownstreamMainReferenceScope(
            provider, library.module.id, library.baseKotlin.id, application.module.id,
            application.java.id, application.baseKotlin.id,
        ))
    }

    private data class ConsumerBindings(
        val kotlinTypes: Set<SourceLocation>,
        val javaTypes: Set<SourceLocation>,
        val kotlinConstructors: Set<SourceLocation>,
        val javaConstructors: Set<SourceLocation>,
    )

    private fun proveConsumer(
        compiler: KotlinCompilerDiagnostics,
        app: ProjectSnapshot,
        libraryJar: Path,
        type: JdtJavaJvmIdentity,
        cancellation: SemanticCancellationToken,
    ): ConsumerBindings? {
        var java: JdtJavaSemanticAnalysisResult? = null
        val kotlin = compiler.analyzeWithAdditionalClasspathAndCompiledOutput(app, listOf(libraryJar)) { kotlinOutput ->
            if (!cancellation.isCancellationRequested()) {
                java = JdtJavaSemanticAnalyzer().analyze(app, cancellation, listOf(libraryJar, kotlinOutput))
            }
        }.clean() ?: return null
        val javaBindings = java?.takeIf { it.warnings.isEmpty() } ?: return null
        val constructor = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, type.ownerBinaryName, "<init>", CONSTRUCTOR)
        val kotlinConstructors = kotlin.externalCallableUsages.filter {
            it.jvmOwner == constructor.ownerBinaryName && it.callableName == constructor.memberName &&
                it.jvmDescriptor == constructor.descriptor
        }.map { it.location }.toSet()
        val javaConstructors = javaBindings.invocations.filter { !it.methodBindingRecovered && it.methodJvmIdentity == constructor }
            .map { SourceLocation(it.path, it.nameRange) }.toSet()
        if (kotlinConstructors.isEmpty() || javaConstructors.isEmpty()) return null
        val kotlinTypes = kotlin.externalTypeUsages.filter { it.jvmBinaryName == type.ownerBinaryName }
            .map { it.location }.toSet() - kotlinConstructors
        val javaTypes = javaBindings.bindingUses.filter { it.jvmIdentity == type && it.isKotlinBinaryOwner && !it.recovered }
            .map { SourceLocation(it.path, it.sourceRange) }.toSet() - javaConstructors
        return ConsumerBindings(kotlinTypes, javaTypes, kotlinConstructors, javaConstructors)
    }

    private fun mainScope(model: BuildModel, projected: BuildModule, kotlin: BuildSourceSet): MainScope? {
        val module = model.modules.singleOrNull { it.id == projected.attributes["baseModuleId"] } ?: return null
        val base = module.sourceSets.singleOrNull { it.id == kotlin.id } ?: return null
        val java = when {
            base.kind == SourceSetKind.MAIN -> base
            model.providerId == "maven-effective-v1" && base.kind == SourceSetKind.CUSTOM &&
                base.attributes["visibility"] == "main" -> module.sourceSets.singleOrNull {
                    it.kind == SourceSetKind.MAIN && it.outputDirectories.isNotEmpty() &&
                        it.outputDirectories.toSet() == base.outputDirectories.toSet()
                }
            else -> null
        } ?: return null
        return MainScope(module, projected, java, base, kotlin)
    }

    private fun project(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        model: BuildModel,
        kotlinModel: BuildModel,
        scope: MainScope,
        replaced: Set<Path>,
    ): ProjectSnapshot? {
        val root = snapshot.workspace.root
        val removed = replaced + scope.outputs().map { root.resolve(it).normalize() }
        fun external(paths: List<Path>) = paths.filterNot { root.resolve(it).normalize() in removed }.distinct()
        val javaPaths = external(environment(context, model.providerId, scope.module, scope.java)?.classpathEntries ?: return null)
        val kotlinPaths = external(environment(context, model.providerId, scope.module, scope.baseKotlin)?.classpathEntries ?: return null)
        if ((javaPaths + kotlinPaths).any { root.resolve(it).normalize().startsWith(root) }) return null
        val files = snapshot.files.filter { file ->
            when (file.languageId) {
                "java" -> scope.java.sourceRoots.any(file.path::startsWith)
                "kotlin" -> scope.kotlin.sourceRoots.any(file.path::startsWith)
                else -> false
            }
        }
        if (files.any { file -> file.path.fileName.toString() == "module-info.java" ||
                snapshot.owningBuildSourceRoots(file.path).any { it.generated }
            }) return null
        val mainSets = listOf(scope.java, scope.baseKotlin).distinct().map { set ->
            val paths = if (set == scope.java) javaPaths else kotlinPaths
            set.copy(classpathEntries = paths, moduleDependencies = emptyList(),
                resolvedArtifacts = set.resolvedArtifacts.filter { it.path in paths })
        }
        val kotlinSet = scope.kotlin.copy(classpathEntries = kotlinPaths, moduleDependencies = emptyList())
        return snapshot.copy(files = files, buildModels = listOf(
            model.copy(modules = listOf(scope.module.copy(sourceSets = mainSets))),
            kotlinModel.copy(modules = listOf(scope.projected.copy(sourceSets = listOf(kotlinSet)))),
        ))
    }

    private fun environment(context: JavaBoundContext, provider: String, module: BuildModule, set: BuildSourceSet): JavaBuildSourceSetContext? =
        context.view.environments[JavaEffectiveProjectContextProvider.key(provider, module.id, set.id)]
            ?.takeIf { !it.testSource && it.sourceLevel in 8..21 }

    private data class MainScope(
        val module: BuildModule,
        val projected: BuildModule,
        val java: BuildSourceSet,
        val baseKotlin: BuildSourceSet,
        val kotlin: BuildSourceSet,
    ) {
        fun outputs() = java.outputDirectories + baseKotlin.outputDirectories + kotlin.outputDirectories +
            listOfNotNull(module.attributes["gradle.mainArtifact"]?.takeIf(String::isNotBlank)?.let(Path::of))

        fun compileDependencies() = (java.moduleDependencies + baseKotlin.moduleDependencies)
            .filter { it.scope in compileScopes }.map { it.targetModuleId }.toSet()
    }

    private fun KotlinCompilerDiagnosticsResult.clean(): KotlinCompilerDiagnosticsResult.Available? =
        (this as? KotlinCompilerDiagnosticsResult.Available)?.takeIf {
            it.attestation.process != null && it.symbolFailure == null &&
                it.diagnostics.none { diagnostic -> diagnostic.severity == Diagnostic.Severity.ERROR }
        }
}
