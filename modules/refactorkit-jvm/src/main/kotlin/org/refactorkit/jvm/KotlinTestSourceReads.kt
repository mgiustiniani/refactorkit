package org.refactorkit.jvm

import org.refactorkit.core.BuildModel
import org.refactorkit.core.BuildModule
import org.refactorkit.core.BuildSourceSet
import org.refactorkit.core.ClasspathEvidence
import org.refactorkit.core.ClasspathEvidenceKind
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceSetKind
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaBuildSourceSetContext
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** Compiles saved Kotlin tests against their evaluated dependencies and a bounded image of MAIN. */
internal object KotlinTestSourceReads {
    private const val MAX_ENTRIES = 4_096
    private const val MAX_BYTES = 32 * 1024 * 1024L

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
        val tests = saved.files.filter { it.languageId == "kotlin" && kotlinRoots.any(it.path::startsWith) }
        val javaMain = saved.files.filter { it.languageId == "java" && mainRoots.any(it.path::startsWith) }
        if (javaMain.isEmpty() || tests.isEmpty() ||
            (tests + javaMain).any { file -> generated.any(file.path::startsWith) } ||
            saved.files.any { file -> file.languageId == "java" && javaTest.sourceRoots.any(file.path::startsWith) } ||
            javaMain.any { it.path.fileName.toString() == "module-info.java" }
        ) return unavailable("Saved Kotlin TEST reads require non-generated Java MAIN and isolated Kotlin TEST sources")
        val ownMain = main.flatMap { it.outputDirectories }.map { workspace.resolve(it).normalize() }.toSet()
        val ownTest = (sourceSet.outputDirectories + javaTest.outputDirectories).map { workspace.resolve(it).normalize() }.toSet()
        val declared = environment.classpathEntries
        val outputs = declared.map { workspace.resolve(it).normalize() }.filter { it in ownMain }.distinct()
        val existing = outputs.filter { Files.exists(it, NOFOLLOW_LINKS) }
        if (existing.isEmpty()) return cold()
        val external = declared.filter { workspace.resolve(it).normalize() !in ownMain + ownTest }
        if (external.any { workspace.resolve(it).normalize().startsWith(workspace) }) {
            return unavailable("Saved Kotlin TEST reads require modeled external JARs and owned MAIN outputs")
        }
        val evidence = saved.classpathEvidence.filter { it.kind == ClasspathEvidenceKind.ENTRY }
            .groupBy { workspace.resolve(it.path).normalize() }
        val captured = existing.map { evidence[it]?.distinct()?.singleOrNull() ?: return unavailable("MAIN output evidence is missing") }
        val testSet = sourceSet.copy(classpathEntries = external, moduleDependencies = emptyList())
        val projected = KotlinJvmBuildModelIntegration.attach(
            saved.copy(files = tests, buildModels = listOf(model.copy(modules = listOf(module.copy(sourceSets = listOf(testSet)))))),
            toolchain,
        )
        val scratch = runCatching { Files.createTempDirectory("refactorkit-kotlin-test-main-") }
            .getOrElse { return unavailable("The temporary MAIN class image could not be created") }
        try {
            val jar = scratch.resolve("main-classes.jar")
            val classes = archive(existing, jar, cancellation)
            if (cancellation.isCancellationRequested()) return cancelled()
            if (classes.isEmpty()) return cold()
            if (captured.any { ClasspathEvidence.capture(workspace, it.path, it.kind) != it }) {
                return unavailable("MAIN outputs changed while collecting their compiler evidence")
            }
            if (MixedKotlinReadService.hasJavaClassCollision(jar, external, workspace)) {
                return MixedKotlinReadResult.Refused("kotlin.testMainBinaryAmbiguous",
                    "The TEST classpath contains a competing MAIN binary origin")
            }
            val compiler = KotlinCompilerDiagnostics(toolchain).analyzeWithAdditionalClasspath(projected, listOf(jar))
            if (cancellation.isCancellationRequested()) return cancelled()
            if (compiler.attestation.snapshotHash != projected.hash ||
                captured.any { ClasspathEvidence.capture(workspace, it.path, it.kind) != it }
            ) return unavailable("The compiler returned no current TEST scope evidence")
            return MixedKotlinReadResult.Available(
                compiler, javaMain.map { it.path }.toSet(), null,
                MixedKotlinJavaEvidence.ATTESTED_MAIN_OUTPUT, testMainClasses = classes,
            )
        } catch (_: Exception) {
            return if (cancellation.isCancellationRequested()) cancelled() else unavailable("MAIN class evidence could not be captured safely")
        } finally {
            scratch.toFile().deleteRecursively()
        }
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
