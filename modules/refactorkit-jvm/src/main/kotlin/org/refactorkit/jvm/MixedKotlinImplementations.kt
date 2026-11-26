package org.refactorkit.jvm

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.Symbol
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerTypeNavigation

enum class MixedKotlinTypeQuery(
    val wire: String,
    val mode: KotlinCompilerTypeNavigation,
    val providerId: String,
    val scope: String,
) {
    IMPLEMENTATIONS("implementations", KotlinCompilerTypeNavigation.IMPLEMENTATIONS,
        "kotlin-k2-fir-direct-implementations-v1", "kotlin-source-set-direct-implementations"),
    HIERARCHY("typeHierarchy", KotlinCompilerTypeNavigation.HIERARCHY,
        "kotlin-k2-fir-type-hierarchy-v1", "kotlin-source-set-type-hierarchy"),
}

enum class KotlinHierarchyDirection(val wire: String) {
    SUPERTYPES("supertypes"),
    SUBTYPES("subtypes"),
    BOTH("both"),
}

data class MixedKotlinTypeItem(val relation: String, val symbol: Symbol)

sealed interface MixedKotlinTypeNavigationResult {
    data class Available(val target: Symbol, val items: List<MixedKotlinTypeItem>) : MixedKotlinTypeNavigationResult
    data class Refused(val code: String, val message: String) : MixedKotlinTypeNavigationResult
}

/** Uses only FIR edges whose endpoints are exact declarations in the bound Kotlin source set. */
object MixedKotlinTypeNavigation {
    private val concreteKinds = setOf(Symbol.Kind.CLASS, Symbol.Kind.OBJECT, Symbol.Kind.ENUM)
    private val typeKinds = concreteKinds + Symbol.Kind.INTERFACE + Symbol.Kind.ANNOTATION

    fun find(
        cursor: SourceLocation,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        query: MixedKotlinTypeQuery,
        direction: KotlinHierarchyDirection?,
        cancellation: SemanticCancellationToken,
    ): MixedKotlinTypeNavigationResult {
        fun unqualified() = MixedKotlinTypeNavigationResult.Refused(
            "kotlin.${query.wire}Unavailable", "The selected Kotlin source set lacks complete compiler evidence",
        )
        fun cancelled() = MixedKotlinTypeNavigationResult.Refused(
            "intelligence.cancelled", "Interactive semantic query was cancelled",
        )
        if (cancellation.isCancellationRequested()) return cancelled()
        val symbols = compiler.symbols?.symbols ?: return unqualified()
        val relations = compiler.typeInheritance ?: return unqualified()
        if (compiler.symbolFailure != null || compiler.attestation.process == null ||
            compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
        ) return unqualified()
        fun contains(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val matchedIds = compiler.usages.filter { contains(it.location) }.map { it.targetId }.toSet()
        val targetKinds = if (query == MixedKotlinTypeQuery.IMPLEMENTATIONS) setOf(Symbol.Kind.INTERFACE) else typeKinds
        val target = symbols.singleOrNull { (it.id in matchedIds || contains(it.location)) && it.kind in targetKinds }
            ?: return MixedKotlinTypeNavigationResult.Refused(
                "kotlin.${query.wire}TargetUnsupported",
                if (query == MixedKotlinTypeQuery.IMPLEMENTATIONS) "Select an interface declared in the saved Kotlin source set"
                else "Select a named type declared in the saved Kotlin source set",
            )
        val typesById = symbols.filter { it.kind in typeKinds }.associateBy { it.id }
        val typesByLocation = typesById.values.groupBy { it.location }
        val edges = buildList {
            for (relation in relations) {
                if (cancellation.isCancellationRequested()) return cancelled()
                val parent = typesById[relation.supertypeId] ?: return unqualified()
                val child = typesByLocation[relation.subtype]?.singleOrNull() ?: return unqualified()
                add(parent to child)
            }
        }
        val items = if (query == MixedKotlinTypeQuery.IMPLEMENTATIONS) {
            buildList {
                for ((parent, child) in edges) {
                    if (parent != target) continue
                    if (child.kind !in concreteKinds) return unqualified()
                    add(MixedKotlinTypeItem("concreteType", child))
                }
            }
        } else {
            requireNotNull(direction)
            buildList {
                if (direction != KotlinHierarchyDirection.SUPERTYPES) {
                    val children = edges.groupBy({ it.first }, { it.second })
                    val reachable = reachable(target, children, cancellation) ?: return cancelled()
                    addAll(reachable.map { MixedKotlinTypeItem("subtype", it) })
                }
                if (direction != KotlinHierarchyDirection.SUBTYPES) {
                    val parents = edges.groupBy({ it.second }, { it.first })
                    val reachable = reachable(target, parents, cancellation) ?: return cancelled()
                    addAll(reachable.map { MixedKotlinTypeItem("supertype", it) })
                }
            }
        }
        return MixedKotlinTypeNavigationResult.Available(target, items.distinct().sortedWith(compareBy(
            { it.relation }, { ProtocolPath.serialize(it.symbol.location.path) }, { it.symbol.location.range.start },
            { it.symbol.location.range.end }, { it.symbol.id.value },
        )))
    }

    private fun reachable(
        root: Symbol,
        adjacency: Map<Symbol, List<Symbol>>,
        cancellation: SemanticCancellationToken,
    ): List<Symbol>? {
        val visited = mutableSetOf(root)
        val pending = ArrayDeque<Symbol>()
        pending.add(root)
        return buildList {
            while (pending.isNotEmpty()) {
                if (cancellation.isCancellationRequested()) return null
                for (neighbor in adjacency[pending.removeFirst()].orEmpty()) {
                    if (visited.add(neighbor)) {
                        add(neighbor)
                        pending.add(neighbor)
                    }
                }
            }
        }
    }
}
