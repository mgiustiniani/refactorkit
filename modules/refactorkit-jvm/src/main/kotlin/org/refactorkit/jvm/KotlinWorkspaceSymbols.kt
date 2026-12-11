package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.Symbol
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaMethodBindingSignatures
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Search each evaluated Kotlin source set in its own compiler environment. */
object KotlinWorkspaceSymbols {
    const val CAPABILITY = "evaluatedWorkspaceSymbols"
    private const val MAX_SOURCE_SETS = 16

    data class SourceSet(
        val buildModelProviderId: String,
        val moduleId: String,
        val sourceSetId: String,
        val test: Boolean,
    )

    data class EntryPointSelection(val path: Path, val position: SourcePosition?)

    data class Match(val symbol: Symbol, val sourceSet: SourceSet, val contentSha256: String, val binaryName: String? = null)
    data class Omitted(val sourceSet: SourceSet, val code: String)
    data class Catalogue(
        val matches: List<Match>,
        val searched: List<SourceSet>,
        val omitted: List<Omitted>,
        val unownedFiles: Int,
        val total: Int,
    )

    private const val LAUNCH_DESCRIPTOR = "([Ljava/lang/String;)V"
    private const val MAX_CLASS_BYTES = 2L * 1024 * 1024

    /** Prove JVM launchability in the evaluated production scope selected by the caller. */
    fun entryPoints(
        context: JavaBoundContext,
        toolchain: KotlinSemanticToolchain,
        scope: SourceSet,
        limit: Int,
        cancellation: SemanticCancellationToken,
        selection: EntryPointSelection? = null,
    ): Catalogue? {
        val snapshot = context.snapshot
        val module = snapshot.buildModels.singleOrNull {
            it.providerId == scope.buildModelProviderId && it.status == BuildModelStatus.AVAILABLE
        }?.modules?.singleOrNull { it.id == scope.moduleId } ?: return null
        val main = module.sourceSets.singleOrNull { it.id == scope.sourceSetId && it.kind == SourceSetKind.MAIN } ?: return null
        val admitted = module.sourceSets.filter { set ->
            set == main || scope.buildModelProviderId == "maven-effective-v1" &&
                set.kind == SourceSetKind.CUSTOM && set.attributes["visibility"] == "main" &&
                main.outputDirectories.isNotEmpty() && set.outputDirectories.toSet() == main.outputDirectories.toSet()
        }.map { it.id }.toSet()
        val byScope = snapshot.files.filter { it.languageId == "kotlin" && it.path.toString().endsWith(".kt") }
            .sortedBy { it.path.toString() }.mapNotNull { file ->
                val owner = snapshot.owningBuildSourceRoots(file.path).singleOrNull {
                    it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID &&
                        it.modelStatus == BuildModelStatus.AVAILABLE && !it.generated
                } ?: return@mapNotNull null
                if (owner.module.attributes["baseModelProvider"] != scope.buildModelProviderId ||
                    owner.module.attributes["baseModuleId"] != scope.moduleId ||
                    owner.sourceSet.id !in admitted) return@mapNotNull null
                scope.copy(sourceSetId = owner.sourceSet.id) to file
            }.groupBy({ it.first }, { it.second })
        val selectedOwner = selection?.let { target ->
            byScope.entries.singleOrNull { (_, files) -> files.any { it.path == target.path } }?.key ?: return null
        }
        val searched = mutableListOf<SourceSet>()
        val omitted = mutableListOf<Omitted>()
        val matches = mutableListOf<Match>()
        for ((index, entry) in byScope.entries.withIndex()) {
            if (cancellation.isCancellationRequested()) return null
            val (owner, files) = entry
            if (index >= MAX_SOURCE_SETS) {
                omitted += Omitted(owner, "kotlin.entryPointSourceSetLimit")
                continue
            }
            val sources = files.associateBy { it.path }
            var bound: List<Match>? = null
            val analysis = MixedKotlinReadService.analyzeDocumentOutline(
                context, snapshot, files.first().path, toolchain, cancellation, setOf(files.first().path),
            ) { output, compiler ->
                bound = compiler.symbols?.symbols.orEmpty().mapNotNull { symbol ->
                    val file = sources[symbol.location.path] ?: return@mapNotNull null
                    if (symbol.name != "main" || symbol.kind != Symbol.Kind.FUNCTION) return@mapNotNull null
                    val declaration = compiler.declarations[symbol.id] ?: return@mapNotNull null
                    if (declaration.jvmName != "main" || declaration.hasExtensionReceiver ||
                        declaration.isSuspendFunction || declaration.isCompanion ||
                        (declaration.jvmDescriptor != LAUNCH_DESCRIPTOR &&
                            !(declaration.isTopLevelFunction && declaration.jvmDescriptor == "()V"))) return@mapNotNull null
                    val binaryName = declaration.jvmOwner
                    val bytecode = output.resolve(binaryName.replace('.', '/') + ".class")
                    val verified = runCatching {
                        Files.isRegularFile(bytecode) && Files.size(bytecode) <= MAX_CLASS_BYTES &&
                            JavaMethodBindingSignatures.kotlinLauncher(
                                Files.readAllBytes(bytecode), binaryName, file.path.fileName.toString(), declaration.jvmDescriptor,
                            )
                    }.getOrDefault(false)
                    if (!verified) return@mapNotNull null
                    val sha = contentDigest(file.content)
                    Match(symbol, owner, sha, binaryName)
                }
            }
            val compiler = (analysis as? MixedKotlinReadResult.Available)?.compiler as? KotlinCompilerDiagnosticsResult.Available
            val launchers = bound
            if (compiler == null || compiler.symbols == null || compiler.symbolFailure != null || compiler.attestation.process == null ||
                compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR } || launchers == null) {
                omitted += Omitted(owner, (analysis as? MixedKotlinReadResult.Refused)?.code ?: "kotlin.entryPointCompilationFailed")
                continue
            }
            searched += owner
            matches += launchers
        }
        if (selectedOwner != null && selectedOwner !in searched) return null
        val ordered = matches.groupBy { it.binaryName }.values.mapNotNull { it.distinct().singleOrNull() }
            .filter { match ->
                if (selection == null) true
                else {
                    val location = match.symbol.location
                    val position = selection.position
                    location.path == selection.path &&
                        (position == null || position >= location.range.start && position < location.range.end)
                }
            }.sortedBy { it.binaryName }
        return Catalogue(ordered.take(limit), searched.ifEmpty { if (byScope.isEmpty()) listOf(scope) else emptyList() },
            omitted, 0, ordered.size)
    }

    private fun contentDigest(content: String): String =
        MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun search(
        context: JavaBoundContext,
        toolchain: KotlinSemanticToolchain,
        query: String,
        limit: Int,
        cancellation: SemanticCancellationToken,
    ): Catalogue? {
        val snapshot = context.snapshot
        val files = snapshot.files.filter { it.languageId == "kotlin" && it.path.toString().endsWith(".kt") }
        val grouped = linkedMapOf<SourceSet, MutableList<Path>>()
        var unowned = 0
        for (file in files.sortedBy { it.path.toString() }) {
            val owner = snapshot.owningBuildSourceRoots(file.path).singleOrNull {
                it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID &&
                    it.modelStatus == BuildModelStatus.AVAILABLE && !it.generated
            }
            val scope = owner?.let {
                val module = it.module
                val provider = module.attributes["baseModelProvider"]
                val id = module.attributes["baseModuleId"]
                if (provider == null || id == null) null else SourceSet(provider, id, it.sourceSet.id,
                    MixedKotlinReadService.isOwnedTestSource(snapshot, file.path))
            }
            if (scope == null) unowned++ else grouped.getOrPut(scope, ::mutableListOf).add(file.path)
        }
        val matches = mutableListOf<Pair<Symbol, SourceSet>>()
        val searched = mutableListOf<SourceSet>()
        val omitted = mutableListOf<Omitted>()
        for ((index, entry) in grouped.entries.withIndex()) {
            if (cancellation.isCancellationRequested()) return null
            val (scope, paths) = entry
            if (index >= MAX_SOURCE_SETS) {
                omitted += Omitted(scope, "kotlin.workspaceSymbolSourceSetLimit")
                continue
            }
            val mixed = MixedKotlinReadService.analyzeDocumentOutline(
                context, snapshot, paths.first(), toolchain, cancellation, setOf(paths.first()),
            )
            val compiler = (mixed as? MixedKotlinReadResult.Available)?.compiler as? KotlinCompilerDiagnosticsResult.Available
            val symbols = compiler?.symbols
            if (compiler == null || symbols == null || compiler.symbolFailure != null || compiler.attestation.process == null ||
                compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) {
                val code = (mixed as? MixedKotlinReadResult.Refused)?.code ?: "kotlin.symbolCompilationFailed"
                omitted += Omitted(scope, code)
                continue
            }
            searched += scope
            val owned = paths.toSet()
            matches += symbols.symbols.filter {
                it.languageId == "kotlin" && it.location.path in owned && it.name.contains(query, ignoreCase = true)
            }.map { it to scope }
        }
        val sources = files.associateBy { it.path }
        val digests = mutableMapOf<Path, String>()
        val ordered = matches.distinctBy { (symbol, scope) -> Triple(scope, symbol.id, symbol.location) }.sortedWith(
            compareBy<Pair<Symbol, SourceSet>> { it.first.name.lowercase() }.thenBy { it.first.location.path.toString() }
                .thenBy { it.first.location.range.start.line }.thenBy { it.first.location.range.start.character },
        )
        return Catalogue(ordered.take(limit).map { (symbol, scope) ->
            val sha = digests.getOrPut(symbol.location.path) {
                contentDigest(sources.getValue(symbol.location.path).content)
            }
            Match(symbol, scope, sha)
        }, searched, omitted, unowned, ordered.size)
    }
}
