package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.Diagnostic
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
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.jar.JarFile
import java.util.zip.ZipFile

enum class MixedKotlinJavaEvidence(val protocolId: String) {
    NO_JAVA_SOURCES("no-java-sources"),
    SAVED_SOURCE_CLASSES("saved-source-classes"),
    CHECKED_JAVA_CONSUMER("checked-java-consumer"),
    KOTLIN_ERRORS_BEFORE_JAVA("kotlin-errors-before-java"),
}

sealed interface MixedKotlinReadResult {
    data class Available(
        val compiler: KotlinCompilerDiagnosticsResult,
        val javaPaths: Set<Path>,
        val javaOutputHash: String?,
        val javaEvidence: MixedKotlinJavaEvidence,
        val kotlinBinaries: KotlinReferenceBinaries? = null,
    ) : MixedKotlinReadResult

    data class Refused(val code: String, val message: String) : MixedKotlinReadResult
}

/** Bind Kotlin reads to Java classes compiled from the same saved source set. */
object MixedKotlinReadService {
    fun analyze(
        context: JavaBoundContext,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureReferenceBinaries: Boolean = false,
    ): MixedKotlinReadResult = analyzeSnapshot(context, context.snapshot, path, toolchain, cancellation, captureReferenceBinaries)

    fun analyzeDraft(
        context: JavaBoundContext,
        draft: ProjectSnapshot,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureLocalVariables: Boolean = false,
        captureExternalJavaFields: Boolean = false,
        namedDiagnostics: Boolean = false,
    ): MixedKotlinReadResult {
        val saved = context.snapshot
        require(draft.workspace == saved.workspace && draft.buildModels == saved.buildModels &&
            draft.classpathEvidence == saved.classpathEvidence) { "Draft must preserve the bound project context" }
        return analyzeSnapshot(context, draft, path, toolchain, cancellation, captureReferenceBinaries = false,
            captureLocalVariables = captureLocalVariables, captureExternalJavaFields = captureExternalJavaFields,
            namedDiagnostics = namedDiagnostics)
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
        namedDiagnostics: Boolean = false,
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
        val javaSet = when {
            sourceSet.kind == SourceSetKind.MAIN -> sourceSet
            provider == "maven-effective-v1" && sourceSet.kind == SourceSetKind.CUSTOM &&
                sourceSet.attributes["visibility"] == "main" -> module.sourceSets.singleOrNull {
                    it.kind == SourceSetKind.MAIN && it.outputDirectories.isNotEmpty() &&
                        it.outputDirectories.toSet() == sourceSet.outputDirectories.toSet()
                }
            else -> null
        } ?: return unavailable("Mixed JVM reads require main source sets with the same owned compiler outputs")
        val environment = context.view.environments[JavaEffectiveProjectContextProvider.key(provider, module.id, javaSet.id)]
            ?: return unavailable("The selected Kotlin source has no bound Java compiler environment")
        val kotlinEnvironment = context.view.environments[JavaEffectiveProjectContextProvider.key(provider, module.id, sourceSet.id)]
            ?: return unavailable("The selected Kotlin source has no bound Kotlin compiler classpath")
        if (environment.sourceLevel !in 8..21 || environment.sourceLevel != kotlinEnvironment.sourceLevel ||
            context.view.sdk.none { it.platformHome == toolchain.jdkHome }) {
            return unavailable("The Java compiler environment is incompatible with the Kotlin toolchain")
        }

        val javaSources = snapshot.files.filter { file ->
            file.languageId == "java" && javaSet.sourceRoots.any(file.path::startsWith) &&
                environment.sourceRoots.any(file.path::startsWith)
        }
        val kotlinSources = snapshot.files.filter { file ->
            file.languageId == "kotlin" && file.path.toString().endsWith(".kt") &&
                kotlinOwner.sourceSet.sourceRoots.any(file.path::startsWith)
        }
        val generatedRoots = javaSet.generatedSourceRoots + sourceSet.generatedSourceRoots
        if ((javaSources + kotlinSources).any { file -> generatedRoots.any(file.path::startsWith) }) {
            return unavailable("Bound Kotlin reads require non-generated sources")
        }

        val workspace = snapshot.workspace.root
        val ownOutputs = sourceSet.outputDirectories.map { workspace.resolve(it).normalize() }.toSet()
        val compilerSet = sourceSet.copy(
            classpathEntries = kotlinEnvironment.classpathEntries.filterNot { workspace.resolve(it).normalize() in ownOutputs },
        )
        if (compilerSet.classpathEntries.size > 128) return unavailable("The Kotlin compiler classpath exceeds the read limit")
        val javaModule = Module(module.id, workspace.resolve(module.root), javaSet.sourceRoots, environment.classpathEntries,
            languageSettings = mapOf("java.sourceLevel" to environment.sourceLevel.toString()))
        val scoped = snapshot.copy(
            files = javaSources + kotlinSources, modules = listOf(javaModule),
            buildModels = listOf(model.copy(modules = listOf(module.copy(sourceSets = listOf(compilerSet))))),
        )
        val kotlinSnapshot = KotlinJvmBuildModelIntegration.attach(scoped, toolchain)
        val compiler = KotlinCompilerDiagnostics(toolchain, captureLocalVariables, captureExternalJavaFields)
        val evaluatedModuleName = if (provider == "gradle-effective-v1") {
            sourceSet.attributes["kotlin.moduleName"]
        } else module.attributes["java.maven.artifactId"]
        val referenceModuleName = evaluatedModuleName?.takeIf {
            captureReferenceBinaries && it.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}"))
        }
        var kotlinBinaries: KotlinReferenceBinaries? = null
        fun compileKotlin(javaClasspath: List<Path>): KotlinCompilerDiagnosticsResult {
            if (referenceModuleName == null) {
                if (namedDiagnostics) return compiler.analyzeWithNamedDiagnostics(kotlinSnapshot, javaClasspath)
                return if (javaClasspath.isEmpty()) compiler.analyze(kotlinSnapshot)
                    else compiler.analyzeWithAdditionalClasspath(kotlinSnapshot, javaClasspath)
            }
            return compiler.analyzeWithAdditionalClasspathAndCompiledOutput(
                kotlinSnapshot, javaClasspath, referenceModuleName,
            ) { output ->
                val kotlinOutput = sourceSet.attributes["kotlin.outputDirectory"]
                val ownedOutputs = sourceSet.outputDirectories
                    .filter { provider == "maven-effective-v1" || org.refactorkit.core.ProtocolPath.serialize(it) == kotlinOutput }
                    .map { workspace.resolve(it).normalize() }.toSet()
                val mainArtifact = module.attributes["gradle.mainArtifact"]?.takeIf(String::isNotBlank)
                    ?.let { workspace.resolve(it).normalize() }?.takeIf { it.startsWith(workspace) }
                kotlinBinaries = KotlinReferenceBinaries(
                    provider, module.id, ownedOutputs, mainArtifact, MixedKotlinReferences.fingerprints(output),
                )
            }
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
                result, emptySet(), null, MixedKotlinJavaEvidence.NO_JAVA_SOURCES, kotlinBinaries,
            )
        }
        var result: KotlinCompilerDiagnosticsResult? = null
        var binaryCollision = false
        val java = JavaEphemeralCompiler().compile(scoped) { javaJar ->
            if (!cancellation.isCancellationRequested()) {
                binaryCollision = hasJavaClassCollision(javaJar, compilerSet.classpathEntries, workspace)
                if (!binaryCollision) {
                    result = compileKotlin(listOf(javaJar))
                }
            }
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        if (java is JavaEphemeralCompilationResult.Refused) {
            if (java.code == "jvm.javaCompilationFailed") {
                kotlinBeforeJava(scoped, kotlinSnapshot, compiler, ownOutputs, compilerSet.classpathEntries, cancellation)
                    ?.let { return it }
            }
            return MixedKotlinReadResult.Refused(java.code, java.message)
        }
        if (binaryCollision) return ambiguousJavaBinary()
        val captured = result?.takeIf { it.attestation.snapshotHash == kotlinSnapshot.hash }
            ?: return unavailable("The Kotlin compiler returned no scope-bound evidence")
        return MixedKotlinReadResult.Available(
            captured, javaSources.map { it.path }.toSet(), (java as JavaEphemeralCompilationResult.Available).outputHash,
            MixedKotlinJavaEvidence.SAVED_SOURCE_CLASSES, kotlinBinaries,
        )
    }

    private fun kotlinBeforeJava(
        snapshot: ProjectSnapshot,
        kotlinSnapshot: ProjectSnapshot,
        compiler: KotlinCompilerDiagnostics,
        ownOutputs: Set<Path>,
        kotlinClasspath: List<Path>,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinReadResult? {
        val workspace = snapshot.workspace.root
        val module = snapshot.modules.single()
        val cleanClasspath = module.classpathEntries.filterNot { workspace.resolve(it).normalize() in ownOutputs }
        if ((cleanClasspath + kotlinClasspath).any { workspace.resolve(it).normalize().startsWith(workspace) }) {
            return null
        }
        var java: JavaEphemeralCompilationResult? = null
        var binaryCollision = false
        val kotlin = compiler.analyzeWithNamedDiagnosticsAndCompiledOutput(kotlinSnapshot) { compiledKotlin ->
            if (!cancellation.isCancellationRequested()) {
                val javaSnapshot = snapshot.copy(
                    modules = listOf(module.copy(classpathEntries = cleanClasspath + listOf(compiledKotlin))),
                )
                java = JavaEphemeralCompiler().compile(javaSnapshot) { javaJar ->
                    binaryCollision = hasJavaClassCollision(javaJar, kotlinClasspath, workspace)
                }
            }
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        if (kotlin !is KotlinCompilerDiagnosticsResult.Available ||
            kotlin.attestation.snapshotHash != kotlinSnapshot.hash || kotlin.attestation.process == null
        ) return null
        val errors = kotlin.diagnostics.filter { it.severity == Diagnostic.Severity.ERROR }
        if (errors.isNotEmpty()) {
            val kotlinPaths = kotlinSnapshot.files.filter { it.languageId == "kotlin" }.map { it.path }.toSet()
            if (errors.any {
                    it.location?.path !in kotlinPaths ||
                        it.code !in setOf("KOTLIN_INITIALIZER_TYPE_MISMATCH", "KOTLIN_UNRESOLVED_REFERENCE")
                }
            ) return null
            val proven = if (errors.any { it.code == "KOTLIN_UNRESOLVED_REFERENCE" }) {
                val javaPaths = snapshot.files.filter { it.languageId == "java" }.map { it.path }
                if (javaPaths.isEmpty() || javaPaths.size > 256) return null
                val withJava = compiler.analyzeWithJavaSources(kotlinSnapshot, javaPaths)
                if (cancellation.isCancellationRequested()) return cancelled()
                if (withJava !is KotlinCompilerDiagnosticsResult.Available ||
                    withJava.attestation.snapshotHash != kotlinSnapshot.hash || withJava.attestation.process == null ||
                    withJava.diagnostics.filter { it.severity == Diagnostic.Severity.ERROR } != errors
                ) return null
                withJava
            } else kotlin
            return MixedKotlinReadResult.Available(proven, emptySet(), null, MixedKotlinJavaEvidence.KOTLIN_ERRORS_BEFORE_JAVA)
        }
        val checkedJava = java as? JavaEphemeralCompilationResult.Available ?: return null
        if (binaryCollision) return ambiguousJavaBinary()
        return MixedKotlinReadResult.Available(kotlin, emptySet(), checkedJava.outputHash, MixedKotlinJavaEvidence.CHECKED_JAVA_CONSUMER)
    }

    private fun hasJavaClassCollision(javaJar: Path, classpath: List<Path>, workspace: Path): Boolean {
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
            it.path in evidence.javaPaths && !it.recovered && it.evidence == JdtJavaSemanticEvidence.JDT_BINDING &&
                it.jvmIdentity in javaIdentities
        }.map { SourceLocation(it.path, it.sourceRange) }
        val kotlinIds = compiler.usages.filter { contains(it.location) }.map { it.targetId }.toSet()
        val kotlinDeclarations = compiler.symbols?.symbols.orEmpty()
            .filter { it.id in kotlinIds || contains(it.location) }.map { it.location }
        return (javaDeclarations + kotlinDeclarations).distinct().singleOrNull()
    }

    fun provenance(context: JavaBoundContext, evidence: MixedKotlinReadResult.Available, location: SourceLocation): String =
        MessageDigest.getInstance("SHA-256").digest(listOf(
            context.view.contextHash, context.snapshot.hash, evidence.javaOutputHash, evidence.compiler.attestation.snapshotHash,
            evidence.compiler.attestation.toolchainProjectionHash, evidence.compiler.attestation.buildProjectionHash,
            location.path, location.range,
        ).joinToString("\u0000").toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun ambiguousJavaBinary() = MixedKotlinReadResult.Refused(
        "kotlin.mixedJavaBinaryAmbiguous", "A Java class compiled in the saved source set also exists on the Kotlin classpath",
    )

    private fun unavailable(message: String) = MixedKotlinReadResult.Refused("kotlin.mixedContextUnavailable", message)
    private fun cancelled() = MixedKotlinReadResult.Refused("intelligence.cancelled", "Interactive semantic query was cancelled")
}
