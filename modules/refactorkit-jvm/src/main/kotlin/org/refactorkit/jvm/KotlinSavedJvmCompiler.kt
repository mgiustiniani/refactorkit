package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.Module
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.java.JavaEffectiveProjectContextProvider
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path

/** Supplies only source-built, disposable Java classes to saved Kotlin refactorings. */
internal object KotlinSavedJvmCompiler {
    data class Evaluation<T>(val value: T, val javaOutputHash: String?)

    fun <T> evaluate(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        selectionPath: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureInitializerExpressions: Boolean = false,
        propertyNavigation: Boolean = false,
        captureOrdinaryCommentRanges: Boolean = false,
        captureTypeAliasBindings: Boolean = false,
        captureBinaryCallableReferences: Boolean = false,
        allowFunctionTypeAliases: Boolean = false,
        action: (KotlinLanguageAdapter) -> T,
    ): Evaluation<T> {
        fun requireActive() {
            if (cancellation.isCancellationRequested()) {
                throw JavaContextAuthorityException("intelligence.cancelled", "Kotlin move preview was cancelled")
            }
            context.authority.requireCurrent()
        }
        requireActive()
        val compiler = KotlinCompilerDiagnostics(toolchain).let {
            val configured = if (captureInitializerExpressions) it.withInitializerExpressions() else it
            val properties = if (propertyNavigation) configured.withPropertyNavigation() else configured
            val comments = if (captureOrdinaryCommentRanges) properties.withOrdinaryCommentRanges() else properties
            val aliasBindings = if (captureTypeAliasBindings) comments.withTypeAliasBindings() else comments
            val references = if (captureBinaryCallableReferences) aliasBindings.withBinaryCallableReferences() else aliasBindings
            if (allowFunctionTypeAliases) references.withFunctionTypeAliases() else references
        }
        val java = localJavaSnapshot(context, snapshot, selectionPath)
        if (java.files.isEmpty()) {
            val result = action(KotlinLanguageAdapter(compiler))
            requireActive()
            return Evaluation(result, null)
        }

        val kotlinClasspath = snapshot.buildModels.single { it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID }
            .modules.flatMap { module -> module.sourceSets.flatMap { it.classpathEntries } } +
            listOfNotNull(compiler.semanticStandardLibrary())
        var result: Result<T>? = null
        val bootstrap = bootstrapJava(compiler, snapshot, java, canCompile = { requireActive(); true }) { javaJar ->
            result = runCatching {
                if (MixedKotlinReadService.hasJavaClassCollision(javaJar, java.modules.single().classpathEntries + kotlinClasspath, snapshot.workspace.root)) {
                    throw JavaContextAuthorityException("kotlin.mixedJavaBinaryAmbiguous",
                        "Saved Java declarations also exist on the compile classpath")
                }
                action(KotlinLanguageAdapter(compiler.withEphemeralClasspath(listOf(javaJar))))
            }
        }
        requireActive()
        val diagnostic = when (val kotlin = bootstrap.kotlin) {
            is KotlinCompilerDiagnosticsResult.Refused -> kotlin.reason
            is KotlinCompilerDiagnosticsResult.Error -> kotlin.failure
            is KotlinCompilerDiagnosticsResult.Available -> if (kotlin.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) {
                kotlin.symbolFailure ?: kotlin.diagnostics.first { it.severity == Diagnostic.Severity.ERROR }
            } else null
        }
        if (diagnostic != null) throw JavaContextAuthorityException(diagnostic.code ?: "kotlin.moveJavaEvidenceUnavailable", diagnostic.message)
        val compiled = when (val observed = bootstrap.java) {
            is JavaEphemeralCompilationResult.Available -> observed
            is JavaEphemeralCompilationResult.Refused -> throw JavaContextAuthorityException(observed.code, observed.message)
            null -> throw JavaContextAuthorityException("kotlin.moveJavaEvidenceUnavailable", "The Kotlin compiler could not stage Java source bindings")
        }
        return Evaluation(checkNotNull(result).getOrThrow(), compiled.outputHash)
    }

    data class JavaBootstrap(
        val kotlin: KotlinCompilerDiagnosticsResult,
        val java: JavaEphemeralCompilationResult?,
    )

    /** Compiles saved Java against new disposable Kotlin classes built with Java source visibility. */
    fun bootstrapJava(
        compiler: KotlinCompilerDiagnostics,
        kotlinSnapshot: ProjectSnapshot,
        javaSnapshot: ProjectSnapshot,
        canCompile: () -> Boolean,
        cancellation: SemanticCancellationToken? = null,
        consumer: (Path) -> Unit,
    ): JavaBootstrap = bootstrapJavaWithKotlinOutput(compiler, kotlinSnapshot, javaSnapshot, canCompile, cancellation) { java, _ ->
        consumer(java)
    }

