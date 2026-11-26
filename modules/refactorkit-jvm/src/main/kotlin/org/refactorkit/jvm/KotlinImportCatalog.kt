package org.refactorkit.jvm

import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdits
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaClassVisibility
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.java.JdtJavaSemanticSymbolKind
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import java.io.InputStream
import java.lang.module.ModuleDescriptor
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarFile

internal data class KotlinImportCandidate(
    val qualifiedName: String,
    val kotlinSymbol: SymbolId? = null,
    val kotlinSourcePath: Path? = null,
)

internal sealed interface KotlinImportCandidateResult {
    data class Unique(val candidate: KotlinImportCandidate) : KotlinImportCandidateResult
    data object Ambiguous : KotlinImportCandidateResult
    data object Unavailable : KotlinImportCandidateResult
}

/** Candidate inventory rooted in the same inputs used for the unresolved K2 diagnostic. */
internal object KotlinImportCatalog {
    private const val MAX_SOURCE_CHARACTERS = 16L * 1024 * 1024
    private const val MAX_ENTRIES = 500_000
    private const val MAX_NAME_OCCURRENCES = 128
    private const val MAX_CLASS_BYTES = 2 * 1024 * 1024
    const val NEUTRAL_TYPE = "kotlin.Any"
    private val qualifiedJvmType = Regex("[A-Za-z_][A-Za-z_0-9]*(?:\\.[A-Za-z_][A-Za-z_0-9]*)+")
    private val javaTypes = setOf(JdtJavaSemanticSymbolKind.CLASS, JdtJavaSemanticSymbolKind.INTERFACE,
        JdtJavaSemanticSymbolKind.ENUM, JdtJavaSemanticSymbolKind.RECORD, JdtJavaSemanticSymbolKind.ANNOTATION)
    private val kotlinTypes = setOf(Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.ENUM,
        Symbol.Kind.OBJECT, Symbol.Kind.ANNOTATION)

