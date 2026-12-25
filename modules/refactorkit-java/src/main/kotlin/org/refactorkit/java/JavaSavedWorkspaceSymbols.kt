package org.refactorkit.java

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildSourceRootOwnership
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.SnapshotReadCapability
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceSetKind

internal data class JavaSavedSymbolScope(val providerId: String, val moduleId: String, val sourceSetId: String) {
    fun owns(root: BuildSourceRootOwnership): Boolean =
        root.providerId == providerId && root.module.id == moduleId && root.sourceSet.id == sourceSetId
}

internal data class JavaSavedSymbolRead(
    val snapshot: ProjectSnapshot,
    val scope: JavaSavedSymbolScope,
    val query: String,
    val limit: Int,
    val cancellation: SemanticCancellationToken,
)

internal data class JavaSavedSymbolSelection(
    val kind: SourceSetKind,
    val provenanceHash: String,
    val total: Int,
    val items: List<JdtJavaSemanticSymbol>,
)

/** Search the captured compiler declarations independently of shared index contributions. */
internal object JavaSavedWorkspaceSymbols {
    const val MAVEN_PROVIDER = "maven-effective-v1"
    const val GRADLE_PROVIDER = "gradle-effective-v1"

    private val capability = SnapshotReadCapability(
        JavaAdapterRegistration.SAVED_WORKSPACE_SYMBOLS_OPERATION,
        SemanticEvidenceKind.COMPILER,
        JavaLanguageAdapter::class.java,
        JavaLanguageAdapter::savedWorkspaceSymbols,
    )

    fun query(
        context: JavaBoundContext,
        scope: JavaSavedSymbolScope,
        query: String,
        limit: Int,
        cancellation: SemanticCancellationToken,
    ): JavaSavedSymbolSelection {
        val registry = LanguageAdapterRegistry(listOf(JavaAdapterRegistration.forSavedWorkspaceSymbols(context.adapter)))
        val read = registry.scopedSnapshotRead("java", capability)
            ?: refuse("capabilityUnavailable", "The Java adapter has no admitted saved compiler symbol read")
        return read(JavaSavedSymbolRead(context.snapshot, scope, query, limit, cancellation))
    }

    fun select(request: JavaSavedSymbolRead, cache: JdtJavaAnalysisCache): JavaSavedSymbolSelection {
        val (snapshot, scope, query, limit, cancellation) = request
        if (snapshot.semanticAnalysisAuthority !is JavaContextAuthority) {
            refuse("authorityRequired", "Saved Java symbol search requires an acquired SDK context")
        }
        val model = snapshot.buildModels.singleOrNull { it.providerId == scope.providerId }
        val module = model?.modules?.singleOrNull { it.id == scope.moduleId }
        val sourceSet = module?.sourceSets?.singleOrNull { it.id == scope.sourceSetId }
        if (model?.status != BuildModelStatus.AVAILABLE || sourceSet == null ||
            sourceSet.kind !in setOf(SourceSetKind.MAIN, SourceSetKind.TEST)) {
            val build = if (scope.providerId == GRADLE_PROVIDER) "evaluated Gradle" else "effective Maven"
            refuse("scopeUnavailable", "The selected source set must be $build MAIN or TEST")
        }
        if (scope.providerId == GRADLE_PROVIDER && model.attributes["strategy"] != "gradle-evaluated-v1") {
            refuse("scopeUnavailable", "The selected source set requires an explicitly evaluated Gradle build")
        }
        val paths = ownedSources(snapshot, scope, cancellation)
        val cached = cache.get(snapshot, cancellation)
        val sources = cached.analysis.entryPointSources.groupBy { it.path }
        if (paths.any { sources[it]?.singleOrNull()?.complete != true }) {
            refuse("analysisIncomplete", "The selected scope has an unavailable, erroneous or recovered Java source")
        }
        val found = mutableListOf<JdtJavaSemanticSymbol>()
        val identities = mutableSetOf<String>()
        for (symbol in cached.analysis.symbols) {
            requireActive(cancellation)
            if (symbol.path !in paths) continue
            if (symbol.evidence != JdtJavaSemanticEvidence.JDT_BINDING || symbol.recovered ||
                symbol.bindingKey.isNullOrBlank() || symbol.qualifiedName.isBlank() ||
                symbol.sourceRange.start >= symbol.sourceRange.end || !identities.add(symbol.qualifiedName)) {
                refuse("analysisIncomplete", "The selected scope has an ambiguous or unproven Java declaration")
            }
            if (query.isBlank() || symbol.simpleName.contains(query, ignoreCase = true) ||
                symbol.qualifiedName.contains(query, ignoreCase = true)) {
                found.add(symbol)
            }
        }
        found.sortWith(compareBy({ it.simpleName.lowercase() }, { it.qualifiedName }))
        requireActive(cancellation)
        return JavaSavedSymbolSelection(sourceSet.kind, cached.provenanceHash, found.size, found.take(limit))
    }

    private fun ownedSources(
        snapshot: ProjectSnapshot,
        scope: JavaSavedSymbolScope,
        cancellation: SemanticCancellationToken,
    ) = buildSet {
        for (source in snapshot.files) {
            requireActive(cancellation)
            if (source.languageId != "java") continue
            val owners = snapshot.owningJavaBuildSourceRoots(source.path)
            if (owners.none(scope::owns)) continue
            if (owners.singleOrNull()?.generated != false || !add(source.path)) {
                refuse("scopeUnavailable", "The selected source set contains generated or ambiguously owned Java sources")
            }
        }
    }

    fun requireActive(cancellation: SemanticCancellationToken) {
        if (cancellation.isCancellationRequested()) throw JdtJavaAnalysisCancelledException()
    }

    private fun refuse(reason: String, message: String): Nothing =
        throw JavaContextAuthorityException("java.savedWorkspaceSymbols.$reason", message)
}