    /** Keeps both compiler outputs alive for a dependent source set. */
    fun bootstrapJavaWithKotlinOutput(
        compiler: KotlinCompilerDiagnostics,
        kotlinSnapshot: ProjectSnapshot,
        javaSnapshot: ProjectSnapshot,
        canCompile: () -> Boolean,
        cancellation: SemanticCancellationToken? = null,
        consumer: (javaJar: Path, kotlinOutput: Path) -> Unit,
    ): JavaBootstrap {
        var java: JavaEphemeralCompilationResult? = null
        val javaPaths = javaSnapshot.files.filter { it.languageId == "java" }.map { it.path }
        val kotlin = compiler.analyzeWithJavaSourcesAndCompiledOutput(kotlinSnapshot, javaPaths) { kotlinOutput ->
            if (canCompile()) {
                val module = javaSnapshot.modules.single()
                val inputs = javaSnapshot.copy(modules = listOf(module.copy(classpathEntries = module.classpathEntries + listOf(kotlinOutput))))
                java = JavaEphemeralCompiler(cancellation = cancellation).compile(inputs) { consumer(it, kotlinOutput) }
            }
        }
        return JavaBootstrap(kotlin, java)
    }

    internal fun localJavaSnapshot(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
    ): ProjectSnapshot {
        fun unavailable(): Nothing = throw JavaContextAuthorityException("kotlin.moveJavaEvidenceUnavailable",
            "Kotlin move requires a qualified, non-generated local Java main source set")
        val owner = snapshot.owningBuildSourceRoots(path).singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && !it.generated && it.modelStatus == BuildModelStatus.AVAILABLE
        } ?: unavailable()
        val provider = owner.module.attributes["baseModelProvider"]
        val model = snapshot.buildModels.singleOrNull {
            it.providerId == provider && it.providerId in setOf("maven-effective-v1", "gradle-effective-v1")
        } ?: unavailable()
        val module = model.modules.singleOrNull { it.id == owner.module.attributes["baseModuleId"] } ?: unavailable()
        val selected = module.sourceSets.singleOrNull { it.id == owner.sourceSet.id } ?: unavailable()
        val main = when {
            selected.kind == SourceSetKind.MAIN -> selected
            model.providerId == "maven-effective-v1" && selected.attributes["visibility"] == "main" ->
                module.sourceSets.singleOrNull { it.kind == SourceSetKind.MAIN && it.outputDirectories.isNotEmpty() &&
                    it.outputDirectories.toSet() == selected.outputDirectories.toSet() } ?: unavailable()
            else -> unavailable()
        }
        val environment = context.view.environments[JavaEffectiveProjectContextProvider.key(model.providerId, module.id, main.id)]
            ?: unavailable()
        val sources = snapshot.files.filter {
            it.languageId == "java" && main.sourceRoots.any(it.path::startsWith) && environment.sourceRoots.any(it.path::startsWith)
        }
        if (sources.size > 256 || sources.any { file -> file.path.fileName.toString() == "module-info.java" ||
                main.generatedSourceRoots.any(file.path::startsWith) } ||
            sources.isNotEmpty() && environment.sourceLevel !in 8..21
        ) unavailable()
        val workspace = snapshot.workspace.root
        val ownedOutputs = main.outputDirectories.map { workspace.resolve(it).normalize() }.toSet()
        val classpath = environment.classpathEntries.filterNot { workspace.resolve(it).normalize() in ownedOutputs }
        if (sources.isNotEmpty() && classpath.any { workspace.resolve(it).normalize().startsWith(workspace) }) unavailable()
        return snapshot.copy(files = sources, modules = listOf(
            Module(module.id, workspace.resolve(module.root), main.sourceRoots, classpath,
                languageSettings = mapOf("java.sourceLevel" to environment.sourceLevel.toString())),
        ))
    }

    fun withoutOwnOutputs(snapshot: ProjectSnapshot, javaBindingPath: Path? = null): ProjectSnapshot {
        val kotlinProvider = KotlinJvmBuildModelProjector.PROVIDER_ID
        val kotlinModel = snapshot.buildModels.singleOrNull { it.providerId == kotlinProvider } ?: return snapshot
        val root = snapshot.workspace.root
        val ownOutputs = kotlinModel.modules.flatMap { it.sourceSets }.flatMap { it.outputDirectories }
            .map { root.resolve(it).normalize() }.toSet()
        val selectedGradleOutputs = javaBindingPath?.let { path ->
            snapshot.owningBuildSourceRoots(path).singleOrNull {
                it.providerId == kotlinProvider && it.module.attributes["baseModelProvider"] == "gradle-effective-v1"
            }?.sourceSet?.outputDirectories?.map { root.resolve(it).normalize() }?.toSet()
        }.orEmpty()
        // The fresh K2 output is the only owned bytecode used to bind Java constructions.
        return snapshot.copy(buildModels = snapshot.buildModels.map { model ->
            val excluded = when (model.providerId) {
                kotlinProvider, "maven-effective-v1" -> ownOutputs
                "gradle-effective-v1" -> selectedGradleOutputs
                else -> emptySet()
            }
            if (excluded.isEmpty()) model else model.copy(
                modules = model.modules.map { module ->
                    module.copy(sourceSets = module.sourceSets.map { sourceSet ->
                        sourceSet.copy(
                            classpathEntries = sourceSet.classpathEntries.filterNot { root.resolve(it).normalize() in excluded },
                            runtimeClasspathEntries = sourceSet.runtimeClasspathEntries.filterNot { root.resolve(it).normalize() in excluded },
                        )
                    })
                },
            )
        })
    }
}
