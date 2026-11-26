package org.refactorkit.jvm

import org.refactorkit.core.BuildModel
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildModule
import org.refactorkit.core.BuildSourceSet
import org.refactorkit.core.ClasspathEvidence
import org.refactorkit.core.ClasspathEvidenceKind
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.Module
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceSetKind
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaBuildSourceSetContext
import org.refactorkit.java.JavaEffectiveProjectContextProvider
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerExternalCallableUsage
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile

data class KotlinTestReferenceEvidence(
    val mainKotlinClasses: Set<String>,
    val calls: List<KotlinCompilerExternalCallableUsage>,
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
    )

    internal data class MainImage(
        val classpath: List<Path>,
        val classes: Set<String>,
        val evidence: MixedKotlinJavaEvidence,
        val fingerprints: List<ClasspathEvidence>,
    )

    /** Owns the private temporary archives until the last proof in one request. */
    internal class MainImageLease : AutoCloseable {
        private var scratch: Path? = null
        var key: MainImageKey? = null
        var image: MainImage? = null

        fun directory(): Path = scratch ?: Files.createTempDirectory("refactorkit-kotlin-test-main-").also { scratch = it }

        override fun close() {
            scratch?.toFile()?.deleteRecursively()
            scratch = null
            key = null
            image = null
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
        if (javaMain.isEmpty() || tests.isEmpty() ||
            (tests + javaMain).any { file -> generated.any(file.path::startsWith) } ||
            saved.files.any { file -> file.languageId == "java" && javaTest.sourceRoots.any(file.path::startsWith) } ||
            javaMain.any { it.path.fileName.toString() == "module-info.java" }
        ) return unavailable("Saved Kotlin TEST reads require non-generated Java MAIN and isolated Kotlin TEST sources")
        val ownMain = main.flatMap { it.outputDirectories }.map { workspace.resolve(it).normalize() }.toSet()
        val ownTest = (sourceSet.outputDirectories + javaTest.outputDirectories).map { workspace.resolve(it).normalize() }.toSet()
        val declared = environment.classpathEntries
        if (ownMain.isEmpty()) return cold()
        val declaredOutputs = declared.map { workspace.resolve(it).normalize() }.filter { it in ownMain }.distinct()
        // Effective Maven classpaths omit output directories that have not been created.
        val outputs = declaredOutputs.ifEmpty { ownMain.sorted() }
        val existing = outputs.filter { Files.exists(it, NOFOLLOW_LINKS) }
        val external = declared.filter { workspace.resolve(it).normalize() !in ownMain + ownTest }
        if (external.any { workspace.resolve(it).normalize().startsWith(workspace) }) {
            return unavailable("Saved Kotlin TEST reads require modeled external JARs and owned MAIN outputs")
        }
        val evidence = saved.classpathEvidence.filter { it.kind == ClasspathEvidenceKind.ENTRY }
            .groupBy { workspace.resolve(it.path).normalize() }
        val captured = existing.map { evidence[it]?.distinct()?.singleOrNull() ?: return unavailable("MAIN output evidence is missing") }
        val testSet = sourceSet.copy(classpathEntries = external, moduleDependencies = emptyList())
        val projected = KotlinJvmBuildModelIntegration.attach(
            testSnapshot.copy(files = tests, buildModels = listOf(model.copy(modules = listOf(module.copy(sourceSets = listOf(testSet)))))),
            toolchain,
        )
        val key = MainImageKey(
            saved.hash, model.providerId, module.id, sourceSet.id, toolchain.provenance.projectionHash, external, outputs, captured,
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
                val capturedImage = if (classes.isEmpty()) {
                    bootstrapMain(context, model, module, main, ownMain, ownTest, external, scratch, toolchain, cancellation)
                } else {
                    if (declaredOutputs.isEmpty()) return cold()
                    if (MixedKotlinReadService.hasJavaClassCollision(jar, external, workspace)) {
                        return MixedKotlinReadResult.Refused("kotlin.testMainBinaryAmbiguous",
                            "The TEST classpath contains a competing MAIN binary origin")
                    }
                    mainImage(workspace, listOf(jar), classes, MixedKotlinJavaEvidence.ATTESTED_MAIN_OUTPUT)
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
            val compiled = compileTest(compiler, projected, image.classpath, captureImportScope)
            if (cancellation.isCancellationRequested()) return cancelled()
            if (image.evidence == MixedKotlinJavaEvidence.SAVED_MAIN_SOURCE_CLASSES &&
                (compiled.attestation.snapshotHash != projected.hash || compiled.attestation.process == null)
            ) return bootstrapUnavailable()
            if (compiled.attestation.snapshotHash != projected.hash) return unavailable("The compiler returned no current TEST scope evidence")
            val imports = if (captureImportScope) importScope(compiler, projected, external, image.classpath, cancellation) else null
            if (cancellation.isCancellationRequested()) return cancelled()
            if (!outputsCurrent() || !current(image.fingerprints)) return unavailable("MAIN class evidence changed during analysis")
            return MixedKotlinReadResult.Available(
                compiled, javaMain.map { it.path }.toSet(), null, image.evidence, testMainClasses = image.classes,
                importScope = imports,
            )
        } catch (_: Exception) {
            return if (cancellation.isCancellationRequested()) cancelled() else unavailable("MAIN class evidence could not be captured safely")
        } finally {
            if (mainImageLease == null) lease.close()
        }
    }

    private fun mainImage(
        workspace: Path, classpath: List<Path>, classes: Set<String>, evidence: MixedKotlinJavaEvidence,
    ): MainImageCapture.Ready = MainImageCapture.Ready(MainImage(
        classpath, classes, evidence,
        classpath.map { ClasspathEvidence.capture(workspace, it, ClasspathEvidenceKind.ENTRY) },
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
        val external = environment.classpathEntries.filterNot { workspace.resolve(it).normalize() in ownedOutputs }
        if (external.any { workspace.resolve(it).normalize().startsWith(workspace) }) return null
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
                    mainClasspath.any { MixedKotlinReadService.hasJavaClassCollision(it, external, workspace) }
                ) return null
                val compiled = KotlinCompilerDiagnostics(toolchain).analyzeWithAdditionalClasspath(scoped, mainClasspath)
                    as? KotlinCompilerDiagnosticsResult.Available ?: return null
                if (cancellation.isCancellationRequested() || compiled.attestation.snapshotHash != scoped.hash ||
                    compiled.attestation.process == null || compiled.symbolFailure != null ||
                    compiled.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
                ) return null
                KotlinTestReferenceEvidence(mainClasses, compiled.externalCallableUsages)
            } finally {
                scratch.toFile().deleteRecursively()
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
    ): MainImageCapture {
        val failure = MainImageCapture.Refused(bootstrapUnavailable())
        val saved = context.snapshot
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
        if (javaSources.size !in 1..256 || kotlinSources.isEmpty() ||
            (javaSources + kotlinSources).any { file -> generated.any(file.path::startsWith) } ||
            (javaMain.moduleDependencies + kotlinMain.moduleDependencies).any { it.targetModuleId != module.id }
        ) return failure
        fun classpath(env: JavaBuildSourceSetContext) = env.classpathEntries
            .filterNot { workspace.resolve(it).normalize() in ownMain }
        val javaClasspath = classpath(javaEnvironment)
        val kotlinClasspath = classpath(kotlinEnvironment)
        if ((javaClasspath + kotlinClasspath).any {
                val path = workspace.resolve(it).normalize()
                path in ownTest || path.startsWith(workspace)
            }
        ) return failure
        val compiler = KotlinCompilerDiagnostics(toolchain)
        val stdlib = compiler.semanticStandardLibrary() ?: return failure
        val java = saved.copy(files = javaSources, modules = listOf(Module(
            module.id, workspace.resolve(module.root), javaMain.sourceRoots, javaClasspath + stdlib,
            languageSettings = mapOf("java.sourceLevel" to javaEnvironment.sourceLevel.toString()),
        )))
        val kotlinSet = kotlinMain.copy(classpathEntries = kotlinClasspath, moduleDependencies = emptyList())
        val kotlin = KotlinJvmBuildModelIntegration.attach(saved.copy(
            files = javaSources + kotlinSources,
            buildModels = listOf(model.copy(modules = listOf(module.copy(sourceSets = listOf(kotlinSet))))),
        ), toolchain)
        var captured: MainImageCapture = failure
        val bootstrap = KotlinSavedJvmCompiler.bootstrapJavaWithKotlinOutput(compiler, kotlin, java,
            canCompile = { !cancellation.isCancellationRequested() }) { javaJar, kotlinOutput ->
            val kotlinJar = scratch.resolve("kotlin-main.jar")
            val kotlinClasses = archive(listOf(kotlinOutput.toRealPath()), kotlinJar, cancellation)
            val javaClasses = ZipFile(javaJar.toFile()).use { jar ->
                jar.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".class") }
                    .map { it.name.removeSuffix(".class").replace('/', '.') }.toSet()
            }
            if (javaClasses.isEmpty() || kotlinClasses.isEmpty()) return@bootstrapJavaWithKotlinOutput
            if (javaClasses.any(kotlinClasses::contains) ||
                MixedKotlinReadService.hasJavaClassCollision(javaJar, testClasspath, workspace) ||
                MixedKotlinReadService.hasJavaClassCollision(kotlinJar, testClasspath, workspace)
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
                MixedKotlinJavaEvidence.SAVED_MAIN_SOURCE_CLASSES)
        }
        val mainKotlin = bootstrap.kotlin as? KotlinCompilerDiagnosticsResult.Available ?: return failure
        if (mainKotlin.attestation.snapshotHash != kotlin.hash || mainKotlin.attestation.process == null ||
            mainKotlin.diagnostics.any { it.severity == Diagnostic.Severity.ERROR } ||
            bootstrap.java !is JavaEphemeralCompilationResult.Available
        ) return failure
        return captured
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
        mainClasspath: List<Path>,
        cancellation: SemanticCancellationToken,
    ): KotlinImportCompileScope? {
        val standardLibrary = compiler.semanticStandardLibrary() ?: return null
        val mainTypes = KotlinImportCatalog.testMainTypes(mainClasspath, cancellation) ?: return null
        return KotlinImportCompileScope(emptySet(), project.files.map { it.path }.toSet(),
            external + listOf(standardLibrary), testMainTypes = mainTypes)
    }

    private fun archive(outputs: List<Path>, target: Path, cancellation: SemanticCancellationToken): Set<String> {
        val entries = mutableSetOf<String>()
        var bytes = 0L
        var visited = 0
        JarOutputStream(Files.newOutputStream(target)).use { jar ->
            for (root in outputs) {
                require(Files.isDirectory(root, NOFOLLOW_LINKS) && root.toRealPath() == root)
                val paths = Files.walk(root).use { it.limit(MAX_ENTRIES + 1L).toList().sorted() }
                for (path in paths) {
                    require(!cancellation.isCancellationRequested() && ++visited <= MAX_ENTRIES && !Files.isSymbolicLink(path))
                    if (Files.isDirectory(path, NOFOLLOW_LINKS)) continue
                    val entry = ProtocolPath.serialize(root.relativize(path))
                    if (!entry.endsWith(".class") && !(entry.startsWith("META-INF/") && entry.endsWith(".kotlin_module"))) continue
                    require(Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toRealPath() == path && entries.add(entry))
                    val size = Files.size(path)
                    require(size in 1..(MAX_BYTES - bytes))
                    val contents = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(size.toInt() + 1) }
                    require(contents.size.toLong() == size)
                    bytes += size
                    jar.putNextEntry(JarEntry(entry).apply { time = 0 })
                    jar.write(contents)
                    jar.closeEntry()
                }
            }
        }
        return entries.filter { it.endsWith(".class") }.map { it.removeSuffix(".class").replace('/', '.') }.toSet()
    }
}