    fun find(
        project: ProjectSnapshot,
        path: Path,
        offset: Int,
        name: String,
        context: JavaBoundContext,
        scope: KotlinImportCompileScope,
        companionDraftPaths: Set<Path>,
        cancellation: SemanticCancellationToken,
        upstreamTypes: Map<String, Boolean> = emptyMap(),
        neutralCompile: () -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinImportCandidateResult {
        val testMainTypes = scope.testMainTypes
        val binaries = binaryMatches(context, scope.externalClasspath, name, cancellation,
            publicOnly = testMainTypes != null || upstreamTypes.isNotEmpty())
            ?: return KotlinImportCandidateResult.Unavailable
        val mainMatches = (testMainTypes.orEmpty() + upstreamTypes).filterKeys { it.substringAfterLast('.') == name }
        val binaryCount = binaries.matches + mainMatches.size
        if (binaryCount > 1) return KotlinImportCandidateResult.Ambiguous

        val java = context.view.analysis?.analysis?.symbols.orEmpty().filter {
            it.path in scope.javaPaths && it.simpleName == name && it.ownerQualifiedName == null && it.kind in javaTypes
        }
        if (java.size + binaryCount > 1) return KotlinImportCandidateResult.Ambiguous

        val kotlin = when (val matches = kotlinMatches(project, scope, path, offset, name, cancellation, neutralCompile)) {
            is KotlinImportCandidateResult.Unique -> matches.candidate
            KotlinImportCandidateResult.Ambiguous -> return matches
            KotlinImportCandidateResult.Unavailable -> return matches
            null -> null
        }
        if (kotlin != null && (java.isNotEmpty() || binaryCount > 0)) return KotlinImportCandidateResult.Ambiguous
        val mainCandidate = mainMatches.entries.singleOrNull()?.takeIf { it.value }?.let { KotlinImportCandidate(it.key) }
        val candidate = kotlin?.takeIf {
            testMainTypes == null || it.kotlinSourcePath?.let(companionDraftPaths::contains) == true
        } ?: if (java.isNotEmpty()) {
            java.single().takeIf { it.evidence == JdtJavaSemanticEvidence.JDT_BINDING && !it.recovered }?.jvmIdentity
                ?.takeIf { it.kind == JdtJavaJvmIdentityKind.TYPE && qualifiedJvmType.matches(it.ownerBinaryName) }
                ?.let { KotlinImportCandidate(it.ownerBinaryName) }
        } else binaries.candidate ?: mainCandidate
        return candidate?.let(KotlinImportCandidateResult::Unique) ?: KotlinImportCandidateResult.Unavailable
    }

    private fun kotlinMatches(
        project: ProjectSnapshot,
        scope: KotlinImportCompileScope,
        path: Path,
        offset: Int,
        name: String,
        cancellation: SemanticCancellationToken,
        neutralCompile: () -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinImportCandidateResult? {
        // Text identifies positions that need evidence. A declaration or use at each
        // position must be accounted for by K2 before accepting another origin.
        val sameName = Regex("(?<![\\p{L}\\p{N}_\\$])" + name + "(?![\\p{L}\\p{N}_\\$])")
        val occurrences = linkedSetOf<Pair<Path, SourcePosition>>()
        var characters = 0L
        val selected = project.files.single { it.path == path }
        val selectedLine = TextEdits.positionForOffset(selected.content, offset).line
        for (file in project.files.filter { it.path in scope.kotlinPaths }) {
            characters += file.content.length
            if (characters > MAX_SOURCE_CHARACTERS || cancellation.isCancellationRequested()) return KotlinImportCandidateResult.Unavailable
            for (match in sameName.findAll(file.content)) {
                if (file.path == path && match.range.first == offset) continue
                val position = TextEdits.positionForOffset(file.content, match.range.first)
                val compilerPosition = if (file.path == path && position.line == selectedLine && match.range.first > offset) {
                    position.copy(character = position.character + NEUTRAL_TYPE.length - name.length)
                } else position
                occurrences += file.path to compilerPosition
                if (occurrences.size > MAX_NAME_OCCURRENCES) return KotlinImportCandidateResult.Unavailable
            }
        }
        if (occurrences.isEmpty()) return null
        val neutral = neutralCompile() ?: return KotlinImportCandidateResult.Unavailable
        val declarations = neutral.symbols?.symbols.orEmpty().filter {
            it.name == name && it.kind in kotlinTypes && (it.location.path to it.location.range.start) in occurrences
        }
        if (declarations.size > 1) return KotlinImportCandidateResult.Ambiguous
        val accounted = buildSet {
            declarations.forEach { add(it.location.path to it.location.range.start) }
            neutral.usages.forEach { add(it.location.path to it.location.range.start) }
            neutral.externalTypeUsages.forEach { add(it.location.path to it.location.range.start) }
        }
        if (!accounted.containsAll(occurrences)) return KotlinImportCandidateResult.Unavailable
        val declaration = declarations.singleOrNull() ?: return null
        val evidence = neutral.declarations[declaration.id] ?: return KotlinImportCandidateResult.Unavailable
        if (!evidence.isTopLevelDeclaration ||
            evidence.visibility !in setOf(KotlinDeclarationVisibility.PUBLIC, KotlinDeclarationVisibility.INTERNAL) ||
            !qualifiedJvmType.matches(evidence.jvmOwner)) return KotlinImportCandidateResult.Unavailable
        return KotlinImportCandidateResult.Unique(KotlinImportCandidate(evidence.jvmOwner, declaration.id, declaration.location.path))
    }

    fun testMainTypes(archives: List<Path>, cancellation: SemanticCancellationToken): Map<String, Boolean>? = runCatching {
        buildMap {
            for (archive in archives) {
                JarFile(archive.toFile(), false).use { jar ->
                    for (entry in jar.entries().asSequence()) {
                        check(!cancellation.isCancellationRequested())
                        val binary = entry.name.takeIf { it.endsWith(".class") }
                            ?.removeSuffix(".class")?.replace('/', '.')?.takeIf(qualifiedJvmType::matches) ?: continue
                        val visible = jar.getInputStream(entry).use { publicClass(it, binary) }
                        check(put(binary, visible) == null)
                    }
                }
            }
        }
    }.getOrNull()

    private fun publicClass(input: InputStream, binaryName: String): Boolean {
        val bytes = input.readNBytes(MAX_CLASS_BYTES + 1)
        check(bytes.size in 1..MAX_CLASS_BYTES)
        return requireNotNull(JavaClassVisibility.isPublic(bytes, binaryName))
    }

    private data class BinaryMatches(val matches: Int, val candidate: KotlinImportCandidate?)

    private fun binaryMatches(
        context: JavaBoundContext,
        dependencies: List<Path>,
        name: String,
        cancellation: SemanticCancellationToken,
        publicOnly: Boolean,
    ): BinaryMatches? = runCatching {
        val platform = context.view.sdk.map { it.platformHome }.distinct().single()
        val classFile = "$name.class"
        var matches = 0
        var candidate: KotlinImportCandidate? = null
        var inspected = 0
        fun checkBudget() {
            check(++inspected <= MAX_ENTRIES && !cancellation.isCancellationRequested())
        }
        FileSystems.newFileSystem(URI.create("jrt:/"), mapOf("java.home" to platform.toString())).use { image ->
            val modules = image.getPath("/modules")
            Files.walk(modules).use { entries ->
                val iterator = entries.iterator()
                while (iterator.hasNext() && matches < 2) {
                    val entry = iterator.next()
                    checkBudget()
                    val relative = modules.relativize(entry)
                    if (relative.nameCount < 3 || entry.fileName?.toString() != classFile) continue
                    val module = relative.getName(0).toString()
                    val binary = relative.subpath(1, relative.nameCount).joinToString(".").removeSuffix(".class")
                    if (!qualifiedJvmType.matches(binary)) continue
                    val descriptor = Files.newInputStream(modules.resolve("$module/module-info.class")).use(ModuleDescriptor::read)
                    if (descriptor.exports().any { !it.isQualified && it.source() == binary.substringBeforeLast('.') } &&
                        (!publicOnly || Files.newInputStream(entry).use { publicClass(it, binary) })
                    ) {
                        matches++
                        candidate = KotlinImportCandidate(binary)
                    }
                }
            }
        }
        if (matches > 1) return@runCatching BinaryMatches(matches, null)

        val root = context.snapshot.workspace.root.toAbsolutePath().normalize()
        val archives = dependencies.map { root.resolve(it).normalize() }.distinctBy { it.toRealPath() }
        check(archives.size <= 129)
        for (archive in archives) {
            check(!archive.startsWith(root) && Files.isRegularFile(archive, NOFOLLOW_LINKS) &&
                archive.fileName.toString().endsWith(".jar", ignoreCase = true))
            JarFile(archive.toFile(), false).use { jar ->
                check(jar.manifest?.mainAttributes?.getValue(Attributes.Name.CLASS_PATH).isNullOrBlank())
                val entries = jar.entries()
                while (entries.hasMoreElements()) {
                    checkBudget()
                    val entry = entries.nextElement()
                    if (entry.isDirectory || entry.name.substringAfterLast('/') != classFile) continue
                    // Reject versioned alternatives rather than infer the runtime's selected bytes.
                    if (entry.name.startsWith("META-INF/versions/")) return@runCatching BinaryMatches(2, null)
                    val binary = entry.name.removeSuffix(".class").replace('/', '.')
                    if (!qualifiedJvmType.matches(binary)) continue
                    if (++matches > 1) return@runCatching BinaryMatches(matches, null)
                    if (!publicOnly || jar.getInputStream(entry).use { publicClass(it, binary) }) {
                        candidate = KotlinImportCandidate(binary)
                    }
                }
            }
        }
        BinaryMatches(matches, candidate)
    }.getOrNull()
}
