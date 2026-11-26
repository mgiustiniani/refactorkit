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
        val kotlinModel = snapshot.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        } ?: return null
        val ownership = snapshot.owningBuildSourceRoots(declarationPath).singleOrNull {
            it.providerId == kotlinModel.providerId && !it.generated
        } ?: return null
        val provider = ownership.module.attributes["baseModelProvider"] ?: return null
        val model = snapshot.buildModels.singleOrNull {
            it.providerId == provider && it.status == BuildModelStatus.AVAILABLE &&
                it.providerId in setOf("maven-effective-v1", "gradle-effective-v1")
        } ?: return null
        val library = mainScope(model, ownership.module, ownership.sourceSet) ?: return null
        val applications = kotlinModel.modules.filter {
            it != ownership.module && it.attributes["baseModelProvider"] == provider
        }.flatMap { projected ->
            projected.sourceSets.mapNotNull { mainScope(model, projected, it) }
        }
        val application = applications.singleOrNull() ?: return null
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
            appSnapshot.files.none { it.languageId == "java" } ||
            appSnapshot.files.none { it.languageId == "kotlin" } ||
            KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(librarySnapshot, identity.ownerBinaryName) ||
            KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(appSnapshot, identity.ownerBinaryName)
        ) return null

        val compiler = KotlinCompilerDiagnostics(toolchain)
        val classFile = identity.ownerBinaryName.replace('.', '/') + ".class"
        var consumer: ConsumerBindings? = null
        val ownerCompilation = compiler.analyzeWithCompiledOutput(librarySnapshot) { output ->
            if (!cancellation.isCancellationRequested() && Files.isRegularFile(output.resolve(classFile))) {
                val libraryJar = output.parent.resolve(".refactorkit-downstream-library.jar")
                val classes = KotlinTestSourceReads.archive(listOf(output), libraryJar, cancellation)
                if (identity.ownerBinaryName in classes) {
                    consumer = proveConsumer(compiler, appSnapshot, libraryJar, identity, cancellation)
                }
            }
        }.clean() ?: return null
        val name = identity.ownerBinaryName.substringAfterLast('.')
        val symbols = ownerCompilation.symbols?.symbols ?: return null
        val target = symbols.singleOrNull { it.kind == Symbol.Kind.CLASS && it.name == name } ?: return null
        val declaration = ownerCompilation.declarations[target.id] ?: return null
        if (target.location.path != declarationPath || !declaration.isTopLevelDeclaration ||
            declaration.visibility != KotlinDeclarationVisibility.PUBLIC || declaration.jvmIdentity != identity.ownerBinaryName ||
            declaration.isDataClass || declaration.isValueClass || declaration.isSealedClass
        ) return null
        val constructor = symbols.filter { it.kind == Symbol.Kind.CONSTRUCTOR }.mapNotNull { ownerCompilation.declarations[it.id] }
            .singleOrNull { it.jvmOwner == identity.ownerBinaryName } ?: return null
        if (constructor.visibility != KotlinDeclarationVisibility.PUBLIC || constructor.jvmName != "<init>" ||
            constructor.jvmDescriptor != CONSTRUCTOR
        ) return null
        val uses = consumer ?: return null
        return Evidence(
            KotlinJavaPublicTypeRenamePlanner.SavedBindings(
                target.location, uses.kotlinTypes, uses.javaTypes, CONSTRUCTOR, uses.kotlinConstructors, uses.javaConstructors,
            ),
            KotlinDownstreamMainReferenceScope(
                provider, library.module.id, library.baseKotlin.id, application.module.id,
                application.java.id, application.baseKotlin.id,
            ),
        )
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
